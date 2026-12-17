/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2014-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.scaladsl

import org.apache.pekko
import pekko.Done
import pekko.stream.testkit.Utils.TE
import pekko.testkit.DefaultTimeout

import org.scalatest.time.{ Millis, Span }

import scala.annotation.nowarn
import scala.concurrent.{ Await, Future }
//#imports
import pekko.stream._

//#imports
import pekko.NotUsed
import pekko.stream.testkit._
import pekko.stream.testkit.scaladsl.TestSink
import pekko.testkit.EventFilter
import pekko.util.ByteString

import scala.concurrent.duration._

@nowarn // tests assigning to typed val
class SourceSpec extends StreamSpec with DefaultTimeout {

  implicit val config: PatienceConfig = PatienceConfig(timeout = Span(timeout.duration.toMillis, Millis))

  "Java Source.viaMat" must {
    import pekko.stream.javadsl.{ Flow => JFlow, Keep => JKeep, Source => JSource }

    "keep the flow's outlet when the materialized values are discarded" in {
      val identity = JFlow.create[Int]()
      val composed = JSource.single(17).viaMat(identity, JKeep.none[NotUsed, NotUsed])
      assert(composed.shape.out eq identity.shape.out)
    }

    "preserve upstream attributes under new attributes on the composed source" in {
      val source = JSource.fromMaterializer[Attributes, NotUsed]((_, inherited) =>
        JSource.single(inherited)).named("inner")
      val identity = JFlow.create[Attributes]()
      val composed = source.viaMat(identity, JKeep.none[java.util.concurrent.CompletionStage[NotUsed], NotUsed])
      val inherited = composed.withAttributes(Attributes.name("outer")).asScala.runWith(Sink.head).futureValue
      inherited.contains(Attributes.Name("inner")) shouldBe true
      inherited.contains(Attributes.Name("outer")) shouldBe true
    }

    "skip only the materialized-value combiner for a bare identity flow and Keep.none" in {
      import pekko.stream.impl.{ Compose, Concat, MaterializeAtomic, Traversal }

      def steps(t: Traversal): List[Traversal] = t match {
        case Concat(first, next) => steps(first) ::: steps(next)
        case other               => List(other)
      }

      val sourceMats = new java.util.concurrent.atomic.AtomicInteger
      val flowMats = new java.util.concurrent.atomic.AtomicInteger
      val source = JSource.single(17).mapMaterializedValue { _ =>
        val _ = sourceMats.incrementAndGet()
        "source materialized value"
      }
      val identity = JFlow.create[Int]()
      val discard = JKeep.none[String, NotUsed]
      val bare = source.viaMat(identity, discard)
      val named = source.viaMat(identity.named("keep-this-flow"), discard)
      val withMat = identity.mapMaterializedValue { _ =>
        val _ = flowMats.incrementAndGet()
        "flow materialized value"
      }
      val effectful = source.viaMat(withMat, JKeep.none[String, String])

      // Keep the physical identity stage, but no general Compose step for its NotUsed result.
      val traversal = steps(bare.asScala.to(Sink.head).traversalBuilder.traversal)
      traversal.count(_.isInstanceOf[MaterializeAtomic]) shouldBe 3
      traversal.exists(_.isInstanceOf[Compose]) shouldBe false
      List(bare, named, effectful).foreach { graph =>
        val (mat, result) = graph.asScala.toMat(Sink.head)(Keep.both).run()
        mat shouldBe NotUsed
        result.futureValue shouldBe 17
      }
      sourceMats.get shouldBe 3
      flowMats.get shouldBe 1
    }
  }

  "Single Source" must {

    "produce exactly one element" in {
      implicit val ec = system.dispatcher
      // #source-single
      val s: Future[Seq[Int]] = Source.single(1).runWith(Sink.seq)
      s.foreach(list => println(s"Collected elements: $list")) // prints: Collected elements: List(1)

      // #source-single

      s.futureValue should ===(Seq(1))

    }

    "produce element" in {
      val p = Source.single(1).runWith(Sink.asPublisher(false))
      val c = TestSubscriber.manualProbe[Int]()
      p.subscribe(c)
      val sub = c.expectSubscription()
      sub.request(1)
      c.expectNext(1)
      c.expectComplete()
    }

    "product elements with Array" in {
      val p = Source(Array(1, 2, 3)).runWith(Sink.asPublisher(false))
      val c = TestSubscriber.manualProbe[Int]()
      p.subscribe(c)
      val sub = c.expectSubscription()
      sub.request(3)
      c.expectNext(1)
      c.expectNext(2)
      c.expectNext(3)
      c.expectComplete()
    }

    "reject later subscriber" in {
      val p = Source.single(1).runWith(Sink.asPublisher(false))
      val c1 = TestSubscriber.manualProbe[Int]()
      val c2 = TestSubscriber.manualProbe[Int]()
      p.subscribe(c1)

      val sub1 = c1.expectSubscription()
      sub1.request(1)
      c1.expectNext(1)
      c1.expectComplete()

      p.subscribe(c2)
      c2.expectSubscriptionAndError()
    }
  }

