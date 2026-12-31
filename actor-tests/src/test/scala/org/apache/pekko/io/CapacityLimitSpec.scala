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

package org.apache.pekko.io

import java.io.IOException
import java.net.{ InetAddress, InetSocketAddress, Socket, SocketAddress, SocketOption }
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.channels.spi.SelectorProvider

import scala.concurrent.Promise
import scala.util.{ Failure, Success }

import org.apache.pekko
import pekko.Done
import pekko.io.Tcp._
import pekko.testkit.SocketUtil.temporaryServerAddresses
import pekko.testkit.{ PekkoSpec, TestProbe }

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class CapacityLimitSpec extends PekkoSpec("""
    pekko.loglevel = ERROR
    pekko.io.tcp.max-channels = 4
    """) with TcpIntegrationSpecSupport {

  // Exercise the JDK channel lifecycle without allocating a socket or connecting to a peer.
  private final class ConfigurationFailingChannel(failure: IOException, closeFailure: Option[IOException] = None)
      extends SocketChannel(SelectorProvider.provider()) {
    var closeCount = 0

    override protected def implConfigureBlocking(block: Boolean): Unit = throw failure
    override protected def implCloseSelectableChannel(): Unit = {
      closeCount += 1
      closeFailure.foreach(error => throw error)
    }
    override def bind(local: SocketAddress): SocketChannel = ???
    override def connect(remote: SocketAddress): Boolean = ???
    override def finishConnect(): Boolean = ???
    override def getLocalAddress(): SocketAddress = ???
    override def getOption[T](name: SocketOption[T]): T = ???
    override def getRemoteAddress(): SocketAddress = ???
    override def isConnected(): Boolean = false
    override def isConnectionPending(): Boolean = false
    override def read(dst: ByteBuffer): Int = ???
    override def read(dsts: Array[ByteBuffer], offset: Int, length: Int): Long = ???
    override def setOption[T](name: SocketOption[T], value: T): SocketChannel = ???
    override def shutdownInput(): SocketChannel = ???
    override def shutdownOutput(): SocketChannel = ???
    override def socket(): Socket = ???
    override def supportedOptions(): java.util.Set[SocketOption[?]] = java.util.Collections.emptySet()
    override def write(src: ByteBuffer): Int = ???
    override def write(srcs: Array[ByteBuffer], offset: Int, length: Int): Long = ???
  }

  "The TCP transport implementation" should {

    "reply with CommandFailed to a Bind or Connect command if max-channels capacity has been reached" in new TestSetup(
      runClientInExtraSystem = false) {
      establishNewClientConnection()

      // we now have three channels registered: a listener, a server connection and a client connection
      // so register one more channel
      val commander = TestProbe()
      val addresses = temporaryServerAddresses(2)
      commander.send(IO(Tcp), Bind(bindHandler.ref, addresses(0)))
      commander.expectMsg(Bound(addresses(0)))

      // we are now at the configured max-channel capacity of 4

      val bindToFail = Bind(bindHandler.ref, addresses(1))
      commander.send(IO(Tcp), bindToFail)
      (commander.expectMsgType[CommandFailed].cmd should be).theSameInstanceAs(bindToFail)

      val connectToFail = Connect(endpoint)
      commander.send(IO(Tcp), connectToFail)
      (commander.expectMsgType[CommandFailed].cmd should be).theSameInstanceAs(connectToFail)
    }

    "report an observed startup failure when no channel was acquired" in {
      val commander = TestProbe()
      val connect = Connect(new InetSocketAddress(InetAddress.getLoopbackAddress, 8080))
      val termination = Promise[Done]()
      val failure = new IOException("could not open a channel")

      val thrown = intercept[IOException] {
        TcpOutgoingConnection.openChannel(throw failure, commander.ref, connect, Some(termination))
      }

      (thrown should be).theSameInstanceAs(failure)
      val reply = commander.expectMsgType[CommandFailed]
      (reply.cmd should be).theSameInstanceAs(connect)
      (reply.cause.get should be).theSameInstanceAs(failure)
      termination.future.value shouldBe Some(Success(Done))
    }

    "report an ordinary startup failure when no channel was acquired" in {
      val commander = TestProbe()
      val connect = Connect(new InetSocketAddress(InetAddress.getLoopbackAddress, 8080))
      val failure = new IOException("could not open a channel")

      val thrown = intercept[IOException] {
        TcpOutgoingConnection.openChannel(throw failure, commander.ref, connect, None)
      }

      (thrown should be).theSameInstanceAs(failure)
      val reply = commander.expectMsgType[CommandFailed]
      (reply.cmd should be).theSameInstanceAs(connect)
      (reply.cause.get should be).theSameInstanceAs(failure)
    }

    "close an acquired channel and report an ordinary blocking configuration failure" in {
      val commander = TestProbe()
      val connect = Connect(new InetSocketAddress(InetAddress.getLoopbackAddress, 8080))
      val failure = new IOException("could not configure blocking mode")
      val channel = new ConfigurationFailingChannel(failure)

      val thrown = intercept[IOException] {
        TcpOutgoingConnection.openChannel(channel, commander.ref, connect, None)
      }

      (thrown should be).theSameInstanceAs(failure)
      val reply = commander.expectMsgType[CommandFailed]
      (reply.cmd should be).theSameInstanceAs(connect)
      (reply.cause.get should be).theSameInstanceAs(failure)
      channel.isOpen shouldBe false
      channel.closeCount shouldBe 1
    }

    "leave observed cleanup unconfirmed when the channel close throws" in {
      val commander = TestProbe()
      val connect = Connect(new InetSocketAddress(InetAddress.getLoopbackAddress, 8080))
      val failure = new IOException("could not configure blocking mode")
      val closeFailure = new IOException("could not close the channel")
      val channel = new ConfigurationFailingChannel(failure, Some(closeFailure))
      val termination = Promise[Done]()

      val thrown = intercept[IOException] {
        TcpOutgoingConnection.openChannel(channel, commander.ref, connect, Some(termination))
      }

      (thrown should be).theSameInstanceAs(failure)
      val reply = commander.expectMsgType[CommandFailed]
      (reply.cmd should be).theSameInstanceAs(connect)
      (reply.cause.get should be).theSameInstanceAs(failure)
      failure.getSuppressed.toList shouldBe List(closeFailure)
      channel.isOpen shouldBe false
      channel.closeCount shouldBe 1
      termination.future.value shouldBe Some(Failure(failure))
    }

    "report an observed selector startup failure separately from unconfirmed cleanup" in {
      val commander = TestProbe()
      val connect = Connect(new InetSocketAddress(InetAddress.getLoopbackAddress, 8080))
      val termination = Promise[Done]()
      val observed = new ConnectWithTransportTermination(connect, termination)
      val cause = new IllegalStateException("could not create a worker")
      try {
        SelectionHandler.reportWorkerCreationFailure(observed, commander.ref, cause)

        val reply = commander.expectMsgType[CommandFailed]
        (reply.cmd should be).theSameInstanceAs(connect)
        (reply.cause.get should be).theSameInstanceAs(cause)
        termination.future.value shouldBe Some(Failure(cause))
      } finally system.stop(commander.ref)
    }

  }

}

