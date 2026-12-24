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

import java.util.concurrent.{ ConcurrentLinkedQueue, ThreadFactory }
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.{ Await, ExecutionContext }
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.util.Success

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.{ ActorSystem, Cancellable, LightArrayRevolverScheduler }
import pekko.event.LoggingAdapter
import pekko.stream._
import pekko.stream.TLSProtocol._
import pekko.stream.impl.io.{ TlsGraphStage, TlsModule }
import pekko.stream.scaladsl._
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped
import pekko.util.ByteString

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.typesafe.config.{ Config, ConfigException, ConfigFactory }

object TlsGraphStageIdleBufferSchedulingSpec {
  // The stock scheduler refuses this delay with a 10 ms tick, without waiting for it.
  val RejectedIdleDelay: FiniteDuration = 365.days
  val ConfiguredIdleDelay: FiniteDuration = 173.seconds
  val OverrideIdleDelay: FiniteDuration = 271.seconds
  val ConfigKey = "pekko.stream.materializer.tls.idle-transport-buffer-return"

  val config: Config =
    ConfigFactory.parseString(s"""
      pekko.scheduler.implementation = "${classOf[TlsIdleDelayObservingScheduler].getName}"
      pekko.scheduler.tick-duration = 10 ms
      pekko.io.tcp.direct-buffer-size = 128 KiB
      """).withFallback(ConfigFactory.parseString(TlsSpec.configOverrides))

  def loopback(
      clientAttributes: Attributes = Attributes.none,
      legacy: Boolean = false): Flow[SslTlsOutbound, ByteString, NotUsed] = {
    val protocol = "TLSv1.3"
    val sslContext = TlsSpec.initSslContext(protocol)

    def tls(client: Boolean) = {
      def createEngine() = {
        val engine = sslContext.createSSLEngine()
        engine.setUseClientMode(client)
        engine.setEnabledProtocols(Array(protocol))
        engine
      }

      if (legacy)
        BidiFlow.fromGraph(TlsModule(Attributes.none, () => createEngine(), _ => Success(()), EagerClose))
      else {
        val attributes =
          if (client) TlsGraphStage.StreamTlsAttributes and clientAttributes
          else TlsGraphStage.StreamTlsAttributes
        BidiFlow.fromGraph(new TlsGraphStage(() => createEngine(), _ => Success(()), EagerClose))
          .withAttributes(attributes)
      }
    }

    val echo = Flow[SslTlsInbound].map {
      case SessionBytes(_, bytes) => SendBytes(bytes)
      case SessionTruncated       => throw new IllegalStateException("server received unexpected TLS truncation")
    }

    tls(client = true).atop(tls(client = false).reversed).join(echo).map {
      case SessionBytes(_, bytes) => bytes
      case SessionTruncated       => throw new IllegalStateException("client received unexpected TLS truncation")
    }
  }
}

class TlsIdleDelayObservingScheduler(config: Config, log: LoggingAdapter, threadFactory: ThreadFactory)
    extends LightArrayRevolverScheduler(config, log, threadFactory) {
  private val rejections = new AtomicInteger
  private val accepted = new ConcurrentLinkedQueue[FiniteDuration]
  def rejectedIdleTimers: Int = rejections.get()
  def acceptedIdleDelays: Set[FiniteDuration] = accepted.iterator().asScala.toSet

  override def scheduleOnce(delay: FiniteDuration, runnable: Runnable)(implicit
      executor: ExecutionContext): Cancellable =
    try {
      val timer = super.scheduleOnce(delay, runnable)
      if (delay == TlsGraphStageIdleBufferSchedulingSpec.ConfiguredIdleDelay ||
        delay == TlsGraphStageIdleBufferSchedulingSpec.OverrideIdleDelay) {
        val _ = accepted.add(delay)
      }
      timer
    } catch {
      case ex: IllegalArgumentException if delay == TlsGraphStageIdleBufferSchedulingSpec.RejectedIdleDelay =>
        val _ = rejections.incrementAndGet()
        throw ex
    }
}

class TlsGraphStageIdleBufferSchedulingSpec extends StreamSpec(TlsGraphStageIdleBufferSchedulingSpec.config) {
  import TlsGraphStageIdleBufferSchedulingSpec._

