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

import java.util.Queue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.duration._

import org.agrona.concurrent.ManyToOneConcurrentArrayQueue

import org.apache.pekko
import pekko.remote.artery.Association.LazyQueueWrapper
import pekko.remote.artery.Association.PendingQueueWrapper
import pekko.remote.artery.Association.QueueWrapperImpl
import pekko.remote.artery.Association.RestartCoordinator
import pekko.remote.artery.Association.RestartGate
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.Source
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.scaladsl.TestSink
import pekko.testkit.PekkoSpec
import pekko.testkit.TestDuration
import pekko.testkit.TestException
import pekko.util.OptionVal

object AssociationQueueWrapperSpec {

  /**
   * The SendQueue stage polls an empty queue twice before it goes idle: once, and then once more
   * after it has flagged that it needs a wakeup.
   */
  private val EmptyPollsBeforeIdle = 2

  /** Counts the polls that found the queue empty, so that a test can tell when the stage has gone idle. */
  private final class PollCountingQueue extends ManyToOneConcurrentArrayQueue[OutboundEnvelope](16) {
    val emptyPolls = new AtomicInteger

    override def poll(): OutboundEnvelope = {
      val envelope = super.poll()
      if (envelope eq null) emptyPolls.incrementAndGet()
      envelope
    }
  }

  /**
   * Stands in for the materialized value of a stage that has found the queue empty and only polls it when it is
   * woken up. The wakeup of the hand over polls the queue, and a wakeup by the sender is only recorded.
   */
  private final class IdleStage(queue: ManyToOneConcurrentArrayQueue[OutboundEnvelope], handOverThread: Thread)
      extends SendQueue.QueueValue[OutboundEnvelope] {
    // only accessed by the hand over thread
    var foundByHandOver = false
    @volatile var wokenUpBySender = false

    override def wakeup(): Unit =
      if (Thread.currentThread() eq handOverThread) foundByHandOver = queue.poll() ne null
      else wokenUpBySender = true

    override def offer(message: OutboundEnvelope): Boolean = {
      // the sender has seen the hand over before it offered the message
      wokenUpBySender = true
      queue.offer(message)
    }

    override def inject(queue: Queue[OutboundEnvelope]): Unit = throw new UnsupportedOperationException
    override def isEnabled: Boolean = true
  }
}

class AssociationQueueWrapperSpec extends PekkoSpec {
  import AssociationQueueWrapperSpec._

  private def envelope(msg: String): OutboundEnvelope = OutboundEnvelope(OptionVal.None, msg, OptionVal.None)

  private def newWrappers(): List[PendingQueueWrapper] =
    List(QueueWrapperImpl(new PollCountingQueue), new LazyQueueWrapper(() => new PollCountingQueue, () => ()))

  private def emptyPolls(wrapper: PendingQueueWrapper): Int =
    wrapper.queue.asInstanceOf[PollCountingQueue].emptyPolls.get

  /**
   * Waits until the stage has polled the wrapper's queue, found it empty and gone idle, once more than
   * it had when `emptyPollsBefore` was read. After that only a wakeup makes the stage poll the queue.
   */
  private def awaitIdleAfterEmptyPoll(wrapper: PendingQueueWrapper, emptyPollsBefore: Int): Unit =
    awaitAssert(emptyPolls(wrapper) shouldBe (emptyPollsBefore + EmptyPollsBeforeIdle))

  /** Materializes a SendQueue for the wrapper's queue, like the outbound streams do when (re)started. */
  private def materialize(wrapper: PendingQueueWrapper)
      : (SendQueue.QueueValue[OutboundEnvelope], TestSubscriber.Probe[AnyRef]) = {
    val (queueValue, downstream) =
      Source
        .fromGraph(new SendQueue[OutboundEnvelope](_ => ()))
        .map(_.message)
        .toMat(TestSink[AnyRef]())(Keep.both)
        .run()
    downstream.request(10)
    val emptyPollsBefore = emptyPolls(wrapper)
    queueValue.inject(wrapper.queue)
    // the stage has found the queue empty
    awaitIdleAfterEmptyPoll(wrapper, emptyPollsBefore)
    (queueValue, downstream)
  }

