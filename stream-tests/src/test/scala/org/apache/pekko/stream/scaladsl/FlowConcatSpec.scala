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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.stream.{ BaseStream, IntStream, Stream => JStream }

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.NotUsed
import pekko.stream.ActorAttributes.supervisionStrategy
import pekko.stream.KillSwitches
import pekko.stream.Supervision.{ restartingDecider, resumingDecider }
import pekko.stream.impl.{ JavaStreamConcat, JavaStreamSource }
import pekko.stream.impl.fusing.GraphInterpreterSpecKit
import pekko.stream.testkit.BaseTwoStreamsSetup
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.scaladsl.StreamTestKit._
import pekko.stream.testkit.scaladsl.TestSink

import org.reactivestreams.Publisher

import org.scalatest.concurrent.ScalaFutures

abstract class AbstractFlowConcatSpec extends BaseTwoStreamsSetup {

  override type Outputs = Int

  def eager: Boolean

  // not used but we want the rest of the BaseTwoStreamsSetup infra
  override def setup(p1: Publisher[Int], p2: Publisher[Int]): TestSubscriber.Probe[Int] = {
    val subscriber = TestSubscriber.probe[Outputs]()
    val s1 = Source.fromPublisher(p1)
    val s2 = Source.fromPublisher(p2)
    (if (eager) s1.concat(s2) else s1.concatLazy(s2)).runWith(Sink.fromSubscriber(subscriber))
    subscriber
  }

