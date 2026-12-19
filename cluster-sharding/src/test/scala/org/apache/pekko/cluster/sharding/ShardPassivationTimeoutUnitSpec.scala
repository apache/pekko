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

import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.{ Actor, ActorRef, Props, UnhandledMessage }
import pekko.cluster.sharding.ShardCoordinator.Internal.{ HandOff, ShardStopped }
import pekko.cluster.sharding.ShardRegion.{ Passivate, StartEntity, StartEntityAck }
import pekko.testkit.{ ExplicitlyTriggeredScheduler, PekkoSpec, TestProbe }

import com.typesafe.config.ConfigFactory

object ShardPassivationTimeoutUnitSpec {
  private case object Ping
  private case object StopSelf
  private case object IgnoredStop
  private final case class ManualPassivate(stopMsg: Any)
  private final case class Envelope(id: String, payload: Any)
  private final case class Started(id: String, ref: ActorRef)
  private final case class Received(id: String, ref: ActorRef, msg: Any)

  private class ControlledEntity(id: String, probe: ActorRef) extends Actor {
    override def preStart(): Unit = probe ! Started(id, self)

    override def receive: Receive = {
      case Ping =>
        probe ! Received(id, self, Ping)
        sender() ! self
      case ManualPassivate(stopMsg) =>
        probe ! Received(id, self, ManualPassivate(stopMsg))
        context.parent ! Passivate(stopMsg)
      case StopSelf =>
        probe ! Received(id, self, StopSelf)
        context.stop(self)
      case msg =>
        probe ! Received(id, self, msg)
    }
  }

  private val extractEntityId: ShardRegion.ExtractEntityId = {
    case Envelope(id, payload) => (id, payload)
  }

  private val extractShardId: ShardRegion.ExtractShardId = {
    case Envelope(_, _) => "s"
    case StartEntity(_) => "s"
    case other          => throw new IllegalArgumentException(s"Unexpected message: $other")
  }
}

