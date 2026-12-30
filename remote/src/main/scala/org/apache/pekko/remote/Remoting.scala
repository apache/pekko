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

package org.apache.pekko.remote

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeoutException

import scala.annotation.nowarn
import scala.collection.immutable
import scala.collection.immutable.HashMap
import scala.concurrent.duration._
import scala.concurrent.{ Await, Future, Promise }
import scala.util.control.NonFatal
import scala.util.{ Failure, Success }

import org.apache.pekko
import pekko.Done
import pekko.actor.SupervisorStrategy._
import pekko.actor._
import pekko.annotation.InternalStableApi
import pekko.dispatch.MessageDispatcher
import pekko.dispatch.{ RequiresMessageQueue, UnboundedMessageQueueSemantics }
import pekko.event.{ Logging, LoggingAdapter }
import pekko.pattern.{ ask, gracefulStop, pipe }
import pekko.remote.EndpointManager._
import pekko.remote.Remoting.TransportSupervisor
import pekko.remote.transport.PekkoPduCodec.Message
import pekko.remote.transport.Transport.{ ActorAssociationEventListener, AssociationEventListener, InboundAssociation }
import pekko.remote.transport._
import pekko.util.OptionVal

import com.typesafe.config.Config

/**
 * INTERNAL API
 */
private[remote] object AddressUrlEncoder {
  def apply(address: Address): String = URLEncoder.encode(address.toString, StandardCharsets.UTF_8)
}

/**
 * INTERNAL API
 */
private[pekko] final case class RARP(provider: RemoteActorRefProvider) extends Extension {
  def configureDispatcher(props: Props): Props = provider.remoteSettings.configureDispatcher(props)
}

/**
 * INTERNAL API
 */
private[pekko] object RARP extends ExtensionId[RARP] with ExtensionIdProvider {

  override def lookup = RARP

  override def createExtension(system: ExtendedActorSystem) = RARP(system.provider.asInstanceOf[RemoteActorRefProvider])
}

/**
 * INTERNAL API
 * Messages marked with this trait will be sent before other messages when buffering is active.
 * This means that these messages don't obey normal message ordering.
 * It is used for failure detector heartbeat messages.
 *
 * In Artery this is not used, and instead a preconfigured set of destinations select the priority lane.
 */
private[pekko] trait PriorityMessage

/**
 * Failure detector heartbeat messages are marked with this trait.
 */
private[pekko] trait HeartbeatMessage extends PriorityMessage

/**
 * INTERNAL API
 */
@nowarn("msg=deprecated")
private[remote] object Remoting {

  final val EndpointManagerName = "endpointManager"

  def localAddressForRemote(
      transportMapping: Map[String, Set[(PekkoProtocolTransport, Address)]],
      remote: Address): Address = {

    transportMapping.get(remote.protocol) match {
      case Some(transports) =>
        val responsibleTransports = transports.filter { case (t, _) => t.isResponsibleFor(remote) }

        responsibleTransports.size match {
          case 0 =>
            throw new RemoteTransportException(
              s"No transport is responsible for address: [$remote] although protocol [${remote.protocol}] is available." +
              " Make sure at least one transport is configured to be responsible for the address.",
              null)

          case 1 =>
            responsibleTransports.head._2

          case _ =>
            throw new RemoteTransportException(
              s"Multiple transports are available for [$remote]: [${responsibleTransports.mkString(",")}]. " +
              "Remoting cannot decide which transport to use to reach the remote system. Change your configuration " +
              "so that only one transport is responsible for the address.",
              null)
        }
      case None =>
        throw new RemoteTransportException(
          s"No transport is loaded for protocol: [${remote.protocol}], available protocols: [${transportMapping.keys
              .mkString(", ")}]",
          null)
    }
  }

  final case class RegisterTransportActor(props: Props, name: String) extends NoSerializationVerificationNeeded

  private[Remoting] class TransportSupervisor extends Actor with RequiresMessageQueue[UnboundedMessageQueueSemantics] {
    override def supervisorStrategy = OneForOneStrategy() {
      case NonFatal(_) => Restart
    }

    def receive = {
      case RegisterTransportActor(props, name) =>
        sender() ! context.actorOf(RARP(context.system).configureDispatcher(props.withDeploy(Deploy.local)), name)
    }
  }

}

/**
 * INTERNAL API
 */
@nowarn("msg=deprecated")
private[remote] class Remoting(_system: ExtendedActorSystem, _provider: RemoteActorRefProvider)
    extends RemoteTransport(_system, _provider) {

  @volatile private var endpointManager: Option[ActorRef] = None
  @volatile private var transportMapping: Map[String, Set[(PekkoProtocolTransport, Address)]] = _
  // This is effectively a write-once variable similar to a lazy val. The reason for not using a lazy val is exception
  // handling.
  @volatile var addresses: Set[Address] = _
  // This variable has the same semantics as the addresses variable, in the sense it is written once, and emulates
  // a lazy val
  @volatile var defaultAddress: Address = _

  import provider.remoteSettings._

  private implicit val ec: MessageDispatcher = system.dispatchers.lookup(Dispatcher)

  val transportSupervisor = system.systemActorOf(configureDispatcher(Props[TransportSupervisor]()), "transports")

  override def localAddressForRemote(remote: Address): Address =
    Remoting.localAddressForRemote(transportMapping, remote)

  // classic remoting only uses the lower 32 bits of the uid, see AddressUidExtension
  override val systemUid: Long = ThreadLocalRandom.current.nextLong()

  val log: LoggingAdapter = Logging(system.eventStream, classOf[Remoting])
  val eventPublisher = new EventPublisher(system, log, RemoteLifecycleEventsLogLevel)

  private def notifyError(msg: String, cause: Throwable): Unit =
    eventPublisher.notifyListeners(RemotingErrorEvent(new RemoteTransportException(msg, cause)))

  override def shutdown(): Future[Done] = {
    endpointManager match {
      case Some(manager) =>
        implicit val timeout = ShutdownTimeout

        def finalize(): Unit = {
          eventPublisher.notifyListeners(RemotingShutdownEvent)
          endpointManager = None
        }

        (manager ? ShutdownAndFlush)
          .mapTo[Boolean]
          .andThen {
            case Success(flushSuccessful) =>
              if (!flushSuccessful)
                log.warning(
                  "Shutdown finished, but flushing might not have been successful and some messages might have been dropped. " +
                  "Increase pekko.remote.flush-wait-on-shutdown to a larger value to avoid this.")
              finalize()

            case Failure(e) =>
              notifyError("Failure during shutdown of remoting.", e)
              finalize()
          }
          .map { _ =>
            Done
          } // RARP needs only org.apache.pekko.Done, not a boolean
      case None =>
        log.warning("Remoting is not running. Ignoring shutdown attempt.")
        Future.successful(Done)
    }
  }

  // Start assumes that it cannot be followed by another start() without having a shutdown() first
  override def start(): Unit = {
    endpointManager match {
      case None =>
        log.info("Starting remoting")
        val manager: ActorRef = system.systemActorOf(
          configureDispatcher(Props(classOf[EndpointManager], provider.remoteSettings.config, log))
            .withDeploy(Deploy.local),
          Remoting.EndpointManagerName)
        endpointManager = Some(manager)

        try {
          val addressesPromise: Promise[Seq[(PekkoProtocolTransport, Address)]] = Promise()
          manager ! Listen(addressesPromise)

          val transports: Seq[(PekkoProtocolTransport, Address)] =
            Await.result(addressesPromise.future, StartupTimeout.duration)
          if (transports.isEmpty) throw new RemoteTransportException("No transport drivers were loaded.", null)

          val mapping = transports
            .groupBy {
              case (transport, _) => transport.schemeIdentifier
            }
            .map { case (k, v) => k -> v.toSet }
          transportMapping = addProtocolsToMap(mapping)

          defaultAddress = transports.head._2
          addresses = transports.map { _._2 }.toSet

          log.info("Remoting started; listening on addresses :" + addresses.mkString("[", ", ", "]"))

          manager ! StartupFinished
          eventPublisher.notifyListeners(RemotingListenEvent(addresses))

        } catch {
          case e: TimeoutException =>
            notifyError(
              "Startup timed out. This is usually related to actor system host setting or host name resolution misconfiguration.",
              e)
            throw e
          case NonFatal(e) =>
            notifyError("Startup failed", e)
            throw e
        }

      case Some(_) =>
        log.warning("Remoting was already started. Ignoring start attempt.")
    }
  }

  override def send(message: Any, senderOption: OptionVal[ActorRef], recipient: RemoteActorRef): Unit =
    endpointManager match {
      case Some(manager) =>
        manager.tell(Send(message, senderOption, recipient), sender = senderOption.getOrElse(Actor.noSender))
      case None =>
        throw new RemoteTransportExceptionNoStackTrace(
          "Attempted to send remote message but Remoting is not running.",
          null)
    }

  override def managementCommand(cmd: Any): Future[Boolean] = endpointManager match {
    case Some(manager) =>
      implicit val timeout = CommandAckTimeout
      (manager ? ManagementCommand(cmd)).map {
        case ManagementCommandAck(status) => status
        case unexpected                   => throw new IllegalArgumentException(s"Unexpected response type: ${unexpected.getClass}")
      }
    case None =>
      throw new RemoteTransportExceptionNoStackTrace(
        "Attempted to send management command but Remoting is not running.",
        null)
  }

  override def quarantine(remoteAddress: Address, uid: Option[Long], reason: String): Unit = endpointManager match {
    case Some(manager) =>
      manager ! Quarantine(remoteAddress, uid.map(_.toInt))
    case _ =>
      throw new RemoteTransportExceptionNoStackTrace(
        s"Attempted to quarantine address [$remoteAddress] with UID [$uid] but Remoting is not running",
        null)
  }

  private[pekko] def boundAddresses: Map[String, Set[Address]] = {
    transportMapping.map {
      case (scheme, transports) =>
        scheme -> transports.flatMap {
          // Need to do like this for binary compatibility reasons
          case (t, _) => Option(t.boundAddress)
        }
    }
  }

  private def addProtocolsToMap(
      map: Map[String, Set[(PekkoProtocolTransport, Address)]]): Map[String, Set[(PekkoProtocolTransport, Address)]] = {
    if (AcceptProtocolNames.size > 1) {
      map.flatMap { case (protocol, transports) =>
        val tcpProtocol = protocol.endsWith(".tcp")
        AcceptProtocolNames.flatMap { newProtocol =>
          if (tcpProtocol)
            Seq(
              s"$newProtocol.tcp" -> transports,
              s"$newProtocol.ssl.tcp" -> transports
            )
          else
            Seq(newProtocol -> transports)
        }
      }
    } else map
  }
}