  "A queue wrapper that has been replaced by the materialized SendQueue" must {

    "hand over offers from senders that still hold the wrapper" in {
      newWrappers().foreach { wrapper =>
        withClue(wrapper.getClass.getSimpleName) {
          val (queueValue, downstream) = materialize(wrapper)
          wrapper.handOver(queueValue)

          wrapper.offer(envelope("a")) shouldBe true
          downstream.expectNext("a")
          wrapper.offer(envelope("b")) shouldBe true
          downstream.expectNext("b")
          downstream.cancel()
        }
      }
    }

    "deliver a message that was offered to the wrapper after the stage polled the queue but before the hand over" in {
      newWrappers().foreach { wrapper =>
        withClue(wrapper.getClass.getSimpleName) {
          val (queueValue, downstream) = materialize(wrapper)

          wrapper.offer(envelope("a")) shouldBe true
          downstream.expectNoMessage(100.millis)

          wrapper.handOver(queueValue)
          downstream.expectNext("a")
          downstream.cancel()
        }
      }
    }

    "not strand a message that is offered to the wrapper while it is replaced or handed over" in {
      // Either the wakeup of the hand over finds the message in the queue or the sender sees the hand over and
      // wakes up the stage. When both miss, the message stays in the queue until the next one is offered.
      val queue = new ManyToOneConcurrentArrayQueue[OutboundEnvelope](16)
      val message = envelope("a")
      val timeout = 10.seconds.dilated
      @volatile var current: PendingQueueWrapper = null
      @volatile var offered = 0
      @volatile var stopped = false

      val sender = new Thread(() => {
          var previous: PendingQueueWrapper = null
          while (!stopped) {
            val wrapper = current
            if (wrapper eq previous) Thread.onSpinWait()
            else {
              wrapper.offer(message)
              previous = wrapper
              offered += 1
            }
          }
        }, "AssociationQueueWrapperSpec-sender")
      sender.setDaemon(true)
      sender.start()

      try {
        // The time is limited because the rounds are slow when the threads don't run in parallel. The offer and
        // the hand over don't overlap then, so the test can only fail when there is more than one processor.
        val end = 5.seconds.fromNow
        var round = 1
        while (round <= 500000 && end.hasTimeLeft()) {
          val stage = new IdleStage(queue, Thread.currentThread())
          val wrapper = QueueWrapperImpl(queue)
          current = wrapper
          // vary when the wrapper is replaced or handed over, relative to the offer
          var spin = round & 31
          while (spin > 0) {
            Thread.onSpinWait()
            spin -= 1
          }
          if ((round & 32) == 0) wrapper.handOver(stage)
          else {
            // as when the restart failed and the retried stream is handed over
            val next = QueueWrapperImpl(queue)
            wrapper.forwardTo(next)
            next.handOver(stage)
          }

          val deadline = timeout.fromNow
          while (offered != round) {
            if (deadline.isOverdue()) fail(s"message of round $round was not offered within $timeout")
            Thread.onSpinWait()
          }
          if (!stage.foundByHandOver && !stage.wokenUpBySender)
            fail(s"message of round $round is stranded in the queue")
          queue.clear()
          round += 1
        }
      } finally stopped = true
    }
  }

