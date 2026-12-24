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

import java.util.Collections
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicInteger

import scala.annotation.switch
import scala.concurrent._
import scala.concurrent.duration._
import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.NotUsed
import pekko.pattern.FutureTimeoutSupport
import pekko.stream._
import pekko.stream.stage.GraphStage
import pekko.stream.stage.GraphStageLogic
import pekko.stream.stage.OutHandler
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.Utils.TE
import pekko.stream.testkit.scaladsl.TestSink
import pekko.testkit.TestLatch

import org.scalatest.exceptions.TestFailedException

class FlowFlattenMergeSpec extends StreamSpec with FutureTimeoutSupport {
  import system.dispatcher

  class BoomException extends RuntimeException("BOOM~~") with NoStackTrace

  def src10(i: Int) = Source(i until (i + 10))
  def blocked = Source.future(Promise[Int]().future)

  val toSeq = Flow[Int].grouped(1000).toMat(Sink.head)(Keep.right)
  val toSet = toSeq.mapMaterializedValue(_.map(_.toSet))

  "A FattenMerge" must {

    "work in the nominal case" in {
      Source(List(src10(0), src10(10), src10(20), src10(30)))
        .flatMapMerge(4, identity)
        .runWith(toSet)
        .futureValue should ===((0 until 40).toSet)
    }

    "work in the nominal case with flattenMerge" in {
      Source(List(src10(0), src10(10), src10(20), src10(30)))
        .flattenMerge(4)
        .runWith(toSet)
        .futureValue should ===((0 until 40).toSet)
    }

    "not be held back by one slow stream" in {
      Source(List(src10(0), src10(10), blocked, src10(20), src10(30)))
        .flatMapMerge(3, identity)
        .take(40)
        .runWith(toSet)
        .futureValue should ===((0 until 40).toSet)
    }

    "respect breadth" in {
      val seq = Source(List(src10(0), src10(10), src10(20), blocked, blocked, src10(30)))
        .flatMapMerge(3, identity)
        .take(40)
        .runWith(toSeq)
        .futureValue

      seq.take(30).toSet should ===((0 until 30).toSet)
      seq.drop(30).toSet should ===((30 until 40).toSet)
    }

    "propagate early failure from main stream" in {
      val ex = new Exception("buh")
      intercept[TestFailedException] {
        Source.failed(ex).flatMapMerge(1, (i: Int) => Source.single(i)).runWith(Sink.head).futureValue
      }.cause.get should ===(ex)
    }

    "propagate late failure from main stream" in {
      val ex = new Exception("buh")
      intercept[TestFailedException] {
        (Source(List(blocked, blocked)) ++ Source.failed(ex)).flatMapMerge(10, identity).runWith(Sink.head).futureValue
      }.cause.get should ===(ex)
    }

    "propagate failure from map function" in {
      val ex = new Exception("buh")
      intercept[TestFailedException] {
        Source(1 to 3).flatMapMerge(10, i => if (i == 3) throw ex else blocked).runWith(Sink.head).futureValue
      }.cause.get should ===(ex)
    }

    "bubble up substream exceptions" in {
      val ex = new Exception("buh")
      intercept[TestFailedException] {
        Source(List(blocked, blocked, Source.failed(ex))).flatMapMerge(10, identity).runWith(Sink.head).futureValue
      }.cause.get should ===(ex)
    }

    "bubble up substream materialization exception" in {
      val matFail = TE("fail!")
      object FailingInnerMat extends GraphStage[SourceShape[String]] {
        val out = Outlet[String]("out")
        val shape = SourceShape(out)
        override def createLogic(inheritedAttributes: Attributes): GraphStageLogic = new GraphStageLogic(shape) {
          if ("confuse IntellIJ dead code checker".length > 2) {
            throw matFail
          }
        }
      }

      val result = Source.single(()).flatMapMerge(4, _ => Source.fromGraph(FailingInnerMat)).runWith(Sink.ignore)

      result.failed.futureValue should ===(matFail)

    }

    "cancel substreams when failing from main stream" in {
      val p1, p2 = TestPublisher.probe[Int]()
      val ex = new Exception("buh")
      val p = Promise[Source[Int, NotUsed]]()
      (Source(List(Source.fromPublisher(p1), Source.fromPublisher(p2))) ++ Source.future(p.future))
        .flatMapMerge(5, identity)
        .runWith(Sink.head)
      p1.expectRequest()
      p2.expectRequest()
      p.failure(ex)
      p1.expectCancellation()
      p2.expectCancellation()
    }

    "cancel substreams when failing from substream" in {
      val p1, p2 = TestPublisher.probe[Int]()
      val ex = new Exception("buh")
      val p = Promise[Int]()
      Source(List(Source.fromPublisher(p1), Source.fromPublisher(p2), Source.future(p.future)))
        .flatMapMerge(5, identity)
        .runWith(Sink.head)
      p1.expectRequest()
      p2.expectRequest()
      p.failure(ex)
      p1.expectCancellation()
      p2.expectCancellation()
    }

    "cancel substreams when failing map function" in {
      val p = TestPublisher.probe[Int]()
      val ex = new Exception("buh")
      val latch = TestLatch()
      Source(1 to 3)
        .flatMapMerge(10,
          {
            case 1 => Source.fromPublisher(p)
            case 2 =>
              Await.ready(latch, 3.seconds)
              throw ex
          })
        .toMat(Sink.head)(Keep.right)
        .withAttributes(ActorAttributes.syncProcessingLimit(1) and Attributes.inputBuffer(1, 1))
        .run()
      p.expectRequest()
      latch.countDown()
      p.expectCancellation()
    }

    "cancel substreams when being cancelled" in {
      val p1, p2 = TestPublisher.probe[Int]()
      val sink = Source(List(Source.fromPublisher(p1), Source.fromPublisher(p2)))
        .flatMapMerge(5, identity)
        .runWith(TestSink())
      sink.request(1)
      p1.expectRequest()
      p2.expectRequest()
      sink.cancel()
      p1.expectCancellation()
      p2.expectCancellation()
    }

    "work with many concurrently queued events" in {
      val p = Source((0 until 100).map(i => src10(10 * i))).flatMapMerge(Int.MaxValue, identity).runWith(TestSink())
      p.within(1.second) {
        p.ensureSubscription()
        p.expectNoMessage(remainingOrDefault)
      }
      val elems = p.within(1.second)((1 to 1000).map(_ => p.requestNext()).toSet)
      p.expectComplete()
      elems should ===((0 until 1000).toSet)
    }

    val attributesSource = Source.fromGraph(new GraphStage[SourceShape[Attributes]] {
      val out = Outlet[Attributes]("AttributesSource.out")
      override val shape: SourceShape[Attributes] = SourceShape(out)
      override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
        new GraphStageLogic(shape) with OutHandler {
          override def onPull(): Unit = {
            push(out, inheritedAttributes)
            completeStage()
          }
          setHandler(out, this)
        }
    })

    "propagate attributes to inner streams" in {
      val f = Source
        .single(attributesSource.addAttributes(Attributes.name("inner")))
        .flatMapMerge(1, identity)
        .addAttributes(Attributes.name("outer"))
        .runWith(Sink.head)

      val attributes = Await.result(f, 3.seconds).attributeList
      attributes should contain(Attributes.Name("inner"))
      attributes should contain(Attributes.Name("outer"))
      attributes.indexOf(Attributes.Name("inner")) < attributes.indexOf(Attributes.Name("outer")) should be(true)
    }

    "work with optimized Source.single" in {
      Source(0 to 3).flatMapConcat(Source.single).runWith(toSeq).futureValue should ===(0 to 3)
    }

    "work with optimized Source.single when slow demand" in {
      val probe = Source(0 to 4).flatMapConcat(Source.single).runWith(TestSink())

      probe.request(3)
      probe.expectNext(0)
      probe.expectNext(1)
      probe.expectNext(2)
      probe.expectNoMessage(100.millis)

      probe.request(10)
      probe.expectNext(3)
      probe.expectNext(4)
      probe.expectComplete()
    }

    "work with mix of Source.single and other sources when slow demand" in {
      val sources: Source[Source[Int, NotUsed], NotUsed] = Source(
        List(
          Source.single(0),
          Source.single(1),
          Source(2 to 4),
          Source.single(5),
          Source(6 to 6),
          Source.single(7),
          Source(8 to 10),
          Source.single(11)))

      val probe =
        sources.flatten.runWith(TestSink())

      probe.request(3)
      probe.expectNext(0)
      probe.expectNext(1)
      probe.expectNext(2)
      probe.expectNoMessage(100.millis)

      probe.request(1)
      probe.expectNext(3)
      probe.expectNoMessage(100.millis)

      probe.request(1)
      probe.expectNext(4)
      probe.expectNoMessage(100.millis)

      probe.request(3)
      probe.expectNext(5)
      probe.expectNext(6)
      probe.expectNext(7)
      probe.expectNoMessage(100.millis)

      probe.request(10)
      probe.expectNext(8)
      probe.expectNext(9)
      probe.expectNext(10)
      probe.expectNext(11)
      probe.expectComplete()
    }

    val checkBreadths = List(1, 2, 4, 8, 16, 32, 64, 128)

    for (b <- checkBreadths) {
      s"work with value presented sources with breadth: $b" in {
        Source(
          List(
            Source.empty[Int],
            Source.single(1),
            Source.empty[Int],
            Source(List(2, 3, 4)),
            Source.future(Future.successful(5)),
            Source.lazyFuture(() => Future.successful(6)),
            Source.future(after(1.millis)(Future.successful(7)))))
          .flatMapMerge(b, identity)
          .runWith(toSet)
          .futureValue should ===((1 to 7).toSet)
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

    for (b <- checkBreadths) {
      s"work with generated value presented sources with breadth: $b " in {
        val (sum, sources @ _) = generateRandomValuePresentedSources(10000)
        Source(sources)
          .flatMapMerge(b, identity(_))
          .runWith(Sink.seq)
          .map(_.sum)(scala.concurrent.ExecutionContext.parasitic)
          .futureValue shouldBe sum
      }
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
        .flatMapMerge(ThreadLocalRandom.current().nextInt(1, 129), identity)
        .onErrorComplete[BoomException]()
        .runWith(toSet)
        .futureValue.subsetOf((1 to 5).toSet) should ===(true)
    }

    "treat Success(null) future inner sources as completion-without-element" in {
      // Mirrors GraphStages.FutureSource semantics: Success(null) completes the inner
      // source without emitting. The optimized fast path must match this.
      val toIntegerSet = Flow[Integer].grouped(1000).toMat(Sink.head)(Keep.right).mapMaterializedValue(_.map(_.toSet))
      Source(
        List[Source[Integer, NotUsed]](
          Source.future(Future.successful[Integer](null)),
          Source.single[Integer](1),
          Source.future(after(1.millis)(Future.successful[Integer](null))),
          Source.lazyFuture(() => Future.successful[Integer](null)),
          Source.single[Integer](2)))
        .flatMapMerge(ThreadLocalRandom.current().nextInt(1, 129), identity)
        .runWith(toIntegerSet)
        .futureValue should ===(Set[Integer](1, 2))
    }

    val breadth = ThreadLocalRandom.current().nextInt(4, 65)
    s"avoid pre-materialization for value-presented sources, breadth = $breadth" in {
      val materializationCounter = new AtomicInteger(0)
      val n = breadth * 3
      val probe = Source(1 to n)
        .flatMapMerge(
          breadth,
          value =>
            Source.lazySingle(() => {
              materializationCounter.incrementAndGet()
              value
            }))
        .runWith(TestSink())

      probe.request(n.toLong)
      probe.expectNextN(n.toLong).toSet should ===((1 to n).toSet)
      probe.expectComplete()
      // Source.lazySingle is not a value-presented source, so each is materialized.
      materializationCounter.get() shouldBe n
    }

    s"only materialize non-value-presented inner sources, breadth = $breadth" in {
      val materializationCounter = new AtomicInteger(0)
      val n = breadth * 3
      // Mix value-presented (Source.single, fast path) with non-value-presented
      // (lazySingle.buffer, slow path). The counter sits inside the lazySingle
      // factory and only fires when the inner source is materialized as a substream.
      val probe = Source(1 to (n * 2))
        .flatMapMerge(
          breadth,
          value =>
            if (value % 2 == 0) Source.single(value)
            else
              Source
                .lazySingle(() => {
                  materializationCounter.incrementAndGet()
                  value
                })
                .buffer(1, overflowStrategy = OverflowStrategy.backpressure))
        .runWith(TestSink())

      probe.request(n.toLong * 2)
      probe.expectNextN(n.toLong * 2).toSet should ===((1 to (n * 2)).toSet)
      probe.expectComplete()
      // Only odd values (non-VP) take the substream materialization path.
      materializationCounter.get() shouldBe n
    }

    "close JavaStream-backed inner sources on exhaustion" in {
      val closeCount = new AtomicInteger(0)
      val streams = (1 to 4).toList
      Source(streams)
        .flatMapMerge(
          4,
          (n: Int) =>
            Source.fromJavaStream(() =>
              java.util.stream.Stream.of((1 to n).map(Integer.valueOf): _*).onClose(() =>
                closeCount.incrementAndGet())))
        .runWith(Sink.ignore)
        .futureValue
      closeCount.get() shouldBe streams.size
    }

    "close JavaStream-backed inner sources on downstream cancel" in {
      val closeCount = new AtomicInteger(0)
      // Endless inner streams; when downstream cancels, the inflight wrappers
      // queued in FlattenMerge must close their underlying Java streams.
      val probe = Source
        .repeat(())
        .flatMapMerge(
          4,
          _ =>
            Source.fromJavaStream(() =>
              java.util.stream.Stream
                .generate[Integer](() => 1)
                .onClose(() => closeCount.incrementAndGet())))
        .runWith(TestSink())

      probe.request(8)
      probe.expectNextN(8)
      probe.cancel()
      awaitAssert {
        closeCount.get() should be >= 1
      }
    }

    "honor supervision strategy on inner IteratorSource and IterableSource" in {
      def flakyOnceIterator(value: Int): Iterator[Int] = new Iterator[Int] {
        private var thrown = false
        private var emitted = false
        override def hasNext: Boolean = {
          if (!thrown) {
            thrown = true
            throw new BoomException
          }
          !emitted
        }
        override def next(): Int = {
          emitted = true
          value
        }
      }

      val innerIterator = Source
        .fromIterator(() => flakyOnceIterator(42))
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
      Source.single(innerIterator).flatMapConcat(identity).runWith(Sink.seq).futureValue should ===(Seq(42))
      Source.single(innerIterator).flatMapMerge(2, identity).runWith(Sink.seq).futureValue should ===(Seq(42))

      val innerIterable = Source(new scala.collection.immutable.Iterable[Int] {
        override def iterator: Iterator[Int] = flakyOnceIterator(99)
      }).withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
      Source.single(innerIterable).flatMapConcat(identity).runWith(Sink.seq).futureValue should ===(Seq(99))

      val attempts = new AtomicInteger(0)
      val restartingIterator = Source
        .fromIterator(() =>
          if (attempts.incrementAndGet() == 1) Iterator(1, 2).map(v => if (v == 2) throw new BoomException else v)
          else Iterator(3, 4))
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.restartingDecider))
      Source.single(restartingIterator).flatMapConcat(identity).runWith(Sink.seq).futureValue should ===(Seq(1, 3, 4))

      // Outer enclosing supervision strategy must also apply to inner iterator sources
      Source
        .single(Source.fromIterator(() => flakyOnceIterator(7)))
        .flatMapConcat(identity)
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .runWith(Sink.seq)
        .futureValue should ===(Seq(7))

      // LinearTraversalBuilder wrapping a pending AtomicTraversalBuilder (ModuleGraph from GraphStage.withAttributes)
      val wrappedAtomicStage = Source.fromGraph(
        new pekko.stream.impl.fusing.IteratorSource(
          () => flakyOnceIterator(55),
          pekko.stream.impl.Stages.DefaultAttributes.iterableSource)
          .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider)))
      Source.single(wrappedAtomicStage).flatMapConcat(identity).runWith(Sink.seq).futureValue should ===(Seq(55))

