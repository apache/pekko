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

package org.apache.pekko.stream.scaladsl

import java.util.Collections
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicInteger

import scala.annotation.switch
import scala.concurrent.{ Await, Future, Promise }
import scala.concurrent.duration.DurationInt
import scala.util.{ Failure, Success }
import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.{ Done, NotUsed }
import pekko.pattern.FutureTimeoutSupport
import pekko.stream._
import pekko.stream.testkit.scaladsl.{ StreamTestKit, TestSink }
import pekko.stream.testkit.{ ScriptedTest, StreamSpec }

import org.scalatest.time.{ Seconds, Span }

class FlowFlatMapConcatParallelismSpec extends StreamSpec("""
    pekko.stream.materializer.initial-input-buffer-size = 2
    # A StackOverflowError in a stage has to fail the test: exiting the test JVM is not reported as a failure.
    pekko.jvm-exit-on-fatal-error = off
  """) with ScriptedTest with FutureTimeoutSupport {

  // 100K-element tests need extra headroom, especially on JDK 25+ where
  // ForkJoinPool scheduling changes slow down highly-parallel workloads (#2573).
  // Dilation makes the timeout track CI's pekko.test.timefactor.
  override implicit val patience: PatienceConfig =
    PatienceConfig(
      timeout = Span((60 * testKitSettings.TestTimeFactor).toLong, Seconds),
      interval = Span(1, Seconds))

  val toSeq = Flow[Int].grouped(1000).toMat(Sink.head)(Keep.right)

  class BoomException extends RuntimeException("BOOM~~") with NoStackTrace

  val checkValues = List(1, 2, 4, 8, 16, 32, 64, 128)

  "A flatMapConcat" must {

    "remove a long run of drained sources without growing the stack" in {
      // Every source behind the first one is drained from the start, so once the first one is done
      // they are all removed in one go: far more of them than the stack would hold one frame each.
      val parallelism = 100000
      val first = Promise[Int]()
      val (allSourcesTaken, result) = Source(1 to parallelism)
        .watchTermination(Keep.right)
        .flatMapConcat(parallelism,
          i => if (i == 1) Source.future(first.future) else Source.fromIterator(() => Iterator.empty[Int]))
        .toMat(Sink.seq)(Keep.both)
        .run()

      allSourcesTaken.futureValue should ===(Done)
      first.success(1)
      result.futureValue should ===(Seq(1))
    }

    for (i <- checkValues) {
      s"work with value presented sources with parallelism: $i" in {
        Source(
          List(
            Source.empty[Int],
            Source.single(1),
            Source.empty[Int],
            Source(List(2, 3, 4)),
            Source.future(Future.successful(5)),
            Source.lazyFuture(() => Future.successful(6)),
            Source.future(after(1.millis)(Future.successful(7)))))
          .flatMapConcat(i, identity)
          .runWith(toSeq)
          .futureValue should ===(1 to 7)
      }
    }

    def generateRandomValuePresentedSources(nums: Int): (Int, List[Source[Int, NotUsed]]) = {
      val seq = List.tabulate(nums) { _ =>
        val random = ThreadLocalRandom.current().nextInt(1, 10)
        (random: @switch) match {
          case 1 => Source.single(1)
          case 2 => Source(List(1))
          case 3 => Source.fromJavaStream(() => Collections.singleton(1).stream())
          case 4 => Source.future(Future.successful(1))
          case 5 => Source.future(after(1.millis)(Future.successful(1)))
          case _ => Source.empty[Int]
        }
      }
      val sum = seq.filterNot(_.eq(Source.empty[Int])).size
      (sum, seq)
    }

    def generateSequencedValuePresentedSources(nums: Int): (Int, List[Source[Int, NotUsed]]) = {
      val seq = List.tabulate(nums) { index =>
        val random = ThreadLocalRandom.current().nextInt(1, 6)
        (random: @switch) match {
          case 1 => Source.single(index)
          case 2 => Source(List(index))
          case 3 => Source.fromJavaStream(() => Collections.singleton(index).stream())
          case 4 => Source.future(Future.successful(index))
          case 5 => Source.future(after(1.millis)(Future.successful(index)))
          case _ => throw new IllegalStateException("unexpected")
        }
      }
      val sum = (0 until nums).sum
      (sum, seq)
    }

    for (i <- checkValues) {
      s"work with generated value presented sources with parallelism: $i " in {
        val (sum, sources @ _) = generateRandomValuePresentedSources(100000)
        Source(sources)
          .flatMapConcat(i, identity(_)) // scala 2.12 can't infer the type of identity
          .runWith(Sink.seq)
          .map(_.sum)(scala.concurrent.ExecutionContext.parasitic)
          .futureValue shouldBe sum
      }
    }

    for (i <- checkValues) {
      s"work with generated value sequenced sources with parallelism: $i " in {
        val (sum, sources @ _) = generateSequencedValuePresentedSources(100000)
        Source(sources)
          .flatMapConcat(i, identity(_)) // scala 2.12 can't infer the type of identity
          // check the order
          .statefulMap(() => -1)((pre, current) => {
              if (pre + 1 != current) {
                throw new IllegalStateException(s"expected $pre + 1 == $current")
              }
              (current, current)
            }, _ => None)
          .runWith(Sink.seq)
          .map(_.sum)(scala.concurrent.ExecutionContext.parasitic)
          .futureValue shouldBe sum
      }
    }

    for ((failHead, termination) <- List(false -> "downstream cancels", true -> "the head fails")) {
      s"close a Java stream queued behind a single element when $termination" in {
        val head = scala.concurrent.Promise[Int]()
        val lifecycle = testActor
        val tail = Source.fromJavaStream(() => {
          val stream = Collections.singleton(3).stream().onClose(() => lifecycle ! "closed")
          lifecycle ! "opened"
          stream
        })
        val probe = Source(List(Source.future(head.future), Source.single(2), tail))
          .flatMapConcat(3, identity)
          .runWith(TestSink())

        probe.request(1)
        expectMsg("opened") // The pending head keeps both following sources queued.
        if (failHead) {
          val ex = new BoomException
          head.failure(ex)
          (probe.expectError() should be).theSameInstanceAs(ex)
        } else probe.cancel()
        expectMsg("closed")
      }
    }

    "close prefetched Java streams when a materialized head fails" in {
      val gate = Promise[Int]()
      val head = Source.future(gate.future).map(_ + 1) // Materialize the substream instead of using the future fast path.
      val opened = new AtomicInteger
      val closed = new AtomicInteger
      val lifecycle = testActor
      val tail = Source.fromJavaStream(() => {
        val stream = Collections.singleton(3).stream().onClose(() => { closed.incrementAndGet(); () })
        if (opened.incrementAndGet() == 2) lifecycle ! "window full"
        stream
      })

      StreamTestKit.assertAllStagesStopped {
        val probe = Source(List(head, Source.single(2), tail, tail, tail))
          .flatMapConcat(4, identity)
          .runWith(TestSink())

        probe.request(1)
        expectMsg("window full")
        closed.get() shouldBe 0
        val ex = new BoomException
        gate.failure(ex)
        (probe.expectError() should be).theSameInstanceAs(ex)
      }
      opened.get() shouldBe 2 // The last stream must stay outside the prefetch window.
      closed.get() shouldBe 2
    }

    "work with value presented failed sources" in {
      val ex = new BoomException
      Source(
        List(
          Source.empty[Int],
          Source.single(1),
          Source.empty[Int],
          Source(List(2, 3, 4)),
          Source.future(Future.failed(ex)),
          Source.lazyFuture(() => Future.successful(5))))
        .flatMapConcat(ThreadLocalRandom.current().nextInt(1, 129), identity)
        .onErrorComplete[BoomException]()
        .runWith(toSeq)
        .futureValue should ===(1 to 4)
    }

    for ((label, outcome) <- List(
        "a value" -> Success[Integer](2),
        "a null" -> Success[Integer](null),
        "a failure" -> Failure(new BoomException))) {
      s"preserve $label from a queued pending future before its callback is handled" in {
        val head = Promise[Integer]()
        val pending = Promise[Integer]()
        val queued = Promise[Unit]()
        val published = Promise[Unit]()
        val timeout = remainingOrDefault
        val output = Source(List(1, 2, 3))
          .flatMapConcat(3,
            {
              case 1 => Source.future(head.future)
              case 2 => Source.future(pending.future)
              case n =>
                // Both sources are registered. Hold this interpreter turn until the test thread
                // posts both callbacks, so the head retires with demand before the tail callback.
                queued.success(())
                Await.result(published.future, timeout)
                Source.single[Integer](n)
            })
          .runWith(Sink.seq)

        try {
          Await.result(queued.future, timeout)
          head.success(null)
          pending.complete(outcome)
        } finally published.trySuccess(())
        outcome match {
          case Success(null)  => output.futureValue shouldBe Seq(3)
          case Success(_)     => output.futureValue shouldBe Seq(2, 3)
          case Failure(cause) => (output.failed.futureValue should be).theSameInstanceAs(cause)
        }
      }
    }

    "treat Success(null) future inner sources as completion-without-element" in {
      // Mirrors GraphStages.FutureSource semantics: Success(null) completes the inner
      // source without emitting. The optimized fast path must match this.
      val toIntegerSeq = Flow[Integer].grouped(1000).toMat(Sink.head)(Keep.right)
      Source(
        List[Source[Integer, NotUsed]](
          Source.future(Future.successful[Integer](null)),
          Source.single[Integer](1),
          Source.future(after(1.millis)(Future.successful[Integer](null))),
          Source.lazyFuture(() => Future.successful[Integer](null)),
          Source.single[Integer](2)))
        .flatMapConcat(ThreadLocalRandom.current().nextInt(1, 129), identity)
        .runWith(toIntegerSeq)
        .futureValue should ===(Seq[Integer](1, 2))
    }

    "propagate inner-source failure queued behind a Success(null) pending future" in {
      // Regression: tryPullNextSourceInQueue used to call src.tryPull() for
      // InflightSource heads, which is a no-op for already-settled sources
      // (e.g. InflightCompletedFutureSource(Failure(_))). Once the pending
      // Success(null) head was removed, the failure sat in the queue forever
      // because nothing surfaced it. Drive the head via pushOut instead.
      val ex = new BoomException
      val probe = Source(
        List[Source[Integer, NotUsed]](
          Source.future(after(1.millis)(Future.successful[Integer](null))),
          Source.failed[Integer](ex)))
        .flatMapConcat(parallelism = 4, identity)
        .runWith(TestSink())
      probe.request(1)
      probe.expectError() should ===(ex)
    }

    "emit completed future queued behind a Success(null) pending future" in {
      // Same root cause as above: an InflightCompletedFutureSource(Success(_))
      // queued behind a Success(null) pending future was stranded because
      // tryPull() is a no-op on already-settled sources.
      val toIntegerSeq = Flow[Integer].grouped(1000).toMat(Sink.head)(Keep.right)
      Source(
        List[Source[Integer, NotUsed]](
          Source.future(after(1.millis)(Future.successful[Integer](null))),
          Source.future(Future.successful[Integer](42))))
        .flatMapConcat(parallelism = 4, identity)
        .runWith(toIntegerSeq)
        .futureValue should ===(Seq[Integer](42))
    }

    "complete without another request after queued materialized sources finish empty" in {
      import pekko.stream.testkit.scaladsl.TestSource

      val head = Promise[Int]()
      val first = Promise[pekko.Done]()
      val second = Promise[pekko.Done]()
      def empty(done: Promise[pekko.Done]) = Source.empty[Int].watchTermination { (_, terminated) =>
        val _ = done.completeWith(terminated)
        NotUsed
      }

      val ((in, outerDone), out) = TestSource[Source[Int, NotUsed]]()
        .watchTermination(Keep.both)
        .flatMapConcat(3, identity)
        .toMat(TestSink[Int]())(Keep.both)
        .run()

      out.request(1)
      in.sendNext(Source.future(head.future))
      in.sendNext(empty(first))
      in.sendNext(empty(second))
      Await.result(first.future, remainingOrDefault) shouldBe pekko.Done
      Await.result(second.future, remainingOrDefault) shouldBe pekko.Done
      in.sendComplete()
      Await.result(outerDone, remainingOrDefault) shouldBe pekko.Done
      head.success(73)
      out.expectNext(73).expectComplete()
    }

    "work with value presented sources when demands slow" in {
      val prob = Source(
        List(Source.empty[Int], Source.single(1), Source(List(2, 3, 4)), Source.lazyFuture(() => Future.successful(5))))
        .flatMapConcat(ThreadLocalRandom.current().nextInt(1, 129), identity)
        .runWith(TestSink())

      prob.request(1)
      prob.expectNext(1)
      prob.expectNoMessage(1.seconds)
      prob.request(2)
      prob.expectNext(2, 3)
      prob.expectNoMessage(1.seconds)
      prob.request(2)
      prob.expectNext(4, 5)
      prob.expectComplete()
    }

    val parallelism = ThreadLocalRandom.current().nextInt(4, 65)
    s"can do pre materialization when parallelism > 1, parallelism is $parallelism" in {
      val materializationCounter = new AtomicInteger(0)
      val prob = Source(1 to (parallelism * 3))
        .flatMapConcat(
          parallelism,
          value => {
            Source
              .lazySingle(() => {
                materializationCounter.incrementAndGet()
                value
              })
              .buffer(1, overflowStrategy = OverflowStrategy.backpressure)
          })
        .runWith(TestSink())

      expectNoMessage(1.seconds)
      materializationCounter.get() shouldBe 0

      prob.request(1)
      prob.expectNext(1.seconds, 1)
      expectNoMessage(1.seconds)
      materializationCounter.get() shouldBe (parallelism + 1)
      materializationCounter.set(0)

      prob.request(2)
      prob.expectNextN(List(2, 3))
      expectNoMessage(1.seconds)
      materializationCounter.get() shouldBe 2
      materializationCounter.set(0)

      prob.request(parallelism - 3)
      prob.expectNextN(4 to parallelism)
      expectNoMessage(1.seconds)
      materializationCounter.get() shouldBe (parallelism - 3)
      materializationCounter.set(0)

      prob.request(parallelism)
      prob.expectNextN(parallelism + 1 to parallelism * 2)
      expectNoMessage(1.seconds)
      materializationCounter.get() shouldBe parallelism
      materializationCounter.set(0)

      prob.request(parallelism)
      prob.expectNextN(parallelism * 2 + 1 to parallelism * 3)
      expectNoMessage(1.seconds)
      materializationCounter.get() shouldBe 0
      prob.expectComplete()
    }

    "prefetch fused materialized sources without an explicit buffer while preserving order" in {
      val firstGate = Promise[Int]()
      val secondStarted = Promise[pekko.Done]()

      val probe = Source(
        List(
          Source.future(firstGate.future).map(_ + 0),
          Source.lazySingle { () =>
            secondStarted.trySuccess(pekko.Done)
            20
          }.map(_ + 1),
          Source(List(30, 31)).map(_ + 0)))
        .flatMapConcat(3, identity)
        .runWith(TestSink[Int]())

      probe.request(1)
      Await.result(secondStarted.future, remainingOrDefault) shouldBe pekko.Done
      probe.expectNoMessage(100.millis)

      firstGate.success(10)
      probe.expectNext(10)
      probe.request(3)
      probe.expectNext(21, 30, 31)
      probe.expectComplete()
    }

    "surface a queued materialized source failure in FIFO order after head and empty inlets drain" in {
      val firstGate = Promise[Int]()
      val emptyDone = Promise[pekko.Done]()
      val failedDone = Promise[pekko.Done]()
      val ex = new BoomException

      val probe = Source(
        List(
          Source.future(firstGate.future).map(_ + 0),
          Source.empty[Int].watchTermination { (_, done) =>
            emptyDone.completeWith(done)
            NotUsed
          },
          Source.failed[Int](ex).map(_ + 0).watchTermination { (_, done) =>
            failedDone.completeWith(done)
            NotUsed
          }))
        .flatMapConcat(3, identity)
        .runWith(TestSink[Int]())

      probe.request(1)
      Await.result(emptyDone.future, remainingOrDefault) shouldBe pekko.Done
      Await.result(failedDone.future.failed, remainingOrDefault) shouldBe ex
      probe.expectNoMessage(100.millis)

      firstGate.success(10)
      probe.expectNext(10)
      (probe.expectError() should be).theSameInstanceAs(ex)
    }

    "surface unmaterialized Source.failed and settled Source.future behind a drained materialized inlet" in {
      val firstGate = Promise[Int]()
      val emptyDone = Promise[pekko.Done]()
      val nullFuture = Promise[java.lang.Integer]()
      val failedFuture = Promise[java.lang.Integer]()
      val ex1 = new BoomException
      val ex2 = new BoomException

      val (outerDone1, probe1) = Source(
        List(
          Source.future(firstGate.future).map(_ + 0),
          Source.empty[Int].watchTermination { (_, done) =>
            emptyDone.completeWith(done)
            NotUsed
          },
          Source.failed[Int](ex1)))
        .watchTermination(Keep.right)
        .flatMapConcat(4, identity)
        .toMat(TestSink[Int]())(Keep.both)
        .run()

      probe1.request(1)
      Await.result(outerDone1, remainingOrDefault) shouldBe pekko.Done
      Await.result(emptyDone.future, remainingOrDefault) shouldBe pekko.Done
      firstGate.success(10)
      probe1.expectNext(10)
      (probe1.expectError() should be).theSameInstanceAs(ex1)

      val secondGate = Promise[java.lang.Integer]()
      val emptyDone2 = Promise[pekko.Done]()
      val (outerDone2, probe2) = Source(
        List(
          Source.future(secondGate.future).map(identity),
          Source.empty[java.lang.Integer].watchTermination { (_, done) =>
            emptyDone2.completeWith(done)
            NotUsed
          },
          Source.future(nullFuture.future),
          Source.future(failedFuture.future)))
        .watchTermination(Keep.right)
        .flatMapConcat(5, identity)
        .toMat(TestSink[java.lang.Integer]())(Keep.both)
        .run()

      probe2.request(1)
      Await.result(outerDone2, remainingOrDefault) shouldBe pekko.Done
      Await.result(emptyDone2.future, remainingOrDefault) shouldBe pekko.Done
      nullFuture.success(null)
      failedFuture.failure(ex2)
      secondGate.success(Integer.valueOf(20))
      probe2.expectNext(Integer.valueOf(20))
      (probe2.expectError() should be).theSameInstanceAs(ex2)
    }

    "surface queued Source.failed and settled Source.future directly behind head without an intermediate empty inlet" in {
      val ex1 = new BoomException
      val gate1 = Promise[Int]()
      val (outerDone1, probe1) = Source(List(Source.future(gate1.future).map(_ + 0), Source.failed[Int](ex1)))
        .watchTermination(Keep.right)
        .flatMapConcat(3, identity)
        .toMat(TestSink[Int]())(Keep.both)
        .run()

      probe1.request(1)
      Await.result(outerDone1, remainingOrDefault) shouldBe pekko.Done
      gate1.success(10)
      probe1.expectNext(10)
      (probe1.expectError() should be).theSameInstanceAs(ex1)

      val gate2 = Promise[java.lang.Integer]()
      val nullFuture = Promise[java.lang.Integer]()
      val (outerDone2, probe2) = Source(
        List(Source.future(gate2.future).map(identity), Source.future(nullFuture.future)))
        .watchTermination(Keep.right)
        .flatMapConcat(3, identity)
        .toMat(TestSink[java.lang.Integer]())(Keep.both)
        .run()

      probe2.request(1)
      Await.result(outerDone2, remainingOrDefault) shouldBe pekko.Done
      nullFuture.success(null)
      gate2.success(Integer.valueOf(20))
      probe2.expectNext(Integer.valueOf(20))
      probe2.expectComplete()

      val ex3 = new BoomException
      val gate3 = Promise[java.lang.Integer]()
      val failedFuture = Promise[java.lang.Integer]()
      val (outerDone3, probe3) = Source(
        List(Source.future(gate3.future).map(identity), Source.future(failedFuture.future)))
        .watchTermination(Keep.right)
        .flatMapConcat(3, identity)
        .toMat(TestSink[java.lang.Integer]())(Keep.both)
        .run()

      probe3.request(1)
      Await.result(outerDone3, remainingOrDefault) shouldBe pekko.Done
      failedFuture.failure(ex3)
      gate3.success(Integer.valueOf(30))
      probe3.expectNext(Integer.valueOf(30))
      (probe3.expectError() should be).theSameInstanceAs(ex3)

      val ex4 = new BoomException
      val probe4 = Source(List(Source.single(40), Source.failed[Int](ex4)))
        .flatMapConcat(2, identity)
        .runWith(TestSink[Int]())

      probe4.request(1)
      probe4.expectNext(40)
      (probe4.expectError() should be).theSameInstanceAs(ex4)
    }

    "not pull additional upstream sources after failing under delayed cancellation strategy" in {
      val delayedCancel = Attributes(
        Attributes.CancellationStrategy(
          Attributes.CancellationStrategy.AfterDelay(500.millis, Attributes.CancellationStrategy.PropagateFailure)))

      val ex1 = new BoomException
      val pulled1 = new AtomicInteger(0)
      val probe1 = Source(List(Source.single(1), Source.failed[Int](ex1), Source.single(3)))
        .map { src =>
          pulled1.incrementAndGet()
          src
        }
        .flatMapConcat(2, identity)
        .withAttributes(delayedCancel)
        .runWith(TestSink[Int]())

      probe1.request(1)
      probe1.expectNext(1)
      (probe1.expectError() should be).theSameInstanceAs(ex1)
      pulled1.get() shouldBe 2

      val ex2 = new BoomException
      val gate = Promise[Int]()
      val pulled2 = new AtomicInteger(0)
      val secondEnqueued = Promise[pekko.Done]()
      val probe2 = Source(List(Source.future(gate.future).map(_ + 0), Source.failed[Int](ex2), Source.single(3)))
        .map { src =>
          if (pulled2.incrementAndGet() == 2) secondEnqueued.trySuccess(pekko.Done)
          src
        }
        .flatMapConcat(2, identity)
        .withAttributes(delayedCancel)
        .runWith(TestSink[Int]())

      probe2.request(1)
      Await.result(secondEnqueued.future, remainingOrDefault) shouldBe pekko.Done
      gate.success(10)
      probe2.expectNext(10)
      (probe2.expectError() should be).theSameInstanceAs(ex2)
      pulled2.get() shouldBe 2
    }

    "close prefetched Java streams on abrupt materializer shutdown via postStop" in {
      val dedicatedMat = Materializer(system)
      try {
        val headGate = Promise[Int]()
        val opened = Promise[pekko.Done]()
        val closed = Promise[pekko.Done]()

        val tail = Source.fromJavaStream(() => {
          val stream = Collections.singleton(2).stream().onClose(() => { closed.trySuccess(pekko.Done); () })
          opened.trySuccess(pekko.Done)
          stream
        })

        val probe = Source(List(Source.future(headGate.future).map(_ + 0), tail))
          .flatMapConcat(2, identity)
          .runWith(TestSink[Int]())(dedicatedMat)

        probe.request(1)
        Await.result(opened.future, remainingOrDefault) shouldBe pekko.Done
        closed.isCompleted shouldBe false

        dedicatedMat.shutdown()
        Await.result(closed.future, remainingOrDefault) shouldBe pekko.Done
      } finally dedicatedMat.shutdown()
    }
  }
}
