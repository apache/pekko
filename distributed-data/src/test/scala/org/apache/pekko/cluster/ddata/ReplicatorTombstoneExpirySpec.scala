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

class ReplicatorTombstoneExpirySpec extends PekkoSpec(ReplicatorReadRenewalSpec.config) {
  import Replicator._

  // This key uses the expiring prefix in the shared cluster config.
  private val tombstoneKey = GCounterKey("renewal-tombstone")
  private val timeout = 12.seconds

  private def increment(replica: DistributedData, client: TestProbe, amount: Long): Unit = {
    implicit val node: SelfUniqueAddress = replica.selfUniqueAddress
    client.send(replica.replicator, Update(tombstoneKey, GCounter.empty, WriteLocal)(_ :+ amount))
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

        val firstEvents = TestProbe()
        val secondEvents = TestProbe()(peer)
        firstEvents.send(first.replicator, Subscribe(tombstoneKey, firstEvents.ref))
        secondEvents.send(second.replicator, Subscribe(tombstoneKey, secondEvents.ref))
        val subscriptions = List(firstEvents, secondEvents)

        increment(first, firstClient, 11)
        firstClient.expectMsg(UpdateSuccess(tombstoneKey, None))
        subscriptions.foreach { probe =>
          probe.expectMsgType[Changed[GCounter]](timeout).get(tombstoneKey).value should ===(BigInt(11))
        }

        firstClient.send(first.replicator, Delete(tombstoneKey, WriteLocal))
        firstClient.expectMsg(DeleteSuccess(tombstoneKey, None))
        subscriptions.foreach(_.expectMsg(timeout, Deleted(tombstoneKey)))

        // A rejected update confirms that the tombstone is still there without renewing its expiry.
        replicas.foreach { case (replica, client) =>
          increment(replica, client, 40)
          client.expectMsg(UpdateDataDeleted(tombstoneKey, None))
        }
        subscriptions.foreach(_.expectMsg(timeout, Expired(tombstoneKey)))

        // Reuse the expired key from the peer. Its former value must not be merged into the new counter.
        increment(second, secondClient, 3)
        secondClient.expectMsg(UpdateSuccess(tombstoneKey, None))
        subscriptions.foreach { probe =>
          probe.expectMsgType[Changed[GCounter]](timeout).get(tombstoneKey).value should ===(BigInt(3))
        }
      } finally {
        shutdown(peer)
      }
    }
  }
}