class ShardPassivationTimeoutUnitSpec extends PekkoSpec("""
    pekko.actor.provider = local
    pekko.scheduler.implementation = "org.apache.pekko.testkit.ExplicitlyTriggeredScheduler"
    pekko.cluster.sharding.remember-entities = off
    pekko.cluster.sharding.fail-on-invalid-entity-state-transition = on
    pekko.cluster.sharding.passivation.stop-timeout = 5s
    pekko.cluster.sharding.passivation.strategy = custom-lru
    pekko.cluster.sharding.passivation.custom-lru {
      active-entity-limit = 2
      replacement.policy = least-recently-used
    }
  """) {
  import ShardPassivationTimeoutUnitSpec._

  private class Fixture(
      settings: ClusterShardingSettings = ClusterShardingSettings(system),
      handOffStopMessage: Any = IgnoredStop) {
    val parent, client, entityProbe = TestProbe()
    val shard: ActorRef = parent.childActorOf(
      Props(
        new Shard(
          typeName = "test",
          shardId = "s",
          entityProps = id => Props(new ControlledEntity(id, entityProbe.ref)),
          settings = settings,
          extractEntityId = extractEntityId,
          extractShardId = extractShardId,
          handOffStopMessage = handOffStopMessage,
          rememberEntitiesProvider = None,
          rememberEntityStarterManager = system.deadLetters) {
          override def preStart(): Unit = acquireLeaseIfNeeded()
        }))

    parent.expectMsg(ShardRegion.ShardInitialized("s"))

    def expectStarted(expectedId: String): ActorRef = {
      val started = entityProbe.expectMsgType[Started]
      started.id shouldBe expectedId
      started.ref
    }

    def shutdown(): Unit = {
      parent.watch(shard)
      system.stop(shard)
      parent.expectTerminated(shard)
    }
  }

  private def withFixture(
      settings: ClusterShardingSettings = ClusterShardingSettings(system),
      handOffStopMessage: Any = IgnoredStop)(test: Fixture => Unit): Unit = {
    val f = new Fixture(settings, handOffStopMessage)
    try test(f)
    finally f.shutdown()
  }

  "Shard passivation stop-timeout and strategy integration" must {

    "ignore a stale PassivationStopTimeoutForEntity from an older entity incarnation" in withFixture() { f =>
      // 1. Start incarnation 1 (ref1) and passivate it cleanly
      f.client.send(f.shard, Envelope("e1", Ping))
      val ref1 = f.expectStarted("e1")
      f.entityProbe.expectMsg(Received("e1", ref1, Ping))
      f.client.expectMsg(ref1)

      f.client.send(f.shard, Envelope("e1", ManualPassivate(IgnoredStop)))
      f.entityProbe.expectMsg(Received("e1", ref1, ManualPassivate(IgnoredStop)))
      f.entityProbe.expectMsg(Received("e1", ref1, IgnoredStop))

      // Buffer a message so ref2 starts as soon as ref1 terminates
      f.client.send(f.shard, Envelope("e1", Ping))
      ref1 ! StopSelf
      f.entityProbe.expectMsg(Received("e1", ref1, StopSelf))

      // 2. Incarnation 2 (ref2) starts and immediately begins graceful passivation
      val ref2 = f.expectStarted("e1")
      ref2 should not be ref1
      f.entityProbe.expectMsg(Received("e1", ref2, Ping))
      f.client.expectMsg(ref2)

      f.client.send(f.shard, Envelope("e1", ManualPassivate(IgnoredStop)))
      f.entityProbe.expectMsg(Received("e1", ref2, ManualPassivate(IgnoredStop)))
      f.entityProbe.expectMsg(Received("e1", ref2, IgnoredStop))

      // 3. Deliver a stale timeout belonging to ref1: it must NOT stop ref2
      val watchProbe = TestProbe()
      watchProbe.watch(ref2)
      f.shard ! Shard.PassivationStopTimeoutForEntity("e1", ref1)
      watchProbe.expectNoMessage(200.millis)

      // 4. Deliver the timeout belonging to ref2: it MUST stop ref2
      f.shard ! Shard.PassivationStopTimeoutForEntity("e1", ref2)
      watchProbe.expectTerminated(ref2)
    }

    "cancel PassivationStopTimeout timers on HandOff without emitting UnhandledMessage" in withFixture() { f =>
      val unhandledProbe = TestProbe()
      system.eventStream.subscribe(unhandledProbe.ref, classOf[UnhandledMessage])
      val clock = system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler]

      f.client.send(f.shard, Envelope("e1", Ping))
      val ref1 = f.expectStarted("e1")
      f.entityProbe.expectMsg(Received("e1", ref1, Ping))
      f.client.expectMsg(ref1)

      // Entity enters Passivating and starts its 5s PassivationStopTimeout timer
      f.client.send(f.shard, Envelope("e1", ManualPassivate(IgnoredStop)))
      f.entityProbe.expectMsg(Received("e1", ref1, ManualPassivate(IgnoredStop)))
      f.entityProbe.expectMsg(Received("e1", ref1, IgnoredStop))

      // HandOff moves Shard into awaitingHandOffStopper
      f.client.send(f.shard, HandOff("s"))
      f.entityProbe.expectMsg(Received("e1", ref1, IgnoredStop))

      // Advance past the 5s PassivationStopTimeout while HandOffStopper is active (handoffTimeout is 60s)
      clock.timePasses(6.seconds)
      // Also verify an explicit PassivationStopTimeoutForEntity in awaitingHandOffStopper is ignored cleanly
      f.shard ! Shard.PassivationStopTimeoutForEntity("e1", ref1)
      unhandledProbe.expectNoMessage(200.millis)

      // Complete handoff cleanly
      ref1 ! StopSelf
      f.entityProbe.expectMsg(Received("e1", ref1, StopSelf))
      f.client.expectMsg(ShardStopped("s"))
    }

    "remove manually passivating entities from the active passivation strategy so active entities are not falsely evicted" in
    withFixture() {
      f =>
        // active-entity-limit = 2 (LRU)
        // Touch e2 first (older), then e1 (newer)
        f.client.send(f.shard, Envelope("e2", Ping))
        val ref2 = f.expectStarted("e2")
        f.entityProbe.expectMsg(Received("e2", ref2, Ping))
        f.client.expectMsg(ref2)

        f.client.send(f.shard, Envelope("e1", Ping))
        val ref1 = f.expectStarted("e1")
        f.entityProbe.expectMsg(Received("e1", ref1, Ping))
        f.client.expectMsg(ref1)

        // e1 manually passivates and stays in Passivating (slow to stop)
        f.client.send(f.shard, Envelope("e1", ManualPassivate(IgnoredStop)))
        f.entityProbe.expectMsg(Received("e1", ref1, ManualPassivate(IgnoredStop)))
        f.entityProbe.expectMsg(Received("e1", ref1, IgnoredStop))

        // Activate e3 while e1 is still Passivating: e2 must NOT be evicted because only e2 + e3 are Active (limit = 2)
        f.client.send(f.shard, Envelope("e3", Ping))
        val ref3 = f.expectStarted("e3")
        f.entityProbe.expectMsg(Received("e3", ref3, Ping))
        f.client.expectMsg(ref3)

        // Neither e2 nor e1 should receive an automatic stop message
        f.entityProbe.expectNoMessage(200.millis)

        // Activating e4 now exceeds the limit (e2, e3, e4 -> 3 > 2), so LRU evicts e2.
        // e4's startup/Ping and e2's IgnoredStop execute concurrently on separate entity actors.
        f.client.send(f.shard, Envelope("e4", Ping))
        val ref4 = f.client.expectMsgType[ActorRef]
        f.entityProbe.receiveN(3).toSet shouldBe Set[Any](
          Started("e4", ref4),
          Received("e4", ref4, Ping),
          Received("e2", ref2, IgnoredStop))
    }

    "track entities started via StartEntity in automatic passivation strategies" in withFixture() { f =>
      // active-entity-limit = 2 (LRU)
      f.client.send(f.shard, StartEntity("e1"))
      val ref1 = f.expectStarted("e1")
      f.client.expectMsg(StartEntityAck("e1", "s"))

      f.client.send(f.shard, StartEntity("e2"))
      val ref2 = f.expectStarted("e2")
      f.client.expectMsg(StartEntityAck("e2", "s"))

      // Starting e3 exceeds active-entity-limit = 2 and must passivate e1.
      // e3's preStart and e1's IgnoredStop execute concurrently on separate entity actors.
      f.client.send(f.shard, StartEntity("e3"))
      f.client.expectMsg(StartEntityAck("e3", "s"))
      val events = f.entityProbe.receiveN(2)
      events.collect { case Started("e3", ref) => ref } should have size 1
      events should contain(Received("e1", ref1, IgnoredStop))
      val _ = ref2
    }

    "reject zero or negative pekko.cluster.sharding.passivation.stop-timeout values" in {
      val zeroConfig = ConfigFactory
        .parseString("pekko.cluster.sharding.passivation.stop-timeout = 0s")
        .withFallback(system.settings.config)
      intercept[IllegalArgumentException] {
        ClusterShardingSettings(zeroConfig.getConfig("pekko.cluster.sharding"))
      }

      val negativeConfig = ConfigFactory
        .parseString("pekko.cluster.sharding.passivation.stop-timeout = -1s")
        .withFallback(system.settings.config)
      intercept[IllegalArgumentException] {
        ClusterShardingSettings(negativeConfig.getConfig("pekko.cluster.sharding"))
      }

      val offConfig = ConfigFactory
        .parseString("pekko.cluster.sharding.passivation.stop-timeout = off")
        .withFallback(system.settings.config)
      Shard.parsePassivationStopTimeout(offConfig, "pekko.cluster.sharding.passivation.stop-timeout") shouldBe None

      val noneConfig = ConfigFactory
        .parseString("pekko.cluster.sharding.passivation.stop-timeout = none")
        .withFallback(system.settings.config)
      Shard.parsePassivationStopTimeout(noneConfig, "pekko.cluster.sharding.passivation.stop-timeout") shouldBe None

      val subMillisConfig = ConfigFactory
        .parseString("pekko.cluster.sharding.passivation.stop-timeout = 500us")
        .withFallback(system.settings.config)
      Shard.parsePassivationStopTimeout(
        subMillisConfig,
        "pekko.cluster.sharding.passivation.stop-timeout") shouldBe Some(500.microseconds)
    }
  }
}