/**
 * INTERNAL API
 */
@nowarn("msg=deprecated")
private[remote] object EndpointManager {

  // Messages between Remoting and EndpointManager
  sealed trait RemotingCommand extends NoSerializationVerificationNeeded
  final case class Listen(addressesPromise: Promise[Seq[(PekkoProtocolTransport, Address)]]) extends RemotingCommand
  case object StartupFinished extends RemotingCommand
  case object ShutdownAndFlush extends RemotingCommand

  /**
   * <p>
   *   Opentelemetry Java Instrumentation relies on this class so avoid changing it. The agent captures the
   *   sender's context in the constructor and carries it over in the four-argument `copy`, which is the one
   *   used to add a sequence number.
   *   See https://github.com/apache/pekko/issues/3472
   * </p>
   */
  // see https://github.com/open-telemetry/opentelemetry-java-instrumentation/pull/19823
  @InternalStableApi
  final case class Send(
      message: Any,
      senderOption: OptionVal[ActorRef],
      recipient: RemoteActorRef,
      seqOpt: Option[SeqNo] = None)
      extends RemotingCommand
      with HasSequenceNumber {
    override def toString = s"Remote message $senderOption -> $recipient"

    // This MUST throw an exception to indicate that we attempted to put a nonsequenced message in one of the
    // acknowledged delivery buffers
    def seq = seqOpt.get
  }
  final case class Quarantine(remoteAddress: Address, uid: Option[Int]) extends RemotingCommand
  final case class ManagementCommand(cmd: Any) extends RemotingCommand
  final case class ManagementCommandAck(status: Boolean)

  // Messages internal to EndpointManager
  case object Prune extends NoSerializationVerificationNeeded
  final case class ListensResult(
      addressesPromise: Promise[Seq[(PekkoProtocolTransport, Address)]],
      results: Seq[(PekkoProtocolTransport, Address, Promise[AssociationEventListener])])
      extends NoSerializationVerificationNeeded
  final case class ListensFailure(addressesPromise: Promise[Seq[(PekkoProtocolTransport, Address)]], cause: Throwable)
      extends NoSerializationVerificationNeeded

  // Helper class to store address pairs
  final case class Link(localAddress: Address, remoteAddress: Address)

  final case class ResendState(uid: Int, buffer: AckedReceiveBuffer[Message])

  sealed trait EndpointPolicy {

    /**
     * Indicates that the policy does not contain an active endpoint, but it is a tombstone of a previous failure
     */
    def isTombstone: Boolean
  }
  final case class Pass(endpoint: ActorRef, uid: Option[Int]) extends EndpointPolicy {
    override def isTombstone: Boolean = false
  }
  final case class Gated(timeOfRelease: Deadline) extends EndpointPolicy {
    override def isTombstone: Boolean = true
  }
  final case class Quarantined(uid: Int, timeOfRelease: Deadline) extends EndpointPolicy {
    override def isTombstone: Boolean = true
  }
  private final case class ResumableReader(writer: ActorRef, remoteAddress: Address, uid: Int)

  // Not threadsafe -- only to be used in HeadActor
  class EndpointRegistry {
    // Explicitly quarantined UID retained across Pass(_, None) probes and passed to ProtocolStateActor
    // as refuseUid. Never overwritten by stale-UID fencing.
    private var addressToRefuseUid = HashMap[Address, (Int, Deadline)]()
    // Superseded remote incarnation UID recorded when a peer restarts with a new UID at the same address.
    // Kept separate from addressToRefuseUid so stale-UID fencing never overwrites explicit quarantine,
    // never occupies outbound refuseUid, and rejects stale peers quietly without Disassociate(Quarantined).
    private var addressToStaleUid = HashMap[Address, (Int, Deadline)]()
    // Explicitly quarantined UID to restore in keepQuarantinedOr if an unconfirmed Pass(_, None) probe
    // fails before confirming a new remote UID.
    private var probeRestoreQuarantinedUid = HashMap[Address, (Int, Deadline)]()
    private var addressToWritable = HashMap[Address, EndpointPolicy]()
    private var writableToAddress = HashMap[ActorRef, Address]()
    private var addressToReadonly = HashMap[Address, (ActorRef, Int)]()
    private var readonlyToAddress = HashMap[ActorRef, Address]()

    private def recordExplicitQuarantineUid(address: Address, uid: Int, timeOfRelease: Deadline): Unit = {
      addressToRefuseUid = addressToRefuseUid.updated(address, (uid, timeOfRelease))
      if (addressToStaleUid.get(address).exists { case (staleUid, _) => staleUid == uid })
        addressToStaleUid -= address
    }

    private def clearOverwrittenWritable(address: Address): Unit =
      addressToWritable.get(address) match {
        case Some(Pass(existing, _)) => writableToAddress -= existing
        case _                       =>
      }

    def registerWritableEndpoint(address: Address, uid: Option[Int], endpoint: ActorRef): ActorRef =
      addressToWritable.get(address) match {
        case Some(Pass(e, _)) =>
          throw new IllegalArgumentException(s"Attempting to overwrite existing endpoint [$e] with [$endpoint]")
        case _ =>
          // note that this overwrites Quarantine marker,
          // but that is ok since we keep the quarantined uid in addressToRefuseUid.
          // Clear the probe-restore quarantine marker only once a new UID is confirmed.
          if (uid.isDefined)
            probeRestoreQuarantinedUid -= address
          addressToWritable += address -> Pass(endpoint, uid)
          writableToAddress += endpoint -> address
          endpoint
      }

    def registerWritableEndpointUid(remoteAddress: Address, uid: Int): Unit = {
      addressToWritable.get(remoteAddress) match {
        case Some(Pass(ep, _)) =>
          addressToWritable += remoteAddress -> Pass(ep, Some(uid))
          probeRestoreQuarantinedUid -= remoteAddress
        case _ =>
      }
    }

    def registerWritableEndpointRefuseUid(remoteAddress: Address, refuseUid: Int, timeOfRelease: Deadline): Unit =
      recordExplicitQuarantineUid(remoteAddress, refuseUid, timeOfRelease)

    def registerStaleUid(remoteAddress: Address, staleUid: Int, timeOfRelease: Deadline): Unit =
      if (!isQuarantined(remoteAddress, staleUid))
        addressToStaleUid = addressToStaleUid.updated(remoteAddress, (staleUid, timeOfRelease))

    def registerReadOnlyEndpoint(address: Address, endpoint: ActorRef, uid: Int): ActorRef = {
      addressToReadonly.get(address).foreach {
        case (existing, _) if existing != endpoint => readonlyToAddress -= existing
        case _                                     =>
      }
      addressToReadonly += address -> ((endpoint, uid))
      readonlyToAddress += endpoint -> address
      probeRestoreQuarantinedUid -= address
      endpoint
    }

    def unregisterEndpoint(endpoint: ActorRef): Unit =
      if (isWritable(endpoint)) {
        val address = writableToAddress(endpoint)
        addressToWritable.get(address) match {
          case Some(Pass(`endpoint`, _)) => addressToWritable -= address
          case _                         => // Leave tombstones or newer Pass endpoints intact
        }
        writableToAddress -= endpoint
        // leave the refuseUid
      } else if (isReadOnly(endpoint)) {
        val address = readonlyToAddress(endpoint)
        addressToReadonly.get(address) match {
          case Some((`endpoint`, _)) => addressToReadonly -= address
          case _                     => // Leave newer read-only endpoint intact
        }
        readonlyToAddress -= endpoint
      }

    def addressForWriter(writer: ActorRef): Option[Address] = writableToAddress.get(writer)

    def writableEndpointWithPolicyFor(address: Address): Option[EndpointPolicy] = addressToWritable.get(address)

    def hasWritableEndpointFor(address: Address): Boolean = writableEndpointWithPolicyFor(address) match {
      case Some(_: Pass) => true
      case _             => false
    }

    def readOnlyEndpointFor(address: Address): Option[(ActorRef, Int)] = addressToReadonly.get(address)

    def isWritable(endpoint: ActorRef): Boolean = writableToAddress contains endpoint

    def isReadOnly(endpoint: ActorRef): Boolean = readonlyToAddress contains endpoint

    def isQuarantined(address: Address, uid: Int): Boolean = writableEndpointWithPolicyFor(address) match {
      // timeOfRelease is only used for garbage collection. If an address is still probed, we should report the
      // known fact that it is quarantined.
      case Some(Quarantined(`uid`, _)) => true
      case _                           =>
        addressToRefuseUid.get(address).exists { case (refuseUid, _) => refuseUid == uid }
    }

    def isStaleUid(address: Address, uid: Int): Boolean =
      !isQuarantined(address, uid) &&
      addressToStaleUid.get(address).exists { case (staleUid, _) => staleUid == uid }

    def refuseUid(address: Address): Option[Int] = writableEndpointWithPolicyFor(address) match {
      // timeOfRelease is only used for garbage collection. If an address is still probed, we should report the
      // known fact that it is quarantined.
      case Some(Quarantined(uid, _)) => Some(uid)
      case _                         => addressToRefuseUid.get(address).map { case (refuseUid, _) => refuseUid }
    }

    def quarantinedUidToRestore(address: Address): Option[Int] = writableEndpointWithPolicyFor(address) match {
      case Some(Quarantined(uid, _)) => Some(uid)
      case Some(Pass(_, Some(_)))    => None
      case _                         =>
        if (addressToReadonly.contains(address)) None
        else probeRestoreQuarantinedUid.get(address).map { case (uid, _) => uid }
    }

    /**
     * Marking an endpoint as failed means that we will not try to connect to the remote system within
     * the gated period but it is ok for the remote system to try to connect to us.
     */
    def markAsFailed(endpoint: ActorRef, timeOfRelease: Deadline): Unit =
      if (isWritable(endpoint)) {
        val address = writableToAddress(endpoint)
        addressToWritable.get(address) match {
          case Some(Quarantined(_, _))   => // don't overwrite Quarantined with Gated
          case Some(Pass(`endpoint`, _)) =>
            addressToWritable += address -> Gated(timeOfRelease)
          case Some(Pass(_, _)) => // already replaced by a newer writable endpoint, leave it intact
          case Some(Gated(_))   => // already gated
          case None             =>
            addressToWritable += address -> Gated(timeOfRelease)
        }
        writableToAddress -= endpoint
      } else if (isReadOnly(endpoint)) {
        val address = readonlyToAddress(endpoint)
        addressToReadonly.get(address) match {
          case Some((`endpoint`, _)) => addressToReadonly -= address
          case _                     =>
        }
        readonlyToAddress -= endpoint
      }

    def markUidAsQuarantined(address: Address, uid: Int, timeOfRelease: Deadline): Unit = {
      recordExplicitQuarantineUid(address, uid, timeOfRelease)
      val hasConfirmedOtherIncarnation =
        (addressToWritable.get(address) match {
          case Some(Pass(_, Some(activeUid))) => activeUid != uid
          case _                              => false
        }) || addressToReadonly.get(address).exists { case (_, roUid) => roUid != uid }
      if (!hasConfirmedOtherIncarnation)
        probeRestoreQuarantinedUid = probeRestoreQuarantinedUid.updated(address, (uid, timeOfRelease))
    }

    def markAsQuarantined(address: Address, uid: Int, timeOfRelease: Deadline): Unit = {
      clearOverwrittenWritable(address)
      addressToWritable += address -> Quarantined(uid, timeOfRelease)
      recordExplicitQuarantineUid(address, uid, timeOfRelease)
      probeRestoreQuarantinedUid = probeRestoreQuarantinedUid.updated(address, (uid, timeOfRelease))
    }

    def removePolicy(address: Address): Unit = {
      clearOverwrittenWritable(address)
      addressToWritable -= address
      probeRestoreQuarantinedUid -= address
    }

    def allEndpoints: collection.Iterable[ActorRef] = writableToAddress.keys ++ readonlyToAddress.keys

    def prune(): Unit = {
      val now = Deadline.now

      addressToWritable = addressToWritable.collect {
        case entry @ (_, Gated(timeOfRelease)) if timeOfRelease > now =>
          // Gated removed when no time left
          entry
        case entry @ (_, Quarantined(_, timeOfRelease)) if timeOfRelease > now =>
          // Quarantined removed when no time left
          entry
        case entry @ (_, _: Pass) => entry
      }

      addressToRefuseUid = addressToRefuseUid.collect {
        case entry @ (_, (_, timeOfRelease)) if timeOfRelease > now =>
          // Quarantined/refuseUid removed when no time left
          entry
      }

      addressToStaleUid = addressToStaleUid.collect {
        case entry @ (_, (_, timeOfRelease)) if timeOfRelease > now =>
          entry
      }

      probeRestoreQuarantinedUid = probeRestoreQuarantinedUid.collect {
        case entry @ (_, (_, timeOfRelease)) if timeOfRelease > now =>
          entry
      }
    }
  }
}

