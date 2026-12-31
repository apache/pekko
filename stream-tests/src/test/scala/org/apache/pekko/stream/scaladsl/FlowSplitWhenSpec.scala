/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.scaladsl

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._

import com.typesafe.config.ConfigFactory

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.ActorSystem
import pekko.stream.Supervision.Decider
import pekko.stream._
import pekko.stream.impl.SubscriptionTimeoutException
import pekko.stream.impl.fusing.Split
import pekko.stream.testkit.Utils._
import pekko.stream.testkit._
import pekko.stream.testkit.scaladsl.TestSink
import pekko.testkit.{ ExplicitlyTriggeredScheduler, TestKit }

import org.reactivestreams.Publisher

class FlowSplitWhenSpec extends StreamSpec("""
    pekko.stream.materializer.initial-input-buffer-size = 2
    pekko.stream.materializer.max-input-buffer-size = 2
    pekko.stream.materializer.subscription-timeout.timeout = 1s
    pekko.stream.materializer.subscription-timeout.mode = cancel
  """) {
  import FlowSplitAfterSpec._

  case class StreamPuppet(p: Publisher[Int]) {
    val probe = TestSubscriber.manualProbe[Int]()
    p.subscribe(probe)
    val subscription = probe.expectSubscription()

    def request(demand: Int): Unit = subscription.request(demand)
    def expectNext(elem: Int): Unit = probe.expectNext(elem)
    def expectNoMessage(max: FiniteDuration): Unit = probe.expectNoMessage(max)
    def expectComplete(): Unit = probe.expectComplete()
    def expectError(e: Throwable) = probe.expectError(e)
    def cancel(): Unit = subscription.cancel()
  }

  class SubstreamsSupport(splitWhen: Int = 3,
      elementCount: Int = 6,
      decider: Decider = Supervision.resumingDecider) {

    val source = Source(1 to elementCount)
    val groupStream = source
      .splitWhen(_ == splitWhen)
      .lift
      .withAttributes(ActorAttributes.supervisionStrategy(decider))
      .runWith(Sink.asPublisher(false))
    val masterSubscriber = TestSubscriber.manualProbe[Source[Int, ?]]()

    groupStream.subscribe(masterSubscriber)
    val masterSubscription = masterSubscriber.expectSubscription()

    def getSubFlow(): Source[Int, ?] = {
      masterSubscription.request(1)
      expectSubPublisher()
    }

    def expectSubPublisher(): Source[Int, ?] = {
      val substream = masterSubscriber.expectNext()
      substream
    }

  }

  "splitWhen" must {

    "work in the happy case" in {
      new SubstreamsSupport(elementCount = 4) {
        val s1 = StreamPuppet(getSubFlow().runWith(Sink.asPublisher(false)))
        masterSubscriber.expectNoMessage(100.millis)

        s1.request(2)
        s1.expectNext(1)
        s1.expectNext(2)
        s1.request(1)
        s1.expectComplete()

        val s2 = StreamPuppet(getSubFlow().runWith(Sink.asPublisher(false)))

        s2.request(1)
        s2.expectNext(3)
        s2.expectNoMessage(100.millis)

        s2.request(1)
        s2.expectNext(4)
        s2.request(1)
        s2.expectComplete()

        masterSubscription.request(1)
        masterSubscriber.expectComplete()
      }
    }

    "not emit substreams if the parent stream is empty" in {

      Await.result(
        Source
          .empty[Int]
          .splitWhen(_ => true)
          .lift
          .mapAsync(1)(_.runWith(Sink.headOption))
          .grouped(10)
          .runWith(Sink.headOption),
        3.seconds) should ===(None) // rather tricky way of saying that no empty substream should be emitted (vs.  Some(None))

    }

    "work when first element is split-by" in {
      new SubstreamsSupport(1, elementCount = 3) {
        val s1 = StreamPuppet(getSubFlow().runWith(Sink.asPublisher(false)))

        s1.request(5)
        s1.expectNext(1)
        s1.expectNext(2)
        s1.expectNext(3)
        s1.expectComplete()

        masterSubscription.request(1)
        masterSubscriber.expectComplete()
      }
    }

    "support cancelling substreams" in {
      new SubstreamsSupport(splitWhen = 5, elementCount = 8) {
        val s1 = StreamPuppet(getSubFlow().runWith(Sink.asPublisher(false)))
        s1.cancel()
        val s2 = StreamPuppet(getSubFlow().runWith(Sink.asPublisher(false)))

        s2.request(4)
        s2.expectNext(5)
        s2.expectNext(6)
        s2.expectNext(7)
        s2.expectNext(8)
        s2.request(1)
        s2.expectComplete()

        masterSubscription.request(1)
        masterSubscriber.expectComplete()
      }
    }

    "support cancelling both master and substream" in {
      val inputs = TestPublisher.probe[Int]()

      val substream = TestSubscriber.probe[Int]()
      val masterStream = TestSubscriber.probe[Any]()

      Source
        .fromPublisher(inputs)
        .splitWhen(_ == 2)
        .lift
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .map(_.runWith(Sink.fromSubscriber(substream)))
        .runWith(Sink.fromSubscriber(masterStream))

      masterStream.request(1)
      inputs.sendNext(1)

      substream.cancel()

      masterStream.expectNext(NotUsed)
      masterStream.expectNoMessage(100.millis)
      masterStream.cancel()
      inputs.expectCancellation()

      val inputs2 = TestPublisher.probe[Int]()
      Source
        .fromPublisher(inputs2)
        .splitWhen(_ == 2)
        .lift
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .map(_.runWith(Sink.cancelled))
        .runWith(Sink.cancelled)

      inputs2.expectCancellation()

      val inputs3 = TestPublisher.probe[Int]()

      val masterStream3 = TestSubscriber.probe[Source[Int, Any]]()

      Source
        .fromPublisher(inputs3)
        .splitWhen(_ == 2)
        .lift
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .runWith(Sink.fromSubscriber(masterStream3))

      masterStream3.request(1)
      inputs3.sendNext(1)

      val src = masterStream3.expectNext()
      src.runWith(Sink.cancelled)

      masterStream3.request(1)
      inputs3.sendNext(2)
      val src2 = masterStream3.expectNext()
      val substream4 = TestSubscriber.probe[Int]()
      src2.runWith(Sink.fromSubscriber(substream4))

      substream4.requestNext(2)
      substream4.expectNoMessage(100.millis)
      masterStream3.expectNoMessage(100.millis)
      inputs3.expectRequest()
      inputs3.expectRequest()
      inputs3.expectNoMessage(100.millis)

      substream4.cancel()
      inputs3.expectNoMessage(100.millis)
      masterStream3.expectNoMessage(100.millis)

      masterStream3.cancel()
      inputs3.expectCancellation()

    }

    "support cancelling the master stream" in {
      new SubstreamsSupport(splitWhen = 5, elementCount = 8) {
        val s1 = StreamPuppet(getSubFlow().runWith(Sink.asPublisher(false)))
        masterSubscription.cancel()
        s1.request(4)
        s1.expectNext(1)
        s1.expectNext(2)
        s1.expectNext(3)
        s1.expectNext(4)
        s1.request(1)
        s1.expectComplete()
      }
    }

    "fail stream when splitWhen function throws" in {
      val publisherProbeProbe = TestPublisher.manualProbe[Int]()
      val exc = TE("test")
      val publisher = Source
        .fromPublisher(publisherProbeProbe)
        .splitWhen(elem => if (elem == 3) throw exc else elem % 3 == 0)
        .lift
        .runWith(Sink.asPublisher(false))
      val subscriber = TestSubscriber.manualProbe[Source[Int, NotUsed]]()
      publisher.subscribe(subscriber)

      val upstreamSubscription = publisherProbeProbe.expectSubscription()

      val downstreamSubscription = subscriber.expectSubscription()
      downstreamSubscription.request(100)

      upstreamSubscription.sendNext(1)

      val substream = subscriber.expectNext()
      val substreamPuppet = StreamPuppet(substream.runWith(Sink.asPublisher(false)))

      substreamPuppet.request(10)
      substreamPuppet.expectNext(1)

      upstreamSubscription.sendNext(2)
      substreamPuppet.expectNext(2)

      upstreamSubscription.sendNext(3)

      subscriber.expectError(exc)
      substreamPuppet.expectError(exc)
      upstreamSubscription.expectCancellation()
    }

    "work with single elem splits" in {
      Await.result(
        Source(1 to 100)
          .splitWhen(_ => true)
          .lift
          .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
          .mapAsync(1)(_.runWith(Sink.head)) // Please note that this line *also* implicitly asserts nonempty substreams
          .grouped(200)
          .runWith(Sink.head),
        3.second) should ===(1 to 100)
    }

    "fail substream if materialized twice" in {
      import system.dispatcher
      val stream =
        Source(1 to 5)
          // Need to drop to internal API to get a plain Source[Source[Int]] instead of a SubFlow.
          // `lift` doesn't cut here because it will prevent the behavior we'd like to see.
          // In fact, this test is somewhat useless, as a user cannot trigger double materialization using
          // the public splitWhen => SubFlow API.
          .via(Split.when(_ => true))
          .map { source =>
            // run twice, but make sure we return the result of the materialization that ran second
            source.runWith(Sink.ignore).flatMap(_ => source.runWith(Sink.ignore))
          }
          .toMat(TestSink[Future[Done]]())(Keep.right)
      val probe = stream.withAttributes(Attributes.inputBuffer(1, 1)).run()
      val future = probe.requestNext()
      val ex = the[IllegalStateException] thrownBy Await.result(future, 3.seconds)
      ex.getMessage should ===("Substream Source(SplitSource) cannot be materialized more than once")
      ex.getStackTrace.exists(_.getClassName contains "FlowSplitWhenSpec") shouldBe true
      probe.cancel()
    }

    "fail stream if substream not materialized in time" in {
      val testSource = Source.single(1).concat(Source.maybe).splitWhen(_ => true)
      val testStreamWithTightTimeout =
        testSource.lift
          .delay(1.second)
          .flatten
          .toMat(Sink.ignore)(Keep.right)
          .withAttributes(ActorAttributes
            .streamSubscriptionTimeout(500.milliseconds, StreamSubscriptionTimeoutTerminationMode.cancel))

      a[SubscriptionTimeoutException] mustBe thrownBy {
        Await.result(testStreamWithTightTimeout.run(), 3.seconds)
      }
    }

    "resume stream when splitWhen function throws" in {
      val publisherProbeProbe = TestPublisher.manualProbe[Int]()
      val exc = TE("test")
      val publisher = Source
        .fromPublisher(publisherProbeProbe)
        .splitWhen(elem => if (elem == 3) throw exc else elem % 3 == 0)
        .lift
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .runWith(Sink.asPublisher(false))
      val subscriber = TestSubscriber.manualProbe[Source[Int, NotUsed]]()
      publisher.subscribe(subscriber)

      val upstreamSubscription = publisherProbeProbe.expectSubscription()

      val downstreamSubscription = subscriber.expectSubscription()
      downstreamSubscription.request(100)

      upstreamSubscription.sendNext(1)

      val substream1 = subscriber.expectNext()
      val substreamPuppet1 = StreamPuppet(substream1.runWith(Sink.asPublisher(false)))

      substreamPuppet1.request(10)
      substreamPuppet1.expectNext(1)

      upstreamSubscription.sendNext(2)
      substreamPuppet1.expectNext(2)

      upstreamSubscription.sendNext(3)
      upstreamSubscription.sendNext(4)
      substreamPuppet1.expectNext(4) // note that 3 was dropped

      upstreamSubscription.sendNext(5)
      substreamPuppet1.expectNext(5)

      upstreamSubscription.sendNext(6)
      substreamPuppet1.expectComplete()
      val substream2 = subscriber.expectNext()
      val substreamPuppet2 = StreamPuppet(substream2.runWith(Sink.asPublisher(false)))
      substreamPuppet2.request(10)
      substreamPuppet2.expectNext(6)

      upstreamSubscription.sendComplete()
      subscriber.expectComplete()
      substreamPuppet2.expectComplete()
    }

    "complete after a child cancels before pulling and no later element matches" in {
      val master = TestSubscriber.probe[Source[Int, NotUsed]]()
      Source(List(1, 3))
        .via(Split.when[Int](_ == 2))
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .runWith(Sink.fromSubscriber(master))

      master.request(1)
      master.expectNext().runWith(Sink.cancelled)
      master.expectComplete()
    }

    "not let a cancelled child's subscription timer expire a pending successor" in {
      val config = ConfigFactory
        .parseString("pekko.scheduler.implementation = org.apache.pekko.testkit.ExplicitlyTriggeredScheduler")
        .withFallback(system.settings.config)
      val clockSystem = ActorSystem("split-when-subscription-clock", config)
      val timeout = 1.second
      try {
        val boundary = Promise[Unit]()
        val split = Split.when[Int] { elem =>
          if (elem == 2) {
            val _ = boundary.trySuccess(())
          }
          elem == 2
        }
        val master = TestSubscriber.probe[Source[Int, NotUsed]]()(clockSystem)
        Source(List(1, 2, 3))
          .via(split)
          .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider) and
            ActorAttributes.streamSubscriptionTimeout(timeout, StreamSubscriptionTimeoutTerminationMode.cancel))
          .runWith(Sink.fromSubscriber(master))(Materializer(clockSystem))

        master.request(1)
        master.expectNext().runWith(Sink.cancelled)(Materializer(clockSystem))
        Await.result(boundary.future, remainingOrDefault)
        clockSystem.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(timeout)
        master.request(1)
        val next = master.expectNext()
        Await.result(next.runWith(Sink.seq)(Materializer(clockSystem)), remainingOrDefault) shouldBe Seq(2, 3)
        master.expectComplete()
      } finally TestKit.shutdownActorSystem(clockSystem)
    }

    "pass along early cancellation" in {
      val up = TestPublisher.manualProbe[Int]()
      val down = TestSubscriber.manualProbe[Source[Int, NotUsed]]()

      val flowSubscriber = Source.asSubscriber[Int].splitWhen(_ % 3 == 0).lift.to(Sink.fromSubscriber(down)).run()

      val downstream = down.expectSubscription()
      downstream.cancel()
      up.subscribe(flowSubscriber)
      val upsub = up.expectSubscription()
      upsub.expectCancellation()
    }

    "support eager cancellation of master stream on cancelling substreams" in {
      new SubstreamsSupport(splitWhen = 5, elementCount = 8, Supervision.stoppingDecider) {
        val s1 = StreamPuppet(getSubFlow().runWith(Sink.asPublisher(false)))
        s1.cancel()
        masterSubscriber.expectComplete()
      }
    }

    "preserve substream order while executing substreams concurrently with concatSubstreams(parallelism)" in {
      val firstStarted = Promise[Done]()
      val secondStarted = Promise[Done]()
      val thirdStarted = Promise[Done]()
      val releaseFirst = Promise[Done]()

      val resultFuture = Source(List(1, 2, 10, 20, 100, 200))
        .splitWhen(n => n == 10 || n == 100)
        .fold(Vector.empty[Int])(_ :+ _)
        .mapAsync(1) { group =>
          group.head match {
            case 1 =>
              firstStarted.trySuccess(Done)
              releaseFirst.future.map(_ => group)(system.dispatcher)
            case 10 =>
              secondStarted.trySuccess(Done)
              Future.successful(group)
            case _ =>
              thirdStarted.trySuccess(Done)
              Future.successful(group)
          }
        }
        .concatSubstreams(3)
        .runWith(Sink.seq)

      Await.result(firstStarted.future, remainingOrDefault) shouldBe Done
      Await.result(secondStarted.future, remainingOrDefault) shouldBe Done
      Await.result(thirdStarted.future, remainingOrDefault) shouldBe Done

      releaseFirst.success(Done)

      Await.result(resultFuture, remainingOrDefault) shouldBe Seq(Vector(1, 2), Vector(10, 20), Vector(100, 200))
    }

    "preserve multi-element and empty substreams with concatSubstreams(parallelism) and reject invalid parallelism" in {
      // Consecutive/trailing zeros produce substreams `[0]` that become empty after `filter(_ != 0)`.
      for (parallelism <- List(1, 3)) {
        val result = Source(List(1, 2, 0, 0, 3, 4, 0, 5, 0))
          .splitWhen(_ == 0)
          .filter(_ != 0)
          .concatSubstreams(parallelism)
          .runWith(Sink.seq)

        Await.result(result, remainingOrDefault) shouldBe Seq(1, 2, 3, 4, 5)
      }

      for (invalid <- List(0, -1)) {
        an[IllegalArgumentException] mustBe thrownBy {
          Source.single(1).splitWhen(_ => false).concatSubstreams(invalid)
        }
      }
    }

    "not trigger substream subscription timeout under slow downstream with concatSubstreams(parallelism)" in {
      for (parallelism <- List(1, 2)) {
        // `fold` pulls through the split boundary so substream 2 is handed over and starts its
        // subscription timer while downstream pauses with no demand after receiving `Vector(1)`.
        val probe = Source(List(1, 2, 3))
          .splitWhen(_ => true)
          .fold(Vector.empty[Int])(_ :+ _)
          .concatSubstreams(parallelism)
          .toMat(TestSink[Vector[Int]]())(Keep.right)
          .withAttributes(ActorAttributes
            .streamSubscriptionTimeout(150.milliseconds, StreamSubscriptionTimeoutTerminationMode.cancel))
          .run()

        probe.request(1)
        probe.expectNext(Vector(1))
        probe.expectNoMessage(350.milliseconds)
        probe.request(2)
        probe.expectNext(Vector(2), Vector(3))
        probe.expectComplete()
      }
    }

  }

}
