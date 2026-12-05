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

import org.apache.pekko
import pekko.PekkoException
import pekko.actor.{ Actor, ActorLogging, ActorRef, Stash, Terminated }
import pekko.annotation.InternalApi
import pekko.io.Tcp
import pekko.io.dns.internal.DnsClient.{ Answer, TcpRequestFailed }
import pekko.util.ByteString

/**
 * INTERNAL API
 */
@InternalApi private[pekko] class TcpDnsClient(tcp: ActorRef, ns: InetSocketAddress, answerRecipient: ActorRef)
    extends Actor
    with ActorLogging
    with Stash {
  import TcpDnsClient._

  // The requests that have not been answered yet. They are reported to the `answerRecipient` when the
  // connection is lost or can't be established, as nothing will answer them.
  private var pending: Map[Short, Message] = Map.empty

  override def receive: Receive = idle

  val idle: Receive = {
    case msg: Message =>
      pending = pending.updated(msg.id, msg)
      stash()
      log.debug("Connecting to [{}]", ns)
      tcp ! Tcp.Connect(ns)
      context.become(connecting)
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
      unstashAll()
    case msg: Message =>
      pending = pending.updated(msg.id, msg)
      stash()
  }

  def ready(connection: ActorRef, buffer: ByteString = ByteString.empty): Receive = {
    case msg: Message =>
      pending = pending.updated(msg.id, msg)
      val bytes = msg.write()
      connection ! Tcp.Write(encodeLength(bytes.length) ++ bytes)
    case failure @ Tcp.CommandFailed(_: Tcp.Write) =>
      failPendingAndThrow("Write failed", failure.cause)
    case Tcp.Received(newData) =>
      val data = buffer ++ newData
      // TCP DNS responses are prefixed by 2 bytes encoding the length of the response
      val prefixSize = 2
      if (data.length < prefixSize)
        context.become(ready(connection, data))
      else {
        val expectedPayloadLength = decodeLength(data)
        if (data.drop(prefixSize).length < expectedPayloadLength)
          context.become(ready(connection, data))
        else {
          val answer = parseResponse(data.drop(prefixSize))
          pending -= answer.id
          answerRecipient ! answer
          context.become(ready(connection, ByteString.empty))
          if (data.length > prefixSize + expectedPayloadLength) {
            self ! Tcp.Received(data.drop(prefixSize + expectedPayloadLength))
          }
        }
      }
    case Tcp.PeerClosed =>
      failPending(new PekkoException(s"TCP DNS server at [$ns] closed the connection before answering"))
      context.unwatch(connection)
      context.become(idle)
    case Terminated(`connection`) =>
      failPendingAndThrow("TCP connection terminated without closing (register timeout?)", None)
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
    Answer(msg.id, recs, additionalRecs)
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