  "Empty Source" must {
    "complete immediately" in {
      val p = Source.empty.runWith(Sink.asPublisher(false))
      val c = TestSubscriber.manualProbe[Int]()
      p.subscribe(c)
      c.expectSubscriptionAndComplete()

      // reject additional subscriber
      val c2 = TestSubscriber.manualProbe[Int]()
      p.subscribe(c2)
      c2.expectSubscriptionAndError()
    }
  }

  "Composite Source" must {
    "merge from many inputs" in {
      val probes = Seq.fill(5)(TestPublisher.manualProbe[Int]())
      val source = Source.asSubscriber[Int]
      val out = TestSubscriber.manualProbe[Int]()

      val s = Source
        .fromGraph(GraphDSL.createGraph(source, source, source, source, source)(Seq(_, _, _, _, _)) {
          implicit b => (i0, i1, i2, i3, i4) =>
            import GraphDSL.Implicits._
            val m = b.add(Merge[Int](5))
            i0.out ~> m.in(0)
            i1.out ~> m.in(1)
            i2.out ~> m.in(2)
            i3.out ~> m.in(3)
            i4.out ~> m.in(4)
            SourceShape(m.out)
        })
        .to(Sink.fromSubscriber(out))
        .run()

      for (i <- 0 to 4) probes(i).subscribe(s(i))
      val sub = out.expectSubscription()
      sub.request(10)

      for (i <- 0 to 4) {
        val s = probes(i).expectSubscription()
        s.expectRequest()
        s.sendNext(i)
        s.sendComplete()
      }

      val gotten = for (_ <- 0 to 4) yield out.expectNext()
      gotten.toSet should ===(Set(0, 1, 2, 3, 4))
      out.expectComplete()
    }

    "combine from many inputs with simplified API" in {
      val probes = Seq.fill(3)(TestPublisher.manualProbe[Int]())
      val source = for (i <- 0 to 2) yield Source.fromPublisher(probes(i))
      val out = TestSubscriber.manualProbe[Int]()

      Source.combine(source(0), source(1), source(2))(Merge(_)).to(Sink.fromSubscriber(out)).run()
      val sub = out.expectSubscription()
      sub.request(3)

      for (i <- 0 to 2) {
        val s = probes(i).expectSubscription()
        s.expectRequest()
        s.sendNext(i)
        s.sendComplete()
      }

      val gotten = for (_ <- 0 to 2) yield out.expectNext()
      gotten.toSet should ===(Set(0, 1, 2))
      out.expectComplete()
    }

    "combine many sources into one" in {
      val sources = Vector.tabulate(5)(_ => Source.maybe[Int])
      val (promises, sub) = Source.combine(sources)(Concat(_)).toMat(TestSink[Int]())(Keep.both).run()
      for ((promise, idx) <- promises.zipWithIndex)
        promise.success(Some(idx))
      sub.request(5).expectNextN(0 to 4).expectComplete()
    }

    // Regression tests for https://github.com/apache/pekko/issues/2723
    // Source.combine with a single source must apply type-transforming fan-in strategies
    // (like MergeLatest) correctly, rather than bypassing them with an unsafe cast.
    // The TypePreservingFanIn trait marks strategies where T == U, enabling safe bypass.
    // Strategies without this trait (MergeLatest, ZipWithN) are always routed through
    // the fan-in graph even for a single source.

    "combine single source with MergeLatest should emit wrapped elements" in {
      Source
        .combine(Seq(Source.single(1)))(MergeLatest(_))
        .runWith(Sink.seq)
        .futureValue should ===(Seq(List(1)))
    }

    "combine single source with MergeLatest should emit all wrapped elements" in {
      Source
        .combine(Seq(Source(List(1, 2, 3))))(MergeLatest(_))
        .runWith(Sink.seq)
        .futureValue should ===(Seq(List(1), List(2), List(3)))
    }

    "combine single source with ZipWithN should apply zipper function" in {
      Source
        .combine(Seq(Source(List(1, 2, 3))))(n => ZipWithN[Int, Int](_.sum)(n))
        .runWith(Sink.seq)
        .futureValue should ===(Seq(1, 2, 3))
    }

    "combine single source with Merge should still work (type-preserving)" in {
      Source
        .combine(Seq(Source.single(1)))(Merge(_))
        .runWith(Sink.seq)
        .futureValue should ===(Seq(1))
    }

    "combine single source with Concat should still work (type-preserving)" in {
      Source
        .combine(Seq(Source(List(1, 2, 3))))(Concat(_))
        .runWith(Sink.seq)
        .futureValue should ===(Seq(1, 2, 3))
    }

    "combine single source with Interleave should still work (type-preserving)" in {
      Source
        .combine(Seq(Source(List(1, 2, 3))))(Interleave(_, 1))
        .runWith(Sink.seq)
        .futureValue should ===(Seq(1, 2, 3))
    }

    "combine single source with wrapped Merge (.named) should still work" in {
      // When Merge is wrapped via .named(), the TypePreservingFanIn trait is lost
      // (GenericGraphWithChangedAttributes does not extend it). The code correctly
      // routes through the fan-in graph instead of bypassing — functionally correct,
      // just slightly less optimal.
      Source
        .combine(Seq(Source(List(1, 2, 3))))(n => Merge[Int](n).named("my-merge"))
        .runWith(Sink.seq)
        .futureValue should ===(Seq(1, 2, 3))
    }

    "combine single source with wrapped MergeLatest (.named) should emit wrapped elements" in {
      Source
        .combine(Seq(Source(List(1, 2, 3))))(n => MergeLatest[Int](n).named("my-merge-latest"))
        .runWith(Sink.seq)
        .futureValue should ===(Seq(List(1), List(2), List(3)))
    }

    "combine single source with MergeSequence should still work (type-preserving)" in {
      // MergeSequence.apply wraps via withDetachedInputs, which loses the TypePreservingFanIn
      // trait. This means single-source MergeSequence goes through the fan-in strategy (safe
      // default). The test uses 0-based sequences to satisfy MergeSequence's ordering validation.
      Source
        .combine(Seq(Source(List(0L, 1L, 2L))))(n => MergeSequence[Long](n)(identity))
        .runWith(Sink.seq)
        .futureValue should ===(Seq(0L, 1L, 2L))
    }

    "combine single source with MergePrioritized should still work (type-preserving)" in {
      Source
        .combine(Seq(Source(List(1, 2, 3))))(n => MergePrioritized(Seq.fill(n)(1)))
        .runWith(Sink.seq)
        .futureValue should ===(Seq(1, 2, 3))
    }

    "combine single source materialized value should be a singleton list" in {
      val (mat, result) = Source
        .combine(Seq(Source.single(1).mapMaterializedValue(_ => "mat-value")))(MergeLatest(_))
        .toMat(Sink.seq)(Keep.both)
        .run()
      mat should ===(Seq("mat-value"))
      result.futureValue should ===(Seq(List(1)))
    }

    "combine empty sources list should produce empty source" in {
      val result = Source
        .combine(Seq.empty[Source[Int, NotUsed]])(MergeLatest(_))
        .runWith(Sink.seq)
        .futureValue
      result should ===(Seq.empty)
    }

    "combine from two inputs with simplified API" in {
      val probes = Seq.fill(2)(TestPublisher.manualProbe[Int]())
      val source = Source.fromPublisher(probes(0)) :: Source.fromPublisher(probes(1)) :: Nil
      val out = TestSubscriber.manualProbe[Int]()

      Source.combine(source(0), source(1))(Merge(_)).to(Sink.fromSubscriber(out)).run()

      val sub = out.expectSubscription()
      sub.request(3)

      for (i <- 0 to 1) {
        val s = probes(i).expectSubscription()
        s.expectRequest()
        s.sendNext(i)
        s.sendComplete()
      }

      val gotten = for (_ <- 0 to 1) yield out.expectNext()
      gotten.toSet should ===(Set(0, 1))
      out.expectComplete()
    }

    "combine using Concat strategy two inputs with simplified API" in {
      val sources = Seq(Source(List(1, 2, 3)), Source(List(10, 20, 30)))

      Source.combine(sources(0), sources(1))(Concat(_)).runWith(Sink.seq).futureValue should ===(
        Seq(1, 2, 3, 10, 20, 30))
    }

    "combine using Concat strategy 3 inputs with simplified API" in {
      val first = Source(List[String]())
      val second = Source(List("a"))
      val others = Source(List("b", "c"))
      Source.combine(first, second, others)(x => Concat[String](x))
        .runWith(Sink.seq)
        .futureValue should ===(Seq("a", "b", "c"))
    }

    "combine from two inputs with combinedMat and take a materialized value" in {
      val queueSource = Source.queue[Int](3)
      val intSeqSource = Source(1 to 3)

      // compiler to check the correct materialized value of type = SourceQueueWithComplete[Int] available
      val combined1: Source[Int, BoundedSourceQueue[Int]] =
        Source.combineMat(queueSource, intSeqSource)(Concat(_))(Keep.left) // Keep.left (i.e. preserve queueSource's materialized value)

      val (queue1, sinkProbe1) = combined1.toMat(TestSink[Int]())(Keep.both).run()
      sinkProbe1.request(6)
      queue1.offer(10)
      queue1.offer(20)
      queue1.offer(30)
      queue1.complete() // complete queueSource so that combined1 with `Concat` then pulls elements from intSeqSource
      sinkProbe1.expectNext(10)
      sinkProbe1.expectNext(20)
      sinkProbe1.expectNext(30)
      sinkProbe1.expectNext(1)
      sinkProbe1.expectNext(2)
      sinkProbe1.expectNext(3)

      // compiler to check the correct materialized value of type = SourceQueueWithComplete[Int] available
      val combined2: Source[Int, BoundedSourceQueue[Int]] =
        // queueSource to be the second of combined source
        Source.combineMat(intSeqSource, queueSource)(Concat(_))(Keep.right) // Keep.right (i.e. preserve queueSource's materialized value)

      val (queue2, sinkProbe2) = combined2.toMat(TestSink[Int]())(Keep.both).run()
      sinkProbe2.request(6)
      queue2.offer(10)
      queue2.offer(20)
      queue2.offer(30)
      queue2.complete() // complete queueSource so that combined1 with `Concat` then pulls elements from queueSource
      sinkProbe2.expectNext(1) // as intSeqSource iss the first in combined source, elements from intSeqSource come first
      sinkProbe2.expectNext(2)
      sinkProbe2.expectNext(3)
      sinkProbe2.expectNext(10) // after intSeqSource run out elements, queueSource elements come
      sinkProbe2.expectNext(20)
      sinkProbe2.expectNext(30)
    }
  }

