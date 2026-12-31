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

package org.apache.pekko.cluster.sbr

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicLong

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.Try

import org.apache.pekko
import pekko.actor.Actor
import pekko.actor.Address
import pekko.actor.DeadLetterSuppression
import pekko.actor.ExtendedActorSystem
import pekko.actor.Props
import pekko.actor.Stash
import pekko.actor.Timers
import pekko.annotation.InternalApi
import pekko.annotation.InternalStableApi
import pekko.cluster.Cluster
import pekko.cluster.ClusterEvent
import pekko.cluster.ClusterEvent._
import pekko.cluster.ClusterLogMarker
import pekko.cluster.ClusterSettings.DataCenter
import pekko.cluster.Member
import pekko.cluster.MemberStatus
import pekko.cluster.Reachability
import pekko.cluster.UniqueAddress
import pekko.cluster.sbr.DowningStrategy.Decision
import pekko.coordination.lease.scaladsl.Lease
import pekko.event.DiagnosticMarkerBusLoggingAdapter
import pekko.event.Logging
import pekko.pattern.pipe
import pekko.remote.artery.ThisActorSystemQuarantinedEvent

/**
 * INTERNAL API
 */
@InternalApi private[sbr] object SplitBrainResolver {

  def props(stableAfter: FiniteDuration, strategy: DowningStrategy): Props =
    Props(new SplitBrainResolver(stableAfter, strategy))

  def props(stableAfter: FiniteDuration, createStrategy: () => DowningStrategy): Props =
    Props(new SplitBrainResolver(stableAfter, createStrategy()))

  case object Tick

  /**
   * Response (result) of the acquire lease request.
   */
  final case class AcquireLeaseResult(holdingLease: Boolean)

  /**
   * Response (result) of the release lease request.
   */
  final case class ReleaseLeaseResult(released: Boolean)

  // Unique across actor restarts within the JVM because a restarted actor shares the same ActorRef and mailbox.
  private val leaseAttemptCounter = new AtomicLong(0L)
  private[sbr] def nextLeaseAttemptId(): Long = leaseAttemptCounter.incrementAndGet()
  private val leaseAcquireEpochCounter = new AtomicLong(0L)
  private[sbr] def nextLeaseAcquireEpoch(): Long = leaseAcquireEpochCounter.incrementAndGet()

  private[sbr] final case class AcquireLeaseCompleted(id: Long, holdingLease: Boolean) extends DeadLetterSuppression
  private[sbr] final case class ReleaseLeaseAttemptResult(
      id: Long,
      epoch: Long,
      released: Boolean,
      failed: Boolean)
      extends DeadLetterSuppression
  private[sbr] final case class ReleaseLeaseTimeout(id: Long)
  private[sbr] case object ReleaseLeaseTimeoutKey

  /**
   * For delayed acquire of the lease.
   */
  case object AcquireLease

  sealed trait ReleaseLeaseCondition
  object ReleaseLeaseCondition {
    case object NoLease extends ReleaseLeaseCondition
    final case class WhenMembersRemoved(nodes: Set[UniqueAddress]) extends ReleaseLeaseCondition
    final case class WhenTimeElapsed(deadline: Deadline) extends ReleaseLeaseCondition
  }

  final case class ReachabilityChangedStats(
      firstChangeTimestamp: Long,
      latestChangeTimestamp: Long,
      changeCount: Long) {

    def isEmpty: Boolean =
      changeCount == 0

    override def toString: String = {
      if (isEmpty)
        "reachability unchanged"
      else {
        val now = System.nanoTime()
        s"reachability changed $changeCount times since ${(now - firstChangeTimestamp).nanos.toMillis} ms ago, " +
        s"latest change was ${(now - latestChangeTimestamp).nanos.toMillis} ms ago"
      }
    }
  }

}

/**
 * INTERNAL API
 *
 * Unreachable members will be downed by this actor according to the given strategy.
 * It is active on the leader node in the cluster.
 *
 * The implementation is split into two classes SplitBrainResolver and SplitBrainResolverBase to be
 * able to unit test the logic without running cluster.
 */
@InternalApi private[sbr] final class SplitBrainResolver(stableAfter: FiniteDuration, strategy: DowningStrategy)
    extends SplitBrainResolverBase(stableAfter, strategy) {

  private val cluster = Cluster(context.system)

  log.info(
    s"SBR started. Config: strategy [{}], stable-after [{}], down-all-when-unstable [{}], selfUniqueAddress [{}], selfDc [$selfDc].",
    Logging.simpleName(strategy.getClass),
    stableAfter.toCoarsest,
    if (downAllWhenUnstable == Duration.Zero) "off" else downAllWhenUnstable.toCoarsest,
    s"${selfUniqueAddress.address}#${selfUniqueAddress.longUid}")

  override def selfUniqueAddress: UniqueAddress = cluster.selfUniqueAddress
  override def selfDc: DataCenter = cluster.selfDataCenter

  // re-subscribe when restart
  override def preStart(): Unit = {
    cluster.subscribe(self, ClusterEvent.InitialStateAsEvents, classOf[ClusterDomainEvent])
    // note that this is artery only
    context.system.eventStream.subscribe(self, classOf[ThisActorSystemQuarantinedEvent])
    super.preStart()
    if (hasInheritedLeasePending) {
      requestInitialClusterStateForInheritedLease()
      cluster.sendCurrentClusterState(self)
    }
  }

  override protected[sbr] def onLateAcquiredLease(): Unit = {
    if (!hasWaitingForInitialStateForInheritedLease) {
      requestInitialClusterStateForInheritedLease()
      cluster.sendCurrentClusterState(self)
    }
  }

  override def postStop(): Unit = {
    cluster.unsubscribe(self)
    context.system.eventStream.unsubscribe(self, classOf[ThisActorSystemQuarantinedEvent])
    super.postStop()
  }

  override def down(node: UniqueAddress, decision: Decision): Unit = {
    log.info(ClusterLogMarker.sbrDowningNode(node, decision), "SBR is downing [{}]", node)
    cluster.down(node.address)
  }

}