      // Inner stoppingDecider must override outer enclosing resumingDecider
      val innerStopping = Source
        .fromIterator(() => flakyOnceIterator(1))
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.stoppingDecider))
      Source
        .single(innerStopping)
        .flatMapConcat(identity)
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .runWith(Sink.seq)
        .failed
        .futureValue shouldBe a[BoomException]
    }

    "emit the elements before a failure when a custom decider stops an iterator source" in {
      val logged = new AtomicInteger(0)
      val logAndStop: Supervision.Decider = _ => {
        logged.incrementAndGet()
        Supervision.Stop
      }
      val failing = Source
        .fromIterator(() => Iterator(1, 2, 3, 4).map(v => if (v == 4) throw new BoomException else v))
        .withAttributes(ActorAttributes.supervisionStrategy(logAndStop))
      val probe = Source.single(failing).flatMapMerge(2, identity).runWith(TestSink[Int]())
      (1 to 3).foreach(probe.requestNext(_))
      probe.request(1).expectError() shouldBe a[BoomException]
      logged.get() should ===(1)
    }

    "continue with the next source when supervision skips the last elements of an iterator" in {
      def failing(elems: Int*) = Source
        .fromIterator(() => elems.iterator.map(v => if (v < 0) throw new BoomException else v))
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
      Source(List(failing(1, -1), failing(-1), failing(-1, 2), failing(3)))
        .flatMapMerge(2, identity)
        .runWith(Sink.seq)
        .futureValue
        .sorted should ===(Seq(1, 2, 3))
    }

  }
}