  "Repeat Source" must {
    "repeat as long as it takes" in {
      val f = Source.repeat(42).grouped(1000).runWith(Sink.head)
      f.futureValue.size should ===(1000)
      f.futureValue.toSet should ===(Set(42))
    }

    "reject null element at construction time" in {
      val error = the[NullPointerException] thrownBy Source.repeat(null)
      error.getMessage should ===("Element must not be null, rule 2.13")
    }

    "repeat example" in {
      // #repeat
      val source: Source[Int, NotUsed] = Source.repeat(42)
      val f = source.take(4).runWith(Sink.foreach(println))
      // 42
      // 42
      // 42
      // 42
      // #repeat
      f.futureValue shouldBe Done
    }

    "work when flattened through value-presented source fast path" in {
      Source
        .single("repeat")
        .flatMapConcat(_ => Source.repeat(42))
        .take(3)
        .runWith(Sink.seq)
        .futureValue should ===(Seq(42, 42, 42))
    }

    "work when recovered through value-presented source fast path" in {
      Source
        .failed[Int](TE("boom"))
        .recoverWithRetries(1, { case _ => Source.repeat(42) })
        .take(3)
        .runWith(Sink.seq)
        .futureValue should ===(Seq(42, 42, 42))
    }
  }

  "Range Source" must {
    "emit inclusive and exclusive ranges" in {
      Source(1 to 4).runWith(Sink.seq).futureValue should ===(Seq(1, 2, 3, 4))
      Source(1 until 4).runWith(Sink.seq).futureValue should ===(Seq(1, 2, 3))
    }

    "emit stepped and empty ranges" in {
      Source(5 to 1 by -2).runWith(Sink.seq).futureValue should ===(Seq(5, 3, 1))
      Source(1 to 5 by -1).runWith(Sink.seq).futureValue should ===(Seq.empty)
    }

    "work when flattened through value-presented source fast path" in {
      Source
        .single("range")
        .flatMapConcat(_ => Source(1 to 3))
        .runWith(Sink.seq)
        .futureValue should ===(Seq(1, 2, 3))
    }

    "work when recovered through value-presented source fast path" in {
      Source
        .failed[Int](TE("boom"))
        .recoverWithRetries(1, { case _ => Source(1 to 3) })
        .runWith(Sink.seq)
        .futureValue should ===(Seq(1, 2, 3))
    }
  }

