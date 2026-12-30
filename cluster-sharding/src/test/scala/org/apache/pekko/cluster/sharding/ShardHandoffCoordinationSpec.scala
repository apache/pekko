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

package org.apache.pekko.cluster.sharding

import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._

import com.typesafe.config.ConfigFactory

import org.apache.pekko
import pekko.actor.{ Actor, ActorIdentity, ActorRef, DeadLetter, Dropped, Identify, PoisonPill, Props }
import pekko.cluster.Cluster
import pekko.cluster.ClusterEvent
import pekko.cluster.MemberStatus
import pekko.cluster.sharding.ShardCoordinator.Internal._
import pekko.cluster.sharding.ShardCoordinator.ShardAllocationStrategy
import pekko.cluster.sharding.ShardRegion.{ ShardId, ShardInitialized }
import pekko.cluster.sharding.internal.{
  RememberEntitiesCoordinatorStore,
  RememberEntitiesProvider,
  RememberEntitiesShardStore,
  RememberEntityStarterManager
}
import pekko.coordination.lease.{ LeaseUsageSettings, TestLease, TestLeaseExt }
import pekko.testkit.{ EventFilter, PekkoSpec, TestProbe, WithLogCapturing }

object ShardHandoffCoordinationSpec {

  val config = ConfigFactory.parseString("""
      pekko.loglevel = DEBUG
      pekko.loggers = ["org.apache.pekko.testkit.SilenceAllTestEventListener"]
      pekko.actor.provider = "cluster"
      pekko.remote.classic.netty.tcp.port = 0
      pekko.remote.artery.canonical.port = 0
      pekko.remote.artery.canonical.hostname = "127.0.0.1"
      pekko.cluster.sharding.distributed-data.durable.keys = []
      pekko.cluster.sharding.verbose-debug-logging = on
      pekko.cluster.sharding.fail-on-invalid-entity-state-transition = on
      test-lease {
        lease-class = org.apache.pekko.coordination.lease.TestLease
        heartbeat-interval = 1s
        heartbeat-timeout = 120s
        lease-operation-timeout = 3s
      }
    """)

  final case class EntityEnvelope(entityId: String, msg: Any)
  case object ControlledStop
  case object AllowStop
  final case class StopReceived(entity: ActorRef)

  val extractEntityId: ShardRegion.ExtractEntityId = {
    case EntityEnvelope(id, payload) => (id, payload)
  }

  val extractShardId: ShardRegion.ExtractShardId = {
    case EntityEnvelope(id, _) => id
    case _                     => throw new IllegalArgumentException()
  }

  class ControlledStopEntity(probe: ActorRef) extends Actor {
    override def receive: Receive = {
      case ControlledStop =>
        probe ! StopReceived(self)
      case AllowStop =>
        context.stop(self)
      case msg =>
        sender() ! s"ack:$msg"
    }
  }

  class PendingGetEntitiesStore(probe: ActorRef) extends Actor {
    override def receive: Receive = {
      case RememberEntitiesShardStore.GetEntities =>
        probe ! self
    }
  }

  class TestRememberProvider(shardStoreProbe: ActorRef) extends RememberEntitiesProvider {
    override def shardStoreProps(shardId: ShardId): Props = Props(new PendingGetEntitiesStore(shardStoreProbe))
    override def coordinatorStoreProps(): Props = Props(new Actor {
      override def receive: Receive = {
        case RememberEntitiesCoordinatorStore.GetShards =>
          sender() ! RememberEntitiesCoordinatorStore.RememberedShards(Set.empty)
        case RememberEntitiesCoordinatorStore.AddShard(shardId) =>
          sender() ! RememberEntitiesCoordinatorStore.UpdateDone(shardId)
      }
    })
  }

  class TestCoordinator(
      override val typeName: String,
      settings: ClusterShardingSettings,
      allocationStrategy: ShardAllocationStrategy)
      extends ShardCoordinator(settings, allocationStrategy) {
    override def receive: Receive = active
    override def update[E <: DomainEvent](evt: E)(f: E => Unit): Unit = f(evt)
    override protected def unstashOneGetShardHomeRequest(): Unit = ()
  }
}

class ShardHandoffCoordinationSpec extends PekkoSpec(ShardHandoffCoordinationSpec.config) with WithLogCapturing {
  import ShardHandoffCoordinationSpec._

