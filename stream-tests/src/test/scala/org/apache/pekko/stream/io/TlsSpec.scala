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

package org.apache.pekko.stream.io

import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.util.concurrent.TimeoutException
import javax.net.ssl._
import javax.security.auth.x500.X500Principal

import scala.concurrent.Await
import scala.concurrent.duration._
import scala.concurrent.{ Future, Promise }
import scala.util.{ Failure, Random, Success }

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import org.apache.pekko
import pekko.io.{ Tcp => IoTcp, TcpBufferPool }
import pekko.pattern.{ after => later }
import pekko.stream.TLSProtocol._
import pekko.stream._
import pekko.stream.impl.fusing.GraphStages.SimpleLinearGraphStage
import pekko.stream.impl.io.{ TlsGraphStage, TlsModule, TlsUtils }
import pekko.stream.scaladsl._
import pekko.stream.stage._
import pekko.stream.testkit._
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped
import pekko.testkit.PekkoSpec
import pekko.testkit.TestDuration
import pekko.testkit.WithLogCapturing
import pekko.util.ByteString
import pekko.{ Done, NotUsed }

object TlsSpec {

  val rnd = new Random

  // Use forward-secrecy enabled cipher suites that are supported in Java 17+
  // TLS_RSA_* cipher suites have been disabled by default in Java 17+
  val TLS12Ciphers: Set[String] = Set(
    "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
    "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384")
  val TLS13Ciphers: Set[String] = Set("TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384")

  def initWithTrust(trustPath: String, protocol: String): SSLContext = {
    val password = "changeme"

    // KeyStore.load does not close the stream it is given
    val keyStore = KeyStore.getInstance(KeyStore.getDefaultType)
    val keyStoreStream = getClass.getResourceAsStream("/keystore")
    try keyStore.load(keyStoreStream, password.toCharArray)
    finally if (keyStoreStream ne null) keyStoreStream.close()

    val trustStore = KeyStore.getInstance(KeyStore.getDefaultType)
    val trustStoreStream = getClass.getResourceAsStream(trustPath)
    try trustStore.load(trustStoreStream, password.toCharArray)
    finally if (trustStoreStream ne null) trustStoreStream.close()

    val keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
    keyManagerFactory.init(keyStore, password.toCharArray)

    val trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
    trustManagerFactory.init(trustStore)

    val context = SSLContext.getInstance(protocol)
    context.init(keyManagerFactory.getKeyManagers, trustManagerFactory.getTrustManagers, new SecureRandom)
    context
  }

  def initSslContext(protocol: String): SSLContext = initWithTrust("/truststore", protocol)

  /**
   * This is an operator that fires a TimeoutException failure 2 seconds after it was started,
   * independent of the traffic going through. The purpose is to include the last seen
   * element in the exception message to help in figuring out what went wrong.
   */
  class Timeout(duration: FiniteDuration) extends GraphStage[FlowShape[ByteString, ByteString]] {

    private val in = Inlet[ByteString]("in")
    private val out = Outlet[ByteString]("out")
    override val shape = FlowShape(in, out)

    override def createLogic(attr: Attributes) = new TimerGraphStageLogic(shape) {
      override def preStart(): Unit = scheduleOnce((), duration)

      var last: ByteString = _
      setHandler(in,
        new InHandler {
          override def onPush(): Unit = {
            last = grab(in)
            push(out, last)
          }
        })
      setHandler(out,
        new OutHandler {
          override def onPull(): Unit = pull(in)
        })
      override def onTimer(x: Any): Unit = {
        failStage(new TimeoutException(s"timeout expired, last element was $last"))
      }
    }
  }

  val configOverrides =
    """
      pekko.loglevel = DEBUG # issue 21660
      pekko.loggers = ["org.apache.pekko.testkit.SilenceAllTestEventListener"]
      pekko.actor.debug.receive=off
    """
}

class TlsSpec extends AbstractTlsSpec(useLegacyActor = true)
class TlsGraphStageSpec extends AbstractTlsSpec(useLegacyActor = false)