  "Unfold Source" must {
    val expected = List(9227465, 5702887, 3524578, 2178309, 1346269, 832040, 514229, 317811, 196418, 121393, 75025,
      46368, 28657, 17711, 10946, 6765, 4181, 2584, 1597, 987, 610, 377, 233, 144, 89, 55, 34, 21, 13, 8, 5, 3, 2, 1, 1,
      0)

    "generate a finite fibonacci sequence" in {
      Source
        .unfold((0, 1)) {
          case (a, _) if a > 10000000 => None
          case (a, b)                 => Some((b, a + b) -> a)
        }
        .runFold(List.empty[Int]) { case (xs, x) => x :: xs }
        .futureValue should ===(expected)
    }

    "terminate with a failure if there is an exception thrown" in {
      val t = new RuntimeException("expected")
      EventFilter[RuntimeException](message = "expected", occurrences = 1).intercept(
        whenReady(Source
          .unfold((0, 1)) {
            case (a, _) if a > 10000000 => throw t
            case (a, b)                 => Some((b, a + b) -> a)
          }
          .runFold(List.empty[Int]) { case (xs, x) => x :: xs }
          .failed) { x =>
          (x should be).theSameInstanceAs(t)
        })
    }

    "generate a finite fibonacci sequence asynchronously" in {
      Source
        .unfoldAsync((0, 1)) {
          case (a, _) if a > 10000000 => Future.successful(None)
          case (a, b)                 => Future(Some((b, a + b) -> a))(system.dispatcher)
        }
        .runFold(List.empty[Int]) { case (xs, x) => x :: xs }
        .futureValue should ===(expected)
    }

    "generate an unbounded fibonacci sequence" in {
      Source
        .unfold((0, 1)) { case (a, b) => Some((b, a + b) -> a) }
        .take(36)
        .runFold(List.empty[Int]) { case (xs, x) => x :: xs }
        .futureValue should ===(expected)
    }
  }