  private val testLeaseExt = TestLeaseExt(system)
  private var typeCounter = 0
  private def nextTypeName(prefix: String): String = {
    typeCounter += 1
    s"$prefix-$typeCounter"
  }

  override def atStartup(): Unit = {
    val cluster = Cluster(system)
    cluster.join(cluster.selfAddress)
    awaitAssert(cluster.readView.members.count(_.status == MemberStatus.Up) should ===(1))
  }

  private def settingsWith(overrides: String): ClusterShardingSettings =
    ClusterShardingSettings(
      ConfigFactory.parseString(overrides).withFallback(system.settings.config.getConfig("pekko.cluster.sharding")))

  private def startDirectShard(
      typeName: String,
      shardId: ShardId,
      entityProps: String => Props,
      settings: ClusterShardingSettings,
      handOffStopMessage: Any = ControlledStop,
      rememberProvider: Option[RememberEntitiesProvider] = None,
      starterManager: ActorRef = system.deadLetters): ActorRef = {
    system.actorOf(
      Shard.props(
        typeName = typeName,
        shardId = shardId,
        entityProps = entityProps,
        settings = settings,
        extractEntityId = extractEntityId,
        extractShardId = extractShardId,
        handOffStopMessage = handOffStopMessage,
        rememberEntitiesProvider = rememberProvider,
        rememberEntityStarterManager = starterManager))
  }

  private def startDirectRegion(
      typeName: String,
      entityProps: String => Props,
      settings: ClusterShardingSettings,
      coordinatorProbe: ActorRef,
      handOffStopMessage: Any = ControlledStop): ActorRef = {
    val region = system.actorOf(
      ShardRegion.props(
        typeName = typeName,
        entityProps = entityProps,
        settings = settings,
        coordinatorPath = "/user/unused-coordinator",
        extractEntityId = extractEntityId,
        extractShardId = extractShardId,
        handOffStopMessage = handOffStopMessage,
        rememberEntitiesProvider = None))
    region ! RegisterAck(coordinatorProbe)
    region
  }

