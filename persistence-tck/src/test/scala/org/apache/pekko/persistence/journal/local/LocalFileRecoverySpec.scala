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

package org.apache.pekko.persistence.journal.local

import java.nio.file.{ Files, Path, Paths }
import java.util.concurrent.TimeUnit

import scala.concurrent.{ Await, Promise }
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.util.Using

import org.apache.pekko.actor.{ ActorRef, ActorSystem, Props }
import org.apache.pekko.persistence.{
  DeleteMessagesFailure,
  DeleteMessagesSuccess,
  Persistence,
  PersistentActor,
  RecoveryCompleted,
  SaveSnapshotFailure,
  SaveSnapshotSuccess,
  SnapshotOffer
}
import org.apache.pekko.persistence.JournalProtocol.{ RecoverySuccess, ReplayMessages, ReplayedMessage }
import org.apache.pekko.testkit.TestProbe

import com.typesafe.config.{ Config, ConfigFactory, ConfigValueFactory }
import org.scalatest.wordspec.AnyWordSpec

/** Reopen a local journal after its owning JVM has exited, not just after an actor restart. */
private[journal] abstract class LocalFileRecoverySpec(plugin: String, isDirectory: Boolean) extends AnyWordSpec {
  s"The local $plugin journal" should {
    "recover the snapshot, replay only the tail and continue at the next sequence number in a fresh JVM" in {
      implicit val cleanup: Using.Releasable[Path] = root => LocalFileRecoverySpec.clean(root)
      Using.resource(Files.createTempDirectory("pekko-journal-reopen-")) { root =>
        runInFreshJvm("write", root, "state=ABC sequence=3 replay=[]")
        Using.resource(Files.walk(root.resolve("journal"))) { paths =>
          assert(paths.iterator().asScala.exists(p => Files.isRegularFile(p) && Files.size(p) > 0))
        }
        runInFreshJvm("read", root, "state=ABCD sequence=4 replay=[snapshot:2:AB,event:3:C]")
      }
    }

    "continue at the next sequence number after deleting all events and reopening without a snapshot" in {
      implicit val cleanup: Using.Releasable[Path] = root => LocalFileRecoverySpec.clean(root)
      Using.resource(Files.createTempDirectory("pekko-journal-delete-")) { root =>
        runInFreshJvm("delete", root, "deleted=3")
        runInFreshJvm("read-deleted", root, "recovered=3 replayed=0 appended=D@4")
      }
    }
  }

  private def runInFreshJvm(mode: String, root: Path, expected: String): Unit = {
    val log = root.resolve(s"$mode.log")
    val command = new ProcessBuilder(
      Paths.get(System.getProperty("java.home"), "bin", "java").toString,
      "-Xmx256m",
      "--add-opens=java.base/java.nio=ALL-UNNAMED",
      "-cp",
      System.getProperty("java.class.path"),
      LocalFileRecoverySpec.getClass.getName.stripSuffix("$"),
      mode,
      root.toString,
      plugin,
      isDirectory.toString)
      .redirectErrorStream(true)
      .redirectOutput(log.toFile)
    implicit val stopChild: Using.Releasable[Process] = child => {
      if (child.isAlive)
        assert(child.destroyForcibly().waitFor(10, TimeUnit.SECONDS), s"The $mode process did not stop")
    }
    Using.resource(command.start()) { child =>
      val exited = child.waitFor(45, TimeUnit.SECONDS)
      val output = Files.readString(log)
      withClue(output) {
        assert(exited)
        assert(child.exitValue() == 0)
        assert(output.linesIterator.contains(expected))
      }
    }
  }
}