/**
 * INTERNAL API
 *
 * The implementation is split into two classes SplitBrainResolver and SplitBrainResolverBase to be
 * able to unit test the logic without running cluster.
 */
@InternalApi private[sbr] abstract class SplitBrainResolverBase(stableAfter: FiniteDuration, _strategy: DowningStrategy)
    extends Actor
    with Stash
    with Timers {

  import DowningStrategy._
  import SplitBrainResolver._
  import SplitBrainResolver.ReleaseLeaseCondition.NoLease

  val log: DiagnosticMarkerBusLoggingAdapter = Logging.withMarker(this)

  @InternalStableApi
  def strategy: DowningStrategy = _strategy

  @InternalStableApi
  def selfUniqueAddress: UniqueAddress

  def selfDc: DataCenter

  def down(node: UniqueAddress, decision: Decision): Unit

  // would be better as constructor parameter, but don't want to break Cinnamon instrumentation
  private val settings = new SplitBrainResolverSettings(context.system.settings.config)

  def downAllWhenUnstable: FiniteDuration =
    settings.DownAllWhenUnstable

  private def releaseLeaseAfter: FiniteDuration = strategy match {
    case lm: LeaseMajority => lm.releaseAfter
    case other             =>
      throw new IllegalStateException(s"Unexpected use of releaseLeaseAfter for strategy [${other.getClass.getName}]")
  }

  // Local safety timeout strictly longer than operationTimeout so the lease implementation's own operation
  // timeout normally resolves first, while still unblocking SBR if a broken lease future hangs indefinitely.
  private def releaseLeaseSafetyTimeout(l: Lease): FiniteDuration = {
    val opTimeout = l.settings.timeoutSettings.operationTimeout
    if (opTimeout > Duration.Zero) {
      if (opTimeout.toNanos <= Long.MaxValue / 2) opTimeout * 2
      else FiniteDuration(Long.MaxValue, NANOSECONDS)
    } else if (l.settings.timeoutSettings.heartbeatTimeout > Duration.Zero)
      l.settings.timeoutSettings.heartbeatTimeout
    else releaseLeaseAfter.max(1.second)
  }

  def tickInterval: FiniteDuration = 1.second

  timers.startTimerWithFixedDelay(Tick, Tick, tickInterval)

  var leader = false
  var selfMemberAdded = false

  private def internalDispatcher: ExecutionContext =
    context.system.asInstanceOf[ExtendedActorSystem].dispatchers.internalDispatcher

  // overridden in tests
  protected def newStableDeadline(): Deadline = Deadline.now + stableAfter
  var stableDeadline: Deadline = _
  def resetStableDeadline(): Unit = {
    stableDeadline = newStableDeadline()
  }

  resetStableDeadline()

  private var reachabilityChangedStats: ReachabilityChangedStats =
    ReachabilityChangedStats(System.nanoTime(), System.nanoTime(), 0)

  private def resetReachabilityChangedStats(): Unit = {
    val now = System.nanoTime()
    reachabilityChangedStats = ReachabilityChangedStats(now, now, 0)
  }

  private def isSelfDownOrExiting: Boolean =
    strategy.allMembersInDC.exists(m =>
      m.uniqueAddress == selfUniqueAddress &&
      (m.status == MemberStatus.Down || m.status == MemberStatus.Exiting))

  private def resetReachabilityChangedStatsIfAllUnreachableDowned(): Unit = {
    if (!reachabilityChangedStats.isEmpty &&
      strategy.isAllUnreachableDownOrExiting &&
      !strategy.hasDownableIndirectlyConnected &&
      (isSelfDownOrExiting || strategy.reachability.isReachable(selfUniqueAddress))) {
      log.debug("SBR resetting reachability stats, after all unreachable healed, downed or removed")
      resetReachabilityChangedStats()
    }
  }

  private def selfObservers(): Set[UniqueAddress] =
    if (strategy.reachability.isReachable(selfUniqueAddress)) Set.empty
    else {
      val builder = Set.newBuilder[UniqueAddress]
      strategy.reachability.records.foreach { rec =>
        if (rec.subject == selfUniqueAddress) builder += rec.observer
      }
      builder.result()
    }

  private var releaseLeaseCondition: ReleaseLeaseCondition = NoLease
  private var leaseAcquireEpoch: Long = 0L
  private var activeAcquireAttemptId: Option[Long] = None
  private var inFlightReleaseLeaseId: Option[Long] = None
  private var pendingReleaseIdInCurrentEpoch: Option[Long] = None
  private var failedReleaseCountInEpoch: Int = 0
  private var releaseLeaseUncertain: Boolean = false
  private var releaseCompletedDuringActiveAcquire: Boolean = false
  private var inheritedLeasePending: Boolean = false
  private var waitingForInitialStateForInheritedLease: Boolean = false
  private var restarting: Boolean = false

  private def isReleasingLease: Boolean = inFlightReleaseLeaseId.isDefined
  private def hasPendingReleaseInCurrentEpoch: Boolean = pendingReleaseIdInCurrentEpoch.isDefined

  private def recordLeaseAcquiredEpoch(): Unit = {
    leaseAcquireEpoch = nextLeaseAcquireEpoch()
    failedReleaseCountInEpoch = 0
    pendingReleaseIdInCurrentEpoch = None
  }

  protected[sbr] def hasInheritedLeasePending: Boolean = inheritedLeasePending
  protected[sbr] def hasWaitingForInitialStateForInheritedLease: Boolean = waitingForInitialStateForInheritedLease

  protected[sbr] def requestInitialClusterStateForInheritedLease(): Unit = {
    waitingForInitialStateForInheritedLease = true
  }

  protected[sbr] def onLateAcquiredLease(): Unit = ()

  private def selfReadyForInheritedLease: Boolean =
    selfMemberAdded || strategy.allMembersInDC.exists(m =>
      m.uniqueAddress == selfUniqueAddress && m.status == MemberStatus.Exiting)

  private def downedMembersInDc: Set[UniqueAddress] =
    strategy.allMembersInDC.collect {
      case m if m.status == MemberStatus.Down => m.uniqueAddress
    }.toSet

  private def resolveInheritedLeaseIfNeeded(): Unit = {
    if (inheritedLeasePending && !waitingForInitialStateForInheritedLease && selfReadyForInheritedLease) {
      inheritedLeasePending = false
      if (releaseLeaseCondition == NoLease) {
        val downedMembers = downedMembersInDc
        if (downedMembers.nonEmpty) {
          log.info(
            "SBR holds an inherited lease while [{}] member(s) are Down; " +
            "waiting for downed members [{}] to be removed before releasing lease",
            downedMembers.size,
            downedMembers.mkString(", "))
          releaseLeaseCondition = ReleaseLeaseCondition.WhenMembersRemoved(downedMembers)
        } else {
          log.info(
            "SBR holds an inherited lease; scheduling lease release after [{} ms]",
            releaseLeaseAfter.toMillis)
          releaseLeaseCondition = ReleaseLeaseCondition.WhenTimeElapsed(Deadline.now + releaseLeaseAfter)
        }
      }
    }
  }

  private def updateReleaseLeaseCondition(downedNodes: Set[UniqueAddress]): Unit = {
    val existingDowned =
      if (inheritedLeasePending) downedMembersInDc
      else Set.empty[UniqueAddress]
    inheritedLeasePending = false
    waitingForInitialStateForInheritedLease = false
    val combinedDowned = existingDowned.union(downedNodes)
    releaseLeaseCondition = releaseLeaseCondition match {
      case ReleaseLeaseCondition.WhenMembersRemoved(nodes) =>
        ReleaseLeaseCondition.WhenMembersRemoved(nodes.union(combinedDowned))
      case _ =>
        if (combinedDowned.isEmpty)
          ReleaseLeaseCondition.WhenTimeElapsed(Deadline.now + releaseLeaseAfter)
        else
          ReleaseLeaseCondition.WhenMembersRemoved(combinedDowned)
    }
  }

  /** Helper to wrap updates to strategy info with, so that stable-after timer is reset and information is logged about state change */
  def mutateMemberInfo(resetStable: Boolean)(f: () => Unit): Unit = {
    val unreachableBefore = strategy.unreachable.size
    f()
    val unreachableAfter = strategy.unreachable.size

    def earliestTimeOfDecision: String =
      Instant.now().plus(stableAfter.toMillis, ChronoUnit.MILLIS).toString

    if (resetStable) {
      if (isResponsible) {
        if (unreachableBefore == 0 && unreachableAfter > 0) {
          log.info(
            "SBR found unreachable members, waiting for stable-after = {} ms before taking downing decision. " +
            "Now {} unreachable members found. Downing decision will not be made before {}.",
            stableAfter.toMillis,
            unreachableAfter,
            earliestTimeOfDecision)
        } else if (unreachableBefore > 0 && unreachableAfter == 0) {
          log.info(
            "SBR found all unreachable members healed during stable-after period, no downing decision necessary for now.")
        } else if (unreachableAfter > 0) {
          log.info(
            "SBR found unreachable members changed during stable-after period. Resetting timer. " +
            "Now {} unreachable members found. Downing decision will not be made before {}.",
            unreachableAfter,
            earliestTimeOfDecision)
        }
        // else no unreachable members found but set of members changed
      }

      log.debug("SBR reset stable deadline when members/unreachable changed")
      resetStableDeadline()
    }
  }

  /** Helper to wrap updates to `leader` and `selfMemberAdded` to log changes in responsibility status */
  def mutateResponsibilityInfo(f: () => Unit): Unit = {
    val responsibleBefore = isResponsible
    f()
    val responsibleAfter = isResponsible

    if (!responsibleBefore && responsibleAfter)
      log.info(
        "This node is now the leader responsible for taking SBR decisions among the reachable nodes " +
        "(more leaders may exist).")
    else if (responsibleBefore && !responsibleAfter)
      log.info("This node is not the leader any more and not responsible for taking SBR decisions.")

    if (leader && !selfMemberAdded)
      log.debug("This node is leader but !selfMemberAdded.")
  }

  private var unreachableDataCenters = Set.empty[DataCenter]

  override def preStart(): Unit = {
    super.preStart()
    if (releaseLeaseCondition == NoLease && strategy.lease.exists(_.checkLease())) {
      recordLeaseAcquiredEpoch()
      inheritedLeasePending = true
      log.info(
        "SBR started while lease is already held; waiting for initial cluster state before scheduling lease release")
    }
  }

  override def preRestart(reason: Throwable, message: Option[Any]): Unit = {
    restarting = true
    // InitialStateAsEvents on restart re-delivers current cluster state into a fresh DowningStrategy;
    // drop stashed pre-restart ClusterDomainEvents and CurrentClusterState so stale events cannot pollute it
    // or prematurely satisfy the post-restart CurrentClusterState barrier.
    unstashAll {
      case _: ClusterDomainEvent | _: CurrentClusterState => false
      case _                                              => true
    }
    super.preRestart(reason, message)
  }

  override def postStop(): Unit = {
    if (!restarting && (releaseLeaseCondition != NoLease || inheritedLeasePending)) {
      log.info(
        "SBR is stopped and owns the lease. The lease will not be released until after the " +
        "lease heartbeat-timeout.")
    }
    super.postStop()
  }

  def receive: Receive = {
    case _: CurrentClusterState                                 => currentClusterStateReceived()
    case SeenChanged(_, seenBy)                                 => seenChanged(seenBy)
    case MemberJoined(m)                                        => addJoining(m)
    case MemberWeaklyUp(m)                                      => addWeaklyUp(m)
    case MemberUp(m)                                            => addUp(m)
    case MemberLeft(m)                                          => leaving(m)
    case MemberExited(m)                                        => exited(m)
    case UnreachableMember(m)                                   => unreachableMember(m)
    case MemberDowned(m)                                        => downed(m)
    case ReachableMember(m)                                     => reachableMember(m)
    case ReachabilityChanged(r)                                 => reachabilityChanged(r)
    case MemberRemoved(m, _)                                    => remove(m)
    case UnreachableDataCenter(dc)                              => unreachableDataCenter(dc)
    case ReachableDataCenter(dc)                                => reachableDataCenter(dc)
    case LeaderChanged(leaderOption)                            => leaderChanged(leaderOption)
    case AcquireLeaseCompleted(_, holdingLease)                 => lateAcquireLeaseResult(holdingLease)
    case AcquireLeaseResult(holdingLease)                       => lateAcquireLeaseResult(holdingLease)
    case ReleaseLeaseResult(released)                           => releaseLeaseResult(released)
    case ReleaseLeaseAttemptResult(id, epoch, released, failed) =>
      releaseLeaseAttemptResult(id, epoch, released, failed)
    case ReleaseLeaseTimeout(id)                    => releaseLeaseTimeout(id)
    case Tick                                       => tick()
    case ThisActorSystemQuarantinedEvent(_, remote) => thisActorSystemWasQuarantined(remote)
    case _: ClusterDomainEvent                      => // not interested in other events
  }

  private def currentClusterStateReceived(): Unit = {
    waitingForInitialStateForInheritedLease = false
    resolveInheritedLeaseIfNeeded()
  }

  private def lateAcquireLeaseResult(holdingLease: Boolean): Unit = {
    if (holdingLease) {
      recordLeaseAcquiredEpoch()
      releaseLeaseUncertain = false
      if (releaseLeaseCondition == NoLease && !inheritedLeasePending) {
        inheritedLeasePending = true
        onLateAcquiredLease()
        if (!waitingForInitialStateForInheritedLease && selfReadyForInheritedLease) {
          resolveInheritedLeaseIfNeeded()
        } else {
          log.info(
            "SBR received late lease acquire completion; " +
            "deferring lease release scheduling until cluster state arrives")
        }
      }
    } else {
      log.debug("Ignoring late AcquireLeaseResult(false) in default receive state")
    }
  }

  private def leaderChanged(leaderOption: Option[Address]): Unit = {
    mutateResponsibilityInfo { () =>
      leader = leaderOption.contains(selfUniqueAddress.address)
    }
  }

  private def tick(): Unit = {
    // note the DownAll due to instability is running on all nodes to make that decision as quickly and
    // aggressively as possible if time is out
    if (reachabilityChangedStats.changeCount > 0) {
      val now = System.nanoTime()
      val durationSinceLatestChange = (now - reachabilityChangedStats.latestChangeTimestamp).nanos
      val durationSinceFirstChange = (now - reachabilityChangedStats.firstChangeTimestamp).nanos

      val downAllWhenUnstableEnabled = downAllWhenUnstable > Duration.Zero
      if (downAllWhenUnstableEnabled && durationSinceFirstChange > (stableAfter + downAllWhenUnstable)) {
        log.warning(
          ClusterLogMarker.sbrInstability,
          "SBR detected instability and will down all nodes: {}",
          reachabilityChangedStats)
        actOnDecision(DownAll)
      } else if (!downAllWhenUnstableEnabled && durationSinceLatestChange > (stableAfter * 2)) {
        // downAllWhenUnstable is disabled but reset for meaningful logging
        log.debug("SBR no reachability changes within {} ms, resetting stats", (stableAfter * 2).toMillis)
        resetReachabilityChangedStats()
      }
    }

    resolveInheritedLeaseIfNeeded()

    var waitingForLeaseAcquire = false
    if (isResponsible && (!strategy.isAllUnreachableDownOrExiting || strategy.hasDownableIndirectlyConnected) &&
      stableDeadline.isOverdue()) {
      strategy.decide() match {
        case decision: AcquireLeaseDecision =>
          strategy.lease match {
            case Some(lease) =>
              if (isReleasingLease) {
                log.debug(
                  "SBR waiting for in-flight lease release to complete before acting on decision [{}]",
                  decision)
              } else if (!releaseLeaseUncertain && lease.checkLease()) {
                log.info(
                  ClusterLogMarker.sbrLeaseAcquired(decision),
                  "SBR has acquired lease for decision [{}]",
                  decision)
                recordLeaseAcquiredEpoch()
                val downedNodes = actOnDecision(decision)
                updateReleaseLeaseCondition(downedNodes)
              } else {
                activeAcquireAttemptId = None
                releaseCompletedDuringActiveAcquire = false
                if (decision.acquireDelay == Duration.Zero)
                  acquireLease() // reply message is AcquireLeaseCompleted
                else {
                  log.debug("SBR delayed attempt to acquire lease for [{} ms]", decision.acquireDelay.toMillis)
                  timers.startSingleTimer(AcquireLease, AcquireLease, decision.acquireDelay)
                }
                waitingForLeaseAcquire = true
                context.become(waitingForLease(decision))
              }
            case None =>
              throw new IllegalStateException("Unexpected lease decision although lease is not configured")
          }

        case decision =>
          actOnDecision(decision)
      }
    }

    if (!waitingForLeaseAcquire) {
      releaseLeaseCondition match {
        case ReleaseLeaseCondition.WhenTimeElapsed(deadline) =>
          if (deadline.isOverdue())
            releaseLease() // reply message is ReleaseLeaseAttemptResult, which will update the releaseLeaseCondition
        case _ =>
        // no lease or first waiting for downed nodes to be removed
      }
    }
  }

  private def thisActorSystemWasQuarantined(remoteUnique: pekko.remote.UniqueAddress): Unit = {
    val remote = UniqueAddress(remoteUnique.address, remoteUnique.uid)
    if (Cluster(context.system).state.members.exists(m => m.uniqueAddress == remote)) {
      actOnDecision(DowningStrategy.DownSelfQuarantinedByRemote)
    } else {
      log.debug("Remote [{}] quarantined this system but is not part of cluster, ignoring", remote)
    }
  }

  private def acquireLease(): Unit = {
    log.debug("SBR trying to acquire lease")
    implicit val ec: ExecutionContext = internalDispatcher
    strategy.lease.foreach { l =>
      val id = nextLeaseAttemptId()
      activeAcquireAttemptId = Some(id)
      releaseCompletedDuringActiveAcquire = false
      Future
        .fromTry(Try(l.acquire()))
        .flatten
        .recover {
          case t =>
            log.error(t, "SBR acquire of lease failed")
            false
        }
        .map(AcquireLeaseCompleted(id, _))
        .pipeTo(self)
    }
  }

  private def completeAcquireForDecision(decision: AcquireLeaseDecision, holdingLease: Boolean): Unit = {
    timers.cancel(AcquireLease)
    activeAcquireAttemptId = None
    val racedWithRelease = releaseCompletedDuringActiveAcquire
    releaseCompletedDuringActiveAcquire = false
    if (holdingLease) {
      recordLeaseAcquiredEpoch()
      releaseLeaseUncertain = racedWithRelease
      log.info(ClusterLogMarker.sbrLeaseAcquired(decision), "SBR acquired lease for decision [{}]", decision)
      val downedNodes = actOnDecision(decision)
      updateReleaseLeaseCondition(downedNodes)
    } else {
      releaseLeaseUncertain = false
      failedReleaseCountInEpoch = 0
      val reverseDecision = strategy.reverseDecision(decision)
      log.info(
        ClusterLogMarker.sbrLeaseDenied(reverseDecision),
        "SBR couldn't acquire lease, reverse decision [{}] to [{}]",
        decision,
        reverseDecision)
      actOnDecision(reverseDecision)
      inheritedLeasePending = false
      waitingForInitialStateForInheritedLease = false
      releaseLeaseCondition = NoLease
    }

    unstashAll()
    context.become(receive)
  }

  def waitingForLease(decision: AcquireLeaseDecision): Receive = {
    case AcquireLease =>
      if (activeAcquireAttemptId.isEmpty)
        acquireLease() // reply message is AcquireLeaseCompleted

    case AcquireLeaseCompleted(id, holdingLease) =>
      if (activeAcquireAttemptId.contains(id)) {
        completeAcquireForDecision(decision, holdingLease)
      } else if (holdingLease) {
        log.info(
          "SBR received lease acquired completion from earlier attempt [{}] while waiting for lease; " +
          "recording inherited lease ownership",
          id)
        recordLeaseAcquiredEpoch()
        releaseLeaseUncertain = false
        inheritedLeasePending = true
      } else {
        log.debug("Ignoring stale failed acquire lease result for earlier attempt [{}]", id)
      }

    case AcquireLeaseResult(holdingLease) =>
      completeAcquireForDecision(decision, holdingLease)

    case ReleaseLeaseResult(_) =>
      inFlightReleaseLeaseId = None
      pendingReleaseIdInCurrentEpoch = None
      timers.cancel(ReleaseLeaseTimeoutKey)
    case ReleaseLeaseAttemptResult(id, epoch, released, _) =>
      if (pendingReleaseIdInCurrentEpoch.contains(id))
        pendingReleaseIdInCurrentEpoch = None
      if (inFlightReleaseLeaseId.contains(id)) {
        inFlightReleaseLeaseId = None
        timers.cancel(ReleaseLeaseTimeoutKey)
      }
      if (released && (activeAcquireAttemptId.isDefined || epoch < leaseAcquireEpoch)) {
        if (activeAcquireAttemptId.isDefined) {
          log.warning(
            "SBR received late successful completion for timed-out lease release attempt [{}] while lease " +
            "acquisition is in flight; marking cached lease state uncertain so subsequent decisions re-acquire explicitly",
            id)
          releaseCompletedDuringActiveAcquire = true
        }
        releaseLeaseUncertain = true
      }
    case ReleaseLeaseTimeout(id) =>
      if (inFlightReleaseLeaseId.contains(id)) {
        inFlightReleaseLeaseId = None
        releaseLeaseUncertain = true
      }
    case Tick => // ignore ticks while waiting
    case _    =>
      stash()
  }

  private def releaseLeaseAttemptResult(id: Long, epoch: Long, released: Boolean, failed: Boolean): Unit = {
    if (pendingReleaseIdInCurrentEpoch.contains(id))
      pendingReleaseIdInCurrentEpoch = None
    if (inFlightReleaseLeaseId.contains(id)) {
      inFlightReleaseLeaseId = None
      timers.cancel(ReleaseLeaseTimeoutKey)
    }
    if (epoch < leaseAcquireEpoch) {
      if (released) {
        log.warning(
          "SBR received late successful completion for timed-out lease release attempt [{}] after a newer lease " +
          "acquisition; marking cached lease state uncertain so subsequent decisions re-acquire explicitly",
          id)
        releaseLeaseUncertain = true
      } else {
        log.debug("Ignoring stale release lease result [{}] for attempt [{}] from earlier epoch", released, id)
      }
    } else if (released) {
      failedReleaseCountInEpoch = 0
      releaseLeaseResult(true)
    } else {
      failedReleaseCountInEpoch += 1
      releaseLeaseUncertain = true
      if (releaseLeaseCondition != NoLease) {
        val stillDefinitelyHeld = strategy.lease.exists(_.checkLease())
        if (!stillDefinitelyHeld && (!failed || failedReleaseCountInEpoch >= 2)) {
          log.warning(
            "SBR lease release attempt [{}] did not release the lease and checkLease() is false; " +
            "stopping release retries while keeping lease state uncertain",
            id)
          releaseLeaseCondition = NoLease
        }
      }
    }
  }

  private def releaseLeaseTimeout(id: Long): Unit = {
    if (inFlightReleaseLeaseId.contains(id)) {
      val timeoutMs = strategy.lease.map(releaseLeaseSafetyTimeout(_).toMillis).getOrElse(0L)
      log.warning(
        "SBR lease release attempt [{}] timed out after [{} ms]; unblocking subsequent lease decisions",
        id,
        timeoutMs)
      inFlightReleaseLeaseId = None
      releaseLeaseUncertain = true
    }
  }

  private def releaseLeaseResult(released: Boolean): Unit = {
    inFlightReleaseLeaseId = None
    pendingReleaseIdInCurrentEpoch = None
    timers.cancel(ReleaseLeaseTimeoutKey)
    releaseLeaseUncertain = !released
    releaseLeaseCondition match {
      case ReleaseLeaseCondition.WhenTimeElapsed(deadline) =>
        if (released && deadline.isOverdue()) {
          log.info(ClusterLogMarker.sbrLeaseReleased, "SBR released lease.")
          releaseLeaseCondition = NoLease // released successfully
        }
      case _ =>
      // no lease or first waiting for downed nodes to be removed
    }
  }

  /**
   * @return the nodes that were downed
   */
  def actOnDecision(decision: Decision): Set[UniqueAddress] = {
    val nodesToDown =
      try {
        strategy.nodesToDown(decision)
      } catch {
        case e: IllegalStateException =>
          log.warning(e.getMessage)
          strategy.nodesToDown(DownAll)
      }

    observeDecision(decision, nodesToDown, unreachableDataCenters)

    if (nodesToDown.nonEmpty) {
      val downMyself = nodesToDown.contains(selfUniqueAddress)
      // downing is idempotent, and we also avoid calling down on nodes with status Down
      // down selfAddress last, since it may shutdown itself if down alone
      nodesToDown.foreach(uniqueAddress => if (uniqueAddress != selfUniqueAddress) down(uniqueAddress, decision))
      if (downMyself)
        down(selfUniqueAddress, decision)

      resetReachabilityChangedStats()
      resetStableDeadline()
    } else {
      resetStableDeadline()
    }
    nodesToDown
  }

  @InternalStableApi
  def observeDecision(
      decision: Decision,
      nodesToDown: Set[UniqueAddress],
      unreachableDataCenters: Set[DataCenter]): Unit = {
    val downMyself = nodesToDown.contains(selfUniqueAddress)

    val indirectlyConnectedLogMessage =
      if (decision.isIndirectlyConnected)
        s", indirectly connected [${strategy.indirectlyConnected.mkString(", ")}]"
      else ""
    val unreachableDataCentersLogMessage =
      if (unreachableDataCenters.nonEmpty)
        s", unreachable DCs [${unreachableDataCenters.mkString(", ")}]"
      else ""

    log.warning(
      ClusterLogMarker.sbrDowning(decision),
      s"SBR took decision $decision and is downing [${nodesToDown.map(_.address).mkString(", ")}]${if (downMyself)
          " including myself"
        else ""}, " +
      s"[${strategy.unreachable.size}] unreachable of [${strategy.members.size}] members" +
      indirectlyConnectedLogMessage +
      s", all members in DC [${strategy.allMembersInDC.mkString(", ")}], full reachability status: [${strategy.reachability}]" +
      unreachableDataCentersLogMessage)
  }

  def isResponsible: Boolean = leader && selfMemberAdded

  def unreachableMember(m: Member): Unit = {
    if (m.uniqueAddress != selfUniqueAddress && m.dataCenter == selfDc) {
      log.debug("SBR unreachableMember [{}]", m)
      mutateMemberInfo(resetStable = true) { () =>
        strategy.addUnreachable(m)
        updateReachabilityChangedStats()
        resetReachabilityChangedStatsIfAllUnreachableDowned()
        if (!reachabilityChangedStats.isEmpty)
          log.debug("SBR noticed {}", reachabilityChangedStats)
      }
    }
  }

  def reachableMember(m: Member): Unit = {
    if (m.uniqueAddress != selfUniqueAddress && m.dataCenter == selfDc) {
      log.debug("SBR reachableMember [{}]", m)
      mutateMemberInfo(resetStable = true) { () =>
        strategy.addReachable(m)
        updateReachabilityChangedStats()
        resetReachabilityChangedStatsIfAllUnreachableDowned()
        if (!reachabilityChangedStats.isEmpty)
          log.debug("SBR noticed {}", reachabilityChangedStats)
      }
    }
  }

  private[sbr] def reachabilityChanged(r: Reachability): Unit = {
    val selfObserversBefore = selfObservers()
    strategy.setReachability(r)
    val selfObserversAfter = selfObservers()
    if (selfObserversBefore != selfObserversAfter) {
      log.debug(
        "SBR reachability of self changed from [{}] to [{}], resetting stable deadline",
        selfObserversBefore,
        selfObserversAfter)
      resetStableDeadline()
      updateReachabilityChangedStats()
    }
    resetReachabilityChangedStatsIfAllUnreachableDowned()
  }

  private def updateReachabilityChangedStats(): Unit = {
    val now = System.nanoTime()
    if (reachabilityChangedStats.changeCount == 0)
      reachabilityChangedStats = ReachabilityChangedStats(now, now, 1)
    else
      reachabilityChangedStats = reachabilityChangedStats.copy(
        latestChangeTimestamp = now,
        changeCount = reachabilityChangedStats.changeCount + 1)
  }

  def unreachableDataCenter(dc: DataCenter): Unit = {
    unreachableDataCenters += dc
    log.warning(
      "Data center [{}] observed as unreachable. " +
      "Note that nodes in other data center will not be downed by SBR in this data center [{}]",
      dc,
      selfDc)
  }

  def reachableDataCenter(dc: DataCenter): Unit = {
    unreachableDataCenters -= dc
    log.info("Data center [{}] observed as reachable again", dc)
  }

  def seenChanged(seenBy: Set[Address]): Unit = {
    strategy.setSeenBy(seenBy)
    resetReachabilityChangedStatsIfAllUnreachableDowned()
  }

  private def warnIfTooManyMembers(): Unit =
    strategy match {
      case s: StaticQuorum =>
        if (s.isTooManyMembers)
          log.warning(
            "The cluster size is [{}] and static-quorum.quorum-size is [{}]. You should not add " +
            "more than [{}] (static-quorum.size * 2 - 1) members to the cluster. If the exceeded cluster size " +
            "remains when a SBR decision is needed it will down all nodes.",
            s.membersWithRole.size,
            s.quorumSize,
            s.quorumSize * 2 - 1)
      case _ => // ok
    }

  def addUp(m: Member): Unit = {
    if (selfDc == m.dataCenter) {
      log.debug("SBR add Up [{}]", m)
      mutateMemberInfo(resetStable = true) { () =>
        strategy.add(m)
        if (m.uniqueAddress == selfUniqueAddress) mutateResponsibilityInfo { () =>
          selfMemberAdded = true
        }
      }
      warnIfTooManyMembers()
    }
  }

  def leaving(m: Member): Unit = {
    if (selfDc == m.dataCenter) {
      log.debug("SBR leaving [{}]", m)
      mutateMemberInfo(resetStable = false) { () =>
        strategy.add(m)
        if (m.uniqueAddress == selfUniqueAddress) mutateResponsibilityInfo { () =>
          selfMemberAdded = true
        }
      }
    }
  }

  def exited(m: Member): Unit = {
    if (selfDc == m.dataCenter) {
      log.debug("SBR exited [{}]", m)
      mutateMemberInfo(resetStable = true) { () =>
        strategy.add(m)
        resetReachabilityChangedStatsIfAllUnreachableDowned()
      }
    }
  }

  private def downed(m: Member): Unit = {
    if (selfDc == m.dataCenter) {
      log.debug("SBR downed [{}]", m)
      mutateMemberInfo(resetStable = true) { () =>
        strategy.add(m)
        resetReachabilityChangedStatsIfAllUnreachableDowned()
      }
    }
  }

  def addJoining(m: Member): Unit = {
    if (selfDc == m.dataCenter) {
      log.debug("SBR add Joining/WeaklyUp [{}]", m)
      strategy.add(m)
    }
  }

  def addWeaklyUp(m: Member): Unit = {
    if (m.uniqueAddress == selfUniqueAddress) mutateResponsibilityInfo { () =>
      selfMemberAdded = true
    }
    // treat WeaklyUp in same way as joining
    addJoining(m)
  }

  def remove(m: Member): Unit = {
    if (selfDc == m.dataCenter) {
      if (m.uniqueAddress == selfUniqueAddress)
        context.stop(self)
      else
        mutateMemberInfo(resetStable = false) { () =>
          log.debug("SBR remove [{}]", m)
          val selfObserversBefore = selfObservers()
          strategy.remove(m)
          val selfObserversAfter = selfObservers()
          if (selfObserversAfter != selfObserversBefore) {
            log.debug("SBR reachability changed on remove of [{}], resetting stable deadline", m)
            resetStableDeadline()
            updateReachabilityChangedStats()
          }

          resetReachabilityChangedStatsIfAllUnreachableDowned()

          releaseLeaseCondition = releaseLeaseCondition match {
            case ReleaseLeaseCondition.WhenMembersRemoved(downedNodes) =>
              val remainingDownedNodes = downedNodes - m.uniqueAddress
              if (remainingDownedNodes.isEmpty)
                ReleaseLeaseCondition.WhenTimeElapsed(Deadline.now + releaseLeaseAfter)
              else
                ReleaseLeaseCondition.WhenMembersRemoved(remainingDownedNodes)
            case other =>
              // no lease or not holding lease
              other
          }
        }
    }
  }

  private def releaseLease(): Unit = {
    implicit val ec: ExecutionContext = internalDispatcher
    strategy.lease.foreach { l =>
      if (!isReleasingLease && !hasPendingReleaseInCurrentEpoch && releaseLeaseCondition != NoLease) {
        val id = nextLeaseAttemptId()
        val epoch = leaseAcquireEpoch
        inFlightReleaseLeaseId = Some(id)
        pendingReleaseIdInCurrentEpoch = Some(id)
        val timeout = releaseLeaseSafetyTimeout(l)
        timers.startSingleTimer(ReleaseLeaseTimeoutKey, ReleaseLeaseTimeout(id), timeout)
        log.debug("SBR releasing lease (attempt [{}])", id)
        Future
          .fromTry(Try(l.release()))
          .flatten
          .map(released => ReleaseLeaseAttemptResult(id, epoch, released, failed = false))
          .recover {
            case t =>
              log.warning("SBR release of lease attempt [{}] failed: {}", id, t.getMessage)
              ReleaseLeaseAttemptResult(id, epoch, released = false, failed = true)
          }
          .pipeTo(self)
      }
    }
  }
}
