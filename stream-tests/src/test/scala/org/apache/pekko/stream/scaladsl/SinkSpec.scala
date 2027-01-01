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

import java.util.concurrent.atomic.{ AtomicInteger, AtomicIntegerArray }

import scala.annotation.nowarn
import scala.concurrent.duration._
import scala.concurrent.{ Await, Future, Promise }

import org.apache.pekko
import pekko.Done
import pekko.stream.ActorAttributes.supervisionStrategy
import pekko.stream._
import pekko.stream.testkit._
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.testkit.DefaultTimeout

import org.reactivestreams.Publisher

import org.scalatest.concurrent.ScalaFutures

class SinkSpec extends StreamSpec with DefaultTimeout with ScalaFutures {

  import GraphDSL.Implicits._

  "A Sink" must {
    "be composable without importing modules" in {
      val probes = Array.fill(3)(TestSubscriber.manualProbe[Int]())
      val sink = Sink.fromGraph(GraphDSL.create() { implicit b =>
        val bcast = b.add(Broadcast[Int](3))
        for (i <- 0 to 2) bcast.out(i).filter(_ == i) ~> Sink.fromSubscriber(probes(i))
        SinkShape(bcast.in)
      })
      Source(List(0, 1, 2)).runWith(sink)

      val subscriptions = probes.map(_.expectSubscription())
      subscriptions.foreach { s =>
        s.request(3)
      }
      probes.zipWithIndex.foreach { case (p, i) => p.expectNext(i) }
      probes.foreach { case p => p.expectComplete() }
    }

    "be composable with importing 1 module" in {
      val probes = Array.fill(3)(TestSubscriber.manualProbe[Int]())
      val sink = Sink.fromGraph(GraphDSL.createGraph(Sink.fromSubscriber(probes(0))) { implicit b => s0 =>
        val bcast = b.add(Broadcast[Int](3))
        bcast.out(0)                                  ~> Flow[Int].filter(_ == 0) ~> s0.in
        for (i <- 1 to 2) bcast.out(i).filter(_ == i) ~> Sink.fromSubscriber(probes(i))
        SinkShape(bcast.in)
      })
      Source(List(0, 1, 2)).runWith(sink)

      val subscriptions = probes.map(_.expectSubscription())
      subscriptions.foreach { s =>
        s.request(3)
      }
      probes.zipWithIndex.foreach { case (p, i) => p.expectNext(i) }
      probes.foreach { case p => p.expectComplete() }
    }

    "be composable with importing 2 modules" in {
      val probes = Array.fill(3)(TestSubscriber.manualProbe[Int]())
      val sink =
        Sink.fromGraph(
          GraphDSL.createGraph(Sink.fromSubscriber(probes(0)), Sink.fromSubscriber(probes(1)))(List(_, _)) {
            implicit b => (s0, s1) =>
              val bcast = b.add(Broadcast[Int](3))
              bcast.out(0).filter(_ == 0) ~> s0.in
              bcast.out(1).filter(_ == 1) ~> s1.in
              bcast.out(2).filter(_ == 2) ~> Sink.fromSubscriber(probes(2))
              SinkShape(bcast.in)
          })
      Source(List(0, 1, 2)).runWith(sink)

      val subscriptions = probes.map(_.expectSubscription())
      subscriptions.foreach { s =>
        s.request(3)
      }
      probes.zipWithIndex.foreach { case (p, i) => p.expectNext(i) }
      probes.foreach { case p => p.expectComplete() }
    }

    "be composable with importing 3 modules" in {
      val probes = Array.fill(3)(TestSubscriber.manualProbe[Int]())
      val sink = Sink.fromGraph(
        GraphDSL.createGraph(
          Sink.fromSubscriber(probes(0)),
          Sink.fromSubscriber(probes(1)),
          Sink.fromSubscriber(probes(2)))(List(_, _, _)) { implicit b => (s0, s1, s2) =>
          val bcast = b.add(Broadcast[Int](3))
          bcast.out(0).filter(_ == 0) ~> s0.in
          bcast.out(1).filter(_ == 1) ~> s1.in
          bcast.out(2).filter(_ == 2) ~> s2.in
          SinkShape(bcast.in)
        })
      Source(List(0, 1, 2)).runWith(sink)

      val subscriptions = probes.map(_.expectSubscription())
      subscriptions.foreach { s =>
        s.request(3)
      }
      probes.zipWithIndex.foreach { case (p, i) => p.expectNext(i) }
      probes.foreach { case p => p.expectComplete() }
    }

    "combine to many outputs with simplified API" in {
      val probes = Seq.fill(3)(TestSubscriber.manualProbe[Int]())
      val sink =
        Sink.combine(Sink.fromSubscriber(probes(0)), Sink.fromSubscriber(probes(1)), Sink.fromSubscriber(probes(2)))(
          Broadcast[Int](_))

      Source(List(0, 1, 2)).runWith(sink)

      val subscriptions = probes.map(_.expectSubscription())

      subscriptions.foreach { s =>
        s.request(1)
      }
      probes.foreach { p =>
        p.expectNext(0)
      }

      subscriptions.foreach { s =>
        s.request(2)
      }
      probes.foreach { p =>
        p.expectNextN(List(1, 2))
        p.expectComplete()
      }
    }

    "combine many sinks to one" in {
      val source = Source(List(0, 1, 2, 3, 4, 5))
      implicit val ex = scala.concurrent.ExecutionContext.parasitic
      val sink = Sink
        .combine(
          List(
            Sink.reduce[Int]((a, b) => a + b),
            Sink.reduce[Int]((a, b) => a + b),
            Sink.reduce[Int]((a, b) => a + b)))(Broadcast[Int](_))
        .mapMaterializedValue(Future.reduceLeft(_)(_ + _))
      val result = source.runWith(sink)
      result.futureValue should be(45)
    }

    "combine two sinks with combineMat" in {
      implicit val ex = scala.concurrent.ExecutionContext.parasitic
      Source(List(0, 1, 2, 3, 4, 5))
        .toMat(Sink.combineMat(Sink.reduce[Int]((a, b) => a + b), Sink.reduce[Int]((a, b) => a + b))(Broadcast[Int](_))(
          (f1, f2) => {
            for {
              r1 <- f1
              r2 <- f2
            } yield r1 + r2
          }))(Keep.right)
        .run()
        .futureValue should be(30)
    }

    "combine to two sinks with simplified API" in {
      val probes = Seq.fill(2)(TestSubscriber.manualProbe[Int]())
      val sink = Sink.combine(Sink.fromSubscriber(probes(0)), Sink.fromSubscriber(probes(1)))(Broadcast[Int](_))

      Source(List(0, 1, 2)).runWith(sink)

      val subscriptions = probes.map(_.expectSubscription())

      subscriptions.foreach { s =>
        s.request(1)
      }
      probes.foreach { p =>
        p.expectNext(0)
      }

      subscriptions.foreach { s =>
        s.request(2)
      }
      probes.foreach { p =>
        p.expectNextN(List(1, 2))
        p.expectComplete()
      }
    }

    // Regression tests for Sink.combine single-sink case — mirrors Source.combine fix (#2723).
    // The single-sink case previously used an unsafe asInstanceOf cast.

    "combine single sink with Broadcast should work (type-preserving bypass)" in {
      // Broadcast has TypePreservingFanOut, so the single-sink case is safely bypassed.
      implicit val ex: scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.parasitic
      val result = Source(List(1, 2, 3))
        .runWith(Sink.combine(Seq(Sink.seq[Int]))(Broadcast[Int](_)))
      Future.sequence(result).futureValue should ===(List(Seq(1, 2, 3)))
    }

    "combine single sink with Balance should work (type-preserving bypass)" in {
      // Balance has TypePreservingFanOut, so the single-sink case is safely bypassed.
      implicit val ex: scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.parasitic
      val result = Source(List(1, 2, 3))
        .runWith(Sink.combine(Seq(Sink.seq[Int]))(Balance[Int](_)))
      Future.sequence(result).futureValue should ===(List(Seq(1, 2, 3)))
    }

    "combine single sink with Partition should route through strategy (not type-preserving)" in {
      // Partition intentionally does NOT have TypePreservingFanOut — its partitioner function
      // provides user-specified routing semantics that would be lost if bypassed.
      // Single-sink Partition goes through the fan-out graph, honoring partitioner semantics.
      implicit val ex: scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.parasitic
      val routed = new AtomicIntegerArray(3)
      val partitioner: Int => Int = element => {
        val _ = routed.incrementAndGet(element - 1)
        0
      }
      val result = Source(List(1, 2, 3))
        .runWith(Sink.combine(Seq(Sink.seq[Int]))(Partition[Int](_, partitioner)))

      Future.sequence(result).futureValue should ===(List(Seq(1, 2, 3)))
      List(routed.get(0), routed.get(1), routed.get(2)) should ===(List(1, 1, 1))
    }

    "combine single sink with wrapped Broadcast (.named) should still work" in {
      // Even if the fan-out strategy loses the TypePreservingFanOut trait via wrapping
      // (e.g., .named()), routing through the strategy is still correct.
      implicit val ex: scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.parasitic
      val result = Source(List(1, 2, 3))
        .runWith(Sink.combine(Seq(Sink.seq[Int]))(n => Broadcast[Int](n).named("myBroadcast")))
      Future.sequence(result).futureValue should ===(List(Seq(1, 2, 3)))
    }

    "suitably override attribute handling methods" in {
      import Attributes._
      val s: Sink[Int, Future[Int]] = Sink.head[Int].async.addAttributes(none).named("name")

      s.traversalBuilder.attributes.filtered[Name] shouldEqual List(Name("name"), Name("headSink"))
      @nowarn("msg=deprecated")
      val res = s.traversalBuilder.attributes.getFirst[Attributes.AsyncBoundary.type]
      res shouldEqual (Some(AsyncBoundary))
    }

    "given one attribute of a class should correctly get it as first attribute with default value" in {
      import Attributes._
      val s: Sink[Int, Future[Int]] = Sink.head[Int].async.addAttributes(none).named("name")

      s.traversalBuilder.attributes.filtered[Name] shouldEqual List(Name("name"), Name("headSink"))
    }

    "given one attribute of a class should correctly get it as last attribute with default value" in {
      import Attributes._
      val s: Sink[Int, Future[Int]] = Sink.head[Int].async.addAttributes(none).named("name")

      s.traversalBuilder.attributes.get[Name](Name("default")) shouldEqual Name("name")
    }

    "given no attributes of a class when getting first attribute with default value should get default value" in {
      import Attributes._
      val s: Sink[Int, Future[Int]] = Sink.head[Int].withAttributes(none).async

      @nowarn("msg=deprecated")
      val res = s.traversalBuilder.attributes.getFirst[Name](Name("default"))
      res shouldEqual Name("default")
    }

    "given no attributes of a class when getting last attribute with default value should get default value" in {
      import Attributes._
      val s: Sink[Int, Future[Int]] = Sink.head[Int].withAttributes(none).async

      s.traversalBuilder.attributes.get[Name](Name("default")) shouldEqual Name("default")
    }

    "given multiple attributes of a class when getting first attribute with default value should get first attribute" in {
      import Attributes._
      val s: Sink[Int, Future[Int]] = Sink.head[Int].withAttributes(none).async.named("name").named("another_name")
      @nowarn("msg=deprecated")
      val res = s.traversalBuilder.attributes.getFirst[Name](Name("default"))
      res shouldEqual Name("name")
    }

    "given multiple attributes of a class when getting last attribute with default value should get last attribute" in {
      import Attributes._
      val s: Sink[Int, Future[Int]] = Sink.head[Int].async.addAttributes(none).named("name").named("another_name")

      s.traversalBuilder.attributes.get[Name](Name("default")) shouldEqual Name("another_name")
    }

    "support contramap" in {
      Source(0 to 9).toMat(Sink.seq.contramap(_ + 1))(Keep.right).run().futureValue should ===(1 to 10)
    }
  }

