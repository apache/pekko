/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2019-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.cluster

import scala.collection.immutable.SortedSet
import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.ActorSelection
import pekko.actor.Address
import pekko.actor.Props
import pekko.cluster.ClusterEvent.CurrentClusterState
import pekko.cluster.ClusterHeartbeatSender.Heartbeat
import pekko.cluster.CrossDcHeartbeatSender.ReportStatus
import pekko.cluster.CrossDcHeartbeatSenderSpec.TestCrossDcHeartbeatSender
import pekko.remote.DeadlineFailureDetector
import pekko.remote.DefaultFailureDetectorRegistry
import pekko.remote.FailureDetector
import pekko.testkit.ImplicitSender
import pekko.testkit.PekkoSpec
import pekko.testkit.TestProbe
import pekko.util.Version

object CrossDcHeartbeatSenderSpec {
  class TestCrossDcHeartbeatSender(heartbeatProbe: TestProbe) extends CrossDcHeartbeatSender {
    // disable register for cluster events
    override def preStart(): Unit = {}

    override def heartbeatReceiver(address: Address): ActorSelection = {
      context.actorSelection(heartbeatProbe.ref.path)
    }
  }
}

class CrossDcHeartbeatSenderSpec extends PekkoSpec("""
    pekko.loglevel = DEBUG
    pekko.actor.provider = cluster
    # should not be used here
    pekko.cluster.failure-detector.heartbeat-interval = 5s
    pekko.cluster.multi-data-center {
      self-data-center = "dc1"
      failure-detector.heartbeat-interval = 0.2s
    }
  """) with ImplicitSender {
  "CrossDcHeartBeatSender" should {
    "increment heart beat sequence nr" in {

      val heartbeatProbe = TestProbe()
      Cluster(system).join(Cluster(system).selfMember.address)
      awaitAssert(Cluster(system).selfMember.status == MemberStatus.Up)
      val underTest = system.actorOf(Props(new TestCrossDcHeartbeatSender(heartbeatProbe)))

      underTest ! CurrentClusterState(
        members = SortedSet(
          Cluster(system).selfMember,
          Member(UniqueAddress(Address("pekko", system.name), 2L), Set("dc-dc2"), Version.Zero)
            .copy(status = MemberStatus.Up)))

      awaitAssert {
        underTest ! ReportStatus()
        expectMsgType[CrossDcHeartbeatSender.MonitoringActive]
      }

      heartbeatProbe.expectMsgType[Heartbeat].sequenceNr shouldEqual 1
      heartbeatProbe.expectMsgType[Heartbeat].sequenceNr shouldEqual 2
    }
  }

  "CrossDcHeartbeatingState" should {
    "remove evicted receiver from failure detector when an older member is added" in {
      var now = 1000L
      implicit val clock: FailureDetector.Clock = () => now
      val fd = new DefaultFailureDetectorRegistry[Address](() =>
        new DeadlineFailureDetector(acceptableHeartbeatPause = 10.seconds, heartbeatInterval = 3.seconds))

      val m1 = TestMember(Address("pekko", "sys", "a", 7355), MemberStatus.Up, upNumber = 1, dc = "dc2")
      val m2 = TestMember(Address("pekko", "sys", "b", 7355), MemberStatus.Up, upNumber = 2, dc = "dc2")
      val m3 = TestMember(Address("pekko", "sys", "c", 7355), MemberStatus.Up, upNumber = 3, dc = "dc2")

      val initial = CrossDcHeartbeatingState.init(
        selfDataCenter = "dc1",
        crossDcFailureDetector = fd,
        nrOfMonitoredNodesPerDc = 2,
        members = SortedSet(m2, m3))

      initial.heartbeatRsp(m2.uniqueAddress)
      initial.heartbeatRsp(m3.uniqueAddress)
      fd.isMonitoring(m2.address) should ===(true)
      fd.isMonitoring(m3.address) should ===(true)

      val updated = initial.addMember(m1)
      updated.activeReceivers should ===(Set(m1.uniqueAddress, m2.uniqueAddress))
      fd.isMonitoring(m3.address) should ===(false)
      fd.isMonitoring(m2.address) should ===(true)

      // Advancing time past deadline must not falsely mark the evicted healthy receiver unavailable
      now += 20000L
      fd.isAvailable(m3.address) should ===(true)
    }

    "remove evicted receiver from failure detector when two members share the same upNumber" in {
      var now = 1000L
      implicit val clock: FailureDetector.Clock = () => now
      val fd = new DefaultFailureDetectorRegistry[Address](() =>
        new DeadlineFailureDetector(acceptableHeartbeatPause = 10.seconds, heartbeatInterval = 3.seconds))

      val m1 = TestMember(Address("pekko", "sys", "a", 7355), MemberStatus.Up, upNumber = 2, dc = "dc2")
      val m2 = TestMember(Address("pekko", "sys", "b", 7355), MemberStatus.Up, upNumber = 2, dc = "dc2")
      val m3 = TestMember(Address("pekko", "sys", "c", 7355), MemberStatus.Up, upNumber = 3, dc = "dc2")

      val initial = CrossDcHeartbeatingState.init(
        selfDataCenter = "dc1",
        crossDcFailureDetector = fd,
        nrOfMonitoredNodesPerDc = 2,
        members = SortedSet(m2, m3))

      initial.heartbeatRsp(m2.uniqueAddress)
      initial.heartbeatRsp(m3.uniqueAddress)

      val updated = initial.addMember(m1)
      updated.activeReceivers should ===(Set(m1.uniqueAddress, m2.uniqueAddress))
      fd.isMonitoring(m3.address) should ===(false)
      fd.isMonitoring(m2.address) should ===(true)

      now += 20000L
      fd.isAvailable(m3.address) should ===(true)
    }
  }
}
