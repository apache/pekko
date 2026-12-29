/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2018-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.io.dns.internal

import java.net.{ InetAddress, InetSocketAddress }

import scala.annotation.nowarn
import scala.collection.{ immutable => im }
import scala.concurrent.duration._
import scala.util.Try

import org.apache.pekko
import pekko.actor.Status.Failure
import pekko.actor.{ Actor, ActorLogging, ActorRef, NoSerializationVerificationNeeded, Props, Stash }
import pekko.annotation.InternalApi
import pekko.event.{ LogMarker, Logging }
import pekko.io.dns.{ RecordClass, RecordType, ResourceRecord }
import pekko.io.{ IO, Tcp, Udp }
import pekko.pattern.{ BackoffOpts, BackoffSupervisor }

/**
 * INTERNAL API
 */
@InternalApi private[pekko] object DnsClient {
  sealed trait DnsQuestion {
    def id: Short
    def name: String
    def withId(newId: Short): DnsQuestion = {
      this match {
        case SrvQuestion(_, name) => SrvQuestion(newId, name)
        case Question4(_, name)   => Question4(newId, name)
        case Question6(_, name)   => Question6(newId, name)
      }
    }
  }
  final case class SrvQuestion(id: Short, name: String) extends DnsQuestion
  final case class Question4(id: Short, name: String) extends DnsQuestion
  final case class Question6(id: Short, name: String) extends DnsQuestion
  sealed trait DnsAnswer extends NoSerializationVerificationNeeded {
    def id: Short
    def rrs: im.Seq[ResourceRecord]
    def additionalRecs: im.Seq[ResourceRecord]
  }

  final case class UdpDnsAnswer(id: Short, rrs: im.Seq[ResourceRecord], additionalRecs: im.Seq[ResourceRecord] = Nil)
      extends DnsAnswer

  final case class TcpDnsAnswer(
      id: Short,
      rrs: im.Seq[ResourceRecord],
      additionalRecs: im.Seq[ResourceRecord] = Nil,
      questions: im.Seq[Question] = Nil)
      extends DnsAnswer

  // Some DNS servers omit the question section (QDCOUNT = 0) in truncated or error replies.
  private[internal] def isFallbackQuestion(actual: Seq[Question], expected: Seq[Question]): Boolean =
    actual.isEmpty || isSameQuestionIgnoringAsciiCase(actual, expected)

  private def isSameQuestionIgnoringAsciiCase(actual: Question, expected: Seq[Question]): Boolean =
    expected.lengthCompare(1) == 0 && isSameSingleQuestionIgnoringAsciiCase(actual, expected.head)

  private def isSameQuestionIgnoringAsciiCase(actual: Seq[Question], expected: Seq[Question]): Boolean =
    if (actual.lengthCompare(1) == 0 && expected.lengthCompare(1) == 0) {
      isSameSingleQuestionIgnoringAsciiCase(actual.head, expected.head)
    } else {
      actual.size == expected.size &&
      actual.map(canonicalQuestionKey).toList.sorted == expected.map(canonicalQuestionKey).toList.sorted
    }

  private def isSameSingleQuestionIgnoringAsciiCase(q1: Question, q2: Question): Boolean =
    q1.qType == q2.qType && q1.qClass == q2.qClass && isSameDomainNameIgnoringAsciiCase(q1.name, q2.name)

  // RFC 4343, section 3: DNS labels compare ASCII letters without regard to case.
  // Query names may include an optional trailing '.' that DomainName.parse does not emit for wire names.
  private def isSameDomainNameIgnoringAsciiCase(name1: String, name2: String): Boolean = {
    val len1 = normalizedDomainNameLength(name1)
    val len2 = normalizedDomainNameLength(name2)
    len1 == len2 && {
      var i = 0
      while (i < len1 && toAsciiLower(name1.charAt(i)) == toAsciiLower(name2.charAt(i))) {
        i += 1
      }
      i == len1
    }
  }

  private def canonicalQuestionKey(q: Question): (String, Short, String, Short, String) = {
    val len = normalizedDomainNameLength(q.name)
    val sb = new java.lang.StringBuilder(len)
    var i = 0
    while (i < len) {
      sb.append(toAsciiLower(q.name.charAt(i)))
      i += 1
    }
    (sb.toString, q.qType.code, q.qType.name, q.qClass.code, q.qClass.name)
  }

  private def normalizedDomainNameLength(name: String): Int = {
    val len = name.length
    if (len > 1 && name.charAt(len - 1) == '.' && name.charAt(len - 2) != '.') len - 1 else len
  }

  private def toAsciiLower(c: Char): Char =
    if (c >= 'A' && c <= 'Z') (c + ('a' - 'A')).toChar else c

  final case class DuplicateId(id: Short) extends NoSerializationVerificationNeeded

  /**
   * A request that is handed over to the TCP client. The `attempt` identifies the lookup attempt that it
   * belongs to: a later lookup can use the same id, and even ask the same question, so the `message`
   * doesn't tell them apart.
   */
  final case class TcpRequest(attempt: Long, message: Message) extends NoSerializationVerificationNeeded

  /**
   * Sent by the TCP client for a request that will not be answered, because the connection was lost or
   * could not be established.
   */
  final case class TcpRequestFailed(request: TcpRequest, cause: Throwable) extends NoSerializationVerificationNeeded

  /**
   * Sent to the TCP client when the lookup attempt of a request that was handed over to it has ended, so
   * the TCP client doesn't need to report a failure of the request any more.
   */
  final case class DropTcpRequest(request: TcpRequest) extends NoSerializationVerificationNeeded
  final case class DropRequest(question: DnsQuestion)
  final case class Dropped(id: Short) extends NoSerializationVerificationNeeded

  /** A lookup attempt that has not ended yet. */
  private[internal] final case class InflightRequest(
      replyTo: ActorRef,
      message: Message,
      attempt: Long,
      tcpRequest: Option[TcpRequest] = None)
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] class DnsClient(ns: InetSocketAddress) extends Actor with ActorLogging with Stash {

  import DnsClient._
  import context.system

  val udp = IO(Udp)
  val tcp = IO(Tcp)

  private val securityLog = Logging.withMarker(this)

  // the requests that are not answered yet, by id
  private[internal] var inflightRequests: Map[Short, InflightRequest] = Map.empty

  // identifies a lookup attempt, an id can be used again by a later one
  private var lastAttempt = 0L

  lazy val tcpDnsClient: ActorRef = createTcpClient()

  override def preStart() = {
    udp ! Udp.Bind(self, new InetSocketAddress(InetAddress.getByAddress(Array.ofDim(4)), 0))
  }

  def receive: Receive = {
    case Udp.Bound(local) =>
      log.debug("Bound to UDP address [{}]", local)
      context.become(ready(sender()))
      unstashAll()
    case _: Question4 =>
      stash()
    case _: Question6 =>
      stash()
    case _: SrvQuestion =>
      stash()
  }

  private def message(name: String, id: Short, recordType: RecordType): Message = {
    Message(id, MessageFlags(), im.Seq(Question(name, recordType, RecordClass.IN)))
  }

  /**
   * Silent to allow map update syntax
   */
  @nowarn()
  def ready(socket: ActorRef): Receive = {
    case DropRequest(msg) =>
      inflightRequests.get(msg.id) match {
        case Some(request) =>
          val q = question(msg)
          if (isSameQuestionIgnoringAsciiCase(q, request.message.questions)) {
            log.debug("Dropping request [{}]", msg.id)
            removeInflightRequest(msg.id, request)
            sender() ! Dropped(msg.id)
          } else {
            log.warning("Cannot drop inflight DNS request the question [{}] does not match [{}]",
              q,
              request.message.questions.mkString(","))
          }
        case None =>
          sender() ! Dropped(msg.id)
      }

    case Question4(id, name) =>
      log.debug("Resolving [{}] (A)", name)
      val msg = message(name, id, RecordType.A)
      newInflightRequests(msg, sender()) {
        log.debug("Message [{}] to [{}]: [{}]", id, ns, msg)
        socket ! Udp.Send(msg.write(), ns)
      }

    case Question6(id, name) =>
      log.debug("Resolving [{}] (AAAA)", name)
      val msg = message(name, id, RecordType.AAAA)
      newInflightRequests(msg, sender()) {
        log.debug("Message [{}] to [{}]: [{}]", id, ns, msg)
        socket ! Udp.Send(msg.write(), ns)
      }

    case SrvQuestion(id, name) =>
      log.debug("Resolving [{}] (SRV)", name)
      val msg = message(name, id, RecordType.SRV)
      newInflightRequests(msg, sender()) {
        log.debug("Message [{}] to [{}]: [{}]", id, ns, msg)
        socket ! Udp.Send(msg.write(), ns)
      }

    case Udp.CommandFailed(cmd) =>
      log.debug("Command failed [{}]", cmd)
      cmd match {
        case send: Udp.Send =>
          // best effort, don't throw
          Try {
            val msg = Message.parse(send.payload)
            inflightRequests.get(msg.id).foreach {
              case request if request.tcpRequest.isDefined =>
                log.debug("Ignoring UDP send failure after TCP fallback for id {}", msg.id)
              case request if isSameQuestionIgnoringAsciiCase(msg.questions, request.message.questions) =>
                request.replyTo ! Failure(new RuntimeException("Send failed to nameserver"))
                removeInflightRequest(msg.id, request)
              case request =>
                log.warning("Cannot command failed question [{}] does not match [{}]",
                  msg.questions.mkString(","),
                  request.message.questions.mkString(","))
            }
          }
        case _ =>
          log.warning("Dns client failed to send {}", cmd)
      }
    case Udp.Received(_, remote) if !isExpectedRemote(remote) =>
      securityLog.warning(
        LogMarker.Security,
        "Ignoring DNS response from [{}], expected [{}]",
        remote,
        ns)

    case Udp.Received(data, remote) =>
      log.debug("Received message from [{}]: [{}]", remote, data)
      val msg = Message.parse(data)
      log.debug("Decoded UDP DNS response [{}]", msg)

      if (msg.flags.isTruncated) {
        inflightRequests.get(msg.id) match {
          case Some(InflightRequest(_, _, _, Some(_))) =>
            log.debug("Request [{}] has already been handed over to the TCP client", msg.id)
          case Some(request) if isFallbackQuestion(msg.questions, request.message.questions) =>
            log.debug("DNS response truncated, falling back to TCP")
            val tcpRequest = TcpRequest(request.attempt, request.message)
            inflightRequests += (msg.id -> request.copy(tcpRequest = Some(tcpRequest)))
            tcpDnsClient ! tcpRequest
          case Some(request) =>
            log.warning(
              "Unexpected truncated DNS response id {} question [{}] does not match question asked [{}]",
              msg.id,
              msg.questions.mkString(","),
              request.message.questions.mkString(","))
          case _ =>
            log.debug("Client for id {} not found. Discarding unsuccessful response.", msg.id)
        }
      } else {
        inflightRequests.get(msg.id) match {
          case Some(request) if !isSameQuestionIgnoringAsciiCase(msg.questions, request.message.questions) =>
            log.warning(
              "Unexpected DNS response id {} question [{}] does not match question asked [{}]",
              msg.id,
              msg.questions.mkString(","),
              request.message.questions.mkString(","))
          case Some(request) =>
            if (log.isDebugEnabled) {
              log.debug("DNS response id {} has response code {}: question [{}]",
                msg.id,
                msg.flags.responseCode,
                msg.questions.mkString(","))
            }
            val (recs, additionalRecs) =
              if (msg.flags.responseCode == ResponseCode.SUCCESS) (msg.answerRecs, msg.additionalRecs) else (Nil, Nil)
            // Answered right away and not with a message to self: a TcpRequestFailed for this lookup that
            // is already in the mailbox would be handled first, and fail the lookup that has been answered.
            answerInflightRequest(request, UdpDnsAnswer(msg.id, recs, additionalRecs))
          case None =>
            log.warning("Unexpected DNS response invalid id {}", msg.id)
        }
      }
    case answer: TcpDnsAnswer =>
      inflightRequests.get(answer.id) match {
        case Some(request)
            if request.tcpRequest.isDefined &&
            isFallbackQuestion(answer.questions, request.message.questions) =>
          // Intentionally does not compare `attempt`: unlike a failure, a late TCP answer from an earlier
          // lookup that asked the same question is still a valid answer. Completing via `answerInflightRequest`
          // still sends `DropTcpRequest` in case that late answer reached `TcpDnsClient` before the newer
          // `TcpRequest` did; when already removed by `dispatchResponses`, `dropPending` ignores it.
          answerInflightRequest(request, answer)
        case Some(request) if request.tcpRequest.isDefined =>
          log.warning(
            "Unexpected TCP DNS response id {} question [{}] does not match question asked [{}]",
            answer.id,
            answer.questions.mkString(","),
            request.message.questions.mkString(","))
        case Some(_) =>
          log.debug("No TCP request for id {}. Discarding answer.", answer.id)
        case None =>
          log.debug("Client for id {} not found. Discarding answer.", answer.id)
      }
    case TcpRequestFailed(request, cause) =>
      failTcpRequest(request, cause)
    case request: TcpRequest =>
      // a request to the TCP client, returned by its supervisor while the client is stopped after a failure
      failTcpRequest(request, new RuntimeException("TCP client is restarting after a failure"))
    case _: DropTcpRequest =>
    // returned by the supervisor of the TCP client as well, the stopped client has no requests to drop
    case Udp.Unbind  => socket ! Udp.Unbind
    case Udp.Unbound => context.stop(self)
  }

  private def answerInflightRequest(request: InflightRequest, response: DnsAnswer): Unit = {
    request.replyTo ! response
    removeInflightRequest(response.id, request)
  }

  private def removeInflightRequest(id: Short, request: InflightRequest): Unit = {
    inflightRequests -= id
    request.tcpRequest.foreach(tcpRequest => tcpDnsClient ! DropTcpRequest(tcpRequest))
  }

  // Fails the requester right away, it would otherwise wait for its timeout as nothing will answer the request.
  private def failTcpRequest(request: TcpRequest, cause: Throwable): Unit = {
    val id = request.message.id
    inflightRequests.get(id) match {
      // only the lookup attempt that the request was sent for, not a later one that got the same id,
      // whatever it asks
      case Some(inflight) if inflight.attempt == request.attempt =>
        log.debug("TCP request [{}] to [{}] failed: {}", id, ns, cause.getMessage)
        inflight.replyTo ! Failure(
          new RuntimeException(s"TCP request to nameserver failed: ${cause.getMessage}", cause))
        // the TCP client has already removed the request
        inflightRequests -= id
      case _ =>
        log.debug("TCP request [{}] to [{}] failed, it is no longer pending", id, ns)
    }
  }

  private def newInflightRequests(msg: Message, theSender: ActorRef)(func: => Unit): Unit = {
    if (!inflightRequests.contains(msg.id)) {
      lastAttempt += 1
      inflightRequests += (msg.id -> InflightRequest(theSender, msg, lastAttempt))
      func
    } else {
      log.warning("Received duplicate message [{}] with id [{}]", msg, msg.id)
      theSender ! DuplicateId(msg.id)
    }
  }

  private def question(msg: DnsQuestion): Question =
    msg match {
      case Question4(_, name)   => Question(name, RecordType.A, RecordClass.IN)
      case Question6(_, name)   => Question(name, RecordType.AAAA, RecordClass.IN)
      case SrvQuestion(_, name) => Question(name, RecordType.SRV, RecordClass.IN)
    }

  private def isExpectedRemote(remote: InetSocketAddress): Boolean =
    remote == ns || {
      remote.getPort == ns.getPort &&
      remote.getAddress != null &&
      ns.getAddress != null &&
      remote.getAddress == ns.getAddress
    }

  def createTcpClient() = {
    context.actorOf(
      BackoffSupervisor.props(
        BackoffOpts.onFailure(
          Props(classOf[TcpDnsClient], tcp, ns, self),
          childName = "tcpDnsClient",
          minBackoff = 10.millis,
          maxBackoff = 20.seconds,
          randomFactor = 0.1)
          // requests sent while the client is stopped after a failure are returned, to be failed right away
          .withHandlerWhileStopped(self)),
      "tcpDnsClientSupervisor")
  }
}
