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
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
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
import pekko.dispatch.DispatcherPrerequisites
import pekko.dispatch.ExecutorServiceConfigurator
import pekko.dispatch.ExecutorServiceFactory
import pekko.stream.Materializer
import pekko.testkit._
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

  val publisherGateConfig: String =
    """
    pekko.cluster.use-dispatcher = ""
    pekko.actor.deployment."/cluster/core/publisher".dispatcher = "gated-publisher-dispatcher"
    gated-publisher-dispatcher {
      type = Dispatcher
      executor = "org.apache.pekko.cluster.ClusterSpec$PublisherGateExecutorServiceConfigurator"
      throughput = 1
    }
    """

  private val publisherGate = new AtomicBoolean(false)
  private val activePublisherRuns = new AtomicInteger(0)
  private val deferredPublisherTasks = new ConcurrentLinkedQueue[(Runnable, ExecutorService)]()

  private def runTracked(task: Runnable, delegate: ExecutorService): Unit =
    delegate.execute(() => {
      activePublisherRuns.incrementAndGet()
      try task.run()
      finally {
        val _ = activePublisherRuns.decrementAndGet()
      }
    })

  def holdPublisherGate(): Unit = {
    publisherGate.set(true)
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (activePublisherRuns.get() > 0 && System.nanoTime() < deadline) {
      Thread.onSpinWait()
    }
  }

  def releasePublisherGate(): Unit = {
    publisherGate.set(false)
    var next = deferredPublisherTasks.poll()
    while (next ne null) {
      val (task, delegate) = next
      if (!delegate.isShutdown) {
        try runTracked(task, delegate)
        catch { case _: RejectedExecutionException => }
      }
      next = deferredPublisherTasks.poll()
    }
  }

  final class PublisherGateExecutorServiceConfigurator(
      config: com.typesafe.config.Config,
      prerequisites: DispatcherPrerequisites)
      extends ExecutorServiceConfigurator(config, prerequisites) {
    override def createExecutorServiceFactory(
        id: String,
        threadFactory: ThreadFactory): ExecutorServiceFactory =
      new ExecutorServiceFactory {
        override def createExecutorService: ExecutorService = {
          val delegate = Executors.newSingleThreadExecutor(threadFactory)
          new AbstractExecutorService {
            override def shutdown(): Unit = delegate.shutdown()
            override def shutdownNow(): java.util.List[Runnable] = delegate.shutdownNow()
            override def isShutdown: Boolean = delegate.isShutdown
            override def isTerminated: Boolean = delegate.isTerminated
            override def awaitTermination(timeout: Long, unit: TimeUnit): Boolean =
              delegate.awaitTermination(timeout, unit)
            override def execute(command: Runnable): Unit = {
              if (publisherGate.get()) {
                deferredPublisherTasks.add((command, delegate))
                if (!publisherGate.get()) releasePublisherGate()
              } else {
                runTracked(command, delegate)
              }
            }
          }
        }
      }
  }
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

    "ignore late Welcome arriving after cluster-exiting completed on empty membership" in {
      val sys1 = ActorSystem(
        "ClusterSpecLateWelcomeAfterExiting",
        ConfigFactory.parseString("""
        pekko.actor.provider = "cluster"
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        """))
      val sys2 = ActorSystem(
        "ClusterSpecLateWelcomeAfterExiting",
        ConfigFactory.parseString("""
        pekko.actor.provider = "cluster"
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.coordinated-shutdown.run-by-actor-system-terminate = off
        pekko.coordinated-shutdown.terminate-actor-system = off
        pekko.coordinated-shutdown.phases.after-cluster-exiting-gate {
          depends-on = [cluster-exiting]
        }
        pekko.coordinated-shutdown.phases.cluster-exiting-done {
          depends-on = [after-cluster-exiting-gate]
          recover = off
        }
        pekko.coordinated-shutdown.phases.cluster-shutdown.recover = off
        """))
      val allowExitingDone = Promise[Done]()
      try {
        val c1 = Cluster(sys1)
        val c2 = Cluster(sys2)
        val p1 = TestProbe()(sys1)
        val p2 = TestProbe()(sys2)
        c1.subscribe(p1.ref, classOf[MemberEvent])
        p1.expectMsgType[CurrentClusterState]
        c1.join(c1.selfAddress)
        p1.expectMsgType[MemberUp]

        c2.subscribe(p2.ref, classOf[ClusterDomainEvent])
        p2.expectMsgType[CurrentClusterState]

        val cs2 = CoordinatedShutdown(sys2)
        val passedExiting = Promise[Done]()
        cs2.addTask("after-cluster-exiting-gate", "deliver-late-welcome") { () =>
          passedExiting.trySuccess(Done)
          allowExitingDone.future
        }
        val runFuture = cs2.run(CoordinatedShutdown.UnknownReason)
        Await.result(passedExiting.future, 5.seconds.dilated)

        // Simulate an in-flight Join from sys2 that reached sys1 just before sys2 passed cluster-exiting,
        // so sys1 replies with Welcome while sys2 is in shuttingDownBeforeJoin.
        val joinProbe = TestProbe()(sys2)
        c1.clusterCore.tell(Join(c2.selfUniqueAddress, c2.selfRoles, c2.settings.AppVersion), joinProbe.ref)
        val welcome = joinProbe.expectMsgType[Welcome](5.seconds.dilated)
        p1.expectMsgType[MemberJoined].member.uniqueAddress should ===(c2.selfUniqueAddress)
        c2.clusterCore.tell(welcome, joinProbe.ref)

        // Verify sys2 processed the Welcome without installing membership or sending a remote Leave.
        joinProbe.send(c2.clusterCore, Identify("after-late-welcome"))
        joinProbe.expectMsg(5.seconds.dilated, ActorIdentity("after-late-welcome", Some(c2.clusterCore)))
        allowExitingDone.trySuccess(Done)
        Await.result(runFuture, 10.seconds.dilated) should ===(Done)

        p2.fishForMessage(5.seconds.dilated) {
          case _: MemberEvent      => fail("Expected no local MemberEvent when Welcome arrived after cluster-exiting")
          case ClusterShuttingDown => true
          case _                   => false
        }
        p1.expectNoMessage(100.millis)

        c1.down(c2.selfAddress)
        p1.fishForMessage(5.seconds.dilated) {
          case MemberDowned(m) if m.uniqueAddress == c2.selfUniqueAddress => true
          case _                                                          => false
        }
      } finally {
        allowExitingDone.trySuccess(Done)
        shutdown(sys2)
        shutdown(sys1)
      }
    }

    "preserve TimeoutException in cluster-exiting when cluster-leave is disabled and node stays Up" in {
      val sys2 = ActorSystem(
        "ClusterSpecExitingTimeoutPreserved",
        ConfigFactory.parseString("""
        pekko.actor.provider = "cluster"
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.periodic-tasks-initial-delay = 120 seconds
        pekko.coordinated-shutdown.run-by-actor-system-terminate = off
        pekko.coordinated-shutdown.terminate-actor-system = off
        pekko.coordinated-shutdown.phases.cluster-leave.enabled = off
        pekko.coordinated-shutdown.phases.cluster-exiting.timeout = 300 ms
        pekko.coordinated-shutdown.phases.cluster-exiting.recover = off
        """))
      try {
        val c2 = Cluster(sys2)
        val probe = TestProbe()(sys2)
        c2.subscribe(probe.ref, classOf[MemberEvent])
        probe.expectMsgType[CurrentClusterState]
        c2.join(c2.selfAddress)
        probe.send(c2.clusterCore, LeaderActionsTick)
        probe.expectMsgType[MemberUp]

        val runFuture = CoordinatedShutdown(sys2).run(CoordinatedShutdown.UnknownReason)
        intercept[TimeoutException] {
          Await.result(runFuture, 5.seconds.dilated)
        }
        c2.selfMember.status should ===(MemberStatus.Up)
      } finally {
        shutdown(sys2)
      }
    }

    "unblock CoordinatedShutdown promptly and publish MemberDowned before MemberRemoved(Down) when downed during shutdown" in {
      val sys2 = ActorSystem(
        "ClusterSpecDownShutdown",
        ConfigFactory.parseString(ClusterSpec.publisherGateConfig + """
        pekko.actor.provider = "cluster"
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.periodic-tasks-initial-delay = 120 seconds
        pekko.coordinated-shutdown.run-by-actor-system-terminate = off
        pekko.coordinated-shutdown.terminate-actor-system = off
        pekko.coordinated-shutdown.phases.cluster-exiting.timeout = 8 s
        pekko.coordinated-shutdown.phases.cluster-exiting.recover = off
        pekko.coordinated-shutdown.phases.cluster-exiting-done.recover = off
        pekko.coordinated-shutdown.phases.cluster-shutdown.timeout = 3 s
        pekko.coordinated-shutdown.phases.cluster-shutdown.recover = off
        """))
      try {
        val c2 = Cluster(sys2)
        val probe = TestProbe()(sys2)
        c2.subscribe(probe.ref, classOf[MemberEvent])
        probe.expectMsgType[CurrentClusterState]
        c2.join(c2.selfAddress)
        probe.send(c2.clusterCore, LeaderActionsTick)
        probe.expectMsgType[MemberUp]

        val cs2 = CoordinatedShutdown(sys2)
        val exitingEntered = Promise[Done]()
        cs2.addTask(CoordinatedShutdown.PhaseClusterExiting, "signal-exiting-entered") { () =>
          exitingEntered.trySuccess(Done)
          Future.successful(Done)
        }
        val runFuture = cs2.run(CoordinatedShutdown.UnknownReason)
        probe.expectMsgType[MemberLeft]
        Await.result(exitingEntered.future, 5.seconds.dilated)

        // Hold publisher dispatcher so downing queues PublishChangesAndCompleteExiting without running it yet;
        // CoordinatedShutdown and Cluster termination must wait until MemberDowned is published.
        ClusterSpec.holdPublisherGate()
        try {
          c2.down(c2.selfAddress)
          probe.send(c2.clusterCore, Identify("after-down"))
          probe.expectMsg(5.seconds.dilated, ActorIdentity("after-down", Some(c2.clusterCore)))
          runFuture.isCompleted should ===(false)
          c2.isTerminated should ===(false)
        } finally ClusterSpec.releasePublisherGate()

        probe.expectMsgType[MemberDowned](5.seconds.dilated).member.uniqueAddress should ===(c2.selfUniqueAddress)
        val removed = probe.expectMsgType[MemberRemoved](5.seconds.dilated)
        removed.member.uniqueAddress should ===(c2.selfUniqueAddress)
        removed.previousStatus should ===(MemberStatus.Down)
        // Must complete end-to-end without requiring any periodic LeaderActionsTick
        Await.result(runFuture, 5.seconds.dilated) should ===(Done)
      } finally {
        ClusterSpec.releasePublisherGate()
        shutdown(sys2)
      }
    }

    "publish MemberDowned before MemberRemoved(Down) when downed remotely without CoordinatedShutdown" in {
      val sys2 = ActorSystem(
        "ClusterSpecRemoteDownOrdering",
        ConfigFactory.parseString(ClusterSpec.publisherGateConfig + """
        pekko.actor.provider = "cluster"
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.periodic-tasks-initial-delay = 120 seconds
        pekko.cluster.run-coordinated-shutdown-when-down = off
        """))
      try {
        val c2 = Cluster(sys2)
        val probe = TestProbe()(sys2)
        c2.subscribe(probe.ref, classOf[MemberEvent])
        probe.expectMsgType[CurrentClusterState]
        c2.join(c2.selfAddress)
        probe.send(c2.clusterCore, LeaderActionsTick)
        probe.expectMsgType[MemberUp]

        val peerPort = c2.selfAddress.port.map(p => if (p >= 65535) p - 1 else p + 1).getOrElse(2552)
        val peerUa = UniqueAddress(c2.selfAddress.copy(port = Some(peerPort)), 42L)
        val joinProbe = TestProbe()(sys2)
        c2.clusterCore.tell(Join(peerUa, c2.selfRoles, c2.settings.AppVersion), joinProbe.ref)
        val welcome = joinProbe.expectMsgType[Welcome](5.seconds.dilated)
        probe.expectMsgType[MemberJoined](5.seconds.dilated).member.uniqueAddress should ===(peerUa)

        val downGossip =
          welcome.gossip.markAsDown(welcome.gossip.member(c2.selfUniqueAddress)) :+ VectorClock.Node(
            Gossip.vclockName(peerUa))

        // Hold publisher dispatcher while remote Down gossip arrives: shutdownSelfWhenDown must wait for
        // publisher to publish MemberDowned rather than stopping clusterDaemons early.
        ClusterSpec.holdPublisherGate()
        try {
          joinProbe.send(c2.clusterCore, GossipEnvelope(peerUa, c2.selfUniqueAddress, downGossip))
          joinProbe.expectMsgType[GossipEnvelope](5.seconds.dilated)
          joinProbe.send(c2.clusterCore, Identify("after-remote-down"))
          joinProbe.expectMsg(5.seconds.dilated, ActorIdentity("after-remote-down", Some(c2.clusterCore)))
          c2.isTerminated should ===(false)
        } finally ClusterSpec.releasePublisherGate()

        probe.expectMsgType[MemberDowned](5.seconds.dilated).member.uniqueAddress should ===(c2.selfUniqueAddress)
        val removed = probe.fishForMessage(5.seconds.dilated) {
          case MemberRemoved(m, _) if m.uniqueAddress == c2.selfUniqueAddress => true
          case _                                                              => false
        }.asInstanceOf[MemberRemoved]
        removed.previousStatus should ===(MemberStatus.Down)
        awaitCond(c2.isTerminated, 5.seconds.dilated)
      } finally {
        ClusterSpec.releasePublisherGate()
        shutdown(sys2)
      }
    }

    "ignore Welcome without self and publish MemberDowned before MemberRemoved(Down) on Welcome with Down self" in {
      val sys2 = ActorSystem(
        "ClusterSpecWelcomeEdgeCases",
        ConfigFactory.parseString(ClusterSpec.publisherGateConfig + """
        pekko.actor.provider = "cluster"
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.periodic-tasks-initial-delay = 120 seconds
        pekko.cluster.run-coordinated-shutdown-when-down = off
        """))
      try {
        val c2 = Cluster(sys2)
        val probe = TestProbe()(sys2)
        c2.subscribe(probe.ref, classOf[MemberEvent])
        probe.expectMsgType[CurrentClusterState]

        val peerPort = c2.selfAddress.port.map(p => if (p >= 65535) p - 1 else p + 1).getOrElse(2552)
        val peerUa = UniqueAddress(c2.selfAddress.copy(port = Some(peerPort)), 42L)
        val peerUp = Member(peerUa, c2.selfRoles, c2.settings.AppVersion).copyUp(1)

        // 1. Welcome omitting selfUniqueAddress must be ignored without throwing or mutating gossip.
        probe.send(c2.clusterCore, Welcome(peerUa, Gossip(Gossip.emptyMembers + peerUp)))
        probe.send(c2.clusterCore, Identify("after-welcome-without-self"))
        probe.expectMsg(5.seconds.dilated, ActorIdentity("after-welcome-without-self", Some(c2.clusterCore)))
        probe.expectNoMessage(100.millis)

        // 2. Welcome with self = Down must gate shutdown on MemberDowned publication and shut down promptly.
        val downSelf = Member(c2.selfUniqueAddress, c2.selfRoles, c2.settings.AppVersion).copy(MemberStatus.Down)
        val downWelcomeGossip = Gossip(Gossip.emptyMembers + peerUp + downSelf)

        ClusterSpec.holdPublisherGate()
        try {
          probe.send(c2.clusterCore, Welcome(peerUa, downWelcomeGossip))
          probe.send(c2.clusterCore, Identify("after-welcome-down"))
          probe.expectMsg(5.seconds.dilated, ActorIdentity("after-welcome-down", Some(c2.clusterCore)))
          c2.isTerminated should ===(false)
        } finally ClusterSpec.releasePublisherGate()

        probe.fishForMessage(5.seconds.dilated) {
          case MemberDowned(m) if m.uniqueAddress == c2.selfUniqueAddress     => true
          case MemberRemoved(m, _) if m.uniqueAddress == c2.selfUniqueAddress =>
            fail("Expected MemberDowned before MemberRemoved on Welcome with Down self")
          case _ => false
        }
        val removed = probe.fishForMessage(5.seconds.dilated) {
          case MemberRemoved(m, _) if m.uniqueAddress == c2.selfUniqueAddress => true
          case _                                                              => false
        }.asInstanceOf[MemberRemoved]
        removed.previousStatus should ===(MemberStatus.Down)
        awaitCond(c2.isTerminated, 5.seconds.dilated)
      } finally {
        ClusterSpec.releasePublisherGate()
        shutdown(sys2)
      }
    }

    "shut down cluster promptly without stalling cluster-exiting-done when downed during a blocked cluster-exiting task" in {
      val sys2 = ActorSystem(
        "ClusterSpecDownDuringBlockedExiting",
        ConfigFactory.parseString(ClusterSpec.publisherGateConfig + """
        pekko.actor.provider = "cluster"
        pekko.cluster.jmx.enabled = off
        pekko.remote.classic.netty.tcp.port = 0
        pekko.remote.artery.canonical.port = 0
        pekko.cluster.periodic-tasks-initial-delay = 120 seconds
        pekko.coordinated-shutdown.run-by-actor-system-terminate = off
        pekko.coordinated-shutdown.terminate-actor-system = off
        pekko.coordinated-shutdown.phases.cluster-exiting.timeout = 8 s
        pekko.coordinated-shutdown.phases.cluster-exiting.recover = off
        pekko.coordinated-shutdown.phases.cluster-exiting-done.timeout = 3 s
        pekko.coordinated-shutdown.phases.cluster-exiting-done.recover = off
        pekko.coordinated-shutdown.phases.cluster-shutdown.timeout = 3 s
        pekko.coordinated-shutdown.phases.cluster-shutdown.recover = off
        """))
      val releaseSingletonTask = Promise[Done]()
      try {
        val c2 = Cluster(sys2)
        val probe = TestProbe()(sys2)
        c2.subscribe(probe.ref, classOf[MemberEvent])
        probe.expectMsgType[CurrentClusterState]
        c2.join(c2.selfAddress)
        probe.send(c2.clusterCore, LeaderActionsTick)
        probe.expectMsgType[MemberUp]

        val cs2 = CoordinatedShutdown(sys2)
        val exitingEntered = Promise[Done]()
        // Simulate a ClusterSingletonManager exiting task waiting for handover or MemberRemoved(self).
        cs2.addTask(CoordinatedShutdown.PhaseClusterExiting, "simulated-singleton-handover") { () =>
          exitingEntered.trySuccess(Done)
          releaseSingletonTask.future
        }
        val runFuture = cs2.run(CoordinatedShutdown.UnknownReason)
        probe.expectMsgType[MemberLeft]
        Await.result(exitingEntered.future, 5.seconds.dilated)

        // Advance to Exiting (completing selfExiting) while the exiting task remains blocked, then hold
        // publisher and down self: Exiting -> Down allocates a dedicated down-publication gate so MemberDowned
        // still precedes MemberRemoved(Down), and Cluster still shuts down promptly without waiting for the
        // blocked cluster-exiting task.
        probe.send(c2.clusterCore, LeaderActionsTick)
        probe.expectMsgType[MemberExited](5.seconds.dilated).member.uniqueAddress should ===(c2.selfUniqueAddress)

        ClusterSpec.holdPublisherGate()
        try {
          c2.down(c2.selfAddress)
          probe.send(c2.clusterCore, LeaderActionsTick)
          probe.send(c2.clusterCore, Identify("after-exiting-down"))
          probe.expectMsg(5.seconds.dilated, ActorIdentity("after-exiting-down", Some(c2.clusterCore)))
          c2.isTerminated should ===(false)
        } finally ClusterSpec.releasePublisherGate()

        probe.expectMsgType[MemberDowned](5.seconds.dilated).member.uniqueAddress should ===(c2.selfUniqueAddress)
        val removed = probe.expectMsgType[MemberRemoved](5.seconds.dilated)
        removed.member.uniqueAddress should ===(c2.selfUniqueAddress)
        removed.previousStatus should ===(MemberStatus.Down)
        awaitCond(c2.isTerminated, 5.seconds.dilated)

        // Unblock the simulated singleton task as MemberRemoved would; cluster-exiting-done must complete
        // immediately without hanging on a stopped ClusterCoreDaemon.
        releaseSingletonTask.trySuccess(Done)
        Await.result(runFuture, 5.seconds.dilated) should ===(Done)
      } finally {
        ClusterSpec.releasePublisherGate()
        releaseSingletonTask.trySuccess(Done)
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
  }
}