class TlsGraphStageWithoutTcpSpec
    extends PekkoSpec("""
      pekko.io.tcp.direct-buffer-size = 32 KiB
      pekko.io.tcp.direct-buffer-pool-limit = 1
      """) {

  "In-memory TLS" must {
    "use the configured shared pool without starting the TCP extension" in {
      system.hasExtension(IoTcp) shouldBe false
      system.hasExtension(TcpBufferPool) shouldBe false
      implicit val materializer: Materializer = SystemMaterializer(system).materializer

      val context = TlsSpec.initSslContext("TLSv1.2")
      def stage(client: Boolean, closing: TLSClosing) =
        BidiFlow.fromGraph(new TlsGraphStage(
          () => {
            val engine = context.createSSLEngine()
            engine.setUseClientMode(client)
            engine.setEnabledProtocols(Array("TLSv1.2"))
            engine
          },
          _ => Success(()),
          closing))

      val client = stage(client = true, closing = IgnoreComplete)
      val server = stage(client = false, closing = IgnoreCancel)
      val payload = ByteString("Q")
      val echo = Flow[SslTlsInbound].map {
        case SessionBytes(_, bytes) => SendBytes(bytes)
        case SessionTruncated       => fail("unexpected truncated request")
      }.take(1)
      val replies = assertAllStagesStopped {
        val result = Source.single(SendBytes(payload)).via(client.atop(server.reversed).join(echo)).runWith(Sink.seq)
        Await.result(result, 8.seconds.dilated)
      }
      replies.map {
        case SessionBytes(_, bytes) => bytes
        case SessionTruncated       => fail("unexpected truncated response")
      } shouldBe Seq(payload)

      system.hasExtension(IoTcp) shouldBe false
      system.hasExtension(TcpBufferPool) shouldBe true
      val shared = TcpBufferPool(system)
      shared.bufferSize shouldBe (32 * 1024)
      val pool = shared.bufferPool
      val first = pool.acquire()
      val second = pool.acquire()
      first.capacity() shouldBe (32 * 1024)
      second.capacity() shouldBe (32 * 1024)
      pool.release(first)
      pool.release(second)
      val reused = pool.acquire()
      val fresh = pool.acquire()
      try {
        (reused should be).theSameInstanceAs(first)
        fresh should not be theSameInstanceAs(second)
      } finally {
        pool.release(reused)
        pool.release(fresh)
      }
      (IoTcp(system).bufferPool should be).theSameInstanceAs(pool)
      system.hasExtension(IoTcp) shouldBe true
    }
  }
}

class TlsInboundHandshakeCapacitySpec extends AnyWordSpec with Matchers {
  "TLS inbound handshake capacity" must {
    "use a larger provider estimate without shrinking a sufficient buffer" in {
      val session = TlsSpec.initSslContext("TLSv1.3").createSSLEngine().getSession
      val packetSize = session.getPacketBufferSize
      val applicationSize = session.getApplicationBufferSize

      TlsUtils.inboundHandshakeCapacity(1, session)(fail("the lookup is supported"))(_.getPacketBufferSize) shouldBe
      packetSize
      TlsUtils.inboundHandshakeCapacity(1, session)(fail("the lookup is supported"))(
        _.getApplicationBufferSize) shouldBe applicationSize
      TlsUtils.inboundHandshakeCapacity(packetSize + 1, session)(fail("the lookup is supported"))(
        _.getPacketBufferSize) shouldBe (packetSize + 1)
      TlsUtils.inboundHandshakeCapacity(applicationSize, session)(fail("the lookup is supported"))(
        _.getApplicationBufferSize) shouldBe applicationSize
    }

    "keep the current capacity when the optional lookup is absent or unsupported" in {
      def unexpectedEstimate(session: SSLSession): Int = fail(s"unexpected size lookup: $session")

      TlsUtils.inboundHandshakeCapacity(64, null)(fail("a missing session is not an unsupported lookup"))(
        unexpectedEstimate) shouldBe 64
      var unsupported = false
      TlsUtils.inboundHandshakeCapacity(96, throw new UnsupportedOperationException) {
        unsupported = true
      }(unexpectedEstimate) shouldBe 96
      unsupported shouldBe true
    }
  }
}

class TlsEngineProgressBudgetSpec extends AnyWordSpec with Matchers {
  "TLS engine progress budget" must {
    "allow the documented budget of empty steps and fail on the next step" in {
      val budget = TlsGraphStage.MaxInlineEngineProgressAttempts
      val lastAllowed = (1 to budget).foldLeft(0) { (count, step) =>
        val next = TlsGraphStage.nextEmptyEngineStep(count)
        next shouldBe step
        next
      }
      val failure = intercept[IllegalStateException] {
        TlsGraphStage.nextEmptyEngineStep(lastAllowed)
      }
      failure.getMessage shouldBe "SSLEngine repeatedly completed operations without moving bytes"
    }
  }
}