  "Iteratee Source" must {
    "be able to iterate properly" in {
      Source.iterate[Int](0)(_ => true, _ + 1)
        .take(10)
        .runWith(Sink.seq).futureValue should ===(Seq(0, 1, 2, 3, 4, 5, 6, 7, 8, 9))
    }

    "be able to generate an empty sequence" in {
      Source.iterate[Int](0)(_ => false, _ => throw TE("unexpected step"))
        .runWith(Sink.seq).futureValue should ===(Seq())
    }

    "test each candidate once and exclude the first rejected one" in {
      val tested = Vector.newBuilder[Int]
      val source = Source.iterate(0)(n => { tested += n; n < 2 }, _ + 1)

      source.runWith(Sink.seq).futureValue should ===(Seq(0, 1))
      tested.result() should ===(Seq(0, 1, 2))
    }

    "not advance beyond the last requested element" in {
      val advanced = Vector.newBuilder[Int]
      Source.iterate(0)(_ => true, n => { advanced += n; n + 1 })
        .take(2).runWith(Sink.seq).futureValue should ===(Seq(0, 1))
      advanced.result() should ===(Seq(0))
    }

    "resume with the same candidate or restart from the seed after a callback failure" in {
      def run(decider: Supervision.Decider, failInStep: Boolean): Seq[Int] = {
        var shouldFail = true
        def failOnce(): Unit = if (shouldFail) {
          shouldFail = false
          throw TE("once")
        }
        def predicate(n: Int): Boolean = {
          if (!failInStep && n == 1) failOnce()
          n < 2
        }
        def step(n: Int): Int = {
          if (failInStep && n == 0) failOnce()
          n + 1
        }
        Source.iterate(0)(predicate, step)
          .withAttributes(ActorAttributes.supervisionStrategy(decider))
          .runWith(Sink.seq).futureValue
      }
      for (failInStep <- Seq(false, true)) {
        run(Supervision.resumingDecider, failInStep) should ===(Seq(0, 1))
        run(Supervision.restartingDecider, failInStep) should ===(Seq(0, 0, 1))
      }
    }
  }

  "Iterator Source" must {
    "properly iterate" in {
      Source.fromIterator(() => Iterator.iterate(false)(!_)).grouped(10).runWith(Sink.head).futureValue should ===(
        Seq(false, true, false, true, false, true, false, true, false, true))
    }

    "work when flattened through value-presented source fast path" in {
      Source
        .single("iterator")
        .flatMapConcat(_ => Source.fromIterator(() => Iterator(1, 2, 3)))
        .runWith(Sink.seq)
        .futureValue should ===(Seq(1, 2, 3))
    }

    "work when recovered through value-presented source fast path" in {
      Source
        .failed[Int](TE("boom"))
        .recoverWithRetries(1, { case _ => Source.fromIterator(() => Iterator(1, 2, 3)) })
        .runWith(Sink.seq)
        .futureValue should ===(Seq(1, 2, 3))
    }

    "fail stream when iterator throws" in {
      Source
        .fromIterator(() => (1 to 1000).iterator.map(k => if (k < 10) k else throw TE("a")))
        .runWith(Sink.ignore)
        .failed
        .futureValue
        .getClass should ===(classOf[TE])

      Source
        .fromIterator(() => (1 to 1000).iterator.map(_ => throw TE("b")))
        .runWith(Sink.ignore)
        .failed
        .futureValue
        .getClass should ===(classOf[TE])
    }

    "use decider when iterator throws" in {

      // using stopping decider
      Source
        .fromIterator(() => (1 to 5).iterator.map(k => if (k != 3) k else throw TE("a")))
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.stoppingDecider))
        .grouped(10)
        .runWith(Sink.head)
        .failed
        .futureValue shouldBe a[TE]

