/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2019-2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.cluster.singleton

import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.util.Success

import org.apache.pekko
import pekko.Done
import pekko.actor.Actor
import pekko.actor.ActorLogging
import pekko.actor.ActorRef
import pekko.actor.ActorSystem
import pekko.actor.ExtendedActorSystem
import pekko.actor.FSM.CurrentState
import pekko.actor.FSM.SubscribeTransitionCallBack
import pekko.actor.FSM.Transition
import pekko.actor.PoisonPill
import pekko.actor.Props
import pekko.cluster.Cluster
import pekko.cluster.ClusterEvent.MemberDowned
import pekko.cluster.MemberStatus
import pekko.cluster.Member
import pekko.cluster.UniqueAddress
import pekko.cluster.singleton.ClusterSingletonManager.Internal.{
  AcquireLeaseCompleted,
  AcquiringLease,
  DelayedMemberRemoved,
  HandOverDone,
  HandOverToMe,
  LeaseRetry,
  PendingLeaseReleasesCompleted,
  WasOldest
}
import pekko.cluster.singleton.ClusterSingletonManager.Internal.OldestChangedBuffer.OldestChanged
import pekko.coordination.lease.LeaseSettings
import pekko.coordination.lease.LeaseUsageSettings
import pekko.coordination.lease.TestLease
import pekko.coordination.lease.TestLeaseExt
import pekko.event.Logging
import pekko.testkit.EventFilter
import pekko.testkit.PekkoSpec
import pekko.testkit.TestException
import pekko.testkit.TestProbe

import com.typesafe.config.ConfigFactory

class ImportantSingleton(lifeCycleProbe: ActorRef) extends Actor with ActorLogging {

  override def preStart(): Unit = {
    log.info("Important Singleton Starting")
    lifeCycleProbe ! "preStart"
  }

  override def postStop(): Unit = {
    log.info("Important Singleton Stopping")
    lifeCycleProbe ! "postStop"
  }

  override def receive: Receive = {
    case msg =>
      sender() ! msg
  }
}

/** Distinct instances of this lease are equal. */
class EqualTestLease(settings: LeaseSettings, system: ExtendedActorSystem) extends TestLease(settings, system) {
  override def equals(other: Any): Boolean = other.isInstanceOf[EqualTestLease]
  override def hashCode: Int = 1
}