  "TlsGraphStage idle buffer scheduling" must {
    "keep TLS live and not retry when the optional idle delay is rejected" in assertAllStagesStopped {
      val scheduler = system.scheduler.asInstanceOf[TlsIdleDelayObservingScheduler]
      val rejectionsBefore = scheduler.rejectedIdleTimers
      val (input, output) = Source.queue[SslTlsOutbound](8)
        .via(loopback(Attributes(TlsGraphStage.IdleTransportBufferReturn(RejectedIdleDelay))))
        .toMat(Sink.queue[ByteString]())(Keep.both)
        .run()

      List(ByteString("a" * 2048), ByteString("b" * 3072), ByteString("c" * 4096)).foreach { expected =>
        input.offer(SendBytes(expected)) shouldBe QueueOfferResult.Enqueued
        Await.result(output.pull(), remainingOrDefault) shouldBe Some(expected)
        awaitAssert((scheduler.rejectedIdleTimers - rejectionsBefore) shouldBe 1, 3.seconds)
      }
      input.complete()
      Await.result(output.pull(), remainingOrDefault) shouldBe None
      awaitAssert((scheduler.rejectedIdleTimers - rejectionsBefore) shouldBe 1, 3.seconds)
    }
  }
}

class TlsGraphStageIdleBufferConfigSpec extends AnyWordSpec with Matchers {
  import TlsGraphStageIdleBufferSchedulingSpec._

  private val deadline = 10.seconds

  private def withSystem[A](settings: String)(test: ActorSystem => A): A = {
    val system = ActorSystem("tls-idle-buffer-config",
      ConfigFactory.parseString(settings).withFallback(config))
    try test(system)
    finally {
      val _ = Await.result(system.terminate(), deadline)
    }
  }

  private def awaitExpectedDelays(system: ActorSystem, expected: Set[FiniteDuration]): org.scalatest.Assertion = {
    val waitDeadline = 3.seconds.fromNow
    while (observedDelays(system) != expected && waitDeadline.hasTimeLeft()) {
      Thread.sleep(10)
    }
    observedDelays(system) shouldBe expected
  }

  private def exchange(
      system: ActorSystem,
      clientAttributes: Attributes = Attributes.none,
      legacy: Boolean = false,
      expectedDelays: Option[Set[FiniteDuration]] = None): org.scalatest.Assertion = {
    implicit val materializer: Materializer = SystemMaterializer(system).materializer
    val payload = ByteString("x" * 2048)
    assertAllStagesStopped {
      val (input, output) = Source.queue[SslTlsOutbound](8)
        .via(loopback(clientAttributes, legacy))
        .toMat(Sink.queue[ByteString]())(Keep.both)
        .run()

      input.offer(SendBytes(payload)) shouldBe QueueOfferResult.Enqueued
      Await.result(output.pull(), deadline) shouldBe Some(payload)
      // Observe idle timer scheduling while both async TLS islands are still in BidirectionalPhase before close_notify.
      expectedDelays.foreach(expected => awaitExpectedDelays(system, expected))
      input.complete()
      Await.result(output.pull(), deadline) shouldBe None
    }
  }

  private def observedDelays(system: ActorSystem): Set[FiniteDuration] =
    system.scheduler.asInstanceOf[TlsIdleDelayObservingScheduler].acceptedIdleDelays

  "TLS idle transport buffer configuration" must {
    "default to off" in withSystem("") { system =>
      system.settings.config.getString(ConfigKey) shouldBe "off"
      exchange(system)
      observedDelays(system) shouldBe empty
    }

    for (disabled <- Seq("false", "OFF", "\" off \"", "\" FaLsE \"")) {
      s"disable idle buffer return for $disabled" in withSystem(s"$ConfigKey = $disabled") { system =>
        exchange(system)
        observedDelays(system) shouldBe empty
      }
    }

    "use a positive duration from the materializing ActorSystem" in
    withSystem(s"$ConfigKey = $ConfiguredIdleDelay") { system =>
      exchange(system, expectedDelays = Some(Set(ConfiguredIdleDelay)))
      observedDelays(system) shouldBe Set(ConfiguredIdleDelay)
    }

    "respect the internal per-stage override before the ActorSystem setting" in
    withSystem(s"$ConfigKey = $ConfiguredIdleDelay") { system =>
      exchange(
        system,
        Attributes(TlsGraphStage.IdleTransportBufferReturn(OverrideIdleDelay)),
        expectedDelays = Some(Set(ConfiguredIdleDelay, OverrideIdleDelay)))
      observedDelays(system) shouldBe Set(ConfiguredIdleDelay, OverrideIdleDelay)
    }

    "reject a non-positive configured duration for the GraphStage engine" in
    withSystem(s"$ConfigKey = 0 seconds") { system =>
      implicit val materializer: Materializer = SystemMaterializer(system).materializer
      // The failure is asynchronous: a queue offer can already be rejected before we observe the stream error.
      val output = Source.maybe[SslTlsOutbound].via(loopback()).runWith(Sink.head)
      intercept[ConfigException.BadValue](Await.result(output, deadline)).getMessage should include(ConfigKey)
    }

    "not read the GraphStage setting in the legacy TLS engine" in
    withSystem(s"$ConfigKey = 0 seconds") { system =>
      exchange(system, legacy = true)
      observedDelays(system) shouldBe empty
    }
  }
}