  "Shard handoff and lease coordination" must {

    "notify all handoff requesters when a second HandOff arrives while HandOffStopper is active" in {
      val typeName = nextTypeName("multi-handoff")
      val stopProbe = TestProbe()
      val settings = settingsWith("handoff-timeout = 20s")
      val shard = startDirectShard(
        typeName,
        "1",
        _ => Props(new ControlledStopEntity(stopProbe.ref)),
        settings)
      val shardTermProbe = TestProbe()
      shardTermProbe.watch(shard)

      val client = TestProbe()
      shard.tell(EntityEnvelope("1", "hello"), client.ref)
      client.expectMsg("ack:hello")

      val worker1 = TestProbe()
      val worker2 = TestProbe()
      val unhandledProbe = TestProbe()
      system.eventStream.subscribe(unhandledProbe.ref, classOf[pekko.actor.UnhandledMessage])
      try {
        shard.tell(HandOff("1"), worker1.ref)
        val entity = stopProbe.expectMsgType[StopReceived].entity

        // Simulate a second RebalanceWorker sending HandOff after the first timed out
        shard.tell(HandOff("1"), worker2.ref)
        unhandledProbe.expectNoMessage(200.millis)

        entity ! AllowStop
        worker1.expectMsg(ShardStopped("1"))
        worker2.expectMsg(ShardStopped("1"))
        shardTermProbe.expectTerminated(shard)
      } finally {
        system.eventStream.unsubscribe(unhandledProbe.ref)
      }
    }

    "stop immediately on LeaseLost while awaiting remembered entities without starting entities" in {
      val typeName = nextTypeName("lease-lost-remembered")
      val leaseName = s"lease-$typeName"
      val settings = settingsWith("remember-entities = on\nwaiting-for-state-timeout = 30s")
        .withLeaseSettings(new LeaseUsageSettings("test-lease", 2.seconds).withLeaseName(leaseName))
      val storeProbe = TestProbe()
      val starterProbe = TestProbe()
      val parentProbe = TestProbe()
      val parent = system.actorOf(Props(new Actor {
        val shard = context.actorOf(
          Shard.props(
            typeName = typeName,
            shardId = "1",
            entityProps = _ => Props(new ControlledStopEntity(TestProbe().ref)),
            settings = settings,
            extractEntityId = extractEntityId,
            extractShardId = extractShardId,
            handOffStopMessage = PoisonPill,
            rememberEntitiesProvider = Some(new TestRememberProvider(storeProbe.ref)),
            rememberEntityStarterManager = starterProbe.ref),
          "1")
        parentProbe.ref ! shard

        override def receive: Receive = {
          case msg => parentProbe.ref ! msg
        }
      }))

      val shard = parentProbe.expectMsgType[ActorRef]
      val termProbe = TestProbe()
      termProbe.watch(shard)
      val lease = awaitAssert(testLeaseExt.getTestLease(s"$leaseName-1"))
      lease.initialPromise.success(true)

      // Wait until Shard enters awaitingRememberedEntities and sends GetEntities to store
      val store = storeProbe.expectMsgType[ActorRef]
      store should not be null

      // Trigger LeaseLost while Shard is waiting for remembered entities
      EventFilter.error(start = s"$typeName: Shard id [1] lease lost", occurrences = 1).intercept {
        lease.getCurrentCallback().apply(None)
        // Shard must terminate immediately without waiting for waiting-for-state-timeout
        // and without emitting ShardInitialized or StartEntities
        termProbe.expectTerminated(shard, 2.seconds)
      }
      parentProbe.expectNoMessage(200.millis)
      starterProbe.expectNoMessage(200.millis)
      system.stop(parent)
    }

    "leave remembered entities to the replacement when the store replies after handoff" in {
      val typeName = nextTypeName("late-remembered")
      val leaseName = s"lease-$typeName"
      val settings = settingsWith("remember-entities = on\nwaiting-for-state-timeout = 30s\nhandoff-timeout = 30s")
        .withLeaseSettings(new LeaseUsageSettings("test-lease", 2.seconds).withLeaseName(leaseName))
      val remembered = RememberEntitiesShardStore.RememberedEntities(Set("1", "2"))
      val storeProbe = TestProbe()
      val starterProbe = TestProbe()
      val parentProbe = TestProbe()

      def startShard(): ActorRef =
        parentProbe.childActorOf(
          Shard.props(
            typeName = typeName,
            shardId = "1",
            entityProps = _ => Props(new ControlledStopEntity(TestProbe().ref)),
            settings = settings,
            extractEntityId = extractEntityId,
            extractShardId = extractShardId,
            handOffStopMessage = PoisonPill,
            rememberEntitiesProvider = Some(new TestRememberProvider(storeProbe.ref)),
            rememberEntityStarterManager = starterProbe.ref))

      val shard = startShard()
      val termProbe = TestProbe()
      termProbe.watch(shard)
      val lease = awaitAssert(testLeaseExt.getTestLease(s"$leaseName-1"))
      lease.initialPromise.success(true)
      val store = storeProbe.expectMsgType[ActorRef]

      // keep the shard running after the handoff, so that the late reply reaches it
      val released = Promise[Boolean]()
      lease.setNextReleaseResult(released.future)
      val worker = TestProbe()
      shard.tell(HandOff("1"), worker.ref)
      worker.expectMsg(ShardStopped("1"))

      val deadLetterProbe = TestProbe()
      system.eventStream.subscribe(deadLetterProbe.ref, classOf[DeadLetter])
      try {
        shard.tell(remembered, store)
        deadLetterProbe.fishForMessage() {
          case DeadLetter(Dropped(message, _, _, recipient), _, _) => message == remembered && recipient == shard
          case _: DeadLetter                                       => false
        }
      } finally system.eventStream.unsubscribe(deadLetterProbe.ref)
      starterProbe.expectNoMessage(100.millis)
      parentProbe.expectNoMessage(100.millis)

      released.success(true)
      termProbe.expectTerminated(shard)

      val replacement = startShard()
      val replacementStore = storeProbe.expectMsgType[ActorRef]
      replacement.tell(remembered, replacementStore)
      starterProbe.expectMsg(RememberEntityStarterManager.StartEntities(replacement, "1", Set("1", "2")))
      parentProbe.expectMsg(ShardInitialized("1"))
      system.stop(replacement)
    }

    "stop immediately on LeaseLost while HandOffStopper is active" in {
      val typeName = nextTypeName("lease-lost-stopping")
      val leaseName = s"lease-$typeName"
      val stopProbe = TestProbe()
      val settings = settingsWith("handoff-timeout = 20s")
        .withLeaseSettings(new LeaseUsageSettings("test-lease", 2.seconds).withLeaseName(leaseName))
      val shard = startDirectShard(
        typeName,
        "1",
        _ => Props(new ControlledStopEntity(stopProbe.ref)),
        settings)
      val shardTermProbe = TestProbe()
      shardTermProbe.watch(shard)

      val lease = awaitAssert(testLeaseExt.getTestLease(s"$leaseName-1"))
      lease.initialPromise.success(true)

      val client = TestProbe()
      shard.tell(EntityEnvelope("1", "hello"), client.ref)
      client.expectMsg("ack:hello")

      val worker1 = TestProbe()
      val worker2 = TestProbe()
      shard.tell(HandOff("1"), worker1.ref)
      val entity = stopProbe.expectMsgType[StopReceived].entity
      // separate probe because the order of the Terminated messages from the entity and its parent shard is not guaranteed
      val entityTermProbe = TestProbe()
      entityTermProbe.watch(entity)
      shard.tell(HandOff("1"), worker2.ref)

      EventFilter.error(start = s"$typeName: Shard id [1] lease lost", occurrences = 1).intercept {
        lease.getCurrentCallback().apply(None)
        worker1.expectMsg(ShardStopped("1"))
        worker2.expectMsg(ShardStopped("1"))
        entityTermProbe.expectTerminated(entity)
        shardTermProbe.expectTerminated(shard)
      }
    }

    "complete handoff right away when MemberPreparingForShutdown arrives while HandOffStopper is active" in {
      val typeName = nextTypeName("shutdown-while-stopping")
      val stopProbe = TestProbe()
      val settings = settingsWith("handoff-timeout = 20s")
      val shard = startDirectShard(
        typeName,
        "1",
        _ => Props(new ControlledStopEntity(stopProbe.ref)),
        settings)
      val shardTermProbe = TestProbe()
      shardTermProbe.watch(shard)

      val client = TestProbe()
      shard.tell(EntityEnvelope("1", "hello"), client.ref)
      client.expectMsg("ack:hello")

      val worker1 = TestProbe()
      val worker2 = TestProbe()
      shard.tell(HandOff("1"), worker1.ref)
      stopProbe.expectMsgType[StopReceived]
      shard.tell(HandOff("1"), worker2.ref)

      val preparing = Cluster(system).selfMember.copy(status = MemberStatus.PreparingForShutdown)
      shard ! ClusterEvent.MemberPreparingForShutdown(preparing)

      worker1.expectMsg(ShardStopped("1"))
      worker2.expectMsg(ShardStopped("1"))
      shardTermProbe.expectTerminated(shard)
    }
  }

