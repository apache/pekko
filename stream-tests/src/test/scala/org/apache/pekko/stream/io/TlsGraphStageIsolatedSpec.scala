/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.stream.io

import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLEngineResult.HandshakeStatus.{ FINISHED, NEED_UNWRAP, NEED_WRAP, NOT_HANDSHAKING }
import javax.net.ssl.SSLEngineResult.Status.{ BUFFER_OVERFLOW, BUFFER_UNDERFLOW, CLOSED, OK }
import javax.net.ssl._

import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.Cancellable
import pekko.event.LoggingAdapter
import pekko.stream.TLSProtocol._
import pekko.stream._
import pekko.stream.impl.io.{ TlsGraphStage, TlsModule }
import pekko.stream.scaladsl.GraphDSL.Implicits._
import pekko.stream.scaladsl._
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler }
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.stream.testkit.{ StreamSpec, TestPublisher, TestSubscriber }
import pekko.testkit.{ ExplicitlyTriggeredScheduler, WithLogCapturing }
import pekko.util.ByteString

import com.typesafe.config.{ Config, ConfigFactory }

/**
 * Focused [[TlsGraphStage]] tests for early failures, empty inputs, large
 * fragmented inputs, and TLS 1.2 renegotiation.
 */
class TlsGraphStageIsolatedSpec extends StreamSpec(TlsSpec.configOverrides) with WithLogCapturing {

  import TlsSpec._

  /** Constructs a [[BidiFlow]] backed by a single [[TlsGraphStage]] instance. */
  private def stageFlow(
      ctx: SSLContext,
      ciphers: Set[String],
      clientMode: Boolean,
      closing: TLSClosing,
      asyncBoundary: Boolean = true): BidiFlow[SslTlsOutbound, ByteString, ByteString, SslTlsInbound, NotUsed] = {
    val stage = new TlsGraphStage(
      () => {
        val engine = ctx.createSSLEngine()
        engine.setUseClientMode(clientMode)
        if (ciphers.nonEmpty) engine.setEnabledCipherSuites(ciphers.toArray)
        engine
      },
      _ => Success(()),
      closing)
    val flow = BidiFlow.fromGraph(stage)
    if (asyncBoundary) flow.addAttributes(TlsGraphStage.StreamTlsAttributes) else flow
  }

  /** Connects a client [[TlsGraphStage]] to a server [[TlsGraphStage]] in memory. */
  private def loopbackFlow(
      ctx: SSLContext,
      ciphers: Set[String],
      clientClosing: TLSClosing,
      serverClosing: TLSClosing,
      flow: Flow[SslTlsInbound, SslTlsOutbound, NotUsed]): Flow[SslTlsOutbound, SslTlsInbound, NotUsed] = {
    val client = stageFlow(ctx, ciphers, clientMode = true, clientClosing)
    val server = stageFlow(ctx, ciphers, clientMode = false, serverClosing)
    client.atop(server.reversed).join(flow)
  }

  private val echoApplicationFlow = Flow[SslTlsInbound].collect {
    case SessionBytes(_, b) => SendBytes(b)
  }

  private def roundTrip(
      ctx: SSLContext,
      inputs: Seq[ByteString],
      clientClosing: TLSClosing = IgnoreComplete,
      serverClosing: TLSClosing = IgnoreComplete,
      timeout: FiniteDuration = 20.seconds): ByteString = {
    val expectedBytes = inputs.foldLeft(0)(_ + _.size)
    val received =
      Source(inputs.map(SendBytes.apply).toList)
        .via(loopbackFlow(ctx, TLS12Ciphers, clientClosing, serverClosing, echoApplicationFlow))
        .collect { case SessionBytes(_, b) => b }

    if (expectedBytes == 0) {
      val outputs = Await.result(received.runWith(Sink.seq), timeout)
      outputs.foldLeft(ByteString.empty)(_ ++ _)
    } else {
      Await.result(
        received
          .scan(ByteString.empty)(_ ++ _)
          .drop(1)
          .filter(_.size >= expectedBytes)
          .runWith(Sink.head),
        timeout)
    }
  }

  "TlsGraphStage isolated cases" must {

    "reliably cancel subscriptions when cipherIn (TransportIn) fails early" in {
      val ex = new Exception("transport-in-failure")
      // asyncBoundary = false: this test exercises stage-level error propagation in
      // isolation and does not need a separate async island.
      val client = stageFlow(initSslContext("TLSv1.2"), TLS12Ciphers, clientMode = true, EagerClose,
        asyncBoundary = false)

      val (sub, out1, out2) =
        RunnableGraph
          .fromGraph(
            GraphDSL.createGraph(
              Source.asSubscriber[SslTlsOutbound],
              Sink.head[ByteString],
              Sink.head[SslTlsInbound])((_, _, _)) { implicit b => (s, o1, o2) =>
              val tls = b.add(client)
              s        ~> tls.in1
              tls.out1 ~> o1
              o2 <~ tls.out2
              tls.in2 <~ Source.failed(ex)
              ClosedShape
            })
          .run()

      the[Exception] thrownBy Await.result(out1, 3.seconds) should be(ex)
      the[Exception] thrownBy Await.result(out2, 3.seconds) should be(ex)
      val pub = TestPublisher.probe()
      pub.subscribe(sub)
      pub.expectSubscription().expectCancellation()
    }

    "fail a coupled transport before cancelling its input on a local application failure" in {
      assertAllStagesStopped {
        val ex = new RuntimeException("local application failed")
        val transportPulled = Promise[Unit]()
        val firstTransportSignal = Promise[Either[Throwable, Throwable]]()
        val transport = new GraphStage[FlowShape[ByteString, ByteString]] {
          private val fromTls = Inlet[ByteString]("transport.fromTls")
          private val toTls = Outlet[ByteString]("transport.toTls")

          override val shape: FlowShape[ByteString, ByteString] = FlowShape(fromTls, toTls)

          override def createLogic(inheritedAttributes: Attributes): GraphStageLogic = new GraphStageLogic(shape) {
            setHandler(fromTls,
              new InHandler {
                override def onPush(): Unit = ()
                override def onUpstreamFailure(failure: Throwable): Unit = {
                  firstTransportSignal.trySuccess(Right(failure))
                  super.onUpstreamFailure(failure)
                }
              })
            setHandler(toTls,
              new OutHandler {
                override def onPull(): Unit = {
                  transportPulled.success(())
                }
                override def onDownstreamFinish(cause: Throwable): Unit = {
                  firstTransportSignal.trySuccess(Left(cause))
                  super.onDownstreamFinish(cause)
                }
              })
          }
        }
        // Fuse the transport with TLS to observe actual port delivery order without a scheduling race.
        val client = stageFlow(initSslContext("TLSv1.2"), TLS12Ciphers, clientMode = true, EagerClose,
          asyncBoundary = false)
        val (application, completion) = TestSource[SslTlsOutbound]()
          .via(client.join(transport))
          .toMat(Sink.ignore)(Keep.both)
          // This check exercises the production FIFO interpreter, not randomized event order.
          .withAttributes(ActorAttributes.fuzzingMode(false))
          .run()

        Await.result(transportPulled.future, remainingOrDefault)
        application.sendError(ex)
        Await.result(firstTransportSignal.future, remainingOrDefault) shouldBe Right(ex)
        the[RuntimeException] thrownBy Await.result(completion, remainingOrDefault) should be(ex)
      }
    }

    "reliably cancel subscriptions when plainIn (UserIn) fails early" in {
      val ex = new Exception("user-in-failure")
      // asyncBoundary = false: this test exercises stage-level error propagation in
      // isolation and does not need a separate async island.
      val client = stageFlow(initSslContext("TLSv1.2"), TLS12Ciphers, clientMode = true, EagerClose,
        asyncBoundary = false)

      val (sub, out1, out2) =
        RunnableGraph
          .fromGraph(
            GraphDSL.createGraph(
              Source.asSubscriber[ByteString],
              Sink.head[ByteString],
              Sink.head[SslTlsInbound])((_, _, _)) { implicit b => (s, o1, o2) =>
              val tls = b.add(client)
              Source.failed[SslTlsOutbound](ex) ~> tls.in1
              tls.out1                          ~> o1
              o2 <~ tls.out2
              tls.in2 <~ s
              ClosedShape
            })
          .run()

      the[Exception] thrownBy Await.result(out1, 3.seconds) should be(ex)
      the[Exception] thrownBy Await.result(out2, 3.seconds) should be(ex)
      val pub = TestPublisher.probe()
      pub.subscribe(sub)
      pub.expectSubscription().expectCancellation()
    }

    "round-trip alternating empty and non-empty ByteString inputs exactly" in {
      val input = List(
        ByteString.empty,
        ByteString("A"),
        ByteString.empty,
        ByteString("BC"),
        ByteString.empty,
        ByteString("DEF"),
        ByteString.empty)
      val expected = input.foldLeft(ByteString.empty)(_ ++ _)

      roundTrip(initSslContext("TLSv1.2"), input) shouldEqual expected
    }

    "round-trip a fragmented large payload exactly" in {
      val payloadSize = (64 * 1024) + 1
      val payload = ByteString(Array.tabulate[Byte](payloadSize)(i => (i % 251).toByte))

      roundTrip(initSslContext("TLSv1.2"), List(payload), timeout = 30.seconds) shouldEqual payload
    }

    "complete without payload when both sides are EagerClose" in {
      roundTrip(
        initSslContext("TLSv1.2"),
        Nil,
        clientClosing = EagerClose,
        serverClosing = EagerClose,
        timeout = 10.seconds) shouldEqual ByteString.empty
    }

    "complete when plainIn finishes immediately under EagerClose/IgnoreComplete" in {
      roundTrip(
        initSslContext("TLSv1.2"),
        Nil,
        clientClosing = EagerClose,
        serverClosing = IgnoreComplete,
        timeout = 10.seconds) shouldEqual ByteString.empty
    }

    "pass data before and after NegotiateNewSession (TLS 1.2 renegotiation)" in {
      val renegotiationContext = initSslContext("TLSv1.2")
      val markNewSession = Flow[SslTlsInbound].map {
        var session: SSLSession = null

        {
          case SessionTruncated                      => SendBytes(ByteString("TRUNCATED"))
          case SessionBytes(s, b) if session eq null =>
            session = s
            SendBytes(b)
          case SessionBytes(s, b) if s != session =>
            session = s
            SendBytes(ByteString("NEWSESSION") ++ b)
          case SessionBytes(_, b) => SendBytes(b)
        }
      }

      val expected = ByteString("helloNEWSESSIONworld")
      val outputs = Await.result(
        Source(List[SslTlsOutbound](SendBytes(ByteString("hello")), NegotiateNewSession,
          SendBytes(ByteString("world"))))
          .via(loopbackFlow(renegotiationContext, TLS12Ciphers, IgnoreComplete, IgnoreComplete, markNewSession))
          .collect { case SessionBytes(_, b) => b }
          .takeWithin(10.seconds)
          .runWith(Sink.seq),
        20.seconds)

      outputs.foldLeft(ByteString.empty)(_ ++ _) shouldEqual expected
    }
  }
}

class TlsGraphStageSmallBufferSpec
    extends StreamSpec(
      ConfigFactory.parseString("pekko.io.tcp.direct-buffer-size = 8192")
        .withFallback(ConfigFactory.parseString(TlsSpec.configOverrides))) {

  "TlsGraphStage" must {
    for (protocol <- Seq("TLSv1.2", "TLSv1.3")) {
      s"round-trip $protocol records larger than the TCP pool buffers" in {
        assertAllStagesStopped {
          val context = TlsSpec.initSslContext(protocol)
          val clientSessions = new CopyOnWriteArrayList[SSLSession]
          val serverSessions = new CopyOnWriteArrayList[SSLSession]
          def tls(client: Boolean, verified: CopyOnWriteArrayList[SSLSession]) =
            BidiFlow.fromGraph(new TlsGraphStage(
              () => {
                val engine = context.createSSLEngine()
                engine.setUseClientMode(client)
                engine.setEnabledProtocols(Array(protocol))
                engine
              },
              session => {
                verified.add(session)
                Success(())
              },
              IgnoreComplete)).withAttributes(TlsGraphStage.StreamTlsAttributes)

          val payload = ByteString.fromArray(Array.tabulate[Byte](32768)(_.toByte))
          val echo = Flow[SslTlsInbound].collect { case SessionBytes(session, bytes) =>
            serverSessions.stream().anyMatch(_ eq session) shouldBe true
            SendBytes(bytes)
          }
          val received = Source.single[SslTlsOutbound](SendBytes(payload))
            .via(tls(client = true, clientSessions).atop(tls(client = false, serverSessions).reversed).join(echo))
            .collect { case SessionBytes(session, bytes) =>
              clientSessions.stream().anyMatch(_ eq session) shouldBe true
              bytes
            }
            .scan(ByteString.empty)(_ ++ _)
            .filter(_.size >= payload.size)
            .runWith(Sink.head)

          Await.result(received, remainingOrDefault) shouldBe payload
          if (protocol == "TLSv1.2") {
            clientSessions.size() shouldBe 1
            serverSessions.size() shouldBe 1
          }
        }

        // TLS fallback buffers must not enter the shared, fixed-size TCP pool.
        val pool = pekko.io.Tcp(system).bufferPool
        val buffer = pool.acquire()
        try {
          buffer.isDirect shouldBe true
          buffer.capacity() shouldBe 8192
        } finally pool.release(buffer)
      }
    }
  }
}

