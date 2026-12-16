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

import java.util.concurrent.atomic.{ AtomicInteger, AtomicReference }

import scala.annotation.nowarn
import scala.concurrent.{ Await, Promise }
import scala.concurrent.duration.DurationInt
import scala.util.Success
import scala.util.control.NoStackTrace

import org.apache.pekko.Done
import org.apache.pekko.stream.{
  AbruptStageTerminationException,
  ActorAttributes,
  ActorMaterializer,
  ClosedShape,
  Supervision
}
import org.apache.pekko.stream.testkit.{ StreamSpec, TestSubscriber }
import org.apache.pekko.stream.testkit.Utils.TE
import org.apache.pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped
import org.apache.pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import org.apache.pekko.testkit.{ EventFilter, TestProbe }

class FlowGatherSpec extends StreamSpec {

  private val ex = new Exception("TEST") with NoStackTrace

  object BeenCalledTimesGate {
    def apply(): BeenCalledTimesGate = new BeenCalledTimesGate(1)
    def apply(nTimes: Int): BeenCalledTimesGate = new BeenCalledTimesGate(nTimes)
  }

  class BeenCalledTimesGate(nTimes: Int) {
    private val beenCalled = new AtomicInteger(0)

    def mark(): Unit = beenCalled.updateAndGet { current =>
      if (current == nTimes)
        throw new IllegalStateException(s"Has been called:[$nTimes] times, should not be called anymore.")
      else current + 1
    }

    def ensure(): Unit =
      if (beenCalled.get() != nTimes)
        throw new IllegalStateException(s"Expected to be called:[$nTimes], but only be called:[$beenCalled]")
  }

