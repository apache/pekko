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

package org.apache.pekko.persistence.typed.scaladsl

import java.util.UUID

import scala.concurrent.{ Future, Promise }

import org.apache.pekko
import pekko.actor.testkit.typed.scaladsl.{ ScalaTestWithActorTestKit, TestProbe }
import pekko.actor.typed.{ Behavior, PostStop }
import pekko.actor.typed.scaladsl.Behaviors
import pekko.actor.typed.scaladsl.adapter._
import pekko.persistence.{ Persistence, PersistentRepr, RecoveryPermitter, SelectedSnapshot, SnapshotSelectionCriteria }
import pekko.persistence.journal.inmem.InmemJournal
import pekko.persistence.snapshot.local.LocalSnapshotStore
import pekko.persistence.typed.{ PersistenceId, RecoveryCompleted, SnapshotCompleted }
import pekko.testkit.{ TestProbe => ClassicProbe }

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.Config

object EventSourcedBehaviorRecoverySequenceSpec {
  val config = s"""
    pekko.persistence.max-concurrent-recoveries = 1
    pekko.persistence.journal.plugin = "pekko.persistence.journal.inmem"
    pekko.persistence.journal.inmem.test-serialization = on
    pekko.persistence.snapshot-store.plugin = "pekko.persistence.snapshot-store.local"
    pekko.persistence.snapshot-store.local {
      class = "${classOf[Snapshots].getName}"
      dir = "target/sequence-number-${UUID.randomUUID()}"
    }
    paused-journal.class = "${classOf[Journal].getName}"
  """

  final case class Paused(at: Long, resume: Promise[Unit])

  // Hold only the reply. Both stores read and write the actual events and snapshots.
  final class Snapshots(config: Config) extends LocalSnapshotStore(config) {
    override def loadAsync(id: String, criteria: SnapshotSelectionCriteria): Future[Option[SelectedSnapshot]] = {
      val system = context.system
      import system.dispatcher
      super.loadAsync(id, criteria).flatMap {
        case found @ Some(s) =>
          val gate = Paused(s.metadata.sequenceNr, Promise[Unit]())
          system.eventStream.publish(gate)
          gate.resume.future.map(_ => found)
        case None => Future.successful(None)
      }
    }
  }

  final class Journal(config: Config) extends InmemJournal(config) {
    override def asyncReplayMessages(id: String, from: Long, to: Long, max: Long)(
        callback: PersistentRepr => Unit): Future[Unit] = {
      val result = super.asyncReplayMessages(id, from, to, max)(callback)
      val gate = Paused(from, Promise[Unit]())
      context.system.eventStream.publish(gate)
      gate.resume.future.flatMap(_ => result)(context.dispatcher)
    }
  }
}

class EventSourcedBehaviorRecoverySequenceSpec
    extends ScalaTestWithActorTestKit(EventSourcedBehaviorRecoverySequenceSpec.config)
    with AnyWordSpecLike {
  import EventSourcedBehaviorRecoverySequenceSpec._
  import RecoveryPermitter._

  private def check(phase: String, snapshotAt: Int): Unit = {
    val entries = TestProbe[String]()
    val arrived = TestProbe[String]()
    val pid = PersistenceId.ofUniqueId(phase)
    def entity: Behavior[String] = Behaviors.setup[String] { context =>
      def seq = EventSourcedBehavior.lastSequenceNumber(context)
      val behavior = EventSourcedBehavior[String, String, Int](
        pid, 0,
        (state, command) => {
          entries.ref ! s"$command:$seq"
          command match {
            case "seed"  => Effect.persist("a", "b", "c").thenRun(_ => entries.ref ! s"seeded:$seq")
            case "tail"  => Effect.persist("d", "e").thenRun(_ => entries.ref ! s"seeded:$seq")
            case "write" =>
              Effect.persist[String, Int](Seq("f", "g"))
                .thenRun(_ => entries.ref ! s"done:$seq")
                .thenReply(entries.ref)(_ => s"replied:$seq")
            case "defer" if state == 7 => Effect.stash()
            case "release"             => Effect.persist("h", "i").thenUnstashAll()
            case _                     => Effect.none
          }
        },
        (state, event) => {
          entries.ref ! s"$event:$seq"
          state + 1
        }).snapshotWhen((_, _, n) => n == snapshotAt).receiveSignal {
        case (state, RecoveryCompleted)       => entries.ref ! s"recovered:$state:$seq"
        case (_, SnapshotCompleted(metadata)) => entries.ref ! s"saved:${metadata.sequenceNr}:$seq"
        case (_, PostStop)                    => entries.ref ! s"stopped:$seq"
      }
      if (phase == "events") behavior.withJournalPluginId("paused-journal") else behavior
    }

    val seed = spawn(entity)
    entries.expectMessage("recovered:0:0")
    seed ! "seed"
    entries.receiveMessages(4) shouldBe Seq("seed:0", "a:1", "b:2", "c:3")
    if (snapshotAt == 3) entries.expectMessage("saved:3:3")
    entries.expectMessage("seeded:3")
    seed ! "tail"
    entries.receiveMessages(3) shouldBe Seq("tail:3", "d:4", "e:5")
    if (snapshotAt == 5) entries.expectMessage("saved:5:5")
    entries.expectMessage("seeded:5")
    testKit.stop(seed)
    entries.expectMessage("stopped:5")

    val control = ClassicProbe()(system.toClassic)
    val permitter = Persistence(system.toClassic).recoveryPermitter
    if (phase == "permit") {
      control.send(permitter, RequestRecoveryPermit)
      control.expectMsg(RecoveryPermitGranted)
    } else system.toClassic.eventStream.subscribe(control.ref, classOf[Paused])

    val ref = spawn(Behaviors.monitor(arrived.ref, entity))
    val paused =
      if (phase == "permit") None
      else
        try Some(control.expectMsgType[Paused])
        finally system.toClassic.eventStream.unsubscribe(control.ref)

    // The monitor sees each command before it is delivered to the recovering actor.
    val requests = Seq("read", "write", "after")
    try {
      paused.foreach(gate => gate.at shouldBe (if (phase == "events") 1L else snapshotAt.toLong))
      requests.foreach(command => ref ! command)
      arrived.receiveMessages(3) shouldBe requests
    } finally {
      paused match {
        case Some(gate) => gate.resume.success(())
        case None       => control.send(permitter, ReturnRecoveryPermit)
      }
    }

    val replay = Seq("a:1", "b:2", "c:3", "d:4", "e:5").drop(snapshotAt)
    val commands = Seq("recovered:5:5", "read:5", "write:5", "f:6", "g:7", "done:7", "replied:7", "after:7")
    entries.receiveMessages(replay.size + commands.size) shouldBe (replay ++ commands)
    ref ! "defer"
    ref ! "release"
    entries.receiveMessages(5) shouldBe Seq("defer:7", "release:7", "h:8", "i:9", "defer:9")
    testKit.stop(ref)
    entries.expectMessage("stopped:9")
  }

  "An event-sourced behaviour" must {
    "advance event sequence numbers for commands stashed while waiting for a recovery permit" in check("permit", 0)
    "advance event sequence numbers for commands stashed while loading a snapshot" in check("snapshot", 5)
    "use the journal tail after a snapshot when applying stashed commands" in check("snapshot-tail", 3)
    "advance event sequence numbers for commands stashed while replaying events" in check("events", 0)
  }
}
