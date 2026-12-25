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

import java.net.InetSocketAddress

import scala.annotation.tailrec
import scala.util.control.NonFatal

import org.apache.pekko
import pekko.PekkoException
import pekko.actor.{ Actor, ActorLogging, ActorRef, Terminated }
import pekko.annotation.InternalApi
import pekko.io.Tcp
import pekko.io.dns.internal.DnsClient.{ DropTcpRequest, TcpDnsAnswer, TcpRequest, TcpRequestFailed }
import pekko.util.ByteString

/**
 * INTERNAL API
 */
@InternalApi private[pekko] class TcpDnsClient(
    tcp: ActorRef,
    ns: InetSocketAddress,
    answerRecipient: ActorRef,
    maxPendingWrites: Int)
    extends Actor
    with ActorLogging {
  import TcpDnsClient._

  def this(tcp: ActorRef, ns: InetSocketAddress, answerRecipient: ActorRef) =
    this(tcp, ns, answerRecipient, TcpDnsClient.DefaultMaxPendingWrites)

  require(maxPendingWrites > 0, s"maxPendingWrites must be > 0, got $maxPendingWrites")

  // The requests that have not been answered yet. They are reported to the `answerRecipient` when the
  // connection is lost or can't be established, as nothing will answer them. A request whose lookup attempt
  // has ended is removed (`DropTcpRequest`), so that it doesn't stay here for as long as the connection is open.
  private var pending: Map[Short, TcpRequest] = Map.empty

  // Bounded FIFO buffer of pre-framed requests waiting to be written to the TCP socket (while connecting or
  // while an earlier `Tcp.Write` is still awaiting `WriteAck`). Every entry in `writeBuffer` is also present
  // in `pending` with the same `(id, attempt)`.
  private var writeBuffer: Vector[QueuedWrite] = Vector.empty
  private var writeInFlight: Boolean = false
  private var activeConnection: Option[ActorRef] = None

  override def receive: Receive = idle

  override def preRestart(reason: Throwable, message: Option[Any]): Unit = {
    closeActiveConnection(Tcp.Abort)
    failPending(new PekkoException(s"TCP DNS client for [$ns] restarting after failure", reason))
    super.preRestart(reason, message)
  }

  override def postStop(): Unit = {
    closeActiveConnection(Tcp.Close)
    failPending(new PekkoException(s"TCP DNS client for [$ns] stopped before answering"))
  }

  val idle: Receive = {
    case request: TcpRequest =>
      tryEncodeFrame(request).foreach { frame =>
        enqueueWrite(request, frame)
        log.debug("Connecting to [{}]", ns)
        tcp ! Tcp.Connect(ns)
        context.become(connecting)
      }
    case _: Tcp.Connected =>
      log.debug("Aborting unexpected TCP connection to [{}] received while idle", ns)
      sender() ! Tcp.Abort
    case _: DropTcpRequest       => // nothing is pending
    case WriteAck                => // ignore stale ack from a previous connection
    case _: Tcp.ConnectionClosed => // ignore late close event from a previous connection
    case _: Tcp.Received         => // ignore late data from a previous connection
  }

  val connecting: Receive = {
    case failure @ Tcp.CommandFailed(_: Tcp.Connect) =>
      failPendingAndThrow(s"Failed to connect to TCP DNS server at [$ns]", failure.cause)
    case _: Tcp.Connected =>
      log.debug("Connected to TCP address [{}]", ns)
      val connection = sender()
      activeConnection = Some(connection)
      writeInFlight = false
      context.become(ready(connection))
      context.watch(connection)
      connection ! Tcp.Register(self, keepOpenOnPeerClosed = false, useResumeWriting = false)
      sendNextBufferedWrite(connection)
    case request: TcpRequest =>
      tryEncodeFrame(request).foreach(enqueueWrite(request, _))
    case DropTcpRequest(request) =>
      dropPending(request)
    case WriteAck                => // ignore stale ack from a previous connection
    case _: Tcp.ConnectionClosed => // ignore late close event from a previous connection
    case _: Tcp.Received         => // ignore late data from a previous connection
  }

  def ready(connection: ActorRef, buffer: ByteString = ByteString.empty): Receive = {
    case request: TcpRequest =>
      tryEncodeFrame(request).foreach { frame =>
        if (!writeInFlight && writeBuffer.isEmpty) {
          pending = pending.updated(request.message.id, request)
          sendFrame(connection, frame)
        } else {
          enqueueWrite(request, frame)
        }
      }
    case WriteAck if sender() == connection =>
      writeInFlight = false
      sendNextBufferedWrite(connection)
    case WriteAck =>
    // ignore stale ack from a previous connection
    case DropTcpRequest(request) =>
      dropPending(request)
    case failure @ Tcp.CommandFailed(_: Tcp.Write) if sender() == connection =>
      closeActiveConnection(Tcp.Abort)
      failPendingAndThrow("Write failed", failure.cause)
    case _: Tcp.CommandFailed =>
    // ignore stale command failure from a previous connection
    case Tcp.Received(newData) if sender() == connection =>
      val remaining =
        try dispatchResponses(buffer ++ newData)
        catch {
          case NonFatal(e) =>
            closeActiveConnection(Tcp.Abort)
            failPendingAndThrow(s"Failed to parse TCP DNS response from [$ns]", Some(e))
        }
      context.become(ready(connection, remaining))
    case _: Tcp.Received =>
    // ignore late data from a previous connection
    case closed: Tcp.ConnectionClosed if sender() == connection =>
      val message =
        if (closed.isErrorClosed) s"TCP DNS connection to [$ns] closed due to IO error: ${closed.getErrorCause}"
        else s"TCP DNS server at [$ns] closed the connection before answering"
      failPending(new PekkoException(message))
      activeConnection = None
      context.unwatch(connection)
      context.become(idle)
    case _: Tcp.ConnectionClosed =>
    // ignore late close event from a previous connection
    case _: Tcp.Connected =>
      if (sender() != connection) {
        log.debug("Aborting unexpected extra TCP connection to [{}] received while already connected", ns)
        sender() ! Tcp.Abort
      }
    case Terminated(`connection`) =>
      activeConnection = None
      writeInFlight = false
      failPendingAndThrow("TCP connection terminated without closing (register timeout?)", None)
  }

  private def tryEncodeFrame(request: TcpRequest): Option[ByteString] = {
    val bytes = request.message.write()
    if (bytes.length > MaxFramePayloadLength) {
      answerRecipient ! TcpRequestFailed(
        request,
        new PekkoException(
          s"DNS message size [${bytes.length}] exceeds maximum TCP DNS frame size [$MaxFramePayloadLength]"))
      None
    } else {
      Some(encodeLength(bytes.length) ++ bytes)
    }
  }

  private def enqueueWrite(request: TcpRequest, frame: ByteString): Unit = {
    val id = request.message.id
    val withoutSameId =
      if (writeBuffer.exists(_.request.message.id == id)) writeBuffer.filterNot(_.request.message.id == id)
      else writeBuffer
    if (withoutSameId.size >= maxPendingWrites) {
      log.warning(
        "TCP DNS write buffer full ({}) for [{}], rejecting request [{}] (attempt {})",
        maxPendingWrites,
        ns,
        id,
        request.attempt)
      answerRecipient ! TcpRequestFailed(
        request,
        new PekkoException(s"TCP DNS write buffer full ($maxPendingWrites) for [$ns], rejecting request"))
    } else {
      writeBuffer = withoutSameId :+ QueuedWrite(request, frame)
      pending = pending.updated(id, request)
    }
  }

  private def sendFrame(connection: ActorRef, frame: ByteString): Unit = {
    writeInFlight = true
    connection ! Tcp.Write(frame, WriteAck)
  }

  private def sendNextBufferedWrite(connection: ActorRef): Unit =
    if (!writeInFlight && writeBuffer.nonEmpty) {
      val next = writeBuffer.head
      writeBuffer = writeBuffer.tail
      sendFrame(connection, next.frame)
    }

  private def closeActiveConnection(closeCommand: Tcp.CloseCommand): Unit = {
    activeConnection.foreach { conn =>
      activeConnection = None
      context.unwatch(conn)
      conn ! closeCommand
    }
    writeInFlight = false
  }

  // a later lookup attempt can use the same id
  private def dropPending(request: TcpRequest): Unit = {
    val id = request.message.id
    if (pending.get(id).exists(_.attempt == request.attempt)) {
      pending -= id
    }
    dropFromWriteBuffer(request)
  }

  private def dropFromWriteBuffer(request: TcpRequest): Unit = {
    val id = request.message.id
    if (writeBuffer.exists(w => w.request.message.id == id && w.request.attempt == request.attempt)) {
      writeBuffer = writeBuffer.filterNot(w => w.request.message.id == id && w.request.attempt == request.attempt)
    }
  }

  /**
   * Dispatches every complete response in the received data, and returns the rest, which is the start of
   * a response that is not complete yet. All of them are dispatched while handling the data they arrived
   * in, as the server can answer several requests and then close the connection (RFC 7766 section
   * 6.2.1.1): the close must only fail the requests that were really not answered.
   */
  @tailrec
  private def dispatchResponses(data: ByteString): ByteString = {
    // TCP DNS responses are prefixed by 2 bytes encoding the length of the response
    val prefixSize = 2
    if (data.length < prefixSize) data
    else {
      val responseEnd = prefixSize + decodeLength(data)
      if (data.length < responseEnd) data
      else {
        val answer = parseResponse(data.slice(prefixSize, responseEnd))
        pending.get(answer.id) match {
          case Some(req) if DnsClient.isFallbackQuestion(answer.questions, req.message.questions) =>
            pending -= answer.id
            dropFromWriteBuffer(req)
          case _ =>
        }
        answerRecipient ! answer
        dispatchResponses(data.drop(responseEnd))
      }
    }
  }

  private def failPending(cause: Throwable): Unit = {
    if (pending.nonEmpty) {
      pending.values.toVector.sortBy(_.attempt).foreach { request =>
        answerRecipient ! TcpRequestFailed(request, cause)
      }
      pending = Map.empty
    }
    writeBuffer = Vector.empty
    writeInFlight = false
  }

  private def failPendingAndThrow(message: String, cause: Option[Throwable]): Nothing = {
    val failure = cause match {
      case None            => new PekkoException(message)
      case Some(throwable) => new PekkoException(message, throwable)
    }
    failPending(failure)
    throw failure
  }

  private def parseResponse(data: ByteString) = {
    val msg = Message.parse(data)
    log.debug("Decoded TCP DNS response [{}]", msg)
    if (msg.flags.isTruncated) {
      log.warning("TCP DNS response truncated")
    }
    val (recs, additionalRecs) =
      if (msg.flags.responseCode == ResponseCode.SUCCESS) (msg.answerRecs, msg.additionalRecs) else (Nil, Nil)
    TcpDnsAnswer(msg.id, recs, additionalRecs, msg.questions)
  }
}
private[internal] object TcpDnsClient {
  // Safety cap on unwritten TCP fallback queries queued behind an in-flight write on one nameserver socket
  // (after AsyncDnsResolver deduplication and kernel socket send-buffer absorption).
  private[internal] final val DefaultMaxPendingWrites = 256
  private[internal] final val MaxFramePayloadLength = 0xFFFF

  private final case class QueuedWrite(request: TcpRequest, frame: ByteString)

  private[internal] case object WriteAck extends Tcp.Event

  /**
   * DNS over TCP prefixes each message with its length as a two byte big endian value
   * (RFC 1035 section 4.2.2).
   */
  def encodeLength(length: Int): ByteString =
    ByteString(((length >> 8) & 0xFF).toByte, (length & 0xFF).toByte)

  def decodeLength(data: ByteString): Int = data.readShortBE(0) & 0xFFFF
}