  "The ignore sink" should {

    "fail its materialized value on abrupt materializer termination" in {
      @nowarn("msg=deprecated")
      val mat = ActorMaterializer()

      val matVal = Source.maybe[Int].runWith(Sink.ignore)(mat)

      mat.shutdown()

      matVal.failed.futureValue shouldBe a[AbruptStageTerminationException]
    }
  }

  "The never sink" should {

    "always backpressure" in {
      val (source, doneFuture) = TestSource[Int]().toMat(Sink.never)(Keep.both).run()
      source.ensureSubscription()
      source.expectRequest()
      source.sendComplete()
      Await.result(doneFuture, 100.millis) should ===(Done)
    }

    "can failed with upstream failure" in {
      val (source, doneFuture) = TestSource[Int]().toMat(Sink.never)(Keep.both).run()
      source.ensureSubscription()
      source.expectRequest()
      source.sendError(new RuntimeException("Oops"))
      a[RuntimeException] shouldBe thrownBy {
        Await.result(doneFuture, 100.millis)
      }
    }

    "fail its materialized value on abrupt materializer termination" in {
      @nowarn("msg=deprecated")
      val mat = ActorMaterializer()
      val matVal = Source.single(1).runWith(Sink.never)(mat)
      mat.shutdown()
      matVal.failed.futureValue shouldBe a[AbruptStageTerminationException]
    }
  }

