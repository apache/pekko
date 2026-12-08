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

import java.security.Security

import javax.net.ssl.SSLContext

import scala.concurrent.Await
import scala.concurrent.duration._
import scala.util.Success

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.io.TcpBufferPool
import pekko.stream._
import pekko.stream.TLSProtocol._
import pekko.stream.impl.io.TlsGraphStage
import pekko.stream.scaladsl._
import pekko.stream.scaladsl.GraphDSL.Implicits._
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.util.ByteString

import com.typesafe.config.ConfigFactory

class TlsGraphStageWrapOutputDefaultSpec
    extends TlsGraphStageBufferTestBase(
      ConfigFactory.parseString("pekko.io.tcp.direct-buffer-size = 64 KiB")
        .withFallback(TlsGraphStageDeferredCloseSpec.config)) {

  "TLS wrap output with an unrecognized provider" must {
    "use pooled output and keep the existing growth, renegotiation and EOF behavior" in {
      assertAllStagesStopped {
        val harness = newHarness(sessionProtocol = "TLSv1.2")
        val payload = ByteString("data" * 512)

        finishInitialHandshake(harness)
        harness.cipherOut.request(1)
        harness.plainIn.sendNext(SendBytes(payload))
        val initialCiphertext = harness.cipherOut.expectNext()
        initialCiphertext shouldBe ApplicationCiphertext
        harness.engine.largestOutputCapacity shouldBe 65536
        harness.engine.outputArray shouldBe null

        // Inject an external provider's larger output requirement. The stage must grow and retry.
        harness.engine.requiredOutputSpace = 65537
        harness.cipherOut.request(1)
        harness.plainIn.sendNext(SendBytes(payload))
        harness.cipherOut.expectNext(ApplicationCiphertext)
        harness.engine.overflowWraps shouldBe 1
        harness.engine.largestOutputCapacity shouldBe 131072
        harness.engine.outputArray.length shouldBe 131072

        harness.engine.requiredOutputSpace = 0
        harness.cipherOut.request(1)
        harness.plainIn.sendNext(NegotiateNewSession)
        awaitAssert(harness.engine.handshakesStarted shouldBe 2)
        harness.cipherIn.sendNext(TlsRecord)
        harness.cipherIn.expectRequest()
        awaitAssert(harness.engine.unwrapCount shouldBe 2)
        harness.engine.largestOutputCapacity = 0
        harness.engine.outputArray = null
        harness.plainIn.sendNext(SendBytes(payload))
        harness.cipherOut.expectNext(ApplicationCiphertext)
        harness.engine.largestOutputCapacity shouldBe 65536
        harness.engine.outputArray shouldBe null
        harness.engine.applicationBytes shouldBe payload.size * 3

        // Transport EOF must not initiate an outbound close alert (RFC 9846 section 6.1).
        val wrapsBeforeEof = harness.engine.wrapCalls
        harness.engine.wrapOnCloseOutbound = true
        harness.cipherOut.request(1)
        harness.cipherIn.sendComplete()
        harness.cipherOut.expectComplete()
        harness.plainOut.expectComplete()
        harness.plainIn.expectCancellation()
        harness.engine.closeInboundCalls shouldBe 1
        harness.engine.wrapCalls shouldBe wrapsBeforeEof
        initialCiphertext shouldBe ApplicationCiphertext
      }
    }
  }
}

class TlsGraphStageWrapOutputHeapSpec extends AnyWordSpec with Matchers {
  private final val BufferSize = 65536
  private val timeout = 10.seconds

  private def checkInitialPoolLoans(idleSetting: String, attributes: Attributes, expectedLoans: Int): Unit = {
    val sunJsse = Security.getProvider("SunJSSE")
    assume(sunJsse ne null, "These buffer placement checks require SunJSSE")
    val context = SSLContext.getInstance("TLSv1.3", sunJsse)
    context.init(null, null, null)
    if (expectedLoans == 1) {
      val fixture = context.createSSLEngine().getClass
      assume(
        fixture.getModule.getName == "java.base" && fixture.getName == "sun.security.ssl.SSLEngineImpl",
        s"This case requires the recognized SunJSSE engine, not ${fixture.getName}")
    }

    val config = ConfigFactory.parseString(s"""
      pekko.io.tcp.direct-buffer-size = $BufferSize
      pekko.stream.materializer.tls.idle-transport-buffer-return = $idleSetting
      """).withFallback(ConfigFactory.parseString(TlsSpec.configOverrides))
    implicit val system: ActorSystem = ActorSystem("tls-output-policy", config)
    try {
      implicit val materializer: Materializer = SystemMaterializer(system).materializer
      val pool = TcpBufferPool(system).bufferPool
      val seeded = Vector.fill(3)(pool.acquire())
      seeded.foreach(pool.release)
      assertAllStagesStopped {
        // Do not wrap the provider in an observer: placement depends on the actual engine class.
        val client = () => {
          val engine = context.createSSLEngine()
          engine.setUseClientMode(true)
          engine.setEnabledProtocols(Array("TLSv1.3"))
          engine
        }
        val (wireIn, wireOut) =
          RunnableGraph.fromGraph(GraphDSL.createGraph(TestSource[ByteString](), TestSink[ByteString]())(Keep.both) {
            implicit builder => (wireIn, wireOut) =>
              val stage = builder.add(
                BidiFlow.fromGraph(new TlsGraphStage(client, _ => Success(()), EagerClose))
                  .withAttributes(TlsGraphStage.StreamTlsAttributes and attributes))
              Source.maybe[SslTlsOutbound] ~> stage.in1
              wireIn                       ~> stage.in2
              stage.out1                   ~> wireOut
              stage.out2                   ~> Sink.ignore
              ClosedShape
          }).run()
        try {
          wireOut.request(1)
          val clientHello = wireOut.expectNext()
          clientHello.head shouldBe 22.toByte // An ordinary TLS handshake record.
          val available = Vector.fill(3)(pool.acquire())
          try {
            seeded.count(known => !available.exists(_ eq known)) shouldBe expectedLoans
          } finally available.foreach(pool.release)
        } finally wireOut.cancel()
        wireIn.expectCancellation()
      }
      val returned = Vector.fill(3 + expectedLoans)(pool.acquire())
      try seeded.foreach(known => returned.count(_ eq known) shouldBe 1)
      finally returned.foreach(pool.release)
    } finally {
      val _ = Await.result(system.terminate(), timeout)
    }
  }

  "TLS wrap output with an actual SunJSSE provider" must {
    "borrow only its input buffer if idle return is off" in
    checkInitialPoolLoans("off", Attributes.none, expectedLoans = 1)

    "keep both pooled buffers eligible if idle return is enabled" in
    checkInitialPoolLoans("1 hour", Attributes.none, expectedLoans = 2)

    "respect the internal pooled-direct benchmark control" in
    checkInitialPoolLoans("off", Attributes(TlsGraphStage.ForceDirectWrapOutput), expectedLoans = 2)
  }
}
