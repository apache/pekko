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

package org.apache.pekko.cluster.ddata

import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.ActorSelection
import pekko.cluster.Cluster
import pekko.remote.testconductor.RoleName
import pekko.remote.testkit.MultiNodeConfig
import pekko.remote.testkit.MultiNodeSpec
import pekko.testkit._

import com.typesafe.config.ConfigFactory

object WildcardSubscribeSpec extends MultiNodeConfig {
  val first = role("first")
  val second = role("second")

  commonConfig(ConfigFactory.parseString("""
    pekko.loglevel = INFO
    pekko.actor.provider = "cluster"
    pekko.cluster.distributed-data {
      gossip-interval = 500 millis
      notify-subscribers-interval = 100 millis
      expire-keys-after-inactivity {
        "expiry-*" = 2 seconds
        "renewal-*" = 1 day
      }
    }
    """))

}

class WildcardSubscribeSpecMultiJvmNode1 extends WildcardSubscribeSpec
class WildcardSubscribeSpecMultiJvmNode2 extends WildcardSubscribeSpec

class WildcardSubscribeSpec extends MultiNodeSpec(WildcardSubscribeSpec) with STMultiNodeSpec with ImplicitSender {
  import Replicator._
  import WildcardSubscribeSpec._

  override def initialParticipants: Int = roles.size

  private val cluster = Cluster(system)
  private implicit val selfUniqueAddress: SelfUniqueAddress = DistributedData(system).selfUniqueAddress
  private val replicator = system.actorOf(Replicator.props(ReplicatorSettings(system)), "replicator")

  private val KeyA = GCounterKey("counter-A")
  private val KeyB = GCounterKey("counter-B")
  private val KeyOtherA = GCounterKey("other-A")
  private val KeyExpiryA = GCounterKey("expiry-A")

  def join(from: RoleName, to: RoleName): Unit = {
    runOn(from) {
      cluster.join(node(to).address)
    }
    enterBarrier(from.name + "-joined")
  }

