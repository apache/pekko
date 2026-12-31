/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2016-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.remote.artery

import scala.concurrent.Await
import scala.concurrent.duration._
import scala.util.Failure
import scala.util.Success

import org.apache.pekko
import pekko.Done
import pekko.actor._
import pekko.remote.RARP
import pekko.remote.UniqueAddress
import pekko.stream.StreamTcpException
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.Source
import pekko.testkit.ImplicitSender
import pekko.testkit.TestActors
import pekko.util.OptionVal

import org.scalatest.{ Outcome, Pending }

import com.typesafe.config.ConfigFactory

object HandshakeRetrySpec {
  val commonConfig = ConfigFactory.parseString(s"""
     pekko.remote.artery.advanced.handshake-timeout = 10s
     pekko.remote.artery.advanced.aeron.image-liveness-timeout = 7s
  """).withFallback(ArterySpecSupport.defaultConfig)

  def tcpBackoffConfig(transport: String) = ConfigFactory.parseString(s"""
     pekko.remote.artery.transport = $transport
     pekko.remote.artery.advanced.handshake-timeout = 10s
     # only used when a system property overrides the transport with aeron-udp
     pekko.remote.artery.advanced.aeron.image-liveness-timeout = 7s
     pekko.remote.artery.advanced.handshake-retry-interval = 100ms
     pekko.remote.artery.advanced.outbound-restart-backoff = 100ms
  """).withFallback(ArterySpecSupport.defaultConfig)

}

class HandshakeRetrySpec extends ArteryMultiNodeSpec(HandshakeRetrySpec.commonConfig) with ImplicitSender {

  val portB = freePort()

  "Artery handshake" must {

    "be retried during handshake-timeout (no message loss)" in {
      // Target the remote /user guardian for the buffered pre-startup message: LocalActorRefProvider.init
      // registers /user synchronously before RemoteActorRefProvider.init starts Artery's inbound transport,
      // whereas systemB.actorOf(..., "echo") runs after newRemoteSystem returns and can race with a
      // handshake retry, dead-lettering the buffered message on systemB.
      val userSel = system.actorSelection(s"pekko://systemB@localhost:$portB/user")
      userSel ! Identify("hello")
      expectNoMessage(1.second)

      val systemB =
        newRemoteSystem(name = Some("systemB"), extraConfig = Some(s"pekko.remote.artery.canonical.port = $portB"))

      // The first message is buffered while the outbound handshake is retried and is only
      // delivered once the handshake completes, which can take up to handshake-timeout (10s).
      // The default expect timeout is too tight under CI load, so wait well beyond it.
      val userIdentity = expectMsgType[ActorIdentity](15.seconds)
      userIdentity.correlationId should ===("hello")
      userIdentity.ref.map(_.path) should ===(Some(rootActorPath(systemB) / "user"))

      systemB.actorOf(TestActors.echoActorProps, "echo")
      val sel = system.actorSelection(s"pekko://systemB@localhost:$portB/user/echo")
      sel ! Identify(None)
      val remoteRef = expectMsgType[ActorIdentity].ref.get

      remoteRef ! "ping"
      expectMsg("ping")
    }

  }

}

