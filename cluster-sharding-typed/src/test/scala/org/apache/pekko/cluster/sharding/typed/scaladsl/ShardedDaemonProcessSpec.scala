/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.cluster.sharding.typed.scaladsl

import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorRef
import pekko.actor.typed.Behavior
import pekko.actor.typed.scaladsl.Behaviors
import pekko.cluster.MemberStatus
import pekko.cluster.ddata.{ Replicator => ClassicReplicator }
import pekko.cluster.ddata.Replicator.ReadAll
import pekko.cluster.ddata.Replicator.ReadMajorityPlus
import pekko.cluster.ddata.typed.scaladsl.DistributedData
import pekko.cluster.ddata.typed.scaladsl.Replicator
import pekko.cluster.sharding.typed.ChangeNumberOfProcesses
import pekko.cluster.sharding.typed.ClusterShardingSettings
import pekko.cluster.sharding.typed.GetNumberOfProcesses
import pekko.cluster.sharding.typed.NumberOfProcesses
import pekko.cluster.sharding.typed.ShardedDaemonProcessContext
import pekko.cluster.sharding.typed.ShardedDaemonProcessSettings
import pekko.cluster.sharding.typed.internal.ShardedDaemonProcessCoordinator
import pekko.cluster.sharding.typed.internal.ShardedDaemonProcessState
import pekko.cluster.sharding.typed.internal.ShardedDaemonProcessStateKey
import pekko.cluster.typed.Cluster
import pekko.cluster.typed.Join
import pekko.pattern.StatusReply

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.ConfigFactory

object ShardedDaemonProcessSpec {
  // single node cluster config
  def config = ConfigFactory.parseString("""
      pekko.actor.provider = cluster

      pekko.remote.classic.netty.tcp.port = 0
      pekko.remote.artery.canonical.port = 0
      pekko.remote.artery.canonical.hostname = 127.0.0.1

      pekko.cluster.jmx.multi-mbeans-in-same-jvm = on
      pekko.cluster.sharding.distributed-data.majority-min-cap = 7
      
      # ping often/start fast for test
      pekko.cluster.sharded-daemon-process.keep-alive-interval = 1s
      pekko.cluster.sharded-daemon-process.keep-alive-throttle-interval = 20ms

      pekko.coordinated-shutdown.terminate-actor-system = off
      pekko.coordinated-shutdown.run-by-actor-system-terminate = off
      """
  )

  object MyActor {
    sealed trait Command
    case object Stop extends Command

    case class Started(id: Int, selfRef: ActorRef[Command])

    def apply(id: Int, probe: ActorRef[Any]): Behavior[Command] = Behaviors.setup { ctx =>
      probe ! Started(id, ctx.self)

      Behaviors.receiveMessage {
        case Stop =>
          Behaviors.stopped
      }
    }

  }

  private object RescaleWorker {
    sealed trait Command
    case object PrepareToStop extends Command
    final case class ArmStop(replyTo: ActorRef[ActorRef[Command]]) extends Command
    case object ReleaseStop extends Command

    final case class Started(id: Int, total: Int, revision: Long, ref: ActorRef[Command])

    def apply(
        process: ShardedDaemonProcessContext,
        started: ActorRef[Started],
        stopRequests: ActorRef[ActorRef[Command]]): Behavior[Command] =
      Behaviors.setup { ctx =>
        started ! Started(process.processNumber, process.totalProcesses, process.revision, ctx.self)
        val waitingForRelease: Behavior[Command] =
          Behaviors.receiveMessage {
            case ReleaseStop => Behaviors.stopped
            case _           => Behaviors.same
          }

        def running(holdStop: Boolean): Behavior[Command] =
          Behaviors.receiveMessage {
            case ArmStop(replyTo) =>
              replyTo ! ctx.self
              running(holdStop = true)
            case PrepareToStop if holdStop =>
              stopRequests ! ctx.self
              waitingForRelease
            case PrepareToStop =>
              Behaviors.stopped
            case ReleaseStop =>
              running(holdStop = false)
          }

        running(holdStop = false)
      }
  }

}

