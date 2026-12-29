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

import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.Promise
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.actor.{ Actor, ActorRef, ActorSystem, CoordinatedShutdown, PoisonPill, Props }
import pekko.cluster.Cluster
import pekko.cluster.ClusterEvent.MemberRemoved
import pekko.cluster.MemberStatus
import pekko.cluster.sharding.ShardCoordinator.Internal.{ GetShardHome, RegisterAck, RegisterProxy }
import pekko.cluster.sharding.ShardRegion.{ CurrentRegions, GetCurrentRegions, GetShardRegionStatus, ShardRegionStatus }
import pekko.testkit.{ PekkoSpec, TestProbe, WithLogCapturing }

import com.typesafe.config.ConfigFactory

object ShardRegionCoordinatorHandoverSpec {
  private val config = ConfigFactory.parseString("""
    pekko.loglevel = DEBUG
    pekko.loggers = ["org.apache.pekko.testkit.SilenceAllTestEventListener"]
    pekko.actor.provider = "cluster"
    pekko.remote.classic.netty.tcp.hostname = "127.0.0.1"
    pekko.remote.classic.netty.tcp.port = 0
    pekko.remote.artery.canonical.hostname = "127.0.0.1"
    pekko.remote.artery.canonical.port = 0
    pekko.remote.log-remote-lifecycle-events = off
    pekko.cluster.roles = ["coord"]
    pekko.cluster.jmx.enabled = off
    pekko.cluster.sharding.retry-interval = 200ms
    pekko.coordinated-shutdown.terminate-actor-system = off
    pekko.coordinated-shutdown.run-by-actor-system-terminate = off
    pekko.coordinated-shutdown.phases.cluster-exiting.timeout = 20s
  """)

  private val extractEntityId: ShardRegion.ExtractEntityId = {
    case (shardId: String, entityId: String) => (entityId, (shardId, entityId))
  }

  private val extractShardId: ShardRegion.ExtractShardId = {
    case (shardId: String, _) => shardId
    case _                    => throw new IllegalArgumentException()
  }

  final case class CoordQuery(coordinatorName: String, senderRef: ActorRef)
  final case class CoordRegisterProxy(coordinatorName: String, proxy: ActorRef)
  final case class CoordGetShardHome(coordinatorName: String, shardId: String)
  final case class SendLateAckAndQuery(target: ActorRef, replyTo: ActorRef)

  class StubCoordinator(name: String, probe: ActorRef, ackEnabled: AtomicBoolean) extends Actor {
    override def receive: Receive = {
      case RegisterProxy(proxy) =>
        probe ! CoordRegisterProxy(name, proxy)
        if (ackEnabled.get()) {
          proxy ! RegisterAck(self)
        }
      case GetCurrentRegions =>
        probe ! CoordQuery(name, sender())
        sender() ! CurrentRegions(Set(Cluster(context.system).selfAddress))
      case GetShardHome(shardId) =>
        probe ! CoordGetShardHome(name, shardId)
      case SendLateAckAndQuery(target, replyTo) =>
        target ! RegisterAck(self)
        target.tell(GetCurrentRegions, replyTo)
    }
  }
}