abstract class TlsGraphStageBufferTestBase(config: Config) extends StreamSpec(config) {

  protected val TlsRecord = ByteString(Array[Byte](23, 3, 3, 0, 0))
  protected val ApplicationCiphertext = ByteString(0x5A.toByte)
  protected val CloseCiphertext = ByteString(0x5B.toByte)
  protected val HandshakeCiphertext = ByteString(0x5C.toByte)

  protected final class ScriptedSSLEngine(
      delegate: SSLEngine,
      wrapOnCloseInbound: Boolean,
      requestHandshakeAfterApplication: Boolean,
      requestWrapOnSubsequentUnwrap: Boolean,
      @volatile var requiredOutputSpace: Int,
      negotiatedPacketSize: Int,
      negotiatedApplicationSize: Int,
      sessionProtocol: String = null,
      wrapHandshakeOnNeedWrap: Boolean = false,
      closeOnInitialWrap: Boolean = false,
      initialHandshakeNeedsWrap: Boolean = false) extends SSLEngine {
    private var handshakeStatus: SSLEngineResult.HandshakeStatus = NEED_UNWRAP
    @volatile var unwrapCount = 0
    private var inboundDone = false
    @volatile private var outboundDone = false
    private var handshakePending = true
    private var outboundClosePending = false

    @volatile var wrapOnCloseOutbound = false
    @volatile var closeWrapFailure: SSLException = _
    @volatile var nextWrapFailure: SSLException = _
    @volatile var wrapCalls = 0

    @volatile var applicationWraps = 0
    @volatile var applicationBytes = 0
    @volatile var handshakesStarted = 0
    @volatile var closeInboundCalls = 0
    @volatile var closeOutboundCalls = 0
    @volatile var unwrapFailure: SSLException = _
    @volatile var wrapOnLocalFailure = false
    @volatile var handshakeRecordsBeforeAlert = 0
    // Like the JDK engine when a renegotiation starts after the inbound side has been closed.
    @volatile var needWrapWithoutProgress = false
    @volatile var taskBeforeTerminalWrap = false
    @volatile var terminalTasksRun = 0
    @volatile var pendingDelegatedTasks = 0
    @volatile var delegatedTasksPerUnwrap = 0
    @volatile var delegatedTasksRun = 0
    private val countDelegatedTask: Runnable = () => delegatedTasksRun += 1
    private var terminalTask: Runnable = _
    @volatile var failedUnwraps = 0
    @volatile var overflowWraps = 0
    @volatile var largestOutputCapacity = 0
    @volatile var inputArray: Array[Byte] = _
    @volatile var outputArray: Array[Byte] = _
    @volatile var underflowUnwraps = 0
    @volatile var overflowUnwraps = 0
    @volatile var overflowNextUnwrap = false
    @volatile var overflowUnconditionally = false
    @volatile var preFinishPlaintextBeforeOverflow = 0
    private var requireApplicationRoomOnFinish = false
    @volatile var closeInboundOnNextUnwrap = false
    // Like Bouncy Castle JSSE after a local handshake failure: CLOSED with the failure left for the next wrap.
    @volatile var needWrapOnCloseInbound = false
    @volatile var handshakeRecordSize = Int.MaxValue
    @volatile var replayedInput: ByteString = _
    // Keep the scripted session's initial requirements independent of the JDK provider.
    private var reportedPacketSize = 8192
    private var reportedApplicationSize = 4096
    private var consecutiveBufferRetries = 0
    @volatile var sessionQueries = 0
    @volatile var handshakeSessionReads = 0
    private lazy val reportedSession = java.lang.reflect.Proxy.newProxyInstance(
      classOf[SSLSession].getClassLoader,
      Array[Class[?]](classOf[SSLSession]),
      (_: AnyRef, method: java.lang.reflect.Method, args: Array[AnyRef]) =>
        if (method.getName == "getPacketBufferSize") Int.box(reportedPacketSize)
        else if (method.getName == "getApplicationBufferSize") Int.box(reportedApplicationSize)
        else if (method.getName == "getProtocol" && (sessionProtocol ne null)) sessionProtocol
        else method.invoke(delegate.getSession, Option(args).getOrElse(Array.empty[AnyRef]): _*))
      .asInstanceOf[SSLSession]

    override def beginHandshake(): Unit = {
      handshakesStarted += 1
      handshakePending = true
      handshakeStatus = if (closeOnInitialWrap || initialHandshakeNeedsWrap) NEED_WRAP else NEED_UNWRAP
    }

    override def getHandshakeStatus: SSLEngineResult.HandshakeStatus = handshakeStatus

    private def throwLocalFailure(failure: SSLException): Nothing = {
      if (wrapOnLocalFailure) {
        outboundClosePending = true
        handshakeStatus = NEED_WRAP
      }
      throw failure
    }

    override def wrap(
        srcs: Array[ByteBuffer],
        offset: Int,
        length: Int,
        dst: ByteBuffer): SSLEngineResult = {
      wrapCalls += 1
      if (nextWrapFailure ne null) {
        val failure = nextWrapFailure
        nextWrapFailure = null
        throwLocalFailure(failure)
      }
      if (needWrapWithoutProgress) {
        handshakeStatus = NEED_WRAP
        return new SSLEngineResult(OK, NEED_WRAP, 0, 0)
      }
      if (outboundClosePending && (closeWrapFailure ne null)) throw closeWrapFailure
      if (outboundClosePending && handshakeRecordsBeforeAlert > 0) {
        handshakeRecordsBeforeAlert -= 1
        dst.put(HandshakeCiphertext.head)
        return new SSLEngineResult(OK, NEED_WRAP, 0, 1)
      }
      if (outboundClosePending && taskBeforeTerminalWrap) {
        taskBeforeTerminalWrap = false
        handshakeStatus = SSLEngineResult.HandshakeStatus.NEED_TASK
        terminalTask = () => {
          terminalTasksRun += 1
          handshakeStatus = NEED_WRAP
        }
        return new SSLEngineResult(OK, SSLEngineResult.HandshakeStatus.NEED_TASK, 0, 0)
      }
      largestOutputCapacity = math.max(largestOutputCapacity, dst.capacity())
      if (dst.hasArray) outputArray = dst.array()
      if (dst.remaining() < requiredOutputSpace) {
        overflowWraps += 1
        return new SSLEngineResult(BUFFER_OVERFLOW, handshakeStatus, 0, 0)
      }
      if (closeOnInitialWrap && handshakePending) {
        handshakePending = false
        outboundDone = true
        handshakeStatus = NOT_HANDSHAKING
        dst.put(CloseCiphertext.head)
        return new SSLEngineResult(CLOSED, NOT_HANDSHAKING, 0, 1)
      }
      if (initialHandshakeNeedsWrap && handshakePending) {
        handshakePending = false
        handshakeStatus = NOT_HANDSHAKING
        dst.put(HandshakeCiphertext.head)
        return new SSLEngineResult(OK, FINISHED, 0, 1)
      }
      if (wrapHandshakeOnNeedWrap && handshakeStatus == NEED_WRAP && !(wrapOnCloseInbound && inboundDone)) {
        // Like the JDK, a wrap while NEED_WRAP produces only the handshake message and consumes no plaintext.
        // SunJSSE reports FINISHED for a TLS 1.3 KeyUpdate response, then NOT_HANDSHAKING from the engine.
        dst.put(HandshakeCiphertext.head)
        handshakeStatus = NOT_HANDSHAKING
        return new SSLEngineResult(OK, FINISHED, 0, 1)
      }
      var consumed = 0
      var index = offset
      while (index < offset + length) {
        val src = srcs(index)
        consumed += src.remaining()
        src.position(src.limit())
        index += 1
      }

      val closeWrap = outboundClosePending || (wrapOnCloseInbound && inboundDone && handshakeStatus == NEED_WRAP)
      val produced =
        if (closeWrap) {
          outboundClosePending = false
          dst.put(CloseCiphertext.head)
          outboundDone = true
          1
        } else if (consumed > 0) {
          applicationWraps += 1
          applicationBytes += consumed
          dst.put(ApplicationCiphertext.head)
          1
        } else 0

      handshakeStatus =
        if (consumed > 0 && requestHandshakeAfterApplication) NEED_UNWRAP else NOT_HANDSHAKING
      new SSLEngineResult(if (closeWrap) CLOSED else OK, handshakeStatus, consumed, produced)
    }

    override def unwrap(
        src: ByteBuffer,
        dsts: Array[ByteBuffer],
        offset: Int,
        length: Int): SSLEngineResult = {
      if (delegatedTasksPerUnwrap > 0) pendingDelegatedTasks = delegatedTasksPerUnwrap
      if (unwrapFailure ne null) {
        failedUnwraps += 1
        throwLocalFailure(unwrapFailure)
      }
      if (closeInboundOnNextUnwrap) {
        closeInboundOnNextUnwrap = false
        val consumed = src.remaining()
        src.position(src.limit())
        inboundDone = true
        unwrapCount += 1
        if (needWrapOnCloseInbound) handshakeStatus = NEED_WRAP
        return new SSLEngineResult(CLOSED, handshakeStatus, consumed, 0)
      }
      if (preFinishPlaintextBeforeOverflow > 0) {
        val produced = preFinishPlaintextBeforeOverflow
        preFinishPlaintextBeforeOverflow = 0
        requireApplicationRoomOnFinish = true
        dsts(offset).put(Array.fill[Byte](produced)(0x42.toByte))
        overflowUnwraps += 1
        return new SSLEngineResult(BUFFER_OVERFLOW, handshakeStatus, 0, produced)
      }
      if (requireApplicationRoomOnFinish) {
        if (overflowUnconditionally || dsts(offset).remaining() < reportedApplicationSize) {
          overflowUnwraps += 1
          return new SSLEngineResult(BUFFER_OVERFLOW, handshakeStatus, 0, 0)
        }
        requireApplicationRoomOnFinish = false
      }
      if (overflowNextUnwrap) {
        overflowNextUnwrap = false
        overflowUnwraps += 1
        return new SSLEngineResult(BUFFER_OVERFLOW, handshakeStatus, 0, 0)
      }
      if (src.hasArray) inputArray = src.array()
      if (!handshakePending && negotiatedPacketSize > 0) {
        reportedPacketSize = negotiatedPacketSize
        if (negotiatedApplicationSize > 0) reportedApplicationSize = negotiatedApplicationSize
        consecutiveBufferRetries += 1
        if (consecutiveBufferRetries > 8) throw new SSLException("TLS buffers were not resized after repeated retries")
        if (dsts(offset).remaining() < negotiatedApplicationSize) {
          overflowUnwraps += 1
          return new SSLEngineResult(BUFFER_OVERFLOW, NOT_HANDSHAKING, 0, 0)
        }
        if (src.remaining() < negotiatedPacketSize) {
          underflowUnwraps += 1
          return new SSLEngineResult(BUFFER_UNDERFLOW, NOT_HANDSHAKING, 0, 0)
        }
      }
      consecutiveBufferRetries = 0
      val consumed = if (handshakePending) math.min(src.remaining(), handshakeRecordSize) else src.remaining()
      if (!handshakePending && handshakeRecordSize != Int.MaxValue)
        replayedInput = ByteString(src.asReadOnlyBuffer())
      src.position(src.position() + consumed)
      unwrapCount += 1

      if (handshakePending) {
        handshakePending = false
        handshakeStatus = NOT_HANDSHAKING
        new SSLEngineResult(OK, FINISHED, consumed, 0)
      } else if (negotiatedPacketSize > 0) {
        val produced = math.max(1, negotiatedApplicationSize)
        dsts(offset).put(Array.fill[Byte](produced)(0x41.toByte))
        new SSLEngineResult(OK, NOT_HANDSHAKING, consumed, produced)
      } else if (requestWrapOnSubsequentUnwrap) {
        handshakeStatus = NEED_WRAP
        new SSLEngineResult(OK, NEED_WRAP, consumed, 0)
      } else {
        handshakeStatus = NOT_HANDSHAKING
        new SSLEngineResult(OK, NOT_HANDSHAKING, consumed, 0)
      }
    }

    override def closeInbound(): Unit = {
      closeInboundCalls += 1
      inboundDone = true
      handshakeStatus = if (wrapOnCloseInbound) NEED_WRAP else NOT_HANDSHAKING
    }

    override def closeOutbound(): Unit = {
      closeOutboundCalls += 1
      if (wrapOnCloseOutbound && !outboundDone) {
        outboundClosePending = true
        handshakeStatus = NEED_WRAP
      } else {
        outboundDone = true
        handshakeStatus = NOT_HANDSHAKING
      }
    }

    override def isInboundDone: Boolean = inboundDone
    override def isOutboundDone: Boolean = outboundDone
    override def getDelegatedTask: Runnable =
      if (pendingDelegatedTasks > 0) {
        pendingDelegatedTasks -= 1
        countDelegatedTask
      } else {
        val task = terminalTask
        terminalTask = null
        task
      }
    override def getSession: SSLSession = {
      sessionQueries += 1
      if (negotiatedPacketSize > 0 || (sessionProtocol ne null)) reportedSession else delegate.getSession
    }
    override def getHandshakeSession: SSLSession =
      if (handshakePending && (sessionProtocol ne null)) {
        handshakeSessionReads += 1
        reportedSession
      } else super.getHandshakeSession
    override def getSupportedCipherSuites: Array[String] = delegate.getSupportedCipherSuites
    override def getEnabledCipherSuites: Array[String] = delegate.getEnabledCipherSuites
    override def setEnabledCipherSuites(suites: Array[String]): Unit = delegate.setEnabledCipherSuites(suites)
    override def getSupportedProtocols: Array[String] = delegate.getSupportedProtocols
    override def getEnabledProtocols: Array[String] = delegate.getEnabledProtocols
    override def setEnabledProtocols(protocols: Array[String]): Unit = delegate.setEnabledProtocols(protocols)
    override def setUseClientMode(mode: Boolean): Unit = delegate.setUseClientMode(mode)
    override def getUseClientMode: Boolean = delegate.getUseClientMode
    override def setNeedClientAuth(need: Boolean): Unit = delegate.setNeedClientAuth(need)
    override def getNeedClientAuth: Boolean = delegate.getNeedClientAuth
    override def setWantClientAuth(want: Boolean): Unit = delegate.setWantClientAuth(want)
    override def getWantClientAuth: Boolean = delegate.getWantClientAuth
    override def setEnableSessionCreation(flag: Boolean): Unit = delegate.setEnableSessionCreation(flag)
    override def getEnableSessionCreation: Boolean = delegate.getEnableSessionCreation
  }

