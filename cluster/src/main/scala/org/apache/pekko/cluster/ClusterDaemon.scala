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

import scala.annotation.nowarn
import scala.collection.immutable
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.util.Failure
import scala.util.Success
import scala.util.control.NonFatal

import org.apache.pekko
import pekko.Done
import pekko.actor.SupervisorStrategy.Stop
import pekko.actor._
import pekko.annotation.InternalApi
import pekko.cluster.ClusterEvent._
import pekko.cluster.MemberStatus._
import pekko.dispatch.{ RequiresMessageQueue, UnboundedMessageQueueSemantics }
import pekko.event.{ ActorWithLogClass, Logging }
import pekko.pattern.ask
import pekko.remote.artery.QuarantinedEvent
import pekko.remote.{ QuarantinedEvent => ClassicQuarantinedEvent, RemoteSettings }
import pekko.util.{ Timeout, Version }

import com.typesafe.config.{ Config, ConfigValueType }

/**
 * Base trait for all cluster messages. All ClusterMessage's are serializable.
 */
trait ClusterMessage extends Serializable

/**
 * INTERNAL API
 * Cluster commands sent by the USER via
 * [[pekko.cluster.Cluster]] extension
 * or JMX.
 */
@InternalApi
private[cluster] object ClusterUserAction {

  /**
   * Command to initiate join another node (represented by `address`).
   * Join will be sent to the other node.
   */
  @SerialVersionUID(1L)
  final case class JoinTo(address: Address)

  /**
   * Command to leave the cluster.
   */
  @SerialVersionUID(1L)
  final case class Leave(address: Address) extends ClusterMessage

  /**
   * Command to mark node as temporary down.
   */
  @SerialVersionUID(1L)
  final case class Down(address: Address) extends ClusterMessage

  /**
   * Command to mark all nodes as shutting down
   */
  @SerialVersionUID(1L)
  case object PrepareForShutdown extends ClusterMessage

  /**
   * The `appVersion` is defined after system startup but before joining.
   * The `appVersion` is defined via the `SetAppVersion` message.
   * Subsequent `JoinTo` will be deferred until after `SetAppVersion` has been
   * received.
   */
  case object SetAppVersionLater

  /**
   * Command to set the `appVersion` after system startup but before joining.
   */
  final case class SetAppVersion(appVersion: Version)
}

/**
 * INTERNAL API
 */
@InternalApi
private[cluster] object InternalClusterAction {

  /**
   * Command to join the cluster. Sent when a node wants to join another node (the receiver).
   *
   * @param node the node that wants to join the cluster
   */
  @SerialVersionUID(1L)
  final case class Join(node: UniqueAddress, roles: Set[String], appVersion: Version) extends ClusterMessage

  /**
   * Reply to Join
   *
   * @param from the sender node in the cluster, i.e. the node that received the Join command
   */
  @SerialVersionUID(1L)
  final case class Welcome(from: UniqueAddress, gossip: Gossip) extends ClusterMessage

  /**
   * Command to initiate the process to join the specified
   * seed nodes.
   */
  final case class JoinSeedNodes(seedNodes: immutable.IndexedSeq[Address])

  /**
   * Start message of the process to join one of the seed nodes.
   * The node sends `InitJoin` to all seed nodes, which replies
   * with `InitJoinAck`. The first reply is used others are discarded.
   * The node sends `Join` command to the seed node that replied first.
   * If a node is uninitialized it will reply to `InitJoin` with
   * `InitJoinNack`.
   */
  case object JoinSeedNode extends DeadLetterSuppression

  sealed trait ConfigCheck
  case object UncheckedConfig extends ConfigCheck
  case object IncompatibleConfig extends ConfigCheck

  /**
   * Node with version 2.5.9 or earlier is joining. The serialized
   * representation of `InitJoinAck` must be a plain `Address` for
   * such a joining node.
   */
  case object ConfigCheckUnsupportedByJoiningNode extends ConfigCheck

  final case class CompatibleConfig(clusterConfig: Config) extends ConfigCheck

  /**
   * see JoinSeedNode
   */
  @SerialVersionUID(1L)
  case class InitJoin(configOfJoiningNode: Config) extends ClusterMessage with DeadLetterSuppression

  /**
   * see JoinSeedNode
   */
  @SerialVersionUID(1L)
  final case class InitJoinAck(address: Address, configCheck: ConfigCheck)
      extends ClusterMessage
      with DeadLetterSuppression

  /**
   * see JoinSeedNode
   */
  @SerialVersionUID(1L)
  final case class InitJoinNack(address: Address) extends ClusterMessage with DeadLetterSuppression

  final case class ExitingConfirmed(node: UniqueAddress) extends ClusterMessage with DeadLetterSuppression

  /**
   * Marker interface for periodic tick messages
   */
  sealed trait Tick

  case object GossipTick extends Tick

  case object GossipSpeedupTick extends Tick

  case object ReapUnreachableTick extends Tick

  case object LeaderActionsTick extends Tick

  case object PublishStatsTick extends Tick

  final case class SendGossipTo(address: Address)

  case object GetClusterCoreRef

  /**
   * Command to [[pekko.cluster.ClusterDaemon]] to create a
   * [[pekko.cluster.OnMemberStatusChangedListener]].
   */
  final case class AddOnMemberUpListener(callback: Runnable) extends NoSerializationVerificationNeeded

  final case class AddOnMemberRemovedListener(callback: Runnable) extends NoSerializationVerificationNeeded

  sealed trait SubscriptionMessage
  final case class Subscribe(subscriber: ActorRef, initialStateMode: SubscriptionInitialStateMode, to: Set[Class[?]])
      extends SubscriptionMessage
  final case class Unsubscribe(subscriber: ActorRef, to: Option[Class[?]])
      extends SubscriptionMessage
      with DeadLetterSuppression

  /**
   * @param receiver [[pekko.cluster.ClusterEvent.CurrentClusterState]] will be sent to the `receiver`
   */
  final case class SendCurrentClusterState(receiver: ActorRef) extends SubscriptionMessage

  sealed trait PublishMessage
  final case class PublishChanges(state: MembershipState) extends PublishMessage

  // Replaces PublishChanges for the first local Exiting snapshot. The publisher completes
  // the wait-exiting task after applying the snapshot and publishing its events.
  final case class PublishChangesAndCompleteExiting(state: MembershipState, selfExiting: Promise[Done])
      extends PublishMessage
      with NoSerializationVerificationNeeded
  final case class PublishEvent(event: ClusterDomainEvent) extends PublishMessage

  // Sent by the wait-exiting task so that the membership check runs in the ClusterCoreDaemon.
  // replyTo is also completed by selfExiting.
  final case class WaitForExiting(replyTo: Promise[Done])
      extends DeadLetterSuppression
      with NoSerializationVerificationNeeded

  case object ExitingCompleted

}

/**
 * INTERNAL API.
 *
 * Supervisor managing the different Cluster daemons.
 */
@InternalApi
private[cluster] final class ClusterDaemon(joinConfigCompatChecker: JoinConfigCompatChecker)
    extends Actor
    with RequiresMessageQueue[UnboundedMessageQueueSemantics] {
  import InternalClusterAction._
  // Important - don't use Cluster(context.system) in constructor because that would
  // cause deadlock. The Cluster extension is currently being created and is waiting
  // for response from GetClusterCoreRef in its constructor.
  // Child actors are therefore created when GetClusterCoreRef is received
  var coreSupervisor: Option[ActorRef] = None

  val clusterShutdown = Promise[Done]()
  val coordShutdown = CoordinatedShutdown(context.system)
  coordShutdown.addTask(CoordinatedShutdown.PhaseClusterLeave, "leave") {
    val sys = context.system
    () =>
      if (Cluster(sys).isTerminated || Cluster(sys).selfMember.status == Down)
        Future.successful(Done)
      else {
        implicit val timeout = Timeout(coordShutdown.timeout(CoordinatedShutdown.PhaseClusterLeave))
        self.ask(CoordinatedShutdownLeave.LeaveReq).mapTo[Done]
      }
  }
  coordShutdown.addTask(CoordinatedShutdown.PhaseClusterShutdown, "wait-shutdown") { () =>
    clusterShutdown.future
  }

  override def postStop(): Unit = {
    clusterShutdown.trySuccess(Done)
    if (Cluster(context.system).settings.RunCoordinatedShutdownWhenDown) {
      // if it was stopped due to leaving CoordinatedShutdown was started earlier
      coordShutdown.run(CoordinatedShutdown.ClusterDowningReason)
    }
  }

  def createChildren(): Unit = {
    coreSupervisor = Some(
      context.actorOf(
        Props(classOf[ClusterCoreSupervisor], joinConfigCompatChecker).withDispatcher(context.props.dispatcher),
        name = "core"))
    context.actorOf(
      ClusterHeartbeatReceiver.props(() => Cluster(context.system)).withDispatcher(context.props.dispatcher),
      name = "heartbeatReceiver")
  }

  def receive = {
    case msg: GetClusterCoreRef.type =>
      if (coreSupervisor.isEmpty)
        createChildren()
      coreSupervisor.foreach(_.forward(msg))
    case AddOnMemberUpListener(code) =>
      context.actorOf(Props(classOf[OnMemberStatusChangedListener], code, Up).withDeploy(Deploy.local))
    case AddOnMemberRemovedListener(code) =>
      context.actorOf(Props(classOf[OnMemberStatusChangedListener], code, Removed).withDeploy(Deploy.local))
    case CoordinatedShutdownLeave.LeaveReq =>
      val ref = context.actorOf(CoordinatedShutdownLeave.props().withDispatcher(context.props.dispatcher))
      // forward the ask request
      ref.forward(CoordinatedShutdownLeave.LeaveReq)
  }

}

/**
 * INTERNAL API.
 *
 * ClusterCoreDaemon and ClusterDomainEventPublisher can't be restarted because the state
 * would be obsolete. Shutdown the member if any those actors crashed.
 */
