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
import java.net.{ InetAddress, InetSocketAddress }

import scala.concurrent.Promise
import scala.util.{ Failure, Success }

import org.apache.pekko
import pekko.Done
import Tcp._
import pekko.testkit.SocketUtil.temporaryServerAddresses
import pekko.testkit.{ PekkoSpec, TestProbe }

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class CapacityLimitSpec extends PekkoSpec("""
    pekko.loglevel = ERROR
    pekko.io.tcp.max-channels = 4
    """) with TcpIntegrationSpecSupport {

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
        TcpOutgoingConnection.openObservedChannel(throw failure, commander.ref, connect, termination)
      }

      (thrown should be).theSameInstanceAs(failure)
      val reply = commander.expectMsgType[CommandFailed]
      (reply.cmd should be).theSameInstanceAs(connect)
      (reply.cause.get should be).theSameInstanceAs(failure)
      termination.future.value shouldBe Some(Success(Done))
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
