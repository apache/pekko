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

package org.apache.pekko.cluster.sharding.typed.scaladsl

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

import scala.collection.immutable
import scala.concurrent.duration._
import scala.concurrent.{ Future, Promise }
import scala.util.{ Success, Try }

import org.apache.pekko
import pekko.actor.testkit.typed.scaladsl.{ LogCapturing, ScalaTestWithActorTestKit, TestProbe }
import pekko.actor.typed.internal.PoisonPill
import pekko.actor.typed.scaladsl.Behaviors
import pekko.actor.typed.{
  ActorRef,
  Behavior,
  BehaviorInterceptor,
  BehaviorSignalInterceptor,
  PostStop,
  PreRestart,
  Signal,
  SupervisorStrategy,
  TypedActorContext
}
import pekko.cluster.sharding.typed.scaladsl.ClusterSharding.Passivate
import pekko.cluster.typed.{ Cluster, Join }
import pekko.persistence.journal.AsyncWriteJournal
import pekko.persistence.typed.scaladsl.{ Effect, EventSourcedBehavior }
import pekko.persistence.typed.{ PersistenceId, RecoveryCompleted, RecoveryFailed }
import pekko.persistence.{ AtomicWrite, PersistentRepr }

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.{ Config, ConfigFactory }

object ClusterShardingPassivationSupervisionSpec {

  object ControlledRecoveryJournal {
    private val gates = new ConcurrentHashMap[String, List[Promise[Long]]]()
    private val attempts = new ConcurrentHashMap[String, AtomicInteger]()
    private val attemptProbes = new ConcurrentHashMap[String, ActorRef[Int]]()

    def configure(pid: String, recoveryGates: List[Promise[Long]], probe: ActorRef[Int]): Unit = {
      gates.put(pid, recoveryGates)
      attempts.put(pid, new AtomicInteger(0))
      attemptProbes.put(pid, probe)
    }
  }

  class ControlledRecoveryJournal extends AsyncWriteJournal {
    override def asyncWriteMessages(messages: immutable.Seq[AtomicWrite]): Future[immutable.Seq[Try[Unit]]] =
      Future.successful(messages.map(_ => Success(())))

    override def asyncDeleteMessagesTo(persistenceId: String, toSequenceNr: Long): Future[Unit] =
      Future.successful(())

    override def asyncReplayMessages(persistenceId: String, fromSequenceNr: Long, toSequenceNr: Long, max: Long)(
        recoveryCallback: PersistentRepr => Unit): Future[Unit] =
      Future.successful(())

    override def asyncReadHighestSequenceNr(persistenceId: String, fromSequenceNr: Long): Future[Long] = {
      val list = ControlledRecoveryJournal.gates.get(persistenceId)
      if (list ne null) {
        val attempt = ControlledRecoveryJournal.attempts.get(persistenceId).incrementAndGet()
        Option(ControlledRecoveryJournal.attemptProbes.get(persistenceId)).foreach(_ ! attempt)
        if (attempt <= list.size) list(attempt - 1).future
        else Future.successful(0L)
      } else {
        Future.successful(0L)
      }
    }
  }

  // Explicitly disable stop-timeout to prove entities stop cleanly via PoisonPill without waiting 60s
  val config: Config = ConfigFactory.parseString(s"""
      pekko.loglevel = INFO
      pekko.actor.provider = cluster
      pekko.remote.classic.netty.tcp.port = 0
      pekko.remote.artery.canonical.port = 0
      pekko.remote.artery.canonical.hostname = 127.0.0.1
      pekko.cluster.sharding.passivation.stop-timeout = off
      pekko.cluster.sharding.passivation.strategy = none
      pekko.persistence.journal.plugin = "sharding-controlled-journal"
      sharding-controlled-journal {
        class = "${classOf[ControlledRecoveryJournal].getName}"
        plugin-dispatcher = "pekko.actor.default-dispatcher"
      }
    """)

  sealed trait Command
  final case class Ping(tag: String, replyTo: ActorRef[String]) extends Command
  case object Crash extends Command

  val PersistentTypeKey: EntityTypeKey[Command] = EntityTypeKey[Command]("persistent-supervision-passivate")
  val SupervisedTypeKey: EntityTypeKey[Command] = EntityTypeKey[Command]("supervised-backoff-passivate")
}

