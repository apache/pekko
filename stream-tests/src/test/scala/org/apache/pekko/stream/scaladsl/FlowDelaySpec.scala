/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2015-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.scaladsl

import scala.concurrent.{ Await, Promise }
import scala.concurrent.duration._
import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.Done
import pekko.actor.{ ActorSystem, Cancellable }
import pekko.event.LoggingAdapter
import pekko.stream.Attributes._
import pekko.stream.OverflowStrategies.EmitEarly
import pekko.stream._
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.scaladsl.TestSink
import pekko.testkit.{ ExplicitlyTriggeredScheduler, TestDuration, TestKit, TimingTest }

import org.scalatest.concurrent.PatienceConfiguration
import org.scalatest.time.Milliseconds
import org.scalatest.time.Span

import com.typesafe.config.{ Config, ConfigValueFactory }

class FlowDelaySpec extends StreamSpec {

  "A Delay" must {

    "deliver elements with some time shift" taggedAs TimingTest in {
      Await.result(Source(1 to 10).delay(1.seconds).grouped(100).runWith(Sink.head), 1200.millis) should ===(1 to 10)
    }

    "add delay to initialDelay if exists upstream" taggedAs TimingTest in {
      Source(1 to 10)
        .initialDelay(1.second)
        .delay(1.second)
        .runWith(TestSink[Int]())
        .request(10)
        .expectNoMessage(1800.millis)
        .expectNext(300.millis, 1)
        .expectNextN(2 to 10)
        .expectComplete()
    }

    "deliver element after time passed from actual receiving element" in {
      Source(1 to 3)
        .delay(300.millis)
        .runWith(TestSink[Int]())
        .request(2)
        .expectNoMessage(200.millis) // delay
        .expectNext(200.millis, 1) // delayed element
        .expectNext(100.millis, 2) // buffered element
        .expectNoMessage(200.millis)
        .request(1)
        .expectNext(3) // buffered element
        .expectComplete()
    }

    "deliver elements with delay for slow stream" in {
      val c = TestSubscriber.manualProbe[Int]()
      val p = TestPublisher.manualProbe[Int]()

      Source.fromPublisher(p).delay(300.millis).to(Sink.fromSubscriber(c)).run()
      val cSub = c.expectSubscription()
      val pSub = p.expectSubscription()
      cSub.request(100)
      pSub.sendNext(1)
      c.expectNoMessage(200.millis)
      c.expectNext(1)
      pSub.sendNext(2)
      c.expectNoMessage(200.millis)
      c.expectNext(2)
      pSub.sendComplete()
      c.expectComplete()
    }

    "deliver delayed elements that arrive within the same timeout as preceding group of elements" taggedAs TimingTest in {
      val c = TestSubscriber.manualProbe[Int]()
      val p = TestPublisher.manualProbe[Int]()

      Source.fromPublisher(p).delay(300.millis).to(Sink.fromSubscriber(c)).run()
      val cSub = c.expectSubscription()
      val pSub = p.expectSubscription()
      cSub.request(100)
      pSub.sendNext(1)
      pSub.sendNext(2)
      c.expectNoMessage(200.millis)
      pSub.sendNext(3)
      c.expectNext(1)
      c.expectNext(2)
      c.expectNoMessage(150.millis)
      c.expectNext(3)
      pSub.sendComplete()
      c.expectComplete()
    }

    "drop tail for internal buffer if it's full in DropTail mode" in {
      Await.result(
        Source(1 to 20)
          .delay(1.seconds, DelayOverflowStrategy.dropTail)
          .withAttributes(inputBuffer(16, 16))
          .grouped(100)
          .runWith(Sink.head),
        1200.millis) should ===((1 to 15).toList :+ 20)
    }

    "drop head for internal buffer if it's full in DropHead mode" in {
      Await.result(
        Source(1 to 20)
          .delay(1.seconds, DelayOverflowStrategy.dropHead)
          .withAttributes(inputBuffer(16, 16))
          .grouped(100)
          .runWith(Sink.head),
        1200.millis) should ===(5 to 20)
    }

    "clear all for internal buffer if it's full in DropBuffer mode" in {
      Await.result(
        Source(1 to 20)
          .delay(1.seconds, DelayOverflowStrategy.dropBuffer)
          .withAttributes(inputBuffer(16, 16))
          .grouped(100)
          .runWith(Sink.head),
        1200.millis) should ===(17 to 20)
    }

    "schedule the new head's own delay when overflow drops the current head" in {
      val config = system.settings.config.withValue(
        "pekko.scheduler.implementation",
        ConfigValueFactory.fromAnyRef(classOf[DelayTestScheduler].getName))
      val isolated = ActorSystem("DelayOverflow", config)
      try {
        val clock = isolated.scheduler.asInstanceOf[DelayTestScheduler]
        val mat = SystemMaterializer(isolated).materializer

        def check(strategy: DelayOverflowStrategy, size: Int, input: List[String], rearmOn: String,
            expected: List[String]): Unit = withClue(s"$strategy, size $size: ") {
          var calls = Vector.empty[String]
          var first = Option.empty[Cancellable]
          var replacement = Option.empty[Cancellable]
          var firstCancelled = false
          var acceptedB = 0L
          var registeredWait = Duration.Zero
          var deadlineFromB = Duration.Zero

          // Never advance the scheduler. The last zero-delay elements must drain on their own.
          val result = Source(input)
            .delayWith(
              () =>
                (element: String) => {
                  calls :+= element
                  if (element == "B") acceptedB = System.nanoTime()
                  if (element == "A") clock.observeNextTimer((_, task) => first = Some(task))
                  else if (element == rearmOn)
                    clock.observeNextTimer { (wait, task) =>
                      firstCancelled = first.exists(_.isCancelled)
                      replacement = Some(task)
                      registeredWait = wait
                      deadlineFromB = (System.nanoTime() - acceptedB).nanos + wait
                    }
                  element match {
                    case "A" => 1.minute
                    case "B" => 2.minutes
                    case _   => Duration.Zero
                  }
                },
              strategy)
            .withAttributes(inputBuffer(size, size))
            .map(elem => elem -> replacement.exists(_.isCancelled))
            .runWith(Sink.seq)(mat)

          Await.result(result, 5.seconds.dilated) shouldBe expected.map(_ -> true)
          calls shouldBe input
          firstCancelled shouldBe true
          registeredWait should be <= 2.minutes
          deadlineFromB should be >= (2.minutes - 10.millis)
        }

        List(DelayOverflowStrategy.dropHead, DelayOverflowStrategy.dropTail, DelayOverflowStrategy.dropBuffer)
          .foreach(check(_, 1, List("A", "B", "C"), "B", List("C")))

        // C displaces A, promoting the already buffered B. D then displaces B.
        check(DelayOverflowStrategy.dropHead, 2, List("A", "B", "C", "D"), "C", List("C", "D"))

        // The first pull only covers the seed. B replaces A before the next pull, without advancing the clock.
        var pendingA = Option.empty[Cancellable]
        val reachedB = Promise[Option[Cancellable]]()
        val deferred = Source(List("seed", "A", "B"))
          .delayWith(
            () =>
              (element: String) => {
                if (element == "A") clock.observeNextTimer((_, task) => pendingA = Some(task))
                if (element == "B") reachedB.success(pendingA)
                if (element == "A") 1.minute else Duration.Zero
              },
            DelayOverflowStrategy.dropHead)
          .withAttributes(inputBuffer(1, 1))
          .runWith(TestSink[String]())(mat)
        try {
          deferred.request(1).expectNext("seed")
          val previous = Await.result(reachedB.future, 5.seconds.dilated)
          deferred.request(1).expectNext("B").expectComplete()
          previous.exists(_.isCancelled) shouldBe true
        } finally deferred.cancel()

        // With two slots dropTail replaces B, not A. D arrives after C has been admitted.
        var first = Option.empty[Cancellable]
        val stillArmed = Promise[Boolean]()
        val probe = Source(List("A", "B", "C", "D"))
          .delayWith(
            () =>
              (element: String) => {
                if (element == "A") clock.observeNextTimer((_, task) => first = Some(task))
                if (element == "D") stillArmed.success(first.exists(!_.isCancelled))
                1.minute
              },
            DelayOverflowStrategy.dropTail)
          .withAttributes(inputBuffer(2, 2))
          .runWith(TestSink[String]())(mat)
        try {
          probe.request(1)
          Await.result(stillArmed.future, 5.seconds.dilated) shouldBe true
        } finally probe.cancel()
      } finally {
        TestKit.shutdownActorSystem(isolated, verifySystemShutdown = true)
      }
    }

    "pass elements with delay through normally in backpressured mode" in {
      Source(1 to 3)
        .delay(300.millis, DelayOverflowStrategy.backpressure)
        .withAttributes(inputBuffer(1, 1))
        .runWith(TestSink[Int]())
        .request(5)
        .expectNoMessage(200.millis)
        .expectNext(200.millis, 1)
        .expectNoMessage(200.millis)
        .expectNext(200.millis, 2)
        .expectNoMessage(200.millis)
        .expectNext(200.millis, 3)
    }

    "fail on overflow in Fail mode" in {
      Source(1 to 20)
        .delay(300.millis, DelayOverflowStrategy.fail)
        .withAttributes(inputBuffer(16, 16))
        .runWith(TestSink[Int]())
        .request(100)
        .expectError(new BufferOverflowException("Buffer overflow for delay operator (max capacity was: 16)!"))

    }

    "emit early when buffer is full and in EmitEarly mode" in {
      val c = TestSubscriber.manualProbe[Int]()
      val p = TestPublisher.manualProbe[Int]()

      Source
        .fromPublisher(p)
        .delay(10.seconds, DelayOverflowStrategy.emitEarly)
        .withAttributes(inputBuffer(16, 16))
        .to(Sink.fromSubscriber(c))
        .run()
      val cSub = c.expectSubscription()
      val pSub = p.expectSubscription()
      cSub.request(20)

      for (i <- 1 to 16) pSub.sendNext(i)
      c.expectNoMessage(300.millis)
      pSub.sendNext(17)
      c.expectNext(100.millis, 1)
      // fail will terminate despite of non empty internal buffer
      pSub.sendError(new RuntimeException() with NoStackTrace)
    }

    "properly delay according to buffer size" taggedAs TimingTest in {
      import system.dispatcher

      import pekko.pattern.pipe

      // With a buffer size of 1, delays add up
      Source(1 to 5)
        .delay(500.millis, DelayOverflowStrategy.backpressure)
        .withAttributes(Attributes.inputBuffer(initial = 1, max = 1))
        .runWith(Sink.ignore)
        .pipeTo(testActor)

      expectNoMessage(2.seconds)
      expectMsg(Done)

      // With a buffer large enough to hold all arriving elements, delays don't add up
      Source(1 to 100)
        .delay(1.second, DelayOverflowStrategy.backpressure)
        .withAttributes(Attributes.inputBuffer(initial = 100, max = 100))
        .runWith(Sink.ignore)
        .pipeTo(testActor)

      expectMsg(Done)

      // Delays that are already present are preserved when buffer is large enough
      Source
        .tick(100.millis, 100.millis, ())
        .take(10)
        .delay(1.second, DelayOverflowStrategy.backpressure)
        .withAttributes(Attributes.inputBuffer(initial = 10, max = 10))
        .runWith(Sink.ignore)
        .pipeTo(testActor)

      expectNoMessage(900.millis)
      expectMsg(Done)
    }

    "not overflow buffer when DelayOverflowStrategy.backpressure" in {
      val probe = Source(1 to 6)
        .delay(100.millis, DelayOverflowStrategy.backpressure)
        .withAttributes(Attributes.inputBuffer(2, 2))
        .throttle(1, 200.millis, 1, ThrottleMode.Shaping)
        .runWith(TestSink())

      probe.request(10).expectNextN(1 to 6).expectComplete()
    }

    "not drop messages on overflow when EmitEarly" in {
      val probe =
        Source(1 to 2).delay(1.second, EmitEarly).withAttributes(Attributes.inputBuffer(1, 1)).runWith(TestSink())

      probe.request(10).expectNextN(1 to 2).expectComplete()
    }

    "not block overdue elements from being pushed to downstream stages" in {
      val N = 128
      val batchSize = 16
      val delayMillis = 500

      val elements = (1 to N).iterator

      val future = Source
        .tick(0.millis, 10.millis, 1)
        .mapConcat(_ => (1 to batchSize).map(_ => elements.next()))
        .take(N)
        .map { elem =>
          System.nanoTime() -> elem
        }
        .delay(delayMillis.millis, DelayOverflowStrategy.backpressure)
        .withAttributes(Attributes.inputBuffer(4, 4))
        .map {
          case (startTimestamp, elem) =>
            (System.nanoTime() - startTimestamp) / 1e6 -> elem
        }
        .runWith(Sink.seq)

      val results = future.futureValue(PatienceConfiguration.Timeout(Span(60000, Milliseconds)))
      results.length shouldBe N

      // check if every elements are delayed by roughly the same amount of time
      val delayHistogram = results.map(x => Math.floor(x._1 / delayMillis) * delayMillis).groupBy(identity).map {
        case (bucket, delays) => (bucket, delays.length)
      }

      delayHistogram shouldEqual Map(delayMillis.toDouble -> N)
    }

    // repeater for #27095
    "not throw NPE when using EmitEarly and buffer is full" taggedAs TimingTest in {
      val result =
        Source(1 to 9)
          .delay(1.second, DelayOverflowStrategy.emitEarly)
          .addAttributes(Attributes.inputBuffer(5, 5))
          .runWith(Sink.seq)
          .futureValue

      result should ===((1 to 9).toSeq)
    }

    "work with empty source" in {
      Source.empty[Int].delay(Duration.Zero).runWith(TestSink()).request(1).expectComplete()
    }

    "work with fixed delay" in {

      val fixedDelay = 1.second

      val elems = 1 to 10

      val probe = Source(elems)
        .map(_ => System.nanoTime())
        .delay(fixedDelay)
        .map(start => System.nanoTime() - start)
        .runWith(TestSink())

      elems.foreach(_ => {
        val next = probe.request(1).expectNext(fixedDelay + fixedDelay.dilated)
        next should be >= fixedDelay.toNanos
      })

      probe.expectComplete()

    }

    "work without delay" in {

      val elems = Vector(1, 2, 3, 4, 5, 6, 7, 8, 9, 0)

      Source(elems).delay(Duration.Zero).runWith(TestSink()).request(elems.size).expectNextN(elems).expectComplete()
    }

    "work with linear increasing delay" taggedAs TimingTest in {

      val elems = 1 to 10
      val step = 1.second
      val initial = 1.second
      val max = 5.seconds

      def incWhile(i: (Int, Long)): Boolean = i._1 < 7

      val probe = Source(elems)
        .map(e => (e, System.nanoTime()))
        .delayWith(
          () => DelayStrategy.linearIncreasingDelay(step, incWhile, initial, max),
          OverflowStrategy.backpressure)
        .map(start => System.nanoTime() - start._2)
        .runWith(TestSink())

      elems.foreach(e =>
        if (incWhile((e, 1L))) {
          val afterIncrease = initial + e * step
          val delay = if (afterIncrease < max) {
            afterIncrease
          } else {
            max
          }
          val next = probe.request(1).expectNext(delay + delay.dilated)
          next should be >= delay.toNanos
        } else {
          val next = probe.request(1).expectNext(initial + initial.dilated)
          next should be >= initial.toNanos
        })

      probe.expectComplete()

    }

    "allow the initial linear delay to equal its maximum" in {
      for (cap <- List(Duration.Zero, 1.second, Long.MaxValue.nanos)) {
        val seen = List.newBuilder[Boolean]
        val strategy = DelayStrategy.linearIncreasingDelay[Boolean](
          1.nano,
          increase => { seen += increase; increase },
          initialDelay = cap,
          maxDelay = cap)

        List(true, false, true).map(strategy.nextDelay) shouldBe List(cap, cap, cap)
        seen.result() shouldBe List(true, false, true)
      }
    }

    "cap a linear increase before adding a step that would overflow" in {
      for (cap <- List(1.nano, 2.nanos)) {
        val strategy = DelayStrategy.linearIncreasingDelay[Boolean](Long.MaxValue.nanos, identity, 1.nano, cap)
        List(true, false, true).map(strategy.nextDelay) shouldBe List(cap, 1.nano, cap)
      }
    }

    "keep the sum's time unit when a linear delay first reaches its maximum" in {
      val strategy = DelayStrategy.linearIncreasingDelay[Boolean](500.millis, identity, 500.millis, 1.second)
      val first = strategy.nextDelay(true)
      first.length shouldBe 1000L
      first.unit shouldBe MILLISECONDS
      val capped = strategy.nextDelay(true)
      capped.length shouldBe 1L
      capped.unit shouldBe SECONDS
    }

    "increase, cap and reset a Java linear delay" in {
      import java.time.Duration.ofMillis

      val inputs = List(1, 2, 3, 4, 0, 5)
      val seen = List.newBuilder[Int]
      val strategy = javadsl.DelayStrategy.linearIncreasingDelay[Int](
        ofMillis(3),
        i => { seen += i; i > 0 },
        ofMillis(2),
        ofMillis(9))

      inputs.map(strategy.nextDelay) shouldBe List(5L, 8L, 9L, 9L, 2L, 5L).map(ofMillis)
      seen.result() shouldBe inputs
    }

    "cap a Java linear increase before adding a step that would overflow" in {
      val initial = java.time.Duration.ofNanos(1)
      val step = java.time.Duration.ofSeconds(Long.MaxValue, 999999999)
      for (cap <- List(initial, java.time.Duration.ofNanos(2))) {
        val strategy = javadsl.DelayStrategy.linearIncreasingDelay[Boolean](step, b => b, initial, cap)
        List(true, false, true).map(strategy.nextDelay) shouldBe List(cap, initial, cap)
      }
    }

    "propagate predicate failures at the linear delay maximum" in {
      val failure = new IllegalStateException("predicate")
      val strategy = DelayStrategy.linearIncreasingDelay[Int](1.nano, _ => throw failure, 1.nano, 1.nano)
      (intercept[IllegalStateException](strategy.nextDelay(1)) should be).theSameInstanceAs(failure)
    }

    "reject a linear delay maximum below its initial delay" in {
      intercept[IllegalArgumentException] {
        DelayStrategy.linearIncreasingDelay[Boolean](1.nano, identity, initialDelay = 2.nanos, maxDelay = 1.nano)
      }
    }

    "fail with stop supervision when delay strategy throws" in {
      val ex = new RuntimeException("boom-stop") with NoStackTrace
      val failed = Source(1 to 3)
        .delayWith(
          () =>
            new DelayStrategy[Int] {
              override def nextDelay(elem: Int): FiniteDuration =
                if (elem == 2) throw ex else Duration.Zero
            },
          OverflowStrategy.backpressure)
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.stoppingDecider))
        .runWith(Sink.seq)
        .failed
        .futureValue