/**
 * INTERNAL API
 */
@nowarn("msg=deprecated")
private[remote] class EndpointManager(conf: Config, log: LoggingAdapter)
    extends Actor
    with RequiresMessageQueue[UnboundedMessageQueueSemantics] {

  import EndpointManager._
  import context.dispatcher

  val settings = new RemoteSettings(conf)
  val extendedSystem = context.system.asInstanceOf[ExtendedActorSystem]
  val endpointId: Iterator[Int] = Iterator.from(0)

  val eventPublisher = new EventPublisher(context.system, log, settings.RemoteLifecycleEventsLogLevel)

  // Mapping between addresses and endpoint actors. If passive connections are turned off, incoming connections
  // will be not part of this map!
  val endpoints = new EndpointRegistry
  // Mapping between transports and the local addresses they listen to
  var transportMapping: Map[Address, PekkoProtocolTransport] = Map()

  val pruneInterval: FiniteDuration = (settings.RetryGateClosedFor * 2).max(1.second).min(10.seconds)

  val pruneTimerCancellable: Cancellable =
    context.system.scheduler.scheduleWithFixedDelay(pruneInterval, pruneInterval, self, Prune)

  var pendingReadHandoffs = Map[ActorRef, PekkoProtocolHandle]()
  private var readOnlyReaderResumptions = Map[ActorRef, ResumableReader]()
  private var readOnlyEndpointHandles = Map[ActorRef, PekkoProtocolHandle]()
  var stashedInbound = Map[ActorRef, Vector[InboundAssociation]]()

  def handleStashedInbound(endpoint: ActorRef, writerIsIdle: Boolean): Unit = {
    val stashed = stashedInbound.getOrElse(endpoint, Vector.empty)
    stashedInbound -= endpoint
    stashed.foreach(handleInboundAssociation(_, writerIsIdle))
  }

  def keepQuarantinedOr(remoteAddress: Address)(body: => Unit): Unit =
    keepQuarantinedOr(remoteAddress, sender())(body)

  private def keepQuarantinedOr(remoteAddress: Address, failedEndpoint: ActorRef)(body: => Unit): Unit =
    endpoints.writableEndpointWithPolicyFor(remoteAddress) match {
      case Some(Pass(`failedEndpoint`, None)) =>
        endpoints.quarantinedUidToRestore(remoteAddress) match {
          case Some(uid) =>
            log.info(
              "Quarantined address [{}] is still unreachable or has not been restarted. Keeping it quarantined.",
              remoteAddress)
            // Restoring Quarantine marker overwritten by a Pass(endpoint, None) probe while probing remote system.
            endpoints.unregisterEndpoint(failedEndpoint)
            endpoints.markAsQuarantined(remoteAddress, uid, Deadline.now + settings.QuarantineDuration)
          case None => body
        }
      case Some(Quarantined(_, _)) =>
        endpoints.unregisterEndpoint(failedEndpoint)
      case _ =>
        body
    }

  override val supervisorStrategy = {
    def hopeless(e: HopelessAssociation): SupervisorStrategy.Directive = e match {
      case HopelessAssociation(_, remoteAddress, Some(uid), reason) =>
        log.error(
          reason,
          "Association to [{}] with UID [{}] irrecoverably failed. Quarantining address.",
          remoteAddress,
          uid)
        settings.QuarantineDuration match {
          case d: FiniteDuration =>
            val failedEndpoint = sender()
            val alreadyQuarantined = endpoints.isQuarantined(remoteAddress, uid)
            val deadline = Deadline.now + d
            dropResumableReadersForWriter(failedEndpoint)
            endpoints.unregisterEndpoint(failedEndpoint)
            stopQuarantinedInbound(remoteAddress, Some(uid), sendQuarantinedPdu = true)
            endpoints.writableEndpointWithPolicyFor(remoteAddress) match {
              case Some(Pass(activeWriter, Some(`uid`))) =>
                dropResumableReadersForWriter(activeWriter)
                endpoints.unregisterEndpoint(activeWriter)
                context.stop(activeWriter)
              case _ =>
            }
            if (endpoints.hasWritableEndpointFor(remoteAddress) ||
              endpoints.readOnlyEndpointFor(remoteAddress).isDefined)
              endpoints.markUidAsQuarantined(remoteAddress, uid, deadline)
            else
              endpoints.markAsQuarantined(remoteAddress, uid, deadline)
            if (!alreadyQuarantined)
              eventPublisher.notifyListeners(QuarantinedEvent(remoteAddress, uid.toLong))
          case null => // disabled
        }
        Stop

      case HopelessAssociation(_, remoteAddress, None, _) =>
        val failedEndpoint = sender()
        keepQuarantinedOr(remoteAddress, failedEndpoint) {
          log.warning(
            "Association to [{}] with unknown UID is irrecoverably failed. " +
            "Address cannot be quarantined without knowing the UID, gating instead for {} ms.",
            remoteAddress,
            settings.RetryGateClosedFor.toMillis)
          endpoints.markAsFailed(failedEndpoint, Deadline.now + settings.RetryGateClosedFor)
        }
        Stop
    }

    OneForOneStrategy(loggingEnabled = false) {
      case InvalidAssociation(localAddress, remoteAddress, reason, disassociationInfo) =>
        val failedEndpoint = sender()
        keepQuarantinedOr(remoteAddress, failedEndpoint) {
          val causedBy = if (reason.getCause eq null) "" else s"Caused by: [${reason.getCause.getMessage}]"
          log.warning(
            "Tried to associate with unreachable remote address [{}]. " +
            "Address is now gated for {} ms, all messages to this address will be delivered to dead letters. " +
            "Reason: [{}] {}",
            remoteAddress,
            settings.RetryGateClosedFor.toMillis,
            reason.getMessage,
            causedBy)
          endpoints.markAsFailed(failedEndpoint, Deadline.now + settings.RetryGateClosedFor)
        }
        disassociationInfo.foreach {
          case AssociationHandle.Quarantined =>
            context.system.eventStream.publish(ThisActorSystemQuarantinedEvent(localAddress, remoteAddress))
          case _ => // do nothing
        }
        Stop

      case ShutDownAssociation(_, remoteAddress, _) =>
        val failedEndpoint = sender()
        keepQuarantinedOr(remoteAddress, failedEndpoint) {
          log.debug(
            "Remote system with address [{}] has shut down. " +
            "Address is now gated for {} ms, all messages to this address will be delivered to dead letters.",
            remoteAddress,
            settings.RetryGateClosedFor.toMillis)
          endpoints.markAsFailed(failedEndpoint, Deadline.now + settings.RetryGateClosedFor)
        }
        Stop

      case e: HopelessAssociation =>
        hopeless(e)

      case e: ActorInitializationException if e.getCause.isInstanceOf[HopelessAssociation] =>
        hopeless(e.getCause.asInstanceOf[HopelessAssociation])

      case NonFatal(e) =>
        val failedEndpoint = sender()
        e match {
          case _: EndpointDisassociatedException | _: EndpointAssociationException => // no logging
          case _                                                                   => log.error(e, e.getMessage)
        }
        endpoints.addressForWriter(failedEndpoint) match {
          case Some(remoteAddress) =>
            keepQuarantinedOr(remoteAddress, failedEndpoint) {
              endpoints.markAsFailed(failedEndpoint, Deadline.now + settings.RetryGateClosedFor)
            }
          case None =>
            endpoints.markAsFailed(failedEndpoint, Deadline.now + settings.RetryGateClosedFor)
        }
        Stop
    }
  }

  // Structure for saving reliable delivery state across restarts of Endpoints
  val receiveBuffers = new ConcurrentHashMap[Link, ResendState]()

  def receive = {
    case Listen(addressesPromise) =>
      listens
        .map { ListensResult(addressesPromise, _) }
        .recover {
          case NonFatal(e) => ListensFailure(addressesPromise, e)
        }
        .pipeTo(self)
    case ListensResult(addressesPromise, results) =>
      transportMapping = results
        .groupBy {
          case (_, transportAddress, _) => transportAddress
        }
        .map {
          case (a, t) if t.size > 1 =>
            throw new RemoteTransportException(
              s"There are more than one transports listening on local address [$a]",
              null)
          case (a, t) => a -> t.head._1
        }
      // Register to each transport as listener and collect mapping to addresses
      val transportsAndAddresses = results.map {
        case (transport, address, promise) =>
          promise.success(ActorAssociationEventListener(self))
          transport -> address
      }
      addressesPromise.success(transportsAndAddresses)
    case ListensFailure(addressesPromise, cause) =>
      addressesPromise.failure(cause)
    case ia: InboundAssociation =>
      context.system.scheduler.scheduleOnce(10.milliseconds, self, ia)
    case ManagementCommand(_) =>
      sender() ! ManagementCommandAck(status = false)
    case StartupFinished =>
      context.become(accepting)
    case ShutdownAndFlush =>
      sender() ! true
      context.stop(self) // Nothing to flush at this point
  }

  val accepting: Receive = {
    case ManagementCommand(cmd) =>
      val allStatuses: Seq[Future[Boolean]] =
        transportMapping.values.iterator.map(transport => transport.managementCommand(cmd)).to(immutable.IndexedSeq)
      Future.foldLeft(allStatuses)(true)(_ && _).map(ManagementCommandAck.apply).pipeTo(sender())

    case Quarantine(address, uidToQuarantineOption) =>
      uidToQuarantineOption match {
        case None =>
          endpoints.writableEndpointWithPolicyFor(address) match {
            case Some(Pass(endpoint, _)) =>
              dropResumableReadersForWriter(endpoint)
              context.stop(endpoint)
              log.warning(
                "Association to [{}] with unknown UID is reported as quarantined, but " +
                "address cannot be quarantined without knowing the UID, gating instead for {} ms.",
                address,
                settings.RetryGateClosedFor.toMillis)
              endpoints.markAsFailed(endpoint, Deadline.now + settings.RetryGateClosedFor)
            case _ => // the current state is Gated, WasGated or Quarantined, and we don't know the UID, do nothing.
          }

        case Some(quarantineUid) =>
          val alreadyQuarantined = endpoints.isQuarantined(address, quarantineUid)
          val deadline = Deadline.now + settings.QuarantineDuration
          val hasOtherReadOnly = endpoints.readOnlyEndpointFor(address).exists {
            case (_, roUid) => roUid != quarantineUid
          }
          endpoints.writableEndpointWithPolicyFor(address) match {
            case Some(Pass(endpoint, Some(`quarantineUid`))) =>
              dropResumableReadersForWriter(endpoint)
              endpoints.unregisterEndpoint(endpoint)
              context.stop(endpoint)
              if (hasOtherReadOnly)
                endpoints.markUidAsQuarantined(address, quarantineUid, deadline)
              else
                endpoints.markAsQuarantined(address, quarantineUid, deadline)
            case Some(Pass(_, _)) =>
              // Keep the active probe or newer incarnation running while recording quarantineUid
              // so late or partitioned associations from quarantineUid are rejected (#4494).
              endpoints.markUidAsQuarantined(address, quarantineUid, deadline)
            case _ =>
              if (hasOtherReadOnly)
                endpoints.markUidAsQuarantined(address, quarantineUid, deadline)
              else
                endpoints.markAsQuarantined(address, quarantineUid, deadline)
          }
          if (!alreadyQuarantined)
            eventPublisher.notifyListeners(QuarantinedEvent(address, quarantineUid.toLong))
      }
      stopQuarantinedInbound(
        address,
        uidToQuarantineOption,
        sendQuarantinedPdu = uidToQuarantineOption.isDefined,
        nonQuarantineReason = "the handle was gated due to quarantine with unknown UID")

    case s @ Send(_, _, recipientRef, _) =>
      val recipientAddress = recipientRef.path.address

      def createAndRegisterWritingEndpoint(): ActorRef = {
        endpoints.registerWritableEndpoint(
          recipientAddress,
          uid = None,
          createEndpoint(
            recipientAddress,
            recipientRef.localAddressToUse,
            transportMapping(recipientRef.localAddressToUse),
            settings,
            handleOption = None,
            writing = true))
      }

      endpoints.writableEndpointWithPolicyFor(recipientAddress) match {
        case Some(Pass(endpoint, _)) =>
          endpoint ! s
        case Some(Gated(timeOfRelease)) =>
          if (timeOfRelease.isOverdue()) createAndRegisterWritingEndpoint() ! s
          else extendedSystem.deadLetters ! s
        case Some(Quarantined(_, _)) =>
          // timeOfRelease is only used for garbage collection reasons, therefore it is ignored here. We still have
          // the Quarantined tombstone and we know what UID we don't want to accept, so use it.
          createAndRegisterWritingEndpoint() ! s
        case None =>
          createAndRegisterWritingEndpoint() ! s

      }

    case ia @ InboundAssociation(_: PekkoProtocolHandle) =>
      handleInboundAssociation(ia, writerIsIdle = false)
    case EndpointWriter.StoppedReading(endpoint) =>
      acceptPendingReader(takingOverFrom = endpoint, resumeReadingFrom = Some(endpoint))
    case Terminated(endpoint) =>
      dropResumableReadersForWriter(endpoint)
      if (pendingReadHandoffs.contains(endpoint))
        endpoints.unregisterEndpoint(endpoint)
      if (!acceptPendingReader(takingOverFrom = endpoint, resumeReadingFrom = None)) {
        resumeReadingIfNeeded(readOnlyEndpoint = endpoint)
        endpoints.unregisterEndpoint(endpoint)
      }
      handleStashedInbound(endpoint, writerIsIdle = false)
    case EndpointWriter.TookOver(endpoint, handle) =>
      completePendingReaderTakeOver(takingOverFrom = endpoint, withHandle = handle)
    case ReliableDeliverySupervisor.GotUid(uid, remoteAddress) =>
      handleGotUid(uid, remoteAddress, sender())
    case ReliableDeliverySupervisor.Idle =>
      handleStashedInbound(sender(), writerIsIdle = true)
    case Prune =>
      endpoints.prune()
    case ShutdownAndFlush =>
      // Shutdown all endpoints and signal to sender() when ready (and whether all endpoints were shut down gracefully)

      @nowarn("msg=deprecated")
      def shutdownAll[T](resources: IterableOnce[T])(shutdown: T => Future[Boolean]): Future[Boolean] = {
        Future.sequence(resources.toList.map(shutdown)).map(_.forall(identity)).recover {
          case NonFatal(_) => false
        }
      }

      (for {
        // The construction of the future for shutdownStatus has to happen after the flushStatus future has been finished
        // so that endpoints are shut down before transports.
        flushStatus <- shutdownAll(endpoints.allEndpoints)(
          gracefulStop(_, settings.FlushWait, EndpointWriter.FlushAndStop))
        shutdownStatus <- shutdownAll(transportMapping.values)(_.shutdown())
      } yield flushStatus && shutdownStatus).pipeTo(sender())

      pendingReadHandoffs.valuesIterator.foreach(_.disassociate(AssociationHandle.Shutdown, log))

      // Ignore all other writes
      normalShutdown = true
      context.become(flushing)
  }

  def flushing: Receive = {
    case s: Send                                    => extendedSystem.deadLetters ! s
    case InboundAssociation(h: PekkoProtocolHandle) => h.disassociate(AssociationHandle.Shutdown, log)
    case Terminated(_)                              => // why should we care now?
  }

  private def disassociateIfRefused(handle: PekkoProtocolHandle, staleReason: String): Boolean =
    if (endpoints.isQuarantined(handle.remoteAddress, handle.handshakeInfo.uid)) {
      handle.disassociate(AssociationHandle.Quarantined, log)
      true
    } else if (endpoints.isStaleUid(handle.remoteAddress, handle.handshakeInfo.uid)) {
      // Stale-UID fencing publishes no lifecycle event, so this log is the only trace of the rejection.
      log.warning(
        "Rejecting inbound association from [{}] with UID [{}] because that UID belongs to a superseded " +
        "incarnation of the remote system: {}",
        handle.remoteAddress,
        handle.handshakeInfo.uid,
        staleReason)
      handle.disassociate(staleReason, log)
      true
    } else false

  private def stopAndUnregisterReadOnlyEndpoint(endpoint: ActorRef): Unit = {
    readOnlyReaderResumptions -= endpoint
    readOnlyEndpointHandles -= endpoint
    endpoints.unregisterEndpoint(endpoint)
    context.stop(endpoint)
  }

  // Fold and remove any prior resumption owners for the same writer (excluding excludeRo if set)
  // so each writer has at most one resumption owner and never loses a prior inboundMessageDispatched flag.
  private def foldPriorResumptionOwners(
      writer: ActorRef,
      excludeRo: Option[ActorRef],
      uid: Int,
      targetHandleOpt: Option[PekkoProtocolHandle]): Boolean = {
    val priorOwners = readOnlyReaderResumptions.collect {
      case (ro, resumable) if resumable.writer == writer && !excludeRo.contains(ro) => (ro, resumable)
    }
    if (priorOwners.nonEmpty) {
      if (priorOwners.exists {
          case (ro, resumable) =>
            resumable.uid == uid &&
            readOnlyEndpointHandles.get(ro).forall(_.inboundMessageDispatched.get())
        })
        targetHandleOpt.foreach(_.inboundMessageDispatched.set(true))
      priorOwners.keysIterator.foreach { ro =>
        readOnlyReaderResumptions -= ro
        readOnlyEndpointHandles -= ro
      }
      true
    } else false
  }

  private def handleGotUid(uid: Int, remoteAddress: Address, writer: ActorRef): Unit =
    endpoints.writableEndpointWithPolicyFor(remoteAddress) match {
      case Some(Pass(endpoint, oldUidOpt)) if endpoint == writer =>
        if (endpoints.isQuarantined(remoteAddress, uid))
          handleRefusedGotUid(endpoint, remoteAddress, uid, explicitlyQuarantined = true)
        else if (endpoints.isStaleUid(remoteAddress, uid))
          handleRefusedGotUid(endpoint, remoteAddress, uid, explicitlyQuarantined = false)
        else
          handleAcceptedGotUid(endpoint, oldUidOpt, remoteAddress, uid)
        handleStashedInbound(writer, writerIsIdle = false)
      case _ =>
        // GotUid lost the race with endpoint replacement or failure; still unstash any inbound waiting on writer
        handleStashedInbound(writer, writerIsIdle = false)
    }

  private def handleRefusedGotUid(
      endpoint: ActorRef,
      remoteAddress: Address,
      uid: Int,
      explicitlyQuarantined: Boolean): Unit = {
    dropResumableReadersForWriter(endpoint)
    pendingReadHandoffs.get(endpoint).foreach { pendingHandle =>
      if (disassociateIfRefused(pendingHandle, "the pending association is from a superseded remote incarnation"))
        pendingReadHandoffs -= endpoint
    }
    stopQuarantinedInbound(
      remoteAddress,
      Some(uid),
      sendQuarantinedPdu = explicitlyQuarantined,
      nonQuarantineReason = "the handle belonged to a superseded remote incarnation")
    if (explicitlyQuarantined) {
      endpoints.unregisterEndpoint(endpoint)
      if (endpoints.readOnlyEndpointFor(remoteAddress).exists { case (_, roUid) => roUid != uid })
        endpoints.markUidAsQuarantined(remoteAddress, uid, Deadline.now + settings.QuarantineDuration)
      else
        endpoints.markAsQuarantined(remoteAddress, uid, Deadline.now + settings.QuarantineDuration)
      context.stop(endpoint)
    } else {
      // The remote UID was only stale-fenced after a peer restart, not quarantined:
      // gate and stop this stale outbound attempt without publishing QuarantinedEvent
      // or sending Disassociate(Quarantined). No lifecycle event is published, so log it: the attempt
      // is repeated after every gate for as long as the UID stays fenced.
      log.warning(
        "Outbound association to [{}] reached UID [{}], which belongs to a superseded incarnation of the " +
        "remote system. Address is now gated for {} ms.",
        remoteAddress,
        uid,
        settings.RetryGateClosedFor.toMillis)
      endpoints.markAsFailed(endpoint, Deadline.now + settings.RetryGateClosedFor)
      context.stop(endpoint)
    }
  }

  private def handleAcceptedGotUid(
      endpoint: ActorRef,
      oldUidOpt: Option[Int],
      remoteAddress: Address,
      uid: Int): Unit = {
    oldUidOpt.foreach { oldUid =>
      if (oldUid != uid)
        fenceStaleUid(remoteAddress, oldUid)
    }
    val pendingHandleOpt = pendingReadHandoffs.get(endpoint)
    val pendingSameUidDispatched = pendingHandleOpt.exists(h =>
      h.handshakeInfo.uid == uid && h.inboundMessageDispatched.get())
    pendingHandleOpt.foreach { pendingHandle =>
      pendingHandle.disassociate("the existing writable association reconnected with a fresh reader", log)
      if (pendingHandle.handshakeInfo.uid != uid)
        fenceStaleUid(remoteAddress, pendingHandle.handshakeInfo.uid)
    }
    pendingReadHandoffs -= endpoint
    val hadPendingHandoff = pendingHandleOpt.isDefined
    endpoints.readOnlyEndpointFor(remoteAddress) match {
      case Some((roEndpoint, staleRoUid)) if staleRoUid != uid =>
        recoverResumableReadersForWriterOnGotUid(
          endpoint,
          uid,
          hadPendingHandoff = hadPendingHandoff,
          pendingSameUidDispatched = pendingSameUidDispatched)
        clearPendingReadHandoffsFor(
          remoteAddress,
          uid,
          "the existing readOnly association was replaced by a newer incarnation")
        stopAndUnregisterReadOnlyEndpoint(roEndpoint)
        fenceStaleUid(remoteAddress, staleRoUid)
      case Some((activeRo, _)) =>
        foldResumableReadersIntoActiveReadOnly(
          endpoint,
          activeRo,
          remoteAddress,
          uid,
          hadPendingHandoff = hadPendingHandoff,
          pendingSameUidDispatched = pendingSameUidDispatched)
        clearOrphanedPendingReadHandoffsFor(
          remoteAddress,
          uid,
          keepActor = Some(activeRo),
          "the pending readOnly association belonged to a superseded actor")
      case None =>
        recoverResumableReadersForWriterOnGotUid(
          endpoint,
          uid,
          hadPendingHandoff = hadPendingHandoff,
          pendingSameUidDispatched = pendingSameUidDispatched)
        clearPendingReadHandoffsFor(
          remoteAddress,
          uid,
          "the pending readOnly association belonged to a superseded actor")
    }
    endpoints.registerWritableEndpointUid(remoteAddress, uid)
  }

  private def foldResumableReadersIntoActiveReadOnly(
      endpoint: ActorRef,
      activeRo: ActorRef,
      remoteAddress: Address,
      uid: Int,
      hadPendingHandoff: Boolean,
      pendingSameUidDispatched: Boolean): Unit = {
    // Preserve any ResumableReader for activeRo -> endpoint in case StoppedReading from
    // this reconnect's EndpointReader arrived before GotUid, and fold any prior owners
    // for endpoint (e.g. an earlier ro already removed by markAsFailed) into activeRo.
    if (pendingSameUidDispatched)
      readOnlyEndpointHandles.get(activeRo).foreach(_.inboundMessageDispatched.set(true))
    if (foldPriorResumptionOwners(endpoint, Some(activeRo), uid, readOnlyEndpointHandles.get(activeRo)) ||
      hadPendingHandoff)
      readOnlyReaderResumptions += activeRo -> ResumableReader(endpoint, remoteAddress, uid)
  }

  private def stopQuarantinedInbound(
      address: Address,
      uidToQuarantineOption: Option[Int],
      sendQuarantinedPdu: Boolean,
      nonQuarantineReason: String = "the handle was gated"): Unit = {
    // Stop inbound read-only associations and unregister immediately so concurrent inbound
    // associations cannot take over a stopping quarantined read-only endpoint (#4494)
    (endpoints.readOnlyEndpointFor(address), uidToQuarantineOption) match {
      case (Some((endpoint, _)), None) =>
        stopAndUnregisterReadOnlyEndpoint(endpoint)
      case (Some((endpoint, currentUid)), Some(quarantineUid)) if currentUid == quarantineUid =>
        stopAndUnregisterReadOnlyEndpoint(endpoint)
      case _ => // nothing to stop
    }

    def matchesQuarantine(handle: PekkoProtocolHandle): Boolean =
      handle.remoteAddress == address &&
      uidToQuarantineOption.forall(_ == handle.handshakeInfo.uid)

    // Stop all matching pending read handoffs. Only send Disassociate(Quarantined) for explicit
    // known-UID quarantines; unknown-UID quarantine and stale-UID fencing disassociate quietly (#4494).
    pendingReadHandoffs = pendingReadHandoffs.filter {
      case (pendingActor, pendingHandle) =>
        val drop = matchesQuarantine(pendingHandle)
        if (drop) {
          if (sendQuarantinedPdu)
            pendingHandle.disassociate(AssociationHandle.Quarantined, log)
          else
            pendingHandle.disassociate(nonQuarantineReason, log)
          readOnlyReaderResumptions -= pendingActor
          readOnlyEndpointHandles -= pendingActor
          dropResumableReadersForWriter(pendingActor)
          endpoints.unregisterEndpoint(pendingActor)
          context.stop(pendingActor)
        }
        !drop
    }

    // Stop all matching stashed connections
    stashedInbound = stashedInbound.foldLeft(Map.empty[ActorRef, Vector[InboundAssociation]]) {
      case (acc, (writer, associations)) =>
        val remaining = associations.filter { assoc =>
          val handle = assoc.association.asInstanceOf[PekkoProtocolHandle]
          val drop = matchesQuarantine(handle)
          if (drop) {
            if (sendQuarantinedPdu)
              handle.disassociate(AssociationHandle.Quarantined, log)
            else
              handle.disassociate(nonQuarantineReason, log)
          }
          !drop
        }
        if (remaining.nonEmpty) acc.updated(writer, remaining) else acc
    }
  }

  // Records a superseded remote incarnation's UID in addressToStaleUid (for QuarantineDuration,
  // matching both inbound cross-UID replacement and outbound GotUid peer restarts) so late or
  // partitioned associations from that dead incarnation are rejected quietly with Disassociate(Unknown)
  // without clobbering addressToWritable or addressToRefuseUid, without sending Disassociate(Quarantined),
  // and without publishing QuarantinedEvent. Peer restart at the same host:port is a normal lifecycle
  // transition (matching ReliableDeliverySupervisor.GotUid reset semantics); pending system messages
  // for the old incarnation cannot be delivered and go to deadLetters in ReliableDeliverySupervisor.postStop.
  private def fenceStaleUid(remoteAddress: Address, staleUid: Int): Unit =
    endpoints.registerStaleUid(remoteAddress, staleUid, Deadline.now + settings.QuarantineDuration)

  private def dropResumableReadersForWriter(writer: ActorRef): Unit =
    readOnlyReaderResumptions = readOnlyReaderResumptions.filterNot {
      case (_, resumable) => resumable.writer == writer
    }

  private def recoverResumableReadersForWriterOnGotUid(
      writer: ActorRef,
      confirmedUid: Int,
      hadPendingHandoff: Boolean,
      pendingSameUidDispatched: Boolean): Unit = {
    val matching = readOnlyReaderResumptions.collect {
      case (ro, resumable) if resumable.writer == writer => (ro, resumable)
    }
    if (matching.nonEmpty) {
      readOnlyReaderResumptions = readOnlyReaderResumptions.filterNot {
        case (_, resumable) => resumable.writer == writer
      }
    }
    if (hadPendingHandoff || matching.nonEmpty) {
      val sameUidDispatched =
        pendingSameUidDispatched || matching.exists {
          case (ro, resumable) =>
            resumable.uid == confirmedUid &&
            readOnlyEndpointHandles.get(ro).forall(_.inboundMessageDispatched.get())
        }
      if (sameUidDispatched) {
        log.warning(
          "Reconnecting outbound endpoint [{}] with UID [{}] because a previous passive read-only endpoint " +
          "dispatched messages before GotUid resolved read handoff",
          writer,
          confirmedUid)
        writer ! ReliableDeliverySupervisor.Reconnect
      } else {
        writer ! EndpointWriter.ResumeReading
      }
    }
  }

  private def clearOrphanedPendingReadHandoffsFor(
      remoteAddress: Address,
      incomingUid: Int,
      keepActor: Option[ActorRef],
      reason: String): Unit =
    pendingReadHandoffs = pendingReadHandoffs.filter {
      case (pendingActor, pendingHandle) =>
        val drop = pendingHandle.remoteAddress == remoteAddress && !keepActor.contains(pendingActor)
        if (drop) {
          if (endpoints.isQuarantined(remoteAddress, pendingHandle.handshakeInfo.uid))
            pendingHandle.disassociate(AssociationHandle.Quarantined, log)
          else
            pendingHandle.disassociate(reason, log)
          if (pendingHandle.handshakeInfo.uid != incomingUid)
            fenceStaleUid(remoteAddress, pendingHandle.handshakeInfo.uid)
        }
        !drop
    }

  private def clearPendingReadHandoffsFor(
      remoteAddress: Address,
      incomingUid: Int,
      reason: String): Unit =
    clearOrphanedPendingReadHandoffsFor(remoteAddress, incomingUid, keepActor = None, reason)

  private def stopAndFenceStaleWritableEndpoint(
      remoteAddress: Address,
      endpoint: ActorRef,
      staleUid: Int): Unit = {
    dropResumableReadersForWriter(endpoint)
    context.stop(endpoint)
    endpoints.unregisterEndpoint(endpoint)
    pendingReadHandoffs
      .get(endpoint)
      .foreach(_.disassociate("the existing writable association was replaced by a new incoming one", log))
    pendingReadHandoffs -= endpoint
    fenceStaleUid(remoteAddress, staleUid)
  }

  private def acceptInboundWithoutReadOnly(
      ia: InboundAssociation,
      handle: PekkoProtocolHandle,
      writerIsIdle: Boolean): Unit =
    endpoints.writableEndpointWithPolicyFor(handle.remoteAddress) match {
      case Some(Pass(ep, None)) =>
        clearPendingReadHandoffsFor(
          handle.remoteAddress,
          handle.handshakeInfo.uid,
          "the existing readOnly association was replaced by a new incoming one")
        // Idle writer will never send a GotUid or a Terminated so we need to "provoke it"
        // to get an unstash event
        if (!writerIsIdle) {
          ep ! ReliableDeliverySupervisor.IsIdle
          stashedInbound += ep -> (stashedInbound.getOrElse(ep, Vector.empty) :+ ia)
        } else
          createAndRegisterEndpoint(handle)
      case Some(Pass(ep, Some(uid))) =>
        if (handle.handshakeInfo.uid == uid) {
          if (pendingReadHandoffs
              .get(ep)
              .exists(h => h.handshakeInfo.uid == uid && h.inboundMessageDispatched.get()))
            handle.inboundMessageDispatched.set(true)
          clearPendingReadHandoffsFor(
            handle.remoteAddress,
            uid,
            "the existing writable association was replaced by a new incoming one")
          pendingReadHandoffs += ep -> handle
          ep ! EndpointWriter.StopReading(ep, self)
          ep ! ReliableDeliverySupervisor.Ungate
        } else {
          stopAndFenceStaleWritableEndpoint(handle.remoteAddress, ep, uid)
          clearPendingReadHandoffsFor(
            handle.remoteAddress,
            handle.handshakeInfo.uid,
            "the existing readOnly association was replaced by a new incoming one")
          createAndRegisterEndpoint(handle)
        }
      case _ =>
        clearPendingReadHandoffsFor(
          handle.remoteAddress,
          handle.handshakeInfo.uid,
          "the existing readOnly association was replaced by a new incoming one")
        createAndRegisterEndpoint(handle)
    }

  def handleInboundAssociation(ia: InboundAssociation, writerIsIdle: Boolean): Unit = ia match {
    case ia @ InboundAssociation(handle: PekkoProtocolHandle) =>
      if (!disassociateIfRefused(handle, "the incoming association is from a superseded remote incarnation"))
        endpoints.readOnlyEndpointFor(handle.remoteAddress) match {
          case Some((endpoint, currentUid)) if currentUid == handle.handshakeInfo.uid =>
            clearPendingReadHandoffsFor(
              handle.remoteAddress,
              handle.handshakeInfo.uid,
              "the existing readOnly association was replaced by a new incoming one")
            readOnlyEndpointHandles.get(endpoint).foreach { previousHandle =>
              handle.inboundMessageDispatched = previousHandle.inboundMessageDispatched
            }
            readOnlyEndpointHandles += endpoint -> handle
            pendingReadHandoffs += endpoint -> handle
            endpoint ! EndpointWriter.TakeOver(handle, self)
            endpoints.writableEndpointWithPolicyFor(handle.remoteAddress) match {
              case Some(Pass(ep, uidOpt)) if uidOpt.forall(_ == handle.handshakeInfo.uid) =>
                ep ! ReliableDeliverySupervisor.Ungate
              case Some(Pass(ep, Some(staleUid))) =>
                stopAndFenceStaleWritableEndpoint(handle.remoteAddress, ep, staleUid)
              case _ =>
            }
          case Some((endpoint, staleRoUid)) =>
            clearPendingReadHandoffsFor(
              handle.remoteAddress,
              handle.handshakeInfo.uid,
              "the existing readOnly association was replaced by a new incoming one")
            stopAndUnregisterReadOnlyEndpoint(endpoint)
            fenceStaleUid(handle.remoteAddress, staleRoUid)
            acceptInboundWithoutReadOnly(ia, handle, writerIsIdle)
          case None =>
            acceptInboundWithoutReadOnly(ia, handle, writerIsIdle)
        }
    case _ => // ignore
  }

  private def createAndRegisterEndpoint(handle: PekkoProtocolHandle): Unit = {
    val writing = settings.UsePassiveConnections && !endpoints.hasWritableEndpointFor(handle.remoteAddress)
    eventPublisher.notifyListeners(AssociatedEvent(handle.localAddress, handle.remoteAddress, inbound = true))

    val endpoint = createEndpoint(
      handle.remoteAddress,
      handle.localAddress,
      transportMapping(handle.localAddress),
      settings,
      Some(handle),
      writing)

    if (writing)
      endpoints.registerWritableEndpoint(handle.remoteAddress, Some(handle.handshakeInfo.uid), endpoint)
    else {
      endpoints.registerReadOnlyEndpoint(handle.remoteAddress, endpoint, handle.handshakeInfo.uid)
      readOnlyEndpointHandles += endpoint -> handle
      if (!endpoints.hasWritableEndpointFor(handle.remoteAddress))
        endpoints.removePolicy(handle.remoteAddress)
    }
  }

  private def listens: Future[Seq[(PekkoProtocolTransport, Address, Promise[AssociationEventListener])]] = {
    /*
     * Constructs chains of adapters on top of each driver as given in configuration. The resulting structure looks
     * like the following:
     *   PekkoProtocolTransport <- Adapter <- ... <- Adapter <- Driver
     *
     * The transports variable contains only the heads of each chains (the PekkoProtocolTransport instances).
     */
    val transports: Seq[PekkoProtocolTransport] = for ((fqn, adapters, config) <- settings.Transports) yield {

      val args = Seq(classOf[ExtendedActorSystem] -> context.system, classOf[Config] -> config)

      // Loads the driver -- the bottom element of the chain.
      // The chain at this point:
      //   Driver
      val driver = extendedSystem.dynamicAccess
        .createInstanceFor[Transport](fqn, args)
        .recover {

          case exception =>
            throw new IllegalArgumentException(
              s"Cannot instantiate transport [$fqn]. " +
              "Make sure it extends [org.apache.pekko.remote.transport.Transport] and has constructor with " +
              "[org.apache.pekko.actor.ExtendedActorSystem] and [com.typesafe.config.Config] parameters",
              exception)

        }
        .get

      // Iteratively decorates the bottom level driver with a list of adapters.
      // The chain at this point:
      //   Adapter <- ... <- Adapter <- Driver
      val wrappedTransport =
        adapters.map { TransportAdaptersExtension.get(context.system).getAdapterProvider }.foldLeft(driver) {
          (t: Transport, provider: TransportAdapterProvider) =>
            // The TransportAdapterProvider will wrap the given Transport and returns with a wrapped one
            provider.create(t, context.system.asInstanceOf[ExtendedActorSystem])
        }

      // Apply PekkoProtocolTransport wrapper to the end of the chain
      // The chain at this point:
      //   PekkoProtocolTransport <- Adapter <- ... <- Adapter <- Driver
      new PekkoProtocolTransport(wrappedTransport, context.system, new PekkoProtocolSettings(conf),
        PekkoPduProtobufCodec)
    }

    // Collect all transports, listen addresses and listener promises in one future
    Future.sequence(transports.map { transport =>
      transport.listen.map { case (address, listenerPromise) => (transport, address, listenerPromise) }
    })
  }

  private def acceptPendingReader(takingOverFrom: ActorRef, resumeReadingFrom: Option[ActorRef]): Boolean = {
    if (pendingReadHandoffs.contains(takingOverFrom)) {
      val handle = pendingReadHandoffs(takingOverFrom)
      pendingReadHandoffs -= takingOverFrom
      if (disassociateIfRefused(handle, "the pending association is from a superseded remote incarnation")) {
        resumeReadingFrom.foreach { writer =>
          endpoints.writableEndpointWithPolicyFor(handle.remoteAddress) match {
            case Some(Pass(`writer`, Some(uid))) if endpoints.isQuarantined(handle.remoteAddress, uid) =>
              dropResumableReadersForWriter(writer)
              endpoints.unregisterEndpoint(writer)
              context.stop(writer)
            case Some(Pass(`writer`, Some(uid))) if endpoints.isStaleUid(handle.remoteAddress, uid) =>
              dropResumableReadersForWriter(writer)
              endpoints.markAsFailed(writer, Deadline.now + settings.RetryGateClosedFor)
              context.stop(writer)
            case Some(Pass(`writer`, _)) =>
              writer ! EndpointWriter.ResumeReading
            case _ =>
          }
        }
        false
      } else if (!endpoints.hasWritableEndpointFor(handle.remoteAddress)) {
        endpoints.readOnlyEndpointFor(handle.remoteAddress).foreach {
          case (existingRo, _) => stopAndUnregisterReadOnlyEndpoint(existingRo)
        }
        readOnlyReaderResumptions -= takingOverFrom
        readOnlyEndpointHandles -= takingOverFrom
        createAndRegisterEndpoint(handle)
        true
      } else {
        eventPublisher.notifyListeners(AssociatedEvent(handle.localAddress, handle.remoteAddress, inbound = true))

        val inheritedResumableReader = readOnlyReaderResumptions.get(takingOverFrom).filter { resumable =>
          resumableReaderMatchesHandle(resumable, readOnlyEndpoint = takingOverFrom, handle = handle) &&
          (endpoints.writableEndpointWithPolicyFor(handle.remoteAddress) match {
            case Some(Pass(activeWriter, Some(activeUid))) =>
              activeWriter == resumable.writer && activeUid == handle.handshakeInfo.uid
            case _ => false
          })
        }
        val resumableReader = resumeReadingFrom
          .filter { writer =>
            endpoints.writableEndpointWithPolicyFor(handle.remoteAddress) match {
              case Some(Pass(`writer`, uidOpt)) => uidOpt.forall(_ == handle.handshakeInfo.uid)
              case _                            => false
            }
          }
          .map(writer => ResumableReader(writer, handle.remoteAddress, handle.handshakeInfo.uid))
          .orElse(inheritedResumableReader)
        val endpoint = createEndpoint(
          handle.remoteAddress,
          handle.localAddress,
          transportMapping(handle.localAddress),
          settings,
          Some(handle),
          writing = false)
        resumableReader.foreach {
          case ResumableReader(writer, _, uid) =>
            foldPriorResumptionOwners(writer, excludeRo = None, uid, Some(handle))
        }
        endpoints.readOnlyEndpointFor(handle.remoteAddress).foreach {
          case (existingRo, _) if existingRo != endpoint => stopAndUnregisterReadOnlyEndpoint(existingRo)
          case _                                         =>
        }
        endpoints.registerReadOnlyEndpoint(handle.remoteAddress, endpoint, handle.handshakeInfo.uid)
        readOnlyReaderResumptions -= takingOverFrom
        readOnlyEndpointHandles -= takingOverFrom
        readOnlyEndpointHandles += endpoint -> handle
        resumableReader.foreach {
          case resumableReader @ ResumableReader(writer, remoteAddress, uid) =>
            readOnlyReaderResumptions += endpoint -> resumableReader
            log.debug(
              "Registered passive read handoff fallback for [{}] with UID [{}] " +
              "from writable endpoint [{}] to read-only endpoint [{}]",
              remoteAddress,
              uid,
              writer,
              endpoint)
        }
        true
      }
    } else false
  }

  private def resumeReadingIfNeeded(readOnlyEndpoint: ActorRef): Unit = {
    readOnlyReaderResumptions.get(readOnlyEndpoint).foreach {
      case resumable @ ResumableReader(writer, remoteAddress, uid) =>
        val wasDispatched = readOnlyEndpointHandles.get(readOnlyEndpoint).forall(_.inboundMessageDispatched.get())
        endpoints.writableEndpointWithPolicyFor(remoteAddress) match {
          case Some(Pass(`writer`, Some(`uid`))) =>
            pendingReadHandoffs.get(writer) match {
              case Some(pendingHandle)
                  if pendingHandle.remoteAddress == remoteAddress && pendingHandle.handshakeInfo.uid == uid =>
                if (wasDispatched)
                  pendingHandle.inboundMessageDispatched.set(true)
              case _ =>
                endpoints.readOnlyEndpointFor(remoteAddress) match {
                  case Some((activeRo, `uid`)) if activeRo != readOnlyEndpoint =>
                    readOnlyReaderResumptions += activeRo -> resumable
                    if (wasDispatched)
                      readOnlyEndpointHandles.get(activeRo).foreach(_.inboundMessageDispatched.set(true))
                  case _ =>
                    if (wasDispatched) {
                      log.warning(
                        "Reconnecting outbound endpoint [{}] for [{}] with UID [{}] after passive read-only endpoint [{}] " +
                        "dispatched messages and then stopped, because resuming the original reader could violate message ordering",
                        writer,
                        remoteAddress,
                        uid,
                        readOnlyEndpoint)
                      writer ! ReliableDeliverySupervisor.Reconnect
                    } else {
                      log.info(
                        "Resuming outbound reader [{}] for [{}] with UID [{}] after passive read-only endpoint [{}] stopped",
                        writer,
                        remoteAddress,
                        uid,
                        readOnlyEndpoint)
                      writer ! EndpointWriter.ResumeReading
                    }
                }
            }
          case currentPolicy =>
            log.debug(
              "Not resuming outbound reader [{}] for [{}] with UID [{}] after passive read-only endpoint [{}] stopped",
              writer,
              remoteAddress,
              uid,
              readOnlyEndpoint)
            log.debug(
              "Current endpoint policy when skipping passive read handoff fallback for [{}] is [{}]",
              remoteAddress,
              currentPolicy)
        }
    }
    readOnlyReaderResumptions -= readOnlyEndpoint
    readOnlyEndpointHandles -= readOnlyEndpoint
  }

  private def resumableReaderMatchesHandle(
      resumableReader: ResumableReader,
      readOnlyEndpoint: ActorRef,
      handle: PekkoProtocolHandle): Boolean = {
    val ResumableReader(writer, remoteAddress, uid) = resumableReader
    val matchesCurrentHandle = remoteAddress == handle.remoteAddress && uid == handle.handshakeInfo.uid
    if (!matchesCurrentHandle && log.isDebugEnabled)
      log.debug(
        s"""Dropping passive read handoff fallback for [$remoteAddress] with UID [$uid] from writable endpoint
           |[$writer] because read-only endpoint [$readOnlyEndpoint] now handles [${handle.remoteAddress}]
           |with UID [${handle.handshakeInfo.uid}]""".stripMargin)
    matchesCurrentHandle
  }

  private def completePendingReaderTakeOver(takingOverFrom: ActorRef, withHandle: PekkoProtocolHandle): Unit = {
    if (pendingReadHandoffs.get(takingOverFrom).exists(handle => handle == withHandle)) {
      pendingReadHandoffs -= takingOverFrom
      if (disassociateIfRefused(withHandle, "the takeover association is from a superseded remote incarnation")) {
        stopAndUnregisterReadOnlyEndpoint(takingOverFrom)
      } else if (endpoints.readOnlyEndpointFor(withHandle.remoteAddress)
          .contains((takingOverFrom, withHandle.handshakeInfo.uid))) {
        // Do not publish AssociatedEvent or re-register here: takingOverFrom is already registered
        // for this (address, uid) across an in-place same-UID TakeOver, and re-registering after a
        // preempting Failed -> markAsFailed would resurrect a stopping actor and wipe probeRestoreQuarantinedUid.
        if (!readOnlyReaderResumptions
            .get(takingOverFrom)
            .forall(resumableReaderMatchesHandle(_, readOnlyEndpoint = takingOverFrom, handle = withHandle))) {
          readOnlyReaderResumptions -= takingOverFrom
        }
      }
      // Otherwise takingOverFrom was already removed (e.g. by Failed -> markAsFailed); let Terminated clean up.
    }
  }

  private def createEndpoint(
      remoteAddress: Address,
      localAddress: Address,
      transport: PekkoProtocolTransport,
      endpointSettings: RemoteSettings,
      handleOption: Option[PekkoProtocolHandle],
      writing: Boolean): ActorRef = {
    require(transportMapping contains localAddress, "Transport mapping is not defined for the address")
    // refuseUid is ignored for read-only endpoints since the UID of the remote system is already known and has passed
    // quarantine checks
    val refuseUid = endpoints.refuseUid(remoteAddress)

    if (writing)
      context.watch(
        context.actorOf(
          RARP(extendedSystem)
            .configureDispatcher(
              ReliableDeliverySupervisor.props(
                handleOption,
                localAddress,
                remoteAddress,
                refuseUid,
                transport,
                endpointSettings,
                PekkoPduProtobufCodec,
                receiveBuffers))
            .withDeploy(Deploy.local),
          "reliableEndpointWriter-" + AddressUrlEncoder(remoteAddress) + "-" + endpointId.next()))
    else
      context.watch(
        context.actorOf(
          RARP(extendedSystem)
            .configureDispatcher(
              EndpointWriter.props(
                handleOption,
                localAddress,
                remoteAddress,
                refuseUid,
                transport,
                endpointSettings,
                PekkoPduProtobufCodec,
                receiveBuffers,
                reliableDeliverySupervisor = None))
            .withDeploy(Deploy.local),
          "endpointWriter-" + AddressUrlEncoder(remoteAddress) + "-" + endpointId.next()))
  }

  private var normalShutdown = false

  override def postStop(): Unit = {
    pruneTimerCancellable.cancel()
    pendingReadHandoffs.valuesIterator.foreach(_.disassociate(AssociationHandle.Shutdown, log))

    if (!normalShutdown) {
      // Remaining running endpoints are children, so they will clean up themselves.
      // We still need to clean up any remaining transports because handles might be in mailboxes, and for example
      // Netty is not part of the actor hierarchy, so its handles will not be cleaned up if no actor is taking
      // responsibility of them (because they are sitting in a mailbox).
      log.error("Remoting system has been terminated abrubtly. Attempting to shut down transports")
      // The result of this shutdown is async, should we try to Await for a short duration?
      transportMapping.values.map(_.shutdown())
    }
  }

}
