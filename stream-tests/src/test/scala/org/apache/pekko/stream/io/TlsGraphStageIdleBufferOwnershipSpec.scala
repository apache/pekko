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

import scala.concurrent.{ Await, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.io.TcpBufferPool
import pekko.stream.TLSProtocol._
import pekko.stream._
import pekko.stream.impl.io.TlsGraphStage
import pekko.stream.scaladsl._
import pekko.stream.stage.{ AsyncCallback, GraphStage, GraphStageLogic, InHandler, OutHandler }
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped
import pekko.testkit.ExplicitlyTriggeredScheduler
import pekko.util.ByteString

import com.typesafe.config.ConfigFactory

class TlsGraphStageIdleBufferOwnershipSpec
    extends TlsGraphStageBufferTestBase(
      ConfigFactory.parseString("pekko.io.tcp.direct-buffer-size = 128 KiB")
        .withFallback(TlsGraphStageDeferredCloseSpec.config)) {

  private val returnDelay = 1.second
  private val applicationRecord = ByteString(23.toByte, 3.toByte, 3.toByte, 0.toByte, 1.toByte, 'x'.toByte)
  private val closeRecord = ByteString(21.toByte, 3.toByte, 3.toByte, 0.toByte, 2.toByte, 1.toByte, 0.toByte)
  private val payload = ByteString("a" * 2048)
  private val pool = TcpBufferPool(system).bufferPool
  private val scheduler = system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler]

  private def start(
      park: Boolean = true,
      applicationPacketSize: Int = 0,
      extraAttributes: Attributes = Attributes.none): (DeferredCloseHarness, () => Unit) = {
    val barrier = Promise[AsyncCallback[Unit]]()
    val tap = Flow.fromGraph(new GraphStage[FlowShape[SslTlsInbound, SslTlsInbound]] {
      val in = Inlet[SslTlsInbound]("idleBufferBarrier.in")
      val out = Outlet[SslTlsInbound]("idleBufferBarrier.out")
      override val shape: FlowShape[SslTlsInbound, SslTlsInbound] = FlowShape(in, out)
      override def createLogic(attributes: Attributes): GraphStageLogic =
        new GraphStageLogic(shape) with InHandler with OutHandler {
          setHandlers(in, out, this)
          override def preStart(): Unit = {
            val _ = barrier.success(getAsyncCallback[Unit](_ => ()))
          }
          override def onPush(): Unit = push(out, grab(in))
          override def onPull(): Unit = pull(in)
        }
    })
    val attributes = if (park) Attributes(TlsGraphStage.IdleTransportBufferReturn(returnDelay)) else Attributes.none
    val harness = newHarness(
      closing = EagerClose,
      requestWrapOnSubsequentUnwrap = false,
      sessionProtocol = "TLSv1.2",
      extraAttributes = attributes and extraAttributes,
      negotiatedPacketSize = applicationPacketSize,
      plainOutputTap = Some(tap))
    val callback = Await.result(barrier.future, remainingOrDefault)
    // The tap and TLS share an interpreter. Its acknowledgement follows timer messages from this thread.
    val awaitInterpreterTurn: () => Unit = () => {
      val _ = Await.result(callback.invokeWithFeedback(()), remainingOrDefault)
    }
    harness.engine.handshakeRecordSize = TlsRecord.size
    finishInitialHandshake(harness)
    awaitInterpreterTurn()
    (harness, awaitInterpreterTurn)
  }

  private def withLoans(n: Int)(check: Vector[ByteBuffer] => Unit): Unit = {
    val loans = Vector.fill(n)(pool.acquire())
    try check(loans)
    finally loans.reverseIterator.foreach(pool.release)
  }

  private def withSeededPool(check: Vector[ByteBuffer] => Unit): Unit = {
    val seeded = Vector.fill(2)(pool.acquire())
    seeded.foreach(pool.release)
    assertAllStagesStopped(check(seeded))
    withLoans(8)(loans => seeded.foreach(seed => loans.count(_ eq seed) shouldBe 1))
  }

  private def expectSeedCount(seeded: Vector[ByteBuffer], count: Int): Unit =
    withLoans(2)(loans => seeded.count(seed => loans.exists(_ eq seed)) shouldBe count)

  private def expectDifferentLoans(harness: DeferredCloseHarness, held: Vector[ByteBuffer]): Unit = {
    // Observe the buffers passed to the provider; do not read memory that the stage may already have returned.
    val input = harness.engine.lastTransportInput
    val output = harness.engine.lastTransportOutput
    Seq(input, output).foreach { buffer =>
      buffer should not be null
      buffer.isDirect shouldBe true
      held.exists(_ eq buffer) shouldBe false
    }
    (input ne output) shouldBe true
  }

  private def close(harness: DeferredCloseHarness): Unit = {
    harness.engine.wrapOnCloseOutbound = true
    harness.plainIn.sendComplete()
    harness.cipherOut.request(1)
    harness.cipherOut.expectNext(CloseCiphertext)
    harness.engine.closeOnNextUnwrap = true
    harness.cipherIn.sendNext(closeRecord)
    harness.cipherOut.expectComplete()
    harness.plainOut.expectComplete()
    harness.cipherIn.expectCancellation()
  }

  "TlsGraphStage idle direct buffers" must {
    "retain both during a busy interval, return them while idle and resume on different loans" in {
      withSeededPool { seeded =>
        val (harness, awaitTurn) = start()
        scheduler.timePasses(returnDelay - 1.millis)
        awaitTurn()
        expectSeedCount(seeded, 0)

        harness.cipherOut.request(1)
        harness.plainIn.sendNext(SendBytes(payload))
        harness.cipherOut.expectNext(ApplicationCiphertext)
        awaitTurn()
        seeded.exists(_ eq harness.engine.lastTransportInput) shouldBe true
        seeded.exists(_ eq harness.engine.lastTransportOutput) shouldBe true
        scheduler.timePasses(1.millis)
        awaitTurn()
        expectSeedCount(seeded, 0)

        scheduler.timePasses(returnDelay)
        awaitTurn()
        harness.cipherOut.request(1) // demand alone must not reacquire the pair
        awaitTurn()
        withLoans(2) { loans =>
          seeded.forall(seed => loans.exists(_ eq seed)) shouldBe true
          // Keep both previous buffers borrowed by the test until both directions have resumed.

          harness.cipherIn.sendNext(applicationRecord)
          harness.cipherIn.expectRequest()
          harness.plainIn.sendNext(SendBytes(payload))
          harness.cipherOut.expectNext(ApplicationCiphertext)
          awaitTurn()
          harness.engine.replayedInput shouldBe applicationRecord
          harness.engine.applicationBytes shouldBe payload.size * 2
          expectDifferentLoans(harness, loans)
        }
        close(harness)
      }
    }

    "drop an empty application write buffer only while idle and restore its grown capacity on the next write" in {
      withSeededPool { seeded =>
        val (harness, awaitTurn) = start(extraAttributes = Attributes.inputBuffer(1, 1))
        val large = ByteString("b" * 12288)
        harness.cipherOut.request(3)
        harness.plainIn.sendNext(SendBytes(large))
        harness.cipherOut.expectNext(ApplicationCiphertext)
        val grown = harness.engine.lastWrapSource
        awaitTurn()

        scheduler.timePasses(returnDelay)
        awaitTurn()
        expectSeedCount(seeded, 0)
        harness.plainIn.sendNext(SendBytes(payload))
        harness.cipherOut.expectNext(ApplicationCiphertext)
        val busy = harness.engine.lastWrapSource
        awaitTurn()

        def awaitIdleReturn(): Unit = {
          scheduler.timePasses(returnDelay)
          awaitTurn()
          scheduler.timePasses(returnDelay)
          awaitTurn()
          expectSeedCount(seeded, 2)
        }

        awaitIdleReturn()
        harness.cipherIn.sendNext(applicationRecord)
        harness.cipherIn.expectRequest()
        val wraps = harness.engine.wrapCalls
        harness.plainIn.sendNext(SendBytes(ByteString.empty))
        awaitAssert(harness.engine.wrapCalls should be > wraps)
        val empty = harness.engine.lastWrapSource
        awaitTurn()
        // A read and an empty write may wake the transport pair, but a second idle return
        // must not replace the remembered application capacity with the empty buffer's zero.
        awaitIdleReturn()

        harness.plainIn.sendNext(SendBytes(payload))
        harness.cipherOut.expectNext(ApplicationCiphertext)
        val resumed = harness.engine.lastWrapSource
        close(harness)

        grown.capacity() shouldBe large.size
        (busy eq grown) shouldBe true
        empty.capacity() shouldBe 0
        (resumed ne grown) shouldBe true
        resumed.capacity() shouldBe large.size
        harness.engine.applicationBytes shouldBe large.size + 2 * payload.size
      }
    }

    "retain a partial record across the idle check and reacquire for closing after it is drained" in {
      withSeededPool { seeded =>
        val (harness, awaitTurn) = start()
        harness.cipherIn.sendNext(applicationRecord.take(3))
        harness.cipherIn.expectRequest()
        awaitTurn()

        scheduler.timePasses(returnDelay)
        awaitTurn()
        expectSeedCount(seeded, 0)
        harness.engine.unwrapCount shouldBe 1

        harness.cipherIn.sendNext(applicationRecord.drop(3))
        harness.cipherIn.expectRequest()
        awaitTurn()
        harness.engine.replayedInput shouldBe applicationRecord

        scheduler.timePasses(returnDelay)
        awaitTurn()
        withLoans(2) { loans =>
          seeded.forall(seed => loans.exists(_ eq seed)) shouldBe true
          close(harness)
          expectDifferentLoans(harness, loans)
        }
      }
    }

    "stay parked while waiting to deliver truncation after ciphertext output cancellation" in {
      withSeededPool { seeded =>
        val (harness, awaitTurn) = start(applicationPacketSize = applicationRecord.size)
        harness.cipherIn.sendNext(applicationRecord)
        harness.plainOut.expectNext().asInstanceOf[SessionBytes].bytes shouldBe ByteString("A")
        harness.cipherIn.expectRequest()

        // The record consumes the only application demand and dirties the first idle interval.
        scheduler.timePasses(returnDelay)
        awaitTurn()
        scheduler.timePasses(returnDelay)
        awaitTurn()
        expectSeedCount(seeded, 2)

        harness.cipherOut.cancel()
        harness.cipherIn.expectCancellation()
        harness.plainIn.expectCancellation()
        awaitTurn()

        // The stage is still alive with pending SessionTruncated and must not reborrow the pair.
        expectSeedCount(seeded, 2)
        harness.plainOut.request(1)
        harness.plainOut.expectNext(SessionTruncated)
        harness.plainOut.expectComplete()
        harness.engine.closeInboundCalls shouldBe 0
        harness.engine.wrapCalls shouldBe 0
      }
    }

    "retain the pair unless idle return is opted in" in {
      withSeededPool { seeded =>
        val (harness, awaitTurn) = start(park = false)
        harness.cipherOut.request(2)
        harness.plainIn.sendNext(SendBytes(payload))
        harness.cipherOut.expectNext(ApplicationCiphertext)
        val beforeIdle = harness.engine.lastWrapSource
        scheduler.timePasses(returnDelay * 2)
        awaitTurn()
        expectSeedCount(seeded, 0)
        harness.plainIn.sendNext(SendBytes(payload))
        harness.cipherOut.expectNext(ApplicationCiphertext)
        val resumed = harness.engine.lastWrapSource
        close(harness)
        (resumed eq beforeIdle) shouldBe true
      }
    }
  }
}
