/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2022-2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.scaladsl

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.locks.LockSupport

import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.stream.ActorAttributes
import pekko.stream.Attributes
import pekko.stream.Supervision
import pekko.stream.testkit._
import pekko.stream.testkit.scaladsl.TestSink
import pekko.stream.testkit.scaladsl.TestSource
import pekko.testkit.EventFilter
import pekko.testkit.TestDuration
import pekko.testkit.TestLatch
import pekko.testkit.TestProbe
import pekko.testkit.WithLogCapturing

import org.scalatest.compatible.Assertion
import org.scalatest.time.Millis
import org.scalatest.time.Span

// Tests ported from akka/akka-core#31582 and akka/akka-core#31882,
// adapted for the original operator (one operation at a time per key).
class FlowMapAsyncPartitionedSpec extends StreamSpec with WithLogCapturing {
  import Utils.TE

  // The default ScalaFutures patience of 6 seconds is too tight for the supervised-resume
  // and bulk-throughput cases in this suite under JDK 25 nightly contention. Scale by the
  // configured pekko.test.timefactor so CI dilation is honoured.
  override implicit def patienceConfig: PatienceConfig =
    PatienceConfig(timeout = 30.seconds.dilated, interval = Span(15, Millis))

  private def verifyCompletedElementsAreEmittedAfterDemandResumes(orderedOutput: Boolean): Unit = {
    val processingProbe = TestProbe()
    val promises = Array.fill(4)(Promise[Int]())
    val operation: (Int, Int) => Future[Int] = { (elem, _) =>
      processingProbe.ref ! elem
      promises(elem).future
    }
    val flow =
      if (orderedOutput) Flow[Int].mapAsyncPartitioned(3)(identity)(operation)
      else Flow[Int].mapAsyncPartitionedUnordered(3)(identity)(operation)
    val downstream = Source(0 until 4).via(flow).runWith(TestSink[Int]())

    downstream.request(1)
    processingProbe.expectMsg(0)
    processingProbe.expectMsg(1)
    processingProbe.expectMsg(2)

    promises(0).success(0)
    downstream.expectNext(0)
    processingProbe.expectMsg(3)

    promises(1).success(1)
    promises(2).success(2)
    promises(3).success(3)
    downstream.expectNoMessage(200.millis)

    downstream.request(3)
    val remaining = downstream.expectNextN(3)
    if (orderedOutput) remaining should ===(Seq(1, 2, 3))
    else remaining should contain theSameElementsAs Seq(1, 2, 3)
    downstream.expectComplete()
  }