class ClusterShardingPassivationSupervisionSpec
    extends ScalaTestWithActorTestKit(ClusterShardingPassivationSupervisionSpec.config)
    with AnyWordSpecLike
    with LogCapturing {
  import ClusterShardingPassivationSupervisionSpec._

  private val persistentRefs = new ConcurrentHashMap[String, ActorRef[ActorRef[Command]]]()
  private val persistentLifecycle = new ConcurrentHashMap[String, ActorRef[String]]()
  private val persistentPoisonPillSeen = new ConcurrentHashMap[String, ActorRef[String]]()
  private val supervisedRefs = new ConcurrentHashMap[String, ActorRef[ActorRef[Command]]]()
  private val supervisedLifecycle = new ConcurrentHashMap[String, ActorRef[String]]()
  private val supervisedShardCmds = new ConcurrentHashMap[String, ActorRef[ClusterSharding.ShardCommand]]()
  private val persistentShardCmds = new ConcurrentHashMap[String, ActorRef[ClusterSharding.ShardCommand]]()

  private def persistentEntity(ctx: EntityContext[Command]): Behavior[Command] =
    Behaviors.intercept(() =>
      new BehaviorSignalInterceptor[Command] {
        override def aroundSignal(
            actorCtx: TypedActorContext[Command],
            signal: Signal,
            target: BehaviorInterceptor.SignalTarget[Command]): Behavior[Command] = {
          val next = target(actorCtx, signal)
          if (signal == PoisonPill) {
            Option(persistentPoisonPillSeen.get(ctx.entityId)).foreach(_ ! "poisonPillReceived")
          }
          next
        }
      })(Behaviors.setup { actorCtx =>
      Option(persistentRefs.get(ctx.entityId)).foreach(_ ! actorCtx.self)
      persistentShardCmds.put(ctx.entityId, ctx.shard)
      EventSourcedBehavior[Command, String, String](
        PersistenceId(ctx.entityTypeKey.name, ctx.entityId),
        emptyState = "",
        commandHandler = (_, cmd) =>
          cmd match {
            case Ping(tag, replyTo) =>
              Effect.none.thenRun(_ => replyTo ! s"ok:$tag:${actorCtx.self.path.uid}")
            case Crash =>
              throw new RuntimeException("unexpected crash")
          },
        eventHandler = (state, evt) => state + evt)
        .onPersistFailure(SupervisorStrategy.restartWithBackoff(20.millis, 20.millis, 0.0).withLoggingEnabled(false))
        .receiveSignal {
          case (_, RecoveryCompleted) =>
            Option(persistentLifecycle.get(ctx.entityId)).foreach(_ ! "recoveryCompleted")
          case (_, RecoveryFailed(_)) =>
          case (_, PreRestart)        =>
            Option(persistentLifecycle.get(ctx.entityId)).foreach(_ ! "preRestart")
          case (_, PostStop) =>
            Option(persistentLifecycle.get(ctx.entityId)).foreach(_ ! "postStop")
        }
    })

  private def supervisedEntity(ctx: EntityContext[Command]): Behavior[Command] =
    Behaviors
      .supervise[Command](Behaviors.setup { actorCtx =>
        Option(supervisedRefs.get(ctx.entityId)).foreach(_ ! actorCtx.self)
        supervisedShardCmds.put(ctx.entityId, ctx.shard)
        Option(supervisedLifecycle.get(ctx.entityId)).foreach(_ ! "started")
        Behaviors
          .receiveMessage[Command] {
            case Ping(tag, replyTo) =>
              replyTo ! s"ok:$tag:${actorCtx.self.path.uid}"
              Behaviors.same
            case Crash =>
              throw new RuntimeException("entity crashed")
          }
          .receiveSignal {
            case (_, PreRestart) =>
              Option(supervisedLifecycle.get(ctx.entityId)).foreach(_ ! "preRestart")
              Behaviors.same
            case (_, PostStop) =>
              Option(supervisedLifecycle.get(ctx.entityId)).foreach(_ ! "postStop")
              Behaviors.same
          }
      })
      .onFailure[RuntimeException](
        SupervisorStrategy.restartWithBackoff(10.seconds, 10.seconds, 0.0).withLoggingEnabled(false))

  "Typed Cluster Sharding passivation under supervision restart" must {

    ClusterSharding(system).init(Entity(PersistentTypeKey)(persistentEntity))
    ClusterSharding(system).init(Entity(SupervisedTypeKey)(supervisedEntity))
    Cluster(system).manager ! Join(Cluster(system).selfMember.address)

    "passivate a recovering EventSourcedBehavior cleanly across recovery failure restart and deliver buffered messages to a new incarnation" in {
      val entityId = "e-recover-fail-passivate"
      val pid = PersistenceId(PersistentTypeKey.name, entityId).id
      val attemptProbe = TestProbe[Int]()
      val refProbe = TestProbe[ActorRef[Command]]()
      val lifecycleProbe = TestProbe[String]()
      val poisonPillProbe = TestProbe[String]()
      val replyProbe = TestProbe[String]()

      val gate1 = Promise[Long]()
      val gate2 = Promise[Long]()
      ControlledRecoveryJournal.configure(pid, List(gate1, gate2), attemptProbe.ref)
      persistentRefs.put(entityId, refProbe.ref)
      persistentLifecycle.put(entityId, lifecycleProbe.ref)
      persistentPoisonPillSeen.put(entityId, poisonPillProbe.ref)

      val entityRef = ClusterSharding(system).entityRefFor(PersistentTypeKey, entityId)
      // Wake up entity; "first" is stashed in the entity's internalStashBuffer while recovering
      entityRef ! Ping("first", replyProbe.ref)
      val firstIncarnation = refProbe.receiveMessage(5.seconds)
      attemptProbe.expectMessage(1)

      // Trigger Shard passivation (sends internal PoisonPill and moves shard state to Passivating)
      persistentShardCmds.get(entityId) ! Passivate(firstIncarnation)
      // Deterministically wait until the recovering entity has received and processed PoisonPill
      // (which also guarantees Shard is already in Passivating state).
      poisonPillProbe.expectMessage("poisonPillReceived")

      // Buffer a follow-up message in Shard while firstIncarnation is passivating
      entityRef ! Ping("after-passivate", replyProbe.ref)

      // Now fail recovery -> triggers onPersistFailure restartWithBackoff
      gate1.failure(new RuntimeException("transient journal failure"))
      lifecycleProbe.expectMessage("preRestart")

      // Wait for second recovery attempt and succeed it
      attemptProbe.expectMessage(2)
      gate2.success(0L)

      lifecycleProbe.expectMessage("recoveryCompleted")
      val firstReply = replyProbe.receiveMessage(5.seconds)
      firstReply shouldBe s"ok:first:${firstIncarnation.path.uid}"
      lifecycleProbe.expectMessage("postStop")
      lifecycleProbe.expectTerminated(firstIncarnation, 5.seconds)

      // Shard must immediately start a brand-new incarnation (even with stop-timeout = off!)
      // and deliver the buffered "after-passivate" message
      val secondIncarnation = refProbe.receiveMessage(5.seconds)
      secondIncarnation should not be firstIncarnation
      attemptProbe.expectMessage(3)
      lifecycleProbe.expectMessage("recoveryCompleted")
      val secondReply = replyProbe.receiveMessage(5.seconds)
      secondReply shouldBe s"ok:after-passivate:${secondIncarnation.path.uid}"
    }

    "passivate a restartWithBackoff-supervised non-persistent entity during backoff and deliver buffered messages to a new incarnation" in {
      val entityId = "e-backoff-passivate"
      val refProbe = TestProbe[ActorRef[Command]]()
      val lifecycleProbe = TestProbe[String]()
      val replyProbe = TestProbe[String]()

      supervisedRefs.put(entityId, refProbe.ref)
      supervisedLifecycle.put(entityId, lifecycleProbe.ref)

      val entityRef = ClusterSharding(system).entityRefFor(SupervisedTypeKey, entityId)
      entityRef ! Ping("warm", replyProbe.ref)
      val firstIncarnation = refProbe.receiveMessage(5.seconds)
      lifecycleProbe.expectMessage("started")
      replyProbe.expectMessage(s"ok:warm:${firstIncarnation.path.uid}")

      // Crash the entity so it enters the 10s restartWithBackoff window
      entityRef ! Crash
      lifecycleProbe.expectMessage("preRestart")

      // Passivate via Shard while entity is sleeping in backoff (with stop-timeout = off!)
      supervisedShardCmds.get(entityId) ! Passivate(firstIncarnation)

      // Must terminate promptly (well under the 10s backoff) instead of hanging forever
      lifecycleProbe.expectTerminated(firstIncarnation, 5.seconds)

      // Follow-up message starts a fresh incarnation and succeeds immediately
      entityRef ! Ping("recovered", replyProbe.ref)
      val secondIncarnation = refProbe.receiveMessage(5.seconds)
      secondIncarnation should not be firstIncarnation
      lifecycleProbe.expectMessage("started")
      replyProbe.expectMessage(s"ok:recovered:${secondIncarnation.path.uid}")
    }
  }
}