@InternalApi
private[cluster] final class ClusterCoreSupervisor(joinConfigCompatChecker: JoinConfigCompatChecker)
    extends Actor
    with RequiresMessageQueue[UnboundedMessageQueueSemantics] {

  // Important - don't use Cluster(context.system) in constructor because that would
  // cause deadlock. The Cluster extension is currently being created and is waiting
  // for response from GetClusterCoreRef in its constructor.
  // Child actors are therefore created when GetClusterCoreRef is received

  var coreDaemon: Option[ActorRef] = None

  def createChildren(): Unit = {
    val publisher =
      context.actorOf(Props[ClusterDomainEventPublisher]().withDispatcher(context.props.dispatcher), name = "publisher")
    coreDaemon = Some(
      context.watch(context.actorOf(
        Props(classOf[ClusterCoreDaemon], publisher, joinConfigCompatChecker).withDispatcher(context.props.dispatcher),
        name = "daemon")))
  }

  override val supervisorStrategy =
    OneForOneStrategy() {
      case NonFatal(e) =>
        Cluster(context.system).ClusterLogger.logError(e, "crashed, [{}] - shutting down...", e.getMessage)
        self ! PoisonPill
        Stop
    }

  override def postStop(): Unit = Cluster(context.system).shutdown()

  def receive = {
    case InternalClusterAction.GetClusterCoreRef =>
      if (coreDaemon.isEmpty)
        createChildren()
      coreDaemon.foreach(sender() ! _)
  }
}

/**
 * INTERNAL API.
 */
@InternalApi
private[cluster] object ClusterCoreDaemon {
  val NumberOfGossipsBeforeShutdownWhenLeaderExits = 5
  val MaxGossipsBeforeShuttingDownMyself = 5
  val MaxTicksBeforeShuttingDownMyself = 4

  private[cluster] final case class DeferredJoinTo(address: Address, generation: Long)
}

/**
 * INTERNAL API.
 */
