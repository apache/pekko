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

package org.apache.pekko.cluster.ddata

import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.cluster.Cluster
import pekko.testkit.PekkoSpec
import pekko.testkit.TestProbe

object ReplicatorTombstoneExpirySpec {
  val config = """
    pekko.actor.provider = cluster
    pekko.remote.classic.netty.tcp.hostname = "127.0.0.1"
    pekko.remote.classic.netty.tcp.port = 0
    pekko.remote.artery.canonical.hostname = "127.0.0.1"
    pekko.remote.artery.canonical.port = 0
    pekko.cluster.jmx.multi-mbeans-in-same-jvm = on

    pekko.cluster.distributed-data {
      delta-crdt.enabled = off
      gossip-interval = 250 ms
      notify-subscribers-interval = 100 ms
      expire-keys-after-inactivity {
        "expiry-tombstone" = 6 seconds
      }
    }
    """
}

class ReplicatorTombstoneExpirySpec extends PekkoSpec(ReplicatorTombstoneExpirySpec.config) {
  import Replicator._

  private val expiringKey = GCounterKey("expiry-tombstone")
  private val retainedKey = GCounterKey("retained-tombstone")
  private val timeout = 12.seconds

  private def increment(replica: DistributedData, client: TestProbe, key: GCounterKey, amount: Long): Unit = {
    implicit val node: SelfUniqueAddress = replica.selfUniqueAddress
    client.send(replica.replicator, Update(key, GCounter.empty, WriteLocal)(_ :+ amount))
  }

  "A replicated deletion" must {
    "allow a new value after its tombstone expires on both replicas" in {
      val peer = ActorSystem(system.name, system.settings.config)
      try {
        val cluster = Cluster(system)
        cluster.join(cluster.selfAddress)
        Cluster(peer).join(cluster.selfAddress)

        val first = DistributedData(system)
        val second = DistributedData(peer)
        val firstClient = TestProbe()
        val secondClient = TestProbe()(peer)
        val replicas = List(first -> firstClient, second -> secondClient)
        replicas.foreach { case (replica, client) =>
          val _ = client.awaitAssert(
            {
              client.send(replica.replicator, GetReplicaCount)
              client.expectMsg(ReplicaCount(2))
            },
            timeout)
        }

        def subscribeAndDelete(key: GCounterKey): List[TestProbe] = {
          val firstEvents = TestProbe()
          val secondEvents = TestProbe()(peer)
          firstEvents.send(first.replicator, Subscribe(key, firstEvents.ref))
          secondEvents.send(second.replicator, Subscribe(key, secondEvents.ref))
          val subscriptions = List(firstEvents, secondEvents)

          increment(first, firstClient, key, 11)
          firstClient.expectMsg(UpdateSuccess(key, None))
          subscriptions.foreach { probe =>
            probe.expectMsgType[Changed[GCounter]](timeout).get(key).value should ===(BigInt(11))
          }
          firstClient.send(first.replicator, Delete(key, WriteLocal))
          firstClient.expectMsg(DeleteSuccess(key, None))
          subscriptions.foreach(_.expectMsg(timeout, Deleted(key)))
          subscriptions
        }

        // Verify rejection on both replicas without having to act before an expiry deadline.
        val _ = subscribeAndDelete(retainedKey)
        replicas.foreach { case (replica, client) =>
          increment(replica, client, retainedKey, 40)
          client.expectMsg(UpdateDataDeleted(retainedKey, None))
        }

        val expiringSubscriptions = subscribeAndDelete(expiringKey)
        expiringSubscriptions.foreach(_.expectMsg(timeout, Expired(expiringKey)))

        // Reuse the expired key from the peer. Neither replica should retain its previous value.
        increment(second, secondClient, expiringKey, 3)
        secondClient.expectMsg(UpdateSuccess(expiringKey, None))
        expiringSubscriptions.foreach { probe =>
          probe.expectMsgType[Changed[GCounter]](timeout).get(expiringKey).value should ===(BigInt(3))
        }
      } finally {
        shutdown(peer)
      }
    }
  }
}
