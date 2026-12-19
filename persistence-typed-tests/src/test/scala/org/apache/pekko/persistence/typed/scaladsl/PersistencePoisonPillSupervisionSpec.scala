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

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

import scala.collection.immutable
import scala.concurrent.duration._
import scala.concurrent.{ Future, Promise }
import scala.util.Try

import org.apache.pekko
import pekko.Done
import pekko.actor.testkit.typed.TestException
import pekko.actor.testkit.typed.scaladsl.{ LogCapturing, ScalaTestWithActorTestKit, TestProbe }
import pekko.actor.typed.internal.{ PoisonPill, PoisonPillInterceptor }
import pekko.actor.typed.scaladsl.Behaviors
import pekko.actor.typed.{ ActorRef, Behavior, PostStop, PreRestart, SupervisorStrategy }
import pekko.persistence.{
  AtomicWrite,
  DeleteMessagesSuccess,
  DeleteSnapshotSuccess,
  JournalProtocol,
  PersistentRepr,
  SnapshotMetadata,
  SnapshotProtocol
}
import pekko.persistence.journal.inmem.InmemJournal
import pekko.persistence.state.DurableStateStoreProvider
import pekko.persistence.state.javadsl.{ DurableStateStore => JDurableStateStore }
import pekko.persistence.state.scaladsl.{ DurableStateStore, DurableStateUpdateStore, GetObjectResult }
import pekko.persistence.typed.internal.EventSourcedBehaviorImpl.GetSeenSequenceNr
import pekko.persistence.typed.state.scaladsl.{ DurableStateBehavior, Effect => StateEffect }
import pekko.persistence.typed.state.{
  RecoveryCompleted => StateRecoveryCompleted,
  RecoveryFailed => StateRecoveryFailed
}
import pekko.persistence.typed.{
  DeleteEventsCompleted,
  DeleteSnapshotsCompleted,
  PersistenceId,
  RecoveryCompleted,
  RecoveryFailed,
  ReplicaId
}

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.{ Config, ConfigFactory }

object PersistencePoisonPillSupervisionSpec {

  object ControlledJournal {
    private val recoveryGates = new ConcurrentHashMap[String, List[Promise[Long]]]()
    private val recoveryStarted = new ConcurrentHashMap[String, ActorRef[Int]]()
    private val recoveryAttempts = new ConcurrentHashMap[String, AtomicInteger]()
    private val writeGates = new ConcurrentHashMap[String, List[Promise[Unit]]]()
    private val writeStarted = new ConcurrentHashMap[String, ActorRef[Int]]()
    private val writeAttempts = new ConcurrentHashMap[String, AtomicInteger]()

    def configureRecovery(pid: String, gates: List[Promise[Long]], notify: ActorRef[Int]): Unit = {
      recoveryGates.put(pid, gates)
      recoveryStarted.put(pid, notify)
      recoveryAttempts.put(pid, new AtomicInteger(0))
    }

    def configureWrites(pid: String, gates: List[Promise[Unit]], notify: ActorRef[Int]): Unit = {
      writeGates.put(pid, gates)
      writeStarted.put(pid, notify)
      writeAttempts.put(pid, new AtomicInteger(0))
    }
  }

  class ControlledJournal extends InmemJournal {
    override def asyncReadHighestSequenceNr(persistenceId: String, fromSequenceNr: Long): Future[Long] = {
      val gates = ControlledJournal.recoveryGates.get(persistenceId)
      if (gates ne null) {
        val attempt = ControlledJournal.recoveryAttempts.get(persistenceId).incrementAndGet()
        Option(ControlledJournal.recoveryStarted.get(persistenceId)).foreach(_ ! attempt)
        if (attempt <= gates.size) gates(attempt - 1).future
        else super.asyncReadHighestSequenceNr(persistenceId, fromSequenceNr)
      } else {
        super.asyncReadHighestSequenceNr(persistenceId, fromSequenceNr)
      }
    }