  "mapAsyncPartitioned with an explicit per-key limit" must {
    "free a key permit independently of the bounded, ordered output window" in {
      val started = TestProbe()
      val promises = Array.fill(5)(Promise[Int]())
      val downstream = Source(0 until 5)
        .mapAsyncPartitioned(parallelism = 4, perPartitionConcurrency = 2)(_ == 3) { (n, _) =>
          started.ref ! n
          promises(n).future
        }
        .runWith(TestSink[Int]())

      downstream.request(1)
      started.expectMsg(0)
      started.expectMsg(1)
      started.expectMsg(3) // 2 is queued behind 0 and 1, but another key can start.
      promises(1).success(1)
      started.expectMsg(2) // 0 still prevents any emission.
      promises(2).success(2)
      promises(3).success(3)
      started.expectNoMessage(100.millis) // No fifth element fits in this window.
      promises(0).success(0)
      downstream.expectNext(0)
      started.expectMsg(4)
      promises(4).success(4)
      downstream.request(4).expectNext(1, 2, 3, 4).expectComplete()
    }

    "keep the actual key returned for each queued input, not just an equal key" in {
      val keys = Array.fill(3)(new String("a"))
      val first = Promise[Boolean]()
      val started = TestProbe()
      val downstream = Source(0 until 3)
        .mapAsyncPartitioned(3, 1) { n =>
          if (n == 2) started.ref ! "queued"
          keys(n)
        } { (n, key) =>
          started.ref ! n
          if (n == 0) first.future else Future.successful(key eq keys(n))
        }
        .runWith(TestSink[Boolean]())

      downstream.request(3)
      started.expectMsg(0)
      started.expectMsg("queued")
      first.success(true)
      started.expectMsg(1)
      started.expectMsg(2)
      downstream.expectNext(true, true, true).expectComplete()
    }

    "fail immediately on a later failure and cancel upstream despite a blocked head" in {
      val first = Promise[Int]()
      val second = Promise[Int]()
      val cause = new IllegalStateException("second failed")
      val (upstream, downstream) = TestSource[Int]()
        .mapAsyncPartitioned(3, 2)(_ => 0)((n, _) => if (n == 0) first.future else second.future)
        .toMat(TestSink[Int]())(Keep.both)
        .run()

      downstream.request(1)
      upstream.sendNext(0).sendNext(1)
      second.failure(cause)
      downstream.expectError() shouldBe theSameInstanceAs(cause)
      upstream.expectCancellation()
      first.success(0)
    }

    "drop supervised failures and nulls without demanding an extra pull to complete" in {
      for (decision <- List(Supervision.Resume, Supervision.Restart)) {
        val first = Promise[String]()
        val enqueued = TestProbe()
        val decisions = new AtomicInteger()
        val downstream = Source(0 until 5)
          .mapAsyncPartitioned(5, 1) { n =>
            if (n == 3) throw new IllegalStateException("partitioner")
            if (n == 4) enqueued.ref ! n
            0
          } { (n, _) =>
            n match {
              case 0 => first.future
              case 1 => throw new IllegalStateException("mapper")
              case 2 => Future.failed(new IllegalStateException("failed future"))
              case _ => Future.successful(null: String)
            }
          }
          .withAttributes(
            ActorAttributes.supervisionStrategy { _ =>
              decisions.incrementAndGet()
              decision
            } and Attributes.logLevels(onFailure = Attributes.LogLevels.Off))
          .runWith(TestSink[String]())

        downstream.request(1)
        enqueued.expectMsg(4)
        first.success("ok")
        downstream.expectNext("ok").expectComplete()
        decisions.get() should ===(3)
      }
    }

    "cancel upstream without starting queued work" in {
      val started = TestProbe()
      val first = Promise[Int]()
      val (upstream, downstream) = TestSource[Int]()
        .mapAsyncPartitioned(3, 1) { n =>
          if (n == 1) started.ref ! "queued"
          0
        } { (n, _) =>
          started.ref ! n
          first.future
        }
        .toMat(TestSink[Int]())(Keep.both)
        .run()

      downstream.request(1)
      upstream.sendNext(0).sendNext(1)
      started.expectMsg(0)
      started.expectMsg("queued")
      downstream.cancel()
      upstream.expectCancellation()
      first.success(0)
      started.expectNoMessage(100.millis)
    }

    "drain a full key queue of completed futures iteratively" in {
      val size = 4096
      val first = Promise[Int]()
      val filled = TestProbe()
      val results = Source(0 until size)
        .mapAsyncPartitioned(size, 1) { n =>
          if (n == size - 1) filled.ref ! "full"
          0
        }((n, _) => if (n == 0) first.future else Future.successful(n))
        .runWith(Sink.seq)
      filled.expectMsg("full")
      first.success(0)
      results.futureValue should ===(0 until size)
    }

    "emit a burst of reverse-order completions across multiple callback turns" in {
      val size = 32
      val pending = Array.fill(size - 1)(Promise[Int]())
      val results = Source(0 until size)
        .mapAsyncPartitioned(size, 2)(identity) { (n, _) =>
          if (n < pending.length) pending(n).future
          else {
            // All earlier callbacks are registered. Complete them inside the last invocation,
            // before the stage can handle any notification. The output head comes last.
            pending.indices.reverse.foreach(i => pending(i).success(i))
            Future.successful(n)
          }
        }
        .runWith(Sink.seq)

      results.futureValue should ===(0 until size)
    }

    "pick up a new completion posted while refilling a key" in {
      val pending = Array.fill(4)(Promise[Int]())
      val results = Source(0 until 5)
        .mapAsyncPartitioned(5, 2) { n =>
          if (n == 4) pending(0).success(0) // The first two operations have started and 2 and 3 are waiting.
          0
        } { (n, _) =>
          // Each queued invocation completes the other active operation after its predecessor
          // emptied the inbox. No later upstream element is available to wake the stage.
          if (n >= 2) pending(n - 1).success(n - 1)
          if (n < pending.length) pending(n).future else Future.successful(n)
        }
        .runWith(Sink.seq)

      results.futureValue should ===(0 until 5)
    }

    "cancel upstream after one result with more completions pending" in {
      val pending = Array.fill(3)(Promise[Int]())
      val (upstream, downstream) = TestSource[Int]()
        .mapAsyncPartitioned(4, 2)(identity) { (n, _) =>
          if (n < pending.length) pending(n).future
          else {
            pending.indices.foreach(i => pending(i).success(i))
            Future.successful(n)
          }
        }
        .take(1)
        .toMat(TestSink[Int]())(Keep.both)
        .run()

      downstream.request(1)
      upstream.sendNext(0).sendNext(1).sendNext(2).sendNext(3)
      downstream.expectNext(0).expectComplete()
      upstream.expectCancellation()
    }

    "preserve a null payload and its context with either overload" in {
      val source = Source(1 to 3).asSourceWithContext(n => s"ctx$n")
      val operation: (Int, Int) => Future[String] = (n, _) => Future.successful(if (n == 2) null else n.toString)
      val expected = Seq(("1", "ctx1"), (null, "ctx2"), ("3", "ctx3"))

      source.mapAsyncPartitioned(3)(_ => 0)(operation).asSource.runWith(Sink.seq).futureValue should ===(expected)
      for ((total, limit) <- Seq((3, 1), (3, 2), (1, 1))) {
        source.mapAsyncPartitioned(total, limit)(_ => 0)(operation).asSource.runWith(Sink.seq).futureValue should ===(
          expected)
      }
    }

    "allow one key to fill the entire window without bypassing ordered demand" in {
      val started = TestProbe()
      val pending = Array.fill(5)(Promise[Int]())
      val downstream = Source(0 until 5)
        .mapAsyncPartitioned(4, 4)(_ => 0) { (n, _) =>
          started.ref ! n
          pending(n).future
        }
        .runWith(TestSink[Int]())

      downstream.request(1)
      (0 until 4).foreach(n => started.expectMsg(n))
      (1 to 3).reverse.foreach(n => pending(n).success(n))
      started.expectNoMessage(100.millis)
      pending(0).success(0)
      downstream.expectNext(0)
      started.expectMsg(4)
      pending(4).success(4)
      downstream.expectNoMessage(100.millis)
      downstream.request(4).expectNext(1, 2, 3, 4).expectComplete()
    }

    "validate limits and accept a serial window" in {
      def flow(total: Int, limit: Int) =
        Flow[Int].mapAsyncPartitioned(total, limit)(identity)((n, _) => Future.successful(n))
      for ((total, limit) <- Seq((0, 1), (-1, 1), (2, 0), (2, -1), (1, 2), (2, 3))) {
        intercept[IllegalArgumentException](flow(total, limit))
      }
      Source.single(1).via(flow(1, 1)).runWith(Sink.head).futureValue should ===(1)
    }
  }

