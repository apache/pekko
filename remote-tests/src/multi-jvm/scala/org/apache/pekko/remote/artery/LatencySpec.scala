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

import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

import scala.concurrent.duration._

import org.HdrHistogram.Histogram

import org.apache.pekko
import pekko.actor._
import pekko.remote.RemotingMultiNodeSpec
import pekko.remote.testconductor.RoleName
import pekko.remote.testkit.MultiNodeConfig

import com.typesafe.config.ConfigFactory

/**
 * Two-node Artery latency benchmark, not a transport correctness or capacity guarantee.
 * Run with `remote-tests / MultiJvm / testOnly org.apache.pekko.remote.artery.LatencySpec`.
 * The LatencySpec settings below control round length, repetitions and message representation.
 *
 * The open-loop sender keeps its planned deadlines after a pause. It does not cap the
 * catch-up burst because pacing overdue sends would change the load offered to the
 * transport. Compare the achieved and configured send rates.
 *
 * RTT (used by the existing CSV plots) starts at actual send, before message construction.
 * Scheduled-to-echo starts at the planned deadline, and send lateness ends at actual send.
 * All three are reported in microseconds and retain samples above ten seconds.
 *
 * With `real-message=on`, an unexpected echo ID (e.g. 2 instead of 1) fails the round
 * on receipt. If only the last echo is missing, there is no later ID to reveal the gap.
 * Raw mode pairs echoes by arrival order and checks payload size, not content or
 * same-size duplicates.
 *
 * In either mode, a timeout waiting for echoes fails the round and reports the received
 * and expected counts. A shortfall alone cannot distinguish a dropped echo from a late one.
 *
 * Each repetition has its own receiver. The echo actor replies to each message's sender.
 * Plots are used only after all distribution reporting succeeds. Timestamp bookkeeping,
 * the dedicated sender and echo routing affect benchmark measurements; compare
 * like-for-like configurations.
 */
object LatencySpec extends MultiNodeConfig {
  val first = role("first")
  val second = role("second")

  val barrierTimeout = 5.minutes

  commonConfig(debugConfig(on = false).withFallback(ConfigFactory.parseString(s"""
       # for serious measurements you should increase the totalMessagesFactor (30) and repeatCount (3)
       org.apache.pekko.test.LatencySpec.totalMessagesFactor = 1.0
       org.apache.pekko.test.LatencySpec.repeatCount = 1
       org.apache.pekko.test.LatencySpec.real-message = off
       pekko {
         loglevel = ERROR
         # avoid TestEventListener
         loggers = ["org.apache.pekko.event.Logging$$DefaultLogger"]
         testconductor.barrier-timeout = ${barrierTimeout.toSeconds}s
         actor {
           provider = remote
           serializers.test-message = "org.apache.pekko.remote.artery.TestMessageSerializer"
           serialization-bindings {
             "org.apache.pekko.remote.artery.TestMessage" = test-message
           }
         }
         remote.artery {
           enabled = on
           advanced.aeron.idle-cpu-level = 7

           advanced.inbound-lanes = 1

           # for serious measurements when running this test on only one machine
           # it is recommended to use external media driver
           # See remote/src/test/resources/aeron.properties
           # advanced.aeron.embedded-media-driver = off
           # advanced.aeron.aeron-dir = "remote/target/aeron"
           # on linux, use directory on ram disk, instead
           # advanced.aeron.aeron-dir = "/dev/shm/aeron"

           advanced.compression {
             actor-refs.advertisement-interval = 2 second
             manifests.advertisement-interval = 2 second
           }
         }
       }
       """)).withFallback(RemotingMultiNodeSpec.commonConfig))

  private[artery] def reportDistribution(
      testName: String,
      label: String,
      histogram: Histogram,
      reporter: BenchmarkFileReporter): Unit = {
    def percentile(p: Double): Double = histogram.getValueAtPercentile(p) / 1000.0
    reporter.reportResults(
      s"=== ${reporter.testName} $testName: $label " +
      f"50%%ile: ${percentile(50.0)}%.0f µs, " +
      f"90%%ile: ${percentile(90.0)}%.0f µs, " +
      f"99%%ile: ${percentile(99.0)}%.0f µs")
  }

  private[artery] def printTotal(
      testName: String,
      histogram: Histogram,
      totalDurationNanos: Long,
      reporter: BenchmarkFileReporter): LatencyPlots = {
    def percentile(p: Double): Double = histogram.getValueAtPercentile(p) / 1000.0
    val throughput = 1e9 * (histogram.getTotalCount - 1) / math.max(1L, totalDurationNanos)

    reporter.reportResults(
      s"=== ${reporter.testName} $testName: RTT " +
      f"50%%ile: ${percentile(50.0)}%.0f µs, " +
      f"90%%ile: ${percentile(90.0)}%.0f µs, " +
      f"99%%ile: ${percentile(99.0)}%.0f µs, " +
      f"rate: $throughput%,.0f msg/s")
    println("Histogram of RTT latencies in microseconds.")
    histogram.outputPercentileDistribution(System.out, 1000.0)

    LatencyPlots(
      PlotResult().add(testName, percentile(50.0)),
      PlotResult().add(testName, percentile(90.0)),
      PlotResult().add(testName, percentile(99.0)))
  }

  final case class TestSettings(
      testName: String,
      messageRate: Int, // msg/s
      payloadSize: Int,
      repeat: Int,
      realMessage: Boolean)

}