    override def asyncWriteMessages(messages: immutable.Seq[AtomicWrite]): Future[immutable.Seq[Try[Unit]]] = {
      val pid = messages.head.persistenceId
      val gates = ControlledJournal.writeGates.get(pid)
      if (gates ne null) {
        val attempt = ControlledJournal.writeAttempts.get(pid).incrementAndGet()
        Option(ControlledJournal.writeStarted.get(pid)).foreach(_ ! attempt)
        if (attempt <= gates.size) {
          implicit val ec = context.dispatcher
          gates(attempt - 1).future.flatMap(_ => super.asyncWriteMessages(messages))
        } else {
          super.asyncWriteMessages(messages)
        }
      } else {
        super.asyncWriteMessages(messages)
      }
    }
  }

  object ControlledDurableStateStore {
    val getGates = new ConcurrentHashMap[String, List[Promise[GetObjectResult[Any]]]]()
    val getStarted = new ConcurrentHashMap[String, ActorRef[Int]]()
    val getAttempts = new ConcurrentHashMap[String, AtomicInteger]()
    val upsertGates = new ConcurrentHashMap[String, List[Promise[Done]]]()
    val upsertStarted = new ConcurrentHashMap[String, ActorRef[Int]]()
    val upsertAttempts = new ConcurrentHashMap[String, AtomicInteger]()

    def configureGet(pid: String, gates: List[Promise[GetObjectResult[Any]]], notify: ActorRef[Int]): Unit = {
      getGates.put(pid, gates)
      getStarted.put(pid, notify)
      getAttempts.put(pid, new AtomicInteger(0))
    }

    def configureUpsert(pid: String, gates: List[Promise[Done]], notify: ActorRef[Int]): Unit = {
      upsertGates.put(pid, gates)
      upsertStarted.put(pid, notify)
      upsertAttempts.put(pid, new AtomicInteger(0))
    }
  }

  class ControlledDurableStateStoreProvider extends DurableStateStoreProvider {
    private val store = new ControlledDurableStateStoreImpl

    override def scaladslDurableStateStore(): DurableStateStore[Any] = store
    override def javadslDurableStateStore(): JDurableStateStore[AnyRef] = null
  }

  class ControlledDurableStateStoreImpl extends DurableStateUpdateStore[Any] {
    override def getObject(persistenceId: String): Future[GetObjectResult[Any]] = {
      val gates = ControlledDurableStateStore.getGates.get(persistenceId)
      if (gates ne null) {
        val attempt = ControlledDurableStateStore.getAttempts.get(persistenceId).incrementAndGet()
        Option(ControlledDurableStateStore.getStarted.get(persistenceId)).foreach(_ ! attempt)
        if (attempt <= gates.size) gates(attempt - 1).future
        else Future.successful(GetObjectResult(None, 0L))
      } else {
        Future.successful(GetObjectResult(None, 0L))
      }
    }

    override def upsertObject(persistenceId: String, revision: Long, value: Any, tag: String): Future[Done] = {
      val gates = ControlledDurableStateStore.upsertGates.get(persistenceId)
      if (gates ne null) {
        val attempt = ControlledDurableStateStore.upsertAttempts.get(persistenceId).incrementAndGet()
        Option(ControlledDurableStateStore.upsertStarted.get(persistenceId)).foreach(_ ! attempt)
        if (attempt <= gates.size) gates(attempt - 1).future
        else Future.successful(Done)
      } else {
        Future.successful(Done)
      }
    }

    override def deleteObject(persistenceId: String): Future[Done] = Future.successful(Done)
    override def deleteObject(persistenceId: String, revision: Long): Future[Done] = Future.successful(Done)
  }

  val conf: Config = ConfigFactory
    .parseString(s"""
      pekko.loglevel = INFO
      pekko.persistence.journal.plugin = "controlled-journal"
      controlled-journal = $${pekko.persistence.journal.inmem}
      controlled-journal {
        class = "${classOf[ControlledJournal].getName}"
      }
      pekko.persistence.state.plugin = "controlled-state-store"
      controlled-state-store.class = "${classOf[ControlledDurableStateStoreProvider].getName}"
    """)
    .withFallback(ConfigFactory.defaultReference())
    .resolve()

