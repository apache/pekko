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
import pekko.actor.{ Actor, ActorRef, Props }
import pekko.cluster.sharding.ShardRegion.{ StartEntity, StartEntityAck }
import pekko.cluster.sharding.internal.RememberEntitiesProvider
import pekko.cluster.sharding.internal.RememberEntitiesShardStore._
import pekko.testkit.{ ExplicitlyTriggeredScheduler, PekkoSpec, TestProbe }

object RememberEntitiesRestartTimerSpec {
  private case object Ping
  private final case class Envelope(id: String, payload: Any)
  private final case class IsRestartPending(id: String)

  private class Echo extends Actor {
    override def receive: Receive = { case Ping => sender() ! self }
  }

  private class Store(probe: ActorRef) extends RememberEntitiesProvider {
    override def coordinatorStoreProps(): Props = Props.empty
    override def shardStoreProps(shardId: String): Props =
      Props(new Actor {
        override def receive: Receive = {
          case GetEntities      => sender() ! RememberedEntities(Set.empty)
          case u: Update        => probe ! u
          case done: UpdateDone => context.parent ! done
        }
      })
  }

  private val extract: ShardRegion.ExtractEntityId = { case Envelope(id, payload) => (id, payload) }
}

class RememberEntitiesRestartTimerSpec extends PekkoSpec("""
    pekko.actor.provider = local
    pekko.scheduler.implementation = "org.apache.pekko.testkit.ExplicitlyTriggeredScheduler"
    pekko.cluster.sharding.remember-entities = on
    pekko.cluster.sharding.entity-restart-backoff = 2s
  """) {
  import RememberEntitiesRestartTimerSpec._

  private class Fixture {
    val parent, client, store = TestProbe()
    val shard = parent.childActorOf(Props(new Shard("test", "s", _ => Props(new Echo), ClusterShardingSettings(system),
      extract, _ => "s", "stop", Some(new Store(store.ref)), system.deadLetters) {
      // Skip cluster membership only. Query the real timer on the shard's actor thread.
      override def preStart(): Unit = acquireLeaseIfNeeded()
      override protected[pekko] def aroundReceive(receive: Receive, msg: Any): Unit = msg match {
        case IsRestartPending(id) => sender() ! timers.isTimerActive(Shard.RestartTerminatedEntity(id))
        case _                    => super.aroundReceive(receive, msg)
      }
    }))

    def expectTimer(id: String, active: Boolean): Unit = {
      client.send(shard, IsRestartPending(id))
      client.expectMsg(active)
    }

    def expectBackoff(entity: ActorRef, id: String): Unit = {
      system.stop(entity)
      awaitAssert(expectTimer(id, active = true))
    }

    def start(id: String): ActorRef = {
      client.send(shard, Envelope(id, Ping))
      store.expectMsg(Update(Set(id), Set.empty))
      store.reply(UpdateDone(Set(id), Set.empty))
      client.expectMsgType[ActorRef]
    }

    def expectActive(ids: String*): Unit = {
      client.send(shard, Shard.GetCurrentShardState)
      client.expectMsg(Shard.CurrentShardState("s", ids.toSet))
    }
  }

  private def withWaitingEntity(check: Fixture => Unit): Unit = {
    val f = new Fixture
    try {
      f.parent.expectMsg(ShardRegion.ShardInitialized("s"))
      f.expectBackoff(f.start("a"), "a")
      check(f)
    } finally {
      f.parent.watch(f.shard)
      system.stop(f.shard)
      f.parent.expectTerminated(f.shard)
    }
  }

  "A remembered entity restart timer" must {
    "be cancelled on normal delivery" in withWaitingEntity { f =>
      f.client.send(f.shard, Envelope("a", Ping))
      f.client.expectMsgType[ActorRef]
      f.expectTimer("a", active = false)
    }

    "be cancelled when StartEntity reactivates the entity" in withWaitingEntity { f =>
      f.client.send(f.shard, StartEntity("a"))
      f.client.expectMsg(StartEntityAck("a", "s"))
      f.expectActive("a")
      f.expectTimer("a", active = false)
    }

    "be cancelled when an extracted StartEntity joins a pending update" in withWaitingEntity { f =>
      f.client.send(f.shard, Envelope("b", Ping))
      f.store.expectMsg(Update(Set("b"), Set.empty))
      f.client.send(f.shard, Envelope("a", StartEntity("a")))
      f.expectTimer("a", active = false)
      f.expectActive()
      f.store.reply(UpdateDone(Set("b"), Set.empty))
      f.store.expectMsg(Update(Set("a"), Set.empty))
      f.client.expectMsgType[ActorRef]
      f.store.reply(UpdateDone(Set("a"), Set.empty))
      f.client.expectMsg(StartEntityAck("a", "s"))
      f.expectActive("a", "b")
    }

    "preserve the backoff of another entity and a later restart of the same id" in withWaitingEntity { f =>
      val clock = system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler]
      f.expectBackoff(f.start("b"), "b")
      clock.timePasses(1.second)
      f.client.send(f.shard, Envelope("a", Ping))
      val replacement = f.client.expectMsgType[ActorRef]
      f.expectTimer("a", active = false)
      f.expectTimer("b", active = true)
      f.expectBackoff(replacement, "a")
      clock.timePasses(1.second)
      f.expectActive("b")
      f.expectTimer("a", active = true)
      clock.timePasses(1.second)
      f.expectActive("a", "b")
      f.expectTimer("a", active = false)
    }
  }
}