class TlsTransportOutputBufferSpec extends AnyWordSpec with Matchers {
  "TLS transport output expansion" must {
    "use the provider estimate when it exceeds geometric growth" in {
      val old = ByteBuffer.allocateDirect(8)
      val capacity = TlsUtils.nextTransportOutputCapacity(old.capacity(), 24)
      val expanded = TlsUtils.expandWriteBuffer(old, capacity, ByteBuffer.allocate)
      expanded.capacity() shouldBe 24
      expanded.position() shouldBe 0
      expanded.limit() shouldBe 24
    }

    for (direct <- Seq(false, true)) {
      val kind = if (direct) "direct" else "heap"
      s"retain geometric growth and carry over only already written bytes from a $kind buffer" in {
        val old = if (direct) ByteBuffer.allocateDirect(8) else ByteBuffer.allocate(8)
        old.put(Array[Byte](1, 2, 3))
        val capacity = TlsUtils.nextTransportOutputCapacity(old.capacity(), 9)
        val expanded = TlsUtils.expandWriteBuffer(old, capacity, ByteBuffer.allocate)
        expanded.capacity() shouldBe 16
        expanded.isDirect shouldBe false
        expanded.position() shouldBe 3
        expanded.put(Array[Byte](4, 5))
        expanded.flip()
        val bytes = new Array[Byte](expanded.remaining())
        expanded.get(bytes)
        bytes.toList shouldBe List[Byte](1, 2, 3, 4, 5)
      }
    }

    "reject capacity arithmetic overflow before allocating" in {
      val ex = intercept[IllegalStateException] {
        TlsUtils.nextTransportOutputCapacity(
          Int.MaxValue / 2 + 1,
          fail("the provider estimate isn't needed when capacity cannot be doubled"))
      }
      ex.getMessage should include("Cannot grow TLS transport output buffer")
    }
  }
}

