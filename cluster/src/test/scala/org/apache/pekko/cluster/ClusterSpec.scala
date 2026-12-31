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

package org.apache.pekko.cluster

import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicInteger
import javax.management.ObjectName

import scala.concurrent.{ Await, Future, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.actor.ActorIdentity
import pekko.actor.ActorSystem
import pekko.actor.Address
import pekko.actor.CoordinatedShutdown
import pekko.actor.ExtendedActorSystem
import pekko.actor.Identify
import pekko.actor.LocalActorRef
import pekko.actor.Props
import pekko.cluster.ClusterEvent.MemberEvent
import pekko.cluster.ClusterEvent._
import pekko.cluster.InternalClusterAction._
import pekko.stream.Materializer
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source
import pekko.stream.scaladsl.StreamRefs
import pekko.testkit.ImplicitSender
import pekko.testkit.PekkoSpec
import pekko.testkit.TestActorRef
import pekko.testkit.TestProbe
import pekko.util.Version

import com.typesafe.config.ConfigFactory

object ClusterSpec {
  val config = """
    pekko.cluster {
      downing-provider-class = org.apache.pekko.cluster.testkit.AutoDowning
      testkit.auto-down-unreachable-after = 0s
      periodic-tasks-initial-delay = 120 seconds // turn off scheduled tasks
      publish-stats-interval = 0 s # always, when it happens
      failure-detector.implementation-class = org.apache.pekko.cluster.FailureDetectorPuppet
      app-version = "1.2.3"
    }
    pekko.actor.provider = "cluster"
    pekko.remote.log-remote-lifecycle-events = off
    pekko.remote.classic.netty.tcp.port = 0
    pekko.remote.artery.canonical.port = 0
    """

  final case class GossipTo(address: Address)
}

class ClusterSpec extends PekkoSpec(ClusterSpec.config) with ImplicitSender {

  val selfAddress = system.asInstanceOf[ExtendedActorSystem].provider.getDefaultAddress

  val cluster = Cluster(system)
  def clusterView = cluster.readView

  def leaderActions(): Unit =
    cluster.clusterCore ! LeaderActionsTick

  "A Cluster" must {

    "use the address of the remote transport" in {
      cluster.selfAddress should ===(selfAddress)
    }

    "register jmx mbean" in {
      val name = new ObjectName("pekko:type=Cluster")
      val info = ManagementFactory.getPlatformMBeanServer.getMBeanInfo(name)
      info.getAttributes.length should be > 0
      info.getOperations.length should be > 0
    }

    "reply with InitJoinNack for InitJoin before joining" in {
      system.actorSelection("/system/cluster/core/daemon") ! InitJoin(system.settings.config)
      expectMsgType[InitJoinNack]
    }

    "fail fast in a join if invalid chars in host names, e.g. docker host given name" in {
      val addresses =
        Seq(Address("pekko", "sys", Some("in_valid"), Some(0)), Address("pekko", "sys", Some("invalid._org"), Some(0)))

      addresses.foreach(a => intercept[IllegalArgumentException](cluster.join(a)))
      intercept[IllegalArgumentException](cluster.joinSeedNodes(addresses))
    }

    "not fail fast to attempt a join with valid chars in host names" in {
      val addresses = Seq(
        Address("pekko", "sys", Some("localhost"), Some(0)),
        Address("pekko", "sys", Some("is_valid.org"), Some(0)),
        Address("pekko", "sys", Some("fu.is_valid.org"), Some(0)),
        Address("pekko", "sys", Some("fu_.is_valid.org"), Some(0)))

      addresses.foreach(cluster.join)
      cluster.joinSeedNodes(addresses)
    }

    "initially become singleton cluster when joining itself and reach convergence" in {
      clusterView.members.size should ===(0)
      cluster.join(selfAddress)
      leaderActions() // Joining -> Up
      awaitCond(clusterView.isSingletonCluster)
      clusterView.self.address should ===(selfAddress)
      clusterView.members.map(_.address) should ===(Set(selfAddress))
      awaitAssert(clusterView.status should ===(MemberStatus.Up))
      clusterView.self.appVersion should ===(Version("1.2.3"))
      clusterView.members.find(_.address == selfAddress).get.appVersion should ===(Version("1.2.3"))
    }

    "reply with InitJoinAck for InitJoin after joining" in {
      system.actorSelection("/system/cluster/core/daemon") ! InitJoin(system.settings.config)
      expectMsgType[InitJoinAck]
    }

    "publish initial state as snapshot to subscribers" in {
      try {
        cluster.subscribe(testActor, ClusterEvent.InitialStateAsSnapshot, classOf[ClusterEvent.MemberEvent])
        expectMsgClass(classOf[ClusterEvent.CurrentClusterState])
      } finally {
        cluster.unsubscribe(testActor)
      }
    }

    "publish initial state as events to subscribers" in {
      try {
        cluster.subscribe(testActor, ClusterEvent.InitialStateAsEvents, classOf[ClusterEvent.MemberEvent])
        expectMsgClass(classOf[ClusterEvent.MemberUp])
      } finally {
        cluster.unsubscribe(testActor)
      }
    }

    "send CurrentClusterState to one receiver when requested" in {
      cluster.sendCurrentClusterState(testActor)
      expectMsgClass(classOf[ClusterEvent.CurrentClusterState])
    }

    // this should be the last test step, since the cluster is shutdown
    "publish MemberRemoved when shutdown" in {
      cluster.subscribe(testActor, classOf[ClusterEvent.MemberRemoved])
      // first, is in response to the subscription
      expectMsgClass(classOf[ClusterEvent.CurrentClusterState])

      cluster.shutdown()
      expectMsgType[ClusterEvent.MemberRemoved].member.address should ===(selfAddress)
    }

    "preserve ClusterReadView state when MemberEvent or MemberRemoved arrives for an old incarnation on selfAddress" in {
      val sys2 = ActorSystem(
        "ClusterReadViewIncarnation",
        ConfigFactory.parseString("""
        pekko.actor.provider = cluster
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.coordinated-shutdown.run-by-actor-system-terminate = off
        """))
      try {
        val c = Cluster(sys2)
        c.join(c.selfAddress)
        awaitAssert {
          c.selfMember.status should ===(MemberStatus.Up)
          c.state.leader should ===(Some(c.selfAddress))
        }

        val oldSelfUid = c.selfUniqueAddress.longUid - 1L
        val oldSelfDown = TestMember.withUniqueAddress(
          UniqueAddress(c.selfAddress, oldSelfUid),
          MemberStatus.Down,
          c.selfRoles,
          c.selfDataCenter)

        // MemberEvent for an old incarnation sharing selfAddress must not corrupt selfMember
        sys2.eventStream.publish(MemberDowned(oldSelfDown))
        awaitAssert {
          c.state.members.exists(_.uniqueAddress == oldSelfDown.uniqueAddress) should ===(true)
        }
        c.selfMember.uniqueAddress should ===(c.selfUniqueAddress)
        c.selfMember.status should ===(MemberStatus.Up)
        c.readView.isAvailable should ===(true)

        // MemberRemoved for the old incarnation must only remove the old incarnation, not trigger selfRemoved()
        sys2.eventStream.publish(MemberRemoved(oldSelfDown.copy(MemberStatus.Removed), MemberStatus.Down))
        awaitAssert {
          c.state.members.exists(_.uniqueAddress == oldSelfDown.uniqueAddress) should ===(false)
        }
        c.selfMember.uniqueAddress should ===(c.selfUniqueAddress)
        c.selfMember.status should ===(MemberStatus.Up)
        c.readView.isAvailable should ===(true)
        c.state.members.map(_.uniqueAddress) should contain(c.selfUniqueAddress)
        c.state.leader should ===(Some(c.selfAddress))

        // MemberRemoved for selfUniqueAddress itself must still trigger selfRemoved()
        val selfRemovedMember = c.selfMember.copy(MemberStatus.Removed)
        sys2.eventStream.publish(MemberRemoved(selfRemovedMember, MemberStatus.Exiting))
        awaitAssert {
          c.selfMember.status should ===(MemberStatus.Removed)
          c.state.members should be(empty)
          c.state.leader should ===(None)
        }
      } finally shutdown(sys2)
    }

    "allow join and leave with local address" in {
      val sys2 = ActorSystem(
        "ClusterSpec2",
        ConfigFactory.parseString("""
        pekko.actor.provider = "cluster"
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        """))
      try {
        val ref = sys2.actorOf(Props.empty)
        Cluster(sys2).join(ref.path.address) // address doesn't contain full address information
        within(5.seconds) {
          awaitAssert {
            Cluster(sys2).state.members.size should ===(1)
            Cluster(sys2).state.members.head.status should ===(MemberStatus.Up)
          }
        }
        Cluster(sys2).leave(ref.path.address)
        within(5.seconds) {
          awaitAssert {
            Cluster(sys2).isTerminated should ===(true)
          }
        }
      } finally {
        shutdown(sys2)
      }
    }

    "allow to resolve remotePathOf any actor" in {
      testActor.path.address.host should ===(None)
      cluster.remotePathOf(testActor).uid should ===(testActor.path.uid)
      cluster.remotePathOf(testActor).address should ===(selfAddress)
    }

    "leave via CoordinatedShutdown.run" in {
      val sys2 = ActorSystem(
        "ClusterSpec2",
        ConfigFactory.parseString("""
        pekko.actor.provider = "cluster"
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        """))
      try {
        val probe = TestProbe()(sys2)
        Cluster(sys2).subscribe(probe.ref, classOf[MemberEvent])
        probe.expectMsgType[CurrentClusterState]
        Cluster(sys2).join(Cluster(sys2).selfAddress)
        probe.expectMsgType[MemberUp]

        CoordinatedShutdown(sys2).run(CoordinatedShutdown.UnknownReason)
        probe.expectMsgType[MemberLeft]
        probe.expectMsgType[MemberExited]
        val removed = probe.expectMsgType[MemberRemoved]
        removed.previousStatus should ===(MemberStatus.Exiting)
      } finally {
        shutdown(sys2)
      }
    }

    "wait for Exiting in CoordinatedShutdown when a Welcome is queued ahead of the wait-exiting check" in {
      val sys2 = ActorSystem(
        "ClusterSpecWaitExiting",
        ConfigFactory.parseString("""
        pekko.actor.provider = "cluster"
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.periodic-tasks-initial-delay = 120 seconds
        pekko.coordinated-shutdown.run-by-actor-system-terminate = off
        pekko.coordinated-shutdown.terminate-actor-system = off
        """))
      try {
        val c2 = Cluster(sys2)
        val probe = TestProbe()(sys2)
        c2.subscribe(probe.ref, classOf[MemberEvent])
        probe.expectMsgType[CurrentClusterState]

        val core = c2.clusterCore.asInstanceOf[LocalActorRef]
        val selfUp = Member(c2.selfUniqueAddress, c2.selfRoles, c2.settings.AppVersion).copyUp(1)

        // Queue a Welcome for the not yet joined node and then start CoordinatedShutdown at cluster-exiting,
        // while the core is suspended. The wait-exiting task must not decide that the node has not joined
        // by looking at the core's state from outside, before the core has handled the Welcome.
        core.suspend()
        val runFuture =
          try {
            awaitCond(core.underlying.mailbox.isSuspended)
            core ! Welcome(c2.selfUniqueAddress, Gossip(Gossip.emptyMembers + selfUp))
            val f = CoordinatedShutdown(sys2)
              .run(CoordinatedShutdown.UnknownReason, Some(CoordinatedShutdown.PhaseClusterExiting))
            awaitCond(core.underlying.mailbox.numberOfMessages >= 2)
            f
          } finally core.resume(causedByFailure = null)

        // The node is now Up and the wait-exiting task waits for Exiting.
        probe.expectMsgType[MemberUp].member.uniqueAddress should ===(c2.selfUniqueAddress)
        c2.leave(c2.selfAddress)
        probe.expectMsgType[MemberLeft]
        runFuture.isCompleted should ===(false)
        c2.clusterCore ! LeaderActionsTick
        probe.expectMsgType[MemberExited]
        probe.expectMsgType[MemberRemoved].previousStatus should ===(MemberStatus.Exiting)
        Await.result(runFuture, remainingOrDefault) should ===(Done)
      } finally {
        shutdown(sys2)
      }
    }

    "complete CoordinatedShutdownLeave when the cluster state does not contain this node" in {
      val sys2 = ActorSystem(
        "ClusterSpecLeaveNotMember",
        ConfigFactory.parseString("""
        pekko.actor.provider = "cluster"
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.periodic-tasks-initial-delay = 120 seconds
        pekko.coordinated-shutdown.run-by-actor-system-terminate = off
        """))
      try {
        val c2 = Cluster(sys2)
        val probe = TestProbe()(sys2)
        c2.subscribe(probe.ref, classOf[MemberEvent])
        probe.expectMsgType[CurrentClusterState]

        // This node has not joined. Give the publisher a state that has another member but not this node.
        val publisher = sys2.actorSelection(c2.clusterCore.path.parent / "publisher").resolveOne(5.seconds).futureValue
        val otherNode = UniqueAddress(c2.selfAddress.copy(system = "other"), 42L)
        val otherUp = Member(otherNode, c2.selfRoles, c2.settings.AppVersion).copyUp(1)
        publisher ! PublishChanges(
          MembershipState(Gossip(Gossip.emptyMembers + otherUp), c2.selfUniqueAddress, c2.selfDataCenter, 1))
        probe.expectMsgType[MemberUp].member.uniqueAddress should ===(otherNode)

        val leaveProbe = TestProbe()(sys2)
        val leaveActor = sys2.actorOf(CoordinatedShutdownLeave.props())
        leaveProbe.watch(leaveActor)
        leaveActor.tell(CoordinatedShutdownLeave.LeaveReq, leaveProbe.ref)
        leaveProbe.expectMsg(Done)
        leaveProbe.expectTerminated(leaveActor)
      } finally {
        shutdown(sys2)
      }
    }

    "complete CoordinatedShutdownLeave when this node is downed" in {
      val sys2 = ActorSystem(
        "ClusterSpecLeaveDowned",
        ConfigFactory.parseString("""
        pekko.actor.provider = "cluster"
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.periodic-tasks-initial-delay = 120 seconds
        pekko.coordinated-shutdown.run-by-actor-system-terminate = off
        """))
      try {
        val c2 = Cluster(sys2)
        val probe = TestProbe()(sys2)
        c2.subscribe(probe.ref, classOf[MemberEvent])
        probe.expectMsgType[CurrentClusterState]

        // Give the publisher a state where this node is Up while the cluster core has not joined,
        // so the Leave sent by CoordinatedShutdownLeave is ignored and only a later event can complete it.
        val publisher = sys2.actorSelection(c2.clusterCore.path.parent / "publisher").resolveOne(5.seconds).futureValue
        val selfUp = Member(c2.selfUniqueAddress, c2.selfRoles, c2.settings.AppVersion).copyUp(1)
        publisher ! PublishChanges(
          MembershipState(Gossip(Gossip.emptyMembers + selfUp), c2.selfUniqueAddress, c2.selfDataCenter, 1))
        probe.expectMsgType[MemberUp].member.uniqueAddress should ===(c2.selfUniqueAddress)

        val leaveProbe = TestProbe()(sys2)
        val leaveActor = sys2.actorOf(CoordinatedShutdownLeave.props())
        leaveProbe.watch(leaveActor)
        leaveActor.tell(CoordinatedShutdownLeave.LeaveReq, leaveProbe.ref)

        // The subscription goes leaveActor -> clusterCore -> publisher, and the snapshot comes back to leaveActor.
        // Wait for each step so that the snapshot (this node Up) has been handled before MemberDowned is published.
        val barrierProbe = TestProbe()(sys2)
        List(leaveActor, c2.clusterCore, publisher, leaveActor).foreach { ref =>
          barrierProbe.send(ref, Identify(None))
          barrierProbe.expectMsg(ActorIdentity(None, Some(ref)))
        }
        leaveProbe.expectNoMessage(100.millis)

        sys2.eventStream.publish(MemberDowned(selfUp.copy(MemberStatus.Down)))
        leaveProbe.expectMsg(Done)
        leaveProbe.expectTerminated(leaveActor)
      } finally {
        shutdown(sys2)
      }
    }

    "send Leave again from CoordinatedShutdownLeave when the first one was dropped before the Welcome" in {
      val sys2 = ActorSystem(
        "ClusterSpecLeaveRetry",
        ConfigFactory.parseString("""
        pekko.actor.provider = "cluster"
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.periodic-tasks-initial-delay = 120 seconds
        pekko.coordinated-shutdown.run-by-actor-system-terminate = off
        """))
      try {
        val c2 = Cluster(sys2)
        val probe = TestProbe()(sys2)
        c2.subscribe(probe.ref, classOf[MemberEvent])
        probe.expectMsgType[CurrentClusterState]

        // The publisher already has this node as Up, as it would after a Welcome,
        // while the cluster core has not handled that Welcome yet.
        val publisher = sys2
          .actorSelection(c2.clusterCore.path.parent / "publisher")
          .resolveOne(5.seconds)
          .futureValue
          .asInstanceOf[LocalActorRef]
        val selfUp = Member(c2.selfUniqueAddress, c2.selfRoles, c2.settings.AppVersion).copyUp(1)
        val gossip = Gossip(Gossip.emptyMembers + selfUp)
        publisher ! PublishChanges(MembershipState(gossip, c2.selfUniqueAddress, c2.selfDataCenter, 1))
        probe.expectMsgType[MemberUp].member.uniqueAddress should ===(c2.selfUniqueAddress)

        val leaveProbe = TestProbe()(sys2)
        val leaveActor = sys2.actorOf(CoordinatedShutdownLeave.props())
        val barrierProbe = TestProbe()(sys2)
        def barrier(ref: pekko.actor.ActorRef): Unit = {
          barrierProbe.send(ref, Identify(None))
          barrierProbe.expectMsg(ActorIdentity(None, Some(ref)))
        }

        // Hold back the snapshot until the core has dropped the first Leave and then handled the Welcome.
        publisher.suspend()
        try {
          awaitCond(publisher.underlying.mailbox.isSuspended)
          leaveActor.tell(CoordinatedShutdownLeave.LeaveReq, leaveProbe.ref)
          barrier(leaveActor)
          barrier(c2.clusterCore)
          c2.clusterCore ! Welcome(c2.selfUniqueAddress, gossip)
          barrier(c2.clusterCore)
        } finally publisher.resume(causedByFailure = null)

        // The snapshot has this node as Up, so the Leave is sent again and is handled this time.
        probe.expectMsgType[MemberLeft].member.uniqueAddress should ===(c2.selfUniqueAddress)
        leaveProbe.expectMsg(Done)
      } finally {
        shutdown(sys2)
      }
    }

    "reply from CoordinatedShutdownLeave when it is stopped after the Cluster has been shut down" in {
      val sys2 = ActorSystem(
        "ClusterSpecLeaveStopped",
        ConfigFactory.parseString("""
        pekko.actor.provider = "cluster"
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.periodic-tasks-initial-delay = 120 seconds
        # otherwise c2.shutdown() runs CoordinatedShutdown, which terminates sys2 and stops the actor too early
        pekko.cluster.run-coordinated-shutdown-when-down = off
        pekko.coordinated-shutdown.run-by-actor-system-terminate = off
        """))
      try {
        val c2 = Cluster(sys2)
        val probe = TestProbe()(sys2)
        c2.subscribe(probe.ref, classOf[MemberEvent])
        probe.expectMsgType[CurrentClusterState]

        // This node is Up for the publisher while the cluster core has not joined, so the Leave is ignored.
        val publisher = sys2.actorSelection(c2.clusterCore.path.parent / "publisher").resolveOne(5.seconds).futureValue
        val selfUp = Member(c2.selfUniqueAddress, c2.selfRoles, c2.settings.AppVersion).copyUp(1)
        publisher ! PublishChanges(
          MembershipState(Gossip(Gossip.emptyMembers + selfUp), c2.selfUniqueAddress, c2.selfDataCenter, 1))
        probe.expectMsgType[MemberUp].member.uniqueAddress should ===(c2.selfUniqueAddress)

        val leaveProbe = TestProbe()(sys2)
        val leaveActor = sys2.actorOf(CoordinatedShutdownLeave.props())
        leaveActor.tell(CoordinatedShutdownLeave.LeaveReq, leaveProbe.ref)
        val barrierProbe = TestProbe()(sys2)
        def barrier(refs: pekko.actor.ActorRef*): Unit = refs.foreach { ref =>
          barrierProbe.send(ref, Identify(None))
          barrierProbe.expectMsg(ActorIdentity(None, Some(ref)))
        }
        barrier(leaveActor, c2.clusterCore, publisher, leaveActor)

        // In a real shutdown after downing, the actor is stopped together with the cluster daemons and
        // that can happen before MemberDowned or MemberRemoved reaches it. Take the events away here, so
        // that the stop is the only thing left that can complete the request.
        c2.unsubscribe(leaveActor)
        barrier(c2.clusterCore, publisher)
        c2.shutdown()
        awaitCond(c2.isTerminated)
        leaveProbe.expectNoMessage(100.millis)

        sys2.stop(leaveActor)
        leaveProbe.expectMsg(Done)
      } finally {
        shutdown(sys2)
      }
    }

    "terminate ActorSystem via CoordinatedShutdown.run when a stream involving StreamRefs is running" in {
      val sys2 = ActorSystem(
        "ClusterSpec2",
        ConfigFactory.parseString("""
        pekko.actor.provider = "cluster"
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.periodic-tasks-initial-delay = 120 seconds
        pekko.coordinated-shutdown.terminate-actor-system = on
        """))
      try {
        val cluster2 = Cluster(sys2)
        val probe = TestProbe()(sys2)
        cluster2.subscribe(probe.ref, classOf[MemberEvent])
        probe.expectMsgType[CurrentClusterState]
        cluster2.join(cluster2.selfAddress)
        probe.expectMsgType[MemberUp]
        // Capture just the thread-safe future used by wait-exiting, not the actor's mutable state.
        val exitingPublished = cluster2.clusterCore.asInstanceOf[LocalActorRef].underlying.actor
          .asInstanceOf[ClusterCoreDaemon].selfExiting.future
        val publisher = sys2
          .actorSelection(cluster2.clusterCore.path.parent / "publisher")
          .resolveOne(5.seconds)
          .futureValue
          .asInstanceOf[LocalActorRef]
        val mat = Materializer(sys2)
        val received = Promise[String]()
        val sink = StreamRefs.sinkRef[String]().to(Sink.foreach[String] { element =>
          val _ = received.trySuccess(element)
        }).run()(mat)
        Source.tick(1.milli, 10.millis, "tick").to(sink).run()(mat)
        received.future.futureValue should ===("tick")

        val coordinatedShutdown = CoordinatedShutdown(sys2)
        val exitingStarted = Promise[Done]()
        coordinatedShutdown.addTask(CoordinatedShutdown.PhaseClusterExiting, "observe-cluster-exiting") { () =>
          val _ = exitingStarted.trySuccess(Done)
          Future.successful(Done)
        }
        val completion = coordinatedShutdown.run(CoordinatedShutdown.UnknownReason)
        probe.expectMsgType[MemberLeft]
        exitingStarted.future.futureValue should ===(Done)

        // Suspend the real publisher: this holds back ordinary snapshots, but system messages
        // (including stop) can still overtake them. A substitute publisher would miss that race.
        publisher.suspend()
        try {
          awaitCond(publisher.underlying.mailbox.isSuspended)
          // A pending unsubscribe could also make the publisher's mailbox non-empty.
          // Use a same-sender barrier to wait for the core to process this tick.
          probe.send(cluster2.clusterCore, LeaderActionsTick)
          probe.send(cluster2.clusterCore, Identify("after-leader-tick"))
          probe.expectMsg(ActorIdentity("after-leader-tick", Some(cluster2.clusterCore)))
          // The old core completed this synchronously in the tick. The publisher hasn't run yet.
          exitingPublished.isCompleted should ===(false)
        } finally publisher.resume(null)

        probe.expectMsgType[MemberExited].member.uniqueAddress should ===(cluster2.selfUniqueAddress)
        val removed = probe.expectMsgType[MemberRemoved]
        removed.member.uniqueAddress should ===(cluster2.selfUniqueAddress)
        removed.previousStatus should ===(MemberStatus.Exiting)

        Await.result(completion, 10.seconds) should ===(Done)
        Await.result(sys2.whenTerminated, 10.seconds)
        cluster2.isTerminated should ===(true)
        coordinatedShutdown.shutdownReason() should ===(Some(CoordinatedShutdown.UnknownReason))
      } finally {
        shutdown(sys2)
      }
    }

    "keep marking gossip as seen after ExitingCompleted until the core stops" in {
      val sys2 = ActorSystem("ExitingCore",
        ConfigFactory.parseString("""
        pekko.actor.provider = cluster
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.periodic-tasks-initial-delay = 120 seconds
        pekko.coordinated-shutdown.run-by-actor-system-terminate = off
        """))
      try {
        val c = Cluster(sys2)
        val events = TestProbe()(sys2)
        val checker = JoinConfigCompatChecker.load(sys2.asInstanceOf[ExtendedActorSystem], c.settings)
        val ref = TestActorRef[ClusterCoreDaemon](Props(new ClusterCoreDaemon(events.ref, checker) {
          // Hold the last stop so we can deliver queued work after ExitingCompleted.
          override def shutdown(): Unit = ()
        }))(sys2)
        val core = ref.underlyingActor
        val me = c.selfUniqueAddress
        val exiting =
          Member(me, c.selfRoles, Version.Zero).copyUp(1).copy(MemberStatus.Leaving).copy(MemberStatus.Exiting)
        val obsolete = UniqueAddress(c.selfAddress, me.longUid - 1)
        // Start with the local member already Exiting and a tombstone due for pruning.
        core.exitingTasksInProgress = true
        core.updateLatestGossip(Gossip(Gossip.emptyMembers + exiting).copy(tombstones = Map(obsolete -> 0L)))
        core.latestGossip.seenByNode(me) should ===(false)
        ref.receive(ExitingCompleted, events.ref)
        events.expectMsgType[PublishChanges].state.latestGossip.seenByNode(me) should ===(true)
        events.expectMsg(Done)

        core.leaderActionsOnConvergence()
        val pruned = events.expectMsgType[PublishChanges].state.latestGossip
        pruned.tombstones shouldBe empty
        pruned.seenByNode(me) should ===(true)

        // A later peer update must not restart exiting either.
        val peer = UniqueAddress(c.selfAddress.copy(port = Some(2552)), 42L)
        val other = Member(peer, c.selfRoles, Version.Zero).copyUp(2)
        core.updateLatestGossip(pruned.copy(members = pruned.members + other))
        core.receiveGossip(GossipEnvelope(peer, me, core.latestGossip))
        events.expectMsgType[PublishChanges]
        core.exitingTasksInProgress should ===(false)
      } finally shutdown(sys2)
    }

    "detect full cluster shutdown on non-initiating peers and reject joins and promotions" in {
      val sys2 = ActorSystem(
        "ShutdownPeerCore",
        ConfigFactory.parseString("""
        pekko.actor.provider = cluster
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.periodic-tasks-initial-delay = 120 seconds
        pekko.coordinated-shutdown.run-by-actor-system-terminate = off
        """))
      try {
        val c = Cluster(sys2)
        val events = TestProbe()(sys2)
        val checker = JoinConfigCompatChecker.load(sys2.asInstanceOf[ExtendedActorSystem], c.settings)
        val ref = TestActorRef[ClusterCoreDaemon](Props(new ClusterCoreDaemon(events.ref, checker) {
          override def shutdown(): Unit = ()
        }))(sys2)
        val core = ref.underlyingActor
        val me = c.selfUniqueAddress
        val peer = UniqueAddress(c.selfAddress.copy(port = Some(2552)), 42L)
        val joiner = UniqueAddress(c.selfAddress.copy(port = Some(2553)), 43L)
        val alreadyJoining = UniqueAddress(c.selfAddress.copy(port = Some(2554)), 44L)

        val selfUp = Member(me, c.selfRoles, Version.Zero).copyUp(1)
        val peerUp = Member(peer, c.selfRoles, Version.Zero).copyUp(2)
        val joiningMember = Member(alreadyJoining, c.selfRoles, Version.Zero)
        core.updateLatestGossip(Gossip(Gossip.emptyMembers + selfUp + peerUp + joiningMember))

        // Peer initiates full-cluster shutdown, transitioning all Up members (including self) to PreparingForShutdown
        val peerVclock = VectorClock.Node(Gossip.vclockName(peer))
        val prepGossip =
          (core.latestGossip.update(
            Gossip.emptyMembers +
            selfUp.copy(MemberStatus.PreparingForShutdown) +
            peerUp.copy(MemberStatus.PreparingForShutdown)) :+ peerVclock).onlySeen(peer)

        core.receiveGossip(GossipEnvelope(peer, me, prepGossip))

        // Non-initiating peer must immediately record preparingForShutdown = true without bumping vclock/clearing seen
        core.preparingForShutdown should ===(true)
        core.latestGossip.version should ===(prepGossip.version)
        core.latestGossip.seenByNode(me) should ===(true)
        core.latestGossip.seenByNode(peer) should ===(true)

        // New joins must be rejected on the non-initiating peer
        core.joining(joiner, c.selfRoles, Version.Zero)
        core.latestGossip.hasMember(joiner) should ===(false)

        // Already-Joining member must not be promoted to Up during full-cluster shutdown convergence
        core.membershipState = core.membershipState.copy(
          latestGossip = core.latestGossip.seen(me).seen(peer).seen(alreadyJoining))
        core.leaderActionsOnConvergence()
        core.latestGossip.member(alreadyJoining).status should ===(MemberStatus.Joining)
        core.latestGossip.member(me).status should ===(MemberStatus.ReadyForShutdown)
        core.latestGossip.member(peer).status should ===(MemberStatus.ReadyForShutdown)

        // Concurrent merge promoting an existing Joining member to Up after preparingForShutdown == true
        // must still transition that Up member to PreparingForShutdown instead of leaving it stuck in Up
        val concurrentPromoteVclock = VectorClock.Node(Gossip.vclockName(alreadyJoining))
        val concurrentUpGossip =
          (core.latestGossip.update(
            Gossip.emptyMembers + joiningMember.copyUp(3)) :+ concurrentPromoteVclock)
            .onlySeen(peer)
        core.receiveGossip(GossipEnvelope(peer, me, concurrentUpGossip))
        core.latestGossip.member(alreadyJoining).status should ===(MemberStatus.PreparingForShutdown)
      } finally shutdown(sys2)
    }

    "run the OnMemberStatusChangedListener Removed callback only once when MemberRemoved arrives" in {
      val sys2 = ActorSystem(
        "OnMemberRemovedListener",
        ConfigFactory.parseString("""
        pekko.actor.provider = cluster
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.periodic-tasks-initial-delay = 120 seconds
        pekko.coordinated-shutdown.run-by-actor-system-terminate = off
        """))
      try {
        val c = Cluster(sys2)
        val probe = TestProbe()(sys2)
        val calls = new AtomicInteger(0)
        val listener = sys2.actorOf(
          Props(new OnMemberStatusChangedListener(() => calls.incrementAndGet(), MemberStatus.Removed)))
        probe.watch(listener)
        val selfRemoved = Member(c.selfUniqueAddress, c.selfRoles, Version.Zero).copy(MemberStatus.Removed)
        listener ! MemberRemoved(selfRemoved, MemberStatus.Exiting)
        // the callback stops the listener, and postStop must not run the callback again
        probe.expectTerminated(listener)
        calls.get() should ===(1)
      } finally shutdown(sys2)
    }

    "run the OnMemberStatusChangedListener Removed callback once when stopped before MemberRemoved arrives" in {
      val sys2 = ActorSystem(
        "OnMemberRemovedListenerStopped",
        ConfigFactory.parseString("""
        pekko.actor.provider = cluster
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.periodic-tasks-initial-delay = 120 seconds
        pekko.coordinated-shutdown.run-by-actor-system-terminate = off
        """))
      try {
        val probe = TestProbe()(sys2)
        val calls = new AtomicInteger(0)
        val listener = sys2.actorOf(
          Props(new OnMemberStatusChangedListener(() => calls.incrementAndGet(), MemberStatus.Removed)))
        probe.watch(listener)
        sys2.stop(listener)
        probe.expectTerminated(listener)
        calls.get() should ===(1)
      } finally shutdown(sys2)
    }

    "bump VectorClock when pruning during concurrent gossip merge would collide with an input clock" in {
      val sys2 = ActorSystem(
        "VClockPruneCollision",
        ConfigFactory.parseString("""
        pekko.actor.provider = cluster
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.periodic-tasks-initial-delay = 120 seconds
        pekko.coordinated-shutdown.run-by-actor-system-terminate = off
        """))
      try {
        val c = Cluster(sys2)
        val events = TestProbe()(sys2)
        val checker = JoinConfigCompatChecker.load(sys2.asInstanceOf[ExtendedActorSystem], c.settings)
        val ref = TestActorRef[ClusterCoreDaemon](Props(new ClusterCoreDaemon(events.ref, checker) {
          override def shutdown(): Unit = ()
        }))(sys2)
        val core = ref.underlyingActor
        val me = c.selfUniqueAddress
        val basePort = me.address.port.get
        val peer2 = UniqueAddress(me.address.copy(port = Some(basePort + 1)), 201L)
        val peer3 = UniqueAddress(me.address.copy(port = Some(basePort + 2)), 202L)
        val joiner4 = UniqueAddress(me.address.copy(port = Some(basePort + 3)), 203L)

        val n1 = VectorClock.Node(Gossip.vclockName(me))
        val n2 = VectorClock.Node(Gossip.vclockName(peer2))
        val n3 = VectorClock.Node(Gossip.vclockName(peer3))

        val meUp = Member(me, c.selfRoles, Version.Zero).copyUp(1)
        val peer2Up = Member(peer2, c.selfRoles, Version.Zero).copyUp(2)
        val peer3Down = Member(peer3, c.selfRoles, Version.Zero).copyUp(3).copy(MemberStatus.Down)
        val joiner4Joining = Member(joiner4, c.selfRoles, Version.Zero)

        // Local gossip merged peer3's concurrent join of joiner4: vc = {n1->2, n3->1}
        val localGossip = Gossip(
          members = Gossip.emptyMembers + meUp + peer2Up + peer3Down + joiner4Joining,
          version = VectorClock() :+ n1 :+ n1 :+ n3)
          .onlySeen(me)
        core.membershipState = core.membershipState.copy(latestGossip = localGossip)

        // Remote gossip from peer2 removed peer3 (with tombstone) without knowing about joiner4: vc = {n1->2, n2->1}
        val remoteGossip = Gossip(
          members = Gossip.emptyMembers + meUp + peer2Up + peer3Down,
          version = VectorClock() :+ n1 :+ n1 :+ n2)
          .remove(peer3, 1000L)
          .onlySeen(peer2)

        core.receiveGossip(GossipEnvelope(peer2, me, remoteGossip))
        core.latestGossip.hasMember(peer3) should ===(false)
        core.latestGossip.hasMember(joiner4) should ===(true)
        core.latestGossip.version.compareTo(remoteGossip.version) should ===(VectorClock.After)

        // Receiving the same remoteGossip again must not overwrite and erase joiner4 via VectorClock.Same
        core.receiveGossip(GossipEnvelope(peer2, me, remoteGossip))
        core.latestGossip.hasMember(joiner4) should ===(true)

        // Receiving a subsequent update from peer2 ({n1->2, n2->2}) must be Concurrent (not After) and preserve joiner4
        val remoteGossipNext = (remoteGossip :+ n2).onlySeen(peer2)
        core.receiveGossip(GossipEnvelope(peer2, me, remoteGossipNext))
        core.latestGossip.hasMember(joiner4) should ===(true)

        // Status-only change by pruned node must also trigger the collision bump (Member.equals ignores status)
        val peer4 = UniqueAddress(me.address.copy(port = Some(basePort + 4)), 204L)
        val n4 = VectorClock.Node(Gossip.vclockName(peer4))
        val peer4Down = Member(peer4, c.selfRoles, Version.Zero).copyUp(4).copy(MemberStatus.Down)
        val joiner4Up = joiner4Joining.copyUp(5)
        val localStatusGossip = Gossip(
          members = Gossip.emptyMembers + meUp + peer2Up + peer4Down + joiner4Up,
          version = VectorClock() :+ n1 :+ n1 :+ n4)
          .onlySeen(me)
        val remoteStatusGossip = Gossip(
          members = Gossip.emptyMembers + meUp + peer2Up + peer4Down + joiner4Joining,
          version = VectorClock() :+ n1 :+ n1 :+ n2)
          .remove(peer4, 2000L)
          .onlySeen(peer2)
        core.membershipState = core.membershipState.copy(latestGossip = localStatusGossip)
        core.receiveGossip(GossipEnvelope(peer2, me, remoteStatusGossip))
        core.latestGossip.member(joiner4).status should ===(MemberStatus.Up)
        core.latestGossip.version.compareTo(remoteStatusGossip.version) should ===(VectorClock.After)
        core.receiveGossip(GossipEnvelope(peer2, me, remoteStatusGossip))
        core.latestGossip.member(joiner4).status should ===(MemberStatus.Up)

        // Concurrent removal racing with an independent peer update must NOT bump self's vclockNode
        // (so all peers merging the same pair produce the same deterministic version without extra merge rounds),
        // while still healing equal-version divergent payloads if a transitive pruning or mixed-version merge meets!
        val peerD = UniqueAddress(me.address.copy(port = Some(basePort + 5)), 205L)
        val memberX = UniqueAddress(me.address.copy(port = Some(basePort + 6)), 206L)
        val nD = VectorClock.Node(Gossip.vclockName(peerD))
        val peerDUp = Member(peerD, c.selfRoles, Version.Zero).copyUp(6)
        val memberXJoining = Member(memberX, c.selfRoles, Version.Zero)
        val gC = Gossip(
          members = Gossip.emptyMembers + meUp + peer2Up + peer3Down + peerDUp + memberXJoining + joiner4Joining,
          version = VectorClock() :+ n1 :+ nD :+ n3)
          .onlySeen(me)
        val gB = Gossip(
          members = Gossip.emptyMembers + meUp + peer2Up + peer3Down + peerDUp,
          version = VectorClock() :+ n1 :+ n2)
          .remove(peer3, 3000L)
          .onlySeen(peer2)
        val expectedMergedVc = VectorClock() :+ n1 :+ n2 :+ nD
        core.membershipState = core.membershipState.copy(latestGossip = gC)
        core.receiveGossip(GossipEnvelope(peer2, me, gB))
        core.latestGossip.hasMember(joiner4) should ===(true)
        core.latestGossip.hasMember(memberX) should ===(true)
        // Must preserve the deterministic merged VectorClock without bumping n1
        core.latestGossip.version should ===(expectedMergedVc)

        // If another peer holds the same VectorClock {n1->1, n2->1, nD->1} with divergent state (without joiner4),
        // VectorClock.Same with !sameGossipState merges both payloads and bumps self's vclockNode instead of overwriting!
        val mergedBWithoutJoiner4 = Gossip(
          members = Gossip.emptyMembers + meUp + peer2Up + peer3Down + peerDUp + memberXJoining,
          version = expectedMergedVc)
          .remove(peer3, 3000L)
          .onlySeen(peer2)
        core.receiveGossip(GossipEnvelope(peer2, me, mergedBWithoutJoiner4))
        core.latestGossip.hasMember(joiner4) should ===(true)
        core.latestGossip.version.compareTo(expectedMergedVc) should ===(VectorClock.After)

        // Normal removal propagation where merged state equals remoteGossip must NOT needlessly bump vclock
        val localNoExtra = Gossip(
          members = Gossip.emptyMembers + meUp + peer2Up + peer3Down + peerDUp,
          version = VectorClock() :+ n1 :+ n3)
          .onlySeen(me)
        core.membershipState = core.membershipState.copy(latestGossip = localNoExtra)
        core.receiveGossip(GossipEnvelope(peer2, me, gB))
        core.latestGossip.version should ===(gB.version)
      } finally shutdown(sys2)
    }

    "leave via CoordinatedShutdown.run when member status is Joining" in {
      val sys2 = ActorSystem(
        "ClusterSpec2",
        ConfigFactory.parseString("""
        pekko.actor.provider = "cluster"
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.min-nr-of-members = 2
        """))
      try {
        val probe = TestProbe()(sys2)
        Cluster(sys2).subscribe(probe.ref, classOf[MemberEvent])
        probe.expectMsgType[CurrentClusterState]
        Cluster(sys2).join(Cluster(sys2).selfAddress)
        probe.expectMsgType[MemberJoined]

        CoordinatedShutdown(sys2).run(CoordinatedShutdown.UnknownReason)
        probe.expectMsgType[MemberLeft]
        probe.expectMsgType[MemberExited]
        val removed = probe.expectMsgType[MemberRemoved]
        removed.previousStatus should ===(MemberStatus.Exiting)
      } finally {
        shutdown(sys2)
      }
    }

    "terminate ActorSystem via leave (CoordinatedShutdown)" in {
      val sys2 = ActorSystem(
        "ClusterSpec2",
        ConfigFactory.parseString("""
        pekko.actor.provider = "cluster"
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.coordinated-shutdown.terminate-actor-system = on
        """))
      try {
        val probe = TestProbe()(sys2)
        Cluster(sys2).subscribe(probe.ref, classOf[MemberEvent])
        probe.expectMsgType[CurrentClusterState]
        Cluster(sys2).join(Cluster(sys2).selfAddress)
        probe.expectMsgType[MemberUp]

        Cluster(sys2).leave(Cluster(sys2).selfAddress)
        probe.expectMsgType[MemberLeft]
        probe.expectMsgType[MemberExited]
        val removed = probe.expectMsgType[MemberRemoved]
        removed.previousStatus should ===(MemberStatus.Exiting)
        Await.result(sys2.whenTerminated, 10.seconds)
        Cluster(sys2).isTerminated should ===(true)
        CoordinatedShutdown(sys2).shutdownReason() should ===(Some(CoordinatedShutdown.ClusterLeavingReason))
      } finally {
        shutdown(sys2)
      }
    }

    "terminate ActorSystem via down (CoordinatedShutdown)" in {
      val sys3 = ActorSystem(
        "ClusterSpec3",
        ConfigFactory.parseString("""
        pekko.actor.provider = "cluster"
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.coordinated-shutdown.terminate-actor-system = on
        pekko.cluster.run-coordinated-shutdown-when-down = on
        """))
      try {
        val probe = TestProbe()(sys3)
        Cluster(sys3).subscribe(probe.ref, classOf[MemberEvent])
        probe.expectMsgType[CurrentClusterState]
        Cluster(sys3).join(Cluster(sys3).selfAddress)
        probe.expectMsgType[MemberUp]

        Cluster(sys3).down(Cluster(sys3).selfAddress)
        probe.expectMsgType[MemberDowned]
        probe.expectMsgType[MemberRemoved]
        Await.result(sys3.whenTerminated, 10.seconds)
        Cluster(sys3).isTerminated should ===(true)
        CoordinatedShutdown(sys3).shutdownReason() should ===(Some(CoordinatedShutdown.ClusterDowningReason))
      } finally {
        shutdown(sys3)
      }
    }

    "register multiple cluster JMX MBeans with pekko.cluster.jmx.multi-mbeans-in-same-jvm = on" in {
      def getConfig = (port: Int) => ConfigFactory.parseString(s"""
             pekko.cluster.jmx.multi-mbeans-in-same-jvm = on
             pekko.remote.classic.netty.tcp.port = $port
             pekko.remote.artery.canonical.port = $port
          """).withFallback(ConfigFactory.parseString(ClusterSpec.config))

      val sys1 = ActorSystem("ClusterSpec4", getConfig(7355))
      val sys2 = ActorSystem("ClusterSpec4", getConfig(7356))

      try {
        Cluster(sys1)
        Cluster(sys2)

        val name1 = new ObjectName(s"pekko:type=Cluster,port=7355")
        val info1 = ManagementFactory.getPlatformMBeanServer.getMBeanInfo(name1)
        info1.getAttributes.length should be > 0
        info1.getOperations.length should be > 0

        val name2 = new ObjectName(s"pekko:type=Cluster,port=7356")
        val info2 = ManagementFactory.getPlatformMBeanServer.getMBeanInfo(name2)
        info2.getAttributes.length should be > 0
        info2.getOperations.length should be > 0
      } finally {
        shutdown(sys1)
        shutdown(sys2)
      }

    }

    "not remove an Exiting member observed unreachable only by a Down member" in {
      val sys2 = ActorSystem(
        "LeaderActionsExitingDownObs",
        ConfigFactory.parseString("""
        pekko.actor.provider = cluster
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.periodic-tasks-initial-delay = 120 seconds
        pekko.coordinated-shutdown.run-by-actor-system-terminate = off
        """))
      try {
        val c = Cluster(sys2)
        val events = TestProbe()(sys2)
        val checker = JoinConfigCompatChecker.load(sys2.asInstanceOf[ExtendedActorSystem], c.settings)
        val ref = TestActorRef[ClusterCoreDaemon](Props(new ClusterCoreDaemon(events.ref, checker) {
          override def shutdown(): Unit = ()
        }))(sys2)
        val core = ref.underlyingActor
        val me = c.selfUniqueAddress
        val basePort = me.address.port.get
        val exitingPeer = UniqueAddress(me.address.copy(port = Some(basePort + 1)), 101L)
        val downPeer = UniqueAddress(me.address.copy(port = Some(basePort + 2)), 102L)

        val meUp = Member(me, c.selfRoles, Version.Zero).copyUp(1)
        val exitingMember =
          Member(exitingPeer, c.selfRoles, Version.Zero).copyUp(2).copy(MemberStatus.Leaving).copy(MemberStatus.Exiting)
        val downMember = Member(downPeer, c.selfRoles, Version.Zero).copyUp(3).copy(MemberStatus.Down)
        val g1 = Gossip(
          members = Gossip.emptyMembers + meUp + exitingMember + downMember,
          overview = GossipOverview(reachability = Reachability.empty.unreachable(downPeer, exitingPeer)))
          .seen(me)
          .seen(exitingPeer)
        core.membershipState = core.membershipState.copy(latestGossip = g1)
        core.membershipState.isLeader(me) should ===(true)
        core.membershipState.convergence(Set.empty) should ===(true)

        core.leaderActionsOnConvergence()
        core.latestGossip.hasMember(exitingPeer) should ===(true)
      } finally shutdown(sys2)
    }

    "not remove itself in leaderActionsOnConvergence when Exiting and observed unreachable" in {
      val sys2 = ActorSystem(
        "LeaderActionsNoSelfRemove",
        ConfigFactory.parseString("""
        pekko.actor.provider = cluster
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.periodic-tasks-initial-delay = 120 seconds
        pekko.coordinated-shutdown.run-by-actor-system-terminate = off
        """))
      try {
        val c = Cluster(sys2)
        val events = TestProbe()(sys2)
        val checker = JoinConfigCompatChecker.load(sys2.asInstanceOf[ExtendedActorSystem], c.settings)
        val ref = TestActorRef[ClusterCoreDaemon](Props(new ClusterCoreDaemon(events.ref, checker) {
          override def shutdown(): Unit = ()
        }))(sys2)
        val core = ref.underlyingActor
        val me = c.selfUniqueAddress
        val basePort = me.address.port.get
        val exitingPeer = UniqueAddress(me.address.copy(port = Some(basePort + 1)), 101L)

        val meExiting =
          Member(me, c.selfRoles, Version.Zero).copyUp(1).copy(MemberStatus.Leaving).copy(MemberStatus.Exiting)
        val exitingMember =
          Member(exitingPeer, c.selfRoles, Version.Zero).copyUp(2).copy(MemberStatus.Leaving).copy(MemberStatus.Exiting)
        val g1 = Gossip(
          members = Gossip.emptyMembers + meExiting + exitingMember,
          overview = GossipOverview(reachability = Reachability.empty.unreachable(exitingPeer, me)))
          .seen(me)
          .seen(exitingPeer)
        core.membershipState = core.membershipState.copy(latestGossip = g1)
        core.membershipState.isLeader(me) should ===(true)
        core.membershipState.convergence(Set.empty) should ===(true)

        core.leaderActionsOnConvergence()
        core.latestGossip.hasMember(me) should ===(true)
      } finally shutdown(sys2)
    }

    "still remove a Down member observed unreachable only by another Down member" in {
      val sys2 = ActorSystem(
        "LeaderActionsRemoveDown",
        ConfigFactory.parseString("""
        pekko.actor.provider = cluster
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.periodic-tasks-initial-delay = 120 seconds
        pekko.coordinated-shutdown.run-by-actor-system-terminate = off
        """))
      try {
        val c = Cluster(sys2)
        val events = TestProbe()(sys2)
        val checker = JoinConfigCompatChecker.load(sys2.asInstanceOf[ExtendedActorSystem], c.settings)
        val ref = TestActorRef[ClusterCoreDaemon](Props(new ClusterCoreDaemon(events.ref, checker) {
          override def shutdown(): Unit = ()
        }))(sys2)
        val core = ref.underlyingActor
        val me = c.selfUniqueAddress
        val basePort = me.address.port.get
        val downPeer1 = UniqueAddress(me.address.copy(port = Some(basePort + 1)), 101L)
        val downPeer2 = UniqueAddress(me.address.copy(port = Some(basePort + 2)), 102L)

        val meUp = Member(me, c.selfRoles, Version.Zero).copyUp(1)
        val downMember1 = Member(downPeer1, c.selfRoles, Version.Zero).copyUp(2).copy(MemberStatus.Down)
        val downMember2 = Member(downPeer2, c.selfRoles, Version.Zero).copyUp(3).copy(MemberStatus.Down)
        val g1 = Gossip(
          members = Gossip.emptyMembers + meUp + downMember1 + downMember2,
          overview = GossipOverview(reachability = Reachability.empty.unreachable(downPeer1, downPeer2)))
          .seen(me)
        core.membershipState = core.membershipState.copy(latestGossip = g1)
        core.membershipState.isLeader(me) should ===(true)
        core.membershipState.convergence(Set.empty) should ===(true)

        core.leaderActionsOnConvergence()
        core.latestGossip.hasMember(downPeer2) should ===(false)
        core.latestGossip.hasMember(me) should ===(true)
      } finally shutdown(sys2)
    }
  }
}