  "ShardRegion handoff isolation and replacement" must {

    "buffer messages during active handoff and deliver them to replacement shard after old shard terminates" in {
      val typeName = nextTypeName("region-buffer-during-handoff")
      val stopProbe = TestProbe()
      val coordProbe = TestProbe()
      val settings = settingsWith("handoff-timeout = 20s\nretry-interval = 20s")
      val region = startDirectRegion(
        typeName,
        _ => Props(new ControlledStopEntity(stopProbe.ref)),
        settings,
        coordProbe.ref)
      try {
        region.tell(HostShard("1"), coordProbe.ref)
        coordProbe.expectMsg(ShardStarted("1"))

        val client = TestProbe()
        region.tell(EntityEnvelope("1", "first"), client.ref)
        client.expectMsg("ack:first")

        val worker = TestProbe()
        region.tell(BeginHandOff("1"), worker.ref)
        worker.expectMsg(BeginHandOffAck("1"))

        region.tell(HandOff("1"), worker.ref)
        val oldEntity = stopProbe.expectMsgType[StopReceived].entity

        val unhandledProbe = TestProbe()
        system.eventStream.subscribe(unhandledProbe.ref, classOf[pekko.actor.UnhandledMessage])
        try {
          // Simulate coordinator timeout re-announcing this region as shard home while old shard is still stopping
          region.tell(ShardHome("1", region), coordProbe.ref)
          region.tell(EntityEnvelope("1", "second"), client.ref)

          // Must be buffered rather than delivered into the stopping shard
          unhandledProbe.expectNoMessage(200.millis)
          client.expectNoMessage(200.millis)

          // Allow the old shard to finish stopping
          oldEntity ! AllowStop
          worker.expectMsg(ShardStopped("1"))

          // Replacement shard starts automatically and delivers the buffered message
          client.expectMsg("ack:second")
        } finally {
          system.eventStream.unsubscribe(unhandledProbe.ref)
        }
      } finally {
        system.stop(region)
      }
    }

    "start replacement shard after handoff termination when HostShard arrived without buffered messages" in {
      val typeName = nextTypeName("region-hostshard-replacement")
      val stopProbe = TestProbe()
      val coordProbe = TestProbe()
      val settings = settingsWith("handoff-timeout = 20s\nretry-interval = 20s")
      val region = startDirectRegion(
        typeName,
        _ => Props(new ControlledStopEntity(stopProbe.ref)),
        settings,
        coordProbe.ref)
      try {
        region.tell(HostShard("1"), coordProbe.ref)
        coordProbe.expectMsg(ShardStarted("1"))

        val client = TestProbe()
        region.tell(EntityEnvelope("1", "first"), client.ref)
        client.expectMsg("ack:first")

        val idProbe = TestProbe()
        system.actorSelection(region.path / "1").tell(Identify("old"), idProbe.ref)
        val oldShard = idProbe.expectMsgType[ActorIdentity].ref.get
        val shardTermProbe = TestProbe()
        shardTermProbe.watch(oldShard)

        val worker = TestProbe()
        region.tell(BeginHandOff("1"), worker.ref)
        worker.expectMsg(BeginHandOffAck("1"))
        region.tell(HandOff("1"), worker.ref)
        val oldEntity = stopProbe.expectMsgType[StopReceived].entity

        // Re-allocated back to the same region via HostShard with NO buffered client messages
        region.tell(HostShard("1"), coordProbe.ref)
        coordProbe.expectMsg(ShardStarted("1"))

        oldEntity ! AllowStop
        worker.expectMsg(ShardStopped("1"))
        shardTermProbe.expectTerminated(oldShard)

        // Replacement shard must start immediately without needing a retry tick or client message
        awaitAssert({
            system.actorSelection(region.path / "1").tell(Identify("new"), idProbe.ref)
            val newShard = idProbe.expectMsgType[ActorIdentity].ref
            newShard shouldBe defined
            (newShard.get should not).equal(oldShard)
          }, 3.seconds)
      } finally {
        system.stop(region)
      }
    }

    "ignore late ShardInitialized for a shard that is already handing off" in {
      val typeName = nextTypeName("region-late-init")
      val stopProbe = TestProbe()
      val coordProbe = TestProbe()
      val settings = settingsWith("handoff-timeout = 20s\nretry-interval = 20s")
      val region = startDirectRegion(
        typeName,
        _ => Props(new ControlledStopEntity(stopProbe.ref)),
        settings,
        coordProbe.ref)
      try {
        region.tell(HostShard("1"), coordProbe.ref)
        coordProbe.expectMsg(ShardStarted("1"))

        val client = TestProbe()
        region.tell(EntityEnvelope("1", "first"), client.ref)
        client.expectMsg("ack:first")

        val idProbe = TestProbe()
        system.actorSelection(region.path / "1").tell(Identify("old"), idProbe.ref)
        val oldShard = idProbe.expectMsgType[ActorIdentity].ref.get

        val worker = TestProbe()
        region.tell(BeginHandOff("1"), worker.ref)
        worker.expectMsg(BeginHandOffAck("1"))
        region.tell(HandOff("1"), worker.ref)
        val oldEntity = stopProbe.expectMsgType[StopReceived].entity

        val unhandledProbe = TestProbe()
        system.eventStream.subscribe(unhandledProbe.ref, classOf[pekko.actor.UnhandledMessage])
        try {
          region.tell(ShardHome("1", region), coordProbe.ref)
          region.tell(EntityEnvelope("1", "buffered"), client.ref)

          // Simulate a late ShardInitialized from the handing-off shard
          region.tell(ShardInitialized("1"), oldShard)
          unhandledProbe.expectNoMessage(200.millis)

          oldEntity ! AllowStop
          worker.expectMsg(ShardStopped("1"))
          client.expectMsg("ack:buffered")
        } finally {
          system.eventStream.unsubscribe(unhandledProbe.ref)
        }
      } finally {
        system.stop(region)
      }
    }

    "ignore stale ShardInitialized from an old shard so a starting replacement keeps buffering" in {
      val typeName = nextTypeName("region-stale-init-replacement")
      val leaseName = s"lease-$typeName"
      val stopProbe = TestProbe()
      val coordProbe = TestProbe()
      val settings = settingsWith("handoff-timeout = 20s\nretry-interval = 20s")
        .withLeaseSettings(new LeaseUsageSettings("test-lease", 2.seconds).withLeaseName(leaseName))
      val region = startDirectRegion(
        typeName,
        _ => Props(new ControlledStopEntity(stopProbe.ref)),
        settings,
        coordProbe.ref)
      try {
        region.tell(HostShard("1"), coordProbe.ref)
        coordProbe.expectMsg(ShardStarted("1"))

        val lease = awaitAssert(testLeaseExt.getTestLease(s"$leaseName-1"))
        val owner = Cluster(system).selfAddress.hostPort
        lease.probe.expectMsg(TestLease.AcquireReq(owner))
        lease.initialPromise.success(true)

        val client = TestProbe()
        region.tell(EntityEnvelope("1", "first"), client.ref)
        client.expectMsg("ack:first")

        val idProbe = TestProbe()
        system.actorSelection(region.path / "1").tell(Identify("old"), idProbe.ref)
        val oldShard = idProbe.expectMsgType[ActorIdentity].ref.get
        val shardTermProbe = TestProbe()
        shardTermProbe.watch(oldShard)

        val worker = TestProbe()
        region.tell(BeginHandOff("1"), worker.ref)
        worker.expectMsg(BeginHandOffAck("1"))
        region.tell(HandOff("1"), worker.ref)
        val oldEntity = stopProbe.expectMsgType[StopReceived].entity

        // Re-host shard on the same region while old shard is stopping, with replacement blocked on lease
        val replacementLease = scala.concurrent.Promise[Boolean]()
        lease.setNextAcquireResult(replacementLease.future)
        region.tell(HostShard("1"), coordProbe.ref)
        coordProbe.expectMsg(ShardStarted("1"))

        oldEntity ! AllowStop
        worker.expectMsg(ShardStopped("1"))
        shardTermProbe.expectTerminated(oldShard)
        lease.probe.expectMsg(TestLease.ReleaseReq(owner))

        // Wait for replacement shard to start and request the lease
        lease.probe.expectMsg(TestLease.AcquireReq(owner))

        // A stale ShardInitialized from the old shard must NOT clear startingShards for the replacement;
        // if it did, the region would deliver the message directly to the awaitingLease shard (triggering stash).
        // Match EntityEnvelope specifically so an unrelated ShardsUpdated sent by ShardRegion upon starting the
        // replacement shard (when passivation is enabled) does not race with this filter.
        EventFilter.debug(pattern = ".*EntityEnvelope.*while waiting for lease, stashing.*",
          occurrences = 0).intercept {
          region.tell(ShardInitialized("1"), oldShard)
          region.tell(EntityEnvelope("1", "second"), client.ref)
          client.expectNoMessage(200.millis)
        }

        // Once the replacement acquires the lease and initializes, the buffered message is delivered
        replacementLease.success(true)
        client.expectMsg("ack:second")
      } finally {
        system.stop(region)
      }
    }
  }

