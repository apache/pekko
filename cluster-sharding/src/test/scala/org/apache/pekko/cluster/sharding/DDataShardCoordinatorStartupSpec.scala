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

import com.typesafe.config.ConfigFactory

import org.apache.pekko
import pekko.actor.{ Actor, ActorRef, Props }
import pekko.cluster.Cluster
import pekko.cluster.MemberStatus
import pekko.cluster.ddata.{ LWWRegister, LWWRegisterKey, Replicator, SelfUniqueAddress }
import pekko.cluster.sharding.ShardCoordinator.Internal._
import pekko.cluster.sharding.ShardCoordinator.ShardAllocationStrategy
import pekko.cluster.sharding.ShardRegion.ShardId
import pekko.cluster.sharding.internal.{
  RememberEntitiesCoordinatorStore,
  RememberEntitiesProvider,
  RememberEntitiesShardStore
}
import pekko.testkit.{ PekkoSpec, TestActorRef, TestProbe, WithLogCapturing }

object DDataShardCoordinatorStartupSpec {
  val config = ConfigFactory.parseString("""
      pekko.loglevel = DEBUG
      pekko.loggers = ["org.apache.pekko.testkit.SilenceAllTestEventListener"]
      pekko.actor.provider = "cluster"
      pekko.remote.classic.netty.tcp.port = 0
      pekko.remote.artery.canonical.port = 0
      pekko.remote.artery.canonical.hostname = "127.0.0.1"
      pekko.cluster.sharding.state-store-mode = ddata
      pekko.cluster.sharding.remember-entities = on
      pekko.cluster.sharding.verbose-debug-logging = on
    """)

  class ForwardingStore(probe: ActorRef) extends Actor {
    override def receive: Receive = {
      case msg => probe.tell(msg, sender())
    }
  }

  class ProbeRememberEntitiesProvider(coordStoreProbe: ActorRef) extends RememberEntitiesProvider {
    override def shardStoreProps(shardId: ShardId): Props = Props(new Actor {
      override def receive: Receive = {
        case RememberEntitiesShardStore.GetEntities =>
          sender() ! RememberEntitiesShardStore.RememberedEntities(Set.empty)
      }
    })
    override def coordinatorStoreProps(): Props = Props(new ForwardingStore(coordStoreProbe))
  }
}

