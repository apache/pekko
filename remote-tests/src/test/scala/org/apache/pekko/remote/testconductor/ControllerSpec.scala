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

package org.apache.pekko.remote.testconductor

import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

import org.apache.pekko
import pekko.actor.{ AddressFromURIString, PoisonPill, Props, Status }
import pekko.remote.testconductor.Controller.NodeInfo
import pekko.remote.transport.ThrottlerTransportAdapter.{ Direction, SetThrottle, TokenBucket }
import pekko.testkit.ImplicitSender
import pekko.testkit.PekkoSpec

object ControllerSpec {
  val config = """
    pekko.testconductor.barrier-timeout = 5s
    pekko.actor.provider = remote
    pekko.remote.artery.enabled = on
    pekko.remote.artery.canonical.hostname = "127.0.0.1"
    pekko.remote.artery.canonical.port = 0
    pekko.remote.artery.advanced.test-mode = on
    pekko.actor.debug.fsm = on
    pekko.actor.debug.lifecycle = on
    """
}

class ControllerSpec extends PekkoSpec(ControllerSpec.config) with ImplicitSender {

  val A = RoleName("a")
  val B = RoleName("b")

  "A Controller" must {

    "publish its nodes" in {
      val c = system.actorOf(Props(classOf[Controller], 1, new InetSocketAddress(InetAddress.getLocalHost, 0)))
      c ! NodeInfo(A, AddressFromURIString("pekko://sys"), testActor)
      expectMsg(ToClient(Done))
      c ! NodeInfo(B, AddressFromURIString("pekko://sys"), testActor)
      expectMsg(ToClient(Done))
      c ! Controller.GetNodes
      expectMsgType[Iterable[RoleName]].toSet should ===(Set(A, B))
      c ! PoisonPill // clean up so network connections don't accumulate during test run
    }

    "check the player applying a rate limit, not the peer or controller" in {
      val c = system.actorOf(Props(classOf[Controller], 1, new InetSocketAddress(InetAddress.getLoopbackAddress, 0)))
      val artery = AddressFromURIString("pekko://sys@127.0.0.1:2552")
      val classic = AddressFromURIString("pekko.trttl.gremlin.tcp://sys@127.0.0.1:2553")
      try {
        c ! NodeInfo(A, artery, testActor)
        expectMsg(ToClient(Done))
        c ! NodeInfo(B, classic, testActor)
        expectMsg(ToClient(Done))

        c ! Throttle(A, B, Direction.Send, 1f)
        expectMsgType[Status.Failure].cause shouldBe a[UnsupportedOperationException]
        c ! Throttle(B, A, Direction.Send, 1f)
        expectMsg(ToClient(ThrottleMsg(artery, Direction.Send, 1f)))
      } finally c ! PoisonPill
    }

    "reject unsupported rates without disrupting Artery blackhole or pass-through commands" in {
      val tc = TestConductor(system)
      tc.startController(1, A, new InetSocketAddress(InetAddress.getLoopbackAddress, 0)).futureValue

      tc.throttle(A, A, Direction.Both, 1).failed.futureValue shouldBe a[UnsupportedOperationException]
      for (rate <- Seq(Double.MinPositiveValue, -Double.MinPositiveValue, Double.NaN, Double.MaxValue)) {
        tc.throttle(A, A, Direction.Both, rate).failed.futureValue shouldBe a[IllegalArgumentException]
      }
      tc.blackhole(A, A, Direction.Both).futureValue shouldBe Done
      tc.passThrough(A, A, Direction.Both).futureValue shouldBe Done
    }

    "report an unsupported Artery transport command as unhandled" in {
      val tc = TestConductor(system)
      val command = SetThrottle(tc.address, Direction.Send, TokenBucket(1000, 125000.0, 0L, 0))
      tc.transport.managementCommand(command).futureValue shouldBe false
    }

    "reply with the actually bound socket address" in {
      val c = system.actorOf(Props(classOf[Controller], 1, new InetSocketAddress(InetAddress.getLocalHost, 0)))
      c ! Controller.GetSockAddr
      val addr = expectMsgType[InetSocketAddress]
      addr.getPort should not be 0
      c ! PoisonPill // clean up so network connections don't accumulate during test run
    }

    "reply with failure when the conductor port cannot be bound" in {
      // Hold a non-reusable listener on the exact address the controller will use.
      val serverSocket = new ServerSocket()
      try {
        serverSocket.setReuseAddress(false)
        serverSocket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress, 0))
        val address = serverSocket.getLocalSocketAddress.asInstanceOf[InetSocketAddress]
        val c = system.actorOf(Props(classOf[Controller], 1, address))
        try {
          c ! Controller.GetSockAddr
          val failure = expectMsgType[Status.Failure]
          failure.cause shouldBe a[BindException]

          // Queries made after the failed bind must also receive the cause.
          c ! Controller.GetSockAddr
          expectMsg(failure)
        } finally c ! PoisonPill
      } finally serverSocket.close()
    }

  }

}