  s"${if (eager) "An eager" else "A lazy"} Concat for Flow " must {

    "be able to concat Flow with a Source" in {
      val f1: Flow[Int, String, ?] = Flow[Int].map(_.toString + "-s")
      val s1: Source[Int, ?] = Source(List(1, 2, 3))
      val s2: Source[String, ?] = Source(List(4, 5, 6)).map(_.toString + "-s")

      val subs = TestSubscriber.manualProbe[Any]()
      val subSink = Sink.asPublisher[Any](false)

      val (_, res) =
        (if (eager) f1.concat(s2) else f1.concatLazy(s2)).runWith(s1, subSink)

      res.subscribe(subs)
      val sub = subs.expectSubscription()
      sub.request(9)
      (1 to 6).foreach(e => subs.expectNext(e.toString + "-s"))
      subs.expectComplete()
    }

    "be able to prepend a Source to a Flow" in {
      val s1: Source[String, ?] = Source(List(1, 2, 3)).map(_.toString + "-s")
      val s2: Source[Int, ?] = Source(List(4, 5, 6))
      val f2: Flow[Int, String, ?] = Flow[Int].map(_.toString + "-s")

      val subs = TestSubscriber.manualProbe[Any]()
      val subSink = Sink.asPublisher[Any](false)

      val (_, res) =
        (if (eager) f2.prepend(s1) else f2.prependLazy(s1)).runWith(s2, subSink)

      res.subscribe(subs)
      val sub = subs.expectSubscription()
      sub.request(9)
      (1 to 6).foreach(e => subs.expectNext(e.toString + "-s"))
      subs.expectComplete()
    }

    commonTests()

    "work with one immediately completed and one nonempty publisher" in assertAllStagesStopped {
      val subscriber1 = setup(completedPublisher, nonemptyPublisher(1 to 4))
      val subscription1 = subscriber1.expectSubscription()
      subscription1.request(5)
      (1 to 4).foreach(subscriber1.expectNext)
      subscriber1.expectComplete()

      val subscriber2 = setup(nonemptyPublisher(1 to 4), completedPublisher)
      val subscription2 = subscriber2.expectSubscription()
      subscription2.request(5)
      (1 to 4).foreach(subscriber2.expectNext)
      subscriber2.expectComplete()
    }

    "work with one delayed completed and one nonempty publisher" in assertAllStagesStopped {
      val subscriber1 = setup(soonToCompletePublisher, nonemptyPublisher(1 to 4))
      val subscription1 = subscriber1.expectSubscription()
      subscription1.request(5)
      (1 to 4).foreach(subscriber1.expectNext)
      subscriber1.expectComplete()

      val subscriber2 = setup(nonemptyPublisher(1 to 4), soonToCompletePublisher)
      val subscription2 = subscriber2.expectSubscription()
      subscription2.request(5)
      (1 to 4).foreach(subscriber2.expectNext)
      subscriber2.expectComplete()
    }

    "work with one immediately failed and one nonempty publisher" in assertAllStagesStopped {
      val subscriber1 = setup(failedPublisher, nonemptyPublisher(1 to 4))
      subscriber1.expectSubscriptionAndError(TestException)
    }

    "work with one nonempty and one immediately failed publisher" in assertAllStagesStopped {
      val subscriber = setup(nonemptyPublisher(1 to 4), failedPublisher)
      subscriber.expectSubscription().request(5)

      val errorSignalled = (1 to 4).foldLeft(false)((errorSignalled, e) =>
        if (!errorSignalled) subscriber.expectNextOrError(e, TestException).isLeft else true)
      if (!errorSignalled) subscriber.expectSubscriptionAndError(TestException)
    }

    "work with one delayed failed and one nonempty publisher" in assertAllStagesStopped {
      val subscriber = setup(soonToFailPublisher, nonemptyPublisher(1 to 4))
      subscriber.expectSubscriptionAndError(TestException)
    }

    "work with one nonempty and one delayed failed publisher" in assertAllStagesStopped {
      val subscriber = setup(nonemptyPublisher(1 to 4), soonToFailPublisher)
      subscriber.expectSubscription().request(5)

      val errorSignalled = (1 to 4).foldLeft(false)((errorSignalled, e) =>
        if (!errorSignalled) subscriber.expectNextOrError(e, TestException).isLeft else true)
      if (!errorSignalled) subscriber.expectSubscriptionAndError(TestException)
    }

    "correctly handle async errors in secondary upstream" in assertAllStagesStopped {
      val promise = Promise[Int]()
      val subscriber = TestSubscriber.manualProbe[Int]()
      val s1 = Source(List(1, 2, 3))
      val s2 = Source.future(promise.future)

      (if (eager) s1.concat(s2) else s1.concatLazy(s2)).runWith(Sink.fromSubscriber(subscriber))

      val subscription = subscriber.expectSubscription()
      subscription.request(4)
      (1 to 3).foreach(subscriber.expectNext)
      promise.failure(TestException)
      subscriber.expectError(TestException)
    }

    "work with Source DSL" in {
      val s1 = Source(1 to 5)
      val s2 = Source(6 to 10)
      val testSource = (if (eager) s1.concatMat(s2)(Keep.both) else s1.concatLazyMat(s2)(Keep.both)).grouped(1000)
      Await.result(testSource.runWith(Sink.head), 3.seconds) should ===(1 to 10)

      val runnable = testSource.toMat(Sink.ignore)(Keep.left)
      val (m1, m2) = runnable.run()
      m1.isInstanceOf[NotUsed] should be(true)
      m2.isInstanceOf[NotUsed] should be(true)

      runnable.mapMaterializedValue(_ => "boo").run() should be("boo")
    }

    "work with Flow DSL" in {
      val s1 = Source(1 to 5)
      val s2 = Source(6 to 10)
      val testFlow: Flow[Int, Seq[Int], (NotUsed, NotUsed)] =
        (if (eager) Flow[Int].concatMat(s2)(Keep.both) else Flow[Int].concatLazyMat(s2)(Keep.both)).grouped(1000)
      Await.result(s1.viaMat(testFlow)(Keep.both).runWith(Sink.head), 3.seconds) should ===(1 to 10)

      val runnable = Source(1 to 5).viaMat(testFlow)(Keep.both).to(Sink.ignore)
      val x = runnable.run()
      val (m1, (m2, m3)) = x
      m1.isInstanceOf[NotUsed] should be(true)
      m2.isInstanceOf[NotUsed] should be(true)
      m3.isInstanceOf[NotUsed] should be(true)

      runnable.mapMaterializedValue(_ => "boo").run() should be("boo")
    }

    "work with Flow DSL2" in {
      val s1 = Source(1 to 5)
      val s2 = Source(6 to 10)
      val testFlow =
        (if (eager) Flow[Int].concatMat(s2)(Keep.both)
         else Flow[Int].concatLazyMat(s2)(Keep.both)).grouped(1000)
      Await.result(s1.viaMat(testFlow)(Keep.both).runWith(Sink.head), 3.seconds) should ===(1 to 10)

      val sink = testFlow.concatMat(Source(1 to 5))(Keep.both).to(Sink.ignore).mapMaterializedValue[String] {
        case ((m1, m2), m3) =>
          m1.isInstanceOf[NotUsed] should be(true)
          m2.isInstanceOf[NotUsed] should be(true)
          m3.isInstanceOf[NotUsed] should be(true)
          "boo"
      }
      Source(10 to 15).runWith(sink) should be("boo")
    }

    "subscribe at once to initial source and to one that it's concat to" in {
      val publisher1 = TestPublisher.probe[Int]()
      val publisher2 = TestPublisher.probe[Int]()
      val s1 = Source.fromPublisher(publisher1)
      val s2 = Source.fromPublisher(publisher2)
      val probeSink =
        (if (eager) s1.concat(s2) else s1.concatLazy(s2)).runWith(TestSink[Int]())

      val sub1 = publisher1.expectSubscription()
      val sub2 = publisher2.expectSubscription()
      val subSink = probeSink.expectSubscription()

      sub1.sendNext(1)
      subSink.request(1)
      probeSink.expectNext(1)
      sub1.sendComplete()

      sub2.sendNext(2)
      subSink.request(1)
      probeSink.expectNext(2)
      sub2.sendComplete()

      probeSink.expectComplete()
    }
    "optimize away empty concat" in {
      val s1 = Source.single(1)
      val concat = if (eager) s1.concat(Source.empty) else s1.concatLazy(Source.empty)
      (concat should be).theSameInstanceAs(s1)
      concat.runWith(Sink.seq).futureValue should ===(Seq(1))
    }

    "optimize single elem concat" in {
      val s1 = Source.single(1)
      val s2 = Source.single(2)
      val concat = if (eager) s1.concat(s2) else s1.concatLazy(s2)

      // avoids digging too deep into the traversal builder; fast path is gated on detached=false.
      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("SingleConcat(2)")

      concat.runWith(Sink.seq).futureValue should ===(Seq(1, 2))
    }

    "optimize iterable concat" in {
      val s1 = Source.single(1)
      val s2 = Source(List(2, 3, 4))
      val concat = if (eager) s1.concat(s2) else s1.concatLazy(s2)

      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("IterableConcat")
      concat.runWith(Sink.seq).futureValue should ===(Seq(1, 2, 3, 4))
    }

    "optimize range concat" in {
      val s1 = Source.single(1)
      val s2 = Source(2 to 4)
      val concat = if (eager) s1.concat(s2) else s1.concatLazy(s2)

      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("IterableConcat")
      concat.runWith(Sink.seq).futureValue should ===(Seq(1, 2, 3, 4))
    }

    "optimize iterator concat" in {
      val s1 = Source.single(1)
      val s2 = Source.fromIterator(() => Iterator(2, 3, 4))
      val concat = if (eager) s1.concat(s2) else s1.concatLazy(s2)

      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("IterableConcat")
      concat.runWith(Sink.seq).futureValue should ===(Seq(1, 2, 3, 4))
    }

    "optimize java-stream concat" in {
      val s1 = Source.single(1)
      val s2 = Source.fromJavaStream(() => Collections.singleton(2: Integer).stream()).map(_.intValue())
      val concat = if (eager) s1.concat(s2) else s1.concatLazy(s2)

      // map() is not value-presented, so the optimization should not kick in for s2 here.
      // To exercise the optimization, build a JavaStream source whose value-presented form survives.
      val s2Direct = Source.fromJavaStream(() => Collections.singleton(2: Integer).stream())
      val concatDirect: Source[Integer, ?] =
        if (eager) Source.single[Integer](1).concat(s2Direct) else Source.single[Integer](1).concatLazy(s2Direct)
      if (!eager) concatDirect.traversalBuilder.pendingBuilder.toString should include("JavaStreamConcat")

      concat.runWith(Sink.seq).futureValue should ===(Seq(1, 2))
    }

    "close the underlying java-stream after java-stream concat completes" in {
      // Resource hygiene parity with InflightJavaStreamSource: BaseStream.close()
      // must run on stage exhaustion (mirrors postStop in JavaStreamConcat).
      val closed = new AtomicBoolean(false)
      val s1 = Source.single(1)
      val s2 = Source.fromJavaStream { () =>
        Collections.singleton(2: Integer).stream().onClose(() => closed.set(true))
      }
      val concat = if (eager) s1.concat(s2) else s1.concatLazy(s2)
      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("JavaStreamConcat")
      concat.runWith(Sink.seq).futureValue should ===(Seq(1, 2))
      awaitAssert {
        closed.get() shouldBe true
      }
    }

    "close the underlying java-stream when downstream cancels mid java-stream concat" in {
      val closed = new AtomicBoolean(false)
      val s1 = Source.single(1)
      val s2 = Source.fromJavaStream { () =>
        java.util.stream.IntStream.rangeClosed(2, 1000).boxed().asInstanceOf[java.util.stream.Stream[Integer]]
          .onClose(() => closed.set(true))
      }
      val concat = if (eager) s1.concat(s2) else s1.concatLazy(s2)
      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("JavaStreamConcat")
      // take(2) only consumes the upstream element + first element of the java-stream, then cancels.
      concat.take(2).runWith(Sink.seq).futureValue should ===(Seq(1, 2))
      // postStop runs asynchronously after take(2)'s cancel propagates upstream.
      awaitAssert {
        closed.get() shouldBe true
      }
    }

    "close the underlying java-stream when iterator.next() throws in java-stream concat" in {
      // Resource hygiene parity with InflightJavaStreamSource: even when user code
      // in iterator.next() throws, postStop must close the underlying BaseStream.
      val closed = new AtomicBoolean(false)
      val ex = new RuntimeException("iterator-boom") with NoStackTrace
      val s1 = Source.single(1)
      val s2 = Source.fromJavaStream { () =>
        // Build a stream whose iterator.next() throws on the first call.
        java.util.stream.Stream.of[Integer](2: Integer).map[Integer](new java.util.function.Function[Integer, Integer] {
          override def apply(t: Integer): Integer = throw ex
        }).onClose(() => closed.set(true))
      }
      val concat = if (eager) s1.concat(s2) else s1.concatLazy(s2)
      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("JavaStreamConcat")
      concat.runWith(Sink.seq).failed.futureValue should ===(ex)
      awaitAssert {
        closed.get() shouldBe true
      }
    }

    "optimize repeat concat" in {
      val s1 = Source(1 to 3)
      val s2 = Source.repeat(0)
      val concat = if (eager) s1.concat(s2) else s1.concatLazy(s2)

      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("RepeatConcat(0)")
      concat.take(6).runWith(Sink.seq).futureValue should ===(Seq(1, 2, 3, 0, 0, 0))
    }

    "optimize failed concat" in {
      val ex = new RuntimeException("boom") with NoStackTrace
      val s1 = Source.single(1)
      val s2: Source[Int, NotUsed] = Source.failed(ex)
      val concat = if (eager) s1.concat(s2) else s1.concatLazy(s2)

      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("FailedConcat")
      concat.runWith(Sink.seq).failed.futureValue should ===(ex)
    }

    "optimize completed-future concat" in {
      // `Source.future(Future.successful(x))` is itself optimized to a `SingleSource`,
      // so the dispatch lands on `SingleConcat` rather than `FutureConcat`.
      val s1 = Source.single(1)
      val s2 = Source.future(Future.successful(2))
      val concat = if (eager) s1.concat(s2) else s1.concatLazy(s2)

      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("SingleConcat(2)")
      concat.runWith(Sink.seq).futureValue should ===(Seq(1, 2))
    }

    "optimize pending-future concat" in {
      val promise = Promise[Int]()
      val s1 = Source.single(1)
      val s2 = Source.future(promise.future)
      val concat = if (eager) s1.concat(s2) else s1.concatLazy(s2)

      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("FutureConcat")
      val resultF = concat.runWith(Sink.seq)
      promise.success(2)
      resultF.futureValue should ===(Seq(1, 2))
    }

    "treat pending-future resolved with null as completion in concat" in {
      // Lockstep with `Source.future(Future.successful(null))` (rerouted to `Source.empty`)
      // and `InflightSources.hasFutureElement`: a pending future that later resolves
      // with `null` must be treated as completion, never emitted.
      val promise = Promise[String]()
      val s1 = Source.single("a")
      val s2 = Source.future(promise.future)
      val concat = if (eager) s1.concat(s2) else s1.concatLazy(s2)

      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("FutureConcat")
      val resultF = concat.runWith(Sink.seq)
      promise.success(null)
      resultF.futureValue should ===(Seq("a"))
    }

    "fail the stream when pending-future resolves with failure in concat" in {
      val ex = new RuntimeException("pending-future-boom") with NoStackTrace
      val promise = Promise[Int]()
      val s1 = Source.single(1)
      val s2 = Source.future(promise.future)
      val concat = if (eager) s1.concat(s2) else s1.concatLazy(s2)

      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("FutureConcat")
      val resultF = concat.runWith(Sink.seq)
      promise.failure(ex)
      resultF.failed.futureValue should ===(ex)
    }

    "optimize failed-future concat" in {
      // `Source.future(Future.failed(ex))` is itself optimized to a `FailedSource`,
      // so the dispatch lands on `FailedConcat` rather than `FutureConcat`.
      val ex = new RuntimeException("future-boom") with NoStackTrace
      val s1 = Source.single(1)
      val s2 = Source.future(Future.failed[Int](ex))
      val concat = if (eager) s1.concat(s2) else s1.concatLazy(s2)

      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("FailedConcat")
      concat.runWith(Sink.seq).failed.futureValue should ===(ex)
    }

    "fail eagerly when concat with a failed source even if upstream never finishes" in {
      // Mirrors `FailedSource.preStart` semantics: the failure must surface at materialization
      // time, otherwise `Source.never.concat(Source.failed(ex))` would hang.
      val ex = new RuntimeException("failed-source-eager") with NoStackTrace
      val concat = if (eager) Source.never[Int].concat(Source.failed(ex))
      else Source.never[Int].concatLazy(Source.failed(ex))

      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("FailedConcat")
      concat.runWith(Sink.head).failed.futureValue should ===(ex)
    }

    "fail eagerly when concat with a pending future that fails before upstream finishes" in {
      // Mirrors `FutureSource.preStart` semantics: a pending-future failure must propagate
      // even if upstream is still active. Without eager failure, a never-completing upstream
      // combined with a failing future would hang.
      val ex = new RuntimeException("pending-future-eager") with NoStackTrace
      val promise = Promise[Int]()
      val concat = if (eager) Source.never[Int].concat(Source.future(promise.future))
      else Source.never[Int].concatLazy(Source.future(promise.future))

      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("FutureConcat")
      val resultF = concat.runWith(Sink.head)
      promise.failure(ex)
      resultF.failed.futureValue should ===(ex)
    }

    "honor supervision Resume decider when the inlined iterator throws" in {
      // Mirrors `IteratorSource.handleIteratorFailure`: a Resume decider must skip the
      // throwing element and continue, instead of failing the stage. Drives the IterableConcat
      // fast path for `Source.fromIterator(...).withAttributes(supervisionStrategy(...))`.
      val ex = new RuntimeException("iter-resume-3") with NoStackTrace
      val s2 = Source
        .fromIterator(() => Iterator(1, 2, 3, 4, 5).map(v => if (v == 3) throw ex else v))
        .withAttributes(supervisionStrategy(resumingDecider))
      val concat = if (eager) Source.single(0).concat(s2) else Source.single(0).concatLazy(s2)

      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("IterableConcat")
      concat.runWith(Sink.seq).futureValue should ===(Seq(0, 1, 2, 4, 5))
    }

    "honor supervision Restart decider by recreating the iterator after throw" in {
      // Mirrors `IteratorSource.handleIteratorFailure` with Restart: on iterator failure,
      // the iterator factory is invoked again and emission continues with the fresh iterator.
      val ex = new RuntimeException("iter-restart") with NoStackTrace
      val attempt = new AtomicInteger(0)
      val factory: () => Iterator[Int] = () => {
        val n = attempt.incrementAndGet()
        if (n == 1) Iterator(1, 2, 3).map(v => if (v == 2) throw ex else v)
        else Iterator(4, 5)
      }
      val s2 = Source.fromIterator(factory).withAttributes(supervisionStrategy(restartingDecider))
      val concat = if (eager) Source.single(0).concat(s2) else Source.single(0).concatLazy(s2)

      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("IterableConcat")
      concat.runWith(Sink.seq).futureValue should ===(Seq(0, 1, 4, 5))
    }

    "fail when the inlined iterator throws again right after a Resume" in {
      // Mirrors `IteratorSource.handleIteratorFailure`: the attempt that follows a skipped element
      // is not supervised again, so a second failure in a row fails the stream.
      val ex = new RuntimeException("iter-resume-twice") with NoStackTrace
      val s2 = Source
        .fromIterator(() => Iterator(1, 2, 3, 4).map(v => if (v == 2 || v == 3) throw ex else v))
        .withAttributes(supervisionStrategy(resumingDecider))
      val concat = if (eager) Source.single(0).concat(s2) else Source.single(0).concatLazy(s2)

      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("IterableConcat")
      concat.runWith(Sink.seq).failed.futureValue should ===(ex)
    }

    "fail when the inlined iterator throws at its first element after a Restart" in {
      // Mirrors `IteratorSource.handleIteratorFailure` with Restart: the first attempt on the fresh
      // iterator is not supervised again, so an iterator that can never start fails the stream
      // instead of being recreated without end.
      val ex = new RuntimeException("iter-restart-always") with NoStackTrace
      val s2 = Source
        .fromIterator(() => Iterator.continually[Int](throw ex))
        .withAttributes(supervisionStrategy(restartingDecider))
      val concat = if (eager) Source.single(0).concat(s2) else Source.single(0).concatLazy(s2)

      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("IterableConcat")
      concat.runWith(Sink.seq).failed.futureValue should ===(ex)
    }

    "fail when the inlined iterator throws and the default (Stop) decider applies" in {
      // Default decider is `stoppingDecider`; without an explicit `withAttributes`, an
      // iterator throw must fail the concat stream — same as `IterableSource` default behaviour.
      val ex = new RuntimeException("iter-stop") with NoStackTrace
      val s2 = Source.fromIterator(() => Iterator(1, 2, 3).map(v => if (v == 2) throw ex else v))
      val concat = if (eager) Source.single(0).concat(s2) else Source.single(0).concatLazy(s2)

      if (!eager) concat.traversalBuilder.pendingBuilder.toString should include("IterableConcat")
      concat.runWith(Sink.seq).failed.futureValue should ===(ex)
    }

    "gate the value-presented fast path on detached=false (concatLazy only)" in {
      // The fast path is intentionally bypassed for `concat` (detached = true) so that the
      // `Concat(_, detachedInputs = true)` + `Detacher` semantics — eager pull at
      // materialization, one-element prefetch buffer, deadlock-breaking for cyclic graphs —
      // remain in force. `concatLazy` (detached = false) does take the inlined fast path.
      val s1 = Source.single(1)
      val s2 = Source(List(2, 3))
      val eagerStr = s1.concat(s2).traversalBuilder.pendingBuilder.toString
      val lazyStr = s1.concatLazy(s2).traversalBuilder.pendingBuilder.toString
      (eagerStr should not).include("IterableConcat")
      lazyStr should include("IterableConcat")
    }

    "preserve `concat` (detached=true) eager-pull side-effect timing for IteratorSource" in {
      // `Detacher.preStart` does `tryPull(in)` which causes IteratorSource.onPull to invoke
      // the user-supplied factory at materialization time, even if the LHS upstream never
      // finishes. The fast path inlines IteratorSource into IterableConcat which delays the
      // factory call until upstream finishes; gating on detached=false keeps detached
      // semantics intact for `concat`.
      val factoryRan = Promise[Unit]()
      val factory: () => Iterator[Int] = () => {
        factoryRan.trySuccess(())
        Iterator.empty[Int]
      }
      val s1 = Source.never[Int]
      val s2 = Source.fromIterator(factory)
      val concat = if (eager) s1.concat(s2) else s1.concatLazy(s2)
      val (killSwitch, _) =
        concat.viaMat(KillSwitches.single)(Keep.right).toMat(Sink.ignore)(Keep.both).run()
      try {
        if (eager) {
          // Factory must run at materialization (Detacher's eager pull).
          factoryRan.future.futureValue
        } else {
          // Factory must NOT run while LHS (Source.never) hasn't completed.
          try {
            Await.ready(factoryRan.future, 200.millis)
            fail("Factory unexpectedly ran with concatLazy")
          } catch {
            case _: java.util.concurrent.TimeoutException => () // expected
          }
        }
      } finally {
        killSwitch.shutdown()
      }
    }
  }
}