class ClusterSingletonLeaseSpec extends PekkoSpec(ConfigFactory.parseString(s"""
     pekko.loglevel = INFO
     pekko.actor.provider = cluster
     pekko.remote.artery.canonical.port = 0
     # a second actor system is started with the same config, so classic remoting must not use a fixed port
     pekko.remote.classic.netty.tcp.port = 0
     # and the cluster MBean of each actor system needs its own name
     pekko.cluster.jmx.multi-mbeans-in-same-jvm = on

     pekko.cluster.singleton {
       use-lease = "test-lease"
       lease-retry-interval = 2000ms
     }

     equal-test-lease-a {
       lease-class = ${classOf[EqualTestLease].getName}
     }
     equal-test-lease-b {
       lease-class = ${classOf[EqualTestLease].getName}
     }
  """).withFallback(TestLease.config)) {
  import TestLease.{ AcquireReq, ReleaseReq }

  val cluster = Cluster(system)
  val testLeaseExt = TestLeaseExt(system)

  override protected def atStartup(): Unit = {
    cluster.join(cluster.selfAddress)
    awaitAssert {
      cluster.selfMember.status shouldEqual MemberStatus.Up
    }
  }

  def extSystem: ExtendedActorSystem = system.asInstanceOf[ExtendedActorSystem]

  val counter = new AtomicInteger()

  def nextName() = s"important-${counter.getAndIncrement()}"

  val shortDuration = 50.millis

  val leaseOwner = cluster.selfMember.address.hostPort

  def nextSettings() = ClusterSingletonManagerSettings(system).withSingletonName(nextName())

  def leaseNameFor(settings: ClusterSingletonManagerSettings): String =
    s"ClusterSingletonLeaseSpec-singleton-pekko://ClusterSingletonLeaseSpec/user/${settings.singletonName}"

  /** Starts a manager, and waits for its first lease acquire, which is left in progress. */
  private def acquiringSingleton(restartable: Boolean): (ActorRef, TestLease, TestProbe) = {
    val lifecycleProbe = TestProbe()
    val settings = nextSettings()
    val singletonProps = Props(new ImportantSingleton(lifecycleProbe.ref))
    val props = ClusterSingletonManager.props(singletonProps, PoisonPill, settings)
    val managerProps =
      if (restartable)
        Props(new ClusterSingletonManager(singletonProps, PoisonPill, settings) {
          override protected[pekko] def aroundReceive(receive: Actor.Receive, msg: Any): Unit = msg match {
            case "crash-manager" => throw TestException("restart singleton manager")
            case _               => super.aroundReceive(receive, msg)
          }
        }).withDispatcher(props.dispatcher)
      else props
    val manager = system.actorOf(managerProps, settings.singletonName)
    val testLease = awaitAssert {
      testLeaseExt.getTestLease(leaseNameFor(settings))
    }
    testLease.probe.expectMsg(AcquireReq(leaseOwner))
    (manager, testLease, lifecycleProbe)
  }

  /**
   * The lease of the started singleton is lost and its release is left in progress. Returns when the manager
   * is acquiring again, with the acquire waiting for that release.
   */
  private def loseLeaseWithReleaseInProgress(
      testLease: TestLease,
      lifecycleProbe: TestProbe,
      releaseResult: Promise[Boolean]): Unit = {
    testLease.setNextReleaseResult(releaseResult.future)
    EventFilter.info(start = "Waiting for lease release in progress", occurrences = 1).intercept {
      // losing the lease releases it, and acquires again once the singleton has terminated
      testLease.getCurrentCallback()(None)
      lifecycleProbe.expectMsg("postStop")
      testLease.probe.expectMsg(ReleaseReq(leaseOwner))
    }
    testLease.probe.expectNoMessage(shortDuration)
  }

  private def startedSingleton(restartable: Boolean = false): (ActorRef, TestLease, TestProbe) = {
    val (manager, testLease, lifecycleProbe) = acquiringSingleton(restartable)
    testLease.initialPromise.success(true)
    lifecycleProbe.expectMsg("preStart")
    (manager, testLease, lifecycleProbe)
  }

  /**
   * Starts a manager under the name of a manager that has terminated. The watcher of the terminated manager can
   * see `Terminated` before the guardian has processed the termination and freed the name, so retry until then.
   */
  private def startReplacementManager(props: Props, name: String): ActorRef =
    awaitAssert {
      system.actorOf(props, name)
    }

  /** Downs the manager while its first lease acquire is still in progress. */
  private def stoppedWhileAcquiring(
      settings: ClusterSingletonManagerSettings = nextSettings()): (ActorRef, TestLease, TestProbe) = {
    val lifecycleProbe = TestProbe()
    val manager = system.actorOf(
      ClusterSingletonManager.props(Props(new ImportantSingleton(lifecycleProbe.ref)), PoisonPill, settings),
      settings.singletonName)
    val testLease = awaitAssert {
      testLeaseExt.getTestLease(leaseNameFor(settings))
    }
    testLease.probe.expectMsg(AcquireReq(leaseOwner))
    val terminationProbe = TestProbe()
    terminationProbe.watch(manager)
    manager ! MemberDowned(cluster.selfMember.copy(MemberStatus.Down))
    terminationProbe.expectTerminated(manager)
    // nothing to release until the acquire completes
    testLease.probe.expectNoMessage(shortDuration)
    (manager, testLease, lifecycleProbe)
  }

  "A singleton with lease" should {

    "not start until lease is available" in {
      val probe = TestProbe()
      val settings = nextSettings()
      system.actorOf(
        ClusterSingletonManager.props(Props(new ImportantSingleton(probe.ref)), PoisonPill, settings),
        settings.singletonName)
      val testLease = awaitAssert {
        testLeaseExt.getTestLease(leaseNameFor(settings))
      } // allow singleton manager to create the lease
      probe.expectNoMessage(shortDuration)
      testLease.initialPromise.complete(Success(true))
      probe.expectMsg("preStart")
    }

    "do not start if lease acquire returns false" in {
      val probe = TestProbe()
      val settings = nextSettings()
      system.actorOf(
        ClusterSingletonManager.props(Props(new ImportantSingleton(probe.ref)), PoisonPill, settings),
        settings.singletonName)
      val testLease = awaitAssert {
        testLeaseExt.getTestLease(leaseNameFor(settings))
      } // allow singleton manager to create the lease
      probe.expectNoMessage(shortDuration)
      testLease.initialPromise.complete(Success(false))
      probe.expectNoMessage(shortDuration)
    }

    "retry trying to get lease if acquire returns false" in {
      val singletonProbe = TestProbe()
      val settings = nextSettings()
      system.actorOf(
        ClusterSingletonManager.props(Props(new ImportantSingleton(singletonProbe.ref)), PoisonPill, settings),
        settings.singletonName)
      val testLease = awaitAssert {
        testLeaseExt.getTestLease(leaseNameFor(settings))
      } // allow singleton manager to create the lease
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      singletonProbe.expectNoMessage(shortDuration)
      val nextResponse = Promise[Boolean]()
      testLease.setNextAcquireResult(nextResponse.future)
      testLease.initialPromise.complete(Success(false))
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      singletonProbe.expectNoMessage(shortDuration)
      nextResponse.complete(Success(true))
      singletonProbe.expectMsg("preStart")
    }

    "do not start if lease acquire fails" in {
      val probe = TestProbe()
      val settings = nextSettings()
      system.actorOf(
        ClusterSingletonManager.props(Props(new ImportantSingleton(probe.ref)), PoisonPill, settings),
        settings.singletonName)
      val testLease = awaitAssert {
        testLeaseExt.getTestLease(leaseNameFor(settings))
      } // allow singleton manager to create the lease
      probe.expectNoMessage(shortDuration)
      testLease.initialPromise.failure(TestException("no lease for you"))
      probe.expectNoMessage(shortDuration)
    }

    "retry trying to get lease if acquire returns fails" in {
      val singletonProbe = TestProbe()
      val settings = nextSettings()
      system.actorOf(
        ClusterSingletonManager.props(Props(new ImportantSingleton(singletonProbe.ref)), PoisonPill, settings),
        settings.singletonName)
      val testLease = awaitAssert {
        testLeaseExt.getTestLease(leaseNameFor(settings))
      } // allow singleton manager to create the lease
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      singletonProbe.expectNoMessage(shortDuration)
      val nextResponse = Promise[Boolean]()
      testLease.setNextAcquireResult(nextResponse.future)
      testLease.initialPromise.failure(TestException("no lease for you"))
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      singletonProbe.expectNoMessage(shortDuration)
      nextResponse.complete(Success(true))
      singletonProbe.expectMsg("preStart")
    }

    "stop singleton if the lease fails periodic check" in {
      val lifecycleProbe = TestProbe()
      val settings = nextSettings()
      system.actorOf(
        ClusterSingletonManager.props(Props(new ImportantSingleton(lifecycleProbe.ref)), PoisonPill, settings),
        settings.singletonName)
      val testLease = awaitAssert {
        testLeaseExt.getTestLease(leaseNameFor(settings))
      }
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      testLease.initialPromise.complete(Success(true))
      lifecycleProbe.expectMsg("preStart")
      val callback = testLease.getCurrentCallback()
      callback(None)
      lifecycleProbe.expectMsg("postStop")
      testLease.probe.expectMsg(ReleaseReq(leaseOwner))

      // should try and reacquire lease
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      lifecycleProbe.expectMsg("preStart")
    }

    "use custom lease name" in {
      val probe = TestProbe()
      val defaultSettings = nextSettings()
      val customLeaseName = s"custom-lease-${defaultSettings.singletonName}"
      val settings =
        defaultSettings.withLeaseSettings(defaultSettings.leaseSettings.get.withLeaseName(customLeaseName))
      settings.leaseSettings.get.leaseName shouldBe customLeaseName
      system.actorOf(
        ClusterSingletonManager.props(Props(new ImportantSingleton(probe.ref)), PoisonPill, settings),
        settings.singletonName)
      val testLease = awaitAssert {
        testLeaseExt.getTestLease(customLeaseName)
      } // allow singleton manager to create the lease
      probe.expectNoMessage(shortDuration)
      testLease.initialPromise.complete(Success(true))
      probe.expectMsg("preStart")
      intercept[IllegalStateException] {
        testLeaseExt.getTestLease(leaseNameFor(settings))
      }
    }

    "log error when lease release fails leaving oldest" in {
      val (manager, testLease, lifecycleProbe) = startedSingleton()
      testLease.setNextAcquireResult(Promise[Boolean]().future)
      testLease.setNextReleaseResult(Future.failed(TestException("no release for you")))
      EventFilter[TestException](pattern = ".*Failed to release lease.*", occurrences = 1).intercept {
        testLease.getCurrentCallback()(Some(TestException("lease lost")))
        testLease.probe.expectMsg(ReleaseReq(leaseOwner))
      }
      lifecycleProbe.expectMsg("postStop")
      lifecycleProbe.watch(manager)
      system.stop(manager)
      lifecycleProbe.expectTerminated(manager)
    }

    "log error when lease release throws synchronously" in {
      val (manager, testLease, lifecycleProbe) = startedSingleton()
      testLease.setNextAcquireResult(Promise[Boolean]().future)
      testLease.setNextReleaseResult(throw TestException("synchronous release failure"))
      EventFilter[TestException](pattern = ".*Failed to release lease.*", occurrences = 1).intercept {
        testLease.getCurrentCallback()(None)
        testLease.probe.expectMsg(ReleaseReq(leaseOwner))
      }
      lifecycleProbe.expectMsg("postStop")
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      lifecycleProbe.watch(manager)
      system.stop(manager)
      lifecycleProbe.expectTerminated(manager)
    }

    "log a failed release with the manager logger after the manager has stopped" in {
      val (manager, testLease, lifecycleProbe) = startedSingleton()
      val terminationProbe = TestProbe()
      val releaseResult = Promise[Boolean]()
      testLease.setNextReleaseResult(releaseResult.future)
      terminationProbe.watch(manager)
      manager ! MemberDowned(cluster.selfMember.copy(MemberStatus.Down))
      testLease.probe.expectMsg(ReleaseReq(leaseOwner))
      lifecycleProbe.expectMsg("postStop")
      terminationProbe.expectTerminated(manager)
      val failure = TestException("late release failure")
      EventFilter.custom({
          case error: Logging.Error =>
            (error.cause eq failure) && error.logClass == classOf[ClusterSingletonManager] &&
            error.message.toString.startsWith("Failed to release lease")
        }, occurrences = 1).intercept {
        releaseResult.failure(failure)
      }
      // The transition already released the lease; termination must not release it again.
      testLease.probe.expectNoMessage(shortDuration)
    }

    "log an unsuccessful release after the manager has stopped" in {
      val (manager, testLease, lifecycleProbe) = startedSingleton()
      val terminationProbe = TestProbe()
      val releaseResult = Promise[Boolean]()
      testLease.setNextReleaseResult(releaseResult.future)
      terminationProbe.watch(manager)
      manager ! MemberDowned(cluster.selfMember.copy(MemberStatus.Down))
      testLease.probe.expectMsg(ReleaseReq(leaseOwner))
      lifecycleProbe.expectMsg("postStop")
      terminationProbe.expectTerminated(manager)
      EventFilter.error(pattern = ".*Failed to release lease.*", occurrences = 1).intercept {
        releaseResult.success(false)
      }
    }

    "release the lease once when stopped directly as oldest" in {
      val (manager, testLease, lifecycleProbe) = startedSingleton()
      val terminationProbe = TestProbe()
      terminationProbe.watch(manager)
      system.stop(manager)
      lifecycleProbe.expectMsg("postStop")
      terminationProbe.expectTerminated(manager)
      testLease.probe.expectMsg(ReleaseReq(leaseOwner))
      testLease.probe.expectNoMessage(shortDuration)
    }

    "retain the lease across an exceptional restart and release it on the final stop" in {
      val (manager, testLease, lifecycleProbe) = startedSingleton(restartable = true)
      EventFilter[TestException](message = "restart singleton manager", occurrences = 1).intercept {
        manager ! "crash-manager"
        lifecycleProbe.expectMsg("postStop")
        // A release here would precede the new acquire and could revoke its ownership later.
        testLease.probe.expectMsg(AcquireReq(leaseOwner))
        lifecycleProbe.expectMsg("preStart")
      }
      // The restarted singleton sent preStart, so reply to that exact actor incarnation.
      lifecycleProbe.reply("still active")
      lifecycleProbe.expectMsg("still active")
      val terminationProbe = TestProbe()
      terminationProbe.watch(manager)
      system.stop(manager)
      lifecycleProbe.expectMsg("postStop")
      terminationProbe.expectTerminated(manager)
      testLease.probe.expectMsg(ReleaseReq(leaseOwner))
      testLease.probe.expectNoMessage(shortDuration)
    }

    "release a lease acquired after the manager stopped while acquiring it" in {
      val (_, testLease, lifecycleProbe) = stoppedWhileAcquiring()
      testLease.initialPromise.success(true)
      testLease.probe.expectMsg(ReleaseReq(leaseOwner))
      testLease.probe.expectNoMessage(shortDuration)
      // the singleton is never started by a stopped manager
      lifecycleProbe.expectNoMessage(shortDuration)
    }

    "not let a replacement manager acquire the lease before the release of a stopped manager completed" in {
      val settings = nextSettings()
      val (_, testLease, _) = stoppedWhileAcquiring(settings)

      // same name on the same actor system, so the same lease instance
      val replacementLifecycleProbe = TestProbe()
      startReplacementManager(
        ClusterSingletonManager.props(Props(new ImportantSingleton(replacementLifecycleProbe.ref)), PoisonPill,
          settings),
        settings.singletonName)
      // the acquire of the stopped manager is still in progress, and may still need to be released
      testLease.probe.expectNoMessage(shortDuration)
      replacementLifecycleProbe.expectNoMessage(shortDuration)

      testLease.initialPromise.success(true)
      testLease.probe.expectMsg(ReleaseReq(leaseOwner))
      // only acquired again after the release completed, so the release can't release the replacement's lease
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      replacementLifecycleProbe.expectMsg("preStart")
      testLease.probe.expectNoMessage(shortDuration)
    }

    "not let a replacement manager acquire the lease before the release of a stopped oldest completed" in {
      val (manager, testLease, lifecycleProbe) = startedSingleton()
      val settings = ClusterSingletonManagerSettings(system).withSingletonName(manager.path.name)
      val releaseResult = Promise[Boolean]()
      testLease.setNextReleaseResult(releaseResult.future)
      watch(manager)
      system.stop(manager)
      expectTerminated(manager)
      lifecycleProbe.expectMsg("postStop")
      testLease.probe.expectMsg(ReleaseReq(leaseOwner))

      val replacementLifecycleProbe = TestProbe()
      startReplacementManager(
        ClusterSingletonManager.props(Props(new ImportantSingleton(replacementLifecycleProbe.ref)), PoisonPill,
          settings),
        settings.singletonName)
      testLease.probe.expectNoMessage(shortDuration)

      releaseResult.success(true)
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      replacementLifecycleProbe.expectMsg("preStart")
    }

    "not acquire the lease after handing over while the acquire waited for a pending release" in {
      val (manager, testLease, lifecycleProbe) = startedSingleton()
      val releaseResult = Promise[Boolean]()
      loseLeaseWithReleaseInProgress(testLease, lifecycleProbe, releaseResult)

      val handOverProbe = TestProbe()
      handOverProbe.send(manager, HandOverToMe)
      handOverProbe.expectMsg(HandOverDone)
      testLease.probe.expectNoMessage(shortDuration)

      // No acquire was started while waiting. Acquiring now would compete with the new oldest node.
      releaseResult.success(true)
      PendingLeaseReleases(system).completed(testLease).futureValue
      testLease.probe.expectNoMessage(shortDuration)
      lifecycleProbe.expectNoMessage(shortDuration)
    }

    "not acquire the lease after the manager stopped while the acquire waited for a pending release" in {
      val (manager, testLease, lifecycleProbe) = startedSingleton()
      val releaseResult = Promise[Boolean]()
      loseLeaseWithReleaseInProgress(testLease, lifecycleProbe, releaseResult)

      watch(manager)
      system.stop(manager)
      expectTerminated(manager)

      releaseResult.success(true)
      PendingLeaseReleases(system).completed(testLease).futureValue
      testLease.probe.expectNoMessage(shortDuration)
      lifecycleProbe.expectNoMessage(shortDuration)
    }

    "not start the singleton for an abandoned acquire that succeeds after the manager is acquiring again" in {
      val lifecycleProbe = TestProbe()
      val settings = nextSettings()
      val manager = system.actorOf(
        ClusterSingletonManager.props(Props(new ImportantSingleton(lifecycleProbe.ref)), PoisonPill, settings),
        settings.singletonName)
      val testLease = awaitAssert {
        testLeaseExt.getTestLease(leaseNameFor(settings))
      }
      testLease.probe.expectMsg(AcquireReq(leaseOwner))

      // Leave AcquiringLease while the acquire is in progress: a removed node is seen as oldest again.
      val otherNode = UniqueAddress(cluster.selfAddress.copy(port = Some(1)), 1L)
      manager ! DelayedMemberRemoved(Member(otherNode, Set.empty, cluster.selfMember.appVersion))
      manager ! OldestChanged(Some(otherNode))
      // And acquire again before the abandoned acquire completes, this acquire waits for its release.
      manager ! OldestChanged(Some(cluster.selfUniqueAddress))
      testLease.probe.expectNoMessage(shortDuration)

      val releaseResult = Promise[Boolean]()
      testLease.setNextReleaseResult(releaseResult.future)
      val secondAcquireResult = Promise[Boolean]()
      testLease.setNextAcquireResult(secondAcquireResult.future)

      // the abandoned acquire succeeds, its lease is released and its result must not start the singleton
      testLease.initialPromise.success(true)
      testLease.probe.expectMsg(ReleaseReq(leaseOwner))
      testLease.probe.expectNoMessage(shortDuration)
      lifecycleProbe.expectNoMessage(shortDuration)

      releaseResult.success(true)
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      lifecycleProbe.expectNoMessage(shortDuration)

      // only the acquire in progress starts the singleton
      secondAcquireResult.success(true)
      lifecycleProbe.expectMsg("preStart")
      testLease.probe.expectNoMessage(shortDuration)
    }

    "not start the singleton for an acquire of the manager instance before a restart" in {
      val (manager, testLease, lifecycleProbe) = acquiringSingleton(restartable = true)
      val releaseResult = Promise[Boolean]()
      testLease.setNextReleaseResult(releaseResult.future)
      val secondAcquireResult = Promise[Boolean]()
      testLease.setNextAcquireResult(secondAcquireResult.future)

      // Restart while the first acquire is in progress. The subscription is received by the restarted manager.
      val transitionProbe = TestProbe()
      EventFilter[TestException](message = "restart singleton manager", occurrences = 1).intercept {
        manager ! "crash-manager"
        manager ! SubscribeTransitionCallBack(transitionProbe.ref)
        transitionProbe.fishForSpecificMessage() {
          case CurrentState(_, AcquiringLease)  => Done
          case Transition(_, _, AcquiringLease) => Done
        }
      }
      // the restarted manager is acquiring again, and its acquire waits for the acquire before the restart
      testLease.probe.expectNoMessage(shortDuration)

      // the acquire before the restart succeeds, its lease is released and its result must not start the singleton
      testLease.initialPromise.success(true)
      testLease.probe.expectMsg(ReleaseReq(leaseOwner))
      testLease.probe.expectNoMessage(shortDuration)
      lifecycleProbe.expectNoMessage(shortDuration)

      releaseResult.success(true)
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      lifecycleProbe.expectNoMessage(shortDuration)

      // only the acquire of the restarted manager starts the singleton
      secondAcquireResult.success(true)
      lifecycleProbe.expectMsg("preStart")
      testLease.probe.expectNoMessage(shortDuration)
    }

    "not start another acquire for a retry scheduled before the manager left AcquiringLease" in {
      val (manager, testLease, lifecycleProbe) = acquiringSingleton(restartable = false)
      val secondAcquireResult = Promise[Boolean]()
      testLease.setNextAcquireResult(secondAcquireResult.future)
      // the unsuccessful acquire schedules a retry
      EventFilter.info(start = "Acquire lease result false", occurrences = 1).intercept {
        testLease.initialPromise.success(false)
      }

      // Leave AcquiringLease before the retry: a removed node is seen as oldest again.
      val otherNode = UniqueAddress(cluster.selfAddress.copy(port = Some(1)), 1L)
      manager ! DelayedMemberRemoved(Member(otherNode, Set.empty, cluster.selfMember.appVersion))
      manager ! OldestChanged(Some(otherNode))
      // and acquire again, this acquire is in progress when the retry was due
      manager ! OldestChanged(Some(cluster.selfUniqueAddress))
      testLease.probe.expectMsg(AcquireReq(leaseOwner))

      // the retry of the first acquire must not start another acquire
      testLease.probe.expectNoMessage(
        ClusterSingletonManagerSettings(system).leaseSettings.get.leaseRetryInterval + 500.millis)
      lifecycleProbe.expectNoMessage(shortDuration)

      // the acquire in progress is still the one that is handled
      secondAcquireResult.success(true)
      lifecycleProbe.expectMsg("preStart")
      testLease.probe.expectNoMessage(shortDuration)
    }

    "not acquire the lease for a retry while the old singleton has not terminated" in {
      val lifecycleProbe = TestProbe()
      val settings = nextSettings()
      // the singleton does not stop for the termination message
      val manager = system.actorOf(
        ClusterSingletonManager.props(Props(new ImportantSingleton(lifecycleProbe.ref)), "ignored", settings),
        settings.singletonName)
      val testLease = awaitAssert {
        testLeaseExt.getTestLease(leaseNameFor(settings))
      }
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      testLease.initialPromise.success(true)
      lifecycleProbe.expectMsg("preStart")
      val singleton = lifecycleProbe.lastSender

      testLease.getCurrentCallback()(None)
      testLease.probe.expectMsg(ReleaseReq(leaseOwner))

      manager ! LeaseRetry
      testLease.probe.expectNoMessage(shortDuration)

      // the lease is acquired again once the old singleton has terminated
      singleton ! PoisonPill
      lifecycleProbe.expectMsg("postStop")
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      lifecycleProbe.expectMsg("preStart")
      // this singleton doesn't stop for the termination message, don't leave it for the shutdown of the system
      system.stop(manager)
    }

    "keep checking for a release in progress that does not complete, and acquire when it completed" in {
      val (_, testLease, lifecycleProbe) = startedSingleton()
      val releaseResult = Promise[Boolean]()
      loseLeaseWithReleaseInProgress(testLease, lifecycleProbe, releaseResult)

      // checked again at the retry interval, which is logged, and no acquire is started
      EventFilter.info(start = "Waiting for lease release in progress", occurrences = 1).intercept {}
      testLease.probe.expectNoMessage(shortDuration)

      releaseResult.success(true)
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      lifecycleProbe.expectMsg("preStart")
    }

    "ask once to be notified of the completion of a release in progress, however often it is checked" in {
      val notifications = new AtomicInteger
      val lifecycleProbe = TestProbe()
      val settings = nextSettings()
      val singletonProps = Props(new ImportantSingleton(lifecycleProbe.ref))
      val props = ClusterSingletonManager.props(singletonProps, PoisonPill, settings)
      system.actorOf(
        Props(new ClusterSingletonManager(singletonProps, PoisonPill, settings) {
          override protected[pekko] def aroundReceive(receive: Actor.Receive, msg: Any): Unit = {
            msg match {
              case _: PendingLeaseReleasesCompleted => notifications.incrementAndGet()
              case _                                =>
            }
            super.aroundReceive(receive, msg)
          }
        }).withDispatcher(props.dispatcher),
        settings.singletonName)
      val testLease = awaitAssert {
        testLeaseExt.getTestLease(leaseNameFor(settings))
      }
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      testLease.initialPromise.success(true)
      lifecycleProbe.expectMsg("preStart")

      val releaseResult = Promise[Boolean]()
      loseLeaseWithReleaseInProgress(testLease, lifecycleProbe, releaseResult)
      // the release is checked again at each retry interval, without acquiring
      (1 to 2).foreach { _ =>
        EventFilter.info(start = "Waiting for lease release in progress", occurrences = 1).intercept {}
      }
      testLease.probe.expectNoMessage(shortDuration)
      notifications.get shouldBe 0

      // acquired once when the release completed
      testLease.setNextAcquireResult(Future.successful(true))
      releaseResult.success(true)
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      lifecycleProbe.expectMsg("preStart")
      testLease.probe.expectNoMessage(shortDuration)
      // the manager was woken up by one notification, not by one for each time that it checked the release
      notifications.get shouldBe 1
    }

    "not wait for the release in progress of another lease instance that is equal to its lease" in {
      def equalLeaseSettings(leaseImplementation: String): ClusterSingletonManagerSettings = {
        val settings = nextSettings()
        settings.withLeaseSettings(
          new LeaseUsageSettings(leaseImplementation, settings.leaseSettings.get.leaseRetryInterval))
      }
      def start(settings: ClusterSingletonManagerSettings): (TestLease, TestProbe) = {
        val lifecycleProbe = TestProbe()
        system.actorOf(
          ClusterSingletonManager.props(Props(new ImportantSingleton(lifecycleProbe.ref)), PoisonPill, settings),
          settings.singletonName)
        val testLease = awaitAssert {
          testLeaseExt.getTestLease(leaseNameFor(settings))
        }
        testLease.probe.expectMsg(AcquireReq(leaseOwner))
        (testLease, lifecycleProbe)
      }

      val (testLeaseA, lifecycleProbeA) = start(equalLeaseSettings("equal-test-lease-a"))
      testLeaseA.initialPromise.success(true)
      lifecycleProbeA.expectMsg("preStart")
      // the manager of lease A waits for the release of A before it acquires A again
      val releaseResult = Promise[Boolean]()
      loseLeaseWithReleaseInProgress(testLeaseA, lifecycleProbeA, releaseResult)

      // another lease instance, from another configuration, that is equal to lease A, is acquired meanwhile
      val (testLeaseB, lifecycleProbeB) = start(equalLeaseSettings("equal-test-lease-b"))
      testLeaseB should not be theSameInstanceAs(testLeaseA)
      testLeaseB shouldBe testLeaseA
      testLeaseB.initialPromise.success(true)
      lifecycleProbeB.expectMsg("preStart")

      // lease A is still only acquired again after its release has completed
      testLeaseA.probe.expectNoMessage(shortDuration)
      testLeaseA.setNextAcquireResult(Future.successful(true))
      releaseResult.success(true)
      testLeaseA.probe.expectMsg(AcquireReq(leaseOwner))
      lifecycleProbeA.expectMsg("preStart")
    }

    "release a lost lease before acquiring it again when the singleton had already terminated" in {
      val (_, testLease, lifecycleProbe) = startedSingleton()
      EventFilter.info(pattern = "Singleton actor .* was terminated", occurrences = 1).intercept {
        lifecycleProbe.lastSender ! PoisonPill
        lifecycleProbe.expectMsg("postStop")
      }
      val releaseResult = Promise[Boolean]()
      testLease.setNextReleaseResult(releaseResult.future)

      testLease.getCurrentCallback()(None)
      // an acquire before the release could be released by it
      testLease.probe.expectMsg(ReleaseReq(leaseOwner))
      testLease.probe.expectNoMessage(shortDuration)

      releaseResult.success(true)
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      lifecycleProbe.expectMsg("preStart")
    }

    "not start the singleton when the lease is reported as lost before the result of its acquire is handled" in {
      val lifecycleProbe = TestProbe()
      val settings = nextSettings()
      val singletonProps = Props(new ImportantSingleton(lifecycleProbe.ref))
      val props = ClusterSingletonManager.props(singletonProps, PoisonPill, settings)
      system.actorOf(
        Props(new ClusterSingletonManager(singletonProps, PoisonPill, settings) {
          private var firstResult = true
          override protected[pekko] def aroundReceive(receive: Actor.Receive, msg: Any): Unit = msg match {
            case _: AcquireLeaseCompleted if firstResult =>
              // The acquire has completed. The lease reports the loss before the manager handles the result:
              // the result is put back in the mailbox, after the notification of the lease.
              firstResult = false
              testLeaseExt.getTestLease(leaseNameFor(settings)).getCurrentCallback()(None)
              self ! msg
            case _ => super.aroundReceive(receive, msg)
          }
        }).withDispatcher(props.dispatcher),
        settings.singletonName)
      val testLease = awaitAssert {
        testLeaseExt.getTestLease(leaseNameFor(settings))
      }
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      val secondAcquireResult = Promise[Boolean]()
      testLease.setNextAcquireResult(secondAcquireResult.future)

      testLease.initialPromise.success(true)
      // the lost lease is released and acquired again, its acquire must not start the singleton
      testLease.probe.expectMsg(ReleaseReq(leaseOwner))
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      lifecycleProbe.expectNoMessage(shortDuration)

      secondAcquireResult.success(true)
      lifecycleProbe.expectMsg("preStart")
      testLease.probe.expectNoMessage(shortDuration)
    }

    "not stop the singleton for a lease lost notification of an earlier acquire" in {
      val (_, testLease, lifecycleProbe) = startedSingleton()
      val firstCallback = testLease.getCurrentCallback()
      firstCallback(None)
      lifecycleProbe.expectMsg("postStop")
      testLease.probe.expectMsg(ReleaseReq(leaseOwner))
      // acquired again by a later acquire, which has its own callback
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      lifecycleProbe.expectMsg("preStart")
      val secondCallback = testLease.getCurrentCallback()
      secondCallback should not be theSameInstanceAs(firstCallback)

      // a late notification for the first acquire is not about the lease that is held now
      firstCallback(None)
      lifecycleProbe.expectNoMessage(shortDuration)
      testLease.probe.expectNoMessage(shortDuration)

      // the notification for the acquire that holds the lease still stops the singleton
      secondCallback(None)
      lifecycleProbe.expectMsg("postStop")
      testLease.probe.expectMsg(ReleaseReq(leaseOwner))
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      lifecycleProbe.expectMsg("preStart")
    }

    "not release when the acquire in progress at stop does not succeed" in {
      val (_, testLease, lifecycleProbe) = stoppedWhileAcquiring()
      testLease.initialPromise.success(false)
      testLease.probe.expectNoMessage(shortDuration)
      lifecycleProbe.expectNoMessage(shortDuration)
    }

    "observe that it is no longer the oldest while acquiring the lease, and stop when the node leaves" in {
      val leavingSystem = ActorSystem("ClusterSingletonLeaseSpecLeaving", system.settings.config)
      try {
        val leavingCluster = Cluster(leavingSystem)
        leavingCluster.join(leavingCluster.selfAddress)
        awaitAssert {
          leavingCluster.selfMember.status shouldEqual MemberStatus.Up
        }
        val lifecycleProbe = TestProbe()(leavingSystem)
        val settings = ClusterSingletonManagerSettings(leavingSystem).withSingletonName("leaving")
        val manager = leavingSystem.actorOf(
          ClusterSingletonManager.props(Props(new ImportantSingleton(lifecycleProbe.ref)), PoisonPill, settings),
          settings.singletonName)
        val testLease = awaitAssert {
          TestLeaseExt(leavingSystem).getTestLease(
            s"${leavingSystem.name}-singleton-pekko://${leavingSystem.name}/user/${settings.singletonName}")
        }
        // the acquire is left in progress, the manager stays in AcquiringLease
        val leavingLeaseOwner = leavingCluster.selfAddress.hostPort
        testLease.probe.expectMsg(AcquireReq(leavingLeaseOwner))

        val transitionProbe = TestProbe()(leavingSystem)
        manager ! SubscribeTransitionCallBack(transitionProbe.ref)
        transitionProbe.expectMsg(CurrentState(manager, AcquiringLease))
        transitionProbe.watch(manager)

        leavingCluster.leave(leavingCluster.selfAddress)
        // Without the OldestChanged the manager keeps acquiring until the node is removed, which the
        // cluster-exiting phase of the coordinated shutdown waits for until it times out.
        transitionProbe.expectMsg(Transition(manager, AcquiringLease, WasOldest))
        // nothing to release until the acquire completes
        testLease.probe.expectNoMessage(shortDuration)
        // The acquire succeeds after the manager stepped down. Its lease is released, and no singleton is started.
        testLease.initialPromise.success(true)
        testLease.probe.expectMsg(ReleaseReq(leavingLeaseOwner))
        transitionProbe.expectTerminated(manager)
        lifecycleProbe.expectNoMessage(shortDuration)
        testLease.probe.expectNoMessage(shortDuration)
      } finally shutdown(leavingSystem)
    }

    "release a lease acquired after the manager stepped down while acquiring it, and not start the singleton" in {
      val (manager, testLease, lifecycleProbe) = acquiringSingleton(restartable = false)
      val transitionProbe = TestProbe()
      manager ! SubscribeTransitionCallBack(transitionProbe.ref)
      transitionProbe.expectMsg(CurrentState(manager, AcquiringLease))

      // Another node is observed as the oldest while the acquire is in progress, so the manager steps down.
      val otherNode = UniqueAddress(cluster.selfAddress.copy(port = Some(1)), 1L)
      manager ! OldestChanged(Some(otherNode))
      transitionProbe.expectMsg(Transition(manager, AcquiringLease, WasOldest))
      // nothing to release until the acquire completes
      testLease.probe.expectNoMessage(shortDuration)

      // the acquire completes normally, its lease is released and its result must not start the singleton
      testLease.initialPromise.success(true)
      testLease.probe.expectMsg(ReleaseReq(leaseOwner))
      lifecycleProbe.expectNoMessage(shortDuration)
      // the manager has stepped down for good: it stays in WasOldest and doesn't acquire the lease again
      transitionProbe.expectNoMessage(shortDuration)
      testLease.probe.expectNoMessage(shortDuration)
      // the other node doesn't exist, don't leave the manager retrying the take over
      system.stop(manager)
    }

    "release lease when leaving oldest" in {
      val singletonProbe = TestProbe()
      val settings = nextSettings()
      system.actorOf(
        ClusterSingletonManager.props(Props(new ImportantSingleton(singletonProbe.ref)), PoisonPill, settings),
        settings.singletonName)
      val testLease = awaitAssert {
        testLeaseExt.getTestLease(leaseNameFor(settings))
      } // allow singleton manager to create the lease
      singletonProbe.expectNoMessage(shortDuration)
      testLease.probe.expectMsg(AcquireReq(leaseOwner))
      testLease.initialPromise.complete(Success(true))
      singletonProbe.expectMsg("preStart")
      cluster.leave(cluster.selfAddress)
      testLease.probe.expectMsg(ReleaseReq(leaseOwner))
    }
  }
}