  "The reduce sink" must {
    "sum up 1 to 10 correctly" in {
      // #reduce-operator-example
      val source = Source(1 to 10)
      val result = source.runWith(Sink.reduce[Int]((a, b) => a + b))
      result.map(println)(system.dispatcher)
      // will print
      // 55
      // #reduce-operator-example
      assert(result.futureValue == (1 to 10).sum)
    }
  }

  "The seq sink" must {
    "collect the streamed elements into a sequence" in {
      // #seq-operator-example
      val source = Source(1 to 3)
      val result = source.runWith(Sink.seq[Int])
      val seq = result.futureValue
      seq.foreach(println)
      // will print
      // 1
      // 2
      // 3
      // #seq-operator-example
      assert(seq == Vector(1, 2, 3))
    }
  }

  "The count sink" must {
    "count the number of elements in the stream" in {
      // #count-operator-example
      val source = Source(1 to 10)
      val result = source.runWith(Sink.count)
      val count = result.futureValue
      println(count)
      // will print
      // 10
      // #count-operator-example
      assert(result.futureValue == 10)
    }
  }

  "The foreach sink" must {
    "illustrate println" in {
      // #foreach
      val printlnSink: Sink[Any, Future[Done]] = Sink.foreach(println)
      val f = Source(1 to 4).runWith(printlnSink)
      val done = Await.result(f, 100.millis)
      // will print
      // 1
      // 2
      // 3
      // 4
      // #foreach
      done shouldBe Done
    }

    "use a single stage" in {
      val sink = Sink.foreach[Int](_ => ())
      sink.traversalBuilder.inSlots shouldBe 1
      sink.getAttributes.get[Attributes.Name] shouldBe Some(Attributes.Name("foreachSink"))
      sink.getAttributes.get[Attributes.SourceLocation] shouldBe defined
    }

    "propagate the callback failure to upstream and the materialized future on Stop" in {
      val error = new RuntimeException("callback")
      val sink = Sink.foreach[Int](_ => throw error)
      val (upstream, result) = TestSource[Int]().toMat(sink)(Keep.both).run()

      upstream.sendNext(1)
      upstream.expectCancellationWithCause(error)
      (result.failed.futureValue should be).theSameInstanceAs(error)
    }

    "propagate a throwing decider's failure to upstream and the materialized future" in {
      val error = new RuntimeException("decider")
      val sink = Sink.foreach[Int](_ => throw new RuntimeException("callback"))
        .withAttributes(supervisionStrategy(_ => throw error))
      val (upstream, result) = TestSource[Int]().toMat(sink)(Keep.both).run()

      upstream.sendNext(1)
      upstream.expectCancellationWithCause(error)
      (result.failed.futureValue should be).theSameInstanceAs(error)
    }

    Seq(Supervision.Resume, Supervision.Restart).foreach { directive =>
      s"skip only the failing element with $directive" in {
        val seen = Vector.newBuilder[Int]
        val sink = Sink.foreach[Int] { n =>
          if (n == 2) throw new RuntimeException("callback")
          seen += n
        }.withAttributes(supervisionStrategy(_ => directive))
        Source(1 to 3).runWith(sink).futureValue shouldBe Done
        seen.result() shouldBe Vector(1, 3)
      }
    }

    "fail the result on abrupt termination" in {
      val mat = Materializer(system)
      val started = scala.concurrent.Promise[Unit]()
      val result = try {
        val future =
          Source.single(1).concat(Source.maybe[Int]).runWith(Sink.foreach[Int](_ => started.success(())))(mat)
        started.future.futureValue
        future
      } finally mat.shutdown()
      result.failed.futureValue shouldBe an[AbruptStageTerminationException]
    }
  }