  "A Gather" must {
    "pair each change with the balance before applying it" in {
      val completed = BeenCalledTimesGate()
      val ledger = Source(List(6, -8, 0, 7, -5))
        .gather(() =>
          new Gatherer[Int, (Int, Int)] {
            private var balance = 0

            override def apply(change: Int, out: GatherCollector[(Int, Int)]): Unit = {
              out.push(balance -> change)
              balance += change
            }

            override def onComplete(out: GatherCollector[(Int, Int)]): Unit = completed.mark()
          })
        .runWith(TestSink[(Int, Int)]())

      ledger.request(6).expectNextN(5) shouldBe Seq((0, 6), (6, -8), (-2, 0), (-2, 7), (5, -5))
      ledger.expectComplete()
      completed.ensure()
    }

    "remember state when complete" in {
      val gate = BeenCalledTimesGate()
      Source(1 to 10)
        .gather(() =>
          new Gatherer[Int, List[Int]] {
            private var state = List.empty[Int]

            override def apply(elem: Int, collector: GatherCollector[List[Int]]): Unit = {
              val newState = elem :: state
              if (newState.size == 3) {
                state = Nil
                collector.push(newState.reverse)
              } else
                state = newState
            }

            override def onComplete(collector: GatherCollector[List[Int]]): Unit = {
              gate.mark()
              collector.push(state.reverse)
            }
          })
        .mapConcat(identity)
        .runWith(TestSink[Int]())
        .request(10)
        .expectNextN(List(1, 2, 3, 4, 5, 6, 7, 8, 9, 10))
        .expectComplete()
      gate.ensure()
    }

    "emit zero or more elements and drain on completion" in {
      Source(1 to 5)
        .gather(() =>
          new Gatherer[Int, List[Int]] {
            private var buffer = List.empty[Int]

            override def apply(elem: Int, collector: GatherCollector[List[Int]]): Unit = {
              buffer = elem :: buffer
              if (buffer.size == 2) {
                collector.push(buffer.reverse)
                buffer = Nil
              }
            }

            override def onComplete(collector: GatherCollector[List[Int]]): Unit =
              if (buffer.nonEmpty)
                collector.push(buffer.reverse)
          })
        .runWith(TestSink[List[Int]]())
        .request(3)
        .expectNext(List(1, 2))
        .expectNext(List(3, 4))
        .expectNext(List(5))
        .expectComplete()
    }

    "emit all outputs when a callback deopts from single to multi mode" in {
      Source.single(1)
        .gather(() =>
          new Gatherer[Int, Int] {
            override def apply(elem: Int, collector: GatherCollector[Int]): Unit = {
              collector.push(elem)
              collector.push(elem + 1)
            }
          })
        .runWith(TestSink[Int]())
        .request(2)
        .expectNext(1, 2)
        .expectComplete()
    }

    "drop a single buffered output if apply throws after pushing it" in {
      Source.single(1)
        .gather(() =>
          new Gatherer[Int, Int] {
            override def apply(elem: Int, collector: GatherCollector[Int]): Unit = {
              collector.push(elem)
              throw TE("boom")
            }
          })
        .runWith(TestSink[Int]())
        .request(1)
        .expectError(TE("boom"))
    }

    "resume without leaking a single buffered output if apply throws after pushing it" in {
      Source(List(1, 2))
        .gather(() =>
          new Gatherer[Int, Int] {
            override def apply(elem: Int, collector: GatherCollector[Int]): Unit = {
              collector.push(elem)
              if (elem == 1)
                throw ex
            }
          })
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .runWith(TestSink[Int]())
        .request(1)
        .expectNext(2)
        .expectComplete()
    }

    "index repeated values across separate requests like zipWithIndex" in {
      val completed = BeenCalledTimesGate()
      val indexed = Source(List("red", "blue", "blue", "red"))
        .gather(() =>
          new Gatherer[String, (String, Long)] {
            private var position = 0L

            override def apply(color: String, out: GatherCollector[(String, Long)]): Unit = {
              out.push(color -> position)
              position += 1
            }

            override def onComplete(out: GatherCollector[(String, Long)]): Unit = completed.mark()
          })
        .runWith(TestSink[(String, Long)]())

      indexed.request(2).expectNext(("red", 0L), ("blue", 1L))
      indexed.request(2).expectNext(("blue", 2L), ("red", 3L)).expectComplete()
      completed.ensure()
    }

    "respect backpressure for public single-output gatherers" in {
      Source(List("A", "B", "C"))
        .gather(() =>
          new Gatherer[String, String] {
            override def apply(elem: String, collector: GatherCollector[String]): Unit =
              collector.push(elem)
          })
        .runWith(TestSink[String]())
        .request(1)
        .expectNext("A")
        .expectNoMessage(200.millis)
        .request(1)
        .expectNext("B")
        .request(1)
        .expectNext("C")
        .expectComplete()
    }

    "respect backpressure for one-to-one gatherers" in {
      Source(List("A", "B", "C"))
        .gather(() => Gatherer.oneToOne[String, String](identity))
        .runWith(TestSink[String]())
        .request(1)
        .expectNext("A")
        .expectNoMessage(200.millis)
        .request(1)
        .expectNext("B")
        .request(1)
        .expectNext("C")
        .expectComplete()
    }

    "wait for demand before processing the first input" in assertAllStagesStopped {
      val probe = TestProbe()
      val sink = Source(List(1, 2, 3))
        .map { elem =>
          probe.ref ! elem
          elem
        }
        .gather(() => {
          probe.ref ! "created"
          (elem: Int, collector: GatherCollector[Int]) => collector.push(elem)
        })
        .runWith(TestSink[Int]())

      try {
        probe.expectMsg("created")
        probe.expectNoMessage(100.millis)
        sink.request(1).expectNext(1)
        probe.expectMsg(1)
      } finally sink.cancel()
    }

    "not pull another input after using the current demand" in assertAllStagesStopped {
      val probe = TestProbe()
      val sink = Source(List(1, 2, 3))
        .map { elem =>
          probe.ref ! elem
          elem
        }
        .gather(() => (elem: Int, collector: GatherCollector[Int]) => collector.push(elem))
        .runWith(TestSink[Int]())

      try {
        sink.request(1).expectNext(1)
        probe.expectMsg(1)
        probe.expectNoMessage(100.millis)
        sink.request(2).expectNext(2, 3).expectComplete()
        probe.expectMsg(2)
        probe.expectMsg(3)
      } finally sink.cancel()
    }

    "consume only the first fused input with take(1)" in {
      val upstreamSeen = new AtomicInteger(0)
      val result = assertAllStagesStopped {
        Source(List(1, 2, 3))
          .map { elem =>
            upstreamSeen.incrementAndGet()
            elem
          }
          .gather(() => (elem: Int, collector: GatherCollector[Int]) => collector.push(elem))
          .take(1)
          .runWith(Sink.seq)
          .futureValue
      }

      result shouldBe Seq(1)
      upstreamSeen.get() shouldBe 1
    }

    "close a public one-to-one gatherer once on completion" in {
      val gate = BeenCalledTimesGate()
      Source(List(1, 2))
        .gather(() => Gatherer.oneToOne[Int, Int](_ + 10, () => gate.mark()))
        .runWith(TestSink[Int]())
        .request(2)
        .expectNext(11, 12)
        .expectComplete()
      gate.ensure()
    }

    "preserve order within each run of the same parity and flush the last run" in {
      val completed = BeenCalledTimesGate()
      val runs = Source(List(6, 7, 5, 2, 8, 4, 7))
        .gather(() =>
          new Gatherer[Int, List[Int]] {
            private var reversed = List.empty[Int]

            private def flush(out: GatherCollector[List[Int]]): Unit = {
              out.push(reversed.reverse)
              reversed = Nil
            }

            override def apply(n: Int, out: GatherCollector[List[Int]]): Unit = {
              if (reversed.headOption.exists(_ % 2 != n % 2)) flush(out)
              reversed = n :: reversed
            }

            override def onComplete(out: GatherCollector[List[Int]]): Unit = {
              completed.mark()
              if (reversed.nonEmpty) flush(out)
            }
          })
        .runWith(TestSink[List[Int]]())

      runs.request(4).expectNextN(4) shouldBe Seq(List(6), List(7, 5), List(2, 8, 4), List(7))
      runs.expectComplete()
      completed.ensure()
    }

    "suppress adjacent duplicates but emit a value again after an intervening change" in {
      val completed = BeenCalledTimesGate()
      val transitions = Source(List(0, 4, 4, 1, 1, 1, 0))
        .gather(() =>
          new Gatherer[Int, Int] {
            private var previous = Option.empty[Int]

            override def apply(n: Int, out: GatherCollector[Int]): Unit =
              if (!previous.contains(n)) {
                out.push(n)
                previous = Some(n)
              }

            override def onComplete(out: GatherCollector[Int]): Unit = completed.mark()
          })
        .runWith(TestSink[Int]())

      transitions.request(4).expectNext(0, 4, 1, 0).expectComplete()
      completed.ensure()
    }

    "resume when supervision says Resume" in {
      Source(List(1, 2, 3, 4, 5))
        .gather(() =>
          new Gatherer[Int, Int] {
            private var sum = 0

            override def apply(elem: Int, collector: GatherCollector[Int]): Unit =
              if (elem % 2 == 0)
                throw ex
              else {
                sum += elem
                collector.push(sum)
              }
          })
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .runWith(TestSink[Int]())
        .request(3)
        .expectNext(1, 4, 9)
        .expectComplete()
    }

    "emit onComplete elements before restarting" in {
      val generation = new AtomicInteger(0)
      val (source, sink) = TestSource[String]()
        .viaMat(Flow[String].gather(() => {
          val currentGeneration = generation.incrementAndGet()
          new Gatherer[String, String] {
            override def apply(elem: String, collector: GatherCollector[String]): Unit =
              if (elem == "boom") throw TE("boom")
              else collector.push(s"$elem$currentGeneration")

            override def onComplete(collector: GatherCollector[String]): Unit =
              collector.push(s"onClose$currentGeneration")
          }
        }))(Keep.left)
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.restartingDecider))
        .toMat(TestSink())(Keep.both)
        .run()