  "A queue wrapper that has been replaced after a failed restart" must {

    def replace(previous: PendingQueueWrapper, requestRestart: () => Unit = () => ()): LazyQueueWrapper =
      previous match {
        case l: LazyQueueWrapper => l.replaceForRetry(requestRestart)
        case _                   =>
          val wrapper = new LazyQueueWrapper(() => previous.queue, requestRestart)
          previous.forwardTo(wrapper)
          wrapper
      }

    "keep the message and leave the retry to the next message when the restart fails" in {
      val retries = new AtomicInteger
      lazy val first: LazyQueueWrapper = new LazyQueueWrapper(
        () => new PollCountingQueue,
        () => {
          // the failed restart replaces the wrapper before the failure is thrown
          replace(first, () => retries.incrementAndGet())
          throw TestException("restart failed")
        })

      // not thrown to the sender, the message is in the queue, and the retry is not requested right away
      first.offer(envelope("a")) shouldBe true
      retries.get shouldBe 0

      first.offer(envelope("b")) shouldBe true
      retries.get shouldBe 1
      first.queue.poll().message shouldBe "a"
      first.queue.poll().message shouldBe "b"
    }

    "share the queue with the wrappers that replace it, and only allocate it when first used" in {
      val allocations = new AtomicInteger
      val first = new LazyQueueWrapper(
        () => {
          allocations.incrementAndGet()
          new PollCountingQueue
        }, () => ())
      // replaced twice without having been used, as when another lane retried the restart twice
      val second = replace(first)
      val third = replace(second)
      allocations.get shouldBe 0

      first.offer(envelope("a")) shouldBe true
      allocations.get shouldBe 1
      (third.queue should be).theSameInstanceAs(first.queue)
      (second.queue should be).theSameInstanceAs(first.queue)
      third.queue.poll().message shouldBe "a"
      allocations.get shouldBe 1
    }

    "wake up the retried stream for offers from senders that still hold the replaced wrapper" in {
      newWrappers().foreach { first =>
        withClue(first.getClass.getSimpleName) {
          // replaced twice, as when the restart failed twice
          val second = replace(first)
          val third = replace(second)
          val (queueValue, downstream) = materialize(third)
          third.handOver(queueValue)

          first.offer(envelope("a")) shouldBe true
          downstream.expectNext("a")
          second.offer(envelope("b")) shouldBe true
          downstream.expectNext("b")
          third.offer(envelope("c")) shouldBe true
          downstream.expectNext("c")
          downstream.cancel()
        }
      }
    }

    "request the retried restart for offers from senders that still hold the replaced wrapper" in {
      newWrappers().foreach { first =>
        withClue(first.getClass.getSimpleName) {
          val requests = new AtomicInteger
          val second = replace(first, () => requests.incrementAndGet())

          first.offer(envelope("a")) shouldBe true
          requests.get shouldBe 1
          second.queue.poll().message shouldBe "a"
        }
      }
    }

    "wake up the retried stream when it is replaced and handed over while a sender offers to the queue" in {
      // The sender has found the wrapper neither replaced nor handed over, and offers directly to the queue.
      // Meanwhile the restart fails, the wrapper is replaced, and the retried stream finds the queue empty.
      val queue = new PollCountingQueue
      val requests = new AtomicInteger
      var downstream: TestSubscriber.Probe[AnyRef] = null
      lazy val first: LazyQueueWrapper = new LazyQueueWrapper(
        () => queue,
        () => {
          // runs in the sender's offer, after the message has been enqueued
          val pending = queue.poll() // as if the retried stream had not seen the message
          val second = replace(first, () => requests.incrementAndGet())
          val (queueValue, probe) = materialize(second)
          downstream = probe
          val emptyPollsBefore = emptyPolls(second)
          second.handOver(queueValue)
          // The wakeup of the hand over is asynchronous. Wait until the stream has polled the empty queue
          // for it, so that only the wakeup after the sender's offer can deliver the message.
          awaitIdleAfterEmptyPoll(second, emptyPollsBefore)
          queue.offer(pending)
          ()
        })

      first.offer(envelope("a")) shouldBe true
      requests.get shouldBe 1
      downstream.expectNext("a")
      downstream.cancel()
    }
  }