class ShardRegionCoordinatorHandoverSpec
    extends PekkoSpec(ShardRegionCoordinatorHandoverSpec.config)
    with WithLogCapturing {
  import ShardRegionCoordinatorHandoverSpec._

  private val sysA = system
  private val sysB = ActorSystem(system.name, system.settings.config)

  override def beforeTermination(): Unit = {
    shutdown(sysB)
  }

  "ShardRegion coordinator handover" must {

    "discover successor while old host is exiting, reject late departing ack, and keep live binding on MemberRemoved" in {
      val exitingGate = Promise[Done]()
      CoordinatedShutdown(sysA).addTask(CoordinatedShutdown.PhaseClusterExiting, "hold-exiting-for-test") { () =>
        exitingGate.future
      }

      try {
        Cluster(sysA).join(Cluster(sysA).selfAddress)
        awaitAssert(Cluster(sysA).selfMember.status should ===(MemberStatus.Up), 5.seconds)

        Cluster(sysB).join(Cluster(sysA).selfAddress)
        awaitAssert {
          Cluster(sysA).state.members.count(_.status == MemberStatus.Up) should ===(2)
          Cluster(sysB).state.members.count(_.status == MemberStatus.Up) should ===(2)
        }

        val coordAProbe = TestProbe()(sysA)
        val coordBProbe = TestProbe()(sysB)
        val ackA = new AtomicBoolean(true)
        val ackB = new AtomicBoolean(false)

        val coordA = sysA.actorOf(Props(new StubCoordinator("A", coordAProbe.ref, ackA)), "handover-coord")
        val coordB = sysB.actorOf(Props(new StubCoordinator("B", coordBProbe.ref, ackB)), "handover-coord")

        val settings = ClusterShardingSettings(sysB).withRole("coord")
        val proxy = sysB.actorOf(
          ShardRegion.proxyProps(
            typeName = "HandoverType",
            dataCenter = None,
            settings = settings,
            coordinatorPath = "/user/handover-coord",
            extractEntityId = extractEntityId,
            extractShardId = extractShardId),
          "handover-proxy")

        // Initial steady state: proxy binds to oldest Up coordinator A
        val proxySeenByA = coordAProbe.expectMsgType[CoordRegisterProxy].proxy
        val queryProbe = TestProbe()(sysB)
        awaitAssert {
          proxy.tell(GetCurrentRegions, queryProbe.ref)
          queryProbe.expectMsg(CurrentRegions(Set(Cluster(sysA).selfAddress)))
        }
        coordAProbe.fishForMessage(3.seconds) {
          case CoordQuery("A", _) => true
          case _                  => false
        }

        // Start graceful shutdown of A; gate holds A in Exiting before removal
        Cluster(sysA).leave(Cluster(sysA).selfAddress)
        awaitAssert {
          val statusOnB =
            Cluster(sysB).state.members.find(_.uniqueAddress == Cluster(sysA).selfUniqueAddress).map(_.status)
          statusOnB should ===(Some(MemberStatus.Exiting))
        }

        // 1. While A is Leaving/Exiting and B has not acked yet, proxy keeps A usable AND probes successor B
        proxy.tell(GetCurrentRegions, queryProbe.ref)
        queryProbe.expectMsg(CurrentRegions(Set(Cluster(sysA).selfAddress)))

        // Buffer a message to an unknown shard while still on departing A
        val entityProbe = TestProbe()(sysB)
        proxy.tell(("s1", "e1"), entityProbe.ref)
        coordAProbe.fishForMessage(3.seconds) {
          case CoordGetShardHome("A", "s1") => true
          case _                            => false
        }

        // Proxy must proactively probe successor B before A is removed
        coordBProbe.fishForMessage(5.seconds) {
          case CoordRegisterProxy("B", p) if p == proxy => true
          case _                                        => false
        }

        // 2. A fresh proxy started during handover that receives an ack from departing A first
        //    must keep probing successor B and switch when B acks
        val secondProxy = sysB.actorOf(
          ShardRegion.proxyProps(
            typeName = "HandoverType",
            dataCenter = None,
            settings = settings,
            coordinatorPath = "/user/handover-coord",
            extractEntityId = extractEntityId,
            extractShardId = extractShardId),
          "handover-proxy-2")
        coordAProbe.fishForMessage(3.seconds) {
          case CoordRegisterProxy("A", p) if p.path.name == secondProxy.path.name => true
          case _                                                                  => false
        }
        awaitAssert {
          secondProxy.tell(GetCurrentRegions, queryProbe.ref)
          queryProbe.expectMsg(CurrentRegions(Set(Cluster(sysA).selfAddress)))
        }

        // 3. Now successor B becomes ready and acknowledges both proxies
        ackB.set(true)
        // Buffered shard "s1" on original proxy must immediately be looked up on B upon accepting B's binding
        coordBProbe.fishForMessage(5.seconds) {
          case CoordGetShardHome("B", "s1") => true
          case _                            => false
        }
        awaitAssert {
          proxy.tell(GetCurrentRegions, queryProbe.ref)
          queryProbe.expectMsg(CurrentRegions(Set(Cluster(sysB).selfAddress)))
        }
        awaitAssert {
          secondProxy.tell(GetCurrentRegions, queryProbe.ref)
          queryProbe.expectMsg(CurrentRegions(Set(Cluster(sysB).selfAddress)))
        }

        // 4. Late RegisterAck from departing host A (sent over remoting) must NOT displace confirmed successor B
        val lateAckQueryProbe = TestProbe()(sysA)
        coordA ! SendLateAckAndQuery(proxySeenByA, lateAckQueryProbe.ref)
        lateAckQueryProbe.expectMsg(5.seconds, CurrentRegions(Set(Cluster(sysB).selfAddress)))

        // 5. Release exiting gate so MemberRemoved(A) is delivered to sysB.
        //    Disable ackB so any spurious clearing of coordinator cannot hide behind re-registration.
        val removedProbe = TestProbe()(sysB)
        Cluster(sysB).subscribe(removedProbe.ref, classOf[MemberRemoved])
        ackB.set(false)
        exitingGate.trySuccess(Done)
        removedProbe.fishForMessage(10.seconds) {
          case MemberRemoved(m, _) if m.uniqueAddress == Cluster(sysA).selfUniqueAddress => true
          case _                                                                         => false
        }
        Cluster(sysB).unsubscribe(removedProbe.ref)

        // Live binding to B must remain intact across MemberRemoved(A) (no empty CurrentRegions gap)
        proxy.tell(GetCurrentRegions, queryProbe.ref)
        queryProbe.expectMsg(CurrentRegions(Set(Cluster(sysB).selfAddress)))
        secondProxy.tell(GetCurrentRegions, queryProbe.ref)
        queryProbe.expectMsg(CurrentRegions(Set(Cluster(sysB).selfAddress)))

        // 6. Normal recovery path remains if the bound coordinator B itself terminates
        coordB ! PoisonPill
        awaitAssert {
          proxy.tell(GetShardRegionStatus, queryProbe.ref)
          queryProbe.expectMsgType[ShardRegionStatus].registeredWithCoordinator should ===(false)
        }
      } finally {
        exitingGate.trySuccess(Done)
      }
    }
  }
}