abstract class AbstractTlsSpec(useLegacyActor: Boolean)
    extends StreamSpec(TlsSpec.configOverrides)
    with WithLogCapturing {
  import GraphDSL.Implicits._
  import TlsSpec._
  import system.dispatcher

  /**
   * Build a TLS BidiFlow without going through the global TLS engine setting so
   * each subclass can independently exercise the legacy actor path or the GraphStage path
   * within the same JVM.
   */
  protected def tlsBidi(
      createSSLEngine: () => SSLEngine,
      verifySession: SSLSession => scala.util.Try[Unit] = _ => Success(()),
      closing: TLSClosing): BidiFlow[SslTlsOutbound, ByteString, ByteString, SslTlsInbound, NotUsed] =
    if (useLegacyActor)
      BidiFlow.fromGraph(
        TlsModule(Attributes.none, () => createSSLEngine(), verifySession, closing))
    else
      BidiFlow
        .fromGraph(new TlsGraphStage(createSSLEngine, verifySession, closing))
        .withAttributes(TlsGraphStage.StreamTlsAttributes)

  s"SslTls (${if (useLegacyActor) "legacy actor path" else "GraphStage path"})" must {
    "work for TLSv1.2" must { workFor("TLSv1.2", TLS12Ciphers) }

    "work for TLSv1.3" must { workFor("TLSv1.3", TLS13Ciphers) }

    def workFor(protocol: String, ciphers: Set[String]): Unit = {
      val sslContext = initSslContext(protocol)

      val debug = Flow[SslTlsInbound].map { x =>
        x match {
          case SessionTruncated   => system.log.debug(s" ----------- truncated ")
          case SessionBytes(_, b) => system.log.debug(s" ----------- (${b.size}) ${b.take(32).utf8String}")
        }
        x
      }

      def createSSLEngine(context: SSLContext, role: TLSRole): SSLEngine =
        createSSLEngine2(context, role, hostnameVerification = false, hostInfo = None)

      def createSSLEngine2(
          context: SSLContext,
          role: TLSRole,
          hostnameVerification: Boolean,
          hostInfo: Option[(String, Int)]): SSLEngine = {

        val engine = hostInfo match {
          case None =>
            if (hostnameVerification)
              throw new IllegalArgumentException("hostInfo must be defined for hostnameVerification to work.")
            context.createSSLEngine()
          case Some((hostname, port)) => context.createSSLEngine(hostname, port)
        }

        if (hostnameVerification && role == pekko.stream.Client) {
          val sslParams = sslContext.getDefaultSSLParameters
          sslParams.setEndpointIdentificationAlgorithm("HTTPS")
          engine.setSSLParameters(sslParams)
        }

        engine.setUseClientMode(role == pekko.stream.Client)
        engine.setEnabledCipherSuites(ciphers.toArray)
        engine.setEnabledProtocols(Array(protocol))

        engine
      }

      def clientTls(closing: TLSClosing) =
        tlsBidi(() => createSSLEngine(sslContext, Client), closing = closing)

      def badClientTls(closing: TLSClosing) =
        tlsBidi(() => createSSLEngine(initWithTrust("/badtruststore", protocol), Client), closing = closing)

      def serverTls(closing: TLSClosing) =
        tlsBidi(() => createSSLEngine(sslContext, Server), closing = closing)

      trait Named {
        def name: String =
          getClass.getName.reverse.dropWhile(c => "$0123456789".indexOf(c) != -1).takeWhile(_ != '$').reverse
      }

      trait CommunicationSetup extends Named {
        def decorateFlow(
            leftClosing: TLSClosing,
            rightClosing: TLSClosing,
            rhs: Flow[SslTlsInbound, SslTlsOutbound, Any]): Flow[SslTlsOutbound, SslTlsInbound, NotUsed]
        def cleanup(): Unit = ()
      }

      object ClientInitiates extends CommunicationSetup {
        def decorateFlow(
            leftClosing: TLSClosing,
            rightClosing: TLSClosing,
            rhs: Flow[SslTlsInbound, SslTlsOutbound, Any]) =
          clientTls(leftClosing).atop(serverTls(rightClosing).reversed).join(rhs)
      }

      object ServerInitiates extends CommunicationSetup {
        def decorateFlow(
            leftClosing: TLSClosing,
            rightClosing: TLSClosing,
            rhs: Flow[SslTlsInbound, SslTlsOutbound, Any]) =
          serverTls(leftClosing).atop(clientTls(rightClosing).reversed).join(rhs)
      }

      def server(flow: Flow[ByteString, ByteString, Any]) = {
        val server = Tcp(system).bind("localhost", 0).to(Sink.foreach(c => c.flow.join(flow).run())).run()
        Await.result(server, 2.seconds)
      }

      object ClientInitiatesViaTcp extends CommunicationSetup {
        var binding: Tcp.ServerBinding = null
        def decorateFlow(
            leftClosing: TLSClosing,
            rightClosing: TLSClosing,
            rhs: Flow[SslTlsInbound, SslTlsOutbound, Any]) = {
          binding = server(serverTls(rightClosing).reversed.join(rhs))
          clientTls(leftClosing).join(Tcp(system).outgoingConnection(binding.localAddress))
        }
        override def cleanup(): Unit = binding.unbind()
      }

      object ServerInitiatesViaTcp extends CommunicationSetup {
        var binding: Tcp.ServerBinding = null
        def decorateFlow(
            leftClosing: TLSClosing,
            rightClosing: TLSClosing,
            rhs: Flow[SslTlsInbound, SslTlsOutbound, Any]) = {
          binding = server(clientTls(rightClosing).reversed.join(rhs))
          serverTls(leftClosing).join(Tcp(system).outgoingConnection(binding.localAddress))
        }
        override def cleanup(): Unit = binding.unbind()
      }

      val communicationPatterns =
        Seq(ClientInitiates, ServerInitiates, ClientInitiatesViaTcp, ServerInitiatesViaTcp)

      trait PayloadScenario extends Named {
        def flow: Flow[SslTlsInbound, SslTlsOutbound, Any] =
          Flow[SslTlsInbound].map {
            var session: SSLSession = null
            def setSession(s: SSLSession) = {
              session = s
              system.log.debug(s"new session: $session (${session.getId.mkString(",")})")
            }

            {
              case SessionTruncated                      => SendBytes(ByteString("TRUNCATED"))
              case SessionBytes(s, b) if session == null =>
                setSession(s)
                SendBytes(b)
              case SessionBytes(s, b) if s != session =>
                setSession(s)
                SendBytes(ByteString("NEWSESSION") ++ b)
              case SessionBytes(_, b) => SendBytes(b)
            }
          }
        def leftClosing: TLSClosing = IgnoreComplete
        def rightClosing: TLSClosing = IgnoreComplete

        def inputs: Seq[SslTlsOutbound]
        def output: ByteString

        protected def send(str: String) = SendBytes(ByteString(str))
        protected def send(ch: Char) = SendBytes(ByteString(ch.toByte))
      }

      object SingleBytes extends PayloadScenario {
        val str = "0123456789"
        def inputs = str.map(ch => SendBytes(ByteString(ch.toByte)))
        def output = ByteString(str)
      }

      object MediumMessages extends PayloadScenario {
        val strs = "0123456789".map(d => d.toString * (rnd.nextInt(9000) + 1000))
        def inputs = strs.map(s => SendBytes(ByteString(s)))
        def output = ByteString(strs.foldRight("")(_ ++ _))
      }

      object LargeMessages extends PayloadScenario {
        // TLS max packet size is 16384 bytes
        val strs = "0123456789".map(d => d.toString * (rnd.nextInt(9000) + 17000))
        def inputs = strs.map(s => SendBytes(ByteString(s)))
        def output = ByteString(strs.foldRight("")(_ ++ _))
      }

      object EmptyBytesFirst extends PayloadScenario {
        def inputs = List(ByteString.empty, ByteString("hello")).map(SendBytes.apply)
        def output = ByteString("hello")
      }

      object EmptyBytesInTheMiddle extends PayloadScenario {
        def inputs = List(ByteString("hello"), ByteString.empty, ByteString(" world")).map(SendBytes.apply)
        def output = ByteString("hello world")
      }

      object EmptyBytesLast extends PayloadScenario {
        def inputs = List(ByteString("hello"), ByteString.empty).map(SendBytes.apply)
        def output = ByteString("hello")
      }

      object CompletedImmediately extends PayloadScenario {
        override def inputs: Seq[SslTlsOutbound] = Nil
        override def output = ByteString.empty

        override def leftClosing: TLSClosing = EagerClose
        override def rightClosing: TLSClosing = EagerClose
      }

      // this demonstrates that cancellation is ignored so that the five results make it back
      object CancellingRHS extends PayloadScenario {
        override def flow =
          Flow[SslTlsInbound]
            .mapConcat {
              case SessionTruncated       => SessionTruncated :: Nil
              case SessionBytes(s, bytes) => bytes.map(b => SessionBytes(s, ByteString(b)))
            }
            .take(5)
            .mapAsync(5)(x => later(500.millis, system.scheduler)(Future.successful(x)))
            .via(super.flow)
        override def rightClosing = IgnoreCancel

        val str = "abcdef" * 100
        def inputs = str.map(send)
        def output = ByteString(str.take(5))
      }

      object CancellingRHSIgnoresBoth extends PayloadScenario {
        override def flow =
          Flow[SslTlsInbound]
            .mapConcat {
              case SessionTruncated       => SessionTruncated :: Nil
              case SessionBytes(s, bytes) => bytes.map(b => SessionBytes(s, ByteString(b)))
            }
            .take(5)
            .mapAsync(5)(x => later(500.millis, system.scheduler)(Future.successful(x)))
            .via(super.flow)
        override def rightClosing = IgnoreBoth
        val str = "abcdef" * 100
        def inputs = str.map(send)
        def output = ByteString(str.take(5))
      }

      object LHSIgnoresBoth extends PayloadScenario {
        override def leftClosing = IgnoreBoth
        val str = "0123456789"
        def inputs = str.map(ch => SendBytes(ByteString(ch.toByte)))
        def output = ByteString(str)
      }

      object BothSidesIgnoreBoth extends PayloadScenario {
        override def leftClosing = IgnoreBoth
        override def rightClosing = IgnoreBoth
        val str = "0123456789"
        def inputs = str.map(ch => SendBytes(ByteString(ch.toByte)))
        def output = ByteString(str)
      }

      object SessionRenegotiationBySender extends PayloadScenario {
        def inputs = List(send("hello"), NegotiateNewSession, send("world"))
        def output = ByteString("helloNEWSESSIONworld")
      }

      // difference is that the RHS engine will now receive the handshake while trying to send
      object SessionRenegotiationByReceiver extends PayloadScenario {
        val str = "abcdef" * 100
        def inputs = str.map(send) ++ Seq(NegotiateNewSession) ++ "hello world".map(send)
        def output = ByteString(str + "NEWSESSIONhello world")
      }

      val logCipherSuite = Flow[SslTlsInbound].map {
        var session: SSLSession = null
        def setSession(s: SSLSession) = {
          session = s
          system.log.debug(s"new session: $session (${session.getId.mkString(",")})")
        }

        {
          case SessionTruncated                   => SendBytes(ByteString("TRUNCATED"))
          case SessionBytes(s, b) if s != session =>
            setSession(s)
            SendBytes(ByteString(s.getCipherSuite) ++ b)
          case SessionBytes(_, b) => SendBytes(b)
        }
      }

      object SessionRenegotiationFirstTwo extends PayloadScenario {
        override def flow = logCipherSuite
        def inputs = NegotiateNewSession.withCipherSuites("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256") :: send("hello") ::
          Nil
        def output = ByteString("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256hello")
      }

      val renegotiationScenarios = if (protocol == "TLSv1.2") {
        // skip SessionRenegotiationFirstOne as it uses TLS_RSA_WITH_AES_128_CBC_SHA
        // which is a weak cipher suite that is disabled by default in Java 17+
        Seq(
          SessionRenegotiationBySender,
          SessionRenegotiationByReceiver,
          SessionRenegotiationFirstTwo)
      } else
        // TLSv1.3 doesn't support renegotiation
        Nil

      val scenarios =
        Seq(
          SingleBytes,
          MediumMessages,
          LargeMessages,
          EmptyBytesFirst,
          EmptyBytesInTheMiddle,
          EmptyBytesLast,
          CompletedImmediately,
          CancellingRHS,
          CancellingRHSIgnoresBoth,
          LHSIgnoresBoth,
          BothSidesIgnoreBoth) ++ renegotiationScenarios

      for {
        commPattern <- communicationPatterns
        scenario <- scenarios
      } {
        s"work in mode ${commPattern.name} while sending ${scenario.name}" in {
          val onRHS = debug.via(scenario.flow)
          val output =
            Source(scenario.inputs)
              .via(commPattern.decorateFlow(scenario.leftClosing, scenario.rightClosing, onRHS))
              .via(new SimpleLinearGraphStage[SslTlsInbound] {
                override def createLogic(inheritedAttributes: Attributes) =
                  new GraphStageLogic(shape) with InHandler with OutHandler {
                    setHandlers(in, out, this)

                    override def onPush() = push(out, grab(in))
                    override def onPull() = pull(in)

                    override def onDownstreamFinish(cause: Throwable) = {
                      system.log.debug(s"me cancelled, cause {}", cause)
                      completeStage()
                    }
                  }
              })
              .via(debug)
              .collect { case SessionBytes(_, b) => b }
              .scan(ByteString.empty)(_ ++ _)
              .filter(_.nonEmpty)
              .via(new Timeout(15.seconds.dilated))
              .dropWhile(_.size < scenario.output.size)
              .runWith(Sink.headOption)

          Await.result(output, 17.seconds.dilated).getOrElse(ByteString.empty).utf8String should be(
            scenario.output.utf8String)

          commPattern.cleanup()
        }
      }

      "emit an error if the TLS handshake fails certificate checks" in {
        val getError = Flow[SslTlsInbound]
          .map[Either[SslTlsInbound, SSLException]](i => Left(i))
          .recover { case e: SSLException => Right(e) }
          .collect { case Right(e) => e }
          .toMat(Sink.head)(Keep.right)

        val simple = Flow.fromSinkAndSourceMat(getError, Source.maybe[SslTlsOutbound])(Keep.left)

        // The creation of actual TCP connections is necessary. It is the easiest way to decouple the client and server
        // under error conditions, and has the bonus of matching most actual SSL deployments.
        val (server, serverErr) = Tcp(system)
          .bind("localhost", 0)
          .mapAsync(1)(c =>
            c.flow.joinMat(serverTls(IgnoreBoth).reversed.joinMat(simple)(Keep.right))(Keep.right).run())
          .toMat(Sink.head)(Keep.both)
          .run()

        val clientErr = simple
          .join(badClientTls(IgnoreBoth))
          .join(Tcp(system).outgoingConnection(Await.result(server, 3.seconds.dilated).localAddress))
          .run()

        Await.result(serverErr, 3.seconds.dilated).getMessage should include("certificate_unknown")

        val clientErrText = Await.result(clientErr, 3.seconds.dilated).getMessage
        clientErrText should include("unable to find valid certification path to requested target")
      }

      "abort the transport when session verification fails" in {
        val verificationFailure = new SSLException("session verification failed")
        val rejectingClientTls = tlsBidi(
          () => createSSLEngine(sslContext, Client),
          verifySession = _ => Failure(verificationFailure),
          closing = IgnoreBoth)
        val clientToServerDone = Promise[Done]()
        val clientToServer = Flow[ByteString].watchTermination { (_, done) =>
          done.onComplete(clientToServerDone.tryComplete)
          NotUsed
        }
        val transport = BidiFlow.fromFlows(clientToServer, Flow[ByteString])
        val serverApplication: Flow[SslTlsInbound, SslTlsOutbound, NotUsed] =
          Flow.fromSinkAndSource(Sink.ignore, Source.maybe[SslTlsOutbound])

        Source
          .maybe[SslTlsOutbound]
          .via(rejectingClientTls.atop(transport).atop(serverTls(IgnoreBoth).reversed).join(serverApplication))
          .to(Sink.ignore)
          // The TLS stage fails its transport output before it cancels its transport input. Fuzzing mode can swap
          // those two events, and then the server cancels the watched flow normally before the failure reaches it.
          .addAttributes(ActorAttributes.fuzzingMode(false))
          .run()

        val failure = intercept[SSLException](Await.result(clientToServerDone.future, 3.seconds.dilated))
        (failure should be).theSameInstanceAs(verificationFailure)
      }

      "reliably cancel subscriptions when TransportIn fails early" in {
        val ex = new Exception("hello")
        val (sub, out1, out2) =
          RunnableGraph
            .fromGraph(
              GraphDSL.createGraph(
                Source.asSubscriber[SslTlsOutbound],
                Sink.head[ByteString],
                Sink.head[SslTlsInbound])((_, _, _)) { implicit b => (s, o1, o2) =>
                val tls = b.add(clientTls(EagerClose))
                s        ~> tls.in1
                tls.out1 ~> o1
                o2 <~ tls.out2
                tls.in2 <~ Source.failed(ex)
                ClosedShape
              })
            .run()
        the[Exception] thrownBy Await.result(out1, 1.second) should be(ex)
        the[Exception] thrownBy Await.result(out2, 1.second) should be(ex)
        Thread.sleep(500)
        val pub = TestPublisher.probe()
        pub.subscribe(sub)
        pub.expectSubscription().expectCancellation()
      }

      "reliably cancel subscriptions when UserIn fails early" in {
        val ex = new Exception("hello")
        val (sub, out1, out2) =
          RunnableGraph
            .fromGraph(
              GraphDSL.createGraph(Source.asSubscriber[ByteString], Sink.head[ByteString], Sink.head[SslTlsInbound])(
                (_, _, _)) { implicit b => (s, o1, o2) =>
                val tls = b.add(clientTls(EagerClose))
                Source.failed[SslTlsOutbound](ex) ~> tls.in1
                tls.out1                          ~> o1
                o2 <~ tls.out2
                tls.in2 <~ s
                ClosedShape
              })
            .run()
        the[Exception] thrownBy Await.result(out1, 1.second) should be(ex)
        the[Exception] thrownBy Await.result(out2, 1.second) should be(ex)
        Thread.sleep(500)
        val pub = TestPublisher.probe()
        pub.subscribe(sub)
        pub.expectSubscription().expectCancellation()
      }

      "complete if TLS connection is truncated" in {

        val ks = KillSwitches.shared("ks")

        val scenario = SingleBytes

        val outFlow = {
          val terminator = BidiFlow.fromFlows(Flow[ByteString], ks.flow[ByteString])
          clientTls(scenario.leftClosing)
            .atop(terminator)
            .atop(serverTls(scenario.rightClosing).reversed)
            .join(debug.via(scenario.flow))
            .via(debug)
        }

        val inFlow = Flow[SslTlsInbound]
          .collect { case SessionBytes(_, b) => b }
          .scan(ByteString.empty)(_ ++ _)
          .via(new Timeout(6.seconds.dilated))
          .dropWhile(_.size < scenario.output.size)

        val f =
          Source(scenario.inputs)
            .via(outFlow)
            .via(inFlow)
            .map(result => {
              ks.shutdown()
              result
            })
            .runWith(Sink.last)
        Await.result(f, 8.second.dilated).utf8String should be(scenario.output.utf8String)
      }

      if (!useLegacyActor) {
        "report one truncation after receiving a response when the local transport ends" in {
          val disconnect = KillSwitches.shared("local-transport-eof")
          val payload = ByteString("complete response")
          val transport = BidiFlow.fromFlows(Flow[ByteString], disconnect.flow[ByteString])
          val echo = Flow[SslTlsInbound].collect { case SessionBytes(_, bytes) => SendBytes(bytes) }
          val loopback = clientTls(IgnoreComplete).atop(transport).atop(serverTls(IgnoreComplete).reversed).join(echo)

          val output = Source.single[SslTlsOutbound](SendBytes(payload))
            .via(loopback)
            .statefulMapConcat { () =>
              var receivedSize = 0
              event => {
                event match {
                  case SessionBytes(_, bytes) =>
                    receivedSize += bytes.size
                    if (receivedSize >= payload.size) disconnect.shutdown()
                  case _ =>
                }
                event :: Nil
              }
            }
            .runWith(Sink.seq)

          val events =
            try Await.result(output, 8.seconds.dilated)
            finally disconnect.shutdown()
          events.collect { case SessionBytes(_, bytes) => bytes }.foldLeft(ByteString.empty)(_ ++ _) shouldBe payload
          events.count(_ == SessionTruncated) shouldBe 1
          events.lastOption shouldBe Some(SessionTruncated)
        }
      }

      for (clientAuth <- Seq(false, true)) {
        s"expose the peer identity on application bytes when client authentication is $clientAuth" in {
          val server = tlsBidi(() => {
              val engine = createSSLEngine(sslContext, Server)
              engine.setNeedClientAuth(clientAuth)
              engine
            }, closing = IgnoreCancel)
          val request = ByteString("Q")
          val response = ByteString("A")
          val respond = Flow[SslTlsInbound]
            .collect { case bytes: SessionBytes => bytes }
            .take(1)
            .alsoToMat(Sink.head[SessionBytes])(Keep.right)
            .map(_ => SendBytes(response))

          val (received, replies) = Source.single(SendBytes(request))
            .viaMat(clientTls(IgnoreComplete).atop(server.reversed).joinMat(respond)(Keep.right))(Keep.right)
            .toMat(Sink.seq)(Keep.both)
            .run()
          val incoming = Await.result(received, 8.seconds.dilated)
          val events = Await.result(replies, 8.seconds.dilated)
          val identity = new X500Principal("CN=pekko-remote, O=Apache, ST=Delaware, C=US")
          incoming.bytes shouldBe request
          incoming.session.getProtocol shouldBe protocol
          if (clientAuth)
            incoming.session.getPeerPrincipal shouldBe identity
          else
            intercept[SSLPeerUnverifiedException](incoming.session.getPeerPrincipal)
          events.map {
            case SessionBytes(session, bytes) => (session.getPeerPrincipal, bytes)
            case SessionTruncated             => fail("unexpected truncated response")
          } shouldBe Seq((identity, response))
        }
      }

      if (protocol == "TLSv1.2") {
        "verify the session before delivering application data on a resumed connection" in {
          val clientContext = initSslContext(protocol)
          val serverContext = initSslContext(protocol)

          def exchange(payload: ByteString, port: Int, allowNewSession: Boolean): ByteString = {
            val verified = Promise[ByteString]()
            val client = tlsBidi(
              () => {
                val engine = createSSLEngine2(
                  clientContext,
                  Client,
                  hostnameVerification = true,
                  hostInfo = Some(("pekko-remote", port)))
                engine.setEnableSessionCreation(allowNewSession)
                engine
              },
              verifySession = session => {
                verified.trySuccess(ByteString(session.getId))
                Success(())
              },
              closing = IgnoreComplete)
            val server = tlsBidi(() => createSSLEngine(serverContext, Server), closing = IgnoreCancel)
            val echo = Flow[SslTlsInbound].map {
              case SessionBytes(_, bytes) => SendBytes(bytes)
              case SessionTruncated       => fail("unexpected truncated request")
            }.take(1)

            val result = Source.single(SendBytes(payload))
              .via(client.atop(server.reversed).join(echo))
              .map {
                case SessionBytes(session, bytes) =>
                  val id = ByteString(session.getId)
                  verified.future.value shouldBe Some(Success(id))
                  (bytes, id)
                case SessionTruncated => fail("unexpected truncated response")
              }
              .runWith(Sink.seq)
            val replies = Await.result(result, 8.seconds.dilated)
            replies.map(_._1) shouldBe Seq(payload)
            replies.head._2
          }

          val initial = exchange(ByteString("A"), port = 8443, allowNewSession = true)
          initial should not be empty
          // This TLS 1.2 connection can succeed only by resuming the cached session.
          exchange(ByteString("B"), port = 8443, allowNewSession = false) shouldBe initial
          exchange(ByteString("C"), port = 8444, allowNewSession = true) should not be initial
        }
      }

      "verify hostname" in {
        def run(hostName: String): Future[pekko.Done] = {
          val rhs = Flow[SslTlsInbound].map {
            case SessionTruncated   => SendBytes(ByteString.empty)
            case SessionBytes(_, b) => SendBytes(b)
          }
          val clientTls = tlsBidi(
            () => createSSLEngine2(sslContext, Client, hostnameVerification = true, hostInfo = Some((hostName, 80))),
            closing = EagerClose)

          val flow = clientTls.atop(serverTls(EagerClose).reversed).join(rhs)

          Source.single(SendBytes(ByteString.empty)).via(flow).runWith(Sink.ignore)
        }

        Await.result(run("pekko-remote"), 3.seconds) // CN=pekko-remote
        val cause = intercept[Exception] {
          Await.result(run("unknown.example.org"), 3.seconds)
        }

        cause.getClass should ===(classOf[SSLHandshakeException]) // General SSLEngine problem

        val rootCause = cause.getCause
        rootCause.getClass should ===(classOf[CertificateException])
        rootCause.getMessage should ===("No name matching unknown.example.org found")
      }
    }
  }

  "A SslTlsPlacebo" must {

    "pass through data" in {
      val f = Source(1 to 3)
        .map(b => SendBytes(ByteString(b.toByte)))
        .via(TLSPlacebo().join(Flow.apply))
        .grouped(10)
        .runWith(Sink.head)
      val result = Await.result(f, 3.seconds)
      result.map(_.bytes) should be((1 to 3).map(b => ByteString(b.toByte)))
      result.map(_.session).foreach(s => s.getCipherSuite should be("SSL_NULL_WITH_NULL_NULL"))
    }

  }

}
