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

package org.apache.pekko.remote.transport.netty

import java.net.InetSocketAddress

import scala.annotation.nowarn
import scala.collection.immutable
import scala.concurrent.{ Future, Promise }

import org.apache.pekko
import pekko.actor.Address
import pekko.event.LoggingAdapter
import pekko.remote.transport.AssociationHandle
import pekko.remote.transport.AssociationHandle.{ Disassociated, HandleEvent, HandleEventListener, InboundPayload }
import pekko.remote.transport.Transport.AssociationEventListener
import pekko.util.ByteString

import io.netty.buffer.{ ByteBuf, ByteBufUtil, Unpooled }
import io.netty.channel.{ Channel, ChannelHandlerContext }
import io.netty.util.AttributeKey

private[remote] object TcpHandlers {
  private val LISTENER = AttributeKey.valueOf[HandleEventListener]("listener")

  // Events of a channel that has no listener yet, only accessed from the event loop of the channel
  private val PENDING_EVENTS = AttributeKey.valueOf[immutable.Queue[HandleEvent]]("pending-events")
}

/**
 * INTERNAL API
 */
@nowarn("msg=deprecated")
private[remote] trait TcpHandlers extends CommonHandlers {
  protected def log: LoggingAdapter
  import TcpHandlers._

  override def registerListener(
      channel: Channel,
      listener: HandleEventListener,
      remoteSocketAddress: InetSocketAddress): Unit =
    // on the event loop, so that no event can overtake the pending ones
    channel.eventLoop().execute { () =>
      channel.attr(LISTENER).set(listener)
      val pendingEvents = channel.attr(PENDING_EVENTS).getAndSet(null)
      if (pendingEvents ne null) pendingEvents.foreach(listener.notify)
    }

  override def createHandle(channel: Channel, localAddress: Address, remoteAddress: Address): AssociationHandle =
    new TcpAssociationHandle(localAddress, remoteAddress, transport, channel)

  override def onDisconnect(ctx: ChannelHandlerContext): Unit = {
    notifyListener(ctx.channel(), Disassociated(AssociationHandle.Unknown))
    log.debug("Remote connection to [{}] was disconnected.", ctx.channel().remoteAddress())
  }

  override def onMessage(ctx: ChannelHandlerContext, msg: ByteBuf): Unit = {
    val bytes: Array[Byte] = ByteBufUtil.getBytes(msg)
    if (bytes.length > 0) notifyListener(ctx.channel(), InboundPayload(ByteString(bytes)))
  }

  override def onException(ctx: ChannelHandlerContext, e: Throwable): Unit = {
    notifyListener(ctx.channel(), Disassociated(AssociationHandle.Unknown))
    log.warning("Remote connection to [{}] failed with {}", ctx.channel().remoteAddress(), e.getCause)
    ctx.channel().close() // No graceful close here
  }

  /**
   * Auto-read is off until a listener is registered, but the `SslHandler` still reads from the channel for the TLS
   * handshake. The data that it reads can already include the first messages of the remote system, therefore events
   * are kept until there is a listener for them. Not much can pile up, because the `SslHandler` stops reading as soon
   * as the handshake is done and a message has been passed on.
   */
  private def notifyListener(channel: Channel, event: HandleEvent): Unit = {
    val listener = channel.attr(LISTENER).get()
    if (listener ne null) {
      listener.notify(event)
    } else {
      val pendingEvents = channel.attr(PENDING_EVENTS)
      val events = pendingEvents.get()
      pendingEvents.set((if (events ne null) events else immutable.Queue.empty[HandleEvent]).enqueue(event))
    }
  }
}

/**
 * INTERNAL API
 */
@nowarn("msg=deprecated")
private[remote] class TcpServerHandler(
    _transport: NettyTransport,
    _associationListenerFuture: Future[AssociationEventListener],
    val log: LoggingAdapter)
    extends ServerHandler(_transport, _associationListenerFuture)
    with TcpHandlers {

  override def onConnect(ctx: ChannelHandlerContext): Unit =
    initInbound(ctx.channel(), ctx.channel().remoteAddress())

}

/**
 * INTERNAL API
 */
@nowarn("msg=deprecated")
private[remote] class TcpClientHandler(_transport: NettyTransport, remoteAddress: Address, val log: LoggingAdapter)
    extends ClientHandler(_transport, remoteAddress)
    with TcpHandlers {

  override def onConnect(ctx: ChannelHandlerContext): Unit =
    initOutbound(ctx.channel(), ctx.channel().remoteAddress())

}

/**
 * INTERNAL API
 */
@nowarn("msg=deprecated")
private[remote] class TcpAssociationHandle(
    val localAddress: Address,
    val remoteAddress: Address,
    val transport: NettyTransport,
    private val channel: Channel)
    extends AssociationHandle {
  import transport.executionContext

  override val readHandlerPromise: Promise[HandleEventListener] = Promise()

  override def write(payload: ByteString): Boolean =
    if (channel.isWritable && channel.isOpen) {
      channel.writeAndFlush(Unpooled.wrappedBuffer(payload.asByteBuffer))
      true
    } else false

  override def disassociate(reason: String, log: LoggingAdapter): Unit = {
    super.disassociate(reason, log)
    NettyTransport.gracefulClose(channel)
  }
}