  "The predicate sinks" must {
    "stop testing on the first decision, including when cancellation is delayed" in {
      def check(attributes: Attributes, expectedPulls: Int): Unit = {
        val produced = new AtomicInteger
        val tested = new AtomicInteger
        val cancelled = Promise[Throwable]()
        val result = Source(1 to 5)
          .map(_ => produced.incrementAndGet())
          .doOnCancel((cause, _) => cancelled.success(cause))
          .runWith(Sink.none[Int] { n =>
            tested.incrementAndGet()
            n == 1
          }.addAttributes(attributes))

        result.futureValue shouldBe false
        cancelled.future.futureValue shouldBe SubscriptionWithCancelException.StageWasCompleted
        produced.get() shouldBe expectedPulls
        tested.get() shouldBe 1
      }

      check(Attributes.none, 1)
      import Attributes.CancellationStrategy
      val delayed = CancellationStrategy.AfterDelay(100.millis, CancellationStrategy.PropagateFailure)
      check(Attributes.none and CancellationStrategy(delayed), 2)
    }

    "fail the result and cancel upstream with the predicate or decider failure" in {
      val predicateError = new IllegalArgumentException("predicate")
      val deciderError = new IllegalStateException("decider")
      def check(decider: Supervision.Decider, expected: Throwable): Unit = {
        val sink = Sink.forall[Int](_ => throw predicateError).withAttributes(supervisionStrategy(decider))
        val (source, result) = TestSource[Int]().toMat(sink)(Keep.both).run()
        source.sendNext(1)
        source.expectCancellationWithCause(expected)
        assert(result.failed.futureValue eq expected)
      }

      check(Supervision.stoppingDecider, predicateError)
      check(_ => throw deciderError, deciderError)
    }

    "skip a failing element and keep testing on resume or restart" in {
      for (decider <- List(Supervision.resumingDecider, Supervision.restartingDecider)) {
        val sink = Sink.exists[Int] { n =>
          if (n == 2) throw new IllegalArgumentException("predicate")
          n == 3
        }.withAttributes(supervisionStrategy(decider))

        Source(1 to 3).runWith(sink).futureValue shouldBe true
        Source(1 to 2).runWith(sink).futureValue shouldBe false
      }
    }

    "fail a pending result on abrupt materializer termination" in {
      val mat = Materializer(system)
      val tested = Promise[Unit]()
      val pending = try {
        // A publisher boundary would signal an upstream failure instead of exercising postStop.
        val result = Source.single(0).concat(Source.maybe[Int]).runWith(Sink.exists { n =>
          tested.success(())
          n > 0
        })(mat)
        tested.future.futureValue
        result.value shouldBe None
        result
      } finally mat.shutdown()

      pending.failed.futureValue shouldBe a[AbruptStageTerminationException]
    }
  }