  "A RestartGate" must {

    "start when requested after it has been opened" in {
      val starts = new AtomicInteger
      val gate = new RestartGate(() => starts.incrementAndGet())
      gate.open()
      starts.get shouldBe 0
      gate.request()
      starts.get shouldBe 1
    }

    "not start before it has been opened, and start when it is opened after a request" in {
      val starts = new AtomicInteger
      val gate = new RestartGate(() => starts.incrementAndGet())
      gate.request()
      gate.request()
      starts.get shouldBe 0
      gate.open()
      starts.get shouldBe 1
    }

    "start only once" in {
      val starts = new AtomicInteger
      val gate = new RestartGate(() => starts.incrementAndGet())
      gate.request()
      gate.open()
      gate.request()
      gate.open()
      starts.get shouldBe 1
    }

    "throw exceptions of the start to the caller that starts it" in {
      val gate = new RestartGate(() => throw TestException("start failed"))
      gate.request()
      intercept[TestException] {
        gate.open()
      }
    }

    "start exactly once when requested and opened concurrently" in {
      val requesters = 4
      (1 to 200).foreach { _ =>
        val starts = new AtomicInteger
        val gate = new RestartGate(() => starts.incrementAndGet())
        val ready = new CountDownLatch(1)
        val done = new CountDownLatch(requesters + 1)
        val actions = (() => gate.open()) :: List.fill(requesters)(() => gate.request())
        actions.foreach { action =>
          val t = new Thread(() => {
            ready.await()
            action()
            done.countDown()
          })
          t.setDaemon(true)
          t.start()
        }
        ready.countDown()
        done.await(10, TimeUnit.SECONDS) shouldBe true
        starts.get shouldBe 1
      }
    }

    "leave the start to the caller that opens it and claims the start" in {
      val starts = new AtomicInteger
      val notRequested = new RestartGate(() => starts.incrementAndGet())
      notRequested.openAndClaimStart() shouldBe false
      // still started by the request
      notRequested.request()
      starts.get shouldBe 1

      val requested = new RestartGate(() => starts.incrementAndGet())
      requested.request()
      requested.openAndClaimStart() shouldBe true
      requested.request()
      requested.open()
      starts.get shouldBe 1
    }
  }

  "A RestartCoordinator" must {

    "retry failing restarts that were already requested without nesting the attempts" in {
      val failures = 1000
      val generations = new AtomicInteger
      val attempts = new AtomicInteger
      var stackDepths = Set.empty[Int]
      val coordinator = new RestartCoordinator(
        (_, requestRestart) => {
          generations.incrementAndGet()
          // requested while the generation is installed, as by a concurrent sender
          requestRestart()
        },
        () => {
          stackDepths += Thread.currentThread().getStackTrace.length
          if (attempts.incrementAndGet() <= failures) throw TestException("restart failed")
        },
        _ => true)

      coordinator.streamStopped()

      // recovered when the restart succeeded, with one attempt per generation
      attempts.get shouldBe (failures + 1)
      generations.get shouldBe (failures + 1)
      // every attempt was started at the same call depth
      stackDepths should have size 1
    }

    "leave the retry of a failed restart to the next request" in {
      val attempts = new AtomicInteger
      var installed = Vector.empty[(Boolean, () => Unit)]
      val coordinator = new RestartCoordinator(
        (retryOfFailedRestart, requestRestart) => installed :+= ((retryOfFailedRestart, requestRestart)),
        () => if (attempts.incrementAndGet() == 1) throw TestException("restart failed"),
        _ => true)

      coordinator.streamStopped()
      installed.map(_._1) shouldBe Vector(false)
      attempts.get shouldBe 0

      // the failure is thrown to the caller that requested the restart
      intercept[TestException] {
        installed(0)._2()
      }
      attempts.get shouldBe 1
      // the next generation is not started before it is requested
      installed.map(_._1) shouldBe Vector(false, true)

      // the restart of a generation is only started once
      installed(0)._2()
      attempts.get shouldBe 1

      installed(1)._2()
      installed(1)._2()
      attempts.get shouldBe 2
      installed should have size 2
    }

    "not install another generation when the failed restart is not to be retried" in {
      val generations = new AtomicInteger
      var reported = Vector.empty[Throwable]
      val failure = TestException("restart failed")
      val coordinator = new RestartCoordinator(
        (_, requestRestart) => {
          generations.incrementAndGet()
          requestRestart()
        },
        () => throw failure,
        e => {
          reported :+= e
          false
        })

      coordinator.streamStopped()
      generations.get shouldBe 1
      reported shouldBe Vector(failure)
    }
  }
}
