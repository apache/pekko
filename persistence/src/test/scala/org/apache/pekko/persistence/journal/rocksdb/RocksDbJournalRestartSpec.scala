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

import org.apache.commons.io.FileUtils

import org.apache.pekko
import pekko.actor.{ ActorRef, ActorSystem, Props }
import pekko.persistence.{ DeleteMessagesSuccess, PersistentActor }
import pekko.testkit.{ TestKit, TestProbe }

import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.typesafe.config.ConfigFactory

object RocksDbJournalRestartSpec {
  private val dir = "target/journal-RocksDbJournalRestartSpec"

  private val config = ConfigFactory.parseString(s"""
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
      case GetState                       => sender() ! State(events, lastSequenceNr)
    }
  }
}

class RocksDbJournalRestartSpec extends AnyWordSpec with Matchers with BeforeAndAfterAll {
  import RocksDbJournalRestartSpec._

  override protected def beforeAll(): Unit = {
    FileUtils.deleteDirectory(new File(dir))
    super.beforeAll()
  }

  override protected def afterAll(): Unit = {
    super.afterAll()
    FileUtils.deleteDirectory(new File(dir))
  }

  private def withSystem(body: (ActorSystem, TestProbe) => Unit): Unit = {
    val system = ActorSystem("RocksDbJournalRestartSpec", config)
    try body(system, TestProbe()(system))
    finally TestKit.shutdownActorSystem(system)
  }

  private def recorder(system: ActorSystem, persistenceId: String): ActorRef =
    system.actorOf(Props(new Recorder(persistenceId)))

  "The RocksDB test journal" must {

    "replay events in a new actor system" in {
      withSystem { (system, probe) =>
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

      withSystem { (system, probe) =>
        recorder(system, "p").tell(GetState, probe.ref)
        probe.expectMsg(State(Vector("a", "b", "c"), 3L))
        recorder(system, "p1").tell(GetState, probe.ref)
        probe.expectMsg(State(Vector("x"), 1L))
      }
    }

    "keep deletions and the highest sequence number in a new actor system" in {
      withSystem { (system, probe) =>
        recorder(system, "p").tell(DeleteTo(2L), probe.ref)
        probe.expectMsg(DeleteMessagesSuccess(2L))
      }

      withSystem { (system, probe) =>
        val p = recorder(system, "p")
        p.tell(GetState, probe.ref)
        probe.expectMsg(State(Vector("c"), 3L))
        p.tell(Append("d"), probe.ref)
        probe.expectMsg("d")
      }

      withSystem { (system, probe) =>
        val p = recorder(system, "p")
        p.tell(DeleteTo(Long.MaxValue), probe.ref)
        probe.expectMsg(DeleteMessagesSuccess(Long.MaxValue))
        p.tell(GetState, probe.ref)
        probe.expectMsg(State(Vector("c", "d"), 4L))
      }

      withSystem { (system, probe) =>
        recorder(system, "p").tell(GetState, probe.ref)
        probe.expectMsg(State(Vector.empty, 4L))
        // the other persistence id is untouched by the deletions
        recorder(system, "p1").tell(GetState, probe.ref)
        probe.expectMsg(State(Vector("x"), 1L))
      }
    }
  }
}
