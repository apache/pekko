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

import scala.concurrent.duration.FiniteDuration

import org.apache.pekko
import pekko.actor._
import pekko.cluster.ClusterEvent.CurrentClusterState
import pekko.cluster.ClusterEvent.MemberEvent
import pekko.cluster.ClusterEvent.MemberJoined
import pekko.cluster.ClusterEvent.MemberRemoved
import pekko.cluster.ClusterEvent.MemberTombstonesChanged
import pekko.cluster.ClusterEvent.MemberUp
import pekko.cluster.ClusterEvent.MemberWeaklyUp
import pekko.dispatch.Dispatchers
import pekko.dispatch.sysmsg.DeathWatchNotification
import pekko.event.ActorWithLogClass
import pekko.event.Logging
import pekko.remote.FailureDetectorRegistry
import pekko.remote.RARP
import pekko.remote.RemoteSettings
import pekko.remote.RemoteWatcher

/**
 * INTERNAL API
 */
private[cluster] object ClusterRemoteWatcher {

  /**
   * Factory method for `ClusterRemoteWatcher` [[pekko.actor.Props]].
   */
  def props(failureDetector: FailureDetectorRegistry[Address], settings: RemoteSettings): Props =
    Props(
      new ClusterRemoteWatcher(
        failureDetector,
        heartbeatInterval = settings.WatchHeartBeatInterval,
        unreachableReaperInterval = settings.WatchUnreachableReaperInterval,
        heartbeatExpectedResponseAfter = settings.WatchHeartbeatExpectedResponseAfter))
      .withDispatcher(Dispatchers.InternalDispatcherId)
      .withDeploy(Deploy.local)

  private final case class DelayedQuarantine(m: Member, previousStatus: MemberStatus)
      extends NoSerializationVerificationNeeded

}

/**
 * INTERNAL API
 *
 * Specialization of [[pekko.remote.RemoteWatcher]] that keeps
 * track of cluster member nodes and is responsible for watchees on cluster nodes.
 * [[pekko.actor.AddressTerminated]] is published when node is removed from cluster.
 *
 * `RemoteWatcher` handles non-cluster nodes. `ClusterRemoteWatcher` will take
 * over responsibility from `RemoteWatcher` if a watch is added before a node is member
 * of the cluster and then later becomes cluster member.
 */
