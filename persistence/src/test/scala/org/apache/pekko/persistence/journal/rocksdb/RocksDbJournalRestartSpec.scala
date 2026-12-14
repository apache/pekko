/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.persistence.journal.rocksdb

import java.io.File
import java.util.concurrent.atomic.AtomicInteger

import org.apache.commons.io.FileUtils

import org.apache.pekko
import pekko.actor.{ ActorRef, ActorSystem, Props }
import pekko.persistence.{
  AtomicWrite,
  DeleteMessagesFailure,
  DeleteMessagesSuccess,
  JournalProtocol,
  Persistence,
  PersistentActor,
  PersistentRepr
}
import pekko.testkit.{ TestKit, TestProbe }

import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.typesafe.config.{ Config, ConfigFactory }

object RocksDbJournalRestartSpec {
  private val rootDir = "target/journal-RocksDbJournalRestartSpec"

  private def config(dir: String): Config = ConfigFactory.parseString(s"""
    pekko.persistence.journal.plugin = "pekko.persistence.journal.rocksdb-test"
    pekko.persistence.journal.rocksdb-test.dir = "$dir"
    """)

  final case class Append(event: String)
  final case class DeleteTo(sequenceNr: Long)
  case object GetState
  final case class State(events: Vector[String], lastSequenceNr: Long)

  class Recorder(override val persistenceId: String) extends PersistentActor {
    private var events = Vector.empty[String]
    private var deleteReplyTo: ActorRef = _

    override def receiveRecover: Receive = {
      case event: String => events :+= event
    }

    override def receiveCommand: Receive = {
      case Append(event) =>
        persist(event) { persisted =>
          events :+= persisted
          sender() ! persisted
        }
      case DeleteTo(sequenceNr) =>
        deleteReplyTo = sender()
        deleteMessages(sequenceNr)
      case success: DeleteMessagesSuccess => deleteReplyTo ! success
      case failure: DeleteMessagesFailure => deleteReplyTo ! failure
      case GetState                       => sender() ! State(events, lastSequenceNr)
    }
  }
}

class RocksDbJournalRestartSpec extends AnyWordSpec with Matchers with BeforeAndAfterAll {
  import RocksDbJournalRestartSpec._

  private val dirCounter = new AtomicInteger

  override protected def beforeAll(): Unit = {
    FileUtils.deleteDirectory(new File(rootDir))
    super.beforeAll()
  }

  override protected def afterAll(): Unit = {
    super.afterAll()
    FileUtils.deleteDirectory(new File(rootDir))
  }

  /** Every test has a journal directory of its own, so that the tests do not depend on each other. */
  private def newDir(): String = s"$rootDir/${dirCounter.incrementAndGet()}"

  private def withSystem(dir: String)(body: (ActorSystem, TestProbe) => Unit): Unit = {
    val system = ActorSystem("RocksDbJournalRestartSpec", config(dir))
    try body(system, TestProbe()(system))
    finally TestKit.shutdownActorSystem(system)
  }

  private def recorder(system: ActorSystem, persistenceId: String): ActorRef =
    system.actorOf(Props(new Recorder(persistenceId)))

  /** Writes "a", "b" and "c" for "p", and "x" for "p1", in an actor system that is then terminated. */
  private def seed(dir: String): Unit =
    withSystem(dir) { (system, probe) =>
      // "p" is a prefix of "p1", their events must not be mixed up
      val p = recorder(system, "p")
      val p1 = recorder(system, "p1")
      List("a", "b", "c").foreach { event =>
        p.tell(Append(event), probe.ref)
        probe.expectMsg(event)
      }
      p1.tell(Append("x"), probe.ref)
      probe.expectMsg("x")
    }

  "The RocksDB test journal" must {

    "replay events in a new actor system" in {
      val dir = newDir()
      seed(dir)

      withSystem(dir) { (system, probe) =>
        recorder(system, "p").tell(GetState, probe.ref)
        probe.expectMsg(State(Vector("a", "b", "c"), 3L))
        recorder(system, "p1").tell(GetState, probe.ref)
        probe.expectMsg(State(Vector("x"), 1L))
      }
    }

    "keep deletions and the highest sequence number in a new actor system" in {
      val dir = newDir()
      seed(dir)

      withSystem(dir) { (system, probe) =>
        recorder(system, "p").tell(DeleteTo(2L), probe.ref)
        probe.expectMsg(DeleteMessagesSuccess(2L))
      }

      withSystem(dir) { (system, probe) =>
        val p = recorder(system, "p")
        p.tell(GetState, probe.ref)
        probe.expectMsg(State(Vector("c"), 3L))
        p.tell(Append("d"), probe.ref)
        probe.expectMsg("d")
      }

      withSystem(dir) { (system, probe) =>
        val p = recorder(system, "p")
        p.tell(DeleteTo(Long.MaxValue), probe.ref)
        probe.expectMsg(DeleteMessagesSuccess(Long.MaxValue))
        p.tell(GetState, probe.ref)
        probe.expectMsg(State(Vector("c", "d"), 4L))
      }

      withSystem(dir) { (system, probe) =>
        recorder(system, "p").tell(GetState, probe.ref)
        probe.expectMsg(State(Vector.empty, 4L))
        // the other persistence id is untouched by the deletions
        recorder(system, "p1").tell(GetState, probe.ref)
        probe.expectMsg(State(Vector("x"), 1L))
      }
    }

    "not decrease the highest sequence number when an older write arrives late" in {
      val dir = newDir()

      withSystem(dir) { (system, probe) =>
        val journal = Persistence(system).journalFor(null)
        // a write with sequence number 5 followed by one with 2, as overlapping writers can produce
        List(5L, 2L).foreach { sequenceNr =>
          val write = AtomicWrite(PersistentRepr(s"e-$sequenceNr", sequenceNr, "p"))
          journal ! JournalProtocol.WriteMessages(List(write), probe.ref, 1)
          probe.expectMsg(JournalProtocol.WriteMessagesSuccessful)
          probe.expectMsgType[JournalProtocol.WriteMessageSuccess]
        }
      }

      withSystem(dir) { (system, probe) =>
        recorder(system, "p").tell(GetState, probe.ref)
        probe.expectMsg(State(Vector("e-2", "e-5"), 5L))
      }
    }
  }
}