class FlowConcatSpec extends AbstractFlowConcatSpec with ScalaFutures {
  override def eager: Boolean = true

  "concat" must {
    "work in example" in {
      // #concat

      val sourceA = Source(List(1, 2, 3, 4))
      val sourceB = Source(List(10, 20, 30, 40))

      sourceA.concat(sourceB).runWith(Sink.foreach(println))
      // prints 1, 2, 3, 4, 10, 20, 30, 40
      // #concat
    }
  }
}

class FlowConcatLazySpec extends AbstractFlowConcatSpec {
  override def eager: Boolean = false

  "concatLazy" must {
    "Make it possible to entirely avoid materialization of the second flow" in {
      val publisher = TestPublisher.probe[Int]()
      val subscriber = TestSubscriber.probe[Int]()
      val secondStreamWasMaterialized = new AtomicBoolean(false)
      Source
        .fromPublisher(publisher)
        .concatLazy(Source.lazySource { () =>
          secondStreamWasMaterialized.set(true)
          Source.single(3)
        })
        .runWith(Sink.fromSubscriber(subscriber))
      subscriber.request(1)
      publisher.sendNext(1)
      subscriber.expectNext(1)
      subscriber.cancel()
      publisher.expectCancellation()
      // cancellation went all the way upstream across one async boundary so if second source materialization
      // would happen it would have happened already
      secondStreamWasMaterialized.get should ===(false)
    }

    "work in example" in {
      // #concatLazy
      val sourceA = Source(List(1, 2, 3, 4))
      val sourceB = Source(List(10, 20, 30, 40))

      sourceA.concatLazy(sourceB).runWith(Sink.foreach(println))
      // #concatLazy
    }
  }

}