@InternalApi
private[cluster] class ClusterCoreDaemon(publisher: ActorRef, joinConfigCompatChecker: JoinConfigCompatChecker)
    extends Actor
    with RequiresMessageQueue[UnboundedMessageQueueSemantics] {
  import ClusterCoreDaemon._
  import InternalClusterAction._
  import MembershipState._

  val cluster = Cluster(context.system)
  import cluster.{ crossDcFailureDetector, failureDetector, scheduler, selfAddress, selfRoles }
  import cluster.ClusterLogger._
  import cluster.settings._

  val selfDc = cluster.selfDataCenter

  private val gossipLogger: cluster.ClusterLogger =
    new cluster.ClusterLogger(
      Logging.withMarker(context.system, ActorWithLogClass(this, ClusterLogClass.ClusterGossip)))

  protected def selfUniqueAddress = cluster.selfUniqueAddress

  val vclockNode = VectorClock.Node(Gossip.vclockName(selfUniqueAddress))
  val gossipTargetSelector = new GossipTargetSelector(
    GossipDifferentViewProbability,
    ReduceGossipDifferentViewProbability,
    cluster.settings.MultiDataCenter.CrossDcGossipProbability)

  // note that self is not initially member,
  // and the Gossip is not versioned for this 'Node' yet
  var membershipState = MembershipState(
    Gossip.empty,
    cluster.selfUniqueAddress,
    cluster.settings.SelfDataCenter,
    cluster.settings.MultiDataCenter.CrossDcConnections)

  var isCurrentlyLeader = false

  def latestGossip: Gossip = membershipState.latestGossip

  val statsEnabled = PublishStatsInterval.isFinite
  var gossipStats = GossipStats()

  val acceptedProtocols: Set[String] = {
    val remoteSettings: RemoteSettings = new RemoteSettings(context.system.settings.config)
    val initSet = remoteSettings.AcceptProtocolNames
    val tcpSet = initSet.map(protocol => s"$protocol.tcp") // classic remoting
    val tcpSslSet = initSet.map(protocol => s"$protocol.ssl.tcp") // classic remoting with SSL
    initSet ++ tcpSet ++ tcpSslSet
  }

  var seedNodes = SeedNodes
  var seedNodeProcess: Option[ActorRef] = None
  var seedNodeProcessCounter = 0 // for unique names
  var joinSeedNodesDeadline: Option[Deadline] = None
  var leaderActionCounter = 0
  var selfDownCounter = 0
  var preparingForShutdown = false

  private var selfLeavingBeforeJoin = false
  private var joinAbortedForShutdown = false
  private var coreShutdownInvoked = false
  private var deferredJoinGeneration = 0L
  private var inFlightJoinTargets = Set.empty[Address]
  private var inFlightJoinAppVersion: Option[Version] = None

  private def isStoppedSeedNodeProcess(ref: ActorRef): Boolean =
    ref.path.parent == self.path &&
    (ref.path.name.startsWith("firstSeedNodeProcess-") || ref.path.name.startsWith("joinSeedNodeProcess-")) &&
    !seedNodeProcess.contains(ref)

  var exitingTasksInProgress = false

  // ExitingCompleted marks gossip as seen again, but we can still be Exiting until the
  // asynchronous stop arrives. Neither later gossip nor pruning may restart the tasks.
  private var exitingTasksCompleted = false
  private def canStartExiting: Boolean = !exitingTasksInProgress && !exitingTasksCompleted

  private def isLeavingOrShuttingDown: Boolean =
    joinAbortedForShutdown || selfLeavingBeforeJoin || coreShutdownInvoked || coordShutdown.shutdownReason().isDefined

  private def syncInFlightJoinFlag(): Unit =
    cluster.setHasInFlightJoin(inFlightJoinTargets.nonEmpty && !exitingTasksCompleted && !coreShutdownInvoked)

  val selfExiting = Promise[Done]()
  val coordShutdown = CoordinatedShutdown(context.system)
  coordShutdown.addTask(CoordinatedShutdown.PhaseClusterExiting, "wait-exiting") { () =>
    if (selfExiting.isCompleted)
      Future.successful(Done)
    else {
      // This task runs outside the actor, so it must not read membershipState itself. The membership
      // check is done by the actor, in mailbox order with Welcome and other membership messages.
      // Normally released by the publisher. The phase's configured timeout and recovery still apply.
      // selfExiting is also completed in postStop, so a stopped actor doesn't strand the task.
      val waitExiting = Promise[Done]()
      waitExiting.completeWith(selfExiting.future)
      self ! WaitForExiting(waitExiting)
      waitExiting.future
    }
  }
  coordShutdown.addTask(CoordinatedShutdown.PhaseClusterExitingDone, "exiting-completed") {
    val sys = context.system
    () =>
      if (Cluster(sys).isTerminated || Cluster(sys).selfMember.status == Down)
        Future.successful(Done)
      else {
        implicit val timeout = Timeout(coordShutdown.timeout(CoordinatedShutdown.PhaseClusterExitingDone))
        self.ask(ExitingCompleted).mapTo[Done]
      }
  }
  var exitingConfirmed = Set.empty[UniqueAddress]

  var laterAppVersion: Option[Promise[Version]] = None

  /**
   * Looks up and returns the remote cluster command connection for the specific address.
   */
  private def clusterCore(address: Address): ActorSelection =
    context.actorSelection(RootActorPath(address) / "system" / "cluster" / "core" / "daemon")

  import context.dispatcher

  // start periodic gossip to random nodes in cluster
  val gossipTask =
    scheduler.scheduleWithFixedDelay(PeriodicTasksInitialDelay.max(GossipInterval), GossipInterval, self, GossipTick)

  // start periodic cluster failure detector reaping (moving nodes condemned by the failure detector to unreachable list)
  val failureDetectorReaperTask = scheduler.scheduleWithFixedDelay(
    PeriodicTasksInitialDelay.max(UnreachableNodesReaperInterval),
    UnreachableNodesReaperInterval,
    self,
    ReapUnreachableTick)

  // start periodic leader action management (only applies for the current leader)
  val leaderActionsTask = scheduler.scheduleWithFixedDelay(
    PeriodicTasksInitialDelay.max(LeaderActionsInterval),
    LeaderActionsInterval,
    self,
    LeaderActionsTick)

  // start periodic publish of current stats
  val publishStatsTask: Option[Cancellable] = PublishStatsInterval match {
    case Duration.Zero | _: Duration.Infinite => None
    case d: FiniteDuration                    =>
      Some(scheduler.scheduleWithFixedDelay(PeriodicTasksInitialDelay.max(d), d, self, PublishStatsTick))
  }

  override def preStart(): Unit = {
    subscribeQuarantinedEvent()

    cluster.downingProvider.downingActorProps match {
      case Some(props) =>
        val propsWithDispatcher =
          if (props.dispatcher == Deploy.NoDispatcherGiven) props.withDispatcher(context.props.dispatcher)
          else props

        context.actorOf(propsWithDispatcher, name = "downingProvider")
      case None =>
        logInfo(
          "No downing-provider-class configured, manual cluster downing required, see " +
          "https://pekko.apache.org/docs/pekko/current/typed/cluster.html#downing")
    }

    if (seedNodes.isEmpty) {
      if (isClusterBootstrapAvailable)
        logInfo("No seed nodes found in configuration, relying on Cluster Bootstrap for joining")
      else
        logInfo(
          "No seed-nodes configured, manual cluster join required, see " +
          "https://pekko.apache.org/docs/pekko/current/typed/cluster.html#joining")
    } else {
      self ! JoinSeedNodes(seedNodes)
    }
  }

  @nowarn("msg=deprecated")
  private def subscribeQuarantinedEvent(): Unit = {
    context.system.eventStream.subscribe(self, classOf[QuarantinedEvent])
    context.system.eventStream.subscribe(self, classOf[ClassicQuarantinedEvent])
  }

  private def isClusterBootstrapAvailable: Boolean =
    context.system.settings.config.hasPath("pekko.management.cluster.bootstrap")

  override def postStop(): Unit = {
    context.system.eventStream.unsubscribe(self)
    gossipTask.cancel()
    failureDetectorReaperTask.cancel()
    leaderActionsTask.cancel()
    publishStatsTask.foreach { _.cancel() }
    cluster.setHasInFlightJoin(false)
    // A forced stop (e.g. Down) may never publish Exiting. Don't strand the shutdown task.
    selfExiting.trySuccess(Done)
  }

  def uninitialized: Actor.Receive =
    ({
      case InitJoin(_) =>
        logInfo("Received InitJoin message from [{}], but this node is not initialized yet", sender())
        sender() ! InitJoinNack(selfAddress)
      case ClusterUserAction.JoinTo(address) =>
        if (isStoppedSeedNodeProcess(sender())) {
          logInfo("Ignoring JoinTo [{}] from stopped seed node process", address)
        } else if (isLeavingOrShuttingDown) {
          logInfo("Ignoring JoinTo [{}] because node is leaving or shutting down", address)
        } else {
          deferredJoinGeneration += 1L
          join(address)
        }
      case DeferredJoinTo(address, gen) =>
        if (gen == deferredJoinGeneration && !isLeavingOrShuttingDown)
          join(address)
        else
          logDebug("Ignoring stale deferred JoinTo [{}]", address)
      case JoinSeedNodes(newSeedNodes) =>
        if (isLeavingOrShuttingDown) {
          logInfo(
            "Ignoring JoinSeedNodes [{}] because node is leaving or shutting down",
            newSeedNodes.mkString(", "))
        } else {
          deferredJoinGeneration += 1L
          resetJoinSeedNodesDeadline()
          joinSeedNodes(newSeedNodes)
        }
      case ClusterUserAction.Leave(address) =>
        if (address == selfAddress) leaveWhileUninitialized()
        else logInfo("Ignoring leave for [{}] when not part of a cluster yet", address)
      case ClusterUserAction.SetAppVersionLater =>
        setAppVersionLater()
      case ClusterUserAction.SetAppVersion(version) =>
        setAppVersion(version)
      case msg: SubscriptionMessage =>
        publisher.forward(msg)
      case Welcome(from, gossip) =>
        welcome(from.address, from, gossip)
      case _: Tick =>
        if (!coreShutdownInvoked && joinSeedNodesDeadline.exists(_.isOverdue())) {
          if (coordShutdown.shutdownReason().isDefined)
            joinSeedNodesDeadline = None
          else
            joinSeedNodesWasUnsuccessful()
        }
    }: Actor.Receive).orElse(receiveExitingCompleted)

  def tryingToJoin(joinWith: Address, deadline: Option[Deadline]): Actor.Receive =
    ({
      case Welcome(from, gossip) =>
        welcome(joinWith, from, gossip)
      case InitJoin(_) =>
        logInfo("Received InitJoin message from [{}], but this node is not a member yet", sender())
        sender() ! InitJoinNack(selfAddress)
      case ClusterUserAction.JoinTo(address) =>
        if (isStoppedSeedNodeProcess(sender())) {
          logInfo("Ignoring JoinTo [{}] from stopped seed node process", address)
        } else if (isLeavingOrShuttingDown) {
          logInfo("Ignoring JoinTo [{}] because node is leaving or shutting down", address)
        } else {
          deferredJoinGeneration += 1L
          becomeUninitialized()
          join(address)
        }
      case DeferredJoinTo(address, gen) =>
        if (gen == deferredJoinGeneration && !isLeavingOrShuttingDown) {
          becomeUninitialized()
          join(address)
        } else {
          logDebug("Ignoring stale deferred JoinTo [{}]", address)
        }
      case JoinSeedNodes(newSeedNodes) =>
        if (isLeavingOrShuttingDown) {
          logInfo(
            "Ignoring JoinSeedNodes [{}] because node is leaving or shutting down",
            newSeedNodes.mkString(", "))
        } else {
          deferredJoinGeneration += 1L
          resetJoinSeedNodesDeadline()
          becomeUninitialized()
          joinSeedNodes(newSeedNodes)
        }
      case ClusterUserAction.Leave(address) =>
        if (address == selfAddress) leaveWhileTryingToJoin(joinWith)
        else logInfo("Ignoring leave for [{}] when not part of a cluster yet", address)
      case ClusterUserAction.SetAppVersionLater =>
        setAppVersionLater()
      case ClusterUserAction.SetAppVersion(version) =>
        setAppVersion(version)
      case msg: SubscriptionMessage => publisher.forward(msg)
      case _: Tick                  =>
        if (!coreShutdownInvoked) {
          if (joinSeedNodesDeadline.exists(_.isOverdue())) {
            if (coordShutdown.shutdownReason().isDefined)
              joinSeedNodesDeadline = None
            else
              joinSeedNodesWasUnsuccessful()
          } else if (deadline.exists(_.isOverdue())) {
            // join attempt failed, retry
            if (isLeavingOrShuttingDown) {
              // A Join was already sent; keep retrying directly so a lost Welcome from any in-flight target
              // is recovered without spawning a new seedNodeProcess while leaving or shutting down.
              val targets = if (inFlightJoinTargets.nonEmpty) inFlightJoinTargets else Set(joinWith)
              val primary = if (targets.contains(joinWith)) joinWith else targets.head
              inFlightJoinAppVersion.foreach { appVersion =>
                targets.foreach { target =>
                  if (target != primary)
                    clusterCore(target) ! Join(selfUniqueAddress, cluster.selfRoles, appVersion)
                }
              }
              join(primary)
            } else {
              becomeUninitialized()
              if (seedNodes.nonEmpty) joinSeedNodes(seedNodes)
              else join(joinWith)
            }
          }
        }
    }: Actor.Receive).orElse(receiveExitingCompleted)

  private def resetJoinSeedNodesDeadline(): Unit = {
    joinSeedNodesDeadline = ShutdownAfterUnsuccessfulJoinSeedNodes match {
      case d: FiniteDuration => Some(Deadline.now + d)
      case _                 => None // off
    }
  }

  private def setAppVersionLater(): Unit = {
    laterAppVersion match {
      case Some(_) => // already set, ignore duplicate
      case None    => laterAppVersion = Some(Promise())
    }
  }

  private def setAppVersion(version: Version): Unit = {
    laterAppVersion match {
      case Some(promise) => promise.trySuccess(version)
      case None          => laterAppVersion = Some(Promise().success(version))
    }
  }

  private def leaveWhileUninitialized(): Unit = {
    deferredJoinGeneration += 1L
    joinSeedNodesDeadline = None
    stopSeedNodeProcess()
    if (inFlightJoinTargets.nonEmpty) {
      val target = inFlightJoinTargets.head
      leaveWhileTryingToJoin(target)
      val joinDeadline = RetryUnsuccessfulJoinAfter match {
        case d: FiniteDuration => Some(Deadline.now + d)
        case _                 => None
      }
      context.become(tryingToJoin(target, joinDeadline))
    } else if (coordShutdown.shutdownReason().isDefined) {
      joinAbortedForShutdown = true
      selfLeavingBeforeJoin = true
      logInfo("Leaving before join while CoordinatedShutdown is running; aborting further join attempts")
    } else {
      logInfo(
        "Received Leave for self [{}] before joining; stopped any in-progress join attempt, " +
        "the node can still join with an explicit join",
        selfAddress)
    }
  }

  private def leaveWhileTryingToJoin(joinWith: Address): Unit = {
    deferredJoinGeneration += 1L
    joinSeedNodesDeadline = None
    stopSeedNodeProcess()
    selfLeavingBeforeJoin = true
    if (coordShutdown.shutdownReason().isDefined)
      joinAbortedForShutdown = true
    logInfo(
      "Received Leave for self [{}] while trying to join [{}]; will leave immediately upon Welcome",
      selfAddress,
      joinWith)
  }

  private def joinSeedNodesWasUnsuccessful(): Unit = {
    logWarning(
      "Joining of seed-nodes [{}] was unsuccessful after configured " +
      "shutdown-after-unsuccessful-join-seed-nodes [{}]. Running CoordinatedShutdown.",
      seedNodes.mkString(", "),
      ShutdownAfterUnsuccessfulJoinSeedNodes)
    deferredJoinGeneration += 1L
    joinSeedNodesDeadline = None
    joinAbortedForShutdown = true
    selfLeavingBeforeJoin = true
    stopSeedNodeProcess()
    // If a Join was sent, the other node may have added this node already. Keep that join in flight, so that
    // CoordinatedShutdownLeave waits for the Welcome and this node can leave instead of staying behind as Joining.
    CoordinatedShutdown(context.system).run(CoordinatedShutdown.ClusterJoinUnsuccessfulReason)
  }

  def becomeUninitialized(): Unit = {
    // make sure that join process is stopped
    stopSeedNodeProcess()
    context.become(uninitialized)
  }

  def becomeInitialized(): Unit = {
    // start heartbeatSender here, and not in constructor to make sure that
    // heartbeating doesn't start before Welcome is received
    val internalHeartbeatSenderProps = Props(new ClusterHeartbeatSender()).withDispatcher(UseDispatcher)
    context.actorOf(internalHeartbeatSenderProps, name = "heartbeatSender")

    val externalHeartbeatProps = Props(new CrossDcHeartbeatSender()).withDispatcher(UseDispatcher)
    context.actorOf(externalHeartbeatProps, name = "crossDcHeartbeatSender")

    // make sure that join process is stopped
    stopSeedNodeProcess()
    joinSeedNodesDeadline = None
    inFlightJoinTargets = Set.empty
    inFlightJoinAppVersion = None
    syncInFlightJoinFlag()
    context.become(initialized)
  }

  // Still supports classic remoting as well
  @nowarn("msg=Classic remoting is deprecated, use Artery")
  def initialized: Actor.Receive =
    ({
      case msg: GossipEnvelope         => receiveGossip(msg)
      case msg: GossipStatus           => receiveGossipStatus(msg)
      case GossipTick                  => gossipTick()
      case GossipSpeedupTick           => gossipSpeedupTick()
      case ReapUnreachableTick         => reapUnreachableMembers()
      case LeaderActionsTick           => leaderActions()
      case PublishStatsTick            => publishInternalStats()
      case InitJoin(joiningNodeConfig) =>
        logInfo("Received InitJoin message from [{}] to [{}]", sender(), selfAddress)
        initJoin(joiningNodeConfig)
      case Join(node, roles, appVersion)         => joining(node, roles, appVersion)
      case ClusterUserAction.Down(address)       => downing(address)
      case ClusterUserAction.Leave(address)      => leaving(address)
      case ClusterUserAction.PrepareForShutdown  => startPrepareForShutdown()
      case SendGossipTo(address)                 => sendGossipTo(address)
      case msg: SubscriptionMessage              => publisher.forward(msg)
      case QuarantinedEvent(ua)                  => quarantined(UniqueAddress(ua))
      case ClassicQuarantinedEvent(address, uid) => quarantined(UniqueAddress(address, uid))
      case ClusterUserAction.JoinTo(address)     =>
        logInfo("Trying to join [{}] when already part of a cluster, ignoring", address)
      case DeferredJoinTo(address, _) =>
        logDebug("Ignoring stale deferred JoinTo [{}] when already part of a cluster", address)
      case JoinSeedNodes(nodes) =>
        logInfo("Trying to join seed nodes [{}] when already part of a cluster, ignoring", nodes.mkString(", "))
      case ClusterUserAction.SetAppVersionLater =>
        logInfo("Trying to set appVersion later when already part of a cluster, ignoring")
      case ClusterUserAction.SetAppVersion(version) =>
        logInfo("Trying to set appVersion [{}] when already part of a cluster, ignoring", version)
      case ExitingConfirmed(address) => receiveExitingConfirmed(address)
    }: Actor.Receive).orElse(receiveExitingCompleted)

  def receiveExitingCompleted: Actor.Receive = {
    case WaitForExiting(replyTo) =>
      if (latestGossip.members.isEmpty)
        replyTo.trySuccess(Done) // not joined yet
    // otherwise replyTo is completed by selfExiting
    case ExitingCompleted =>
      exitingCompleted()
      sender() ! Done // reply to ask
  }

  def receive = uninitialized

  override def unhandled(message: Any): Unit = message match {
    case _: Tick             =>
    case _: GossipEnvelope   =>
    case _: GossipStatus     =>
    case _: ExitingConfirmed =>
    case other               => super.unhandled(other)
  }

  private lazy val supportsAkkaConfig: Boolean = ConfigUtil.supportsAkkaConfig(
    context.system.settings.config)

  private lazy val strictAkkaConfig: Boolean = ConfigUtil.isStrictAkkaConfig(
    context.system.settings.config)

  private lazy val akkaVersion: String = ConfigUtil.getAkkaVersion(context.system.settings.config)

  def initJoin(inputConfig: Config): Unit = {
    val selfStatus = latestGossip.member(selfUniqueAddress).status
    val normalizedOpt =
      try {
        val cfg = if (supportsAkkaConfig) {
          if (inputConfig.hasPath("pekko")) {
            if (strictAkkaConfig)
              ConfigUtil.adaptAkkaToPekkoConfig(inputConfig.withoutPath("pekko"))
            else
              inputConfig
          } else {
            ConfigUtil.adaptAkkaToPekkoConfig(inputConfig)
          }
        } else {
          inputConfig
        }
        val ver =
          if (cfg.hasPath("pekko.version") &&
            cfg.getValue("pekko.version").valueType() == ConfigValueType.STRING)
            cfg.getString("pekko.version")
          else "unknown"
        // When inputConfig is empty the joining node has version 2.5.9 or earlier.
        Some((cfg, ver, inputConfig.isEmpty))
      } catch {
        case NonFatal(ex) =>
          if (removeUnreachableWithMemberStatus.contains(selfStatus)) {
            logInfo(
              "Sending InitJoinNack message from node [{}] to [{}] (version [unknown])",
              selfAddress,
              sender())
            sender() ! InitJoinNack(selfAddress)
          } else {
            logWarning(
              "Found incompatible settings when [{}] tried to join: {}. " +
              "Self version [{}], Joining version [unknown].",
              sender().path.address,
              s"Configuration compatibility check failed with ${ex.getClass.getName}: ${ex.getMessage}",
              context.system.settings.ConfigVersion)
            sender() ! InitJoinAck(selfAddress, IncompatibleConfig)
          }
          None
      }

    normalizedOpt.foreach {
      case (joiningNodeConfig, joiningNodeVersion, configCheckUnsupportedByJoiningNode) =>
        if (removeUnreachableWithMemberStatus.contains(selfStatus)) {
          // prevents a Down and Exiting node from being used for joining
          logInfo(
            "Sending InitJoinNack message from node [{}] to [{}] (version [{}])",
            selfAddress,
            sender(),
            joiningNodeVersion)
          sender() ! InitJoinNack(selfAddress)
        } else {
          logInfo(
            "Sending InitJoinAck message from node [{}] to [{}] (version [{}])",
            selfAddress,
            sender(),
            joiningNodeVersion)
          // run config compatibility check using config provided by
          // joining node and current (full) config on cluster side

          val configCheckReply =
            try {
              val configWithoutSensitiveKeys = {
                val allowedConfigPaths =
                  JoinConfigCompatChecker.removeSensitiveKeys(context.system.settings.config, cluster.settings)
                // build a stripped down config instead where sensitive config paths are removed
                // we don't want any check to happen on those keys
                JoinConfigCompatChecker.filterWithKeys(allowedConfigPaths, context.system.settings.config)
              }

              joinConfigCompatChecker.check(joiningNodeConfig, configWithoutSensitiveKeys) match {
                case Valid =>
                  if (configCheckUnsupportedByJoiningNode)
                    ConfigCheckUnsupportedByJoiningNode
                  else {
                    val nonSensitiveKeys =
                      JoinConfigCompatChecker.removeSensitiveKeys(joiningNodeConfig, cluster.settings)
                    // Send back to joining node a subset of current configuration
                    // containing the keys initially sent by the joining node minus
                    // any sensitive keys as defined by this node configuration
                    val clusterConfig =
                      JoinConfigCompatChecker.filterWithKeys(nonSensitiveKeys, configWithoutSensitiveKeys)
                    val adjustedConfig = if (supportsAkkaConfig) {
                      ConfigUtil.addAkkaConfig(clusterConfig, akkaVersion)
                    } else clusterConfig
                    CompatibleConfig(adjustedConfig)
                  }
                case Invalid(messages) =>
                  // messages are only logged on the cluster side
                  logWarning(
                    "Found incompatible settings when [{}] tried to join: {}. " +
                    s"Self version [{}], Joining version [$joiningNodeVersion].",
                    sender().path.address,
                    messages.mkString(", "),
                    context.system.settings.ConfigVersion)
                  if (configCheckUnsupportedByJoiningNode)
                    ConfigCheckUnsupportedByJoiningNode
                  else
                    IncompatibleConfig
              }
            } catch {
              case NonFatal(ex) =>
                logWarning(
                  "Found incompatible settings when [{}] tried to join: {}. " +
                  s"Self version [{}], Joining version [$joiningNodeVersion].",
                  sender().path.address,
                  s"Configuration compatibility check failed with ${ex.getClass.getName}: ${ex.getMessage}",
                  context.system.settings.ConfigVersion)
                if (configCheckUnsupportedByJoiningNode)
                  ConfigCheckUnsupportedByJoiningNode
                else
                  IncompatibleConfig
            }

          sender() ! InitJoinAck(selfAddress, configCheckReply)
        }
    }
  }

  def joinSeedNodes(newSeedNodes: immutable.IndexedSeq[Address]): Unit = {
    if (newSeedNodes.nonEmpty) {
      stopSeedNodeProcess()

      seedNodes = newSeedNodes // keep them for retry
      seedNodeProcess = if (newSeedNodes == immutable.IndexedSeq(selfAddress)) {
        self ! DeferredJoinTo(selfAddress, deferredJoinGeneration)
        None
      } else {
        // use unique name of this actor, stopSeedNodeProcess doesn't wait for termination
        seedNodeProcessCounter += 1
        if (newSeedNodes.head == selfAddress) {
          Some(
            context.actorOf(
              Props(classOf[FirstSeedNodeProcess], newSeedNodes, joinConfigCompatChecker).withDispatcher(UseDispatcher),
              name = "firstSeedNodeProcess-" + seedNodeProcessCounter))
        } else {
          Some(
            context.actorOf(
              Props(classOf[JoinSeedNodeProcess], newSeedNodes, joinConfigCompatChecker).withDispatcher(UseDispatcher),
              name = "joinSeedNodeProcess-" + seedNodeProcessCounter))
        }
      }
    }
  }

  /**
   * Try to join this cluster node with the node specified by `address`.
   * It's only allowed to join from an empty state, i.e. when not already a member.
   * A `Join(selfUniqueAddress)` command is sent to the node to join,
   * which will reply with a `Welcome` message.
   */
  def join(address: Address): Unit = {
    if (coreShutdownInvoked)
      logDebug("Ignoring join to [{}] because cluster core is already shutting down", address)
    else if (!acceptedProtocols.contains(address.protocol))
      logWarning(
        "Trying to join member with wrong protocol, but was ignored, expected any of {} but was [{}]",
        acceptedProtocols,
        address.protocol)
    else if (address.system != selfAddress.system)
      logWarning(
        "Trying to join member with wrong ActorSystem name, but was ignored, expected [{}] but was [{}]",
        selfAddress.system,
        address.system)
    else {
      require(latestGossip.members.isEmpty, "Join can only be done from empty state")

      // to support manual join when joining to seed nodes is stuck (no seed nodes available)
      stopSeedNodeProcess()

      val appVersionOpt = laterAppVersion match {
        case None =>
          logDebug("Using appVersion [{}] from config.", cluster.settings.AppVersion)
          Some(cluster.settings.AppVersion)
        case Some(promise) =>
          promise.future.value match {
            case Some(Success(version)) =>
              logDebug("Using appVersion [{}] from completed setAppVersion Future.", version)
              Some(version)
            case Some(Failure(exc)) =>
              logError("Can't join because later appVersion was completed with failure: {}", exc)
              None
            case None =>
              logDebug(
                "appVersion from setAppVersion Future is not completed yet. Will continue the join to " +
                "[{}] when the appVersion Future has been completed.",
                address)
              import pekko.pattern.pipe
              // easiest to just try again via DeferredJoinTo when the promise has been completed
              val gen = deferredJoinGeneration
              val pipeMessage = promise.future.map(_ => DeferredJoinTo(address, gen)).recover {
                case _ => DeferredJoinTo(address, gen)
              }
              pipe(pipeMessage).to(self)
              None
          }
      }

      appVersionOpt.foreach { appVersion =>
        if (address == selfAddress) {
          becomeInitialized()
          joining(selfUniqueAddress, cluster.selfRoles, appVersion)
        } else {
          val joinDeadline = RetryUnsuccessfulJoinAfter match {
            case d: FiniteDuration => Some(Deadline.now + d)
            case _                 => None
          }
          inFlightJoinTargets += address
          inFlightJoinAppVersion = Some(appVersion)
          syncInFlightJoinFlag()
          context.become(tryingToJoin(address, joinDeadline))
          logDebug("Trying to join [{}]", address)
          clusterCore(address) ! Join(selfUniqueAddress, cluster.selfRoles, appVersion)
        }
      }
    }
  }

  def stopSeedNodeProcess(): Unit = {
    seedNodeProcess match {
      case Some(s) =>
        // manual join or leave, abort current seedNodeProcess
        context.stop(s)
        seedNodeProcess = None
      case None => // no seedNodeProcess in progress
    }
  }

  /**
   * State transition to JOINING - new node joining.
   * Received `Join` message and replies with `Welcome` message, containing
   * current gossip state, including the new joining member.
   */
  def joining(joiningNode: UniqueAddress, roles: Set[String], appVersion: Version): Unit = {
    def isSelfAppVersionDefined = laterAppVersion match {
      case None          => true
      case Some(promise) =>
        promise.future.value match {
          case None    => false
          case Some(v) => v.isSuccess
        }
    }

    if (!preparingForShutdown) {
      val selfStatus = latestGossip.member(selfUniqueAddress).status
      if (!acceptedProtocols.contains(joiningNode.address.protocol))
        logWarning(
          "Member with wrong protocol tried to join, but was ignored, expected any of {} but was [{}]",
          acceptedProtocols,
          joiningNode.address.protocol)
      else if (joiningNode.address.system != selfAddress.system)
        logWarning(
          "Member with wrong ActorSystem name tried to join, but was ignored, expected [{}] but was [{}]",
          selfAddress.system,
          joiningNode.address.system)
      else if (removeUnreachableWithMemberStatus.contains(selfStatus))
        logInfo(
          "Trying to join [{}] to [{}] member, ignoring. Use a member that is Up instead.",
          joiningNode,
          selfStatus)
      else if (laterAppVersion.nonEmpty && !isSelfAppVersionDefined)
        logInfo(
          "Trying to join [{}] but [{}] has not defined appVersion yet, ignoring. Try again later.",
          joiningNode,
          selfAddress)
      else {
        val localMembers = latestGossip.members

        // check by address without uid to make sure that node with same host:port is not allowed
        // to join until previous node with that host:port has been removed from the cluster
        localMembers.find(_.address == joiningNode.address) match {
          case Some(m) if m.uniqueAddress == joiningNode =>
            // node retried join attempt, probably due to lost Welcome message
            logInfo("Existing member [{}] is joining again.", m)
            if (joiningNode != selfUniqueAddress)
              sender() ! Welcome(selfUniqueAddress, latestGossip)
          case Some(m) =>
            // node restarted, same host:port as existing member, but with different uid
            // safe to down and later remove existing member
            // new node will retry join
            logInfo(
              "New incarnation of existing member [{}] is trying to join. " +
              "Existing will be removed from the cluster and then new member will be allowed to join.",
              m)
            if (m.status != Down) {
              // we can confirm it as terminated/unreachable immediately
              val newReachability = latestGossip.overview.reachability.terminated(selfUniqueAddress, m.uniqueAddress)
              val newOverview = latestGossip.overview.copy(reachability = newReachability)
              val newGossip = latestGossip.copy(overview = newOverview)
              updateLatestGossip(newGossip)

              downing(m.address)
            }
          case None =>
            // remove the node from the failure detector
            failureDetector.remove(joiningNode.address)
            crossDcFailureDetector.remove(joiningNode.address)

            // add joining node as Joining
            // add self in case someone else joins before self has joined (Set discards duplicates)
            val selfAppVersion = laterAppVersion match {
              case None          => cluster.settings.AppVersion
              case Some(promise) =>
                // promise is known to be completed, checked above
                promise.future.value.get.get
            }
            val newMembers = localMembers + Member(joiningNode, roles, appVersion) + Member(
              selfUniqueAddress,
              cluster.selfRoles,
              selfAppVersion)
            val newGossip = latestGossip.copy(members = newMembers)

            updateLatestGossip(newGossip)

            if (joiningNode == selfUniqueAddress) {
              logInfo(
                ClusterLogMarker.memberChanged(joiningNode, MemberStatus.Joining),
                "Node [{}] is JOINING itself (with roles [{}], version [{}]) and forming new cluster",
                joiningNode.address,
                roles.mkString(", "),
                appVersion)
              if (localMembers.isEmpty)
                leaderActions() // important for deterministic oldest when bootstrapping
            } else {
              logInfo(
                ClusterLogMarker.memberChanged(joiningNode, MemberStatus.Joining),
                "Node [{}] is JOINING, roles [{}], version [{}]",
                joiningNode.address,
                roles.mkString(", "),
                appVersion)
              sender() ! Welcome(selfUniqueAddress, latestGossip)
            }

            publishMembershipState()
        }
      }
    } else {
      logInfo("Ignoring join request from [{}] as preparing for shutdown", joiningNode)
    }
  }

  /**
   * Accept reply from Join request.
   */
  def welcome(joinWith: Address, from: UniqueAddress, gossip: Gossip): Unit = {
    require(latestGossip.members.isEmpty, "Join can only be done from empty state")
    if (coreShutdownInvoked)
      logDebug("Ignoring welcome from [{}] because cluster core is already shutting down", from.address)
    else if (joinWith != from.address && !(isLeavingOrShuttingDown && inFlightJoinTargets.contains(from.address)))
      logInfo("Ignoring welcome from [{}] when trying to join with [{}]", from.address, joinWith)
    else {
      membershipState = membershipState.copy(latestGossip = gossip).seen()
      logInfo("Welcome from [{}]", from.address)
      assertLatestGossip()
      publishMembershipState()
      detectPrepareForShutdown()
      becomeInitialized()
      if (selfLeavingBeforeJoin)
        leaving(selfAddress)
      if (from != selfUniqueAddress)
        gossipTo(from, sender())
    }
  }

  private def isSelfTerminatingInGossip: Boolean =
    latestGossip.hasMember(selfUniqueAddress) &&
    removeUnreachableWithMemberStatus(latestGossip.member(selfUniqueAddress).status)

  private def detectPrepareForShutdown(): Unit = {
    val selfTerminating = isSelfTerminatingInGossip
    if (!preparingForShutdown) {
      if (latestGossip.members.exists(m => MembershipState.prepareForShutdownStates(m.status))) {
        logDebug("Detected full cluster shutdown")
        if (selfTerminating) preparingForShutdown = true
        else startPrepareForShutdown()
      }
    } else if (!selfTerminating &&
      latestGossip.members.exists(m => MembershipState.allowedToPrepareToShutdown(m.status))) {
      startPrepareForShutdown()
    }
  }

  def startPrepareForShutdown(): Unit = {
    preparingForShutdown = true
    val changedMembers = latestGossip.members.collect {
      case m if MembershipState.allowedToPrepareToShutdown(m.status) =>
        m.copy(status = PreparingForShutdown)
    }
    if (changedMembers.nonEmpty) {
      val newGossip = latestGossip.update(changedMembers)
      updateLatestGossip(newGossip)
      changedMembers.foreach { member =>
        logInfo(
          ClusterLogMarker.memberChanged(member.uniqueAddress, MemberStatus.PreparingForShutdown),
          "Preparing for shutdown [{}] as [{}]",
          member.address,
          PreparingForShutdown)
      }
      publishMembershipState()
      gossip()
    }
  }

  /**
   * State transition to LEAVING.
   * The node will eventually be removed by the leader, after hand-off in EXITING, and only after
   * removal a new node with same address can join the cluster through the normal joining procedure.
   */
  def leaving(address: Address): Unit = {
    // only try to update if the node is available (in the member ring)
    latestGossip.members.find(_.address == address).foreach { existingMember =>
      if (existingMember.status == Joining || existingMember.status == WeaklyUp ||
        existingMember
          .status == Up || existingMember.status == PreparingForShutdown || existingMember.status == ReadyForShutdown) {
        // mark node as LEAVING
        val newMembers = latestGossip.members - existingMember + existingMember.copy(status = Leaving)
        val newGossip = latestGossip.copy(members = newMembers)

        updateLatestGossip(newGossip)

        logInfo(
          ClusterLogMarker.memberChanged(existingMember.uniqueAddress, MemberStatus.Leaving),
          "Marked address [{}] as [{}]",
          address,
          Leaving)
        publishMembershipState()
        // immediate gossip to speed up the leaving process
        gossip()
      }
    }
  }

  def exitingCompleted() = {
    logInfo("Exiting completed")
    // ExitingCompleted sent via CoordinatedShutdown to continue the leaving process.
    exitingTasksInProgress = false
    exitingTasksCompleted = true
    syncInFlightJoinFlag()
    // status Removed also before joining
    if (membershipState.selfMember.status != MemberStatus.Removed) {
      // mark as seen
      membershipState = membershipState.seen()
      assertLatestGossip()
      publishMembershipState()

      // Let others know (best effort) before shutdown. Otherwise they will not see
      // convergence of the Exiting state until they have detected this node as
      // unreachable and the required downing has finished. They will still need to detect
      // unreachable, but Exiting unreachable will be removed without downing, i.e.
      // normally the leaving of a leader will be graceful without the need
      // for downing. However, if those final gossip messages never arrive it is
      // alright to require the downing, because that is probably caused by a
      // network failure anyway.
      gossipRandomN(NumberOfGossipsBeforeShutdownWhenLeaderExits)

      // send ExitingConfirmed to two potential leaders
      val membersExceptSelf = latestGossip.members.filter(_.uniqueAddress != selfUniqueAddress)

      membershipState.leaderOf(membersExceptSelf) match {
        case Some(node1) =>
          clusterCore(node1.address) ! ExitingConfirmed(selfUniqueAddress)
          membershipState.leaderOf(membersExceptSelf.filterNot(_.uniqueAddress == node1)) match {
            case Some(node2) =>
              clusterCore(node2.address) ! ExitingConfirmed(selfUniqueAddress)
            case None => // no more potential leader
          }
        case None => // no leader
      }
    }

    shutdown()
  }

  def receiveExitingConfirmed(node: UniqueAddress): Unit = {
    logInfo("Exiting confirmed [{}]", node.address)
    exitingConfirmed += node
  }

  def cleanupExitingConfirmed(): Unit = {
    // in case the actual removal was performed by another leader node we
    if (exitingConfirmed.nonEmpty)
      exitingConfirmed = exitingConfirmed.filter(n => latestGossip.members.exists(_.uniqueAddress == n))
  }

  /**
   * This method is called when a member sees itself as Exiting or Down.
   */
  def shutdown(): Unit = {
    coreShutdownInvoked = true
    inFlightJoinTargets = Set.empty
    inFlightJoinAppVersion = None
    syncInFlightJoinFlag()
    stopSeedNodeProcess()
    cluster.shutdown()
  }

  /**
   * State transition to DOWN.
   * Its status is set to DOWN. The node is also removed from the `seen` table.
   *
   * The node will eventually be removed by the leader, and only after removal a new node with same address can
   * join the cluster through the normal joining procedure.
   */
  def downing(address: Address): Unit = {
    val localGossip = latestGossip
    val localMembers = localGossip.members
    val localReachability = membershipState.dcReachability

    // check if the node to DOWN is in the `members` set
    localMembers.find(_.address == address) match {
      case Some(m) if m.status != Down =>
        if (localReachability.isReachable(m.uniqueAddress))
          logInfo(
            ClusterLogMarker.memberChanged(m.uniqueAddress, MemberStatus.Down),
            "Marking node [{}] as [{}]",
            m.address,
            Down)
        else
          logInfo(
            ClusterLogMarker.memberChanged(m.uniqueAddress, MemberStatus.Down),
            "Marking unreachable node [{}] as [{}]",
            m.address,
            Down)

        val newGossip = localGossip.markAsDown(m)
        updateLatestGossip(newGossip)
        publishMembershipState()
        if (address == cluster.selfAddress) {
          // spread the word quickly, without waiting for next gossip tick
          gossipRandomN(MaxGossipsBeforeShuttingDownMyself)
        } else {
          // try to gossip immediately to downed node, as a STONITH signal
          gossipTo(m.uniqueAddress)
        }
      case Some(_) => // already down
      case None    =>
        logInfo("Ignoring down of unknown node [{}]", address)
    }

  }

  def quarantined(node: UniqueAddress): Unit = {
    val localGossip = latestGossip
    if (localGossip.hasMember(node)) {
      val newReachability = latestGossip.overview.reachability.terminated(selfUniqueAddress, node)
      val newOverview = localGossip.overview.copy(reachability = newReachability)
      val newGossip = localGossip.copy(overview = newOverview)
      updateLatestGossip(newGossip)
      logWarning(
        ClusterLogMarker.unreachable(node.address),
        "Marking node as TERMINATED [{}], due to quarantine. Node roles [{}]. " +
        "It must still be marked as down before it's removed.",
        node.address,
        selfRoles.mkString(","))
      publishMembershipState()
    }
  }

  def receiveGossipStatus(status: GossipStatus): Unit = {
    val from = status.from
    if (!latestGossip.hasMember(from))
      gossipLogger.logInfo("Ignoring received gossip status from unknown [{}]", from)
    else if (!latestGossip.isReachable(selfUniqueAddress, from))
      gossipLogger.logInfo("Ignoring received gossip status from unreachable [{}] ", from)
    else {
      val localSeenDigest = latestGossip.seenDigest
      val seenSame =
        if (status.seenDigest.isEmpty || localSeenDigest.isEmpty) true
        else java.util.Arrays.equals(status.seenDigest, localSeenDigest)
      if (!seenSame) {
        gossipTo(from, sender())
      } else {
        status.version.compareTo(latestGossip.version) match {
          case VectorClock.Same  => // same version
          case VectorClock.After =>
            gossipStatusTo(from, sender()) // remote is newer
          case _ =>
            gossipTo(from, sender()) // conflicting or local is newer
        }
      }
    }
  }

  /**
   * The types of gossip actions that receive gossip has performed.
   */
  sealed trait ReceiveGossipType
  case object Ignored extends ReceiveGossipType
  case object Older extends ReceiveGossipType
  case object Newer extends ReceiveGossipType
  case object Same extends ReceiveGossipType
  case object Merge extends ReceiveGossipType

  /**
   * Receive new gossip.
   */
  def receiveGossip(envelope: GossipEnvelope): ReceiveGossipType = {
    val from = envelope.from
    val remoteGossip =
      try {
        envelope.gossip
      } catch {
        case NonFatal(t) =>
          gossipLogger.logWarning("Invalid Gossip. This should only happen during a rolling upgrade. {}", t.getMessage)
          Gossip.empty

      }
    val localGossip = latestGossip

    if (remoteGossip eq Gossip.empty) {
      gossipLogger.logDebug("Ignoring received gossip from [{}] to protect against overload", from)
      Ignored
    } else if (envelope.to != selfUniqueAddress) {
      gossipLogger.logInfo(
        "Ignoring received gossip intended for someone else, from [{}] to [{}]",
        from.address,
        envelope.to)
      Ignored
    } else if (!localGossip.hasMember(from)) {
      gossipLogger.logInfo("Ignoring received gossip from unknown [{}]", from)
      Ignored
    } else if (!localGossip.isReachable(selfUniqueAddress, from)) {
      gossipLogger.logInfo("Ignoring received gossip from unreachable [{}] ", from)
      Ignored
    } else if (remoteGossip.members.forall(_.uniqueAddress != selfUniqueAddress)) {
      gossipLogger.logInfo("Ignoring received gossip that does not contain myself, from [{}]", from)
      Ignored
    } else {
      val comparison = remoteGossip.version.compareTo(localGossip.version)

      val (winningGossip, talkback, gossipType) = comparison match {
        case VectorClock.Same if sameGossipState(remoteGossip, localGossip) =>
          // same version and same payload
          val talkback = !exitingTasksInProgress && !remoteGossip.seenByNode(selfUniqueAddress)
          (remoteGossip.mergeSeen(localGossip), talkback, Same)
        case VectorClock.Before =>
          // local is newer
          (localGossip, true, Older)
        case VectorClock.After =>
          // remote is newer
          val talkback = !exitingTasksInProgress && !remoteGossip.seenByNode(selfUniqueAddress)
          (remoteGossip, talkback, Newer)
        case _ =>
          // conflicting versions (or equal VectorClock carrying divergent state after pruning / mixed-version merge)
          (mergeConflictingGossips(remoteGossip, localGossip), true, Merge)
      }

      // Don't mark gossip state as seen while exiting is in progress, e.g.
      // shutting down singleton actors. This delays removal of the member until
      // the exiting tasks have been completed.
      membershipState = membershipState.copy(
        latestGossip =
          if (exitingTasksInProgress) winningGossip
          else winningGossip.seen(selfUniqueAddress))
      assertLatestGossip()

      // for all new nodes we remove them from the failure detector
      latestGossip.members.foreach { node =>
        if (!localGossip.members(node)) {
          failureDetector.remove(node.address)
          crossDcFailureDetector.remove(node.address)
        }
      }

      gossipLogger.logDebug("Receiving gossip from [{}]", from)

      if (comparison == VectorClock.Concurrent && cluster.settings.Debug.VerboseGossipLogging) {
        gossipLogger.logDebug(
          """Couldn't establish a causal relationship between "remote" gossip and "local" gossip - Remote[{}] - Local[{}] - merged them into [{}]""",
          remoteGossip,
          localGossip,
          winningGossip)
      }

      if (statsEnabled) {
        gossipStats = gossipType match {
          case Merge   => gossipStats.incrementMergeCount()
          case Same    => gossipStats.incrementSameCount()
          case Newer   => gossipStats.incrementNewerCount()
          case Older   => gossipStats.incrementOlderCount()
          case Ignored => gossipStats // included in receivedGossipCount
        }
      }

      val selfStatus = latestGossip.member(selfUniqueAddress).status
      val startingExiting = selfStatus == Exiting && canStartExiting
      publishMembershipState(completeSelfExiting = startingExiting)

      if (startingExiting) {
        // This gossip has already been installed. Don't mark subsequent gossip as seen
        // while CoordinatedShutdown runs the exiting tasks.
        exitingTasksInProgress = true
        if (coordShutdown.shutdownReason().isEmpty)
          logInfo("Exiting, starting coordinated shutdown")
        coordShutdown.run(CoordinatedShutdown.ClusterLeavingReason)
      }

      detectPrepareForShutdown()

      if (selfStatus == Down && localGossip.member(selfUniqueAddress).status != Down) {
        logWarning("Received gossip where this member has been downed, from [{}]", from.address)
        shutdownSelfWhenDown()
      }

      if (talkback) {
        // send back gossip to sender() when sender() had different view, i.e. merge, or sender() had
        // older or sender() had newer
        gossipTo(from, sender())
      }
      gossipType
    }
  }

  private def mergeConflictingGossips(remoteGossip: Gossip, localGossip: Gossip): Gossip = {
    // We can see that a removal was done when it is not in one of the gossips and has status
    // Down or Exiting in the other gossip.
    // Perform the same pruning (clear of VectorClock) as the leader did when removing a member.
    // Removal of member itself is handled in merge (pickHighestPriority)
    val prunedLocalGossip = localGossip.members.foldLeft(localGossip) { (g, m) =>
      if (removeUnreachableWithMemberStatus(m.status) && !remoteGossip.members.contains(m)) {
        gossipLogger.logDebug("Pruned conflicting local gossip: {}", m)
        g.prune(VectorClock.Node(Gossip.vclockName(m.uniqueAddress)))
      } else
        g
    }
    val prunedRemoteGossip = remoteGossip.members.foldLeft(remoteGossip) { (g, m) =>
      if (removeUnreachableWithMemberStatus(m.status) && !localGossip.members.contains(m)) {
        gossipLogger.logDebug("Pruned conflicting remote gossip: {}", m)
        g.prune(VectorClock.Node(Gossip.vclockName(m.uniqueAddress)))
      } else
        g
    }

    // Only bump self's vclockNode when VectorClock pruning collapses merged.version to Same/Before
    // either input while its payload differs (including equal-version divergent inputs). Ordinary
    // concurrent merges with a removal do not bump self, preserving deterministic merged versions
    // across peers and avoiding extra convergence rounds.
    val merged = prunedRemoteGossip.merge(prunedLocalGossip)
    if (isVClockPruningCollision(merged, remoteGossip) || isVClockPruningCollision(merged, localGossip))
      merged :+ vclockNode
    else
      merged
  }

  private def isVClockPruningCollision(merged: Gossip, input: Gossip): Boolean = {
    val cmp = merged.version.compareTo(input.version)
    (cmp == VectorClock.Same || cmp == VectorClock.Before) && !sameGossipState(merged, input)
  }

  private def sameGossipState(a: Gossip, b: Gossip): Boolean =
    sameMembers(a.members, b.members) &&
    a.tombstones == b.tombstones &&
    a.overview.reachability == b.overview.reachability

  private def sameMembers(a: immutable.SortedSet[Member], b: immutable.SortedSet[Member]): Boolean = {
    if (a.size != b.size) false
    else {
      val itA = a.iterator
      val itB = b.iterator
      var equal = true
      while (equal && itA.hasNext) {
        val m1 = itA.next()
        val m2 = itB.next()
        equal = m1.uniqueAddress == m2.uniqueAddress &&
          m1.status == m2.status &&
          m1.upNumber == m2.upNumber &&
          m1.roles == m2.roles &&
          m1.appVersion == m2.appVersion
      }
      equal
    }
  }

  def gossipTick(): Unit = {
    gossip()
    if (isGossipSpeedupNeeded) {
      scheduler.scheduleOnce(GossipInterval / 3, self, GossipSpeedupTick)
      scheduler.scheduleOnce(GossipInterval * 2 / 3, self, GossipSpeedupTick)
    }
  }

  def gossipSpeedupTick(): Unit =
    if (isGossipSpeedupNeeded) gossip()

  def isGossipSpeedupNeeded: Boolean =
    membershipState.isGossipSpeedupNeeded

  /**
   * Sends full gossip to `n` other random members.
   */
  def gossipRandomN(n: Int): Unit = {
    if (!isSingletonCluster && n > 0) {
      gossipTargetSelector.randomNodesForFullGossip(membershipState, n).foreach(gossipTo)
    }
  }

  /**
   * Initiates a new round of gossip.
   */
  def gossip(): Unit =
    if (!isSingletonCluster) {
      gossipTargetSelector.gossipTarget(membershipState) match {
        case Some(peer) =>
          if (!membershipState.isInSameDc(peer) || latestGossip.seenByNode(peer))
            // avoid transferring the full state if possible
            gossipStatusTo(peer)
          else
            gossipTo(peer)
        case None => // nothing to see here
          if (cluster.settings.Debug.VerboseGossipLogging)
            gossipLogger.logDebug("will not gossip this round")

      }
    }

  /**
   * Runs periodic leader actions, such as member status transitions, assigning partitions etc.
   */
  def leaderActions(): Unit = {
    if (membershipState.isLeader(selfUniqueAddress)) {
      // only run the leader actions if we are the LEADER of the data center
      if (!isCurrentlyLeader) {
        logInfo("is the new leader among reachable nodes (more leaders may exist)")
        isCurrentlyLeader = true
      }
      val firstNotice = 20
      val periodicNotice = 60
      if (membershipState.convergence(exitingConfirmed)) {
        if (leaderActionCounter >= firstNotice)
          logInfo(ClusterLogMarker.leaderRestored, "Leader can perform its duties again")
        leaderActionCounter = 0
        leaderActionsOnConvergence()
      } else {
        leaderActionCounter += 1
        import cluster.settings.{ AllowWeaklyUpMembers, LeaderActionsInterval, WeaklyUpAfter }
        if (AllowWeaklyUpMembers && LeaderActionsInterval * leaderActionCounter >= WeaklyUpAfter &&
          !preparingForShutdown)
          moveJoiningToWeaklyUp()

        if (leaderActionCounter == firstNotice || leaderActionCounter % periodicNotice == 0)
          logInfo(
            ClusterLogMarker.leaderIncapacitated,
            "Leader can currently not perform its duties, reachability status: [{}], member status: [{}]",
            membershipState.dcReachabilityExcludingDownedObservers,
            latestGossip.members
              .collect {
                case m if m.dataCenter == selfDc =>
                  s"${m.address} ${m.status} seen=${latestGossip.seenByNode(m.uniqueAddress)}"
              }
              .mkString(", "))
      }
    } else if (isCurrentlyLeader) {
      logInfo("is no longer leader")
      isCurrentlyLeader = false
    }
    cleanupExitingConfirmed()
    checkForPrepareForShutdown()
    shutdownSelfWhenDown()
  }

  def checkForPrepareForShutdown(): Unit = {
    val selfTerminating = isSelfTerminatingInGossip
    if (!preparingForShutdown &&
      latestGossip.members.exists(m => MembershipState.prepareForShutdownStates(m.status))) {
      logDebug("Detected full cluster shutdown")
      if (selfTerminating) preparingForShutdown = true
      else self ! ClusterUserAction.PrepareForShutdown
    } else if (preparingForShutdown && !selfTerminating &&
      latestGossip.members.exists(m => MembershipState.allowedToPrepareToShutdown(m.status))) {
      logDebug("Detected full cluster shutdown")
      self ! ClusterUserAction.PrepareForShutdown
    }
  }

  def shutdownSelfWhenDown(): Unit = {
    if (latestGossip.member(selfUniqueAddress).status == Down) {
      // When all reachable have seen the state this member will shutdown itself when it has
      // status Down. The down commands should spread before we shutdown.
      val unreachable = membershipState.dcReachability.allUnreachableOrTerminated
      val downed = membershipState.dcMembers.collect { case m if m.status == Down => m.uniqueAddress }
      if (selfDownCounter >= MaxTicksBeforeShuttingDownMyself || downed.forall(node =>
          unreachable(node) || latestGossip.seenByNode(node))) {
        // the reason for not shutting down immediately is to give the gossip a chance to spread
        // the downing information to other downed nodes, so that they can shutdown themselves
        logInfo("Node has been marked as DOWN. Shutting down myself")
        // not crucial to send gossip, but may speedup removal since fallback to failure detection is not needed
        // if other downed know that this node has seen the version
        gossipRandomN(MaxGossipsBeforeShuttingDownMyself)
        shutdown()
      } else {
        selfDownCounter += 1
      }
    }
  }

  def isMinNrOfMembersFulfilled: Boolean = {
    latestGossip.members.size >= MinNrOfMembers && MinNrOfMembersOfRole.forall {
      case (role, threshold) => latestGossip.members.count(_.hasRole(role)) >= threshold
    }
  }

  /**
   * Leader actions are as follows:
   * 1. Move JOINING     => UP                   -- When a node joins the cluster
   * 2. Move LEAVING     => EXITING              --
   * 3. Non-exiting remain                       --
   * 4. Move unreachable EXITING => REMOVED      -- When all nodes have seen the EXITING node as unreachable (convergence) -
   *                                                remove the node from the node ring and seen table
   * 5. Move unreachable DOWN/EXITING => REMOVED -- When all nodes have seen that the node is DOWN/EXITING (convergence) -
   *                                                remove the node from the node ring and seen table
   * 7. Updating the vclock version for the changes
   * 8. Updating the `seen` table
   * 9. Update the state with the new gossip
   */
  def leaderActionsOnConvergence(): Unit = {

    val removedUnreachable = for {
      node <- membershipState.dcReachability.allUnreachableOrTerminated
      m = latestGossip.member(node)
      if m.dataCenter == selfDc && removeUnreachableWithMemberStatus(m.status)
    } yield m

    val removedExitingConfirmed = exitingConfirmed.filter { n =>
      val member = latestGossip.member(n)
      member.dataCenter == selfDc && member.status == Exiting
    }

    val removedOtherDc =
      if (latestGossip.isMultiDc) {
        latestGossip.members.filter { m =>
          m.dataCenter != selfDc && removeUnreachableWithMemberStatus(m.status)
        }
      } else
        Set.empty[Member]

    val changedMembers = {
      val enoughMembers: Boolean = isMinNrOfMembersFulfilled
      def isJoiningToUp(m: Member): Boolean = (m.status == Joining || m.status == WeaklyUp) && enoughMembers

      latestGossip.members.collect {
        var upNumber = 0

        {
          case m if m.dataCenter == selfDc && isJoiningToUp(m) && !preparingForShutdown =>
            // Move JOINING => UP (once all nodes have seen that this node is JOINING, i.e. we have a convergence)
            // and minimum number of nodes have joined the cluster
            // don't move members to up when preparing for shutdown
            if (upNumber == 0) {
              // It is alright to use same upNumber as already used by a removed member, since the upNumber
              // is only used for comparing age of current cluster members (Member.isOlderThan)
              val youngest = membershipState.youngestMember
              upNumber = 1 + (if (youngest.upNumber == Int.MaxValue) 0 else youngest.upNumber)
            } else {
              upNumber += 1
            }
            m.copyUp(upNumber)

          case m if m.dataCenter == selfDc && m.status == Leaving =>
            // Move LEAVING => EXITING (once we have a convergence on LEAVING)
            m.copy(status = Exiting)

          case m if m.dataCenter == selfDc & m.status == PreparingForShutdown =>
            // Move PreparingForShutdown => ReadyForShutdown (once we have a convergence on PreparingForShutdown)
            m.copy(status = ReadyForShutdown)
        }
      }
    }

    val updatedGossip: Gossip =
      if (removedUnreachable.nonEmpty || removedExitingConfirmed.nonEmpty || changedMembers.nonEmpty ||
        removedOtherDc.nonEmpty) {

        // replace changed members
        val removed = removedUnreachable
          .map(_.uniqueAddress)
          .union(removedExitingConfirmed)
          .union(removedOtherDc.map(_.uniqueAddress))
        val newGossip =
          latestGossip.update(changedMembers).removeAll(removed, System.currentTimeMillis())

        exitingConfirmed = exitingConfirmed.filterNot(removedExitingConfirmed)

        changedMembers.foreach { m =>
          logInfo(
            ClusterLogMarker.memberChanged(m.uniqueAddress, m.status),
            "Leader is moving node [{}] to [{}]",
            m.address,
            m.status)
        }
        removedUnreachable.foreach { m =>
          val status = if (m.status == Exiting) "exiting" else "unreachable"
          logInfo(
            ClusterLogMarker.memberChanged(m.uniqueAddress, MemberStatus.Removed),
            "Leader is removing {} node [{}]",
            status,
            m.address)
        }
        removedExitingConfirmed.foreach { n =>
          logInfo(
            ClusterLogMarker.memberChanged(n, MemberStatus.Removed),
            "Leader is removing confirmed Exiting node [{}]",
            n.address)
        }
        removedOtherDc.foreach { m =>
          logInfo(
            ClusterLogMarker.memberChanged(m.uniqueAddress, MemberStatus.Removed),
            "Leader is removing {} node [{}] in DC [{}]",
            m.status,
            m.address,
            m.dataCenter)
        }

        newGossip
      } else
        latestGossip

    val pruned = updatedGossip.pruneTombstones(System.currentTimeMillis() - PruneGossipTombstonesAfter.toMillis)
    if (pruned ne latestGossip) {
      val startingExiting = canStartExiting && pruned.member(selfUniqueAddress).status == Exiting
      if (startingExiting) {
        // Leader is moving itself from Leaving to Exiting.
        // Don't mark the gossip as seen until ExitingCompleted arrives.
        exitingTasksInProgress = true
        if (coordShutdown.shutdownReason().isEmpty)
          logInfo("Exiting (leader), starting coordinated shutdown")
        coordShutdown.run(CoordinatedShutdown.ClusterLeavingReason)
      }
      updateLatestGossip(pruned)
      publishMembershipState(completeSelfExiting = startingExiting)
      gossipExitingMembersToOldest(changedMembers.filter(_.status == Exiting))
    }
  }

  /**
   * Gossip the Exiting change to the two oldest nodes for quick dissemination to potential Singleton nodes
   */
  private def gossipExitingMembersToOldest(exitingMembers: Set[Member]): Unit = {
    val targets = membershipState.gossipTargetsForExitingMembers(exitingMembers)
    if (targets.nonEmpty) {

      if (isDebugEnabled)
        gossipLogger.logDebug(
          "Gossip exiting members [{}] to the two oldest (per role) [{}] (singleton optimization).",
          exitingMembers.mkString(", "),
          targets.mkString(", "))

      targets.foreach(m => gossipTo(m.uniqueAddress))
    }
  }

  def moveJoiningToWeaklyUp(): Unit = {
    val localGossip = latestGossip
    val localMembers = localGossip.members

    val enoughMembers: Boolean = isMinNrOfMembersFulfilled
    def isJoiningToWeaklyUp(m: Member): Boolean =
      m.dataCenter == selfDc &&
      m.status == Joining &&
      enoughMembers &&
      membershipState.dcReachabilityExcludingDownedObservers.isReachable(m.uniqueAddress)
    val changedMembers = localMembers.collect {
      case m if isJoiningToWeaklyUp(m) => m.copy(status = WeaklyUp)
    }

    if (changedMembers.nonEmpty) {
      val newGossip = localGossip.update(changedMembers)
      updateLatestGossip(newGossip)

      // log status changes
      changedMembers.foreach { m =>
        logInfo(
          ClusterLogMarker.memberChanged(m.uniqueAddress, m.status),
          "Leader is moving node [{}] to [{}]",
          m.address,
          m.status)
      }

      publishMembershipState()
    }

  }

  /**
   * Reaps the unreachable members according to the failure detector's verdict.
   */
  def reapUnreachableMembers(): Unit = {
    if (!isSingletonCluster) {
      // only scrutinize if we are a non-singleton cluster

      val localGossip = latestGossip
      val localOverview = localGossip.overview
      val localMembers = localGossip.members

      def isAvailable(member: Member): Boolean = {
        if (member.dataCenter == SelfDataCenter) failureDetector.isAvailable(member.address)
        else crossDcFailureDetector.isAvailable(member.address)
      }

      val newlyDetectedUnreachableMembers = localMembers.filterNot { member =>
        member.uniqueAddress == selfUniqueAddress ||
        localOverview.reachability.status(selfUniqueAddress, member.uniqueAddress) == Reachability.Unreachable ||
        localOverview.reachability.status(selfUniqueAddress, member.uniqueAddress) == Reachability.Terminated ||
        isAvailable(member)
      }

      val newlyDetectedReachableMembers = localOverview.reachability.allUnreachableFrom(selfUniqueAddress).collect {
        case node if node != selfUniqueAddress && isAvailable(localGossip.member(node)) =>
          localGossip.member(node)
      }

      if (newlyDetectedUnreachableMembers.nonEmpty || newlyDetectedReachableMembers.nonEmpty) {

        val newReachability1 = newlyDetectedUnreachableMembers.foldLeft(localOverview.reachability) {
          (reachability, m) =>
            reachability.unreachable(selfUniqueAddress, m.uniqueAddress)
        }
        val newReachability2 = newlyDetectedReachableMembers.foldLeft(newReachability1) { (reachability, m) =>
          reachability.reachable(selfUniqueAddress, m.uniqueAddress)
        }

        if (newReachability2 ne localOverview.reachability) {
          val newOverview = localOverview.copy(reachability = newReachability2)
          val newGossip = localGossip.copy(overview = newOverview)

          updateLatestGossip(newGossip)

          val (exiting, nonExiting) = newlyDetectedUnreachableMembers.partition(_.status == Exiting)
          nonExiting.foreach { node =>
            logWarning(ClusterLogMarker.unreachable(node.address), "Marking node as UNREACHABLE [{}].", node)
          }
          if (exiting.nonEmpty)
            logInfo(
              "Marking exiting node(s) as UNREACHABLE [{}]. This is expected and they will be removed.",
              exiting.mkString(", "))
          newlyDetectedReachableMembers.foreach { node =>
            logInfo(ClusterLogMarker.reachable(node.address), "Marking node as REACHABLE [{}].", node)
          }

          publishMembershipState()
        }
      }
    }
  }

  def isSingletonCluster: Boolean = latestGossip.isSingletonCluster

  // needed for tests
  def sendGossipTo(address: Address): Unit = {
    latestGossip.members.foreach(m =>
      if (m.address == address)
        gossipTo(m.uniqueAddress))
  }

  /**
   * Gossips latest gossip to a node.
   */
  def gossipTo(node: UniqueAddress): Unit =
    if (membershipState.validNodeForGossip(node))
      clusterCore(node.address) ! GossipEnvelope(selfUniqueAddress, node, latestGossip)

  def gossipTo(node: UniqueAddress, destination: ActorRef): Unit =
    if (membershipState.validNodeForGossip(node))
      destination ! GossipEnvelope(selfUniqueAddress, node, latestGossip)

  def gossipStatusTo(node: UniqueAddress, destination: ActorRef): Unit =
    if (membershipState.validNodeForGossip(node))
      destination ! GossipStatus(selfUniqueAddress, latestGossip.version, latestGossip.seenDigest)

  def gossipStatusTo(node: UniqueAddress): Unit =
    if (membershipState.validNodeForGossip(node))
      clusterCore(node.address) ! GossipStatus(selfUniqueAddress, latestGossip.version, latestGossip.seenDigest)

  def updateLatestGossip(gossip: Gossip): Unit = {
    // Updating the vclock version for the changes
    val versionedGossip = gossip :+ vclockNode

    // Don't mark gossip state as seen while exiting is in progress, e.g.
    // shutting down singleton actors. This delays removal of the member until
    // the exiting tasks have been completed.
    val newGossip =
      if (exitingTasksInProgress)
        versionedGossip.clearSeen()
      else {
        // Nobody else has seen this gossip but us
        val seenVersionedGossip = versionedGossip.onlySeen(selfUniqueAddress)
        // Update the state with the new gossip
        seenVersionedGossip
      }
    membershipState = membershipState.copy(newGossip)
    assertLatestGossip()
  }

  def assertLatestGossip(): Unit =
    if (Cluster.isAssertInvariantsEnabled && latestGossip.version.versions.size > latestGossip.members.size)
      throw new IllegalStateException(s"Too many vector clock entries in gossip state $latestGossip")

  def publishMembershipState(): Unit = publishMembershipState(completeSelfExiting = false)

  private def publishMembershipState(completeSelfExiting: Boolean): Unit = {
    if (cluster.settings.Debug.VerboseGossipLogging)
      gossipLogger.logDebug("New gossip published [{}]", membershipState.latestGossip)

    if (completeSelfExiting) {
      // A system stop can overtake queued snapshots. Gate normal shutdown on the first local
      // Exiting update so the publisher's postStop doesn't report MemberRemoved(Leaving).
      publisher ! PublishChangesAndCompleteExiting(membershipState, selfExiting)
    } else {
      publisher ! PublishChanges(membershipState)
    }
    if (PublishStatsInterval == Duration.Zero) publishInternalStats()
  }

  def publishInternalStats(): Unit = {
    val vclockStats = VectorClockStats(
      versionSize = latestGossip.version.versions.size,
      seenLatest = latestGossip.members.count(m => latestGossip.seenByNode(m.uniqueAddress)))
    publisher ! CurrentInternalStats(gossipStats, vclockStats)
  }

}