class DDataShardCoordinatorStartupSpec
    extends PekkoSpec(DDataShardCoordinatorStartupSpec.config)
    with WithLogCapturing {
  import DDataShardCoordinatorStartupSpec._

  private var idx = 0
  private def nextTypeName(prefix: String): String = {
    idx += 1
    s"$prefix-$idx"
  }

  override def atStartup(): Unit = {
    val cluster = Cluster(system)
    cluster.join(cluster.selfAddress)
    awaitAssert(cluster.readView.members.count(_.status == MemberStatus.Up) should ===(1))
  }

  private def singleRegionStrategy(region: ActorRef): ShardAllocationStrategy =
    new ShardAllocationStrategy {
      override def allocateShard(
          requester: ActorRef,
          shardId: ShardId,
          currentShardAllocations: Map[ActorRef, scala.collection.immutable.IndexedSeq[ShardId]]): Future[ActorRef] =
        Future.successful(region)
      override def rebalance(
          currentShardAllocations: Map[ActorRef, scala.collection.immutable.IndexedSeq[ShardId]],
          rebalanceInProgress: Set[ShardId]): Future[Set[ShardId]] =
        Future.successful(Set.empty)
    }

  private def createCoordinator(
      typeName: String,
      replicatorProbe: TestProbe,
      coordStoreProbe: TestProbe,
      region: ActorRef): TestActorRef[DDataShardCoordinator] = {
    val settings = ClusterShardingSettings(system).withRememberEntities(true)
    TestActorRef[DDataShardCoordinator](
      Props(
        new DDataShardCoordinator(
          typeName = typeName,
          settings = settings,
          allocationStrategy = singleRegionStrategy(region),
          replicator = replicatorProbe.ref,
          majorityMinCap = 1,
          rememberEntitiesStoreProvider = Some(new ProbeRememberEntitiesProvider(coordStoreProbe.ref)))))
  }

  private def respondWithState(
      replicatorProbe: TestProbe,
      typeName: String,
      loadedState: State): Unit = {
    implicit val selfUniqueAddress: SelfUniqueAddress = SelfUniqueAddress(Cluster(system).selfUniqueAddress)
    val getReq = replicatorProbe.expectMsgType[Replicator.Get[LWWRegister[State]]]
    val key = LWWRegisterKey[State](s"${typeName}CoordinatorState")
    getReq.key should ===(key)
    replicatorProbe.reply(Replicator.GetSuccess(key, getReq.request)(LWWRegister(selfUniqueAddress, loadedState)))
  }

  private def completeDDataAndRememberUpdate(
      replicatorProbe: TestProbe,
      coordStoreProbe: TestProbe,
      expectedShard: ShardId): Unit = {
    val updateReq = replicatorProbe.expectMsgType[Replicator.Update[LWWRegister[State]]]
    replicatorProbe.reply(Replicator.UpdateSuccess(updateReq.key, updateReq.request))
    coordStoreProbe.expectMsg(RememberEntitiesCoordinatorStore.AddShard(expectedShard))
    coordStoreProbe.reply(RememberEntitiesCoordinatorStore.UpdateDone(expectedShard))
  }

  "DDataShardCoordinator remembered shard startup merging" must {

    "retain RememberedShards arriving during waitingForStateInitialized and allocate them once initialized" in {
      val typeName = nextTypeName("ddata-waiting-init")
      val replicatorProbe = TestProbe()
      val coordStoreProbe = TestProbe()
      val regionProbe = TestProbe()

      val coord = createCoordinator(typeName, replicatorProbe, coordStoreProbe, regionProbe.ref)
      try {
        coordStoreProbe.expectMsg(RememberEntitiesCoordinatorStore.GetShards)

        // Load non-empty initial DData state (shard "1" already allocated to regionProbe) -> enters waitingForStateInitialized
        val loadedState = State(
          shards = Map("1" -> regionProbe.ref),
          regions = Map(regionProbe.ref -> Vector("1")),
          unallocatedShards = Set.empty,
          rememberEntities = true)
        respondWithState(replicatorProbe, typeName, loadedState)

        // RememberedShards arrives while in waitingForStateInitialized (before StateInitialized)
        coordStoreProbe.reply(RememberEntitiesCoordinatorStore.RememberedShards(Set("1", "2")))

        // Register region once active and verify state.unallocatedShards kept "2" (and excluded "1")
        coord.underlyingActor.state.unallocatedShards should ===(Set("2"))

        // Trigger StateInitialized and register region so GetShardHome("2") proceeds to allocation
        coord ! StateInitialized
        regionProbe.expectMsg(HostShard("1"))
        regionProbe.reply(ShardStarted("1"))

        coord.tell(Register(regionProbe.ref), regionProbe.ref)
        regionProbe.expectMsg(RegisterAck(coord))
        regionProbe.expectMsgType[ShardHomes]

        completeDDataAndRememberUpdate(replicatorProbe, coordStoreProbe, "2")
        regionProbe.expectMsg(HostShard("2"))
        regionProbe.reply(ShardStarted("2"))
      } finally {
        system.stop(coord)
      }
    }

    "merge RememberedShards arriving before GetSuccess against loadedState without losing unallocatedShards or duplicating allocated shards" in {
      val typeName = nextTypeName("ddata-before-init")
      val replicatorProbe = TestProbe()
      val coordStoreProbe = TestProbe()
      val regionProbe = TestProbe()

      val coord = createCoordinator(typeName, replicatorProbe, coordStoreProbe, regionProbe.ref)
      try {
        // RememberedShards arrives FIRST while coordinator is still in waitingForInitialState
        coordStoreProbe.expectMsg(RememberEntitiesCoordinatorStore.GetShards)
        coordStoreProbe.reply(RememberEntitiesCoordinatorStore.RememberedShards(Set("1", "2")))

        // DData GetSuccess arrives with "1" already allocated and "3" already unallocated
        val loadedState = State(
          shards = Map("1" -> regionProbe.ref),
          regions = Map(regionProbe.ref -> Vector("1")),
          unallocatedShards = Set("3"),
          rememberEntities = true)
        respondWithState(replicatorProbe, typeName, loadedState)

        // Must preserve "3" from loadedState, add "2" from rememberedShards, and NOT include already-allocated "1"
        coord.underlyingActor.state.shards should ===(Map("1" -> regionProbe.ref))
        coord.underlyingActor.state.unallocatedShards should ===(Set("2", "3"))
      } finally {
        system.stop(coord)
      }
    }

    "merge RememberedShards arriving after activation and allocate unallocated shards" in {
      val typeName = nextTypeName("ddata-after-active")
      val replicatorProbe = TestProbe()
      val coordStoreProbe = TestProbe()
      val regionProbe = TestProbe()

      val coord = createCoordinator(typeName, replicatorProbe, coordStoreProbe, regionProbe.ref)
      try {
        coordStoreProbe.expectMsg(RememberEntitiesCoordinatorStore.GetShards)

        val loadedState = State(
          shards = Map("1" -> regionProbe.ref),
          regions = Map(regionProbe.ref -> Vector("1")),
          unallocatedShards = Set.empty,
          rememberEntities = true)
        respondWithState(replicatorProbe, typeName, loadedState)

        coord ! StateInitialized
        regionProbe.expectMsg(HostShard("1"))
        regionProbe.reply(ShardStarted("1"))

        coord.tell(Register(regionProbe.ref), regionProbe.ref)
        regionProbe.expectMsg(RegisterAck(coord))
        regionProbe.expectMsgType[ShardHomes]

        // RememberedShards arrives after coordinator is already active
        coordStoreProbe.reply(RememberEntitiesCoordinatorStore.RememberedShards(Set("1", "2")))
        completeDDataAndRememberUpdate(replicatorProbe, coordStoreProbe, "2")
        regionProbe.expectMsg(HostShard("2"))
        regionProbe.reply(ShardStarted("2"))
        coord.underlyingActor.state.unallocatedShards should ===(Set.empty[ShardId])
      } finally {
        system.stop(coord)
      }
    }
  }
}
