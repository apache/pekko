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

import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicLongArray }
import java.util.concurrent.locks.LockSupport

import scala.concurrent.{ Await, Future, Promise }
import scala.concurrent.duration._
import scala.util.control.NonFatal

import org.HdrHistogram.Histogram

import org.apache.pekko
import pekko.Done
import pekko.actor.{ Actor, ActorRef, ActorSystem, Props }
import pekko.dispatch.Dispatchers
import pekko.stream.{ KillSwitches, SystemMaterializer, ThrottleMode, UniqueKillSwitch }
import pekko.stream.scaladsl.{ Keep, Sink, Source }

object LatencyMeasurements {

  /** A fixed cadence: a delayed send does not move subsequent deadlines. */
  final class SendSchedule(origin: Long, messagesPerSecond: Int) {
    require(messagesPerSecond > 0 && messagesPerSecond <= 1000000000)
    // The largest Int index still fits in Long before division. Round each deadline, not each interval.
    def deadline(index: Int): Long = origin + (index.toLong + 1) * 1000000000L / messagesPerSecond
  }

  private[artery] def echoProps(): Props =
    Props(new Actor {
      // Each round has a fresh receiver. Reply to this message's sender even if a prior round's
      // last messages are still in the mailbox after its local generator has stopped.
      override def receive: Receive = { case message => sender() ! message }
    }).withDispatcher(Dispatchers.InternalDispatcherId)

  // The other node waits at this scenario's barrier even when measurement fails.
  // Rendezvous once before ScalaTest can advance and keep the original cause if both fail.
  @noinline // Scala 2.13 crashes when inlining this try/catch with by-name arguments.
  private[artery] def runScenario(measure: => Unit)(barrier: => Unit): Unit = {
    try measure
    catch {
      case NonFatal(error) =>
        try barrier
        catch { case NonFatal(syncError) if syncError ne error => error.addSuppressed(syncError) }
        throw error
    }
    barrier
  }

  private[artery] sealed trait RoundPhase
  private[artery] case object Warmup extends RoundPhase
  private[artery] case object Echoes extends RoundPhase
  private[artery] case object Sending extends RoundPhase

  /**
   * Run a single benchmark round. Reporting runs only after the receiver validates all echoes
   * and the round's generator and warm-up have finished.
   */
  private[artery] def run[A](
      system: ActorSystem,
      echo: ActorRef,
      name: String,
      messageRate: Int,
      payloadSize: Int,
      totalMessages: Int,
      timeout: FiniteDuration,
      warmupMessages: Int = 30,
      deadlineFor: (RoundPhase, Deadline) => Deadline = (_, end) => end)(
      message: Int => AnyRef,
      onReceive: Int => Unit)(
      report: (LatencyMeasurements, Long) => A): A = {
    val measurements = new LatencyMeasurements(totalMessages)
    val echoes = Promise[Long]()
    val receiverStopped = Promise[Unit]()
    val sent = Promise[Unit]()
    val cancelled = new AtomicBoolean
    val receiver = system.actorOf(
      Props(new Receiver(payloadSize, totalMessages, measurements, onReceive, echoes, receiverStopped))
        .withDispatcher(Dispatchers.InternalDispatcherId))

    def generatorFailed(ex: Throwable): Unit = {
      sent.tryFailure(ex)
      echoes.tryFailure(ex)
      ()
    }

    // Own the thread so shutdown can wake a parked generator without interrupting dispatcher work.
    val generator = new Thread(
      () => {
        try {
          val schedule = new SendSchedule(System.nanoTime(), messageRate)
          var index = 0
          while (index < totalMessages && !cancelled.get()) {
            val planned = schedule.deadline(index)
            var remaining = planned - System.nanoTime()
            // Catch up without changing the cadence. parkNanos may return before the deadline.
            while (remaining > 0 && !cancelled.get()) {
              LockSupport.parkNanos(remaining)
              if (Thread.currentThread().isInterrupted && !cancelled.get())
                throw new InterruptedException("Latency generator interrupted")
              remaining = planned - System.nanoTime()
            }
            if (!cancelled.get()) {
              // Preserve the RTT start point before message construction and sending.
              measurements.recordSend(index, planned, System.nanoTime())
              val payload = message(index)
              if (!cancelled.get()) echo.tell(payload, receiver)
              index += 1
            }
          }
          if (index == totalMessages) {
            println(f"Measured send rate ${measurements.sendRate}%,.0f msg/s (target: $messageRate msg/s)")
            sent.success(())
          }
        } catch {
          case ex: InterruptedException => generatorFailed(ex)
          case NonFatal(ex)             => generatorFailed(ex)
        }
      },
      "artery-latency-generator")
    generator.setDaemon(true)

    var failed: Throwable = null
    var warmupSwitch: UniqueKillSwitch = null
    var warmupDone: Future[Done] = null
    // By default all three waits share one absolute deadline, including time spent warming up.
    val end = timeout.fromNow
    val elapsed = try {
      val (kill, warming) = Source(1 to warmupMessages)
        .throttle(10, 1.second, 10, ThrottleMode.Shaping)
        .viaMat(KillSwitches.single)(Keep.right)
        .toMat(Sink.foreach(_ => echo.tell(Array.emptyByteArray, receiver)))(Keep.both)
        .run()(SystemMaterializer(system).materializer)
      warmupSwitch = kill
      warmupDone = warming
      await(warming, deadlineFor(Warmup, end), s"Latency round '$name' did not finish warming up within $timeout")
      generator.start()
      val duration = await(
        echoes.future,
        deadlineFor(Echoes, end),
        s"Latency round '$name' incomplete: received ${measurements.receivedCount}/$totalMessages echoes within $timeout")
      await(sent.future, deadlineFor(Sending, end), s"Latency round '$name' did not finish sending within $timeout")
      duration
    } catch {
      case ex: Throwable =>
        failed = ex
        throw ex
    } finally {
      cancelled.set(true)
      generator.interrupt()
      if (warmupSwitch != null) warmupSwitch.shutdown()
      system.stop(receiver)
      try {
        val cleanupTimeout = 5.seconds.fromNow
        generator.join(5.seconds.toMillis)
        if (generator.isAlive)
          throw new IllegalStateException(s"Latency round '$name' could not stop its generator")
        if (warmupDone != null) Await.ready(warmupDone, cleanupTimeout.timeLeft.max(Duration.Zero))
        await(receiverStopped.future, cleanupTimeout, s"Latency round '$name' could not stop its receiver")
      } catch {
        case ex: InterruptedException if failed != null =>
          failed.addSuppressed(ex)
          Thread.currentThread().interrupt()
        case NonFatal(ex) if failed != null =>
          failed.addSuppressed(ex)
      }
    }
    report(measurements, elapsed)
  }