/**
 * INTERNAL API
 *
 * The supplied callback will be run, once, when current cluster member come up with the same status.
 */
@InternalApi
private[cluster] class OnMemberStatusChangedListener(callback: Runnable, status: MemberStatus) extends Actor {
  import ClusterEvent._
  private val cluster = Cluster(context.system)
  import cluster.ClusterLogger._

  private val to = status match {
    case Up      => classOf[MemberUp]
    case Removed => classOf[MemberRemoved]
    case other   =>
      throw new IllegalArgumentException(s"Expected Up or Removed in OnMemberStatusChangedListener, got [$other]")
  }

  override def preStart(): Unit =
    cluster.subscribe(self, to)

  override def postStop(): Unit = {
    if (status == Removed)
      done()
    cluster.unsubscribe(self)
  }

  def receive = {
    case state: CurrentClusterState =>
      if (state.members.exists(isTriggered))
        done()
    case MemberUp(member) =>
      if (isTriggered(member))
        done()
    case MemberRemoved(member, _) =>
      if (isTriggered(member))
        done()
  }

  private var isDone = false

  private def done(): Unit = {
    if (!isDone) {
      isDone = true
      try callback.run()
      catch {
        case NonFatal(e) => logError(e, "[{}] callback failed with [{}]", s"On${to.getSimpleName}", e.getMessage)
      } finally {
        context.stop(self)
      }
    }
  }

  private def isTriggered(m: Member): Boolean =
    m.uniqueAddress == cluster.selfUniqueAddress && m.status == status

}