// Keep this suite independent of the integration fixture and its ActorSystem and sockets.
final class SelectorCleanupOrderingSpec extends AnyWordSpec with Matchers {
  "An observed selector cleanup" should {
    "wait for deregistration even if a registration has not been delivered" in {
      val tasks = scala.collection.mutable.Queue.empty[() => Unit]
      val notifications = scala.collection.mutable.ArrayBuffer.empty[String]
      var registered = false
      var open = true

      tasks.enqueue(() => {
        registered = true
        notifications += "registered"
        ()
      })
      SelectionHandler.enqueueObservedCleanup(
        task => {
          tasks.enqueue(task)
          ()
        },
        () => {
          registered shouldBe true
          open = false
          notifications += "closed"
          ()
        },
        () => {
          open shouldBe false
          registered shouldBe false
          notifications += "observed"
          ()
        })
      // Closing alone leaves the registration present until the selector's queued pass.
      tasks.enqueue(() => {
        open shouldBe false
        registered shouldBe true
        registered = false
        notifications += "deregistered"
        ()
      })

      tasks.dequeue()()
      notifications.toVector shouldBe Vector("registered")
      tasks.dequeue()()
      notifications.toVector shouldBe Vector("registered", "closed")
      tasks.dequeue()()
      notifications.toVector shouldBe Vector("registered", "closed", "deregistered")
      tasks.dequeue()()
      notifications.toVector shouldBe Vector("registered", "closed", "deregistered", "observed")
    }
  }
}