  "ShardCoordinator rebalance, resend, and graceful shutdown coordination" must {

    "not resend HostShard while a shard is rebalancing" in {
      val typeName = nextTypeName("coord-no-resend-rebal")
      val settings = settingsWith("shard-start-timeout = 500ms\nhandoff-timeout = 5s\nrebalance-interval = 1h")
      val strategy = new ShardAllocationStrategy {
        override def allocateShard(
            requester: ActorRef,
            shardId: ShardId,
            currentShardAllocations: Map[ActorRef, scala.collection.immutable.IndexedSeq[ShardId]]): Future[ActorRef] =
          Future.successful(currentShardAllocations.keys.head)
        override def rebalance(
            currentShardAllocations: Map[ActorRef, scala.collection.immutable.IndexedSeq[ShardId]],
            rebalanceInProgress: Set[ShardId]): Future[Set[ShardId]] =
          Future.successful(Set.empty)
      }
      val coordinator = system.actorOf(Props(new TestCoordinator(typeName, settings, strategy)))
      try {
        val region1 = TestProbe()
        coordinator.tell(Register(region1.ref), region1.ref)
        region1.expectMsg(RegisterAck(coordinator))

        // Allocate shard "1" to region1 and deliberately do NOT send ShardStarted
        coordinator.tell(GetShardHome("1"), region1.ref)
        region1.expectMsg(HostShard("1"))
        region1.expectMsg(ShardHome("1", region1.ref))

        // Start a handoff via StopShards while ResendShardHost timer is still armed
        val stopRequester = TestProbe()
        coordinator.tell(StopShards(Set("1")), stopRequester.ref)
        region1.expectMsg(BeginHandOff("1"))

        // Hold BeginHandOffAck longer than shard-start-timeout (500ms): no ResendShardHost may fire
        region1.expectNoMessage(1.second)

        region1.reply(BeginHandOffAck("1"))
        region1.expectMsg(HandOff("1"))
        region1.reply(ShardStopped("1"))
        stopRequester.expectMsg(ShardStopped("1"))
      } finally {
        system.stop(coordinator)
      }
    }

    "keep a shutting-down region excluded from allocation after a shard handoff timeout and retry remaining shards" in {
      val typeName = nextTypeName("coord-graceful-timeout")
      val settings = settingsWith("handoff-timeout = 1s\nshard-start-timeout = 5s\nrebalance-interval = 1h")
      val region1 = TestProbe()
      val region2 = TestProbe()
      val strategy = new ShardAllocationStrategy {
        override def allocateShard(
            requester: ActorRef,
            shardId: ShardId,
            currentShardAllocations: Map[ActorRef, scala.collection.immutable.IndexedSeq[ShardId]])
            : Future[ActorRef] = {
          // Prefer region1 whenever the coordinator exposes it as an active allocation target
          if (currentShardAllocations.contains(region1.ref)) Future.successful(region1.ref)
          else Future.successful(region2.ref)
        }
        override def rebalance(
            currentShardAllocations: Map[ActorRef, scala.collection.immutable.IndexedSeq[ShardId]],
            rebalanceInProgress: Set[ShardId]): Future[Set[ShardId]] =
          Future.successful(Set.empty)
      }
      val coordinator = system.actorOf(Props(new TestCoordinator(typeName, settings, strategy)))
      try {
        coordinator.tell(Register(region1.ref), region1.ref)
        region1.expectMsg(RegisterAck(coordinator))
        coordinator.tell(Register(region2.ref), region2.ref)
        region2.expectMsg(RegisterAck(coordinator))

        // Allocate shard "1" to region1
        coordinator.tell(GetShardHome("1"), region1.ref)
        region1.expectMsg(HostShard("1"))
        region1.reply(ShardStarted("1"))
        region1.expectMsg(ShardHome("1", region1.ref))

        // Begin graceful shutdown of region1 and let shard "1" handoff time out
        EventFilter.warning(pattern = s".*Shard \\[1\\] deallocation didn't complete within.*",
          occurrences = 1).intercept {
          coordinator.tell(GracefulShutdownReq(region1.ref), region1.ref)
          region1.expectMsg(BeginHandOff("1"))
          region2.expectMsg(BeginHandOff("1"))
          // Deliberately withhold BeginHandOffAck so handoff times out after 1s
        }

        // After the timeout, region1 MUST still be excluded from activeRegions when allocating shard "2"
        coordinator.tell(GetShardHome("2"), region2.ref)
        region2.expectMsg(HostShard("2"))
        region2.reply(ShardStarted("2"))
        region2.expectMsg(ShardHome("2", region2.ref))
        region1.expectNoMessage(150.millis)

        // Next GracefulShutdownReq from region1 must retry timed-out shard "1"
        coordinator.tell(GracefulShutdownReq(region1.ref), region1.ref)
        region1.expectMsg(BeginHandOff("1"))
        region1.reply(BeginHandOffAck("1"))
        region2.expectMsg(BeginHandOff("1"))
        region2.reply(BeginHandOffAck("1"))
        region1.expectMsg(HandOff("1"))
        region1.reply(ShardStopped("1"))
        region2.expectMsg(HostShard("1"))
        region2.reply(ShardStarted("1"))
      } finally {
        system.stop(coordinator)
      }
    }

    "log when graceful shutdown handoff is deferred because a rebalance is already in progress" in {
      val typeName = nextTypeName("coord-graceful-deferred-log")
      val settings = settingsWith("handoff-timeout = 5s\nshard-start-timeout = 5s\nrebalance-interval = 1h")
      val region1 = TestProbe()
      val strategy = new ShardAllocationStrategy {
        override def allocateShard(
            requester: ActorRef,
            shardId: ShardId,
            currentShardAllocations: Map[ActorRef, scala.collection.immutable.IndexedSeq[ShardId]]): Future[ActorRef] =
          Future.successful(region1.ref)
        override def rebalance(
            currentShardAllocations: Map[ActorRef, scala.collection.immutable.IndexedSeq[ShardId]],
            rebalanceInProgress: Set[ShardId]): Future[Set[ShardId]] =
          Future.successful(Set.empty)
      }
      val coordinator = system.actorOf(Props(new TestCoordinator(typeName, settings, strategy)))
      try {
        coordinator.tell(Register(region1.ref), region1.ref)
        region1.expectMsg(RegisterAck(coordinator))

        coordinator.tell(GetShardHome("1"), region1.ref)
        region1.expectMsg(HostShard("1"))
        region1.reply(ShardStarted("1"))
        region1.expectMsg(ShardHome("1", region1.ref))

        // Start a rebalance via StopShards so shard "1" is already in rebalanceInProgress
        val stopRequester = TestProbe()
        coordinator.tell(StopShards(Set("1")), stopRequester.ref)
        region1.expectMsg(BeginHandOff("1"))

        EventFilter
          .info(
            pattern =
              s".*Shutdown handoff for shard \\[1\\] from .* deferred because rebalance is already in progress.*",
            occurrences = 1)
          .intercept {
            coordinator.tell(GracefulShutdownReq(region1.ref), region1.ref)
          }
      } finally {
        system.stop(coordinator)
      }
    }

    "resend HostShard to an active owner when a non-shutdown handoff times out" in {
      val typeName = nextTypeName("coord-rehost-on-timeout")
      val settings = settingsWith("handoff-timeout = 250ms\nshard-start-timeout = 500ms\nrebalance-interval = 1h")
      val region1 = TestProbe()
      val strategy = new ShardAllocationStrategy {
        override def allocateShard(
            requester: ActorRef,
            shardId: ShardId,
            currentShardAllocations: Map[ActorRef, scala.collection.immutable.IndexedSeq[ShardId]]): Future[ActorRef] =
          Future.successful(region1.ref)
        override def rebalance(
            currentShardAllocations: Map[ActorRef, scala.collection.immutable.IndexedSeq[ShardId]],
            rebalanceInProgress: Set[ShardId]): Future[Set[ShardId]] =
          Future.successful(Set.empty)
      }
      val coordinator = system.actorOf(Props(new TestCoordinator(typeName, settings, strategy)))
      try {
        coordinator.tell(Register(region1.ref), region1.ref)
        region1.expectMsg(RegisterAck(coordinator))

        coordinator.tell(GetShardHome("1"), region1.ref)
        region1.expectMsg(HostShard("1"))
        region1.expectMsg(ShardHome("1", region1.ref))
        region1.reply(ShardStarted("1"))

        // Start a non-shutdown handoff (StopShards) and let it time out without acking BeginHandOff
        val stopRequester = TestProbe()
        EventFilter
          .warning(pattern = s".*Shard \\[1\\] deallocation didn't complete within.*", occurrences = 1)
          .intercept {
            coordinator.tell(StopShards(Set("1")), stopRequester.ref)
            region1.expectMsg(BeginHandOff("1"))
          }

        // Since region1 is still active (not shutting down), coordinator must re-send HostShard("1")
        // and re-arm the resend timer until ShardStarted("1") is received.
        region1.expectMsg(HostShard("1"))
        region1.expectMsg(2.seconds, HostShard("1"))
        region1.reply(ShardStarted("1"))
        region1.expectNoMessage(700.millis)
      } finally {
        system.stop(coordinator)
      }
    }
  }
}
