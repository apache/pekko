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

package org.apache.pekko.cluster

import java.util.concurrent.CopyOnWriteArrayList

import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

import org.apache.pekko
import pekko.actor._
import pekko.cluster.ClusterEvent._
import pekko.dispatch.sysmsg.{ DeathWatchNotification, SystemMessage, Watch }
import pekko.remote.{ DefaultFailureDetectorRegistry, FailureDetector, PhiAccrualFailureDetector, RARP, RemoteWatcher }
import pekko.remote.artery.QuarantinedEvent
import pekko.testkit.{ ImplicitSender, PekkoSpec, TestActorRef, TestProbe }

import com.typesafe.config.ConfigFactory

object ClusterRemoteWatcherSpec {

  val config: String =
    """
      pekko.actor.provider = cluster
      pekko.cluster.jmx.enabled = off
      pekko.remote.classic.netty.tcp.port = 0
      pekko.remote.artery.canonical.port = 0
      pekko.cluster.periodic-tasks-initial-delay = 120 seconds
      pekko.coordinated-shutdown.run-by-actor-system-terminate = off
    """

  private val TurnOff = 5.minutes

  private def createFailureDetector(): DefaultFailureDetectorRegistry[Address] = {
    def fd(): FailureDetector =
      new PhiAccrualFailureDetector(
        threshold = 8.0,
        maxSampleSize = 200,
        minStdDeviation = 100.millis,
        acceptableHeartbeatPause = 3.seconds,
        firstHeartbeatEstimate = 1.second)
    new DefaultFailureDetectorRegistry(() => fd())
  }

  private class RecordingRef(
      override val provider: ActorRefProvider,
      override val path: ActorPath)
      extends MinimalActorRef {
    private val sysMessages = new CopyOnWriteArrayList[SystemMessage]()

    override def sendSystemMessage(message: SystemMessage): Unit = {
      sysMessages.add(message)
      ()
    }

    def receivedSystemMessages: Vector[SystemMessage] =
      sysMessages.asScala.toVector
  }

  private class TestClusterRemoteWatcher
      extends ClusterRemoteWatcher(
        createFailureDetector(),
        heartbeatInterval = TurnOff,
        unreachableReaperInterval = TurnOff,
        heartbeatExpectedResponseAfter = TurnOff) {

    val quarantinedCalls = new CopyOnWriteArrayList[(Address, Option[Long])]()
    val addressTerminatedCalls = new CopyOnWriteArrayList[Address]()

    // Do not auto-subscribe so tests control exact ClusterEvent ordering vs ClusterReadView
    override def preStart(): Unit = ()

    override def publishAddressTerminated(address: Address): Unit = {
      addressTerminatedCalls.add(address)
      ()
    }

    override def quarantine(address: Address, uid: Option[Long], reason: String, harmless: Boolean): Unit = {
      quarantinedCalls.add((address, uid))
      ()
    }
  }
}