abstract class AbstractHandshakeRetryTcpBackoffSpec(transportName: String)
    extends ArteryMultiNodeSpec(HandshakeRetrySpec.tcpBackoffConfig(transportName))
    with ImplicitSender {

  // These tests are about TCP connection failures. A system property can override the transport of this spec,
  // as in the nightly Aeron tests.
  override protected def withFixture(test: NoArgTest): Outcome =
    if (ArteryMultiNodeSpec.arteryUdpEnabled(system.settings.config)) {
      info(s"${getClass.getName} is only enabled for the TCP based transports")
      Pending
    } else
      super.withFixture(test)

  s"Artery $transportName outbound handshake" must {

    "keep retrying across more than 3 connect failures during handshake-timeout without message loss" in {
      val portB = freePort()
      val userSel = system.actorSelection(s"pekko://systemB@localhost:$portB/user")
      userSel ! Identify("hello-after-retries")
      // With outbound-restart-backoff = 100ms and handshake-retry-interval = 100ms,
      // 4 consecutive TCP ConnectException attempts occur in ~0.75s..1.1s.
      // Waiting 1.5s ensures more than 3 TCP restarts happen well inside handshake-timeout (10s).
      expectNoMessage(1500.millis)

      val systemB =
        newRemoteSystem(name = Some("systemB"), extraConfig = Some(s"pekko.remote.artery.canonical.port = $portB"))

      val userIdentity = expectMsgType[ActorIdentity](10.seconds)
      userIdentity.correlationId should ===("hello-after-retries")
      userIdentity.ref.map(_.path) should ===(Some(rootActorPath(systemB) / "user"))
    }

    "still stop ordinary TCP stream after 3 consecutive connect failures once handshake completed" in {
      val deadPort = freePort()
      val transport = RARP(system).provider.transport.asInstanceOf[ArteryTransport]
      val remoteAddress = Address("pekko", "deadSystem", "localhost", deadPort)
      val outboundContext =
        new TestOutboundContext(transport.localAddress, remoteAddress, new TestControlMessageSubject)
      outboundContext.associationState.completeUniqueRemoteAddress(UniqueAddress(remoteAddress, 42L))

      val (tick, (_, completed)) = Source
        .tick(20.millis, 20.millis, ())
        .map(_ => OutboundEnvelope(OptionVal.None, "ping", OptionVal.None))
        .toMat(transport.outbound(outboundContext))(Keep.both)
        .run()

      try {
        Await.result(completed.transform(Success(_))(system.dispatcher), 10.seconds) match {
          case Failure(ex)   => ex shouldBe a[StreamTcpException]
          case Success(Done) =>
            // TLS-TCP with IgnoreComplete can turn ConnectException into clean stream completion.
            transport.settings.Transport should ===(ArterySettings.TlsTcp)
        }
      } finally tick.cancel()
    }

    "stop ordinary TCP stream after 3 connect failures even when messages arrive slower than outbound-restart-backoff" in {
      val deadPort = freePort()
      val transport = RARP(system).provider.transport.asInstanceOf[ArteryTransport]
      val remoteAddress = Address("pekko", "deadSlowSystem", "localhost", deadPort)
      val outboundContext =
        new TestOutboundContext(transport.localAddress, remoteAddress, new TestControlMessageSubject)
      outboundContext.associationState.completeUniqueRemoteAddress(UniqueAddress(remoteAddress, 43L))

      // 250ms tick exceeds outbound-restart-backoff (100ms), exercising idle Flow.lazyFlow gaps between retries.
      val (tick, (_, completed)) = Source
        .tick(0.millis, 250.millis, ())
        .map(_ => OutboundEnvelope(OptionVal.None, "slow-ping", OptionVal.None))
        .toMat(transport.outbound(outboundContext))(Keep.both)
        .run()

      try {
        Await.result(completed.transform(Success(_))(system.dispatcher), 10.seconds) match {
          case Failure(ex)   => ex shouldBe a[StreamTcpException]
          case Success(Done) =>
            transport.settings.Transport should ===(ArterySettings.TlsTcp)
        }
      } finally tick.cancel()
    }

    "stop ordinary TCP stream after 3 restarts when the peer accepts and then closes each connection" in {
      val server = new java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("localhost"))
      val accepted = new java.util.concurrent.atomic.AtomicInteger(0)
      val acceptor = new Thread(() =>
        try
          while (true) {
            val socket = server.accept()
            accepted.incrementAndGet()
            socket.close()
          }
        catch { case _: java.io.IOException => () })
      acceptor.setDaemon(true)
      acceptor.start()
      try {
        // Use a 500ms backoff window so connect->close latency stays well below the reset deadline under CI load.
        val clientSystem =
          newRemoteSystem(extraConfig = Some("pekko.remote.artery.advanced.outbound-restart-backoff = 500ms"))
        val transport = RARP(clientSystem).provider.transport.asInstanceOf[ArteryTransport]
        val remoteAddress = Address("pekko", "closingSystem", "localhost", server.getLocalPort)
        val outboundContext =
          new TestOutboundContext(transport.localAddress, remoteAddress, new TestControlMessageSubject)
        outboundContext.associationState.completeUniqueRemoteAddress(UniqueAddress(remoteAddress, 44L))

        val (tick, (_, completed)) = Source
          .tick(20.millis, 20.millis, ())
          .map(_ => OutboundEnvelope(OptionVal.None, "ping", OptionVal.None))
          .toMat(transport.outbound(outboundContext))(Keep.both)
          .run()(pekko.stream.SystemMaterializer(clientSystem).materializer)

        try {
          // Only termination matters: it can be a clean completion or a connection reset.
          Await.ready(completed, 15.seconds)
          accepted.get() should ===(4)
        } finally tick.cancel()
      } finally {
        server.close()
        acceptor.join(5000)
      }
    }

  }

}

class HandshakeRetryTcpBackoffSpec extends AbstractHandshakeRetryTcpBackoffSpec("tcp")

class HandshakeRetryTlsTcpBackoffSpec extends AbstractHandshakeRetryTcpBackoffSpec("tls-tcp")