  "A Flow with mapAsyncPartitioned" must {
    "produce future elements" in {
      implicit val ec: ExecutionContext = system.dispatcher

      val c = TestSubscriber.manualProbe[Int]()
      Source(1 to 3)
        .mapAsyncPartitioned(4)(_ % 2) { (elem, _) =>
          Future(elem)
        }
        .runWith(Sink.fromSubscriber(c))

      val sub = c.expectSubscription()
      sub.request(2)
      c.expectNext(1)
      c.expectNext(2)
      c.expectNoMessage(200.millis)
      sub.request(2)
      c.expectNext(3)
      c.expectComplete()
    }

    "produce elements in order of ingestion regardless of future completion order" in {
      val c = TestSubscriber.manualProbe[Int]()
      val promises = (0 until 50).map { _ =>
        Promise[Int]()
      }.toArray

      Source(0 until 50)
        .mapAsyncPartitioned(25)(_ % 7) { (elem, _) =>
          promises(elem).future
        }
        .to(Sink.fromSubscriber(c))
        .run()

      val sub = c.expectSubscription()
      sub.request(1000)

      // completes all the promises in random order
      @annotation.tailrec
      def iter(completed: Int, i: Int): Unit =
        if (completed != promises.size) {
          if (promises(i).isCompleted) iter(completed, (i + 1) % promises.size)
          else {
            promises(i).success(i)
            iter(completed + 1, scala.util.Random.nextInt(promises.size))
          }
        }

      iter(0, scala.util.Random.nextInt(promises.size))

      (0 until 50).foreach { i =>
        c.expectNext(i)
      }
      c.expectComplete()
    }

    "emit completed ordered elements after downstream demand resumes" in {
      verifyCompletedElementsAreEmittedAfterDemandResumes(orderedOutput = true)
    }

    "emit completed unordered elements after downstream demand resumes" in {
      verifyCompletedElementsAreEmittedAfterDemandResumes(orderedOutput = false)
    }

    "not run more futures than overall parallelism" in {
      implicit val ec: ExecutionContext = system.dispatcher

      val probe = TestProbe()
      val c = TestSubscriber.manualProbe[Int]()

      // parallelism and partitioner chosen to maximize number of futures
      //  in-flight while leaving an opportunity for the stream etc. to still run
      val maxParallelism = (Runtime.getRuntime.availableProcessors - 1).max(3).min(8)
      Source(1 to 22)
        .mapAsyncPartitioned(maxParallelism)(_ % 22) { (elem, _) =>
          Future {
            probe.ref ! elem
            elem
          }
        }
        .to(Sink.fromSubscriber(c))
        .run()

      val sub = c.expectSubscription()
      probe.expectNoMessage(100.millis)
      sub.request(1)

      // theSameElementsAs (viz. ordering insensitive) because the order in which messages are received by the probe
      //  is not deterministic, but the bunching (caused by downstream demand) should be deterministic
      probe.receiveN(maxParallelism + 1) should contain theSameElementsAs (1 to (maxParallelism + 1))
      probe.expectNoMessage(100.millis)
      sub.request(2)
      probe.receiveN(2) should contain theSameElementsAs (2 to 3).map(_ + maxParallelism)
      probe.expectNoMessage(100.millis)
      sub.request(10)
      probe.receiveN(10) should contain theSameElementsAs (4 to 13).map(_ + maxParallelism)
      probe.expectNoMessage(200.millis)
    }

    // By default, elements within the same partition are processed sequentially.
    // This test verifies that elements from different partitions CAN run concurrently
    // and that the stream buffers elements without backpressuring upstream.
    "not backpressure when partition slots are busy" in {
      val processingProbe = TestProbe()
      case class Elem(n: Int, promise: Promise[Done])
      val (sourceProbe, result) =
        TestSource[Int]()
          .viaMat(Flow[Int].mapAsyncPartitioned(10)(_ < 9) {
            case (n, _) =>
              val promise = Promise[Done]()
              processingProbe.ref ! Elem(n, promise)
              promise.future.map(_ => n)(ExecutionContext.parasitic)
          })(Keep.left)
          .toMat(Sink.seq[Int])(Keep.both)
          .run()

      // we get to send all right away (goes into buffers)
      (0 to 10).foreach(n => sourceProbe.sendNext(n))

      // only these two in flight, one per partition by default
      // partition true (n < 9)
      val elem0 = processingProbe.expectMsgType[Elem]
      elem0.n should ===(0)

      // partition false (n >= 9)
      val elem9 = processingProbe.expectMsgType[Elem]
      elem9.n should ===(9)

      processingProbe.expectNoMessage(10.millis) // both partitions busy

      // unlock partition true, should let us work through all elements in that partition
      elem0.promise.success(Done)
      (1 to 8).foreach { n =>
        val elemN = processingProbe.expectMsgType[Elem]
        elemN.n should ===(n)
        elemN.promise.success(Done)
      }

      // unlock partition false
      elem9.promise.success(Done)
      val elem10 = processingProbe.expectMsgType[Elem]
      elem10.n should ===(10)
      elem10.promise.success(Done)

      sourceProbe.sendComplete()

      // results are in order
      result.futureValue should ===((0 to 10).toVector)
    }

    "signal future already failed" in {
      implicit val ec: ExecutionContext = system.dispatcher

      val latch = TestLatch(1)
      val c = TestSubscriber.manualProbe[Int]()
      Source(1 to 5)
        .mapAsyncPartitioned(4)(_ % 3) { (elem, _) =>
          if (elem == 3) Future.failed[Int](new TE("BOOM TRES!"))
          else
            Future {
              Await.ready(latch, 10.seconds)
              elem
            }
        }
        .to(Sink.fromSubscriber(c))
        .run()

      val sub = c.expectSubscription()
      sub.request(10)
      c.expectError().getMessage shouldBe "BOOM TRES!"
      latch.countDown()
    }

    "signal future failure" in {
      implicit val ec: ExecutionContext = system.dispatcher

      val latch = TestLatch(1)
      val c = TestSubscriber.manualProbe[Int]()

      Source(1 to 5)
        .mapAsyncPartitioned(4)(_ % 3) { (elem, _) =>
          Future {
            if (elem == 3) throw new TE("BOOM TROIS!")
            else {
              Await.ready(latch, 10.seconds)
              elem
            }
          }
        }
        .to(Sink.fromSubscriber(c))
        .run()

      val sub = c.expectSubscription()
      sub.request(10)
      c.expectError().getMessage shouldBe "BOOM TROIS!"
      latch.countDown()
    }

    "signal future failure asap" in {
      val latch = TestLatch(1)
      val done =
        Source(1 to 5)
          .map { elem =>
            if (elem == 1) elem
            else {
              // Slow the upstream after the first
              Await.ready(latch, 10.seconds)
              elem
            }
          }
          .mapAsyncPartitioned(4)(_ % 3) { (elem, _) =>
            if (elem == 1) Future.failed(new TE("BOOM EIN!"))
            else Future.successful(elem)
          }
          .runWith(Sink.ignore)

      intercept[TE] {
        Await.result(done, remainingOrDefault)
      }.getMessage shouldBe "BOOM EIN!"
      latch.countDown()
    }

    "fail ASAP midstream" in {
      implicit val ec: ExecutionContext = system.dispatcher

      val promises = (0 until 6).map(_ => Promise[Int]()).toArray
      val probe =
        Source(0 until 6)
          .mapAsyncPartitioned(5)(_ % 7) { (elem, _) =>
            promises(elem).future.map(n => ('A' + n).toChar)
          }
          .runWith(TestSink())

      probe.request(100)
      val failure = new Exception("BOOM två")
      scala.util.Random.shuffle((0 until 6): Seq[Int]).foreach { n =>
        if (n == 2) promises(n).failure(failure)
        else promises(n).success(n)
      }

      // we don't know when the third promise will be failed
      probe.expectNextOrError() match {
        case Left(ex)   => ex.getMessage shouldBe failure.getMessage // fine, error can overtake elements
        case Right('A') =>
          probe.expectNextOrError() match {
            case Left(ex)   => ex.getMessage shouldBe failure.getMessage // fine, error can overtake elements
            case Right('B') =>
              probe.expectNextOrError() match {
                case Left(ex) => ex.getMessage shouldBe failure.getMessage // fine, error can overtake elements
                case Right(n) => fail(s"stage should have failed rather than emit $n")
              }

            case unexpected => fail(s"unexpected $unexpected")
          }

        case unexpected => fail(s"unexpected $unexpected")
      }
    }

    "drop failed elements midstream when resume supervision is in place" in {
      implicit val ec: ExecutionContext = system.dispatcher

      val promises = (0 until 6).map(_ => Promise[Int]()).toArray
      val elements =
        Source(0 until 6)
          .mapAsyncPartitioned(5)(_ % 7) { (elem, _) =>
            promises(elem).future.map(n => ('A' + n).toChar)
          }
          .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
          .runWith(Sink.seq)

      val failure = new Exception("BOOM TWEE!")
      scala.util.Random.shuffle((0 until 6): Seq[Int]).foreach { n =>
        if (n == 2) promises(n).failure(failure)
        else promises(n).success(n)
      }

      elements.futureValue should contain theSameElementsInOrderAs "ABDEF"
    }

    "signal error when constructing future" in {
      implicit val ec: ExecutionContext = system.dispatcher

      val latch = TestLatch(1)
      val c = TestSubscriber.manualProbe[Int]()

      // Use identity partitioner so each element has a unique partition, allowing elem 3 to start
      // concurrently with other elements (Pekko processes at most one element per partition at a time)
      Source(1 to 5)
        .mapAsyncPartitioned(4)(identity) { (elem, _) =>
          if (elem == 3) throw new TE("BOOM TRE!")
          else
            Future {
              Await.ready(latch, 10.seconds)
              elem
            }
        }
        .to(Sink.fromSubscriber(c))
        .run()

      val sub = c.expectSubscription()
      sub.request(10)
      c.expectError().getMessage shouldBe "BOOM TRE!"
      latch.countDown()
    }

    for {
      (mode, ordered) <- List("ordered" -> true, "unordered" -> false)
      directive <- List(Supervision.Stop, Supervision.Resume, Supervision.Restart)
    } {
      def supervised(
          partitioner: Int => Int,
          f: (Int, Int) => Future[Int],
          cause: Throwable,
          decisions: AtomicInteger): Flow[Int, Int, pekko.NotUsed] = {
        val flow =
          if (ordered) Flow[Int].mapAsyncPartitioned(3)(partitioner)(f)
          else Flow[Int].mapAsyncPartitionedUnordered(3)(partitioner)(f)
        flow.withAttributes(ActorAttributes.supervisionStrategy { ex =>
          (ex should be).theSameInstanceAs(cause)
          decisions.incrementAndGet()
          directive
        })
      }

      s"apply $directive to a synchronous failure starting a fresh $mode partition" in {
        val cause = TE("synchronous failure")
        val calls = new AtomicInteger
        val decisions = new AtomicInteger
        val flow = supervised(identity,
          (_, _) => {
            calls.incrementAndGet()
            throw cause
          }, cause, decisions)
        val result = Source.single(1).via(flow).runWith(Sink.seq)

        if (directive == Supervision.Stop) (result.failed.futureValue should be).theSameInstanceAs(cause)
        else result.futureValue shouldBe Seq.empty
        calls.get() shouldBe 1
        decisions.get() shouldBe 1
      }

      s"apply $directive to a synchronous failure starting a queued $mode element" in {
        val cause = TE("synchronous failure")
        val first = Promise[Int]()
        val partitioned = Promise[Done]()
        val calls = new AtomicIntegerArray(4)
        val decisions = new AtomicInteger
        val flow = supervised(
          elem => {
            if (elem == 3) partitioned.success(Done)
            0
          },
          (elem, _) => {
            calls.incrementAndGet(elem)
            if (elem == 1) first.future
            else if (elem == 2) throw cause
            else Future.successful(elem)
          },
          cause,
          decisions)
        val result = Source(1 to 3).via(flow).runWith(Sink.seq)

        // All elements use the same partition; the last two must be waiting on the first Future.
        partitioned.future.futureValue shouldBe Done
        first.success(1)

        if (directive == Supervision.Stop) {
          (result.failed.futureValue should be).theSameInstanceAs(cause)
          calls.get(3) shouldBe 0
        } else {
          result.futureValue shouldBe Seq(1, 3)
          calls.get(3) shouldBe 1
        }
        calls.get(1) shouldBe 1
        calls.get(2) shouldBe 1
        decisions.get() shouldBe 1
      }
    }

    for (ordered <- List(true, false)) {
      val mode = if (ordered) "ordered" else "unordered"
      s"not start a synchronously failed $mode element again when another partition completes" in {
        val first = Promise[Int]()
        val threw = Promise[Done]()
        val attempts = new AtomicInteger
        val f: (Int, Int) => Future[Int] = (elem, _) => {
          if (elem == 1) first.future
          else if (elem == 2 && attempts.incrementAndGet() == 1) {
            threw.success(Done)
            throw TE("synchronous failure")
          } else Future.successful(elem)
        }
        val source = Source(1 to 3)
        val flow =
          if (ordered) source.mapAsyncPartitioned(3)(identity)(f)
          else source.mapAsyncPartitionedUnordered(3)(identity)(f)
        val result = flow.withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
          .runWith(Sink.seq)

        threw.future.futureValue shouldBe Done
        first.success(1)
        val emitted = result.futureValue
        if (ordered) emitted shouldBe Seq(1, 3)
        else emitted should contain theSameElementsAs Seq(1, 3)
        attempts.get() shouldBe 1
      }
    }

    "drain a run of queued synchronous failures without consuming output demand" in {
      val first = Promise[Int]()
      val last = 1024
      val partitioned = Promise[Done]()
      val cause = TE("synchronous failure")
      val result = Source(0 to last)
        .mapAsyncPartitioned(last + 1) { elem =>
          if (elem == last) partitioned.success(Done)
          0
        } { (elem, _) =>
          if (elem == 0) first.future
          else if (elem == last) Future.successful(last)
          else throw cause
        }
        .withAttributes(
          ActorAttributes.supervisionStrategy(Supervision.resumingDecider) and
          Attributes.logLevels(onFailure = Attributes.LogLevels.Off))
        .runWith(Sink.seq)

      partitioned.future.futureValue shouldBe Done
      first.failure(cause)
      result.futureValue shouldBe Seq(last)
    }

    "resume after failed future if resume supervision is in place" in {
      implicit val ec: ExecutionContext = system.dispatcher

      val elements =
        Source(1 to 5)
          .mapAsyncPartitioned(4)(_ % 2) { (elem, _) =>
            Future {
              if (elem == 3) throw new TE("BOOM TRZY!")
              else elem
            }
          }
          .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
          .runWith(Sink.seq)

      elements.futureValue should contain theSameElementsInOrderAs Seq(1, 2, 4, 5)
    }

    "resume after already failed future if resume supervision is in place" in {
      val expected =
        Source(1 to 5)
          .mapAsyncPartitioned(4)(_ % 2) { (elem, _) =>
            if (elem == 3) Future.failed(new TE("BOOM TRI!"))
            else Future.successful(elem)
          }
          .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
          .runWith(Sink.seq)

      expected.futureValue should contain theSameElementsInOrderAs Seq(1, 2, 4, 5)
    }

    "resume after multiple failures if resume supervision is in place" in {
      implicit val ec: ExecutionContext = system.dispatcher

      val expected =
        Source(1 to 10)
          .mapAsyncPartitioned(4)(_ % 3) { (elem, _) =>
            Future {
              if (elem % 4 < 3) throw new TE("BOOM!")
              else elem
            }
          }
          .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
          .runWith(Sink.seq)

      expected.futureValue should contain theSameElementsInOrderAs (1 to 10).filter(_ % 4 == 3)
    }

    "resume (unordered) after multiple failures if resume supervision is in place" in {
      implicit val ec: ExecutionContext = system.dispatcher

      // Mirrors the ordered case: the final elements (8, 9, 10) all fail under the resuming
      // decider, so the stage must still complete once the buffer drains after upstream finish.
      // Guards the unordered completion path against the regression fixed for the ordered path.
      val expected =
        Source(1 to 10)
          .mapAsyncPartitionedUnordered(4)(_ % 3) { (elem, _) =>
            Future {
              if (elem % 4 < 3) throw new TE("BOOM!")
              else elem
            }
          }
          .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
          .runWith(Sink.seq)

      expected.futureValue should contain theSameElementsAs (1 to 10).filter(_ % 4 == 3)
    }

    "ignore null-completed futures" in {
      val shouldBeNull = {
        val n = scala.util.Random.nextInt(10) + 1
        // +1 shifts the range from 0..9 to 1..10, matching the element values in Source(1 to 10)
        // so the null path is always exercised for at least one element.
        (1 to n).foldLeft(Set.empty[Int]) { (set, _) =>
          set + (scala.util.Random.nextInt(10) + 1)
        }
      }

      val f: (Int, Int) => Future[String] = { (elem, _) =>
        if (shouldBeNull(elem)) Future.successful(null)
        else Future.successful(elem.toString)
      }

      val result =
        Source(1 to 10).mapAsyncPartitioned(5)(_ % 2)(f).runWith(Sink.seq)

      result.futureValue should contain theSameElementsInOrderAs (1 to 10).filterNot(shouldBeNull).map(_.toString)
    }

    "handle cancel properly" in {
      val pub = TestPublisher.manualProbe[Int]()
      val sub = TestSubscriber.manualProbe[Int]()

      Source
        .fromPublisher(pub)
        .mapAsyncPartitioned(4)(_ % 2) { (elem, _) =>
          Future.successful(elem)
        }
        .runWith(Sink.fromSubscriber(sub))

      val upstream = pub.expectSubscription()
      upstream.expectRequest()

      sub.expectSubscription().cancel()

      upstream.expectCancellation()
    }

    val maxParallelism = Runtime.getRuntime.availableProcessors.max(8)
    // With one operation per key, use enough partitions to fill the parallelism window.
    val numPartitions = maxParallelism + 1

    s"not run more futures than allowed (maxParallelism: $maxParallelism)" in {
      val partitioner: Int => Int = _ % numPartitions

      val globalCounter = new AtomicInteger
      val partitionCounters = (0 until numPartitions).map(_ -> new AtomicInteger).toMap: Map[Int, AtomicInteger]
      val queue = new LinkedBlockingQueue[(Int, Promise[Int], Long)]

      val timer = new Thread {
        val maxDelay = 100000 // nanos

        def delay(): Int =
          scala.util.Random.nextInt(maxDelay) + 1

        var count = 0

        @annotation.tailrec
        final override def run(): Unit = {
          val cont =
            try {
              val (partition, promise, enqueued) = queue.take()
              val wakeup = enqueued + delay()
              @annotation.tailrec
              def waitUntilWakeup(): Unit = {
                val remaining = wakeup - System.nanoTime()
                if (remaining > 0) {
                  LockSupport.parkNanos(remaining)
                  waitUntilWakeup()
                }
              }
              waitUntilWakeup()
              globalCounter.decrementAndGet()
              partitionCounters(partition).decrementAndGet()
              promise.success(count)
              count += 1
              true
            } catch {
              case _: InterruptedException => false
            }

          if (cont) run()
        }
      }
      timer.start()

      def deferred(partition: Int): Future[Int] =
        if (globalCounter.incrementAndGet() > maxParallelism) {
          Future.failed(new AssertionError("global parallelism exceeded"))
        } else if (partitionCounters(partition).incrementAndGet() > 1) {
          // The single-limit overload starts at most one future per partition at a time.
          Future.failed(new AssertionError(s"partition parallelism for partition $partition exceeded"))
        } else {
          val p = Promise[Int]()
          queue.offer((partition, p, System.nanoTime()))
          p.future
        }

      try {
        @volatile var lastElem = 0
        val successes =
          Source(1 to 10000)
            .mapAsyncPartitioned(maxParallelism)(partitioner) { (_, partition) =>
              deferred(partition)
            }
            .filter { elem =>
              if (elem == lastElem + 1) {
                lastElem = elem
                true
              } else false
            }
            .runFold(0) { (c, e) =>
              c + e
            }

        successes.futureValue shouldBe (5000 * 9999) // sum of 1 to 9999
      } finally {
        timer.interrupt()
      }
    }

    val thisWillNotStand = TE("this will not stand")

    def deciderTest(f: (Boolean, Boolean) => Future[Boolean]): Assertion = {
      val failCount = new AtomicInteger
      val result =
        Source(List(true, false))
          .mapAsyncPartitioned(2)(identity)(f)
          .addAttributes(ActorAttributes.supervisionStrategy {
            case x if x == thisWillNotStand =>
              failCount.incrementAndGet()
              Supervision.resume

            case _ => Supervision.stop
          })
          .runWith(Sink.seq)

      result.futureValue should contain only false
      failCount.get() shouldBe 1
    }

    "not invoke the decider twice for the same failed future" in {
      implicit val ec: ExecutionContext = system.dispatcher

      deciderTest { (elem, _) =>
        Future {
          if (elem) throw thisWillNotStand
          else elem
        }
      }
    }

    "not invoke the decider twice for the same pre-failed future" in {
      deciderTest { (elem, _) =>
        if (elem) Future.failed(thisWillNotStand)
        else Future.successful(elem)
      }
    }

    "log error when future fails with resume supervision (ordered)" in {
      EventFilter.error(
        start = "Supervision strategy resumed after exception in MapAsyncPartitioned",
        occurrences = 1).intercept {
        val result = Source(1 to 5)
          .mapAsyncPartitioned(4)(_ % 2) { (n, _) =>
            if (n == 3) Future.failed(TE("err3"))
            else Future.successful(n)
          }
          .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
          .runWith(Sink.seq)

        result.futureValue should ===(Seq(1, 2, 4, 5))
      }
    }

    "log error when future fails with resume supervision (unordered)" in {
      EventFilter.error(
        start = "Supervision strategy resumed after exception in MapAsyncPartitioned",
        occurrences = 1).intercept {
        val result = Source(1 to 5)
          .mapAsyncPartitionedUnordered(4)(_ % 2) { (n, _) =>
            if (n == 3) Future.failed(TE("err3"))
            else Future.successful(n)
          }
          .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
          .runWith(Sink.seq)

        result.futureValue.toSet should ===(Set(1, 2, 4, 5))
      }
    }

    "not log when log level is Off and resume supervision is used" in {
      EventFilter.error(
        start = "Supervision strategy resumed after exception in MapAsyncPartitioned",
        occurrences = 0).intercept {
        val result = Source(1 to 5)
          .mapAsyncPartitioned(4)(_ % 2) { (n, _) =>
            if (n == 3) Future.failed(TE("err3"))
            else Future.successful(n)
          }
          .withAttributes(
            ActorAttributes.supervisionStrategy(Supervision.resumingDecider) and
            Attributes.logLevels(
              onElement = Attributes.LogLevels.Off,
              onFinish = Attributes.LogLevels.Off,
              onFailure = Attributes.LogLevels.Off))
          .runWith(Sink.seq)

        result.futureValue should ===(Seq(1, 2, 4, 5))
      }
    }
  }
}