  sealed trait Command
  final case class Ping(tag: String, replyTo: ActorRef[String]) extends Command
  final case class Save(value: String, replyTo: ActorRef[String]) extends Command
  final case class SaveAll(values: List[String], replyTo: ActorRef[String]) extends Command
  case object Boom extends Command
}

class PersistencePoisonPillSupervisionSpec
    extends ScalaTestWithActorTestKit(PersistencePoisonPillSupervisionSpec.conf)
    with AnyWordSpecLike
    with LogCapturing {
  import PersistencePoisonPillSupervisionSpec._

  private def eventSourced(
      pid: String,
      lifecycleProbe: ActorRef[String],
      backoffMin: FiniteDuration = 20.millis,
      stashCapacity: Int = -1): Behavior[Command] = {
    val baseStrategy = SupervisorStrategy.restartWithBackoff(backoffMin, backoffMin, 0.0).withLoggingEnabled(false)
    val strategy = if (stashCapacity >= 0) baseStrategy.withStashCapacity(stashCapacity) else baseStrategy
    Behaviors.intercept(() => new PoisonPillInterceptor[Command])(
      EventSourcedBehavior[Command, String, String](
        PersistenceId.ofUniqueId(pid),
        emptyState = "",
        commandHandler = (state, cmd) =>
          cmd match {
            case Ping(tag, replyTo) =>
              Effect.none.thenRun(_ => replyTo ! s"pong:$tag:$state")
            case Save(value, replyTo) =>
              Effect.persist(value).thenRun(newState => replyTo ! s"saved:$newState")
            case SaveAll(values, replyTo) =>
              Effect.persist(values).thenRun(newState => replyTo ! s"saved:$newState")
            case Boom =>
              throw TestException("command boom")
          },
        eventHandler = (state, evt) => if (state.isEmpty) evt else s"$state|$evt")
        .onPersistFailure(strategy)
        .receiveSignal {
          case (_, RecoveryCompleted) => lifecycleProbe ! "recoveryCompleted"
          case (_,
                RecoveryFailed(_)) => // RecoveryFailed can fire before supervision handles JournalFailureException
          case (_, DeleteEventsCompleted(toSeqNr)) => lifecycleProbe ! s"deleteEventsCompleted:$toSeqNr"
          case (_, DeleteSnapshotsCompleted(_))    => lifecycleProbe ! "deleteSnapshotsCompleted"
          case (_, PreRestart)                     => lifecycleProbe ! "preRestart"
          case (_, PostStop)                       => lifecycleProbe ! "postStop"
        })
  }

  private def durableState(
      pid: String,
      lifecycleProbe: ActorRef[String],
      backoffMin: FiniteDuration = 20.millis,
      stashCapacity: Int = -1): Behavior[Command] = {
    val baseStrategy = SupervisorStrategy.restartWithBackoff(backoffMin, backoffMin, 0.0).withLoggingEnabled(false)
    val strategy = if (stashCapacity >= 0) baseStrategy.withStashCapacity(stashCapacity) else baseStrategy
    Behaviors.intercept(() => new PoisonPillInterceptor[Command])(
      DurableStateBehavior[Command, String](
        PersistenceId.ofUniqueId(pid),
        emptyState = "",
        commandHandler = (state, cmd) =>
          cmd match {
            case Ping(tag, replyTo) =>
              StateEffect.none[String].thenRun(_ => replyTo ! s"pong:$tag:$state")
            case Save(value, replyTo) =>
              val next = if (state.isEmpty) value else s"$state|$value"
              StateEffect.persist(next).thenRun(newState => replyTo ! s"saved:$newState")
            case SaveAll(values, replyTo) =>
              val next = (if (state.isEmpty) values else state :: values).mkString("|")
              StateEffect.persist(next).thenRun(newState => replyTo ! s"saved:$newState")
            case Boom =>
              throw TestException("command boom")
          })
        .onPersistFailure(strategy)
        .receiveSignal {
          case (_, StateRecoveryCompleted) => lifecycleProbe ! "recoveryCompleted"
          case (_, StateRecoveryFailed(_)) => lifecycleProbe ! "recoveryFailed"
          case (_, PreRestart)             => lifecycleProbe ! "preRestart"
          case (_, PostStop)               => lifecycleProbe ! "postStop"
        })
  }

  "EventSourcedBehavior with PoisonPill and supervision restart" must {

    "preserve PoisonPill across recovery failure restart when commands were stashed before PoisonPill" in {
      val pid = "es-poison-recovery-stashed"
      val attemptProbe = TestProbe[Int]()
      val gate1 = Promise[Long]()
      val gate2 = Promise[Long]()
      ControlledJournal.configureRecovery(pid, List(gate1, gate2), attemptProbe.ref)

      val lifecycle = TestProbe[String]()
      val reply = TestProbe[String]()
      val ref = spawn(eventSourced(pid, lifecycle.ref))

      attemptProbe.expectMessage(1)
      // Stash a command before PoisonPill, then send PoisonPill, then a post-PoisonPill command
      ref ! Ping("before", reply.ref)
      ref.unsafeUpcast[Any] ! PoisonPill
      ref ! Ping("after", reply.ref)

      // Fail first recovery attempt -> triggers onPersistFailure restartWithBackoff
      gate1.failure(TestException("transient recovery failure"))
      lifecycle.expectMessage("preRestart")

      // Second recovery succeeds -> must process pre-PoisonPill command, discard post-PoisonPill command, and stop
      attemptProbe.expectMessage(2)
      gate2.success(0L)

      lifecycle.expectMessage("recoveryCompleted")
      reply.expectMessage("pong:before:")
      lifecycle.expectMessage("postStop")
      lifecycle.expectTerminated(ref, 3.seconds)
      reply.expectNoMessage(100.millis)
    }

    "stop immediately on recovery failure after PoisonPill when no commands are stashed, without waiting out long backoff" in {
      val pid = "es-poison-recovery-empty"
      val attemptProbe = TestProbe[Int]()
      val gate1 = Promise[Long]()
      ControlledJournal.configureRecovery(pid, List(gate1), attemptProbe.ref)

      val lifecycle = TestProbe[String]()
      val ref = spawn(eventSourced(pid, lifecycle.ref, backoffMin = 10.seconds))

      attemptProbe.expectMessage(1)
      ref.unsafeUpcast[Any] ! PoisonPill
      gate1.failure(TestException("recovery failed"))

      lifecycle.expectMessage("postStop")
      lifecycle.expectTerminated(ref, 3.seconds)
      attemptProbe.expectNoMessage(100.millis)
    }

    "preserve PoisonPill across persist failure restart when commands were stashed before PoisonPill" in {
      val pid = "es-poison-persist-stashed"
      val writeProbe = TestProbe[Int]()
      val writeGate1 = Promise[Unit]()
      ControlledJournal.configureWrites(pid, List(writeGate1), writeProbe.ref)

      val lifecycle = TestProbe[String]()
      val reply = TestProbe[String]()
      val ref = spawn(eventSourced(pid, lifecycle.ref))
      lifecycle.expectMessage("recoveryCompleted")

      // First command starts persisting; second is stashed in internalStashBuffer before PoisonPill
      ref ! Save("v1", reply.ref)
      writeProbe.expectMessage(1)
      ref ! Ping("queued", reply.ref)
      ref.unsafeUpcast[Any] ! PoisonPill
      ref ! Ping("ignored", reply.ref)

      // Fail persist -> triggers onPersistFailure restart
      writeGate1.failure(TestException("transient write failure"))
      lifecycle.expectMessage("preRestart")
      lifecycle.expectMessage("recoveryCompleted")
      reply.expectMessage("pong:queued:")
      lifecycle.expectMessage("postStop")
      lifecycle.expectTerminated(ref, 3.seconds)
      reply.expectNoMessage(100.millis)
    }

    "preserve PoisonPill received during onPersistFailure backoff even with stashCapacity = 0 when stashState has commands" in {
      val pid = "es-poison-during-backoff-stashed"
      val attemptProbe = TestProbe[Int]()
      val gate1 = Promise[Long]()
      val gate2 = Promise[Long]()
      ControlledJournal.configureRecovery(pid, List(gate1, gate2), attemptProbe.ref)

      val lifecycle = TestProbe[String]()
      val reply = TestProbe[String]()
      val ref = spawn(eventSourced(pid, lifecycle.ref, backoffMin = 150.millis, stashCapacity = 0))

      attemptProbe.expectMessage(1)
      ref ! Ping("before-failure", reply.ref)
      gate1.failure(TestException("transient failure"))
      lifecycle.expectMessage("preRestart")

      // Send PoisonPill during the backoff window while RestartSupervisor stashCapacity = 0
      ref.unsafeUpcast[Any] ! PoisonPill
      ref ! Ping("after-poison", reply.ref)

      attemptProbe.expectMessage(2)
      gate2.success(0L)
      lifecycle.expectMessage("recoveryCompleted")
      reply.expectMessage("pong:before-failure:")
      lifecycle.expectMessage("postStop")
      lifecycle.expectTerminated(ref, 3.seconds)
      reply.expectNoMessage(100.millis)
    }

    "stop immediately when PoisonPill arrives during onPersistFailure backoff and no commands are stashed" in {
      val pid = "es-poison-during-backoff-empty"
      val attemptProbe = TestProbe[Int]()
      val gate1 = Promise[Long]()
      ControlledJournal.configureRecovery(pid, List(gate1), attemptProbe.ref)

      val lifecycle = TestProbe[String]()
      val ref = spawn(eventSourced(pid, lifecycle.ref, backoffMin = 10.seconds, stashCapacity = 0))

      attemptProbe.expectMessage(1)
      gate1.failure(TestException("transient failure"))
      lifecycle.expectMessage("preRestart")

      // Send PoisonPill during the 10s backoff window; must stop immediately
      ref.unsafeUpcast[Any] ! PoisonPill
      lifecycle.expectTerminated(ref, 3.seconds)
      attemptProbe.expectNoMessage(100.millis)
    }

    "preserve PoisonPill when wrapped in an outer Behaviors.supervise restart supervisor" in {
      val pid = "es-poison-outer-supervise"
      val attemptProbe = TestProbe[Int]()
      val gate1 = Promise[Long]()
      ControlledJournal.configureRecovery(pid, List(gate1), attemptProbe.ref)

      val lifecycle = TestProbe[String]()
      val inner = EventSourcedBehavior[Command, String, String](
        PersistenceId.ofUniqueId(pid),
        emptyState = "",
        commandHandler = (_, cmd) =>
          cmd match {
            case Boom => throw TestException("outer boom")
            case _    => Effect.none
          },
        eventHandler = (state, evt) => state + evt).receiveSignal {
        case (_, RecoveryCompleted) => lifecycle.ref ! "recoveryCompleted"
        case (_, PostStop)          => lifecycle.ref ! "postStop"
      }

      val supervised = Behaviors.intercept(() => new PoisonPillInterceptor[Command])(
        Behaviors
          .supervise(inner)
          .onFailure[TestException](SupervisorStrategy.restart.withLoggingEnabled(false)))

      val ref = spawn(supervised)
      attemptProbe.expectMessage(1)
      // Stash Boom before PoisonPill so Boom runs right after recovery while receivedPoisonPill = true
      ref ! Boom
      ref.unsafeUpcast[Any] ! PoisonPill
      gate1.success(0L)

      lifecycle.expectMessage("recoveryCompleted")
      // Boom triggers outer RestartSupervisor; outer supervisor remembers PoisonPill and stops cleanly
      lifecycle.expectMessage("postStop")
      lifecycle.expectTerminated(ref, 3.seconds)
    }

    "stop cleanly after persistAll failure delivers trailing WriteMessageFailure during backoff before PoisonPill" in {
      val pid = "es-poison-persist-all-backoff"
      val writeProbe = TestProbe[Int]()
      val writeGate1 = Promise[Unit]()
      ControlledJournal.configureWrites(pid, List(writeGate1), writeProbe.ref)

      val lifecycle = TestProbe[String]()
      val reply = TestProbe[String]()
      val ref = spawn(eventSourced(pid, lifecycle.ref, backoffMin = 150.millis))
      lifecycle.expectMessage("recoveryCompleted")

      // persistAll with 2 events produces 2 WriteMessageFailure responses when the batch write fails
      ref ! SaveAll(List("a", "b"), reply.ref)
      writeProbe.expectMessage(1)
      writeGate1.failure(TestException("batch write failure"))
      lifecycle.expectMessage("preRestart")

      // Trailing WriteMessageFailure is stashed in RestartSupervisor before PoisonPill arrives
      ref.unsafeUpcast[Any] ! PoisonPill

      lifecycle.expectMessage("recoveryCompleted")
      lifecycle.expectMessage("postStop")
      lifecycle.expectTerminated(ref, 3.seconds)
    }

    "stop cleanly when GetSeenSequenceNr is the last internal stashed message before PoisonPill" in {
      val pid = "es-poison-get-seen-seqnr"
      val attemptProbe = TestProbe[Int]()
      val gate1 = Promise[Long]()
      ControlledJournal.configureRecovery(pid, List(gate1), attemptProbe.ref)

      val lifecycle = TestProbe[String]()
      val seqNrProbe = TestProbe[Long]()
      val ref = spawn(eventSourced(pid, lifecycle.ref))

      attemptProbe.expectMessage(1)
      ref.unsafeUpcast[Any] ! GetSeenSequenceNr(ReplicaId("dc-a"), seqNrProbe.ref)
      ref.unsafeUpcast[Any] ! PoisonPill
      gate1.success(0L)

      lifecycle.expectMessage("recoveryCompleted")
      seqNrProbe.expectMessage(0L)
      lifecycle.expectMessage("postStop")
      lifecycle.expectTerminated(ref, 3.seconds)
    }

    for (n <- List(1, 2))
      s"stop when the journal stays down after a failed persist of $n event(s)" in {
        val pid = s"es-poison-journal-down-$n"
        val writeProbe = TestProbe[Int]()
        val attemptProbe = TestProbe[Int]()
        val writeGate1 = Promise[Unit]()
        ControlledJournal.configureWrites(pid, List(writeGate1), writeProbe.ref)

        val lifecycle = TestProbe[String]()
        val reply = TestProbe[String]()
        val ref = spawn(eventSourced(pid, lifecycle.ref, backoffMin = 100.millis))
        lifecycle.expectMessage("recoveryCompleted")

        // Every recovery after the initial one fails (journal stays down)
        ControlledJournal.configureRecovery(
          pid,
          List.fill(500)(Promise.failed[Long](TestException("journal down"))),
          attemptProbe.ref)

        ref ! SaveAll(List("a", "b").take(n), reply.ref)
        writeProbe.expectMessage(1)
        writeGate1.failure(TestException("batch write failure"))
        lifecycle.expectMessage("preRestart")

        ref.unsafeUpcast[Any] ! PoisonPill
        lifecycle.expectTerminated(ref, 2.seconds)
      }

    "stop when the journal stays down after stale snapshot and replay responses arrive during backoff before PoisonPill" in {
      val pid = "es-poison-stale-recovery-responses-journal-down"
      val attemptProbe = TestProbe[Int]()
      val gate1 = Promise[Long]()
      val failingGates = List.fill(500)(Promise.failed[Long](TestException("journal down")))
      ControlledJournal.configureRecovery(pid, gate1 :: failingGates, attemptProbe.ref)

      val lifecycle = TestProbe[String]()
      val ref = spawn(eventSourced(pid, lifecycle.ref, backoffMin = 100.millis))
      attemptProbe.expectMessage(1)

      gate1.failure(TestException("initial recovery failure"))
      lifecycle.expectMessage("preRestart")

      // Inject stale snapshot/replay responses into RestartSupervisor backoff stash before PoisonPill
      ref.unsafeUpcast[Any] ! SnapshotProtocol.LoadSnapshotResult(None, Long.MaxValue)
      ref.unsafeUpcast[Any] ! JournalProtocol.ReplayedMessage(PersistentRepr("stale", 1L, pid))
      ref.unsafeUpcast[Any] ! PoisonPill

      lifecycle.expectTerminated(ref, 2.seconds)
    }

    "preserve DeleteMessagesSuccess and DeleteSnapshotSuccess signals during backoff before PoisonPill" in {
      val pid = "es-poison-delete-responses-preserved"
      val attemptProbe = TestProbe[Int]()
      val gate1 = Promise[Long]()
      val gate2 = Promise[Long]()
      ControlledJournal.configureRecovery(pid, List(gate1, gate2), attemptProbe.ref)

      val lifecycle = TestProbe[String]()
      val ref = spawn(eventSourced(pid, lifecycle.ref, backoffMin = testKitSettings.dilated(500.millis)))
      attemptProbe.expectMessage(1)

      gate1.failure(TestException("transient recovery failure"))
      lifecycle.expectMessage("preRestart")

      // Delete responses produce user signals and must still be stashed and delivered after recovery
      ref.unsafeUpcast[Any] ! DeleteMessagesSuccess(5L)
      ref.unsafeUpcast[Any] ! DeleteSnapshotSuccess(SnapshotMetadata(pid, 5L))
      ref.unsafeUpcast[Any] ! PoisonPill

      attemptProbe.expectMessage(2)
      gate2.success(0L)

      lifecycle.expectMessage("recoveryCompleted")
      lifecycle.expectMessage("deleteEventsCompleted:5")
      lifecycle.expectMessage("deleteSnapshotsCompleted")
      lifecycle.expectMessage("postStop")
      lifecycle.expectTerminated(ref, 3.seconds)
    }

    "discard GetSeenSequenceNr received after PoisonPill during ReplayingEvents so entity stops when journal stays down" in {
      val pid = "es-poison-get-seen-seqnr-after-poison-journal-down"
      val attemptProbe = TestProbe[Int]()
      val gate1 = Promise[Long]()
      val failingGates = List.fill(50)(Promise.failed[Long](TestException("journal down")))
      ControlledJournal.configureRecovery(pid, gate1 :: failingGates, attemptProbe.ref)

      val lifecycle = TestProbe[String]()
      val seqNrProbe = TestProbe[Long]()
      val ref = spawn(eventSourced(pid, lifecycle.ref, backoffMin = 100.millis))
      attemptProbe.expectMessage(1)

      // PoisonPill arrives during ReplayingEvents, followed by a GetSeenSequenceNr (e.g. from
      // Replicated Event Sourcing background RestartSource while the journal is down).
      ref.unsafeUpcast[Any] ! PoisonPill
      ref.unsafeUpcast[Any] ! GetSeenSequenceNr(ReplicaId("dc-a"), seqNrProbe.ref)
      gate1.failure(TestException("journal down"))

      // GetSeenSequenceNr must not be stashed after PoisonPill; entity must stop immediately
      // instead of retrying recovery forever.
      lifecycle.expectMessage("postStop")
      lifecycle.expectTerminated(ref, 2.seconds)
    }
  }

  "DurableStateBehavior with PoisonPill and supervision restart" must {

    "preserve PoisonPill across recovery failure restart when commands were stashed before PoisonPill" in {
      val pid = "ds-poison-recovery-stashed"
      val attemptProbe = TestProbe[Int]()
      val gate1 = Promise[GetObjectResult[Any]]()
      val gate2 = Promise[GetObjectResult[Any]]()
      ControlledDurableStateStore.configureGet(pid, List(gate1, gate2), attemptProbe.ref)

      val lifecycle = TestProbe[String]()
      val reply = TestProbe[String]()
      val ref = spawn(durableState(pid, lifecycle.ref))

      attemptProbe.expectMessage(1)
      ref ! Ping("before", reply.ref)
      ref.unsafeUpcast[Any] ! PoisonPill
      ref ! Ping("after", reply.ref)

      gate1.failure(TestException("transient get failure"))
      lifecycle.expectMessage("recoveryFailed")
      lifecycle.expectMessage("preRestart")

      attemptProbe.expectMessage(2)
      gate2.success(GetObjectResult(None, 0L))

      lifecycle.expectMessage("recoveryCompleted")
      reply.expectMessage("pong:before:")
      lifecycle.expectMessage("postStop")
      lifecycle.expectTerminated(ref, 3.seconds)
      reply.expectNoMessage(100.millis)
    }

    "stop immediately on recovery failure after PoisonPill when no commands are stashed" in {
      val pid = "ds-poison-recovery-empty"
      val attemptProbe = TestProbe[Int]()
      val gate1 = Promise[GetObjectResult[Any]]()
      ControlledDurableStateStore.configureGet(pid, List(gate1), attemptProbe.ref)

      val lifecycle = TestProbe[String]()
      val ref = spawn(durableState(pid, lifecycle.ref, backoffMin = 10.seconds))

      attemptProbe.expectMessage(1)
      ref.unsafeUpcast[Any] ! PoisonPill
      gate1.failure(TestException("get failed"))

      lifecycle.expectMessage("recoveryFailed")
      lifecycle.expectMessage("postStop")
      lifecycle.expectTerminated(ref, 3.seconds)
      attemptProbe.expectNoMessage(100.millis)
    }

    "preserve PoisonPill across upsert failure restart when commands were stashed before PoisonPill" in {
      val pid = "ds-poison-upsert-stashed"
      val upsertProbe = TestProbe[Int]()
      val upsertGate1 = Promise[Done]()
      ControlledDurableStateStore.configureUpsert(pid, List(upsertGate1), upsertProbe.ref)

      val lifecycle = TestProbe[String]()
      val reply = TestProbe[String]()
      val ref = spawn(durableState(pid, lifecycle.ref))
      lifecycle.expectMessage("recoveryCompleted")

      ref ! Save("v1", reply.ref)
      upsertProbe.expectMessage(1)
      ref ! Ping("queued", reply.ref)
      ref.unsafeUpcast[Any] ! PoisonPill
      ref ! Ping("ignored", reply.ref)

      upsertGate1.failure(TestException("transient upsert failure"))
      lifecycle.expectMessage("preRestart")
      lifecycle.expectMessage("recoveryCompleted")
      reply.expectMessage("pong:queued:")
      lifecycle.expectMessage("postStop")
      lifecycle.expectTerminated(ref, 3.seconds)
      reply.expectNoMessage(100.millis)
    }

    "stop cleanly when a late GetSuccess arrives during backoff before PoisonPill" in {
      val pid = "ds-poison-late-get-backoff"
      val attemptProbe = TestProbe[Int]()
      val gate1 = Promise[GetObjectResult[Any]]()
      val gate2 = Promise[GetObjectResult[Any]]()
      ControlledDurableStateStore.configureGet(pid, List(gate1, gate2), attemptProbe.ref)

      val lifecycle = TestProbe[String]()
      val ref = spawn(durableState(pid, lifecycle.ref, backoffMin = 150.millis))

      attemptProbe.expectMessage(1)
      // Trigger RecoveryTimeout by failing gate1, then inject a stale GetSuccess into backoff before PoisonPill
      gate1.failure(TestException("first get failed"))
      lifecycle.expectMessage("recoveryFailed")
      lifecycle.expectMessage("preRestart")

      ref.unsafeUpcast[Any] !
      pekko.persistence.typed.state.internal.InternalProtocol
        .GetSuccess(GetObjectResult[Any](None, 0L))
      ref.unsafeUpcast[Any] ! PoisonPill

      attemptProbe.expectMessage(2)
      gate2.success(GetObjectResult(None, 0L))

      lifecycle.expectMessage("recoveryCompleted")
      lifecycle.expectMessage("postStop")
      lifecycle.expectTerminated(ref, 3.seconds)
    }
  }
}