private[journal] object LocalFileRecoverySpec {
  def settings(root: Path, plugin: String, isDirectory: Boolean): Config = {
    val id = s"pekko.persistence.journal.$plugin"
    val key = if (isDirectory) "dir" else "file"
    val path = Files.createDirectories(root.resolve("journal")).resolve("events")
    ConfigFactory.parseString("""
      pekko.persistence.journal.leveldb.native = off
      pekko.persistence.snapshot-store.plugin = "pekko.persistence.snapshot-store.local"
      pekko.actor.allow-java-serialization = off
    """)
      .withValue("pekko.persistence.journal.plugin", ConfigValueFactory.fromAnyRef(id))
      .withValue(s"$id.$key", ConfigValueFactory.fromAnyRef(path.toString))
      .withValue("pekko.persistence.snapshot-store.local.dir",
        ConfigValueFactory.fromAnyRef(root.resolve("snapshots").toString))
  }

  def clean(root: Path): Unit = Using.resource(Files.walk(root)) { paths =>
    paths.iterator().asScala.toVector.reverse.foreach(Files.delete)
  }

  private final class Ledger(write: Boolean, observation: Promise[(Vector[String], String, Long)])
      extends PersistentActor {
    override val persistenceId = "local-ledger"
    private var state = ""
    private var replay = Vector.empty[String]

    override def receiveRecover: Receive = {
      case SnapshotOffer(metadata, saved: String) =>
        state = saved
        replay :+= s"snapshot:${metadata.sequenceNr}:$saved"
      case delta: String =>
        state += delta
        replay :+= s"event:$lastSequenceNr:$delta"
      case RecoveryCompleted => self ! "continue"
    }

    override def receiveCommand: Receive = {
      case "continue" if write =>
        persistAll(List("A", "B")) { delta =>
          state += delta
          if (delta == "B") saveSnapshot(state)
        }
      case SaveSnapshotSuccess(metadata) =>
        if (metadata.sequenceNr == 2) persist("C")(record)
        else observation.failure(new AssertionError(s"Expected snapshot 2, got ${metadata.sequenceNr}"))
      case SaveSnapshotFailure(_, cause) => observation.failure(cause)
      case "continue"                    => persist("D")(record)
    }

    private def record(delta: String): Unit = {
      state += delta
      observation.success((replay, state, lastSequenceNr))
    }
  }

  private val DeletionId = "local-deletion"
  private final case class Recovered(highest: Long, replayed: Int)
  private final case class Written(event: String, sequence: Long)

  private final class DeletionLedger(observer: ActorRef) extends PersistentActor {
    override val persistenceId = DeletionId
    private var replayed = 0

    override def receiveRecover: Receive = {
      case RecoveryCompleted => observer ! Recovered(lastSequenceNr, replayed)
      case _                 => replayed += 1 // Count every event or snapshot offer.
    }

    override def receiveCommand: Receive = {
      case "write"                       => persistAll(List("A", "B", "C"))(written)
      case "delete"                      => deleteMessages(3L)
      case done: DeleteMessagesSuccess   => observer ! done
      case failed: DeleteMessagesFailure => observer ! failed
      case "append"                      => persist("D")(written)
    }

    private def written(event: String): Unit = observer ! Written(event, lastSequenceNr)
  }

  private def verifyDeletion(system: ActorSystem, deleting: Boolean): Unit = {
    val observer = TestProbe()(system)
    val ledger = system.actorOf(Props(new DeletionLedger(observer.ref)))

    // Read the full range, including the deleted prefix. The terminal reply also checks empty replays.
    def expectReplay(highest: Long, expected: List[Written]): Unit = {
      val probe = TestProbe()(system)
      Persistence(system).journalFor("") ! ReplayMessages(1L, Long.MaxValue, Long.MaxValue, DeletionId, probe.ref)
      expected.foreach { entry =>
        val record = probe.expectMsgType[ReplayedMessage].persistent
        require(
          record.persistenceId == DeletionId && record.sequenceNr == entry.sequence && record.payload == entry.event,
          s"Expected $entry for $DeletionId, got ${record.payload}@${record.sequenceNr} for ${record.persistenceId}")
      }
      probe.expectMsg(RecoverySuccess(highest))
    }

    if (deleting) {
      observer.expectMsg(Recovered(0L, 0))
      ledger ! "write"
      val original = List(Written("A", 1L), Written("B", 2L), Written("C", 3L))
      original.foreach(entry => observer.expectMsg(entry))
      expectReplay(3L, original)
      ledger ! "delete"
      val ack = observer.expectMsg(DeleteMessagesSuccess(3L))
      println(s"deleted=${ack.toSequenceNr}")
    } else {
      val recovered = observer.expectMsg(Recovered(3L, 0))
      expectReplay(3L, Nil)
      ledger ! "append"
      val written = observer.expectMsg(Written("D", 4L))
      expectReplay(4L, List(Written("D", 4L)))
      println(
        s"recovered=${recovered.highest} replayed=${recovered.replayed} appended=${written.event}@${written.sequence}")
    }
  }

  def main(args: Array[String]): Unit = {
    val writing = args(0) == "write"
    val config = settings(Paths.get(args(1)), args(2), args(3).toBoolean)
    Using.resource(ActorSystem("JournalReopen", config)) { system =>
      args(0) match {
        case "delete" | "read-deleted" => verifyDeletion(system, deleting = args(0) == "delete")
        case "write" | "read"          =>
          val observation = Promise[(Vector[String], String, Long)]()
          system.actorOf(Props(new Ledger(writing, observation)))
          val (replay, state, sequence) = Await.result(observation.future, 20.seconds)
          println(s"state=$state sequence=$sequence replay=${replay.mkString("[", ",", "]")}")
      }
    }
  }
}
