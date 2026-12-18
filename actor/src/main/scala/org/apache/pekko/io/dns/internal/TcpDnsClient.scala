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
@InternalApi private[pekko] class TcpDnsClient(tcp: ActorRef, ns: InetSocketAddress, answerRecipient: ActorRef)
    extends Actor
    with ActorLogging {
  import TcpDnsClient._

  // The requests that have not been answered yet. They are reported to the `answerRecipient` when the
  // connection is lost or can't be established, as nothing will answer them. While connecting, these are
  // the requests to send when the connection is established. A request whose lookup attempt has ended is
  // removed (`DropTcpRequest`), so that it doesn't stay here for as long as the connection is open.
  private var pending: Map[Short, TcpRequest] = Map.empty

  override def receive: Receive = idle

  val idle: Receive = {
    case request: TcpRequest =>
      pending = pending.updated(request.message.id, request)
      log.debug("Connecting to [{}]", ns)
      tcp ! Tcp.Connect(ns)
      context.become(connecting)
    case _: DropTcpRequest => // nothing is pending
  }

  val connecting: Receive = {
    case failure @ Tcp.CommandFailed(_: Tcp.Connect) =>
      failPendingAndThrow(s"Failed to connect to TCP DNS server at [$ns]", failure.cause)
    case _: Tcp.Connected =>
      log.debug("Connected to TCP address [{}]", ns)
      val connection = sender()
      context.become(ready(connection))
      context.watch(connection)
      connection ! Tcp.Register(self)
      // in the order they were made
      pending.values.toVector.sortBy(_.attempt).foreach(send(connection, _))
    case request: TcpRequest =>
      pending = pending.updated(request.message.id, request)
    case DropTcpRequest(request) =>
      dropPending(request)
  }

  def ready(connection: ActorRef, buffer: ByteString = ByteString.empty): Receive = {
    case request: TcpRequest =>
      pending = pending.updated(request.message.id, request)
      send(connection, request)
    case DropTcpRequest(request) =>
      dropPending(request)
    case failure @ Tcp.CommandFailed(_: Tcp.Write) =>
      failPendingAndThrow("Write failed", failure.cause)
    case Tcp.Received(newData) =>
      context.become(ready(connection, dispatchResponses(buffer ++ newData)))
    case Tcp.PeerClosed =>
      failPending(new PekkoException(s"TCP DNS server at [$ns] closed the connection before answering"))
      context.unwatch(connection)
      context.become(idle)
    case Terminated(`connection`) =>
      failPendingAndThrow("TCP connection terminated without closing (register timeout?)", None)
  }

  private def send(connection: ActorRef, request: TcpRequest): Unit = {
    val bytes = request.message.write()
    connection ! Tcp.Write(encodeLength(bytes.length) ++ bytes)
  }

  // a later lookup attempt can use the same id
  private def dropPending(request: TcpRequest): Unit = {
    val id = request.message.id
    if (pending.get(id).exists(_.attempt == request.attempt)) pending -= id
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
        if (pending.get(answer.id).exists(req => DnsClient.isFallbackQuestion(answer.questions, req.message.questions)))
          pending -= answer.id
        answerRecipient ! answer
        dispatchResponses(data.drop(responseEnd))
      }
    }
  }

  private def failPending(cause: Throwable): Unit = {
    pending.valuesIterator.foreach(request => answerRecipient ! TcpRequestFailed(request, cause))
    pending = Map.empty
  }

  private def failPendingAndThrow(message: String, cause: Option[Throwable]): Unit =
    try throwFailure(message, cause)
    catch {
      case failure: PekkoException =>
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

  /**
   * DNS over TCP prefixes each message with its length as a two byte big endian value
   * (RFC 1035 section 4.2.2).
   */
  def encodeLength(length: Int): ByteString =
    ByteString(((length >> 8) & 0xFF).toByte, (length & 0xFF).toByte)

  def decodeLength(data: ByteString): Int = data.readShortBE(0) & 0xFFFF

  def throwFailure(message: String, cause: Option[Throwable]): Unit =
    cause match {
      case None =>
        throw new PekkoException(message)
      case Some(throwable) =>
        throw new PekkoException(message, throwable)
    }
}