class JavaStreamConcatSpec extends StreamSpec with GraphInterpreterSpecKit with ScalaFutures {
  private def values(traversed: AtomicInteger): JStream[Integer] =
    JStream.of[Integer](2, 3).map[Integer] { n =>
      traversed.incrementAndGet()
      n
    }

  // Record the number of close() calls, not just the idempotent JDK stream's onClose callback.
  private class TrackedStream(delegate: JStream[Integer], closes: AtomicInteger)
      extends BaseStream[Integer, TrackedStream] {
    override def iterator(): java.util.Iterator[Integer] = delegate.iterator()
    override def spliterator(): java.util.Spliterator[Integer] = delegate.spliterator()
    override def isParallel(): Boolean = delegate.isParallel
    override def sequential(): TrackedStream = new TrackedStream(delegate.sequential(), closes)
    override def parallel(): TrackedStream = new TrackedStream(delegate.parallel(), closes)
    override def unordered(): TrackedStream = new TrackedStream(delegate.unordered(), closes)
    override def onClose(handler: Runnable): TrackedStream = new TrackedStream(delegate.onClose(handler), closes)
    override def close(): Unit = {
      closes.incrementAndGet()
      delegate.close()
    }
  }

  private class ConcatSetup[S <: BaseStream[Integer, S]](open: () => S, inlined: Boolean) extends TestSetup {
    val prefix = new UpstreamProbe[Integer]("prefix")
    val output = new DownstreamProbe[Integer]("output")