  private def await[A](future: Future[A], deadline: Deadline, onTimeout: => String): A = {
    // Propagate a TimeoutException thrown *by* the benchmark work as its original cause.
    try Await.ready(future, deadline.timeLeft.max(Duration.Zero))
    catch { case ex: TimeoutException => throw new IllegalStateException(onTimeout, ex) }
    future.value.get.get
  }

  private final class Receiver(
      payloadSize: Int,
      totalMessages: Int,
      measurements: LatencyMeasurements,
      onReceive: Int => Unit,
      echoes: Promise[Long],
      stopped: Promise[Unit])
      extends Actor {
    private var firstEcho = 0L

    override def postStop(): Unit = {
      stopped.success(())
    }

    override def receive: Receive = {
      case bytes: Array[Byte] =>
        // Empty raw messages warm up the transport, even in real-message mode.
        if (bytes.nonEmpty) record(measurements.receivedCount, bytes.length)
      case message: TestMessage =>
        record(message.id, message.payload.length)
    }

    private def record(id: Long, size: Int): Unit = {
      try {
        require(size == payloadSize, "Invalid payload size")
        val now = System.nanoTime()
        if (measurements.receivedCount == 0) firstEcho = now
        measurements.recordEcho(id, now)
        onReceive(size)
        if (measurements.receivedCount == totalMessages) {
          echoes.success(now - firstEcho)
          context.stop(self)
        }
      } catch {
        case NonFatal(ex) =>
          echoes.tryFailure(ex)
          context.stop(self)
      }
    }
  }
}

/** Measurements shared by one sender and one receiver in the latency benchmark. */
final class LatencyMeasurements(totalMessages: Int) {
  require(totalMessages >= 2)

  private val plannedTimes = new Array[Long](totalMessages)
  // Publishing the actual send time also publishes the corresponding planned time.
  private val sendTimes = new AtomicLongArray(totalMessages)
  // The round runner also reads this for diagnostics if a round does not complete.
  @volatile private var received = 0

  val roundTrip = newHistogram()
  val scheduledToEcho = newHistogram()
  val sendLateness = newHistogram()

  private def newHistogram(): Histogram = {
    val histogram = new Histogram(10000000000L, 3)
    histogram.setAutoResize(true)
    histogram
  }

  def receivedCount: Int = received

  def recordSend(index: Int, planned: Long, actual: Long): Unit = {
    require(actual - planned >= 0, "Message sent before its scheduled time")
    plannedTimes(index) = planned
    sendTimes.set(index, actual)
  }

  /** Called only by the receiver. Reject gaps and duplicates before adding a sample. */
  def recordEcho(id: Long, now: Long): Unit = {
    require(received < totalMessages, "Received too many messages")
    require(id == received, s"Expected message $received but received $id")
    val sent = sendTimes.get(received)
    val planned = plannedTimes(received)
    require(now - sent >= 0, "Echo arrived before its send timestamp")
    roundTrip.recordValue(now - sent)
    scheduledToEcho.recordValue(now - planned)
    sendLateness.recordValue(sent - planned)
    received += 1
  }

  /** Called by the sender after the last send. */
  def sendRate: Double =
    1e9 * (totalMessages - 1) / math.max(1L, sendTimes.get(totalMessages - 1) - sendTimes.get(0))
}