/**
 * INTERNAL API
 */
@InternalApi
@SerialVersionUID(1L)
private[cluster] final case class GossipStats(
    receivedGossipCount: Long = 0L,
    mergeCount: Long = 0L,
    sameCount: Long = 0L,
    newerCount: Long = 0L,
    olderCount: Long = 0L) {

  def incrementMergeCount(): GossipStats =
    copy(mergeCount = mergeCount + 1, receivedGossipCount = receivedGossipCount + 1)

  def incrementSameCount(): GossipStats =
    copy(sameCount = sameCount + 1, receivedGossipCount = receivedGossipCount + 1)

  def incrementNewerCount(): GossipStats =
    copy(newerCount = newerCount + 1, receivedGossipCount = receivedGossipCount + 1)

  def incrementOlderCount(): GossipStats =
    copy(olderCount = olderCount + 1, receivedGossipCount = receivedGossipCount + 1)

  def :+(that: GossipStats): GossipStats = {
    GossipStats(
      this.receivedGossipCount + that.receivedGossipCount,
      this.mergeCount + that.mergeCount,
      this.sameCount + that.sameCount,
      this.newerCount + that.newerCount,
      this.olderCount + that.olderCount)
  }

  def :-(that: GossipStats): GossipStats = {
    GossipStats(
      this.receivedGossipCount - that.receivedGossipCount,
      this.mergeCount - that.mergeCount,
      this.sameCount - that.sameCount,
      this.newerCount - that.newerCount,
      this.olderCount - that.olderCount)
  }

}

/**
 * INTERNAL API
 */
@InternalApi
@SerialVersionUID(1L)
private[cluster] final case class VectorClockStats(versionSize: Int = 0, seenLatest: Int = 0)