private[cluster] class ClusterRemoteWatcher(
    failureDetector: FailureDetectorRegistry[Address],
    heartbeatInterval: FiniteDuration,
    unreachableReaperInterval: FiniteDuration,
    heartbeatExpectedResponseAfter: FiniteDuration)
    extends RemoteWatcher(failureDetector, heartbeatInterval, unreachableReaperInterval, heartbeatExpectedResponseAfter)
    with Timers {

  import ClusterRemoteWatcher.DelayedQuarantine

  private val arteryEnabled = RARP(context.system).provider.remoteSettings.Artery.Enabled
  val cluster = Cluster(context.system)
  import cluster.selfAddress

  override val log = Logging(context.system, ActorWithLogClass(this, ClusterLogClass.ClusterCore))

  // allowed to watch even though address not in cluster membership, i.e. remote watch
  private val watchPathAllowList = Set("/system/sharding/")

  private var pendingDelayedQuarantine: Set[UniqueAddress] = Set.empty

  var clusterNodes: Set[Address] = Set.empty
  var memberTombstones: Set[UniqueAddress] = Set.empty
  private var clusterNodeMembers: Map[Address, Map[UniqueAddress, Member]] = Map.empty
  private var confirmedClusterNodeUids: Map[Address, Long] = Map.empty
  private var removedIncarnations: Set[UniqueAddress] = Set.empty

  override def preStart(): Unit = {
    super.preStart()
    cluster.subscribe(self, classOf[MemberEvent], classOf[MemberTombstonesChanged])
  }

  override def postStop(): Unit = {
    super.postStop()
    cluster.unsubscribe(self)
  }

  override def receive: Receive = receiveClusterEvent.orElse(super.receive)

  def receiveClusterEvent: Actor.Receive = {
    case state: CurrentClusterState =>
      val previousClusterNodes = clusterNodes
      val previousMembers = clusterNodeMembers
      memberTombstones = state.memberTombstones
      var nodes = Set.empty[Address]
      var membersByAddr = Map.empty[Address, Map[UniqueAddress, Member]]
      state.members.foreach { m =>
        if (m.address != selfAddress && !hasTombstone(m.uniqueAddress)) {
          removedIncarnations -= m.uniqueAddress
          quarantineOldIncarnation(m)
          nodes += m.address
          val existingAtAddr = membersByAddr.getOrElse(m.address, Map.empty)
          membersByAddr += (m.address -> (existingAtAddr + (m.uniqueAddress -> m)))
        }
      }
      previousMembers.valuesIterator.foreach { byUa =>
        byUa.keysIterator.foreach { prevUa =>
          val stillPresent = membersByAddr.get(prevUa.address).exists(_.contains(prevUa))
          if (!stillPresent) {
            removedIncarnations += prevUa
            if (confirmedClusterNodeUids.get(prevUa.address).contains(prevUa.longUid))
              confirmedClusterNodeUids -= prevUa.address
          }
        }
      }
      clusterNodes = nodes
      clusterNodeMembers = membersByAddr
      (previousClusterNodes -- nodes).foreach { removedAddr =>
        confirmedClusterNodeUids -= removedAddr
        if (!isClusterNode(removedAddr)) {
          if (watchingNodes(removedAddr))
            unwatchNode(removedAddr)
          publishAddressTerminated(removedAddr)
        } else {
          ensureHeartbeatConfirmation(removedAddr)
        }
      }
      clusterNodes.foreach { addr =>
        autoConfirmFromAddressUid(addr)
        ensureHeartbeatConfirmation(addr)
        takeOverResponsibility(addr)
      }
      unreachable = unreachable.diff(clusterNodes)
    case MemberJoined(m)                     => memberJoined(m)
    case MemberUp(m)                         => memberUp(m)
    case MemberWeaklyUp(m)                   => memberUp(m)
    case MemberRemoved(m, previousStatus)    => memberRemoved(m, previousStatus)
    case MemberTombstonesChanged(tombstones) =>
      memberTombstones = tombstones
      removedIncarnations = removedIncarnations.filter { ua =>
        tombstones.contains(ua) ||
        cluster.state.members.exists(_.uniqueAddress == ua) ||
        (isClusterNode(ua.address) &&
        !expectedLiveClusterUid(ua.address).exists(uid => confirmedClusterNodeUids.get(ua.address).contains(uid)))
      }
      clusterNodes.foreach { addr =>
        ensureHeartbeatConfirmation(addr)
        takeOverResponsibility(addr)
      }
    case event: MemberEvent                   => memberStatusChanged(event.member)
    case DelayedQuarantine(m, previousStatus) => delayedQuarantine(m, previousStatus)
  }

  private def memberJoined(m: Member): Unit =
    memberUp(m)

  def memberUp(m: Member): Unit =
    if (m.address != selfAddress && !isKnownRemoved(m.uniqueAddress)) {
      quarantineOldIncarnation(m)
      upsertClusterMember(m)
    }

  private def memberStatusChanged(m: Member): Unit =
    if (m.address != selfAddress && !isKnownRemoved(m.uniqueAddress)) {
      upsertClusterMember(m)
    }

  private def upsertClusterMember(m: Member): Unit = {
    clusterNodes += m.address
    val existingAtAddr = clusterNodeMembers.getOrElse(m.address, Map.empty)
    val mergedMember = existingAtAddr.get(m.uniqueAddress) match {
      case Some(existing) => Member.highestPriorityOf(existing, m)
      case None           => m
    }
    clusterNodeMembers += (m.address -> (existingAtAddr + (m.uniqueAddress -> mergedMember)))
    autoConfirmFromAddressUid(m.address)
    ensureHeartbeatConfirmation(m.address)
    takeOverResponsibility(m.address)
    unreachable -= m.address
  }

  def memberRemoved(m: Member, previousStatus: MemberStatus): Unit =
    if (m.address != selfAddress) {
      removedIncarnations += m.uniqueAddress
      val remainingTracked = clusterNodeMembers.get(m.address) match {
        case Some(byUa) => (byUa - m.uniqueAddress).filterNot { case (ua, _) => isKnownRemoved(ua) }
        case None       => Map.empty[UniqueAddress, Member]
      }
      if (remainingTracked.isEmpty)
        clusterNodeMembers -= m.address
      else
        clusterNodeMembers += (m.address -> remainingTracked)

      if (confirmedClusterNodeUids.get(m.address).contains(m.uniqueAddress.longUid))
        confirmedClusterNodeUids -= m.address

      val remainingEffective = effectiveLiveMembersAt(m.address)
      val removesCurrentIncarnation = remainingEffective.isEmpty
      if (removesCurrentIncarnation) {
        clusterNodes -= m.address
      } else {
        clusterNodes += m.address
        if (remainingTracked.isEmpty)
          clusterNodeMembers += (m.address -> remainingEffective)
      }

      if (removesCurrentIncarnation && watchingNodes(m.address))
        unwatchNode(m.address)

      if (previousStatus == MemberStatus.Down) {
        quarantine(
          m.address,
          Some(m.uniqueAddress.longUid),
          s"Cluster member removed, previous status [$previousStatus]",
          harmless = false)
      } else if (arteryEnabled) {
        if (!removesCurrentIncarnation) {
          pendingDelayedQuarantine -= m.uniqueAddress
          quarantine(
            m.address,
            Some(m.uniqueAddress.longUid),
            "Cluster member removed, new incarnation joined",
            harmless = true)
        } else {
          // Don't quarantine gracefully removed members (leaving) directly,
          // give Cluster Singleton some time to exchange TakeOver/HandOver messages.
          // If new incarnation of same host:port is seen then the quarantine of previous incarnation
          // is triggered earlier.
          pendingDelayedQuarantine += m.uniqueAddress
          import context.dispatcher
          context.system.scheduler
            .scheduleOnce(cluster.settings.QuarantineRemovedNodeAfter, self, DelayedQuarantine(m, previousStatus))
        }
      }

      if (removesCurrentIncarnation) {
        confirmedClusterNodeUids -= m.address
        publishAddressTerminated(m.address)
      } else {
        // Another incarnation is already active on m.address: do not publish AddressTerminated(m.address)
        // (which is address-only and would falsely terminate watches on the live new incarnation).
        // Instead, run confirmation heartbeating against the new incarnation so any watches on actors
        // from the removed old incarnation receive DeathWatchNotification via reWatch.
        clearStaleAddressUid(m.address)
        confirmedClusterNodeUids -= m.address
        ensureHeartbeatConfirmation(m.address)
      }
    }

  def quarantineOldIncarnation(newIncarnation: Member): Unit = {
    // If new incarnation of same host:port is seen then quarantine previous incarnation
    if (pendingDelayedQuarantine.nonEmpty)
      pendingDelayedQuarantine.find(_.address == newIncarnation.address).foreach { oldIncarnation =>
        pendingDelayedQuarantine -= oldIncarnation
        quarantine(
          oldIncarnation.address,
          Some(oldIncarnation.longUid),
          s"Cluster member removed, new incarnation joined",
          harmless = true)
      }
  }

  def delayedQuarantine(m: Member, previousStatus: MemberStatus): Unit = {
    if (pendingDelayedQuarantine(m.uniqueAddress)) {
      pendingDelayedQuarantine -= m.uniqueAddress
      quarantine(
        m.address,
        Some(m.uniqueAddress.longUid),
        s"Cluster member removed, previous status [$previousStatus]",
        harmless = true)
    }
  }

  private def isTerminatingStatus(status: MemberStatus): Boolean =
    status == MemberStatus.Leaving ||
    status == MemberStatus.Exiting ||
    status == MemberStatus.Down ||
    status == MemberStatus.Removed

  private def hasTombstone(ua: UniqueAddress): Boolean =
    memberTombstones.contains(ua) ||
    cluster.latestPublishedGossip.tombstones.contains(ua) ||
    cluster.state.memberTombstones.contains(ua)

  private def isKnownRemoved(ua: UniqueAddress): Boolean =
    hasTombstone(ua) || removedIncarnations.contains(ua)

  private def hasTombstoneForAddress(address: Address): Boolean =
    memberTombstones.exists(_.address == address) ||
    cluster.latestPublishedGossip.tombstones.keysIterator.exists(_.address == address) ||
    cluster.state.memberTombstones.exists(_.address == address)

  private def hasRemovedOrTombstoneForAddress(address: Address): Boolean =
    hasTombstoneForAddress(address) || removedIncarnations.exists(_.address == address)

  private def mergeEffectiveMember(acc: Map[UniqueAddress, Member], m: Member): Map[UniqueAddress, Member] =
    if (m.status == MemberStatus.Removed || isKnownRemoved(m.uniqueAddress)) acc
    else
      acc.get(m.uniqueAddress) match {
        case Some(existing) => acc.updated(m.uniqueAddress, Member.highestPriorityOf(existing, m))
        case None           => acc.updated(m.uniqueAddress, m)
      }

  private def effectiveLiveMembersAt(address: Address): Map[UniqueAddress, Member] =
    if (address == selfAddress) Map.empty
    else {
      var acc = Map.empty[UniqueAddress, Member]
      cluster.state.members.foreach { m =>
        if (m.address == address) acc = mergeEffectiveMember(acc, m)
      }
      cluster.latestPublishedGossip.members.foreach { m =>
        if (m.address == address) acc = mergeEffectiveMember(acc, m)
      }
      clusterNodeMembers.get(address).foreach { tracked =>
        tracked.valuesIterator.foreach { m =>
          acc = mergeEffectiveMember(acc, m)
        }
      }
      acc
    }

  private def expectedLiveClusterUid(address: Address): Option[Long] = {
    val live = effectiveLiveMembersAt(address)
    if (live.isEmpty) None
    else {
      val active = live.valuesIterator.filterNot(m => isTerminatingStatus(m.status)).toList
      if (active.size == 1) Some(active.head.uniqueAddress.longUid)
      else if (active.isEmpty && live.size == 1) Some(live.head._1.longUid)
      else None
    }
  }

  private def isClusterNode(address: Address): Boolean =
    effectiveLiveMembersAt(address).nonEmpty ||
    (clusterNodes.contains(address) && !clusterNodeMembers.contains(address))

  private def matchesHeartbeatUid(memberLongUid: Long, heartbeatUid: Long): Boolean =
    if (arteryEnabled) memberLongUid == heartbeatUid
    else memberLongUid.toInt.toLong == heartbeatUid

  private def autoConfirmFromAddressUid(address: Address): Unit =
    expectedLiveClusterUid(address).foreach { expectedUid =>
      if (addressUids.get(address).exists(hUid => matchesHeartbeatUid(expectedUid, hUid)))
        confirmedClusterNodeUids += (address -> expectedUid)
    }

  private def isOldIncarnationUid(address: Address, heartbeatUid: Long): Boolean = {
    val expectedOpt = expectedLiveClusterUid(address)
    !expectedOpt.exists(expectedUid => matchesHeartbeatUid(expectedUid, heartbeatUid)) && {
      val live = effectiveLiveMembersAt(address)
      val hasActive = live.valuesIterator.exists(m => !isTerminatingStatus(m.status))
      memberTombstones.exists(ua => ua.address == address && matchesHeartbeatUid(ua.longUid, heartbeatUid)) ||
      cluster.latestPublishedGossip.tombstones.keysIterator.exists(ua =>
        ua.address == address && matchesHeartbeatUid(ua.longUid, heartbeatUid)) ||
      cluster.state.memberTombstones.exists(ua =>
        ua.address == address && matchesHeartbeatUid(ua.longUid, heartbeatUid)) ||
      removedIncarnations.exists(ua => ua.address == address && matchesHeartbeatUid(ua.longUid, heartbeatUid)) ||
      pendingDelayedQuarantine.exists(ua =>
        ua.address == address && matchesHeartbeatUid(ua.longUid, heartbeatUid)) ||
      (hasActive && live.valuesIterator.exists(m =>
        isTerminatingStatus(m.status) && matchesHeartbeatUid(m.uniqueAddress.longUid, heartbeatUid)))
    }
  }

  private def clearStaleAddressUid(address: Address): Unit =
    expectedLiveClusterUid(address) match {
      case Some(liveUid) =>
        if (!addressUids.get(address).exists(hUid => matchesHeartbeatUid(liveUid, hUid)))
          addressUids -= address
      case None =>
        addressUids -= address
    }

  /**
   * When a new cluster incarnation joins at an address that also had a prior incarnation
   * (or while multiple incarnations coexist at that address), the local outbound association
   * may still be quarantined for the old UID so initial `Watch` system messages are dropped.
   * Keep `super.watchNode` heartbeating (which uses quarantine-piercing `ActorSelection` messages)
   * with every watchee on `address` enrolled in `watcheeByNodes` until a `HeartbeatRsp` from the
   * uniquely active new incarnation confirms its UID and triggers `reWatch`.
   */
  private def needsHeartbeatConfirmation(address: Address): Boolean = {
    val live = effectiveLiveMembersAt(address)
    live.nonEmpty &&
    (hasRemovedOrTombstoneForAddress(address) ||
    pendingDelayedQuarantine.exists(_.address == address) ||
    live.size > 1) &&
    !expectedLiveClusterUid(address).exists(uid => confirmedClusterNodeUids.get(address).contains(uid))
  }

  private def ensureHeartbeatConfirmation(address: Address): Unit =
    if (needsHeartbeatConfirmation(address)) {
      unreachable -= address
      clearStaleAddressUid(address)
      watching.keysIterator.foreach { watchee =>
        if (watchee.path.address == address)
          super.watchNode(watchee)
      }
    }

  override def addWatch(watchee: InternalActorRef, watcher: InternalActorRef): Unit = {
    val watcheeNode = watchee.path.address
    if (!isClusterNode(watcheeNode) && hasRemovedOrTombstoneForAddress(watcheeNode)) {
      // node is not currently, but was previously part of cluster, trigger death watch notification immediately
      log.debug("Death watch for [{}] triggered immediately because member was removed from cluster", watchee)
      watcher.sendSystemMessage(DeathWatchNotification(watchee, existenceConfirmed = false, addressTerminated = true))
    } else {
      super.addWatch(watchee, watcher)
    }
  }

  override def watchNode(watchee: InternalActorRef): Unit = {
    val watcheeAddress = watchee.path.address
    if (!isClusterNode(watcheeAddress)) {
      super.watchNode(watchee)
    } else if (needsHeartbeatConfirmation(watcheeAddress)) {
      ensureHeartbeatConfirmation(watcheeAddress)
      super.watchNode(watchee)
    }
  }

  override def receiveHeartbeatRsp(uid: Long): Unit = {
    val from = sender().path.address
    if (isClusterNode(from) && isOldIncarnationUid(from, uid)) {
      log.debug("Ignoring stale heartbeat rsp from old cluster incarnation [{}#{}]", from, uid)
    } else {
      if (isClusterNode(from)) unreachable -= from
      super.receiveHeartbeatRsp(uid)
      if (isClusterNode(from)) {
        expectedLiveClusterUid(from).foreach { expectedUid =>
          if (matchesHeartbeatUid(expectedUid, uid)) {
            confirmedClusterNodeUids += (from -> expectedUid)
            removedIncarnations = removedIncarnations.filter { ua =>
              ua.address != from ||
              memberTombstones.contains(ua) ||
              cluster.state.members.exists(_.uniqueAddress == ua)
            }
            takeOverResponsibility(from)
          }
        }
      }
    }
  }

  override def reapUnreachable(): Unit =
    watchingNodes.foreach { a =>
      // Cluster failure detection owns quarantine/AddressTerminated for cluster nodes;
      // RemoteWatcher heartbeats on a restarted cluster node only exist to pierce quarantine and reWatch.
      if (!isClusterNode(a) && !unreachable(a) && !failureDetector.isAvailable(a)) {
        log.warning("Detected unreachable: [{}]", a)
        quarantine(a, addressUids.get(a), "Deemed unreachable by remote failure detector", harmless = false)
        publishAddressTerminated(a)
        unreachable += a
      }
    }

  override protected def shouldWatch(watchee: InternalActorRef): Boolean =
    isClusterNode(watchee.path.address) || super.shouldWatch(watchee) || isWatchOutsideClusterAllowed(watchee)

  /**
   * Allowed to watch some paths even though address not in cluster membership, i.e. remote watch.
   * Needed for ShardCoordinator that has to watch old incarnations of region ActorRef from the
   * recovered state.
   */
  private def isWatchOutsideClusterAllowed(watchee: InternalActorRef): Boolean = {
    context.system.name == watchee.path.address.system && {
      val pathPrefix = watchee.path.elements.take(2).mkString("/", "/", "/")
      watchPathAllowList.contains(pathPrefix)
    }
  }

  /**
   * When a cluster node is added this class takes over the
   * responsibility for watchees on that node already handled
   * by super RemoteWatcher.
   */
  def takeOverResponsibility(address: Address): Unit =
    if (watchingNodes(address) && !needsHeartbeatConfirmation(address)) {
      log.debug("Cluster is taking over responsibility of node: [{}]", address)
      unwatchNode(address)
    }

}