  "Replicator wildcard subscriptions" must {

    "notify changed entry" in {
      join(first, first)

      runOn(first) {
        val subscriberProbe = TestProbe()
        replicator ! Subscribe(GCounterKey("counter-*"), subscriberProbe.ref)

        replicator ! Update(KeyA, GCounter.empty, WriteLocal)(_ :+ 1)
        expectMsgType[UpdateSuccess[?]]
        val chg1 = subscriberProbe.expectMsgType[Changed[GCounter]]
        chg1.key should ===(KeyA)
        chg1.key.getClass should ===(KeyA.getClass)
        chg1.get(KeyA).value should ===(1)

        replicator ! Update(KeyA, GCounter.empty, WriteLocal)(_ :+ 1)
        expectMsgType[UpdateSuccess[?]]
        val chg2 = subscriberProbe.expectMsgType[Changed[GCounter]]
        chg2.key should ===(KeyA)
        chg2.get(KeyA).value should ===(2)

        replicator ! Update(KeyB, GCounter.empty, WriteLocal)(_ :+ 1)
        expectMsgType[UpdateSuccess[?]]
        val chg3 = subscriberProbe.expectMsgType[Changed[GCounter]]
        chg3.key should ===(KeyB)
        chg3.get(KeyB).value should ===(1)

        replicator ! Update(KeyOtherA, GCounter.empty, WriteLocal)(_ :+ 17)
        expectMsgType[UpdateSuccess[?]]
        subscriberProbe.expectNoMessage(200.millis)

        // a few more subscribers
        val subscriberProbe2 = TestProbe()
        replicator ! Subscribe(GCounterKey("counter-*"), subscriberProbe2.ref)
        val subscriberProbeA = TestProbe()
        replicator ! Subscribe(KeyA, subscriberProbeA.ref)
        val subscriberProbeOther = TestProbe()
        replicator ! Subscribe(GCounterKey("other-*"), subscriberProbeOther.ref)
        subscriberProbe.expectNoMessage(200.millis)
        subscriberProbe2.receiveN(2).foreach {
          case chg: Changed[GCounter] @unchecked =>
            if (chg.key == KeyA)
              chg.get(KeyA).value should ===(2)
            else if (chg.key == KeyB)
              chg.get(KeyB).value should ===(1)
            else
              fail(s"unexpected change ${chg.key}")
          case other =>
            fail(s"Unexpected $other")
        }
        subscriberProbe2.expectNoMessage()
        subscriberProbeA.expectMsgType[Changed[GCounter]].get(KeyA).value should ===(2)
        subscriberProbeOther.expectMsgType[Changed[GCounter]].get(KeyOtherA).value should ===(17)

        replicator ! Update(KeyB, GCounter.empty, WriteLocal)(_ :+ 10)
        expectMsgType[UpdateSuccess[?]]
        val chg4 = subscriberProbe.expectMsgType[Changed[GCounter]]
        chg4.key should ===(KeyB)
        chg4.get(KeyB).value should ===(11)
        val chg5 = subscriberProbe2.expectMsgType[Changed[GCounter]]
        chg5.key should ===(KeyB)
        chg5.get(KeyB).value should ===(11)

        // unsubscribe
        replicator ! Unsubscribe(GCounterKey("counter-*"), subscriberProbe.ref)
        replicator ! Update(KeyB, GCounter.empty, WriteLocal)(_ :+ 5)
        expectMsgType[UpdateSuccess[?]]
        subscriberProbe.expectNoMessage(200.millis)
        val chg6 = subscriberProbe2.expectMsgType[Changed[GCounter]]
        chg6.key should ===(KeyB)
        chg6.get(KeyB).value should ===(16)
      }

      enterBarrier("done-1")
    }

    "notify expired entry" in {
      runOn(first) {
        val subscriberProbe = TestProbe()
        replicator ! Subscribe(GCounterKey("expiry-*"), subscriberProbe.ref)

        replicator ! Update(KeyExpiryA, GCounter.empty, WriteLocal)(_ :+ 1)
        expectMsgType[UpdateSuccess[?]]
        subscriberProbe.expectMsgType[Changed[GCounter]]

        replicator ! Get(KeyExpiryA, ReadLocal)
        expectMsgType[GetSuccess[GCounter]].get(KeyExpiryA).value should ===(1)

        expectNoMessage(5.seconds)
        replicator ! Get(KeyExpiryA, ReadLocal)
        expectMsg(NotFound(KeyExpiryA, None))
        subscriberProbe.expectMsg(Expired[GCounter](KeyExpiryA))

        // same key can be used again
        replicator ! Update(KeyExpiryA, GCounter.empty, WriteLocal)(_ :+ 2)
        expectMsgType[UpdateSuccess[?]]
        subscriberProbe.expectMsgType[Changed[GCounter]]
        replicator ! Get(KeyExpiryA, ReadLocal)
        expectMsgType[GetSuccess[GCounter]].get(KeyExpiryA).value should ===(2)
      }

      enterBarrier("done-2")
    }

    "notify when changed from another node" in {
      runOn(first) {
        replicator ! Update(KeyOtherA, GCounter.empty, WriteLocal)(_ :+ 1)
        expectMsgType[UpdateSuccess[?]]
        enterBarrier("updated-1")

        enterBarrier("second-joined")

        enterBarrier("received-1")

        replicator ! Update(KeyOtherA, GCounter.empty, WriteLocal)(_ :+ 1)
        expectMsgType[UpdateSuccess[?]]
        enterBarrier("updated-2")

        enterBarrier("received-2")
      }
      runOn(second) {
        enterBarrier("updated-1")

        // it's possible to subscribe before join
        val subscriberProbe = TestProbe()
        replicator ! Subscribe(GCounterKey("other-*"), subscriberProbe.ref)

        join(second, first)

        val chg1 = subscriberProbe.expectMsgType[Changed[GCounter]](10.seconds)
        chg1.key should ===(KeyOtherA)
        chg1.get(KeyOtherA).value should ===(18) // it was also incremented to 17 in earlier test
        enterBarrier("received-1")

        enterBarrier("updated-2")

        val chg2 = subscriberProbe.expectMsgType[Changed[GCounter]]
        chg2.key should ===(KeyOtherA)
        chg2.get(KeyOtherA).value should ===(19)
        enterBarrier("received-2")
      }
    }

    "propagate a local read's inactivity timestamp to the other replica" in {
      runOn(first) {
        val retained = GCounterKey("renewal-retained")
        val unread = GCounterKey("renewal-unread")
        val origin = system.actorSelection(replicator.path)
        val peer = system.actorSelection(node(second) / "user" / "replicator")
        val originReplies = TestProbe()
        val peerReplies = TestProbe()

        // An empty status requests full gossip without supplying a timestamp or reading either key.
        def timestamps(target: ActorSelection, replies: TestProbe): Map[GCounterKey, Long] = {
          target.tell(Internal.Status(Map.empty, 0, 1, None, Some(cluster.selfUniqueAddress.longUid)), replies.ref)
          val entries = replies.expectMsgType[Internal.Gossip].updatedData
          Map(retained -> entries(retained.id)._2, unread -> entries(unread.id)._2)
        }

        replicator ! Update(retained, GCounter.empty, WriteLocal)(_ :+ 7)
        expectMsg(UpdateSuccess(retained, None))
        replicator ! Update(unread, GCounter.empty, WriteLocal)(_ :+ 19)
        expectMsg(UpdateSuccess(unread, None))

        val initial = timestamps(origin, originReplies)
        initial(retained) should be > 0L
        initial(unread) should be > 0L
        awaitAssert(timestamps(peer, peerReplies) should ===(initial), 10.seconds)

        // The Replicator caches time between gossip ticks. Retry the real read until its timestamp advances.
        val renewed = awaitAssert({
            peer ! Get(retained, ReadLocal)
            expectMsgType[GetSuccess[GCounter]].get(retained).value should ===(BigInt(7))
            val current = timestamps(peer, peerReplies)
            current(retained) should be > initial(retained)
            current(unread) should ===(initial(unread))
            current(retained)
          }, 10.seconds)

        // A retried Get may have advanced the peer again. Compare both replicas after we stop reading.
        awaitAssert({
            val observed = timestamps(origin, originReplies)
            observed(retained) should be >= renewed
            observed(unread) should ===(initial(unread))
            observed should ===(timestamps(peer, peerReplies))
          }, 10.seconds)
      }
      enterBarrier("renewal-observed")
    }

    enterBarrier("done-3")
  }
}