  "The forall sink" must {

    "completes with `true` when all elements match" in {
      Source(1 to 4)
        .runWith(Sink.forall(_ > 0))
        .futureValue shouldBe true
    }

    "completes with `false` when any element match" in {
      Source(1 to 4)
        .runWith(Sink.forall(_ > 2))
        .futureValue shouldBe false
    }

    "completes with `true` if the stream is empty" in {
      Source.empty[Int]
        .runWith(Sink.forall(_ > 2))
        .futureValue shouldBe true
    }

    "completes with `Failure` if the stream failed" in {
      Source.failed[Int](new RuntimeException("Oops"))
        .runWith(Sink.forall(_ > 2))
        .failed.futureValue shouldBe a[RuntimeException]
    }

    "completes with `true` with restart strategy" in {
      val sink = Sink.forall[Int](elem => {
        if (elem == 2) {
          throw new RuntimeException("Oops")
        }
        elem > 0
      }).withAttributes(supervisionStrategy(Supervision.restartingDecider))

      Source(1 to 2)
        .runWith(sink)
        .futureValue shouldBe true
    }

  }

  "The none sink" must {

    "completes with `true` when all elements not match" in {
      Source(1 to 4)
        .runWith(Sink.none(_ < 0))
        .futureValue shouldBe true
    }

    "completes with `false` when any element match" in {
      Source(1 to 4)
        .runWith(Sink.none(_ > 2))
        .futureValue shouldBe false
    }

    "completes with `true` if the stream is empty" in {
      Source.empty[Int]
        .runWith(Sink.none(_ > 2))
        .futureValue shouldBe true
    }

    "completes with `Failure` if the stream failed" in {
      Source.failed[Int](new RuntimeException("Oops"))
        .runWith(Sink.none(_ > 2))
        .failed.futureValue shouldBe a[RuntimeException]
    }

    "completes with `false` with restart strategy" in {
      val sink = Sink.none[Int](elem => {
        if (elem == 2) {
          throw new RuntimeException("Oops")
        }
        elem > 1
      }).withAttributes(supervisionStrategy(Supervision.restartingDecider))

      Source(1 to 3)
        .runWith(sink)
        .futureValue shouldBe false
    }
  }