  protected final class DeferredCloseHarness(
      val engine: ScriptedSSLEngine,
      val sessionVerified: Promise[Unit],
      val plainIn: TestPublisher.Probe[SslTlsOutbound],
      val cipherIn: TestPublisher.Probe[ByteString],
      val cipherOut: TestSubscriber.Probe[ByteString],
      val plainOut: TestSubscriber.Probe[SslTlsInbound])

  protected def newHarness(
      wrapOnCloseInbound: Boolean = false,
      closing: TLSClosing = IgnoreComplete,
      requestHandshakeAfterApplication: Boolean = false,
      requestWrapOnSubsequentUnwrap: Boolean = true,
      extraAttributes: Attributes = Attributes.none,
      requiredOutputSpace: Int = 0,
      negotiatedPacketSize: Int = 0,
      negotiatedApplicationSize: Int = 0,
      sessionProtocol: String = null,
      wrapHandshakeOnNeedWrap: Boolean = false,
      useLegacyActor: Boolean = false,
      closeOnInitialWrap: Boolean = false,
      initialHandshakeNeedsWrap: Boolean = false,
      verify: SSLSession => Try[Unit] = _ => Success(())): DeferredCloseHarness = {
    val engine =
      new ScriptedSSLEngine(TlsSpec.initSslContext("TLSv1.2").createSSLEngine(), wrapOnCloseInbound,
        requestHandshakeAfterApplication, requestWrapOnSubsequentUnwrap,
        requiredOutputSpace, negotiatedPacketSize, negotiatedApplicationSize, sessionProtocol,
        wrapHandshakeOnNeedWrap, closeOnInitialWrap, initialHandshakeNeedsWrap)
    val sessionVerified = Promise[Unit]()
    val verifySession = (session: SSLSession) => {
      val result = verify(session)
      sessionVerified.tryComplete(result)
      result
    }
    val probeBuffer = Attributes.inputBuffer(1, 1)
    def probeInput[T]() = {
      val source = TestSource[T]()
      // A request from the probe acknowledges one element entering the fused graph. Do not also
      // limit the TLS stage's retained plaintext to one: these tests exercise a pending batch.
      if (useLegacyActor) source else source.via(Flow[T].map(identity).withAttributes(probeBuffer))
    }
    val tlsFlow =
      if (useLegacyActor)
        BidiFlow.fromGraph(TlsModule(probeBuffer, () => engine, verifySession, closing))
      else
        BidiFlow.fromGraph(new TlsGraphStage(() => engine, verifySession, closing))
    val probes =
      RunnableGraph
        .fromGraph(
          GraphDSL.createGraph(
            probeInput[SslTlsOutbound](),
            probeInput[ByteString](),
            TestSink[ByteString](),
            TestSink[SslTlsInbound]())(Tuple4.apply) { implicit b => (plainIn, cipherIn, cipherOut, plainOut) =>
            val tls = b.add(tlsFlow.addAttributes(extraAttributes))
            plainIn  ~> tls.in1
            cipherIn ~> tls.in2
            if (extraAttributes == Attributes.none) {
              tls.out1 ~> cipherOut
              tls.out2 ~> plainOut
            } else {
              // Keep cancellation at both subscriber boundaries independent of the TLS stage's attributes.
              tls.out1 ~> Flow[ByteString].map(identity)    ~> cipherOut
              tls.out2 ~> Flow[SslTlsInbound].map(identity) ~> plainOut
            }
            ClosedShape
          })
        .run()

    val harness = new DeferredCloseHarness(engine, sessionVerified, probes._1, probes._2, probes._3, probes._4)
    harness.plainIn.expectRequest()
    harness.cipherIn.expectRequest()
    harness.cipherOut.ensureSubscription()
    harness.plainOut.ensureSubscription()
    harness
  }

  protected def finishInitialHandshake(harness: DeferredCloseHarness): Unit = {
    harness.plainOut.request(1)
    harness.cipherIn.sendNext(TlsRecord)
    harness.cipherIn.expectRequest()
    awaitAssert(harness.engine.unwrapCount shouldBe 1)
    // unwrapCount is incremented before the stage processes FINISHED and queries the session.
    Await.result(harness.sessionVerified.future, remainingOrDefault)
  }

}

class TlsGraphStageDeferredCloseSpec extends TlsGraphStageBufferTestBase(TlsGraphStageDeferredCloseSpec.config) {

  private def expectInputsCancelled(harness: DeferredCloseHarness, failure: Throwable, useLegacyActor: Boolean): Unit =
    if (useLegacyActor) {
      // The actor cancels its inputs without a cause.
      harness.plainIn.expectCancellation()
      harness.cipherIn.expectCancellation()
    } else {
      harness.plainIn.expectCancellationWithCause(failure)
      harness.cipherIn.expectCancellationWithCause(failure)
    }