class ShardedDaemonProcessSpec
    extends ScalaTestWithActorTestKit(ShardedDaemonProcessSpec.config)
    with AnyWordSpecLike
    with LogCapturing {

  import ShardedDaemonProcessSpec._

  "The ShardedDaemonProcess" must {

    "have a single node cluster running first" in {
      val probe = createTestProbe()
      Cluster(system).manager ! Join(Cluster(system).selfMember.address)
      probe.awaitAssert({
          Cluster(system).selfMember.status == MemberStatus.Up
        }, 3.seconds)
    }

    "start N actors with unique ids" in {
      val probe = createTestProbe[Any]()
      ShardedDaemonProcess(system).init("a", 5, id => MyActor(id, probe.ref))

      val started = probe.receiveMessages(5)
      started.toSet.size should ===(5)
      probe.expectNoMessage()
    }

    "use the configured scale-state read for a dynamic worker before invoking its factory" in {
      val requests = createTestProbe[Replicator.Command]()
      val started = createTestProbe[Any]()
      val settings = ClusterShardingSettings(system)
      val timeout = 3456.millis

      def check(plus: Int, expected: Replicator.ReadConsistency, stopBeforeStart: Boolean = false): Unit = {
        val invocations = new AtomicInteger()
        val tuning =
          settings.tuningParameters.withWaitingForStateTimeout(timeout).withCoordinatorStateReadMajorityPlus(plus)
        val process = new ShardedDaemonProcessContext {
          override val name = s"worker-read-$plus"
          override val processNumber = 0
          override val totalProcesses = 1
          override val revision = 0L
        }
        val factory = ShardedDaemonProcessState.verifyRevisionBeforeStarting[MyActor.Command](
          context => {
            invocations.incrementAndGet()
            MyActor(context.processNumber, started.ref)
          },
          ShardedDaemonProcessCoordinator.readConsistency(system, settings.withTuningParameters(tuning)),
          requests.ref,
          Some(MyActor.Stop))
        val worker = spawn(factory(process))
        val read = requests.expectMessageType[Replicator.Get[?]]
        read.key should ===(ShardedDaemonProcessStateKey(process.name))
        read.consistency should ===(expected)
        invocations.get() should ===(0)
        if (stopBeforeStart) {
          worker ! MyActor.Stop
          started.expectTerminated(worker)
          invocations.get() should ===(0)
        } else {
          DistributedData(system).replicator ! read
          started.expectMessage(MyActor.Started(0, worker))
          worker ! MyActor.Stop
          started.expectTerminated(worker)
          invocations.get() should ===(1)
        }
      }

      check(2, ReadMajorityPlus(timeout, 2, 7))
      check(Int.MaxValue, ReadAll(timeout))
      check(2, ReadMajorityPlus(timeout, 2, 7), stopBeforeStart = true)

      def checkRejected(label: String,
          response: ShardedDaemonProcessStateKey => Replicator.GetResponse[ShardedDaemonProcessState]): Unit = {
        val invocations = new AtomicInteger()
        val process = new ShardedDaemonProcessContext {
          override val name = s"worker-rejected-$label"
          override val processNumber = 0
          override val totalProcesses = 1
          override val revision = 0L
        }
        val factory = ShardedDaemonProcessState.verifyRevisionBeforeStarting[MyActor.Command](
          context => {
            invocations.incrementAndGet()
            MyActor(context.processNumber, started.ref)
          },
          ShardedDaemonProcessCoordinator.readConsistency(system, settings),
          requests.ref,
          Some(MyActor.Stop))
        val worker = spawn(factory(process))
        val read = requests.expectMessageType[Replicator.Get[ShardedDaemonProcessState]]
        val key = ShardedDaemonProcessStateKey(process.name)
        read.key should ===(key)
        read.replyTo ! response(key)
        started.expectTerminated(worker)
        invocations.get() should ===(0)
      }

      checkRejected("get-failure", key => ClassicReplicator.GetFailure(key, None))
      checkRejected(
        "incomplete",
        key =>
          ClassicReplicator.GetSuccess(key, None)(
            ShardedDaemonProcessState(revision = 0L, numberOfProcesses = 1, completed = false,
              started = Instant.now())))
      checkRejected(
        "size-mismatch",
        key =>
          ClassicReplicator.GetSuccess(key, None)(
            ShardedDaemonProcessState(revision = 0L, numberOfProcesses = 2, completed = true, started = Instant.now())))
      checkRejected(
        "revision-mismatch",
        key =>
          ClassicReplicator.GetSuccess(key, None)(
            ShardedDaemonProcessState(revision = 1L, numberOfProcesses = 1, completed = true, started = Instant.now())))
    }

    "restart actors if they stop" in {
      val probe = createTestProbe[Any]()
      ShardedDaemonProcess(system).init("stop", 2, id => MyActor(id, probe.ref))

      val started = (1 to 2).map(_ => probe.expectMessageType[MyActor.Started]).toSet
      started.foreach(_.selfRef ! MyActor.Stop)

      // periodic ping every 1s makes it restart
      (1 to 2).map(_ => probe.expectMessageType[MyActor.Started](3.seconds))
    }

    "stop the previous worker revision before acknowledging a rescale" in {
      val timeout = 10.seconds
      val cluster = Cluster(system)
      if (cluster.selfMember.status != MemberStatus.Up)
        cluster.manager ! Join(cluster.selfMember.address)
      val _ = createTestProbe[Any]().awaitAssert(cluster.selfMember.status should ===(MemberStatus.Up), timeout)

      val started = createTestProbe[RescaleWorker.Started]()
      val stopRequests = createTestProbe[ActorRef[RescaleWorker.Command]]()
      val terminated = createTestProbe[Any]()
      val state = createTestProbe[NumberOfProcesses]()
      val daemon = ShardedDaemonProcess(system).initWithContext[RescaleWorker.Command](
        "observed-rescale",
        2,
        process => RescaleWorker(process, started.ref, stopRequests.ref),
        ShardedDaemonProcessSettings(system),
        RescaleWorker.PrepareToStop)

      def expectWorkers(count: Int, revision: Long): Seq[RescaleWorker.Started] = {
        val workers = started.receiveMessages(count, timeout)
        workers.map(_.id).toSet should ===((0 until count).toSet)
        workers.map(_.total).toSet should ===(Set(count))
        workers.map(_.revision).toSet should ===(Set(revision))
        workers.map(_.ref).toSet.size should ===(count)
        workers
      }

      def expectStableSize(count: Int, revision: Long): Unit = {
        val _ = state.awaitAssert({
            daemon ! GetNumberOfProcesses(state.ref)
            val current = state.receiveMessage(timeout)
            current.rescaleInProgress should ===(false)
            current.numberOfProcesses should ===(count)
            current.revision should ===(revision)
          }, timeout)
      }

      def rescale(previous: Seq[RescaleWorker.Started], count: Int, revision: Long): Seq[RescaleWorker.Started] = {
        val replies = createTestProbe[Any]()
        val armed = createTestProbe[ActorRef[RescaleWorker.Command]]()
        val previousRefs = previous.map(_.ref).toSet

        try {
          previousRefs.foreach(_ ! RescaleWorker.ArmStop(armed.ref))
          armed.receiveMessages(previousRefs.size, timeout).toSet should ===(previousRefs)

          daemon ! ChangeNumberOfProcesses(count, replies.ref)
          stopRequests.receiveMessages(previousRefs.size, timeout).toSet should ===(previousRefs)
          // Both responses come from the coordinator to the same probe. A premature Ack would arrive first.
          daemon ! GetNumberOfProcesses(replies.ref)
          val inProgress = replies.expectMessageType[NumberOfProcesses](timeout)
          inProgress.rescaleInProgress should ===(true)
        } finally {
          previousRefs.foreach(_ ! RescaleWorker.ReleaseStop)
        }

        replies.expectMessage(timeout, StatusReply.Ack)
        previousRefs.foreach(ref => terminated.expectTerminated(ref, timeout))
        val current = expectWorkers(count, revision)
        current.map(_.ref).toSet.intersect(previousRefs).isEmpty should ===(true)
        expectStableSize(count, revision)
        current
      }

      val initial = expectWorkers(2, 0L)
      expectStableSize(2, 0L)
      val increased = rescale(initial, 3, 1L)
      rescale(increased, 1, 2L).size should ===(1)
    }

    "not run if the role does not match node role" in {
      val probe = createTestProbe[Any]()
      val settings = ShardedDaemonProcessSettings(system).withRole("workers")
      ShardedDaemonProcess(system).init("roles", 3, id => MyActor(id, probe.ref), settings, None)

      probe.expectNoMessage()
    }

  }

  "Coordinator" must {
    "have a single node cluster running first" in {
      val probe = createTestProbe()
      Cluster(system).manager ! Join(Cluster(system).selfMember.address)
      probe.awaitAssert({
          Cluster(system).selfMember.status == MemberStatus.Up
        }, 3.seconds)
    }

    "send keep alive messages to original id scheme when revision is 0" in {
      val shardingProbe = createTestProbe[Any]()
      val settings = ShardedDaemonProcessSettings(system)
      val shardingSettings = ClusterShardingSettings(system)
      val pinger =
        spawn(ShardedDaemonProcessCoordinator(settings, shardingSettings, 3, "throttle-a", shardingProbe.ref))
      // note that StartEntity.apply is actually a ShardingEnvelope wrapping the StartEntity message
      // See ShardedDaemonProcessId for details about entity id format
      shardingProbe.expectMessage(StartEntity("0"))
      shardingProbe.expectMessage(StartEntity("1"))
      shardingProbe.expectMessage(StartEntity("2"))
      shardingProbe.expectMessage(StartEntity("0"))

      testKit.stop(pinger)
    }

    "send keep alive messages with new scheme when revision is > 0" in {
      val name = "throttle-b"
      val key = ShardedDaemonProcessStateKey(name)
      val ddataProbe = createTestProbe[Replicator.UpdateResponse[ShardedDaemonProcessState]]()
      DistributedData(system).replicator.tell(
        Replicator.Update(key, ShardedDaemonProcessState.initialState(2), Replicator.WriteLocal, ddataProbe.ref)(
          state => state.startScalingTo(3).completeScaling()))
      ddataProbe.expectMessageType[Replicator.UpdateSuccess[ShardedDaemonProcessState]]

      val shardingProbe = createTestProbe[Any]()
      val settings = ShardedDaemonProcessSettings(system)
      val shardingSettings = ClusterShardingSettings(system)
      val pinger =
        spawn(ShardedDaemonProcessCoordinator(settings, shardingSettings, 3, name, shardingProbe.ref))
      // note that StartEntity.apply is actually a ShardingEnvelope wrapping the StartEntity message
      // See ShardedDaemonProcessId for details about entity id format
      shardingProbe.expectMessage(StartEntity("1|3|0"))
      shardingProbe.expectMessage(StartEntity("1|3|1"))
      shardingProbe.expectMessage(StartEntity("1|3|2"))
      shardingProbe.expectMessage(StartEntity("1|3|0"))

      testKit.stop(pinger)
    }

    "throttle keep alive messages" in {
      val shardingProbe = createTestProbe[Any]()
      val settings = ShardedDaemonProcessSettings(system).withKeepAliveThrottleInterval(1.second)
      val shardingSettings = ClusterShardingSettings(system)
      val pinger =
        spawn(ShardedDaemonProcessCoordinator(settings, shardingSettings, 3, "throttle-c", shardingProbe.ref))
      // note that StartEntity.apply is actually a ShardingEnvelope wrapping the StartEntity message
      // See ShardedDaemonProcessId for details about entity id format
      shardingProbe.expectMessage(StartEntity("0"))
      shardingProbe.expectNoMessage(100.millis)
      shardingProbe.expectMessage(StartEntity("1"))
      shardingProbe.expectNoMessage(100.millis)
      shardingProbe.expectMessage(StartEntity("2"))
      shardingProbe.expectNoMessage(100.millis)
      shardingProbe.expectMessage(StartEntity("0"))

      testKit.stop(pinger)
    }

  }

  object TagProcessor {
    sealed trait Command
    def apply(tag: String): Behavior[Command] = Behaviors.setup { ctx =>
      // start the processing ...
      ctx.log.debug("Starting processor for tag {}", tag)
      Behaviors.empty
    }
  }

  def docExample(): Unit = {
    // #tag-processing
    val tags = Vector("tag-1", "tag-2", "tag-3")
    ShardedDaemonProcess(system).init("TagProcessors", tags.size, id => TagProcessor(tags(id)))
    // #tag-processing
  }

}