    if (inlined) {
      val concat = new JavaStreamConcat[Integer](open)
      builder(concat).connect(prefix, concat.in).connect(concat.out, output).init()
    } else {
      val rhs = new JavaStreamSource[Integer, S](open)
      val concat = new Concat[Integer](2) // the non-detached stage
      builder(rhs, concat).connect(prefix, concat.in(0)).connect(rhs.out, concat.in(1)).connect(concat.out,
        output).init()
    }
    stepAll()
  }

  "Lazy Java stream concatenation" must {
    for (inlined <- Seq(true, false)) {
      s"not advance at handover without demand and close once on cancel (inlined = $inlined)" in {
        val traversed = new AtomicInteger()
        val closes = new AtomicInteger()
        new ConcatSetup(() => new TrackedStream(values(traversed), closes), inlined) {
          output.requestOne()
          lastEvents() shouldBe Set(RequestOne(prefix))
          prefix.onNext(1)
          lastEvents() shouldBe Set(OnNext(output, 1))
          prefix.onComplete()
          lastEvents() shouldBe Set.empty
          traversed.get() shouldBe 0
          closes.get() shouldBe 0
          output.cancel()
          closes.get() shouldBe 1
        }
      }

      s"advance a primitive stream once for a pull already waiting at handover (inlined = $inlined)" in {
        val traversed = new AtomicInteger()
        val open = () =>
          IntStream.of(2, 3).map { n =>
            traversed.incrementAndGet()
            n
          }
        new ConcatSetup(open, inlined) {
          output.requestOne()
          lastEvents() shouldBe Set(RequestOne(prefix))
          prefix.onComplete()
          lastEvents() shouldBe Set(OnNext(output, 2))
          traversed.get() shouldBe 1
          output.requestOne()
          if (inlined) {
            lastEvents() shouldBe Set(OnNext(output, 3), OnComplete(output))
          } else {
            lastEvents() shouldBe Set(OnNext(output, 3))
            output.requestOne()
            lastEvents() shouldBe Set(OnComplete(output))
          }
          traversed.get() shouldBe 2
        }
      }

      for (sized <- Seq(true, false)) {
        s"complete at exact demand only when exhaustion is known (inlined = $inlined, sized = $sized)" in {
          val closes = new AtomicInteger()
          val open = () => {
            val one = JStream.of[Integer](2)
            new TrackedStream(if (sized) one else one.filter(_ => true), closes)
          }
          new ConcatSetup(open, inlined) {
            output.requestOne()
            lastEvents() shouldBe Set(RequestOne(prefix))
            prefix.onComplete()
            if (inlined && sized) {
              lastEvents() shouldBe Set(OnNext(output, 2), OnComplete(output))
            } else {
              lastEvents() shouldBe Set(OnNext(output, 2))
              closes.get() shouldBe 0
              output.requestOne()
              lastEvents() shouldBe Set(OnComplete(output))
            }
            closes.get() shouldBe 1
          }
        }
      }

      s"complete a known empty Java stream without waiting for an extra pull (inlined = $inlined)" in {
        val closes = new AtomicInteger()
        new ConcatSetup(() => new TrackedStream(JStream.empty[Integer](), closes), inlined) {
          prefix.onComplete()
          lastEvents() shouldBe Set(OnComplete(output))
          closes.get() shouldBe 1
        }
      }

      s"only test for EOF in an unsized empty stream on demand (inlined = $inlined)" in {
        val filtered = new AtomicInteger()
        val closes = new AtomicInteger()
        val open = () => {
          val empty = JStream.of[Integer](2).filter { _ =>
            filtered.incrementAndGet()
            false
          }
          new TrackedStream(empty, closes)
        }
        new ConcatSetup(open, inlined) {
          prefix.onComplete()
          lastEvents() shouldBe Set.empty
          filtered.get() shouldBe 0
          closes.get() shouldBe 0
          output.requestOne()
          lastEvents() shouldBe Set(OnComplete(output))
          filtered.get() shouldBe 1
          closes.get() shouldBe 1
        }
      }

      s"only traverse the requested elements through the public operator (inlined = $inlined)" in {
        val traversed = new AtomicInteger()
        val rhs = Source.fromJavaStream(() => values(traversed))
        val lhs = Source.single[Integer](1)
        // concatLazyMat uses the general Concat and materializes JavaStreamSource.
        val concat = if (inlined) lhs.concatLazy(rhs) else lhs.concatLazyMat(rhs)(Keep.left)
        concat.traversalBuilder.pendingBuilder.toString.contains("JavaStreamConcat") shouldBe inlined

        concat.take(2).runWith(Sink.seq).futureValue shouldBe Seq[Integer](1, 2)
        traversed.get() shouldBe 1
      }
    }
  }
}