      sink.request(1)
      source.sendNext("one")
      sink.expectNext("one1")
      sink.request(1)
      source.sendNext("boom")
      sink.expectNext("onClose1")
      sink.request(1)
      source.sendNext("two")
      sink.expectNext("two2")
      sink.cancel()
      source.expectCancellation()
    }

    "restart and recreate gatherer state when supervision says Restart" in {
      val generation = new AtomicInteger(0)
      Source(List(1, 2, 3, 4, 5))
        .gather(() => {
          generation.incrementAndGet()
          new Gatherer[Int, (Int, Int)] {
            private var agg = 0

            override def apply(elem: Int, collector: GatherCollector[(Int, Int)]): Unit =
              if (elem % 3 == 0)
                throw ex
              else {
                collector.push((agg, elem))
                agg += elem
              }
          }
        })
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.restartingDecider))
        .runWith(TestSink[(Int, Int)]())
        .request(5)
        .expectNext((0, 1))
        .expectNext((1, 2))
        .expectNext((0, 4))
        .expectNext((4, 5))
        .expectComplete()
      generation.get() shouldBe 2
    }

    "stop when supervision says Stop" in {
      val gate = BeenCalledTimesGate()
      Source(List(1, 2, 3, 4, 5))
        .gather(() =>
          new Gatherer[Int, (Int, Int)] {
            private var agg = 0

            override def apply(elem: Int, collector: GatherCollector[(Int, Int)]): Unit =
              if (elem % 3 == 0)
                throw ex
              else {
                collector.push((agg, elem))
                agg += elem
              }

            override def onComplete(collector: GatherCollector[(Int, Int)]): Unit =
              gate.mark()
          })
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.stoppingDecider))
        .runWith(TestSink[(Int, Int)]())
        .request(5)
        .expectNext((0, 1))
        .expectNext((1, 2))
        .expectError(ex)
      gate.ensure()
    }

    "fail on upstream failure when onComplete emits nothing" in {
      val gate = BeenCalledTimesGate()
      val (source, sink) = TestSource[Int]()
        .gather(() =>
          new Gatherer[Int, Int] {
            override def apply(elem: Int, collector: GatherCollector[Int]): Unit =
              collector.push(elem)

            override def onComplete(collector: GatherCollector[Int]): Unit =
              gate.mark()
          })
        .toMat(TestSink[Int]())(Keep.both)
        .run()

      sink.request(3)
      source.sendNext(1)
      sink.expectNext(1)
      source.sendNext(2)
      sink.expectNext(2)
      source.sendError(ex)
      sink.expectError(ex)
      gate.ensure()
    }

    "defer upstream failure until onComplete elements are emitted" in {
      val (source, sink) = TestSource[Int]()
        .gather(() =>
          new Gatherer[Int, Int] {
            private var sum = 0

            override def apply(elem: Int, collector: GatherCollector[Int]): Unit = {
              sum += elem
              collector.push(sum)
            }

            override def onComplete(collector: GatherCollector[Int]): Unit =
              collector.push(-1)
          })
        .toMat(TestSink[Int]())(Keep.both)
        .run()

      sink.request(3)
      source.sendNext(1)
      sink.expectNext(1)
      source.sendNext(2)
      sink.expectNext(3)
      source.sendError(ex)
      sink.expectNext(-1)
      sink.expectError(ex)
    }

    "emit buffered elements before failing when supervision stops the stage" in {
      Source(List(1, 2, 3))
        .gather(() =>
          new Gatherer[Int, List[Int]] {
            private var buffer = List.empty[Int]

            override def apply(elem: Int, collector: GatherCollector[List[Int]]): Unit =
              if (elem == 3)
                throw ex
              else
                buffer = elem :: buffer

            override def onComplete(collector: GatherCollector[List[Int]]): Unit =
              if (buffer.nonEmpty)
                collector.push(buffer.reverse)
          })
        .runWith(TestSink[List[Int]]())
        .request(2)
        .expectNext(List(1, 2))
        .expectError(ex)
    }

    "call onComplete when supervision stops the stage" in {
      val gate = BeenCalledTimesGate()
      val promise = Promise[Done]()
      val done = Source
        .single(1)
        .gather(() =>
          new Gatherer[Int, Int] {
            override def apply(elem: Int, collector: GatherCollector[Int]): Unit =
              throw ex

            override def onComplete(collector: GatherCollector[Int]): Unit = {
              gate.mark()
              promise.complete(Success(Done))
            }
          })
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.stoppingDecider))
        .runWith(Sink.ignore)

      done.failed.futureValue shouldBe ex
      Await.result(promise.future, 3.seconds) shouldBe Done
      gate.ensure()
    }

    "cancel upstream when downstream cancels" in {
      val gate = BeenCalledTimesGate()
      val promise = Promise[Done]()
      val source = TestSource[Int]()
        .via(Flow[Int].gather(() =>
          new Gatherer[Int, Int] {
            override def apply(elem: Int, collector: GatherCollector[Int]): Unit =
              collector.push(elem)

            override def onComplete(collector: GatherCollector[Int]): Unit = {
              gate.mark()
              promise.complete(Success(Done))
            }
          }))
        .toMat(Sink.cancelled)(Keep.left)
        .run()

      source.expectCancellation()
      Await.result(promise.future, 3.seconds) shouldBe Done
      gate.ensure()
    }

    "cancel upstream when downstream fails" in {
      val gate = BeenCalledTimesGate()
      val promise = Promise[Done]()
      val testProbe = TestSubscriber.probe[Int]()
      val source = TestSource[Int]()
        .via(Flow[Int].gather(() =>
          new Gatherer[Int, Int] {
            override def apply(elem: Int, collector: GatherCollector[Int]): Unit =
              collector.push(elem)

            override def onComplete(collector: GatherCollector[Int]): Unit = {
              gate.mark()
              promise.complete(Success(Done))
            }
          }))
        .toMat(Sink.fromSubscriber(testProbe))(Keep.left)
        .run()

      testProbe.cancel(ex)
      source.expectCancellationWithCause(ex)
      Await.result(promise.future, 3.seconds) shouldBe Done
      gate.ensure()
    }

    "invoke onComplete exactly once when downstream cancels while draining final elements" in {
      val closedCounter = new AtomicInteger(0)
      assertAllStagesStopped {
        val (source, sink) = TestSource[Int]()
          .gather(() =>
            new Gatherer[Int, Int] {
              override def apply(elem: Int, collector: GatherCollector[Int]): Unit =
                collector.push(elem)

              override def onComplete(collector: GatherCollector[Int]): Unit = {
                closedCounter.incrementAndGet()
                collector.push(100)
                collector.push(200)
              }
            })
          .toMat(TestSink[Int]())(Keep.both)
          .run()

        try {
          sink.request(2)
          source.sendNext(1)
          sink.expectNext(1)
          source.sendComplete()
          sink.expectNext(100)
        } finally sink.cancel()
      }
      closedCounter.get() shouldBe 1
    }

    "not restart gatherer when downstream cancels while draining restart elements" in {
      val generation = new AtomicInteger(0)
      assertAllStagesStopped {
        val (source, sink) = TestSource[Int]()
          .gather(() => {
            val currentGeneration = generation.incrementAndGet()
            new Gatherer[Int, Int] {
              override def apply(elem: Int, collector: GatherCollector[Int]): Unit =
                throw TE(s"boom-$currentGeneration")

              override def onComplete(collector: GatherCollector[Int]): Unit = {
                collector.push(100 + currentGeneration)
                collector.push(200 + currentGeneration)
              }
            }
          })
          .withAttributes(ActorAttributes.supervisionStrategy(Supervision.restartingDecider))
          .toMat(TestSink[Int]())(Keep.both)
          .run()

        try {
          sink.request(1)
          source.sendNext(1)
          sink.expectNext(101)
        } finally sink.cancel()
        source.expectCancellation()
      }
      generation.get() shouldBe 1
    }

    "fail when emitting null" in {
      Source.single(1)
        .gather(() =>
          new Gatherer[Int, String] {
            override def apply(elem: Int, collector: GatherCollector[String]): Unit =
              collector.push(null.asInstanceOf[String])
          })
        .runWith(TestSink[String]())
        .request(1)
        .expectError() shouldBe a[NullPointerException]
    }

    Seq("before demand" -> false, "after delivering one element" -> true).foreach { case (when, pull) =>
      s"call onComplete once on abrupt materializer termination $when" in {
        val delivered = Promise[Int]()
        val closedWith = new AtomicReference(Vector.empty[Int])
        val source = if (pull) Source.single(17).concat(Source.never[Int]) else Source.single(17)
        val sink = if (pull) Sink.foreach[Int](n => delivered.success(n)) else Sink.never

        @nowarn("msg=deprecated")
        val owner = ActorMaterializer()
        val shutdown = TestProbe()
        val supervisor = shutdown.watch(owner.supervisor)
        val termination = source
          .gather(() =>
            new Gatherer[Int, Int] {
              private var processed = 0

              override def apply(n: Int, out: GatherCollector[Int]): Unit = {
                processed += 1
                out.push(n)
              }

              override def onComplete(out: GatherCollector[Int]): Unit =
                closedWith.updateAndGet(_ :+ processed)
            })
          .runWith(sink)(owner)

        try {
          if (pull) delivered.future.futureValue shouldBe 17
          termination.isCompleted shouldBe false
        } finally owner.shutdown()

        // Wait for all stage cleanup, including any duplicate invocation, before reading the trace.
        shutdown.expectTerminated(supervisor)
        termination.failed.futureValue shouldBe a[AbruptStageTerminationException]
        closedWith.get() shouldBe Vector(if (pull) 1 else 0)
      }
    }

    "will not call onComplete twice if apply fails" in {
      val closedCounter = new AtomicInteger(0)
      val probe = Source
        .repeat(1)
        .gather(() =>
          new Gatherer[Int, String] {
            override def apply(elem: Int, collector: GatherCollector[String]): Unit =
              throw TE("failing read")

            override def onComplete(collector: GatherCollector[String]): Unit =
              closedCounter.incrementAndGet()
          })
        .runWith(TestSink[String]())

      probe.request(1)
      probe.expectError(TE("failing read"))
      closedCounter.get() shouldBe 1
    }

    "will not call onComplete twice if both apply and onComplete fail" in {
      val closedCounter = new AtomicInteger(0)
      val probe = Source
        .repeat(1)
        .gather(() =>
          new Gatherer[Int, Int] {
            override def apply(elem: Int, collector: GatherCollector[Int]): Unit =
              throw TE("failing read")

            override def onComplete(collector: GatherCollector[Int]): Unit =
              if (closedCounter.incrementAndGet() == 1)
                throw TE("boom")
          })
        .runWith(TestSink[Int]())

      EventFilter[TE](occurrences = 1).intercept {
        probe.request(1)
        probe.expectError(TE("boom"))
      }
      closedCounter.get() shouldBe 1
    }

    "will not call onComplete twice on cancel when onComplete fails" in {
      val closedCounter = new AtomicInteger(0)
      val (source, sink) = TestSource[Int]()
        .viaMat(Flow[Int].gather(() =>
          new Gatherer[Int, Int] {
            override def apply(elem: Int, collector: GatherCollector[Int]): Unit =
              collector.push(elem)

            override def onComplete(collector: GatherCollector[Int]): Unit = {
              closedCounter.incrementAndGet()
              throw TE("boom")
            }
          }))(Keep.left)
        .toMat(TestSink[Int]())(Keep.both)
        .run()

      EventFilter[TE](occurrences = 1).intercept {
        sink.request(1)
        source.sendNext(1)
        sink.expectNext(1)
        sink.cancel()
        source.expectCancellation()
      }
      closedCounter.get() shouldBe 1
    }

    "will not call onComplete twice if onComplete fails on upstream complete" in {
      val closedCounter = new AtomicInteger(0)
      val (source, sink) = TestSource[Int]()
        .gather(() =>
          new Gatherer[Int, Int] {
            override def apply(elem: Int, collector: GatherCollector[Int]): Unit =
              collector.push(elem)

            override def onComplete(collector: GatherCollector[Int]): Unit = {
              closedCounter.incrementAndGet()
              throw TE("boom")
            }
          })
        .toMat(TestSink[Int]())(Keep.both)
        .run()

      EventFilter[TE](occurrences = 1).intercept {
        sink.request(1)
        source.sendNext(1)
        sink.expectNext(1)
        sink.request(1)
        source.sendComplete()
        sink.expectError(TE("boom"))
      }
      closedCounter.get() shouldBe 1
    }

    "create independent gatherer instances per materialization" in {
      val stateCounter = new AtomicInteger(0)
      val flow = Flow[Int]
        .gather(() => {
          stateCounter.incrementAndGet()
          new Gatherer[Int, Int] {
            private var acc = 0
            override def apply(elem: Int, collector: GatherCollector[Int]): Unit = {
              acc += elem
              collector.push(acc)
            }
          }
        })

      val source1 = Source(1 to 3).via(flow).runWith(TestSink[Int]())
      val source2 = Source(10 to 12).via(flow).runWith(TestSink[Int]())

      source1.request(3)
        .expectNext(1, 3, 6)
        .expectComplete()
      source2.request(3)
        .expectNext(10, 21, 33)
        .expectComplete()

      // Factory should be called once per materialization
      stateCounter.get() shouldBe 2
    }

    "call onComplete for empty upstream" in {
      val gate = BeenCalledTimesGate()
      Source.empty[Int]
        .gather(() =>
          new Gatherer[Int, Int] {
            override def apply(elem: Int, collector: GatherCollector[Int]): Unit =
              collector.push(elem)

            override def onComplete(collector: GatherCollector[Int]): Unit =
              gate.mark()
          })
        .runWith(TestSink[Int]())
        .request(1)
        .expectComplete()
      gate.ensure()
    }

    "fail when onComplete emits null" in {
      Source.single(1)
        .gather(() =>
          new Gatherer[Int, String] {
            override def apply(elem: Int, collector: GatherCollector[String]): Unit = ()
            override def onComplete(collector: GatherCollector[String]): Unit =
              collector.push(null.asInstanceOf[String])
          })
        .runWith(TestSink[String]())
        .request(1)
        .expectError() shouldBe a[NullPointerException]
    }

    "handle 3+ outputs with backpressure mid-drain" in {
      Source.single(1)
        .gather(() =>
          new Gatherer[Int, Int] {
            override def apply(elem: Int, collector: GatherCollector[Int]): Unit = {
              collector.push(elem)
              collector.push(elem + 1)
              collector.push(elem + 2)
              collector.push(elem + 3)
            }
          })
        .runWith(TestSink[Int]())
        .request(2)
        .expectNext(1, 2)
        .expectNoMessage(200.millis)
        .request(2)
        .expectNext(3, 4)
        .expectComplete()
    }

    "support junction output ports" in {
      val source = Source(List((1, 1), (2, 2)))
      val graph = RunnableGraph.fromGraph(GraphDSL.createGraph(TestSink[(Int, Int)]()) { implicit b => sink =>
        import GraphDSL.Implicits._
        val unzip = b.add(Unzip[Int, Int]())
        val zip = b.add(Zip[Int, Int]())
        val gather = b.add(Flow[(Int, Int)].gather(() =>
          (elem: (Int, Int), collector: GatherCollector[(Int, Int)]) => collector.push(elem)))

        source     ~> unzip.in
        unzip.out0 ~> zip.in0
        unzip.out1 ~> zip.in1
        zip.out    ~> gather ~> sink.in

        ClosedShape
      })

      graph
        .run()
        .request(2)
        .expectNext((1, 1))
        .expectNext((2, 2))
        .expectComplete()
    }

    "preserve Supervision.Stop failure if upstream also fails while draining multi-element onComplete output" in {
      val stageFailure = TE("stage failure")
      val upstreamFailure = TE("upstream failure")
      val (pub, sub) = TestSource[Int]()
        .gather(() =>
          new Gatherer[Int, Int] {
            override def apply(elem: Int, collector: GatherCollector[Int]): Unit =
              throw stageFailure
            override def onComplete(collector: GatherCollector[Int]): Unit = {
              collector.push(101)
              collector.push(102)
            }
          })
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.stoppingDecider))
        .toMat(TestSink[Int]())(Keep.both)
        .run()

      sub.request(1)
      pub.sendNext(1)
      sub.expectNext(101)
      // Upstream fails while 102 is still buffered for drain after Supervision.Stop.
      pub.sendError(upstreamFailure)
      sub.request(1)
      sub.expectNext(102)
      sub.expectError(stageFailure)
    }

    "reject null arguments in Gatherer.oneToOne" in {
      a[IllegalArgumentException] should be thrownBy Gatherer.oneToOne[Int, Int](null)
      a[IllegalArgumentException] should be thrownBy Gatherer.oneToOne[Int, Int](null, () => ())
      a[IllegalArgumentException] should be thrownBy Gatherer.oneToOne[Int, Int](x => x, null)
    }
  }
}
