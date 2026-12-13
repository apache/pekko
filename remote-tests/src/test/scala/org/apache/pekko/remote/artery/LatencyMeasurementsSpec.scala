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

package org.apache.pekko.remote.artery

import java.util.concurrent.{ CountDownLatch, TimeoutException }
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.{ Await, Future, Promise, blocking }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.testkit.{ PekkoSpec, TestProbe }

class LatencyMeasurementsSpec extends PekkoSpec {
  import LatencyMeasurements.{ Echoes, RoundPhase, Warmup }
  import system.dispatcher

  // Wait for the observable event before giving the real Await.ready an expired deadline.
  private final class ExpireAt(target: RoundPhase) extends ((RoundPhase, Deadline) => Deadline) {
    private val signal = Promise[Deadline]()

    def expire(): Unit = {
      signal.success(Deadline.now)
      ()
    }

    override def apply(phase: RoundPhase, end: Deadline): Deadline =
      if (phase == target) Await.result(signal.future, 3.seconds) else end
  }

  private def testMessage(index: Int): TestMessage =
    TestMessage(index, "test", true, "test", Array[Byte](1), Vector.empty)
  "Latency measurements" must {
    "retain fixed deadlines when the sender is delayed" in {
      val schedule = new LatencyMeasurements.SendSchedule(1000000000L, 1000)
      schedule.deadline(0) should ===(1001000000L)
      schedule.deadline(1) should ===(1002000000L)
      // A pause beyond both deadlines must not reset the schedule.
      val measurements = new LatencyMeasurements(2)
      measurements.recordSend(0, schedule.deadline(0), 1005000000L)
      measurements.recordEcho(0, 1006000000L)
      measurements.roundTrip.getValueAtPercentile(50) should be >= 1000000L
      measurements.roundTrip.getValueAtPercentile(50) should be < 1001000L
      measurements.scheduledToEcho.getValueAtPercentile(50) should be >= 5000000L
      measurements.sendLateness.getValueAtPercentile(50) should be >= 4000000L
      schedule.deadline(2) should ===(1003000000L)
    }

    "not accumulate rounding error at fractional nanosecond intervals" in {
      val schedule = new LatencyMeasurements.SendSchedule(0L, 300000)
      schedule.deadline(0) should ===(3333L)
      schedule.deadline(2) should ===(10000L)
      schedule.deadline(299999) should ===(1000000000L)
    }

    "reject out of order and duplicate IDs without recording invalid samples" in {
      val measurements = new LatencyMeasurements(2)
      measurements.recordSend(0, 10L, 12L)
      measurements.recordSend(1, 20L, 22L)
      intercept[IllegalArgumentException](measurements.recordEcho(-1, 25L))
      intercept[IllegalArgumentException](measurements.recordEcho(2, 25L))
      intercept[IllegalArgumentException](measurements.recordEcho(1, 25L))
      measurements.receivedCount should ===(0)
      measurements.roundTrip.getTotalCount should ===(0L)
      measurements.recordEcho(0, 25L)
      intercept[IllegalArgumentException](measurements.recordEcho(0, 26L))
      measurements.receivedCount should ===(1)
      measurements.recordEcho(1, 30L)
      intercept[IllegalArgumentException](measurements.recordEcho(2, 31L))
      measurements.roundTrip.getTotalCount should ===(2L)
    }

    "retain samples beyond the previous ten-second histogram limit" in {
      val measurements = new LatencyMeasurements(2)
      measurements.recordSend(0, 0L, 20000000000L)
      measurements.recordEcho(0, 20001000000L)
      measurements.roundTrip.getTotalCount should ===(1L)
      measurements.scheduledToEcho.getTotalCount should ===(1L)
      measurements.sendLateness.getTotalCount should ===(1L)
      measurements.scheduledToEcho.getValueAtPercentile(50) should be >= 20001000000L
    }

    "report identical RTT and scheduled latency for an on-time send" in {
      val measurements = new LatencyMeasurements(2)
      measurements.recordSend(0, 10L, 10L)
      measurements.recordEcho(0, 30L)
      measurements.roundTrip.getValueAtPercentile(50) should ===(20L)
      measurements.scheduledToEcho.getValueAtPercentile(50) should ===(20L)
      measurements.sendLateness.getValueAtPercentile(50) should ===(0L)
    }

    "measure send rate using the intervals between sends" in {
      val measurements = new LatencyMeasurements(2)
      measurements.recordSend(0, 0L, 10L)
      measurements.recordSend(1, 1000000000L, 1000000010L)
      measurements.sendRate should ===(1.0)
    }

    "support monotonic clock wraparound when computing elapsed time" in {
      val measurements = new LatencyMeasurements(2)
      val planned = Long.MaxValue - 10
      measurements.recordSend(0, planned, planned + 5)
      measurements.recordEcho(0, planned + 20)
      measurements.roundTrip.getValueAtPercentile(50) should ===(15L)
      measurements.scheduledToEcho.getValueAtPercentile(50) should ===(20L)
    }

    "reject invalid rates and early sends" in {
      intercept[IllegalArgumentException](new LatencyMeasurements.SendSchedule(0, 0))
      intercept[IllegalArgumentException](new LatencyMeasurements(1))
      val measurements = new LatencyMeasurements(2)
      intercept[IllegalArgumentException](measurements.recordSend(0, 10L, 9L))
    }
  }