  "TlsGraphStage deferred close handling" must {

    for (useLegacyActor <- List(false, true)) {
      val engine = if (useLegacyActor) "legacy actor" else "graph stage"
      s"reset the delegated task budget between pumps ($engine)" in {
        assertAllStagesStopped {
          val harness = newHarness(requestWrapOnSubsequentUnwrap = false, useLegacyActor = useLegacyActor)
          harness.engine.pendingDelegatedTasks = 1024
          finishInitialHandshake(harness)
          harness.engine.delegatedTasksRun shouldBe 1024

          harness.engine.pendingDelegatedTasks = 1024
          harness.cipherIn.sendNext(TlsRecord)
          awaitAssert(harness.engine.delegatedTasksRun shouldBe 2048)
          harness.engine.unwrapCount shouldBe 2

          harness.plainOut.cancel()
          harness.plainIn.expectCancellation()
          harness.cipherIn.expectCancellation()
          harness.cipherOut.expectComplete()
        }
      }
    }

    for (useLegacyActor <- List(false, true)) {
      val engine = if (useLegacyActor) "legacy actor" else "graph stage"
      s"fail without executing a delegated task beyond the pump limit ($engine)" in {
        assertAllStagesStopped {
          val harness = newHarness(useLegacyActor = useLegacyActor)
          harness.engine.pendingDelegatedTasks = 1025
          harness.plainOut.request(1)
          harness.cipherIn.sendNext(TlsRecord)

          val failure = harness.plainOut.expectError()
          failure shouldBe a[IllegalStateException]
          failure.getMessage shouldBe "SSLEngine returned too many delegated tasks in one pump"
          (harness.cipherOut.expectError() should be).theSameInstanceAs(failure)
          expectInputsCancelled(harness, failure, useLegacyActor)
          harness.engine.delegatedTasksRun shouldBe 1024
          harness.engine.wrapCalls shouldBe 0
        }
      }
    }

    for (useLegacyActor <- List(false, true)) {
      val engine = if (useLegacyActor) "legacy actor" else "graph stage"
      s"count delegated tasks across consecutive engine operations in the same pump ($engine)" in {
        assertAllStagesStopped {
          val harness = newHarness(useLegacyActor = useLegacyActor)
          harness.engine.handshakeRecordSize = TlsRecord.size
          harness.engine.delegatedTasksPerUnwrap = 600
          harness.plainOut.request(1)
          // One upstream element, replayed within the same pump after the first unwrap finishes the handshake.
          harness.cipherIn.sendNext(TlsRecord ++ TlsRecord)

          val failure = harness.plainOut.expectError()
          failure shouldBe a[IllegalStateException]
          failure.getMessage shouldBe "SSLEngine returned too many delegated tasks in one pump"
          (harness.cipherOut.expectError() should be).theSameInstanceAs(failure)
          expectInputsCancelled(harness, failure, useLegacyActor)
          harness.engine.unwrapCount shouldBe 2
          harness.engine.delegatedTasksRun shouldBe 1024
        }
      }
    }

    "preserve the original provider failure when delegated tasks exceed the terminal output budget" in {
      assertAllStagesStopped {
        val harness = newHarness()
        finishInitialHandshake(harness)
        val failure = new SSLException("original provider failure")
        harness.engine.unwrapFailure = failure
        harness.engine.wrapOnLocalFailure = true
        harness.engine.pendingDelegatedTasks = 1025
        harness.plainOut.request(1)
        harness.cipherOut.request(1)
        harness.cipherIn.sendNext(TlsRecord)

        (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
        harness.cipherOut.expectComplete()
        harness.plainIn.expectCancellationWithCause(failure)
        harness.cipherIn.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
        harness.engine.delegatedTasksRun shouldBe 1024
        harness.engine.wrapCalls shouldBe 0
      }
    }

    for (closing <- Seq(IgnoreComplete, EagerClose)) {
      s"close on initial plaintext output cancellation without transport demand with $closing" in {
        assertAllStagesStopped {
          val harness = newHarness(closing = closing)
          harness.plainOut.cancel()

          harness.plainIn.expectCancellation()
          harness.cipherIn.expectCancellation()
          harness.cipherOut.expectComplete()
          harness.engine.isOutboundDone shouldBe true
        }
      }

      s"flush accepted plaintext on output cancellation with $closing before the batch timer fires" in {
        val harness = newHarness(closing = closing)
        finishInitialHandshake(harness)

        harness.plainIn.sendNext(SendBytes(ByteString("a")))
        harness.plainIn.expectRequest() // the stage owns the bytes, but the batch timer has not run
        harness.plainOut.cancel()
        harness.plainIn.expectCancellation()

        // Cancellation must stop new input without discarding the accepted batch or bypassing backpressure.
        harness.engine.applicationWraps shouldBe 0
        harness.cipherOut.request(1)
        harness.cipherOut.expectNext(ApplicationCiphertext)
        harness.cipherOut.expectComplete()
        harness.cipherIn.expectCancellation()
        harness.engine.applicationBytes shouldBe 1
      }

      s"grow the transport buffer while draining accepted plaintext on output cancellation with $closing" in {
        val poolBufferSize = pekko.io.Tcp(system).Settings.DirectBufferSize
        val harness = newHarness(closing = closing, requiredOutputSpace = poolBufferSize + 1)
        finishInitialHandshake(harness)
        harness.plainIn.sendNext(SendBytes(ByteString("a")))
        harness.plainIn.expectRequest()
        harness.plainOut.cancel()
        harness.plainIn.expectCancellation()

        harness.engine.applicationWraps shouldBe 0
        harness.cipherOut.request(1)
        harness.cipherOut.expectNext(ApplicationCiphertext)
        harness.cipherOut.expectComplete()
        harness.cipherIn.expectCancellation()
        harness.engine.applicationBytes shouldBe 1
        harness.engine.overflowWraps shouldBe 1
        harness.engine.largestOutputCapacity should be > poolBufferSize
      }

      s"drain a partially sent large message on output cancellation with $closing" in {
        val harness = newHarness(closing = closing)
        finishInitialHandshake(harness)
        // The scripted engine consumes one input buffer per wrap. Keep a tail in the accepted ByteString
        // so draining must refill that buffer on later transport requests; TLS record boundaries are not modeled.
        val applicationBuffers = TlsGraphStage.MaxApplicationRecordsPerEngineCall * 2 + 1
        val payload = ByteString("a" * (harness.engine.getSession.getApplicationBufferSize * applicationBuffers))
        harness.plainIn.sendNext(SendBytes(payload))
        harness.plainIn.expectRequest()

        harness.cipherOut.request(1)
        harness.cipherOut.expectNext(ApplicationCiphertext)
        val initiallySent = harness.engine.applicationBytes
        initiallySent should be > 0
        initiallySent should be < payload.size

        harness.plainOut.cancel()
        harness.plainIn.expectCancellation()
        // Processing cancellation must not wrap more plaintext without transport demand.
        harness.engine.applicationBytes shouldBe initiallySent

        var sent = initiallySent
        while (sent < payload.size) {
          harness.cipherOut.request(1)
          harness.cipherOut.expectNext(ApplicationCiphertext)
          val nextSent = harness.engine.applicationBytes
          nextSent should be > sent
          nextSent should be <= payload.size
          sent = nextSent
        }
        // The last data element consumed the demand; allow the outbound close to run as well.
        harness.cipherOut.request(1)
        harness.cipherOut.expectComplete()
        harness.cipherIn.expectCancellation()
        harness.engine.applicationBytes shouldBe payload.size
      }
    }

    for {
      useLegacyActor <- List(false, true)
      demandFirst <- List(false, true)
    } {
      val engine = if (useLegacyActor) "legacy actor" else "graph stage"
      val demand = if (demandFirst) "with" else "without"
      s"propagate the original closing failure after plaintext output cancellation $demand demand ($engine)" in {
        assertAllStagesStopped {
          val harness = newHarness(closing = EagerClose, useLegacyActor = useLegacyActor)
          finishInitialHandshake(harness)
          val failure = new SSLException("local close wrap failed")
          harness.engine.wrapOnCloseOutbound = true
          harness.engine.closeWrapFailure = failure

          if (demandFirst) harness.cipherOut.request(1)
          harness.plainOut.cancel()
          if (!demandFirst) harness.cipherOut.request(1)

          (harness.cipherOut.expectError() should be).theSameInstanceAs(failure)
          harness.engine.wrapCalls shouldBe 1
        }
      }
    }

    for (useLegacyActor <- List(false, true)) {
      val engine = if (useLegacyActor) "legacy actor" else "graph stage"
      s"propagate the original closing failure when wrapping after plaintext input completion ($engine)" in {
        assertAllStagesStopped {
          val harness = newHarness(closing = EagerClose, useLegacyActor = useLegacyActor)
          finishInitialHandshake(harness)
          val failure = new SSLException("local close wrap failed")
          harness.engine.wrapOnCloseOutbound = true
          harness.engine.closeWrapFailure = failure

          harness.plainIn.sendComplete()
          harness.cipherOut.request(1)

          (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
          (harness.cipherOut.expectError() should be).theSameInstanceAs(failure)
          harness.engine.wrapCalls shouldBe 1
        }
      }
    }

    "cancel the application inlet with the original upstream failure" in {
      assertAllStagesStopped {
        val harness = newHarness(closing = EagerClose)
        finishInitialHandshake(harness)
        val failure = new SSLException("local transport failed")

        harness.cipherIn.sendError(failure)

        (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
        (harness.cipherOut.expectError() should be).theSameInstanceAs(failure)
        harness.plainIn.expectCancellationWithCause(failure)
      }
    }

    for (useLegacyActor <- List(false, true)) {
      val engine = if (useLegacyActor) "legacy actor" else "graph stage"
      s"handle a post-handshake wrap failure after IgnoreComplete leaves the TLS write side open ($engine)" in {
        assertAllStagesStopped {
          val harness =
            newHarness(closing = IgnoreComplete, sessionProtocol = "TLSv1.3", useLegacyActor = useLegacyActor)
          finishInitialHandshake(harness)
          harness.cipherOut.request(2)
          harness.plainIn.sendNext(SendBytes(ByteString("a")))
          harness.plainIn.expectRequest()
          harness.plainIn.sendComplete()
          // No batch timer is advanced. Receiving the small write acknowledges that plaintext completion flushed it.
          harness.cipherOut.expectNext(ApplicationCiphertext)
          harness.engine.isOutboundDone shouldBe false

          val failure = new SSLException("local post-handshake wrap failed")
          harness.engine.wrapOnLocalFailure = true
          harness.engine.nextWrapFailure = failure
          harness.cipherIn.sendNext(TlsRecord)

          (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
          harness.cipherOut.expectNext(CloseCiphertext)
          harness.cipherOut.expectComplete()
          if (useLegacyActor) harness.cipherIn.expectCancellation()
          else harness.cipherIn.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
          // One application wrap, the failed post-handshake wrap, and the provider's terminal output.
          harness.engine.wrapCalls shouldBe 3
        }
      }
    }

    "honor existing ciphertext demand after a local failure during the initial wrap" in {
      assertAllStagesStopped {
        val harness = newHarness(closeOnInitialWrap = true)
        val failure = new SSLException("local provider could not start")
        harness.engine.nextWrapFailure = failure

        harness.cipherOut.request(1)
        (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
        harness.plainIn.expectCancellationWithCause(failure)
        harness.cipherOut.expectNoMessage(100.millis)

        system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(1.second)
        harness.cipherOut.expectNext(CloseCiphertext)
        harness.cipherOut.expectComplete()
        harness.cipherIn.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
        harness.engine.wrapCalls shouldBe 2
      }
    }

    "stop pumping when the application rejects the initial session" in {
      val rejected = new IllegalArgumentException("session declined")
      val engine = assertAllStagesStopped {
        val harness = newHarness(closing = EagerClose, verify = _ => Failure(rejected))
        harness.cipherOut.request(1)
        harness.plainOut.request(1)
        harness.cipherIn.sendNext(TlsRecord)

        (harness.plainOut.expectError() should be).theSameInstanceAs(rejected)
        (harness.cipherOut.expectError() should be).theSameInstanceAs(rejected)
        harness.plainIn.expectCancellationWithCause(rejected)
        harness.cipherIn.expectCancellationWithCause(rejected)
        harness.engine
      }
      engine.isOutboundDone shouldBe false
      engine.closeInboundCalls shouldBe 0
    }

    "stop pumping when the application rejects a new session after IgnoreCancel" in {
      val rejected = new IllegalArgumentException("new session declined")
      val engine = assertAllStagesStopped {
        var first = true
        val harness = newHarness(closing = IgnoreCancel,
          verify = _ =>
            if (first) {
              first = false
              Success(())
            } else Failure(rejected))
        finishInitialHandshake(harness)
        harness.plainOut.cancel()
        harness.cipherOut.request(1)
        harness.plainIn.sendNext(NegotiateNewSession)
        awaitAssert(harness.engine.handshakesStarted shouldBe 2)
        harness.cipherIn.sendNext(TlsRecord)

        (harness.cipherOut.expectError() should be).theSameInstanceAs(rejected)
        harness.plainIn.expectCancellationWithCause(rejected)
        harness.cipherIn.expectCancellationWithCause(rejected)
        harness.engine
      }
      engine.closeInboundCalls shouldBe 0
      engine.isOutboundDone shouldBe false
    }

    for (wrapClose <- Seq(false, true)) {
      s"deliver deferred ciphertext before closing on plaintext cancellation (wrapClose=$wrapClose)" in {
        assertAllStagesStopped {
          val scheduler = system.scheduler.asInstanceOf[DeferredZeroTimerScheduler]
          val harness = newHarness(closing = EagerClose)
          harness.engine.wrapOnCloseOutbound = wrapClose
          harness.cipherOut.request(1)
          finishInitialHandshake(harness)

          val previous = scheduler.lastZeroDelay
          harness.plainIn.sendNext(SendBytes(ByteString("a")))
          awaitAssert(scheduler.lastZeroDelay should not be theSameInstanceAs(previous))
          val batchTimer = scheduler.lastZeroDelay
          scheduler.timePasses(1.millis)
          awaitAssert(scheduler.lastZeroDelay should not be theSameInstanceAs(batchTimer))
          val flushTimer = scheduler.lastZeroDelay
          harness.engine.applicationWraps shouldBe 1
          flushTimer.isCancelled shouldBe false

          harness.plainOut.cancel()
          harness.plainIn.expectCancellation()
          val first = harness.cipherOut.expectNext()
          if (wrapClose) {
            val bytes =
              if (first == ApplicationCiphertext) first ++ harness.cipherOut.request(1).expectNext()
              else first
            bytes shouldBe ApplicationCiphertext ++ CloseCiphertext
            harness.cipherIn.sendComplete()
          } else {
            first shouldBe ApplicationCiphertext
            harness.cipherIn.expectCancellation()
          }
          harness.cipherOut.expectComplete()
          flushTimer.isCancelled shouldBe true
          harness.engine.applicationBytes shouldBe 1
        }
      }
    }

    "cancel a scheduled ciphertext flush when an input fails under AfterDelay" in {
      assertAllStagesStopped {
        val scheduler = system.scheduler.asInstanceOf[DeferredZeroTimerScheduler]
        val harness = newHarness(extraAttributes = Attributes(
          Attributes.CancellationStrategy(
            Attributes.CancellationStrategy.AfterDelay(1.second, Attributes.CancellationStrategy.PropagateFailure))))
        finishInitialHandshake(harness)
        harness.cipherOut.request(1)
        val previous = scheduler.lastZeroDelay
        harness.plainIn.sendNext(SendBytes(ByteString("a")))
        awaitAssert(scheduler.lastZeroDelay should not be theSameInstanceAs(previous))
        val batchTimer = scheduler.lastZeroDelay
        scheduler.timePasses(1.millis)
        awaitAssert(scheduler.lastZeroDelay should not be theSameInstanceAs(batchTimer))
        val flushTimer = scheduler.lastZeroDelay

        val failure = new IllegalStateException("local transport stopped")
        harness.cipherIn.sendError(failure)
        (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
        (harness.cipherOut.expectError() should be).theSameInstanceAs(failure)
        awaitAssert(flushTimer.isCancelled shouldBe true)
        scheduler.timePasses(1.second)
        harness.plainIn.expectCancellationWithCause(failure)
      }
    }

    "write terminal output after a provider task and one buffer growth" in {
      assertAllStagesStopped {
        val harness = newHarness()
        finishInitialHandshake(harness)
        val failure = new SSLException("local provider stopped")
        harness.engine.wrapOnLocalFailure = true
        harness.engine.taskBeforeTerminalWrap = true
        harness.engine.requiredOutputSpace = pekko.io.Tcp(system).Settings.DirectBufferSize + 1
        harness.engine.unwrapFailure = failure

        harness.cipherIn.sendNext(TlsRecord)
        (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
        harness.plainIn.expectCancellationWithCause(failure)
        harness.cipherOut.request(1)
        harness.cipherOut.expectNext(CloseCiphertext)
        harness.cipherOut.expectComplete()
        harness.cipherIn.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
        harness.engine.terminalTasksRun shouldBe 1
        harness.engine.overflowWraps shouldBe 1
        harness.engine.wrapCalls shouldBe 3
      }
    }

    "keep terminal output queued when application input completes during delayed cancellation" in {
      assertAllStagesStopped {
        val harness = newHarness(extraAttributes = Attributes(
          Attributes.CancellationStrategy(
            Attributes.CancellationStrategy.AfterDelay(1.second, Attributes.CancellationStrategy.PropagateFailure))))
        finishInitialHandshake(harness)
        val failure = new SSLException("local provider stopped")
        harness.engine.wrapOnLocalFailure = true
        harness.engine.unwrapFailure = failure

        harness.cipherIn.sendNext(TlsRecord)
        (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
        harness.plainIn.sendComplete()
        harness.cipherOut.expectNoMessage(100.millis)
        harness.cipherOut.request(1)
        harness.cipherOut.expectNext(CloseCiphertext)
        harness.cipherOut.expectComplete()
        system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(1.second)
        harness.cipherIn.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
      }
    }

    for (requestInTime <- Seq(true, false)) {
      s"bound terminal output after a local provider failure (requestInTime=$requestInTime)" in {
        assertAllStagesStopped {
          val harness = newHarness()
          finishInitialHandshake(harness)
          val failure = new SSLException("local provider stopped")
          harness.engine.wrapOnLocalFailure = true
          harness.engine.unwrapFailure = failure

          // The input is the normal scripted record; the failure comes from the local provider.
          harness.cipherIn.sendNext(TlsRecord)
          (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
          harness.plainIn.expectCancellationWithCause(failure)
          harness.engine.wrapCalls shouldBe 1

          if (requestInTime) {
            harness.cipherOut.request(1)
            harness.cipherOut.expectNext(CloseCiphertext)
            harness.cipherOut.expectComplete()
            harness.cipherIn.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
          } else {
            system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(4.seconds)
            harness.cipherOut.expectComplete()
            harness.cipherIn.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
          }
        }
      }
    }

    for (useLegacyActor <- List(false, true)) {
      val engine = if (useLegacyActor) "legacy actor" else "graph stage"
      s"fail plaintext only when an inbound error arrives while waiting for the peer close ($engine)" in {
        assertAllStagesStopped {
          val harness = newHarness(closing = EagerClose, useLegacyActor = useLegacyActor)
          finishInitialHandshake(harness)
          harness.engine.wrapOnCloseOutbound = true
          harness.plainIn.sendComplete()
          harness.cipherOut.request(2)
          harness.cipherOut.expectNext(CloseCiphertext)

          val failure = new SSLException("local close unwrap failed")
          harness.engine.unwrapFailure = failure
          harness.cipherIn.sendNext(TlsRecord)

          (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
          harness.cipherOut.expectComplete()
          harness.engine.failedUnwraps shouldBe 1
          harness.engine.wrapCalls shouldBe 1 // only the successful close wrap above
          if (useLegacyActor) harness.cipherIn.expectCancellation() // the actor cancels its inputs without a cause
          else harness.cipherIn.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
        }
      }
    }

    "terminate the legacy actor when an unwrap fails with accepted plaintext left" in {
      assertAllStagesStopped {
        val harness = newHarness(closing = EagerClose, useLegacyActor = true)
        finishInitialHandshake(harness)
        harness.plainIn.sendNext(SendBytes(ByteString("a" * 65536)))
        harness.cipherOut.requestNext(ApplicationCiphertext)

        val failure = new SSLException("local unwrap failed")
        harness.engine.unwrapFailure = failure
        harness.plainOut.request(1)
        harness.cipherIn.sendNext(TlsRecord)

        (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
        harness.cipherOut.request(1)
        harness.cipherOut.expectComplete()
        harness.plainIn.expectCancellation()
        harness.cipherIn.expectCancellation()
      }
    }

    for (inbound <- List(true, false); alert <- List(true, false)) {
      val failed = if (inbound) "read" else "write"
      val outcome = if (alert) "send the alert" else "terminate"
      s"$outcome when a $failed of an established session fails in the legacy actor" in {
        assertAllStagesStopped {
          val harness = newHarness(closing = EagerClose, useLegacyActor = true)
          finishInitialHandshake(harness)
          harness.engine.wrapOnLocalFailure = alert

          val failure = new SSLException(s"local $failed failed")
          harness.cipherOut.request(2)
          if (inbound) {
            harness.engine.unwrapFailure = failure
            harness.cipherIn.sendNext(TlsRecord)
          } else {
            harness.engine.nextWrapFailure = failure
            harness.plainIn.sendNext(SendBytes(ByteString("a")))
          }

          (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
          if (alert) harness.cipherOut.expectNext(CloseCiphertext)
          harness.cipherOut.expectComplete()
          harness.plainIn.expectCancellation()
          harness.cipherIn.expectCancellation()
        }
      }
    }

    "send the alert after the records that are ahead of it in the legacy actor" in {
      assertAllStagesStopped {
        val harness = newHarness(closing = EagerClose, useLegacyActor = true)
        finishInitialHandshake(harness)
        harness.engine.wrapOnLocalFailure = true
        harness.engine.handshakeRecordsBeforeAlert = 2
        harness.engine.taskBeforeTerminalWrap = true
        val failure = new SSLException("local read failed")
        harness.engine.unwrapFailure = failure

        harness.cipherOut.request(3)
        harness.cipherIn.sendNext(TlsRecord)

        (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
        harness.cipherOut.expectNext(HandshakeCiphertext, HandshakeCiphertext, CloseCiphertext)
        harness.cipherOut.expectComplete()
        harness.engine.terminalTasksRun shouldBe 1
      }
    }

    "send the alert when the initial handshake fails in the legacy actor" in {
      assertAllStagesStopped {
        val harness = newHarness(closing = EagerClose, useLegacyActor = true)
        harness.engine.wrapOnLocalFailure = true
        val failure = new SSLException("local handshake failed")
        harness.engine.unwrapFailure = failure

        harness.plainOut.request(1)
        harness.cipherOut.request(1)
        harness.cipherIn.sendNext(TlsRecord)

        (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
        harness.cipherOut.expectNext(CloseCiphertext)
        harness.cipherOut.expectComplete()
        harness.plainIn.expectCancellation()
        harness.cipherIn.expectCancellation()
      }
    }

    "not write an alert to a cancelled transport output in the legacy actor" in {
      assertAllStagesStopped {
        val harness = newHarness(closing = EagerClose, useLegacyActor = true, negotiatedPacketSize = TlsRecord.size,
          negotiatedApplicationSize = 1)
        finishInitialHandshake(harness)
        harness.cipherIn.sendNext(TlsRecord)
        harness.plainOut.expectNext().asInstanceOf[SessionBytes].bytes shouldBe ByteString("A")
        harness.cipherIn.expectRequest()

        harness.engine.wrapOnLocalFailure = true
        val failure = new SSLException("local read failed")
        harness.engine.unwrapFailure = failure
        // There is no plaintext demand, so this record is still waiting when the transport output is cancelled.
        harness.cipherIn.sendNext(TlsRecord)
        harness.cipherOut.request(1)
        harness.cipherOut.cancel()
        harness.plainOut.request(1)

        (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
        harness.engine.wrapCalls shouldBe 0
      }
    }

    for (stuck <- List(true, false)) {
      val problem = if (stuck) "makes no progress" else "fails"
      s"complete the legacy actor when the closing write $problem after transport EOF" in {
        assertAllStagesStopped {
          val harness = newHarness(wrapOnCloseInbound = true, useLegacyActor = true)
          finishInitialHandshake(harness)
          // Leave accepted plaintext behind, which makes the actor write again after the EOF.
          harness.plainIn.sendNext(SendBytes(ByteString("a" * 65536)))
          harness.cipherOut.requestNext(ApplicationCiphertext)
          if (stuck) harness.engine.needWrapWithoutProgress = true
          else harness.engine.nextWrapFailure = new SSLException("local close wrap failed")

          harness.cipherIn.sendComplete()
          harness.cipherOut.request(1)

          harness.plainOut.expectComplete()
          harness.cipherOut.expectComplete()
          harness.plainIn.expectCancellation()
          harness.engine.wrapCalls shouldBe 2
        }
      }
    }

    for (cleanClose <- List(true, false)) {
      val end = if (cleanClose) "an orderly peer close" else "transport EOF"
      s"complete the legacy actor on $end when the engine has nothing to write but plaintext is left" in {
        assertAllStagesStopped {
          val harness = newHarness(useLegacyActor = true)
          finishInitialHandshake(harness)
          harness.plainIn.sendNext(SendBytes(ByteString("a" * 65536)))
          harness.cipherOut.requestNext(ApplicationCiphertext)

          if (cleanClose) {
            harness.engine.closeInboundOnNextUnwrap = true
            harness.cipherIn.sendNext(TlsRecord)
          } else harness.cipherIn.sendComplete()

          harness.plainOut.expectComplete()
          harness.cipherOut.expectComplete()
          harness.plainIn.expectCancellation()
          harness.engine.wrapCalls shouldBe 1
        }
      }
    }

    "fail plaintext output of the legacy actor when the reply to an orderly peer close fails" in {
      assertAllStagesStopped {
        val harness = newHarness(useLegacyActor = true)
        finishInitialHandshake(harness)
        // Leave accepted plaintext behind, so that the actor does not complete before it can write the reply.
        harness.plainIn.sendNext(SendBytes(ByteString("a" * 65536)))
        harness.cipherOut.requestNext(ApplicationCiphertext)
        val failure = new SSLException("local reply failed")
        harness.engine.nextWrapFailure = failure

        harness.engine.closeInboundOnNextUnwrap = true
        harness.engine.needWrapOnCloseInbound = true
        harness.cipherIn.sendNext(TlsRecord)
        harness.cipherOut.request(1)

        (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
        harness.cipherOut.expectComplete()
        harness.plainIn.expectCancellation()
      }
    }

    for (alertOnFailure <- Seq(true, false)) {
      s"flush deferred ciphertext before completing on an engine failure (alertOnFailure=$alertOnFailure)" in {
        assertAllStagesStopped {
          val scheduler = system.scheduler.asInstanceOf[DeferredZeroTimerScheduler]
          val harness = newHarness()
          harness.cipherOut.request(1)
          finishInitialHandshake(harness)

          val previous = scheduler.lastZeroDelay
          harness.plainIn.sendNext(SendBytes(ByteString("a")))
          awaitAssert(scheduler.lastZeroDelay should not be theSameInstanceAs(previous))
          val batchTimer = scheduler.lastZeroDelay
          scheduler.timePasses(1.millis)
          awaitAssert(scheduler.lastZeroDelay should not be theSameInstanceAs(batchTimer))
          val flushTimer = scheduler.lastZeroDelay
          harness.engine.applicationWraps shouldBe 1
          flushTimer.isCancelled shouldBe false

          val failure = new SSLException("bad record while write flush deferred")
          harness.engine.wrapOnLocalFailure = alertOnFailure
          harness.engine.unwrapFailure = failure
          harness.cipherIn.sendNext(TlsRecord)

          (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
          harness.plainIn.expectCancellationWithCause(failure)
          val expected =
            if (alertOnFailure) ApplicationCiphertext ++ CloseCiphertext
            else ApplicationCiphertext
          harness.cipherOut.expectNext(expected)
          harness.cipherOut.expectComplete()
          harness.cipherIn.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
          flushTimer.isCancelled shouldBe true
        }
      }
    }

    "deliver a pending close_notify when an inbound failure arrives before ciphertext demand" in {
      assertAllStagesStopped {
        val harness = newHarness(closing = EagerClose)
        finishInitialHandshake(harness)
        harness.engine.wrapOnCloseOutbound = true
        harness.plainIn.sendComplete()

        val failure = new SSLException("bad record while close_notify waits for demand")
        harness.engine.unwrapFailure = failure
        harness.cipherIn.sendNext(TlsRecord)

        (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
        harness.cipherOut.request(1)
        harness.cipherOut.expectNext(CloseCiphertext)
        harness.cipherOut.expectComplete()
        harness.cipherIn.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
      }
    }

    "not synthesize close_notify on an inbound failure before ciphertext demand when completion is ignored" in {
      assertAllStagesStopped {
        val harness = newHarness(closing = IgnoreComplete)
        finishInitialHandshake(harness)
        harness.engine.wrapOnCloseOutbound = true
        harness.plainIn.sendComplete()

        val failure = new SSLException("bad record with ignored completion")
        harness.engine.unwrapFailure = failure
        harness.cipherIn.sendNext(TlsRecord)

        (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
        harness.cipherOut.expectComplete()
        harness.cipherIn.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
        harness.engine.wrapCalls shouldBe 0
      }
    }

    "deliver a pending close_notify when peer EOF arrives in InboundClosedPhase before ciphertext demand" in {
      assertAllStagesStopped {
        val harness = newHarness(closing = IgnoreBoth, requestWrapOnSubsequentUnwrap = false)
        finishInitialHandshake(harness)
        harness.engine.wrapOnCloseOutbound = true
        harness.plainOut.cancel()
        harness.plainIn.sendComplete()
        harness.cipherIn.sendComplete()

        awaitAssert(harness.engine.closeInboundCalls shouldBe 1)
        harness.engine.closeOutboundCalls shouldBe 1
        harness.engine.wrapCalls shouldBe 0

        harness.cipherOut.request(1)
        harness.cipherOut.expectNext(CloseCiphertext)
        harness.cipherOut.expectComplete()
      }
    }

    "preserve an already wrapped close_notify when an inbound failure arrives in AwaitingClosePhase" in {
      assertAllStagesStopped {
        val harness = newHarness(closeOnInitialWrap = true)
        harness.cipherOut.request(1)
        awaitAssert(harness.engine.isOutboundDone shouldBe true)

        val failure = new SSLException("bad record after close_notify was wrapped")
        harness.engine.unwrapFailure = failure
        harness.cipherIn.sendNext(TlsRecord)

        (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
        harness.plainIn.expectCancellationWithCause(failure)
        harness.cipherOut.expectNext(CloseCiphertext)
        harness.cipherOut.expectComplete()
        harness.cipherIn.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
      }
    }

    for (alertOnFailure <- Seq(true, false)) {
      s"fail plaintext output when a handshake failure is deferred from a CLOSED unwrap to the next wrap " +
      s"(alertOnFailure=$alertOnFailure)" in {
        assertAllStagesStopped {
          val harness = newHarness(wrapOnCloseInbound = alertOnFailure, sessionProtocol = "TLSv1.3")
          val failure = new SSLException("certificate_unknown")
          harness.engine.closeInboundOnNextUnwrap = true
          harness.engine.needWrapOnCloseInbound = true
          harness.engine.nextWrapFailure = failure

          harness.plainOut.request(1)
          harness.cipherOut.request(1)
          harness.cipherIn.sendNext(TlsRecord)

          (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
          // An engine failure does not fail the transport, and a terminal alert is handed off to it.
          if (alertOnFailure) harness.cipherOut.expectNext(CloseCiphertext)
          harness.cipherOut.expectComplete()
          (harness.plainIn.expectCancellationWithCause[SSLException]() should be).theSameInstanceAs(failure)
          harness.cipherIn.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
          harness.engine.closeOutboundCalls shouldBe 0
          harness.sessionVerified.isCompleted shouldBe false
        }
      }
    }

    "wait for ciphertext demand before reporting a handshake failure deferred from a CLOSED unwrap" in {
      assertAllStagesStopped {
        val harness = newHarness(sessionProtocol = "TLSv1.3")
        val failure = new SSLException("certificate_unknown")
        harness.engine.closeInboundOnNextUnwrap = true
        harness.engine.needWrapOnCloseInbound = true
        harness.engine.nextWrapFailure = failure

        harness.plainOut.request(1)
        harness.cipherIn.sendNext(TlsRecord)
        awaitAssert(harness.engine.unwrapCount shouldBe 1)
        // The outcome of the handshake is not known until the engine has wrapped, so neither
        // plaintext side is settled yet.
        harness.plainOut.expectNoMessage(100.millis)
        harness.plainIn.expectNoMessage(100.millis)

        harness.cipherOut.request(1)
        (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
        harness.cipherOut.expectComplete()
        (harness.plainIn.expectCancellationWithCause[SSLException]() should be).theSameInstanceAs(failure)
      }
    }

    for (deferredFailure <- Seq(true, false)) {
      s"settle a CLOSED unwrap during the handshake after plaintext output cancellation " +
      s"(deferredFailure=$deferredFailure)" in {
        assertAllStagesStopped {
          val harness = newHarness(sessionProtocol = "TLSv1.3")
          val failure = new SSLException("certificate_unknown")
          harness.engine.closeInboundOnNextUnwrap = true
          harness.engine.needWrapOnCloseInbound = true
          if (deferredFailure) harness.engine.nextWrapFailure = failure

          harness.plainOut.request(1)
          harness.cipherIn.sendNext(TlsRecord)
          awaitAssert(harness.engine.unwrapCount shouldBe 1)
          // Cancelled while the wrap that settles the handshake waits for ciphertext demand.
          harness.plainOut.cancel()
          harness.cipherOut.request(1)

          // Still an engine failure, or an orderly close: neither fails the transport nor stalls.
          harness.cipherOut.expectComplete()
          if (deferredFailure)
            (harness.plainIn.expectCancellationWithCause[SSLException]() should be).theSameInstanceAs(failure)
          else harness.plainIn.expectCancellation()
          harness.cipherIn.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
        }
      }
    }

    "fail plaintext output when a renegotiation failure is deferred from a CLOSED unwrap to the next wrap" in {
      assertAllStagesStopped {
        val harness = newHarness(requestWrapOnSubsequentUnwrap = false)
        finishInitialHandshake(harness)
        harness.cipherOut.request(1)
        harness.plainIn.sendNext(NegotiateNewSession)
        awaitAssert(harness.engine.handshakesStarted shouldBe 2)

        val failure = new SSLException("handshake_failure")
        harness.engine.closeInboundOnNextUnwrap = true
        harness.engine.needWrapOnCloseInbound = true
        harness.engine.nextWrapFailure = failure
        harness.plainOut.request(1)
        harness.cipherIn.sendNext(TlsRecord)

        (harness.plainOut.expectError() should be).theSameInstanceAs(failure)
        harness.cipherOut.expectComplete()
        (harness.plainIn.expectCancellationWithCause[SSLException]() should be).theSameInstanceAs(failure)
      }
    }

    for (wrapClose <- Seq(true, false)) {
      s"complete when the peer closes during the initial handshake (wrapClose=$wrapClose)" in {
        assertAllStagesStopped {
          val harness = newHarness(wrapOnCloseInbound = wrapClose, sessionProtocol = "TLSv1.3")
          harness.engine.closeInboundOnNextUnwrap = true
          harness.engine.needWrapOnCloseInbound = true

          harness.plainOut.request(1)
          harness.cipherOut.request(1)
          harness.cipherIn.sendNext(TlsRecord)

          if (wrapClose) harness.cipherOut.expectNext(CloseCiphertext)
          harness.cipherOut.expectComplete()
          harness.plainOut.expectComplete()
          harness.plainIn.expectCancellation()
          harness.cipherIn.expectCancellation()
        }
      }
    }

    "bound the wait for ciphertext demand after an orderly peer close" in {
      assertAllStagesStopped {
        val harness = newHarness(requestWrapOnSubsequentUnwrap = false, sessionProtocol = "TLSv1.3")
        finishInitialHandshake(harness)
        harness.engine.wrapOnCloseOutbound = true
        harness.engine.closeInboundOnNextUnwrap = true

        harness.plainOut.request(1)
        harness.cipherIn.sendNext(TlsRecord)

        harness.plainOut.expectComplete()
        harness.plainIn.expectCancellation()
        harness.cipherOut.expectNoMessage(100.millis)

        system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(4.seconds)
        harness.cipherOut.expectComplete()
        harness.cipherIn.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
      }
    }

    "not start the peer-close timer while pending ciphertext waits to be pushed" in {
      assertAllStagesStopped {
        val scheduler = system.scheduler.asInstanceOf[DeferredZeroTimerScheduler]
        val harness = newHarness(
          requestWrapOnSubsequentUnwrap = false,
          sessionProtocol = "TLSv1.3",
          initialHandshakeNeedsWrap = true)
        harness.cipherOut.request(1)
        Await.result(harness.sessionVerified.future, remainingOrDefault)

        val timersBeforePeerClose = scheduler.nonZeroDelays
        harness.engine.wrapOnCloseOutbound = true
        harness.engine.closeInboundOnNextUnwrap = true
        harness.plainOut.request(1)
        harness.cipherIn.sendNext(TlsRecord)

        harness.plainOut.expectComplete()
        harness.plainIn.expectCancellation()
        scheduler.nonZeroDelays shouldBe timersBeforePeerClose

        scheduler.timePasses(1.millis)
        harness.cipherOut.expectNext(HandshakeCiphertext)
        awaitAssert(scheduler.nonZeroDelays shouldBe (timersBeforePeerClose + 1))

        scheduler.timePasses(2.seconds)
        harness.cipherOut.expectNoMessage(50.millis)

        scheduler.timePasses(2.seconds)
        harness.cipherOut.expectComplete()
        harness.cipherIn.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
      }
    }

    "deliver deferred application ciphertext across an orderly peer close before bounding the close reply" in {
      assertAllStagesStopped {
        val scheduler = system.scheduler.asInstanceOf[DeferredZeroTimerScheduler]
        val harness = newHarness(
          closing = IgnoreComplete,
          requestWrapOnSubsequentUnwrap = false,
          sessionProtocol = "TLSv1.3")
        harness.cipherOut.request(1)
        finishInitialHandshake(harness)

        val previous = scheduler.lastZeroDelay
        harness.plainIn.sendNext(SendBytes(ByteString("a")))
        awaitAssert(scheduler.lastZeroDelay should not be theSameInstanceAs(previous))
        val batchTimer = scheduler.lastZeroDelay
        scheduler.timePasses(1.millis)
        awaitAssert(scheduler.lastZeroDelay should not be theSameInstanceAs(batchTimer))
        harness.engine.applicationWraps shouldBe 1

        harness.engine.wrapOnCloseOutbound = true
        harness.engine.closeInboundOnNextUnwrap = true
        harness.plainOut.request(1)
        harness.cipherIn.sendNext(TlsRecord)

        harness.plainOut.expectComplete()
        harness.plainIn.expectCancellation()
        harness.cipherOut.expectNext(ApplicationCiphertext)

        scheduler.timePasses(2.seconds)
        harness.cipherOut.expectNoMessage(50.millis)

        scheduler.timePasses(2.seconds)
        harness.cipherOut.expectComplete()
        harness.cipherIn.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
      }
    }

    "close without waiting for peer handshake input while draining cancelled plaintext" in {
      val harness = newHarness(requestHandshakeAfterApplication = true)
      finishInitialHandshake(harness)
      harness.plainIn.sendNext(SendBytes(ByteString("a")))
      harness.plainIn.expectRequest()
      harness.plainOut.cancel()
      harness.plainIn.expectCancellation()

      harness.cipherOut.request(1)
      harness.cipherOut.expectNext(ApplicationCiphertext)
      harness.cipherOut.expectComplete()
      harness.cipherIn.expectCancellation()
      harness.engine.applicationBytes shouldBe 1
    }

    // The scripted engine answers the first post-handshake unwrap with NEED_WRAP, like a received
    // TLS 1.3 KeyUpdate that requests an update, and wraps the response before any plaintext.
    for (keyUpdateBeforeCancel <- Seq(true, false)) {
      val order = if (keyUpdateBeforeCancel) "before" else "after"
      s"keep draining accepted plaintext after a TLS 1.3 KeyUpdate received $order output cancellation" in {
        val harness = newHarness(sessionProtocol = "TLSv1.3", wrapHandshakeOnNeedWrap = true)
        finishInitialHandshake(harness)
        harness.plainIn.sendNext(SendBytes(ByteString("a")))
        harness.plainIn.expectRequest()
        if (keyUpdateBeforeCancel) {
          harness.cipherIn.sendNext(TlsRecord)
          awaitAssert(harness.engine.unwrapCount shouldBe 2)
        }
        harness.plainOut.cancel()
        harness.plainIn.expectCancellation()
        if (!keyUpdateBeforeCancel) {
          harness.cipherIn.sendNext(TlsRecord)
          awaitAssert(harness.engine.unwrapCount shouldBe 2)
        }

        // A KeyUpdate response is not a new handshake, so it must not discard the accepted plaintext.
        val sent = harness.cipherOut.toStrict(remainingOrDefault).foldLeft(ByteString.empty)(_ ++ _)
        sent shouldBe HandshakeCiphertext ++ ApplicationCiphertext
        harness.engine.applicationBytes shouldBe 1
      }
    }

    "stop draining when a TLS 1.2 engine needs to wrap during output cancellation" in {
      val harness = newHarness(sessionProtocol = "TLSv1.2", wrapHandshakeOnNeedWrap = true)
      finishInitialHandshake(harness)
      harness.plainIn.sendNext(SendBytes(ByteString("a")))
      harness.plainIn.expectRequest()
      harness.cipherIn.sendNext(TlsRecord)
      awaitAssert(harness.engine.unwrapCount shouldBe 2)
      harness.plainOut.cancel()
      harness.plainIn.expectCancellation()

      // TLS 1.2 NEED_WRAP may start a renegotiation, so draining must stop instead of waiting for it.
      harness.cipherOut.toStrict(remainingOrDefault) shouldBe empty
      harness.engine.applicationBytes shouldBe 0
    }

    "stop draining when the transport output is cancelled" in {
      val harness = newHarness()
      finishInitialHandshake(harness)
      harness.plainIn.sendNext(SendBytes(ByteString("a")))
      harness.plainIn.expectRequest()
      harness.plainOut.cancel()
      harness.plainIn.expectCancellation()

      harness.cipherOut.cancel()
      harness.cipherIn.expectCancellation()
      harness.engine.applicationWraps shouldBe 0
    }

    "complete without truncation when the transport output is cancelled before the initial handshake" in {
      val harness = newHarness()

      // No port has received an element or demand that would otherwise start the pump.
      harness.cipherOut.cancel()

      harness.plainIn.expectCancellation()
      harness.cipherIn.expectCancellation()
      harness.plainOut.expectComplete()
      harness.engine.unwrapCount shouldBe 0
      harness.engine.closeInboundCalls shouldBe 0
    }

    "report transport output cancellation without closing the established engine inbound" in {
      val harness = newHarness()
      finishInitialHandshake(harness)

      harness.cipherOut.cancel()

      harness.plainIn.expectCancellation()
      harness.cipherIn.expectCancellation()
      harness.plainOut.expectNext(SessionTruncated)
      harness.plainOut.expectComplete()
      harness.engine.closeInboundCalls shouldBe 0
    }

    "deliver a deferred initial close before completing the transport output" in {
      assertAllStagesStopped {
        val harness = newHarness(closeOnInitialWrap = true)
        harness.cipherOut.request(1)
        awaitAssert(harness.engine.isOutboundDone shouldBe true)
        harness.cipherIn.sendComplete()
        harness.plainIn.expectCancellation()
        harness.plainOut.expectComplete()

        system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(1.second)
        harness.cipherOut.expectNext(CloseCiphertext)
        harness.cipherOut.expectComplete()
      }
    }

    "drain a deferred initial close when plaintext input finishes during delayed cancellation" in {
      assertAllStagesStopped {
        val harness = newHarness(
          extraAttributes = Attributes(
            Attributes.CancellationStrategy(
              Attributes.CancellationStrategy.AfterDelay(1.second, Attributes.CancellationStrategy.PropagateFailure))),
          closeOnInitialWrap = true)
        harness.cipherOut.request(1)
        awaitAssert(harness.engine.isOutboundDone shouldBe true)
        harness.cipherIn.sendComplete()
        harness.plainOut.expectComplete()

        // The initial close is still held by the explicit scheduler. Finishing the
        // cancelled inlet must not complete the transport output ahead of the close.
        harness.plainIn.sendComplete()
        harness.cipherOut.expectNoMessage(100.millis)
        system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(100.millis)
        harness.cipherOut.expectNext(CloseCiphertext)
        harness.cipherOut.expectComplete()
      }
    }

    "drain the final inbound record when plaintext input finishes during delayed cancellation" in {
      assertAllStagesStopped {
        val harness = newHarness(
          extraAttributes = Attributes(
            Attributes.CancellationStrategy(
              Attributes.CancellationStrategy.AfterDelay(1.second, Attributes.CancellationStrategy.PropagateFailure))),
          negotiatedPacketSize = TlsRecord.size,
          negotiatedApplicationSize = 1)
        finishInitialHandshake(harness)
        // Exhaust plaintext demand, then leave one more record to drain.
        harness.cipherIn.sendNext(TlsRecord)
        harness.plainOut.expectNext().asInstanceOf[SessionBytes].bytes shouldBe ByteString("A")
        harness.cipherIn.sendNext(TlsRecord)
        harness.cipherIn.sendComplete()
        harness.cipherOut.cancel()
        harness.plainIn.sendComplete()

        harness.plainOut.expectNoMessage(100.millis)
        harness.plainOut.request(2)
        harness.plainOut.expectNext().asInstanceOf[SessionBytes].bytes shouldBe ByteString("A")
        harness.plainOut.expectNext(SessionTruncated)
        harness.plainOut.expectComplete()
      }
    }

    "preserve pending truncation when transport input finishes during delayed cancellation" in {
      assertAllStagesStopped {
        val harness = newHarness(
          extraAttributes = Attributes(
            Attributes.CancellationStrategy(
              Attributes.CancellationStrategy.AfterDelay(1.second, Attributes.CancellationStrategy.PropagateFailure))),
          negotiatedPacketSize = TlsRecord.size,
          negotiatedApplicationSize = 1)
        finishInitialHandshake(harness)
        // Finish the other inlet first and consume the last unit of plaintext demand.
        harness.plainIn.sendComplete()
        harness.cipherIn.sendNext(TlsRecord)
        harness.plainOut.expectNext().asInstanceOf[SessionBytes].bytes shouldBe ByteString("A")

        // No ciphertext remains. Cancelling the transport output queues SessionTruncated
        // and cancels the transport input, which can still finish before the delay expires.
        harness.cipherOut.cancel()
        harness.cipherIn.sendComplete()
        harness.plainOut.expectNoMessage(100.millis)
        harness.plainOut.request(1)
        harness.plainOut.expectNext(SessionTruncated)
        harness.plainOut.expectComplete()
        harness.engine.closeInboundCalls shouldBe 0
      }
    }

    "complete when transport output cancels before a deferred initial close is pushed" in {
      assertAllStagesStopped {
        val harness = newHarness(closeOnInitialWrap = true)
        harness.cipherOut.request(1)
        awaitAssert(harness.engine.isOutboundDone shouldBe true)
        // The first output is held by InitialOutputFlushTimer until the explicit scheduler advances.
        harness.cipherOut.expectNoMessage(100.millis)
        harness.cipherOut.cancel()

        harness.cipherIn.expectCancellation()
        harness.plainIn.expectCancellation()
        harness.plainOut.expectComplete()
        harness.engine.unwrapCount shouldBe 0
        harness.engine.closeInboundCalls shouldBe 0
        harness.sessionVerified.future.isCompleted shouldBe false
      }
    }

    "report transport output cancellation after the engine outbound has closed" in {
      val harness = newHarness(closing = EagerClose)
      finishInitialHandshake(harness)

      harness.plainIn.sendComplete()
      harness.cipherOut.request(1)
      awaitAssert(harness.engine.isOutboundDone shouldBe true)
      harness.cipherOut.cancel()

      harness.cipherIn.expectCancellation()
      harness.plainOut.expectNext(SessionTruncated)
      harness.plainOut.expectComplete()
      harness.engine.closeInboundCalls shouldBe 0
    }

    for {
      useLegacyActor <- List(false, true)
      bufferedInput <- List(false, true)
    } {
      val engine = if (useLegacyActor) "legacy actor" else "graph stage"
      s"report cancellation after transport input completes without closing inbound ($engine, buffered=$bufferedInput)" in {
        assertAllStagesStopped {
          val harness = newHarness(
            negotiatedPacketSize = TlsRecord.size,
            negotiatedApplicationSize = 1,
            useLegacyActor = useLegacyActor)
          finishInitialHandshake(harness)

          // Consume the handshake's remaining plaintext demand before completing transport input.
          harness.cipherIn.sendNext(TlsRecord)
          harness.plainOut.expectNext().asInstanceOf[SessionBytes].bytes shouldBe ByteString("A")
          if (bufferedInput) harness.cipherIn.sendNext(TlsRecord)
          // These probe calls enqueue completion, cancellation, then demand in that order.
          harness.cipherIn.sendComplete()
          harness.cipherOut.cancel()
          // With nothing left to decrypt, teardown releases the plaintext input without waiting for demand.
          if (!bufferedInput) harness.plainIn.expectCancellation()
          harness.plainOut.request(2)

          if (bufferedInput)
            harness.plainOut.expectNext().asInstanceOf[SessionBytes].bytes shouldBe ByteString("A")
          harness.plainOut.expectNext(SessionTruncated)
          harness.plainOut.expectComplete()
          if (bufferedInput) harness.plainIn.expectCancellation()
          harness.engine.closeInboundCalls shouldBe 0
        }
      }
    }

    for (useLegacyActor <- List(false, true)) {
      val engine = if (useLegacyActor) "legacy actor" else "graph stage"
      s"preserve an unwrap failure during transport output cancellation ($engine)" in {
        assertAllStagesStopped {
          val harness = newHarness(
            negotiatedPacketSize = TlsRecord.size,
            negotiatedApplicationSize = 1,
            useLegacyActor = useLegacyActor)
          finishInitialHandshake(harness)
          harness.cipherIn.sendNext(TlsRecord)
          harness.plainOut.expectNext().asInstanceOf[SessionBytes].bytes shouldBe ByteString("A")

          val failure = new SSLException("failed final inbound round")
          harness.engine.unwrapFailure = failure
          harness.cipherIn.sendNext(TlsRecord)
          harness.cipherOut.cancel()
          harness.plainOut.request(1)

          harness.plainOut.expectError() shouldBe failure
          harness.plainIn.expectCancellation()
          harness.cipherIn.expectCancellation()
          harness.engine.failedUnwraps shouldBe 1
        }
      }
    }

    for (closing <- Seq(IgnoreComplete, EagerClose)) {
      s"drain accepted plaintext when transport input completes during cancellation with $closing" in {
        val harness = newHarness(closing = closing)
        finishInitialHandshake(harness)
        harness.plainIn.sendNext(SendBytes(ByteString("a")))
        harness.plainIn.expectRequest()
        harness.plainOut.cancel()
        harness.plainIn.expectCancellation()
        harness.cipherIn.sendComplete()

        harness.cipherOut.request(1)
        harness.cipherOut.expectNext(ApplicationCiphertext)
        harness.cipherOut.expectComplete()
        harness.engine.applicationBytes shouldBe 1
      }
    }

    for (closing <- Seq(IgnoreCancel, IgnoreBoth)) {
      s"terminate when both outputs are cancelled with $closing and silent transport input" in {
        val harness = newHarness(closing = closing)
        finishInitialHandshake(harness)
        harness.plainOut.cancel()
        harness.cipherOut.cancel()

        harness.cipherIn.expectCancellation()
        harness.plainIn.expectCancellation()
      }
    }

    "fail transport when upstream fails during delayed cancellation" in {
      val harness = newHarness(requestWrapOnSubsequentUnwrap = false,
        extraAttributes = Attributes(
          Attributes.CancellationStrategy(
            Attributes.CancellationStrategy.AfterDelay(1.second, Attributes.CancellationStrategy.PropagateFailure))))
      finishInitialHandshake(harness)
      harness.plainIn.sendNext(SendBytes(ByteString("a")))
      harness.plainIn.expectRequest()
      harness.plainOut.cancel()
      // A second signal from the cancelled output proves that its cancellation was processed.
      harness.cipherIn.sendNext(TlsRecord)
      harness.cipherIn.expectRequest()
      awaitAssert(harness.engine.unwrapCount shouldBe 2)
      val failure = new RuntimeException("plaintext input failed during cancellation")
      harness.plainIn.sendError(failure)

      harness.cipherOut.expectError() shouldBe failure
      system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(1.second)
      harness.cipherIn.expectCancellation()
    }

    "preserve the accepted batch when upstream completes during delayed cancellation" in {
      val harness = newHarness(extraAttributes = Attributes(
        Attributes.CancellationStrategy(
          Attributes.CancellationStrategy.AfterDelay(1.second, Attributes.CancellationStrategy.PropagateFailure))))
      finishInitialHandshake(harness)
      harness.plainIn.sendNext(SendBytes(ByteString("a")))
      harness.plainIn.expectRequest()

      harness.plainOut.cancel()
      harness.plainIn.sendComplete()
      harness.cipherOut.request(1)
      harness.cipherOut.expectNext(ApplicationCiphertext)
      harness.cipherOut.expectComplete()
      harness.engine.applicationBytes shouldBe 1
      system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(1.second)
      harness.cipherIn.expectCancellation()
    }

    "close promptly on output cancellation during the initial handshake" in {
      val harness = newHarness()
      harness.plainIn.sendNext(SendBytes(ByteString("a")))
      harness.plainIn.expectRequest()
      harness.plainOut.cancel()

      harness.plainIn.expectCancellation()
      harness.cipherIn.expectCancellation()
      harness.cipherOut.expectComplete()
      harness.engine.applicationWraps shouldBe 0
    }

    "leave a queued session change unstarted once cancellation closes outbound" in {
      val harness = newHarness(requestHandshakeAfterApplication = true)
      finishInitialHandshake(harness)
      // The provider needs peer input after the write; another session is not ready to start.
      val payload = ByteString("a" * (TlsGraphStage.MaxBatchedApplicationBytes + 1))
      harness.cipherOut.request(2)
      harness.plainIn.sendNext(SendBytes(payload))
      harness.cipherOut.expectNext(ApplicationCiphertext)
      harness.plainIn.expectRequest()
      harness.plainIn.sendNext(NegotiateNewSession)
      harness.plainIn.expectRequest()

      harness.plainOut.cancel()
      harness.plainIn.expectCancellation()
      harness.cipherIn.expectCancellation()
      harness.cipherOut.expectComplete()
      harness.engine.handshakesStarted shouldBe 1
    }

    "drain only the current session before a queued renegotiation on output cancellation" in {
      val harness = newHarness()
      finishInitialHandshake(harness)

      harness.plainIn.sendNext(SendBytes(ByteString("a")))
      harness.plainIn.expectRequest()
      harness.plainIn.sendNext(NegotiateNewSession)
      harness.plainIn.expectRequest()
      harness.plainIn.sendNext(SendBytes(ByteString("b")))
      harness.plainIn.expectRequest()
      harness.plainOut.cancel()
      harness.plainIn.expectCancellation()

      harness.cipherOut.request(1)
      harness.cipherOut.expectNext(ApplicationCiphertext)
      harness.cipherOut.expectComplete()
      harness.cipherIn.expectCancellation()
      harness.engine.applicationBytes shouldBe 1
      harness.engine.handshakesStarted shouldBe 1
    }

    "complete when inbound closes before a deferred user batch runs" in {
      val harness = newHarness()
      finishInitialHandshake(harness)

      harness.plainIn.sendNext(SendBytes(ByteString("a")))
      harness.plainIn.expectRequest() // proves onPush ran before cipherIn completion
      harness.cipherIn.sendComplete()

      harness.cipherOut.expectComplete()
      harness.plainOut.expectComplete()
      harness.plainIn.expectCancellation()
    }

    "flush deferred cipher bytes before completing after inbound close" in {
      val harness = newHarness()
      finishInitialHandshake(harness)

      harness.cipherIn.sendNext(TlsRecord) // make the small user input bypass the user batch timer
      harness.cipherIn.expectRequest()
      awaitAssert(harness.engine.unwrapCount shouldBe 2)
      harness.plainIn.sendNext(SendBytes(ByteString("a")))
      harness.plainIn.expectRequest()
      harness.cipherOut.request(1)
      awaitAssert(harness.engine.applicationWraps shouldBe 1)
      harness.cipherOut.expectNoMessage(100.millis)

      harness.cipherIn.sendComplete()

      harness.cipherOut.expectNext(ApplicationCiphertext)
      harness.cipherOut.expectComplete()
      harness.plainOut.expectComplete()
      harness.plainIn.expectCancellation()
    }

    "complete without waiting for ciphertext demand when the transport has ended" in {
      assertAllStagesStopped {
        val harness = newHarness(wrapOnCloseInbound = true)
        finishInitialHandshake(harness)

        harness.cipherIn.sendComplete()

        harness.plainOut.expectComplete()
        harness.cipherOut.expectComplete()
        harness.plainIn.expectCancellation()
        harness.engine.wrapCalls shouldBe 0
      }
    }

    "wrap pending engine output before completing after inbound close" in {
      val harness = newHarness(wrapOnCloseInbound = true)
      finishInitialHandshake(harness)

      harness.cipherOut.request(1)
      harness.cipherIn.sendComplete()

      harness.cipherOut.expectNext(CloseCiphertext)
      harness.cipherOut.expectComplete()
      harness.plainOut.expectComplete()
      harness.plainIn.expectCancellation()
    }

    "grow an empty transport buffer and return only unique pooled buffers after termination" in {
      val tcp = pekko.io.Tcp(system)
      val poolBufferSize = tcp.Settings.DirectBufferSize
      assertAllStagesStopped {
        val harness = newHarness(requiredOutputSpace = poolBufferSize + 1)
        finishInitialHandshake(harness)

        harness.plainIn.sendNext(SendBytes(ByteString.fromArray(Array.fill[Byte](2048)(1))))
        harness.cipherOut.request(1)
        harness.cipherOut.expectNext(ApplicationCiphertext)
        harness.engine.overflowWraps shouldBe 1
        harness.engine.largestOutputCapacity should be > poolBufferSize

        harness.cipherIn.sendComplete()
        harness.cipherOut.expectComplete()
        harness.plainOut.expectComplete()
        harness.plainIn.expectCancellation()
      }

      // Hold the entire free list at once to detect oversized buffers and duplicate releases.
      val buffers = Vector.fill(tcp.Settings.MaxDirectBufferPoolSize)(tcp.bufferPool.acquire())
      try {
        buffers.foreach { buffer =>
          buffer.isDirect shouldBe true
          buffer.capacity() shouldBe poolBufferSize
        }
        for (i <- buffers.indices; j <- 0 until i)
          (buffers(i) eq buffers(j)) shouldBe false
      } finally buffers.foreach(tcp.bufferPool.release)
    }

    "return to a pooled output buffer after a handshake lowers the capacity requirement" in {
      val poolBufferSize = pekko.io.Tcp(system).Settings.DirectBufferSize
      val harness = newHarness(requiredOutputSpace = poolBufferSize + 1)
      finishInitialHandshake(harness)
      val payload = SendBytes(ByteString.fromArray(Array.fill[Byte](2048)(1)))

      for (_ <- 1 to 2) {
        harness.plainIn.sendNext(payload)
        harness.cipherOut.request(1)
        harness.cipherOut.expectNext(ApplicationCiphertext)
      }
      // A real empty-buffer overflow sets a lower bound until the next completed handshake.
      harness.engine.overflowWraps shouldBe 1
      harness.engine.largestOutputCapacity should be > poolBufferSize
      harness.engine.requiredOutputSpace = 0
      harness.engine.largestOutputCapacity = 0

      harness.cipherOut.request(1)
      harness.plainIn.sendNext(NegotiateNewSession)
      awaitAssert(harness.engine.handshakesStarted shouldBe 2)
      harness.cipherIn.sendNext(TlsRecord)
      harness.cipherIn.expectRequest()
      awaitAssert(harness.engine.unwrapCount shouldBe 2)
      harness.engine.largestOutputCapacity = 0
      harness.plainIn.sendNext(payload)
      harness.cipherOut.expectNext(ApplicationCiphertext)
      harness.engine.largestOutputCapacity shouldBe poolBufferSize
      harness.engine.overflowWraps shouldBe 1

      harness.cipherIn.sendComplete()
      harness.cipherOut.expectComplete()
      harness.plainOut.expectComplete()
      harness.plainIn.expectCancellation()
    }

    "flush deferred cipher bytes before retrying an overflow without growing the buffer" in {
      val poolBufferSize = system.settings.config.getBytes("pekko.io.tcp.direct-buffer-size").toInt
      val harness = newHarness(requiredOutputSpace = poolBufferSize)
      finishInitialHandshake(harness)

      harness.cipherIn.sendNext(TlsRecord) // bypass the user batch timer for the first write
      harness.cipherIn.expectRequest()
      awaitAssert(harness.engine.unwrapCount shouldBe 2)
      harness.plainIn.sendNext(SendBytes(ByteString("a")))
      harness.plainIn.expectRequest()
      harness.cipherOut.request(1)
      awaitAssert(harness.engine.applicationWraps shouldBe 1)

      // The overflow is caused by buffered ciphertext, not an undersized empty buffer.
      harness.plainIn.sendNext(SendBytes(ByteString.fromArray(Array.fill[Byte](2048)(1))))
      harness.cipherOut.expectNext(ApplicationCiphertext)
      harness.cipherOut.request(1)
      harness.cipherOut.expectNext(ApplicationCiphertext)
      harness.engine.overflowWraps shouldBe 1
      harness.engine.applicationWraps shouldBe 2
      harness.engine.largestOutputCapacity shouldBe poolBufferSize

      harness.cipherIn.sendComplete()
      harness.cipherOut.expectComplete()
      harness.plainOut.expectComplete()
      harness.plainIn.expectCancellation()
    }
  }
}

class TlsGraphStageUnreadBufferSpec
    extends TlsGraphStageBufferTestBase(
      ConfigFactory.parseString("pekko.io.tcp.direct-buffer-size = 128 KiB")
        .withFallback(TlsGraphStageDeferredCloseSpec.config)) {

  "TlsGraphStage unread transport buffer" must {
    "leave the third pooled buffer available when the handshake leaves no unread bytes" in {
      assertUnreadBufferOwnership(replay = false)
    }

    "preserve the remaining record after FINISHED and return the lazily borrowed buffer" in {
      assertUnreadBufferOwnership(replay = true)
    }

    def assertUnreadBufferOwnership(replay: Boolean): Unit = {
      val pool = pekko.io.Tcp(system).bufferPool
      val seeded = Vector.fill(3)(pool.acquire())
      seeded.foreach(pool.release)

      val thirdAvailable = assertAllStagesStopped {
        val harness = newHarness(requestWrapOnSubsequentUnwrap = false, sessionProtocol = "TLSv1.2")
        if (replay) {
          // The scripted provider consumes one modeled record at FINISHED. The next has one application byte.
          val following = TlsRecord.dropRight(1) ++ ByteString(1.toByte, 'x'.toByte)
          harness.engine.handshakeRecordSize = TlsRecord.size
          harness.plainOut.request(1)
          harness.cipherIn.sendNext(TlsRecord ++ following)
          harness.cipherIn.expectRequest()
          awaitAssert(harness.engine.unwrapCount shouldBe 2)
          harness.engine.replayedInput shouldBe following
        } else finishInitialHandshake(harness)

        // The pool hands out the seeded buffers in reverse order. The first two remain in use by the stage.
        val available = pool.acquire()
        val unused =
          try available eq seeded.head
          finally pool.release(available)

        harness.cipherIn.sendComplete()
        harness.cipherOut.expectComplete()
        harness.plainOut.expectComplete()
        harness.plainIn.expectCancellation()
        unused
      }
      thirdAvailable shouldBe !replay

      val returned = Vector.fill(3)(pool.acquire())
      try seeded.forall(buffer => returned.exists(_ eq buffer)) shouldBe true
      finally returned.foreach(pool.release)
    }
  }
}

class TlsGraphStageHeapBufferSpec
    extends TlsGraphStageBufferTestBase(
      ConfigFactory.parseString("pekko.io.tcp.direct-buffer-size = 4096")
        .withFallback(TlsGraphStageDeferredCloseSpec.config)) {

  "TlsGraphStage heap buffers" must {
    "share one allocation between the two initial transport buffers" in {
      val harness = newHarness(negotiatedPacketSize = 32768)
      finishInitialHandshake(harness)
      harness.plainIn.sendNext(SendBytes(ByteString.fromArray(Array.fill[Byte](2048)(1))))
      harness.cipherOut.request(1)
      harness.cipherOut.expectNext(ApplicationCiphertext)

      harness.engine.inputArray.length shouldBe 8192 * 2
      (harness.engine.inputArray eq harness.engine.outputArray) shouldBe true
      harness.cipherIn.sendComplete()
      harness.cipherOut.expectComplete()
      harness.plainOut.expectComplete()
      harness.plainIn.expectCancellation()
    }
  }
}

class TlsGraphStageBufferGrowthSpec
    extends TlsGraphStageBufferTestBase(
      ConfigFactory.parseString("pekko.io.tcp.direct-buffer-size = 18432")
        .withFallback(TlsGraphStageDeferredCloseSpec.config)) {

  "TlsGraphStage buffer growth" must {
    for (duringHandshake <- Seq(false, true)) {
      val phase = if (duringHandshake) "during the handshake" else "after the handshake"
      s"fail both outputs on empty-buffer overflow when the size estimate is unchanged $phase" in {
        assertAllStagesStopped {
          val harness = newHarness(sessionProtocol = "TLSv1.3")
          if (duringHandshake) harness.plainOut.request(1) else finishInitialHandshake(harness)
          // The active handshake session reports the same size; after the handshake there is no other estimate.
          harness.engine.overflowNextUnwrap = true
          harness.cipherIn.sendNext(TlsRecord)

          val failure = harness.plainOut.expectError()
          failure shouldBe a[IllegalStateException]
          failure.getMessage should startWith("SSLEngine needs more plaintext output space")
          (harness.cipherOut.expectError() should be).theSameInstanceAs(failure)
          harness.plainIn.expectCancellationWithCause(failure)
          harness.cipherIn.expectCancellationWithCause(failure)
          harness.engine.handshakeSessionReads shouldBe (if (duringHandshake) 1 else 0)
          harness.engine.overflowUnwraps shouldBe 1
          harness.engine.unwrapCount shouldBe (if (duringHandshake) 0 else 1)
        }
      }
    }

    for (acceptSession <- Seq(true, false)) {
      val outcome = if (acceptSession) "accepted" else "rejected"
      s"hold pre-FINISHED plaintext across BUFFER_OVERFLOW until session verification is $outcome" in {
        val rejected = new IllegalArgumentException("handshake rejected after buffered overflow")
        assertAllStagesStopped {
          val harness = newHarness(
            requestWrapOnSubsequentUnwrap = false,
            sessionProtocol = "TLSv1.2",
            verify = _ => if (acceptSession) Success(()) else Failure(rejected))
          harness.engine.preFinishPlaintextBeforeOverflow = 4096
          harness.plainOut.request(2)
          harness.cipherIn.sendNext(TlsRecord)

          if (acceptSession) {
            val bytes = harness.plainOut.expectNext().asInstanceOf[SessionBytes].bytes
            harness.sessionVerified.future.isCompleted shouldBe true
            bytes shouldBe ByteString.fromArray(Array.fill[Byte](4096)(0x42.toByte))
            harness.engine.overflowUnwraps shouldBe 1
            harness.plainOut.cancel()
            harness.plainIn.expectCancellation()
            harness.cipherIn.expectCancellation()
            harness.cipherOut.expectComplete()
          } else {
            (harness.plainOut.expectError() should be).theSameInstanceAs(rejected)
            (harness.cipherOut.expectError() should be).theSameInstanceAs(rejected)
            harness.plainIn.expectCancellationWithCause(rejected)
            harness.cipherIn.expectCancellationWithCause(rejected)
            harness.engine.overflowUnwraps shouldBe 1
          }
        }
      }
    }

    "fail if pre-FINISHED BUFFER_OVERFLOW makes no progress after buffer growth" in {
      assertAllStagesStopped {
        val harness = newHarness(requestWrapOnSubsequentUnwrap = false, sessionProtocol = "TLSv1.2")
        harness.engine.preFinishPlaintextBeforeOverflow = 4096
        harness.engine.overflowUnconditionally = true
        harness.plainOut.request(1)
        harness.cipherIn.sendNext(TlsRecord)

        val failure = harness.plainOut.expectError()
        failure shouldBe a[IllegalStateException]
        failure.getMessage should include("needs more plaintext output space")
        (harness.cipherOut.expectError() should be).theSameInstanceAs(failure)
        harness.plainIn.expectCancellationWithCause(failure)
        harness.cipherIn.expectCancellationWithCause(failure)
        harness.engine.overflowUnwraps shouldBe 2
      }
    }

    "avoid querying session sizes for an ordinary partial record" in {
      val harness = newHarness(negotiatedPacketSize = 32768)
      finishInitialHandshake(harness)
      val sessionQueries = harness.engine.sessionQueries
      harness.cipherIn.sendNext(TlsRecord)
      harness.cipherIn.expectRequest()
      awaitAssert(harness.engine.underflowUnwraps shouldBe 1)
      harness.plainOut.cancel()
      harness.cipherOut.cancel()
      harness.cipherIn.expectCancellation()
      harness.plainIn.expectCancellation()
      // Cancellation is processed after the stage handles the BUFFER_UNDERFLOW result.
      harness.engine.sessionQueries shouldBe sessionQueries
    }

    for (applicationSize <- Seq(0, 32700)) {
      s"grow inbound buffers after session sizes increase (application size $applicationSize)" in {
        val packetSize = 32768
        val harness = newHarness(negotiatedPacketSize = packetSize, negotiatedApplicationSize = applicationSize)
        finishInitialHandshake(harness)
        val bodySize = packetSize - 5
        val record = ByteString(23.toByte, 3.toByte, 3.toByte, (bodySize >> 8).toByte, bodySize.toByte) ++
          ByteString.fromArray(Array.fill[Byte](bodySize)(1))

        harness.cipherIn.sendNext(record)
        harness.plainOut.expectNext().asInstanceOf[SessionBytes].bytes shouldBe
        ByteString.fromArray(Array.fill[Byte](math.max(1, applicationSize))(0x41.toByte))
        harness.engine.unwrapCount shouldBe 2
        if (applicationSize == 0) harness.engine.underflowUnwraps should be > 0
        else harness.engine.overflowUnwraps should be > 0

        harness.plainIn.sendNext(SendBytes(ByteString.fromArray(Array.fill[Byte](65536)(1))))
        harness.cipherOut.request(1)
        harness.cipherOut.expectNext(ApplicationCiphertext)
        harness.engine.largestOutputCapacity should be >= packetSize

        // Successful records reset the retry guard; the connection can process more than eight records.
        for (_ <- 1 to 10) {
          harness.plainOut.request(1)
          harness.cipherIn.sendNext(record)
          harness.plainOut.expectNext().asInstanceOf[SessionBytes].bytes.size shouldBe math.max(1, applicationSize)
        }
        harness.plainOut.request(1)
        harness.cipherIn.sendComplete()
        harness.cipherOut.expectComplete()
        harness.plainOut.expectComplete()
        harness.plainIn.expectCancellation()
      }
    }

  }
}

class DeferredZeroTimerScheduler(config: Config, log: LoggingAdapter, threadFactory: ThreadFactory)
    extends ExplicitlyTriggeredScheduler(config, log, threadFactory) {

  @volatile var lastZeroDelay: Cancellable = _
  private val nonZeroDelayCounter = new AtomicInteger(0)
  def nonZeroDelays: Int = nonZeroDelayCounter.get()

  override def scheduleOnce(delay: FiniteDuration, runnable: Runnable)(implicit
      executor: ExecutionContext): Cancellable =
    if (delay <= Duration.Zero) {
      val cancellable = super.scheduleOnce(1.millis, runnable)
      lastZeroDelay = cancellable
      cancellable
    } else {
      nonZeroDelayCounter.incrementAndGet()
      super.scheduleOnce(delay, runnable)
    }
}

object TlsGraphStageDeferredCloseSpec {
  val config: Config =
    ConfigFactory
      .parseString(
        s"""pekko.scheduler.implementation = "${classOf[DeferredZeroTimerScheduler].getName}"
           |pekko.io.tcp.direct-buffer-pool-limit = 8
           |""".stripMargin)
      .withFallback(ConfigFactory.parseString(TlsSpec.configOverrides))
}