// The suite thread owns the report. Construct it only when the measuring role needs it.
private[artery] final class LatencyRunReport(isOwner: Boolean, create: () => BenchmarkFileReporter) {
  private var opened: Option[BenchmarkFileReporter] = None

  def get(): BenchmarkFileReporter = {
    require(isOwner, "only the measuring node can open a latency report")
    opened.getOrElse {
      val reporter = create()
      opened = Some(reporter)
      reporter
    }
  }

  def close(): Unit = {
    val reporter = opened
    opened = None
    reporter.foreach(_.close())
  }
}

class LatencySpecMultiJvmNode1 extends LatencySpec
class LatencySpecMultiJvmNode2 extends LatencySpec

abstract class LatencySpec extends RemotingMultiNodeSpec(LatencySpec) {

  import LatencySpec._

  val totalMessagesFactor = system.settings.config.getDouble("org.apache.pekko.test.LatencySpec.totalMessagesFactor")
  val repeatCount = system.settings.config.getInt("org.apache.pekko.test.LatencySpec.repeatCount")
  val realMessage = system.settings.config.getBoolean("org.apache.pekko.test.LatencySpec.real-message")

  var plots = LatencyPlots()

  override def initialParticipants = roles.size

  private val latencyRunReport = new LatencyRunReport(isNode(first), () => BenchmarkFileReporter("LatencySpec", system))

  lazy val reporterExecutor = Executors.newFixedThreadPool(1)
  def reporter(name: String): TestRateReporter = {
    val r = new TestRateReporter(name)
    reporterExecutor.execute(r)
    r
  }

  override def afterAll(): Unit = {
    try {
      reporterExecutor.shutdown()
      runOn(first) {
        println(plots.plot50.csv(system.name + "50"))
        println(plots.plot90.csv(system.name + "90"))
        println(plots.plot99.csv(system.name + "99"))
      }
    } finally {
      try latencyRunReport.close()
      finally super.afterAll()
    }
  }

  def identifyEcho(name: String = "echo", r: RoleName = second): ActorRef = {
    system.actorSelection(node(r) / "user" / name) ! Identify(None)
    expectMsgType[ActorIdentity].ref.get
  }

  val scenarios = List(
    TestSettings(testName = "warmup", messageRate = 10000, payloadSize = 100, repeat = repeatCount, realMessage),
    TestSettings(
      testName = "rate-100-size-100",
      messageRate = 100,
      payloadSize = 100,
      repeat = repeatCount,
      realMessage),
    TestSettings(
      testName = "rate-1000-size-100",
      messageRate = 1000,
      payloadSize = 100,
      repeat = repeatCount,
      realMessage),
    TestSettings(
      testName = "rate-10000-size-100",
      messageRate = 10000,
      payloadSize = 100,
      repeat = repeatCount,
      realMessage),
    TestSettings(
      testName = "rate-20000-size-100",
      messageRate = 20000,
      payloadSize = 100,
      repeat = repeatCount,
      realMessage),
    TestSettings(
      testName = "rate-1000-size-1k",
      messageRate = 1000,
      payloadSize = 1000,
      repeat = repeatCount,
      realMessage))

  private def test(testSettings: TestSettings): Unit = {
    import testSettings._

    def measure(): Unit = runOn(first) {
      val payload = ("0" * payloadSize).getBytes(StandardCharsets.UTF_8)
      // by default run for 2 seconds, but can be adjusted with the totalMessagesFactor
      val totalMessages = (2 * messageRate * totalMessagesFactor).toInt
      require(totalMessages >= 2, "LatencySpec requires at least two messages per round")
      val echo = identifyEcho()
      val fileReporter = latencyRunReport.get()
      val rep = reporter(testName)

      try for (n <- 1 to repeat) {
          val p = LatencyMeasurements.run(
            system,
            echo,
            testName,
            messageRate,
            payloadSize,
            totalMessages,
            ((totalMessages / messageRate) + 20).seconds)(
            index =>
              if (testSettings.realMessage)
                TestMessage(
                  id = index,
                  name = "abc",
                  status = index % 2 == 0,
                  description = "ABC",
                  payload = payload,
                  items = Vector(TestMessage.Item(1, "A"), TestMessage.Item(2, "B")))
              else payload,
            size => rep.onMessage(1, size)) { (measurements, elapsed) =>
            val p = printTotal(testName, measurements.roundTrip, elapsed, fileReporter)
            reportDistribution(testName, "Scheduled-to-echo", measurements.scheduledToEcho, fileReporter)
            reportDistribution(testName, "Send lateness", measurements.sendLateness, fileReporter)
            p
          }
          // Only use the last successful repeat for the plots.
          if (n == repeat) {
            plots = plots.copy(
              plot50 = plots.plot50.addAll(p.plot50),
              plot90 = plots.plot90.addAll(p.plot90),
              plot99 = plots.plot99.addAll(p.plot99))
          }
        }
      finally rep.halt()
    }

    LatencyMeasurements.runScenario(measure())(enterBarrier("after-" + testName))
  }

  "Latency of Artery" must {
    "start echo" in {
      runOn(second) {
        // just echo back
        system.actorOf(LatencyMeasurements.echoProps(), "echo")
      }
      enterBarrier("echo-started")
    }

    for (s <- scenarios) {
      s"be low for ${s.testName}, at ${s.messageRate} msg/s, payloadSize = ${s.payloadSize}, realMessage = $realMessage" in
      test(s)
    }

    // TODO add more tests

  }
}