class ClusterRemoteWatcherSpec extends PekkoSpec(ConfigFactory.parseString(ClusterRemoteWatcherSpec.config))
    with ImplicitSender {
  import ClusterRemoteWatcherSpec._

  private val extSys = system.asInstanceOf[ExtendedActorSystem]
  private val cluster = Cluster(system)

  private def newWatcher(): TestActorRef[TestClusterRemoteWatcher] =
    TestActorRef[TestClusterRemoteWatcher](Props(new TestClusterRemoteWatcher))

  private def newRecordingRef(path: ActorPath): RecordingRef =
    new RecordingRef(extSys.provider, path)

  private def peerAddress(port: Int): Address =
    Address(cluster.selfAddress.protocol, system.name, "peer-host", port)

  private def member(addr: Address, uid: Long, status: MemberStatus): Member =
    TestMember.withUniqueAddress(UniqueAddress(addr, uid), status, Set.empty, ClusterSettings.DefaultDataCenter)

  private def publishMemberUpToReadView(m: Member): Unit = {
    awaitAssert {
      system.eventStream.publish(MemberUp(m))
      cluster.state.members.exists(_.uniqueAddress == m.uniqueAddress) should ===(true)
    }
  }

  private def removeMemberFromReadView(m: Member, previousStatus: MemberStatus): Unit = {
    val removed = if (m.status == MemberStatus.Removed) m else m.copy(MemberStatus.Removed)
    awaitAssert {
      system.eventStream.publish(MemberRemoved(removed, previousStatus))
      cluster.state.members.exists(_.uniqueAddress == m.uniqueAddress) should ===(false)
    }
  }

  "ClusterRemoteWatcher" must {

    "track Joining members in clusterNodes and not forge DeathWatchNotification after fast restart" in {
      val watcherRef = newWatcher()
      val watcher = watcherRef.underlyingActor
      val addrB = peerAddress(25521)
      val oldB = member(addrB, 1L, MemberStatus.Removed)
      val newB = member(addrB, 2L, MemberStatus.Joining)

      watcherRef.receive(MemberTombstonesChanged(Set(oldB.uniqueAddress)))
      watcherRef.receive(MemberRemoved(oldB, MemberStatus.Down))
      watcher.clusterNodes should not contain addrB

      // New incarnation joins on the same host:port while old UID remains tombstoned
      watcherRef.receive(MemberJoined(newB))
      watcher.clusterNodes should contain(addrB)

      val watchee = newRecordingRef(RootActorPath(addrB) / "user" / "appActor")
      val localWatcher = newRecordingRef(RootActorPath(cluster.selfAddress) / "user" / "localWatcher")

      watcherRef.receive(RemoteWatcher.WatchRemote(watchee, localWatcher))

      localWatcher.receivedSystemMessages should be(empty)
      watchee.receivedSystemMessages.collect { case w: Watch => w } should have size 1
      watcherRef ! RemoteWatcher.Stats
      expectMsgType[RemoteWatcher.Stats].watching should ===(1)
    }

    "still trigger immediate DeathWatchNotification for removed /system/sharding/ node while avoiding forged termination when new incarnation is in cluster.state" in {
      val watcherRef = newWatcher()
      val addrDead = peerAddress(25522)
      val oldDead = member(addrDead, 1L, MemberStatus.Removed)

      watcherRef.receive(MemberTombstonesChanged(Set(oldDead.uniqueAddress)))
      watcherRef.receive(MemberRemoved(oldDead, MemberStatus.Down))

      // Case 1: Genuinely removed dead node on /system/sharding/ must still get 0ms immediate DeathWatchNotification
      val deadShardingWatchee = newRecordingRef(RootActorPath(addrDead) / "system" / "sharding" / "myEntity")
      val localWatcher1 = newRecordingRef(RootActorPath(cluster.selfAddress) / "user" / "region1")
      watcherRef.receive(RemoteWatcher.WatchRemote(deadShardingWatchee, localWatcher1))
      localWatcher1.receivedSystemMessages should ===(
        Vector(DeathWatchNotification(deadShardingWatchee, existenceConfirmed = false, addressTerminated = true)))
      deadShardingWatchee.receivedSystemMessages should be(empty)

      // Case 2: Fast-restarted new incarnation already visible in cluster.state.members (e.g. ShardCoordinator.active)
      val newLive = member(addrDead, 2L, MemberStatus.Up)
      try {
        publishMemberUpToReadView(newLive)

        val liveShardingWatchee = newRecordingRef(RootActorPath(addrDead) / "system" / "sharding" / "myEntity")
        val localWatcher2 = newRecordingRef(RootActorPath(cluster.selfAddress) / "user" / "coordinator")
        watcherRef.receive(RemoteWatcher.WatchRemote(liveShardingWatchee, localWatcher2))

        localWatcher2.receivedSystemMessages should be(empty)
        liveShardingWatchee.receivedSystemMessages.collect { case w: Watch => w } should have size 1
        watcherRef ! RemoteWatcher.Stats
        val stats = expectMsgType[RemoteWatcher.Stats]
        stats.watching should ===(1)
        // Keeps heartbeating until new incarnation UID is confirmed via HeartbeatRsp so quarantined Watch is retried
        stats.watchingNodes should ===(1)
      } finally {
        removeMemberFromReadView(newLive, MemberStatus.Exiting)
      }
    }

    "consult live cluster.state.members when ClusterReadView is ahead of ClusterRemoteWatcher mailbox" in {
      val watcherRef = newWatcher()
      val watcher = watcherRef.underlyingActor
      val addrB = peerAddress(25523)
      val oldB = member(addrB, 1L, MemberStatus.Removed)
      val newB = member(addrB, 2L, MemberStatus.Up)

      watcherRef.receive(MemberTombstonesChanged(Set(oldB.uniqueAddress)))
      watcherRef.receive(MemberRemoved(oldB, MemberStatus.Down))
      watcher.clusterNodes should not contain addrB

      // ClusterReadView receives MemberUp(newB) before ClusterRemoteWatcher processes MemberJoined/MemberUp
      try {
        publishMemberUpToReadView(newB)

        val regularWatchee = newRecordingRef(RootActorPath(addrB) / "user" / "regularActor")
        val localWatcher = newRecordingRef(RootActorPath(cluster.selfAddress) / "user" / "localWatcher")

        watcherRef.receive(RemoteWatcher.WatchRemote(regularWatchee, localWatcher))

        localWatcher.receivedSystemMessages should be(empty)
        regularWatchee.receivedSystemMessages.collect { case w: Watch => w } should have size 1
        watcherRef ! RemoteWatcher.Stats
        val stats = expectMsgType[RemoteWatcher.Stats]
        stats.watching should ===(1)
        // Keeps heartbeating until new incarnation UID is confirmed via HeartbeatRsp
        stats.watchingNodes should ===(1)
      } finally {
        removeMemberFromReadView(newB, MemberStatus.Exiting)
      }
    }

    "keep heartbeating for restarted tombstoned address until new UID HeartbeatRsp triggers reWatch and never spuriously quarantine cluster node" in {
      val watcherRef = newWatcher()
      val watcher = watcherRef.underlyingActor
      val addrB = peerAddress(25526)
      val oldB = member(addrB, 1L, MemberStatus.Removed)
      val newB = member(addrB, 2L, MemberStatus.Joining)

      watcherRef.receive(MemberTombstonesChanged(Set(oldB.uniqueAddress)))
      watcherRef.receive(MemberRemoved(oldB, MemberStatus.Down))
      watcher.quarantinedCalls.clear()
      watcher.addressTerminatedCalls.clear()

      watcherRef.receive(MemberJoined(newB))

      val oldWatchee = newRecordingRef(RootActorPath(addrB) / "system" / "sharding" / "oldRegion")
      val localWatcher = newRecordingRef(RootActorPath(cluster.selfAddress) / "user" / "coordinator")
      watcherRef.receive(RemoteWatcher.WatchRemote(oldWatchee, localWatcher))

      localWatcher.receivedSystemMessages should be(empty)
      oldWatchee.receivedSystemMessages.collect { case w: Watch => w } should have size 1
      watcher.watchingNodes should contain(addrB)

      // MemberUp / takeOverResponsibility must NOT stop heartbeating before newB's UID is confirmed
      watcherRef.receive(MemberUp(newB.copyUp(1)))
      watcher.watchingNodes should contain(addrB)

      // ReapUnreachableTick must NOT spuriously quarantine or AddressTerminated a live cluster node
      watcher.receive(RemoteWatcher.ExpectedFirstHeartbeat(addrB))
      watcher.reapUnreachable()
      watcher.quarantinedCalls.asScala should be(empty)
      watcher.addressTerminatedCalls.asScala should be(empty)

      // Stale HeartbeatRsp carrying tombstoned oldB UID must be ignored
      val remoteSender = newRecordingRef(RootActorPath(addrB) / "system" / "remote-watcher")
      val staleRsp =
        if (watcher.artery) RemoteWatcher.ArteryHeartbeatRsp(oldB.uniqueAddress.longUid)
        else RemoteWatcher.HeartbeatRsp(oldB.uniqueAddress.longUid.toInt)
      watcherRef.tell(staleRsp, remoteSender)
      watcher.watchingNodes should contain(addrB)
      oldWatchee.receivedSystemMessages.collect { case w: Watch => w } should have size 1

      // HeartbeatRsp carrying newB's UID triggers reWatch and hands responsibility back to cluster
      val newRsp =
        if (watcher.artery) RemoteWatcher.ArteryHeartbeatRsp(newB.uniqueAddress.longUid)
        else RemoteWatcher.HeartbeatRsp(newB.uniqueAddress.longUid.toInt)
      watcherRef.tell(newRsp, remoteSender)
      oldWatchee.receivedSystemMessages.collect { case w: Watch => w } should have size 2
      watcher.watchingNodes should not contain addrB
    }

    "preserve newer cluster incarnation state on stale old MemberRemoved and reWatch even if address was marked unreachable" in {
      val watcherRef = newWatcher()
      val watcher = watcherRef.underlyingActor
      val addrB = peerAddress(2557)
      // Use a Long UID with non-zero upper 32 bits and negative lower 32 bits to cover Artery 64-bit & Classic 32-bit sign-extension
      val oldUid = 0x1234567880000001L
      val newUid = 0x56789ABC80000002L
      val oldB = member(addrB, oldUid, MemberStatus.Removed)
      val newB = member(addrB, newUid, MemberStatus.Joining)

      watcherRef.receive(MemberTombstonesChanged(Set(oldB.uniqueAddress)))
      watcherRef.receive(MemberJoined(newB))

      val oldWatchee = newRecordingRef(RootActorPath(addrB) / "system" / "sharding" / "oldRegion")
      val localWatcher = newRecordingRef(RootActorPath(cluster.selfAddress) / "user" / "coordinator")
      watcherRef.receive(RemoteWatcher.WatchRemote(oldWatchee, localWatcher))
      watcher.watchingNodes should contain(addrB)

      // Late MemberRemoved for oldUid must NOT erase newB's clusterNodes entry, stop confirmation heartbeating,
      // or broadcast address-only AddressTerminated(addrB) against live newB watches
      watcherRef.receive(MemberRemoved(oldB, MemberStatus.Down))
      watcher.clusterNodes should contain(addrB)
      watcher.watchingNodes should contain(addrB)
      watcher.addressTerminatedCalls.asScala should be(empty)

      // Even if addrB had been marked unreachable before cluster took over, HeartbeatRsp(newUid) must still trigger reWatch
      watcher.unreachable += addrB
      val remoteSender = newRecordingRef(RootActorPath(addrB) / "system" / "remote-watcher")
      val newRsp =
        if (watcher.artery) RemoteWatcher.ArteryHeartbeatRsp(newUid)
        else RemoteWatcher.HeartbeatRsp(newUid.toInt)
      watcherRef.tell(newRsp, remoteSender)
      oldWatchee.receivedSystemMessages.collect { case w: Watch => w } should have size 2
      watcher.watchingNodes should not contain addrB
      watcher.unreachable should not contain addrB
    }

    "prefer active new incarnation when old Down incarnation and new incarnation coexist in CurrentClusterState" in {
      for ((oldUid, newUid, port) <- Seq((100L, 50L, 25528), (50L, 100L, 25529))) {
        val watcherRef = newWatcher()
        val watcher = watcherRef.underlyingActor
        val addrB = peerAddress(port)
        val oldDown = member(addrB, oldUid, MemberStatus.Down)
        val newJoining = member(addrB, newUid, MemberStatus.Joining)

        // Pre-existing watch on oldB actor before CurrentClusterState arrives with both incarnations
        val oldWatchee = newRecordingRef(RootActorPath(addrB) / "user" / "oldActor")
        val localWatcher = newRecordingRef(RootActorPath(cluster.selfAddress) / "user" / "localWatcher")
        watcherRef.receive(MemberUp(member(addrB, oldUid, MemberStatus.Up)))
        watcherRef.receive(RemoteWatcher.WatchRemote(oldWatchee, localWatcher))
        watcher.watchingNodes should not contain addrB

        // CurrentClusterState contains both oldDown and newJoining (regardless of UID sort order)
        val snapshot = CurrentClusterState(members = Gossip.emptyMembers + oldDown + newJoining)
        watcherRef.receive(snapshot)
        watcher.clusterNodes should contain(addrB)

        // Removing oldDown must NOT publish AddressTerminated(addrB), and MUST start confirmation heartbeating
        // so pre-existing watches on oldB are re-watched against newJoining
        watcherRef.receive(MemberTombstonesChanged(Set(oldDown.uniqueAddress)))
        watcherRef.receive(MemberRemoved(oldDown.copy(MemberStatus.Removed), MemberStatus.Down))
        watcher.clusterNodes should contain(addrB)
        watcher.addressTerminatedCalls.asScala should be(empty)
        watcher.watchingNodes should contain(addrB)

        val remoteSender = newRecordingRef(RootActorPath(addrB) / "system" / "remote-watcher")
        val newRsp =
          if (watcher.artery) RemoteWatcher.ArteryHeartbeatRsp(newUid)
          else RemoteWatcher.HeartbeatRsp(newUid.toInt)
        watcherRef.tell(newRsp, remoteSender)
        oldWatchee.receivedSystemMessages.collect { case w: Watch => w } should have size 2
        watcher.watchingNodes should not contain addrB
      }
    }

    "deliver Terminated for old-incarnation watchee when association to restarted cluster node is still quarantined" in {
      // Exercises real Artery quarantine + restart on same host:port without prior handshake to the new incarnation.
      def arteryConfig(port: Int): String =
        s"""
           |pekko.actor.provider = cluster
           |pekko.cluster.jmx.enabled = off
           |pekko.cluster.periodic-tasks-initial-delay = 120 seconds
           |pekko.coordinated-shutdown.run-by-actor-system-terminate = off
           |pekko.remote.artery.enabled = on
           |pekko.remote.artery.transport = tcp
           |pekko.remote.artery.canonical.hostname = "127.0.0.1"
           |pekko.remote.artery.canonical.port = $port
           |pekko.remote.watch-failure-detector.heartbeat-interval = 100ms
           |pekko.remote.watch-failure-detector.acceptable-heartbeat-pause = 10s
           |""".stripMargin

      val sysA = ActorSystem("QuarantinedRestartSpec", ConfigFactory.parseString(arteryConfig(0)))
      val sysB1 = ActorSystem("QuarantinedRestartSpec", ConfigFactory.parseString(arteryConfig(0)))
      var sysB2: ActorSystem = null
      try {
        val clusterA = Cluster(sysA)
        val clusterB1 = Cluster(sysB1)
        val addrB = clusterB1.selfAddress
        val basePort = addrB.port.get
        val oldB = member(addrB, clusterB1.selfUniqueAddress.longUid, MemberStatus.Removed)

        // Create an actor on old incarnation B1 and resolve its real RemoteActorRef from sysA
        sysB1.actorOf(Props(new Actor {
            def receive: Receive = { case msg => sender() ! msg }
          }), "oldRegion")
        val resolveProbe = TestProbe()(sysA)
        sysA.actorSelection(RootActorPath(addrB) / "user" / "oldRegion").tell(Identify("old"), resolveProbe.ref)
        val oldRegionRef = resolveProbe.expectMsgType[ActorIdentity](5.seconds).ref.get

        // Quarantine old incarnation B1 on sysA and verify association is quarantined
        val quarantineProbe = TestProbe()(sysA)
        sysA.eventStream.subscribe(quarantineProbe.ref, classOf[QuarantinedEvent])
        RARP(sysA).provider.quarantine(
          addrB,
          Some(oldB.uniqueAddress.longUid),
          "test old incarnation downed")
        quarantineProbe.expectMsgType[QuarantinedEvent](5.seconds)

        // Stop old incarnation B1 and start new incarnation B2 on the exact same host:port
        shutdown(sysB1, 10.seconds)
        sysB2 = ActorSystem("QuarantinedRestartSpec", ConfigFactory.parseString(arteryConfig(basePort)))
        val clusterB2 = Cluster(sysB2)
        val newB = member(addrB, clusterB2.selfUniqueAddress.longUid, MemberStatus.Joining)

        // Association on sysA is still quarantined (no handshake with B2 has occurred yet).
        // Inform sysA's real ClusterRemoteWatcher (and ClusterReadView): oldB removed/tombstoned, newB Joining
        sysA.eventStream.publish(MemberTombstonesChanged(Set(oldB.uniqueAddress)))
        sysA.eventStream.publish(MemberRemoved(oldB, MemberStatus.Down))
        sysA.eventStream.publish(MemberJoined(newB))
        awaitAssert {
          clusterA.state.members.exists(_.uniqueAddress == newB.uniqueAddress) should ===(true)
        }

        // Watch oldRegionRef from sysA while the association is still quarantined:
        // initial Watch is dropped by quarantined Association.send, but ClusterRemoteWatcher keeps
        // heartbeating via quarantine-piercing ActorSelection until B2 replies HeartbeatRsp(newUid)
        // and reWatch delivers Watch to B2, which replies DeathWatchNotification -> Terminated!
        val watchProbe = TestProbe()(sysA)
        watchProbe.watch(oldRegionRef)
        watchProbe.expectTerminated(oldRegionRef, 10.seconds)

        // Once B2's new UID is confirmed, ClusterRemoteWatcher stops heartbeating addrB
        val rwSelection = sysA.actorSelection("/system/remote-watcher")
        awaitAssert {
          rwSelection.tell(RemoteWatcher.Stats, resolveProbe.ref)
          resolveProbe.expectMsgType[RemoteWatcher.Stats](2.seconds).watchingNodes should ===(0)
        }

        // Watching a live actor on B2 must succeed without any forged Terminated
        sysB2.actorOf(Props(new Actor {
            def receive: Receive = { case msg => sender() ! msg }
          }), "liveRegion")
        sysA.actorSelection(RootActorPath(addrB) / "user" / "liveRegion").tell(Identify("live"), resolveProbe.ref)
        val liveRegionRef = resolveProbe.expectMsgType[ActorIdentity](5.seconds).ref.get
        watchProbe.watch(liveRegionRef)
        watchProbe.expectNoMessage(500.millis)
      } finally {
        if (sysB2 ne null) shutdown(sysB2, 10.seconds)
        shutdown(sysB1, 10.seconds)
        shutdown(sysA, 10.seconds)
      }
    }

    "ignore stale tombstoned incarnation in ClusterReadView when ClusterRemoteWatcher is ahead of ClusterReadView" in {
      val watcherRef = newWatcher()
      val addrStale = peerAddress(25525)
      val oldUp = member(addrStale, 1L, MemberStatus.Up)
      val oldRemoved = member(addrStale, 1L, MemberStatus.Removed)

      // ClusterReadView still contains oldUp while ClusterRemoteWatcher has already processed removal + tombstone
      try {
        publishMemberUpToReadView(oldUp)

        watcherRef.receive(MemberTombstonesChanged(Set(oldRemoved.uniqueAddress)))
        watcherRef.receive(MemberRemoved(oldRemoved, MemberStatus.Down))

        val deadWatchee = newRecordingRef(RootActorPath(addrStale) / "user" / "deadActor")
        val localWatcher = newRecordingRef(RootActorPath(cluster.selfAddress) / "user" / "localWatcher")
        watcherRef.receive(RemoteWatcher.WatchRemote(deadWatchee, localWatcher))

        localWatcher.receivedSystemMessages should ===(
          Vector(DeathWatchNotification(deadWatchee, existenceConfirmed = false, addressTerminated = true)))
        deadWatchee.receivedSystemMessages should be(empty)
        watcherRef ! RemoteWatcher.Stats
        val stats = expectMsgType[RemoteWatcher.Stats]
        stats.watching should ===(0)
        stats.watchingNodes should ===(0)
      } finally {
        removeMemberFromReadView(oldRemoved, MemberStatus.Down)
      }
    }

    "still trigger immediate DeathWatchNotification for genuinely removed non-member non-sharding address" in {
      val watcherRef = newWatcher()
      val addrC = peerAddress(25524)
      val oldC = member(addrC, 1L, MemberStatus.Removed)

      watcherRef.receive(MemberTombstonesChanged(Set(oldC.uniqueAddress)))
      watcherRef.receive(MemberRemoved(oldC, MemberStatus.Down))

      val deadWatchee = newRecordingRef(RootActorPath(addrC) / "user" / "deadActor")
      val localWatcher = newRecordingRef(RootActorPath(cluster.selfAddress) / "user" / "localWatcher")

      watcherRef.receive(RemoteWatcher.WatchRemote(deadWatchee, localWatcher))

      localWatcher.receivedSystemMessages should ===(
        Vector(DeathWatchNotification(deadWatchee, existenceConfirmed = false, addressTerminated = true)))
      deadWatchee.receivedSystemMessages should be(empty)
    }

    "enroll all pre-existing watchees for reWatch even when a new watch already populated watchingNodes" in {
      val watcherRef = newWatcher()
      val watcher = watcherRef.underlyingActor
      val addrB = peerAddress(25530)
      val oldB = member(addrB, 1L, MemberStatus.Up)
      val oldRemoved = oldB.copy(MemberStatus.Removed)
      val newB = member(addrB, 2L, MemberStatus.Up)

      // w0 is watched while oldB is healthy Up (tracked in `watching`, not in `watcheeByNodes`)
      watcherRef.receive(MemberUp(oldB))
      val oldWatchee = newRecordingRef(RootActorPath(addrB) / "user" / "oldActor0")
      val newWatchee = newRecordingRef(RootActorPath(addrB) / "user" / "newActor1")
      val localWatcher = newRecordingRef(RootActorPath(cluster.selfAddress) / "user" / "localWatcher")
      watcherRef.receive(RemoteWatcher.WatchRemote(oldWatchee, localWatcher))
      oldWatchee.receivedSystemMessages.collect { case w: Watch => w } should have size 1
      watcher.watchingNodes should not contain addrB

      try {
        // ClusterReadView advances first: oldB tombstoned & removed, newB Up
        awaitAssert {
          system.eventStream.publish(MemberTombstonesChanged(Set(oldRemoved.uniqueAddress)))
          cluster.state.memberTombstones should ===(Set(oldRemoved.uniqueAddress))
        }
        publishMemberUpToReadView(newB)

        // Interleaved WatchRemote(newWatchee) arrives before ClusterRemoteWatcher processes MemberRemoved(oldB):
        // both newWatchee AND pre-existing oldWatchee must be enrolled in watcheeByNodes(addrB)
        watcherRef.receive(RemoteWatcher.WatchRemote(newWatchee, localWatcher))
        watcher.watchingNodes should contain(addrB)

        watcherRef.receive(MemberTombstonesChanged(Set(oldRemoved.uniqueAddress)))
        watcherRef.receive(MemberRemoved(oldRemoved, MemberStatus.Down))
        watcherRef.receive(MemberUp(newB))
        watcher.watchingNodes should contain(addrB)

        val remoteSender = newRecordingRef(RootActorPath(addrB) / "system" / "remote-watcher")
        val newRsp =
          if (watcher.artery) RemoteWatcher.ArteryHeartbeatRsp(newB.uniqueAddress.longUid)
          else RemoteWatcher.HeartbeatRsp(newB.uniqueAddress.longUid.toInt)
        watcherRef.tell(newRsp, remoteSender)

        // Both oldWatchee and newWatchee MUST receive the reWatch system message
        oldWatchee.receivedSystemMessages.collect { case w: Watch => w } should have size 2
        newWatchee.receivedSystemMessages.collect { case w: Watch => w } should have size 2
        watcher.watchingNodes should not contain addrB
      } finally {
        awaitAssert {
          system.eventStream.publish(MemberTombstonesChanged(Set.empty))
          cluster.state.memberTombstones should be(empty)
        }
        removeMemberFromReadView(newB, MemberStatus.Exiting)
      }
    }

    "start confirmation heartbeating when MemberDowned and new MemberJoined coexist and keep heartbeating across ambiguous active incarnations" in {
      // Part 1: MemberDowned(oldB) followed by MemberJoined(newB) before oldB is removed/tombstoned
      val watcherRef1 = newWatcher()
      val watcher1 = watcherRef1.underlyingActor
      val addrB1 = peerAddress(25531)
      val oldUp1 = member(addrB1, 10L, MemberStatus.Up)
      val oldDown1 = oldUp1.copy(MemberStatus.Down)
      val newJoining1 = member(addrB1, 20L, MemberStatus.Joining)

      val oldWatchee1 = newRecordingRef(RootActorPath(addrB1) / "user" / "oldActor")
      val localWatcher1 = newRecordingRef(RootActorPath(cluster.selfAddress) / "user" / "localWatcher1")
      watcherRef1.receive(MemberUp(oldUp1))
      watcherRef1.receive(RemoteWatcher.WatchRemote(oldWatchee1, localWatcher1))
      watcher1.watchingNodes should not contain addrB1

      watcherRef1.receive(MemberDowned(oldDown1))
      watcherRef1.receive(MemberJoined(newJoining1))
      watcher1.watchingNodes should contain(addrB1)

      val remoteSender1 = newRecordingRef(RootActorPath(addrB1) / "system" / "remote-watcher")
      val staleRsp1 =
        if (watcher1.artery) RemoteWatcher.ArteryHeartbeatRsp(10L)
        else RemoteWatcher.HeartbeatRsp(10)
      watcherRef1.tell(staleRsp1, remoteSender1)
      watcher1.watchingNodes should contain(addrB1)
      oldWatchee1.receivedSystemMessages.collect { case w: Watch => w } should have size 1

      val newRsp1 =
        if (watcher1.artery) RemoteWatcher.ArteryHeartbeatRsp(20L)
        else RemoteWatcher.HeartbeatRsp(20)
      watcherRef1.tell(newRsp1, remoteSender1)
      oldWatchee1.receivedSystemMessages.collect { case w: Watch => w } should have size 2
      watcher1.watchingNodes should not contain addrB1

      // Part 2: Split-brain coexistence of oldJoining(uid=10) and newUp(uid=20) before oldJoining is downed
      val watcherRef2 = newWatcher()
      val watcher2 = watcherRef2.underlyingActor
      val addrB2 = peerAddress(25532)
      val oldJoining2 = member(addrB2, 10L, MemberStatus.Joining)
      val newUp2 = member(addrB2, 20L, MemberStatus.Up)
      val watchee2 = newRecordingRef(RootActorPath(addrB2) / "user" / "actor2")
      val localWatcher2 = newRecordingRef(RootActorPath(cluster.selfAddress) / "user" / "localWatcher2")

      watcherRef2.receive(CurrentClusterState(members = Gossip.emptyMembers + oldJoining2 + newUp2))
      watcherRef2.receive(RemoteWatcher.WatchRemote(watchee2, localWatcher2))
      watcher2.watchingNodes should contain(addrB2)

      // Stale HeartbeatRsp(10) while both incarnations appear active must NOT stop confirmation heartbeating
      val remoteSender2 = newRecordingRef(RootActorPath(addrB2) / "system" / "remote-watcher")
      watcherRef2.tell(staleRsp1, remoteSender2)
      watcher2.watchingNodes should contain(addrB2)

      // Once oldJoining2 is marked Down, HeartbeatRsp(20) confirms newUp2 and hands responsibility back to cluster
      watcherRef2.receive(MemberDowned(oldJoining2.copy(MemberStatus.Down)))
      watcher2.watchingNodes should contain(addrB2)
      val newRsp2 =
        if (watcher2.artery) RemoteWatcher.ArteryHeartbeatRsp(20L)
        else RemoteWatcher.HeartbeatRsp(20)
      watcherRef2.tell(newRsp2, remoteSender2)
      watcher2.watchingNodes should not contain addrB2
    }

    "not forge DeathWatchNotification or AddressTerminated across publishDiff event split when ClusterReadView lags" in {
      val watcherRef = newWatcher()
      val watcher = watcherRef.underlyingActor
      val addrB = peerAddress(25533)
      val oldUp = member(addrB, 1L, MemberStatus.Up)
      val oldRemoved = oldUp.copy(MemberStatus.Removed)
      val newJoining = member(addrB, 2L, MemberStatus.Joining)

      watcherRef.receive(MemberUp(oldUp))

      // Simulate ClusterDomainEventPublisher.publishChanges updating latestPublishedGossip synchronously
      // before publishDiff emits MemberTombstonesChanged -> MemberRemoved(oldB) -> MemberJoined(newB),
      // while ClusterReadView has not processed any of those events yet.
      val publishedGossip = Gossip(
        members = Gossip.emptyMembers + newJoining,
        tombstones = Map(oldRemoved.uniqueAddress -> 1000L))
      try {
        cluster.updateLatestPublishedGossip(publishedGossip)

        // Step 1 of publishDiff: MemberTombstonesChanged arrives first
        watcherRef.receive(MemberTombstonesChanged(Set(oldRemoved.uniqueAddress)))

        // Interleaved WatchRemote for actor on newJoining arrives before MemberJoined(newJoining)
        val liveWatchee = newRecordingRef(RootActorPath(addrB) / "user" / "liveActor")
        val localWatcher = newRecordingRef(RootActorPath(cluster.selfAddress) / "user" / "localWatcher")
        watcherRef.receive(RemoteWatcher.WatchRemote(liveWatchee, localWatcher))
        localWatcher.receivedSystemMessages should be(empty)
        watcher.watchingNodes should contain(addrB)

        // Step 2 of publishDiff: MemberRemoved(oldB) arrives before MemberJoined(newB)
        watcherRef.receive(MemberRemoved(oldRemoved, MemberStatus.Down))
        watcher.addressTerminatedCalls.asScala should be(empty)
        watcher.clusterNodes should contain(addrB)

        // Step 3 of publishDiff: MemberJoined(newB) arrives
        watcherRef.receive(MemberJoined(newJoining))
        localWatcher.receivedSystemMessages should be(empty)
        watcher.addressTerminatedCalls.asScala should be(empty)
      } finally {
        cluster.updateLatestPublishedGossip(Gossip.empty)
      }
    }

    "short-circuit dead watches without tombstones despite lagging ClusterReadView and publish AddressTerminated on snapshot removal" in {
      // Part 1: MemberRemoved with empty tombstones while ClusterReadView still lags with oldUp
      val watcherRef1 = newWatcher()
      val addrDead = peerAddress(25534)
      val oldUp = member(addrDead, 1L, MemberStatus.Up)
      val oldRemoved = oldUp.copy(MemberStatus.Removed)
      try {
        publishMemberUpToReadView(oldUp)
        watcherRef1.receive(MemberUp(oldUp))
        watcherRef1.receive(MemberTombstonesChanged(Set.empty))
        watcherRef1.receive(MemberRemoved(oldRemoved, MemberStatus.Exiting))

        val deadWatchee = newRecordingRef(RootActorPath(addrDead) / "user" / "deadActor")
        val localWatcher = newRecordingRef(RootActorPath(cluster.selfAddress) / "user" / "localWatcher")
        watcherRef1.receive(RemoteWatcher.WatchRemote(deadWatchee, localWatcher))

        localWatcher.receivedSystemMessages should ===(
          Vector(DeathWatchNotification(deadWatchee, existenceConfirmed = false, addressTerminated = true)))
      } finally {
        removeMemberFromReadView(oldRemoved, MemberStatus.Exiting)
      }

      // Part 2: CurrentClusterState snapshot dropping a tracked cluster address must unwatch and publish AddressTerminated
      val watcherRef2 = newWatcher()
      val watcher2 = watcherRef2.underlyingActor
      val addrSnap = peerAddress(25535)
      val snapMember = member(addrSnap, 1L, MemberStatus.Up)
      val snapWatchee = newRecordingRef(RootActorPath(addrSnap) / "user" / "snapActor")
      val snapLocalWatcher = newRecordingRef(RootActorPath(cluster.selfAddress) / "user" / "snapWatcher")

      watcherRef2.receive(CurrentClusterState(members = Gossip.emptyMembers + snapMember))
      watcherRef2.receive(RemoteWatcher.WatchRemote(snapWatchee, snapLocalWatcher))
      watcher2.clusterNodes should contain(addrSnap)

      watcherRef2.receive(CurrentClusterState(members = Gossip.emptyMembers))
      watcher2.clusterNodes should not contain addrSnap
      watcher2.addressTerminatedCalls.asScala.toVector should ===(Vector(addrSnap))
    }

    "not regress terminating status from latestPublishedGossip when clusterNodeMembers lags" in {
      val watcherRef = newWatcher()
      val watcher = watcherRef.underlyingActor
      val addrB = peerAddress(25536)
      val oldUp = member(addrB, 10L, MemberStatus.Up)
      val oldDown = oldUp.copy(MemberStatus.Down)
      val newJoining = member(addrB, 20L, MemberStatus.Joining)

      val oldWatchee = newRecordingRef(RootActorPath(addrB) / "user" / "oldActor")
      val localWatcher = newRecordingRef(RootActorPath(cluster.selfAddress) / "user" / "localWatcher")
      watcherRef.receive(MemberUp(oldUp))
      watcherRef.receive(RemoteWatcher.WatchRemote(oldWatchee, localWatcher))
      watcher.watchingNodes should not contain addrB

      // ClusterDomainEventPublisher advances latestPublishedGossip with oldDown + newJoining before
      // MemberDowned(oldDown) has been processed by ClusterRemoteWatcher (so clusterNodeMembers still has oldUp).
      val publishedGossip = Gossip(members = Gossip.emptyMembers + oldDown + newJoining)
      try {
        cluster.updateLatestPublishedGossip(publishedGossip)
        watcherRef.receive(MemberJoined(newJoining))
        watcher.watchingNodes should contain(addrB)

        val remoteSender = newRecordingRef(RootActorPath(addrB) / "system" / "remote-watcher")
        val staleRsp =
          if (watcher.artery) RemoteWatcher.ArteryHeartbeatRsp(10L)
          else RemoteWatcher.HeartbeatRsp(10)
        watcherRef.tell(staleRsp, remoteSender)
        // Stale HeartbeatRsp from downed oldB must be ignored despite lagging clusterNodeMembers(oldUp)
        oldWatchee.receivedSystemMessages.collect { case w: Watch => w } should have size 1
        watcher.watchingNodes should contain(addrB)

        // HeartbeatRsp from uniquely active newJoining must trigger reWatch and confirm newB immediately
        val newRsp =
          if (watcher.artery) RemoteWatcher.ArteryHeartbeatRsp(20L)
          else RemoteWatcher.HeartbeatRsp(20)
        watcherRef.tell(newRsp, remoteSender)
        oldWatchee.receivedSystemMessages.collect { case w: Watch => w } should have size 2
        watcher.watchingNodes should not contain addrB
      } finally {
        cluster.updateLatestPublishedGossip(Gossip.empty)
      }
    }

    "preserve unconfirmed removedIncarnations across MemberTombstonesChanged and not resurrect removed members on stale MemberUp" in {
      // Part 1: Stale MemberUp for an already-removed incarnation (with empty tombstones) must not resurrect it
      val watcherRef1 = newWatcher()
      val watcher1 = watcherRef1.underlyingActor
      val addrDead = peerAddress(25537)
      val deadMember = member(addrDead, 1L, MemberStatus.Up)

      watcherRef1.receive(MemberUp(deadMember))
      watcherRef1.receive(MemberTombstonesChanged(Set.empty))
      watcherRef1.receive(MemberRemoved(deadMember.copy(MemberStatus.Removed), MemberStatus.Exiting))
      watcher1.clusterNodes should not contain addrDead

      watcherRef1.receive(MemberUp(deadMember))
      watcher1.clusterNodes should not contain addrDead

      // Part 2: MemberTombstonesChanged(Set.empty) while confirmedClusterNodeUids still holds an older UID (inc2)
      // and inc3 is unconfirmed must keep inc1 in removedIncarnations so stale HeartbeatRsp(inc1) is still ignored
      val watcherRef2 = newWatcher()
      val watcher2 = watcherRef2.underlyingActor
      val addrB = peerAddress(25538)
      val inc1 = member(addrB, 1L, MemberStatus.Up)
      val inc2 = member(addrB, 2L, MemberStatus.Up)
      val inc3 = member(addrB, 3L, MemberStatus.Joining)

      val watchee = newRecordingRef(RootActorPath(addrB) / "user" / "actor")
      val localWatcher = newRecordingRef(RootActorPath(cluster.selfAddress) / "user" / "localWatcher")
      val remoteSender = newRecordingRef(RootActorPath(addrB) / "system" / "remote-watcher")

      // inc1 removed with tombstone -> inc2 joins and is confirmed (confirmedClusterNodeUids(addrB) = 2L)
      watcherRef2.receive(MemberUp(inc1))
      watcherRef2.receive(RemoteWatcher.WatchRemote(watchee, localWatcher))
      watcherRef2.receive(MemberTombstonesChanged(Set(inc1.uniqueAddress)))
      watcherRef2.receive(MemberRemoved(inc1.copy(MemberStatus.Removed), MemberStatus.Down))
      watcherRef2.receive(MemberUp(inc2))
      watcher2.watchingNodes should contain(addrB)
      val rsp2 =
        if (watcher2.artery) RemoteWatcher.ArteryHeartbeatRsp(2L)
        else RemoteWatcher.HeartbeatRsp(2)
      watcherRef2.tell(rsp2, remoteSender)
      watcher2.watchingNodes should not contain addrB
      watchee.receivedSystemMessages.collect { case w: Watch => w } should have size 2

      // inc2 is downed and inc3 joins before MemberRemoved(inc2) arrives, so confirmedClusterNodeUids still holds 2L;
      // inc1's tombstone then expires via MemberTombstonesChanged(Set.empty).
      watcherRef2.receive(MemberDowned(inc2.copy(MemberStatus.Down)))
      watcherRef2.receive(MemberJoined(inc3))
      watcher2.watchingNodes should contain(addrB)
      watcherRef2.receive(MemberTombstonesChanged(Set.empty))

      // Stale HeartbeatRsp from inc1 must still be ignored rather than triggering a spurious reWatch/UID overwrite
      val staleRsp1 =
        if (watcher2.artery) RemoteWatcher.ArteryHeartbeatRsp(1L)
        else RemoteWatcher.HeartbeatRsp(1)
      watcherRef2.tell(staleRsp1, remoteSender)
      watchee.receivedSystemMessages.collect { case w: Watch => w } should have size 2
      watcher2.watchingNodes should contain(addrB)

      val rsp3 =
        if (watcher2.artery) RemoteWatcher.ArteryHeartbeatRsp(3L)
        else RemoteWatcher.HeartbeatRsp(3)
      watcherRef2.tell(rsp3, remoteSender)
      watchee.receivedSystemMessages.collect { case w: Watch => w } should have size 3
      watcher2.watchingNodes should not contain addrB
    }
  }
}