  "An Artery latency benchmark round" must {
    "reply to the current sender even when the previous round still has messages in flight" in {
      val echo = system.actorOf(LatencyMeasurements.echoProps())
      val previous = TestProbe()
      val current = TestProbe()
      try {
        previous.send(echo, testMessage(0))
        previous.expectMsgType[TestMessage].id should ===(0L)
        current.send(echo, testMessage(1))
        current.expectMsgType[TestMessage].id should ===(1L)
        previous.send(echo, Array[Byte](2))
        current.send(echo, Array[Byte](3))
        previous.expectMsgType[Array[Byte]].toSeq should ===(Seq[Byte](2))
        current.expectMsgType[Array[Byte]].toSeq should ===(Seq[Byte](3))
      } finally {
        system.stop(echo)
      }
    }

    "cancel and join the generator when duplicate echoes fail validation" in {
      val echo = TestProbe()
      val receiverWatcher = TestProbe()
      val blockedGenerator = Promise[Thread]()
      val unblock = new CountDownLatch(1)
      val round = Future {
        blocking {
          LatencyMeasurements.run(system, echo.ref, "duplicate", 1000, 1, 2, 10.seconds, warmupMessages = 0)(
            index => {
              if (index == 1) {
                blockedGenerator.success(Thread.currentThread())
                unblock.await()
              }
              testMessage(index)
            },
            _ => ()) { (_, _) =>
            fail("A failed round must not be reported as a success")
          }
        }
      }
      try {
        val first = echo.expectMsgType[TestMessage]
        first.id should ===(0L)
        receiverWatcher.watch(echo.lastSender)
        val generatorThread = Await.result(blockedGenerator.future, 3.seconds)
        echo.reply(first)
        echo.reply(first)
        val ex = intercept[IllegalArgumentException](Await.result(round, 3.seconds))
        ex.getMessage should include("Expected message 1 but received 0")
        generatorThread.isAlive shouldBe false
        receiverWatcher.expectTerminated(echo.lastSender)
      } finally {
        unblock.countDown()
      }
    }

    "fail an incomplete raw round even when the generator sent all messages" in {
      val deadline = new ExpireAt(Echoes)
      val echo = TestProbe()
      val received = Promise[Unit]()
      val round = Future {
        blocking {
          LatencyMeasurements.run(system, echo.ref, "raw-shortfall", 1000, 1, 2, 2.seconds, warmupMessages = 0,
            deadlineFor = deadline)(
            index => Array(index.toByte),
            _ => { received.success(()); () }) { (_, _) =>
            fail("An incomplete raw round must not be reported as a success")
          }
        }
      }
      val first = echo.expectMsgType[Array[Byte]]
      first.toSeq should ===(Seq[Byte](0))
      echo.reply(first)
      echo.expectMsgType[Array[Byte]].toSeq should ===(Seq[Byte](1))
      Await.result(received.future, 3.seconds)
      deadline.expire()
      val ex = intercept[IllegalStateException](Await.result(round, 3.seconds))
      ex.getMessage should include("received 1/2 echoes")
      ex.getCause shouldBe a[TimeoutException]
    }

    "count raw shortfalls and wait for the current receive callback before returning" in {
      val deadline = new ExpireAt(Echoes)
      val echo = TestProbe()
      val receiverWatcher = TestProbe()
      val received = Promise[Unit]()
      val secondSendStarted = Promise[Unit]()
      val senderInterrupted = Promise[Unit]()
      val releaseSender = new CountDownLatch(1)
      val releaseReceiver = new CountDownLatch(1)
      val round = Future {
        blocking {
          LatencyMeasurements.run(system, echo.ref, "raw", 1000, 1, 2, 2.seconds, warmupMessages = 0,
            deadlineFor = deadline)(
            index => {
              if (index == 1) {
                secondSendStarted.success(())
                try releaseSender.await()
                catch {
                  case ex: InterruptedException =>
                    senderInterrupted.success(())
                    throw ex
                }
              }
              Array(index.toByte)
            },
            _ => {
              received.success(())
              blocking(releaseReceiver.await())
            }) { (_, _) =>
            fail("An incomplete raw round must not be reported as a success")
          }
        }
      }
      try {
        val first = echo.expectMsgType[Array[Byte]]
        first.toSeq should ===(Seq[Byte](0))
        receiverWatcher.watch(echo.lastSender)
        echo.reply(first)
        Await.result(received.future, 3.seconds)
        Await.result(secondSendStarted.future, 3.seconds)
        deadline.expire()
        Await.result(senderInterrupted.future, 3.seconds)
        intercept[TimeoutException](Await.ready(round, 100.millis))
        releaseReceiver.countDown()
        val ex = intercept[IllegalStateException](Await.result(round, 3.seconds))
        ex.getMessage should include("received 1/2 echoes")
        ex.getCause shouldBe a[TimeoutException]
        receiverWatcher.expectTerminated(echo.lastSender)
      } finally {
        releaseSender.countDown()
        releaseReceiver.countDown()
      }
    }

    "stop warm-up without starting measured sends if the round expires while warming up" in {
      val deadline = new ExpireAt(Warmup)
      val echo = TestProbe()
      val measuredSends = new AtomicInteger
      val round = Future {
        blocking {
          // Without explicit teardown this warm-up cannot naturally finish in the test's time budget.
          LatencyMeasurements.run(system, echo.ref, "warmup", 1000, 1, 2, 1.second, warmupMessages = 1000,
            deadlineFor = deadline)(
            index => {
              measuredSends.incrementAndGet()
              testMessage(index)
            },
            _ => ()) { (_, _) =>
            fail("A timed-out warm-up must not be reported as a success")
          }
        }
      }
      echo.expectMsgType[Array[Byte]].length should ===(0)
      val watcher = TestProbe()
      watcher.watch(echo.lastSender)
      deadline.expire()
      val ex = intercept[IllegalStateException](Await.result(round, 3.seconds))
      ex.getMessage should include("did not finish warming up")
      ex.getCause shouldBe a[TimeoutException]
      watcher.expectTerminated(echo.lastSender)
      measuredSends.get() should ===(0)
    }

    "propagate the original reporting error and let a subsequent round report successfully" in {
      val echo = system.actorOf(LatencyMeasurements.echoProps())
      val error = new TimeoutException("final distribution failed")
      def runRound[A](report: (LatencyMeasurements, Long) => A): A =
        LatencyMeasurements.run(system, echo, "reporting", 1000, 1, 2, 3.seconds, warmupMessages = 0)(
          testMessage,
          _ => ())(report)

      try {
        var reportCalls = 0
        var barriers = 0
        val thrown = intercept[TimeoutException] {
          LatencyMeasurements.runScenario {
            runRound { (measurements, _) =>
              measurements.receivedCount should ===(2)
              reportCalls += 1
              throw error
            }
          } { barriers += 1 }
        }
        barriers should ===(1)
        (thrown should be).theSameInstanceAs(error)
        reportCalls should ===(1)
        runRound((measurements, _) => measurements.roundTrip.getTotalCount) should ===(2L)
      } finally {
        system.stop(echo)
      }
    }

    "surface a failed barrier without masking an earlier measurement error" in {
      val measurement = new IllegalStateException("measurement failed")
      val barrier = new TimeoutException("barrier timed out")
      val primary = intercept[IllegalStateException] {
        LatencyMeasurements.runScenario(throw measurement)(throw barrier)
      }
      (primary should be).theSameInstanceAs(measurement)
      primary.getSuppressed.toSeq should ===(Seq(barrier))

      val sync = intercept[TimeoutException] {
        LatencyMeasurements.runScenario(())(throw barrier)
      }
      (sync should be).theSameInstanceAs(barrier)
    }

    "surface a generator failure without waiting for the round timeout" in {
      val echo = TestProbe()
      val error = new IllegalArgumentException("message construction failed")
      val thrown = intercept[IllegalArgumentException] {
        LatencyMeasurements.run(system, echo.ref, "generator", 1000, 1, 2, 3.seconds, warmupMessages = 0)(
          _ => throw error,
          _ => ()) { (_, _) =>
          fail("A generator failure must not be reported as a success")
        }
      }
      (thrown should be).theSameInstanceAs(error)
    }
  }
}
