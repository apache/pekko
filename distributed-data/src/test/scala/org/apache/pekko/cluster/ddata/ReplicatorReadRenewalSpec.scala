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
import pekko.actor.ActorRef
import pekko.actor.ActorSystem
import pekko.cluster.Cluster
import pekko.testkit.PekkoSpec
import pekko.testkit.TestProbe

object ReplicatorReadRenewalSpec {
  val config = """
    pekko.actor.provider = cluster
    pekko.remote.classic.netty.tcp.hostname = "127.0.0.1"
    pekko.remote.classic.netty.tcp.port = 0
    pekko.remote.artery.canonical.hostname = "127.0.0.1"
    pekko.remote.artery.canonical.port = 0
    pekko.cluster.jmx.multi-mbeans-in-same-jvm = on

    pekko.cluster.distributed-data {
      # Seed the second replica through gossip, which also carries the initial inactivity timestamp.
      delta-crdt.enabled = off
      gossip-interval = 250 ms
      notify-subscribers-interval = 100 ms
      expire-keys-after-inactivity {
        "renewal-*" = 6 seconds
        "read-gate" = 3 seconds
      }
    }
    """
}

class ReplicatorReadRenewalSpec extends PekkoSpec(ReplicatorReadRenewalSpec.config) {
  import Replicator._

  private val retained = GCounterKey("renewal-retained")
  private val unread = GCounterKey("renewal-unread")
  private val readGate = GCounterKey("read-gate")
  private val timeout = 12.seconds

  private def expectTwoReplicas(probe: TestProbe, replicator: ActorRef): Unit = {
    val _ = probe.awaitAssert(
      {
        probe.send(replicator, GetReplicaCount)
        probe.expectMsg(ReplicaCount(2))
      },
      timeout)
  }

  private def expectInitialCounters(probe: TestProbe): Unit = {
    val counters = probe.receiveN(2, timeout).map {
      case change: Changed[GCounter] @unchecked => change.key -> change.get(change.key).value
      case other                                => fail(s"Expected a counter change, got [$other]")
    }
    val _ = counters.toMap should ===(Map[Key[GCounter], BigInt](retained -> BigInt(7), unread -> BigInt(19)))
  }

  "Replicated key inactivity expiry" must {
    "keep a key on the other replica when it is read" in {
      val peer = ActorSystem(system.name, system.settings.config)
      try {
        val cluster = Cluster(system)
        cluster.join(cluster.selfAddress)
        Cluster(peer).join(cluster.selfAddress)

        val firstData = DistributedData(system)
        implicit val firstNode: SelfUniqueAddress = firstData.selfUniqueAddress
        val first = firstData.replicator
        val second = DistributedData(peer).replicator
        val writes = TestProbe()
        val reads = TestProbe()(peer)
        expectTwoReplicas(writes, first)
        expectTwoReplicas(reads, second)

        val firstEvents = TestProbe()
        val secondEvents = TestProbe()(peer)
        val gateEvents = TestProbe()
        firstEvents.send(first, Subscribe(retained, firstEvents.ref))
        firstEvents.send(first, Subscribe(unread, firstEvents.ref))
        secondEvents.send(second, Subscribe(retained, secondEvents.ref))
        secondEvents.send(second, Subscribe(unread, secondEvents.ref))
        gateEvents.send(first, Subscribe(readGate, gateEvents.ref))

        // Write the retained key first, so its initial expiry cannot be later than the unread control's.
        writes.send(first, Update(retained, GCounter.empty, WriteLocal)(_ :+ 7))
        writes.send(first, Update(unread, GCounter.empty, WriteLocal)(_ :+ 19))
        writes.send(first, Update(readGate, GCounter.empty, WriteLocal)(_ :+ 1))
        writes.expectMsg(UpdateSuccess(retained, None))
        writes.expectMsg(UpdateSuccess(unread, None))
        writes.expectMsg(UpdateSuccess(readGate, None))

        expectInitialCounters(firstEvents)
        expectInitialCounters(secondEvents)
        gateEvents.expectMsgType[Changed[GCounter]](timeout).get(readGate).value should ===(BigInt(1))
        gateEvents.expectMsg(timeout, Expired(readGate))

        // The shorter-lived key provides an inactivity checkpoint without polling either counter.
        reads.send(second, Get(retained, ReadLocal))
        reads.expectMsgType[GetSuccess[GCounter]](timeout).get(retained).value should ===(BigInt(7))

        firstEvents.expectMsg(timeout, Expired(unread))
        // The same sender and probe fence the notifications: an early Expired or a resulting refill
        // Changed would arrive before this reply. GetKeyIds does not renew either key.
        firstEvents.send(first, GetKeyIds)
        firstEvents.expectMsg(timeout, GetKeyIdsResult(Set(retained.id)))

        secondEvents.expectMsg(timeout, Expired(unread))
        firstEvents.expectMsg(timeout, Expired(retained))
        secondEvents.expectMsg(timeout, Expired(retained))
      } finally {
        shutdown(peer)
      }
    }
  }
}