  "The exists sink" must {

    "completes with `false` when none element match" in {
      Source(1 to 4)
        .runWith(Sink.exists[Int](_ > 5))
        .futureValue shouldBe false
    }

    "completes with `true` when any element match" in {
      Source(1 to 4)
        .runWith(Sink.exists(_ > 2))
        .futureValue shouldBe true
    }

    "completes with `false` if the stream is empty" in {
      Source.empty[Int]
        .runWith(Sink.exists(_ > 2))
        .futureValue shouldBe false
    }

    "completes with `Failure` if the stream failed" in {
      Source.failed[Int](new RuntimeException("Oops"))
        .runWith(Sink.exists(_ > 2))
        .failed.futureValue shouldBe a[RuntimeException]
    }

    "completes with `exists` with restart strategy" in {
      val sink = Sink.exists[Int](elem => {
        if (elem == 2) {
          throw new RuntimeException("Oops")
        }
        elem > 1
      }).withAttributes(supervisionStrategy(Supervision.restartingDecider))

      Source(1 to 2)
        .runWith(sink)
        .futureValue shouldBe false
    }

  }

  "Sink pre-materialization" must {
    "materialize the sink and wrap its exposed publisher in a Source" in {
      val publisherSink: Sink[String, Publisher[String]] = Sink.asPublisher[String](false)
      val (matPub, sink) = publisherSink.preMaterialize()

      val probe = Source.fromPublisher(matPub).runWith(TestSink())
      probe.expectNoMessage(100.millis)

      Source.single("hello").runWith(sink)

      probe.ensureSubscription()
      probe.requestNext("hello")
      probe.expectComplete()
    }
    "materialize the sink and wrap its exposed publisher(fanout) in a Source twice" in {
      val publisherSink: Sink[String, Publisher[String]] = Sink.asPublisher[String](fanout = true)
      val (matPub, sink) = publisherSink.preMaterialize()

      val probe1 = Source.fromPublisher(matPub).runWith(TestSink())
      val probe2 = Source.fromPublisher(matPub).runWith(TestSink())

      Source.single("hello").runWith(sink)

      probe1.ensureSubscription()
      probe1.requestNext("hello")
      probe1.expectComplete()

      probe2.ensureSubscription()
      probe2.requestNext("hello")
      probe2.expectComplete()
    }
    "materialize the sink and wrap its exposed publisher(not fanout), should fail the second materialization" in {
      val publisherSink: Sink[String, Publisher[String]] = Sink.asPublisher[String](fanout = false)
      val (matPub, sink) = publisherSink.preMaterialize()

      val probe1 = Source.fromPublisher(matPub).runWith(TestSink())
      val probe2 = Source.fromPublisher(matPub).runWith(TestSink())

      Source.single("hello").runWith(sink)

      probe1.ensureSubscription()
      probe1.requestNext("hello")
      probe1.expectComplete()

      probe2.ensureSubscription()
      probe2.expectError().getMessage should include("only supports one subscriber")
    }
  }

}