      // using stopping decider with recover
      Source
        .fromIterator(() => (1 to 5).iterator.map(k => if (k != 3) k else throw TE("a")))
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.stoppingDecider))
        .recoverWithRetries(1, { case _ => Source.empty })
        .grouped(10)
        .runWith(Sink.head)
        .futureValue shouldBe List(1, 2)

      // failing on every elements, using stopping decider
      Source
        .fromIterator(() => (1 to 5).iterator.map(_ => throw TE("b")))
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.stoppingDecider))
        .grouped(10)
        .runWith(Sink.headOption)
        .failed
        .futureValue shouldBe a[TE]

      // failing on every elements, using stopping decider and recover
      Source
        .fromIterator(() => (1 to 5).iterator.map(_ => throw TE("b")))
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.stoppingDecider))
        .recoverWithRetries(1, { case _ => Source.empty })
        .grouped(10)
        .runWith(Sink.headOption)
        .futureValue shouldBe None

      // using resuming decider
      Source
        .fromIterator(() => (1 to 5).iterator.map(k => if (k != 3) k else throw TE("a")))
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .grouped(10)
        .runWith(Sink.head)
        .futureValue should ===(List(1, 2, 4, 5))

      // using restarting decider
      Source
        .fromIterator(() => (1 to 5).iterator.map(k => if (k != 3) k else throw TE("a")))
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.restartingDecider))
        .grouped(10)
        .runWith(Sink.head)
        .futureValue should ===(List(1, 2, 1, 2, 1, 2, 1, 2, 1, 2))

      //  with failing on every elements, using restarting decider
      Source
        .fromIterator(() => (1 to 5).iterator.map(_ => throw TE("b")))
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.restartingDecider))
        .grouped(10)
        .runWith(Sink.headOption)
        .failed
        .futureValue shouldBe a[TE]
    }

    "complete when iterator factory throws and decider resumes" in {
      Source
        .fromIterator[Int](() => throw TE("factory"))
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .runWith(Sink.seq)
        .futureValue should ===(Seq.empty)
    }

    "restart iterator factory when iterator factory throws and decider restarts" in {
      var attempts = 0
      Source
        .fromIterator { () =>
          attempts += 1
          if (attempts == 1) throw TE("factory")
          else Iterator(1, 2, 3)
        }
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.restartingDecider))
        .runWith(Sink.seq)
        .futureValue should ===(Seq(1, 2, 3))
      attempts should ===(2)
    }

    "fail when restarted iterator factory throws again" in {
      var attempts = 0
      Source
        .fromIterator[Int] { () =>
          attempts += 1
          throw TE(s"factory-$attempts")
        }
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.restartingDecider))
        .runWith(Sink.seq)
        .failed
        .futureValue shouldBe a[TE]
      attempts should ===(2)
    }
  }

  "ZipN Source" must {
    "properly zipN" in {
      val sources = Seq(Source(List(1, 2, 3)), Source(List(10, 20, 30)), Source(List(100, 200, 300)))

      Source.zipN(sources).runWith(Sink.seq).futureValue should ===(
        Seq(Seq(1, 10, 100), Seq(2, 20, 200), Seq(3, 30, 300)))
    }
  }

  "ZipWithN Source" must {
    "properly zipWithN" in {
      val sources = Seq(Source(List(1, 2, 3)), Source(List(10, 20, 30)), Source(List(100, 200, 300)))

      Source.zipWithN[Int, Int](_.sum)(sources).runWith(Sink.seq).futureValue should ===(Seq(111, 222, 333))
    }
  }

  "Cycle Source" must {

    "continuously generate the same sequence" in {
      val expected = Seq(1, 2, 3, 1, 2, 3, 1, 2, 3)
      // #cycle
      Source
        .cycle(() => List(1, 2, 3).iterator)
        .grouped(9)
        .runWith(Sink.head)
        // This will produce the Seq(1, 2, 3, 1, 2, 3, 1, 2, 3)
        // #cycle
        .futureValue should ===(expected)
    }

    "start from a fresh iterator when the same source is run again" in {
      val source = Source.cycle(() => Iterator(11, 22, 33))
      source.runWith(Sink.head).futureValue shouldBe 11
      source.runWith(Sink.head).futureValue shouldBe 11
    }

    "isolate demand and cancellation between materializations" in {
      val calls = new java.util.concurrent.atomic.AtomicInteger()
      val source = Source.cycle { () =>
        calls.incrementAndGet()
        Iterator(11, 22, 33)
      }
      val continuing = source.runWith(TestSink[Int]()).ensureSubscription()
      try {
        val cancelled = source.runWith(TestSink[Int]()).ensureSubscription()
        try {
          calls.get() shouldBe 0
          cancelled.requestNext(11)
          continuing.requestNext(11)
          cancelled.requestNext(22)
        } finally cancelled.cancel()
        continuing.requestNext(22).requestNext(33).requestNext(11)
      } finally continuing.cancel()
    }

    "start fresh on rematerialization or restart but keep the iterator on resume after a failed next" in {
      val failure = TE("next")
      def source() = {
        var failOnce = true
        Source.cycle(() =>
          Iterator(11, 22, 33).map { n =>
            if (failOnce) {
              failOnce = false
              throw failure
            }
            n
          })
      }

      val stopping = source()
      (stopping.runWith(Sink.head).failed.futureValue should be).theSameInstanceAs(failure)
      stopping.runWith(Sink.head).futureValue shouldBe 11

      source().withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .runWith(Sink.head).futureValue shouldBe 22
      source().withAttributes(ActorAttributes.supervisionStrategy(Supervision.restartingDecider))
        .runWith(Sink.head).futureValue shouldBe 11
    }

    "fail if a later iterator is empty" in {
      val cycles = Iterator(Iterator(11, 22), Iterator.empty[Int])
      val result = Source.cycle(() => cycles.next()).take(3).runWith(Sink.seq)
      result.failed.futureValue shouldBe an[IllegalArgumentException]
    }

    "throw an exception in case of empty iterator" in {
      // #cycle-error
      val empty = Iterator.empty
      Source
        .cycle(() => empty)
        .runWith(Sink.head)
        // This will return a failed future with an `IllegalArgumentException`
        // #cycle-error
        .failed
        .futureValue shouldBe an[IllegalArgumentException]
    }
  }

  "A Source" must {
    "suitably override attribute handling methods" in {
      import Attributes._
      val s: Source[Int, NotUsed] = Source.single(42).async.addAttributes(none).named("")
    }

    "Apply a viaFlow with optional elements using optionalVia" in {
      val data = List(Some("1"), None, None, Some("4"))

      Source.optionalVia(
        Source(data),
        Flow.fromFunction { (string: String) => string.toInt }
      )(Keep.none)
        .runWith(TestSink[Option[Int]]())
        .request(4)
        .expectNext(Some(1), None, None, Some(4))
        .expectComplete()
    }
  }

  "A Source.run" must {
    "ignore elements it outputs and only signal the completion of the processing" in {
      Source.fromIterator(() => (1 to 5).iterator).map(_ * 10).run().futureValue shouldBe Done
    }
  }

  "Source pre-materialization" must {

    "materialize the source and connect it to a publisher" in {
      val matValPoweredSource = Source.maybe[Int]
      val (mat, src) = matValPoweredSource.preMaterialize()

      val probe = src.runWith(TestSink[Int]())

      probe.request(1)
      mat.success(Some(42))
      probe.expectNext(42)
      probe.expectComplete()
    }

    "allow for multiple downstream materialized sources" in {
      val matValPoweredSource = Source.queue[String](Int.MaxValue)
      val (mat, src) = matValPoweredSource.preMaterialize()

      val probe1 = src.runWith(TestSink[String]())
      val probe2 = src.runWith(TestSink[String]())

      probe1.request(1)
      probe2.request(1)
      mat.offer("One")
      probe1.expectNext("One")
      probe2.expectNext("One")
    }

    "survive cancellations of downstream materialized sources" in {
      val matValPoweredSource = Source.queue[String](Int.MaxValue)
      val (mat, src) = matValPoweredSource.preMaterialize()

      val probe1 = src.runWith(TestSink[String]())
      src.runWith(Sink.cancelled)

      probe1.request(1)
      mat.offer("One")
      probe1.expectNext("One")
    }

    "propagate failures to downstream materialized sources" in {
      val matValPoweredSource = Source.queue[String](Int.MaxValue)
      val (mat, src) = matValPoweredSource.preMaterialize()

      val probe1 = src.runWith(TestSink[String]())
      val probe2 = src.runWith(TestSink[String]())

      mat.fail(new RuntimeException("boom"))

      probe1.expectSubscription()
      probe2.expectSubscription()

      probe1.expectError().getMessage should ===("boom")
      probe2.expectError().getMessage should ===("boom")
    }

    "drop the downstream failure cause at the publisher boundary" in {
      val failure = new IllegalStateException("downstream failed")
      val source = Source.single(1).concat(Source.never[Int]).watchTermination(Keep.right)
      val sink = Sink.foreach[Int](_ => throw failure)

      val (directUpstream, directDownstream) = source.toMat(sink)(Keep.both).run()
      (directDownstream.failed.futureValue should be).theSameInstanceAs(failure)
      (directUpstream.failed.futureValue should be).theSameInstanceAs(failure)

      val (bridgedUpstream, bridgedSource) = source.preMaterialize()
      val bridgedDownstream = bridgedSource.runWith(sink)
      (bridgedDownstream.failed.futureValue should be).theSameInstanceAs(failure)
      bridgedUpstream.futureValue shouldBe Done
    }

    "correctly propagate materialization failures" in {
      val matValPoweredSource = Source.empty.mapMaterializedValue(_ => throw new RuntimeException("boom"))

      a[RuntimeException] shouldBe thrownBy(matValPoweredSource.preMaterialize())
    }

    "materialize into source" in {
      val input = List(1, 2, 3)
      val source = Source(input).materializeIntoSource(Sink.seq)

      source.runWith(Sink.head).futureValue should ===(input)
    }
  }

  "Source.future" must {
    "work as empty source when the future source completes with null" in {
      val source = Source.future(Future.successful(null.asInstanceOf[String]))
      val probe = source.runWith(TestSink[String]())

      probe.request(1)
      probe.expectComplete()
    }

    "work with a successful future" in {
      val source = Source.future(Future.successful(42))
      val probe = source.runWith(TestSink[Int]())

      probe.request(1)
      probe.expectNext(42)
      probe.expectComplete()
    }

    "work with a failed future" in {
      val ex = new RuntimeException("boom")
      val source = Source.future(Future.failed(ex))
      val probe = source.runWith(TestSink[Int]())

      probe.request(1)
      probe.expectError().getMessage should ===("boom")
    }

    "work with a delayed future" in {
      val promise = scala.concurrent.Promise[Int]()
      val source = Source.future(promise.future)
      val probe = source.runWith(TestSink[Int]())

      probe.request(1)
      probe.expectNoMessage(500.millis)

      promise.success(42)

      probe.expectNext(42)
      probe.expectComplete()
    }
  }

  "Source.futureSource" must {
    "not cancel substream twice" in {
      val result = Source
        .futureSource(pekko.pattern.after(2.seconds)(Future.successful(Source(1 to 2))))
        .merge(Source(3 to 4))
        .take(1)
        .runWith(Sink.ignore)

      Await.result(result, 4.seconds) shouldBe Done
    }

    "fail when the future completes with null" in {
      val source = Source.futureSource(Future.successful(null.asInstanceOf[Source[Int, NotUsed]]))
      val probe = source.runWith(TestSink[Int]())

      probe.request(1)
      probe.expectError().getMessage should include("futureSource completed with null")
    }

    "work with a successful future" in {
      val source = Source.futureSource(Future.successful(Source(1 to 3)))
      val probe = source.runWith(TestSink[Int]())

      probe.request(3)
      probe.expectNext(1, 2, 3)
      probe.expectComplete()
    }

    "work with a failed future source" in {
      val ex = new RuntimeException("boom")
      val source = Source.futureSource(Future.failed(ex))
      val probe = source.runWith(TestSink[Int]())

      probe.request(1)
      probe.expectError().getMessage should ===("boom")
    }

    "work with a delayed future source" in {
      val promise = scala.concurrent.Promise[Source[Int, NotUsed]]()
      val source = Source.futureSource(promise.future)
      val probe = source.runWith(TestSink[Int]())

      probe.request(3)
      probe.expectNoMessage(500.millis)

      promise.success(Source(1 to 3))

      probe.expectNext(1, 2, 3)
      probe.expectComplete()
    }
  }

  "Source of sources" must {
    "be able to concat with flatten" in {
      (for {
        i <- Source(1 to 5)
        j = Source(1 to i)
      } yield j).flatten
        .reduce(_ + _)
        .runWith(TestSink[Int]())
        .request(1)
        .expectNext(35)
        .expectComplete()
    }
  }

  "Source from option" must {
    "produce one element when Some" in {
      Source.fromOption(Some(42))
        .runWith(TestSink[Int]())
        .request(1)
        .expectNext(42)
        .expectComplete()
    }

    "complete immediately when None" in {
      Source.fromOption(None)
        .runWith(TestSink[Int]())
        .request(1)
        .expectComplete()
    }
  }

  "Source mapOption" must {
    "map and filter elements" in {
      Source(1 to 5)
        .mapOption { n =>
          if (n % 2 == 0) Some(n * 10)
          else None
        }
        .runWith(TestSink[Int]())
        .request(5)
        .expectNext(20, 40)
        .expectComplete()
    }
  }

  "recoverWithRetries" must {
    "retry when exceptions occur" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger()

      val source =
        withRetriesTest(failedSource("origin")) { () =>
          counter.incrementAndGet()
          exceptionSource()
        } { _ =>
          counter.get() < 3
        }

      assertThrows[ArithmeticException] {
        Await.result(source.runWith(Sink.ignore), Duration.Inf)
      }

      assert(counter.get() == 3)
    }

    "should retry on a failed source" in {
      val counter = new java.util.concurrent.atomic.AtomicInteger()

      val source =
        withRetriesTest(failedSource("origin")) { () =>
          if (counter.incrementAndGet() < 3) {
            failedSource("does not work")
          } else Source.single(ByteString.fromString("ok"))
        } { _ => true }
          .runWith(Sink.head)
      val result = Await.result(source, Duration.Inf)
      assert(result.utf8String == "ok")

      assert(counter.get() == 3)
    }
  }

  private def withRetriesTest(originSource: Source[ByteString, Any])(fallbackTo: () => Source[ByteString, NotUsed])(
      shouldRetry: Throwable => Boolean = { _ => true }): Source[ByteString, NotUsed] =
    originSource.recoverWithRetries(
      -1,
      {
        case e: Throwable if shouldRetry(e) =>
          fallbackTo()
      }
    ).mapMaterializedValue(_ => NotUsed)

  private def failedSource(message: String): Source[ByteString, NotUsed] =
    Source.failed(new ArithmeticException(message))

  // has adivide by zero exception
  private def exceptionSource(): Source[ByteString, NotUsed] =
    Source.single(5).map(_ / 0).map(s => ByteString.fromString(s.toString))
}
