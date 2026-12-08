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

import scala.concurrent.Await

import org.apache.pekko
import pekko.stream.Attributes
import pekko.stream.TLSProtocol._
import pekko.stream.impl.io.TlsGraphStage
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped
import pekko.util.ByteString

import com.typesafe.config.{ Config, ConfigFactory }

abstract class TlsGraphStageWrapOutputModeSpec(config: Config, configuredHeap: Boolean)
    extends TlsGraphStageBufferTestBase(
      config.withFallback(ConfigFactory.parseString("pekko.io.tcp.direct-buffer-size = 64 KiB"))
        .withFallback(TlsGraphStageDeferredCloseSpec.config)) {

  for (overrideHeap <- List(None, Some(!configuredHeap))) {
    s"TLS wrap output heap=$configuredHeap override=$overrideHeap" must {
      "keep the configured output placement across growth, renegotiation, and EOF" in {
        assertAllStagesStopped {
          val expectedHeap = overrideHeap.getOrElse(configuredHeap)
          system.settings.config.getBoolean("pekko.stream.materializer.tls.heap-wrap-output") shouldBe configuredHeap
          val attributes = overrideHeap.fold(Attributes.none)(heap => Attributes(TlsGraphStage.WrapOutputOnHeap(heap)))
          val harness = newHarness(extraAttributes = attributes, sessionProtocol = "TLSv1.2")
          val payload = ByteString("data" * 512)

          finishInitialHandshake(harness)
          harness.cipherOut.request(1)
          harness.plainIn.sendNext(SendBytes(payload))
          val initialCiphertext = harness.cipherOut.expectNext()
          initialCiphertext shouldBe ApplicationCiphertext
          harness.engine.largestOutputCapacity shouldBe 65536
          Option(harness.engine.outputArray).map(_.length) shouldBe (if (expectedHeap) Some(65536) else None)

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
          Option(harness.engine.outputArray).map(_.length) shouldBe (if (expectedHeap) Some(65536) else None)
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
}

class TlsGraphStageWrapOutputDefaultSpec
    extends TlsGraphStageWrapOutputModeSpec(ConfigFactory.empty(), configuredHeap = false)

class TlsGraphStageWrapOutputHeapSpec
    extends TlsGraphStageWrapOutputModeSpec(
      ConfigFactory.parseString("pekko.stream.materializer.tls.heap-wrap-output = true"),
      configuredHeap = true)