      failed should be(ex)
    }

    "default to stop supervision when delay strategy throws" in {
      val ex = new RuntimeException("boom-default-stop") with NoStackTrace
      val failed = Source(1 to 3)
        .delayWith(
          () =>
            new DelayStrategy[Int] {
              override def nextDelay(elem: Int): FiniteDuration =
                if (elem == 2) throw ex else Duration.Zero
            },
          OverflowStrategy.backpressure)
        .runWith(Sink.seq)
        .failed
        .futureValue

      failed should be(ex)
    }

    "drop the offending element on resume supervision when delay strategy throws" in {
      val ex = new RuntimeException("boom-resume") with NoStackTrace
      val result = Source(1 to 3)
        .delayWith(
          () =>
            new DelayStrategy[Int] {
              override def nextDelay(elem: Int): FiniteDuration =
                if (elem == 2) throw ex else Duration.Zero
            },
          OverflowStrategy.backpressure)
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .runWith(Sink.seq)
        .futureValue

      result should ===(Seq(1, 3))
    }

    "drop the offending element and recreate stateful strategy on restart supervision" in {
      val ex = new RuntimeException("boom-restart") with NoStackTrace
      val stateNotResetEx = new RuntimeException("strategy state was not reset") with NoStackTrace
      val result = Source(1 to 3)
        .delayWith(
          () =>
            new DelayStrategy[Int] {
              private var invocationCount = 0

              override def nextDelay(elem: Int): FiniteDuration = {
                invocationCount += 1
                if (elem == 2) throw ex
                else if (invocationCount == 1) Duration.Zero
                else throw stateNotResetEx
              }
            },
          OverflowStrategy.backpressure)
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.restartingDecider))
        .runWith(Sink.seq)
        .futureValue

      result should ===(Seq(1, 3))
    }

    "keep the stateful strategy (no reset) on resume supervision" in {
      val ex = new RuntimeException("boom-resume-stateful") with NoStackTrace
      val stateWasResetEx = new RuntimeException("strategy state was reset") with NoStackTrace
      val result = Source(1 to 3)
        .delayWith(
          () =>
            new DelayStrategy[Int] {
              private var invocationCount = 0
              override def nextDelay(elem: Int): FiniteDuration = {
                invocationCount += 1
                elem match {
                  case 2                         => throw ex
                  case 3 if invocationCount != 3 => throw stateWasResetEx
                  case _                         => Duration.Zero
                }
              }
            },
          OverflowStrategy.backpressure)
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .runWith(Sink.seq)
        .futureValue
      result should ===(Seq(1, 3))
    }

    "not crash in onTimer when an overflow handler empties the buffer and the strategy throws" taggedAs TimingTest in {
      val ex = new RuntimeException("boom-overflow") with NoStackTrace
      val upstream = TestPublisher.probe[Int]()
      val downstream = TestSubscriber.probe[Int]()
      Source
        .fromPublisher(upstream)
        .delayWith(
          () =>
            new DelayStrategy[Int] {
              override def nextDelay(elem: Int): FiniteDuration =
                if (elem == 2) throw ex else 200.millis
            },
          OverflowStrategy.dropBuffer)
        .withAttributes(Attributes.inputBuffer(1, 1) and
          ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .to(Sink.fromSubscriber(downstream))
        .run()

      downstream.request(10)
      upstream.sendNext(1)
      upstream.sendNext(2)
      downstream.expectNoMessage(400.millis)
      upstream.sendNext(3)
      downstream.expectNext(500.millis, 3)
      upstream.sendComplete()
      downstream.expectComplete()
    }
  }
}

// Only observe the next registration on the strategy's call stack, not unrelated actor-system timers.
private final class DelayTestScheduler(config: Config, log: LoggingAdapter,
    threadFactory: java.util.concurrent.ThreadFactory)
    extends ExplicitlyTriggeredScheduler(config, log, threadFactory) {
  private val nextTimer = new ThreadLocal[(FiniteDuration, Cancellable) => Unit]

  def observeNextTimer(observer: (FiniteDuration, Cancellable) => Unit): Unit = nextTimer.set(observer)

  override def scheduleOnce(delay: FiniteDuration, runnable: Runnable)(implicit
      executor: scala.concurrent.ExecutionContext): Cancellable = {
    val observer = nextTimer.get()
    nextTimer.remove()
    val task = super.scheduleOnce(delay, runnable)
    if (observer ne null) observer(delay, task)
    task
  }
}
