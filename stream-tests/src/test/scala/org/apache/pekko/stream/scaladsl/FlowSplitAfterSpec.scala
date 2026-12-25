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

import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.Await
import scala.concurrent.Promise
import scala.concurrent.duration._

import org.apache.pekko
import pekko.NotUsed
import pekko.stream.StreamSubscriptionTimeoutTerminationMode
import pekko.stream.Supervision.{ Decider, resumingDecider }
import pekko.stream._
import pekko.stream.impl.SubscriptionTimeoutException
import pekko.stream.impl.fusing.Split
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.Utils._

import org.reactivestreams.Publisher

object FlowSplitAfterSpec {

  implicit class Lift[M](val f: SubFlow[Int, M, Source[Int, M]#Repr, RunnableGraph[M]]) extends AnyVal {
    def lift = f.prefixAndTail(0).map(_._2).concatSubstreams
  }

}

class FlowSplitAfterSpec extends StreamSpec("""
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

  class SubstreamsSupport(splitAfter: Int = 3,
      elementCount: Int = 6,
      decider: Decider = Supervision.resumingDecider) {

    val source = Source(1 to elementCount)
    val groupStream = source
      .splitAfter(_ == splitAfter)
      .lift
      .withAttributes(ActorAttributes.supervisionStrategy(decider))
      .runWith(Sink.asPublisher(false))
    val masterSubscriber = TestSubscriber.manualProbe[Source[Int, ?]]()

    groupStream.subscribe(masterSubscriber)
    val masterSubscription = masterSubscriber.expectSubscription()

    def expectSubFlow(): Source[Int, ?] = {
      masterSubscription.request(1)
      expectSubPublisher()
    }

    def expectSubPublisher(): Source[Int, ?] = {
      val substream = masterSubscriber.expectNext()
      substream
    }

  }

  "splitAfter" must {

    "work in the happy case" in {
      new SubstreamsSupport(3, elementCount = 5) {
        val s1 = StreamPuppet(expectSubFlow().runWith(Sink.asPublisher(false)))
        masterSubscriber.expectNoMessage(100.millis)

        s1.request(2)
        s1.expectNext(1)
        s1.expectNext(2)
        s1.request(1)
        s1.expectNext(3)
        s1.request(1)
        s1.expectComplete()

        val s2 = StreamPuppet(expectSubFlow().runWith(Sink.asPublisher(false)))

        s2.request(2)
        s2.expectNext(4)
        s2.expectNext(5)
        s2.expectComplete()

        masterSubscription.request(1)
        masterSubscriber.expectComplete()
      }
    }

    "work when first element is split-by" in {
      new SubstreamsSupport(splitAfter = 1, elementCount = 3) {
        val s1 = StreamPuppet(expectSubFlow().runWith(Sink.asPublisher(false)))
        masterSubscriber.expectNoMessage(100.millis)

        s1.request(3)
        s1.expectNext(1)
        s1.expectComplete()

        val s2 = StreamPuppet(expectSubFlow().runWith(Sink.asPublisher(false)))

        s2.request(3)
        s2.expectNext(2)
        s2.expectNext(3)
        s2.expectComplete()

        masterSubscription.request(1)
        masterSubscriber.expectComplete()
      }
    }

    "work with single elem splits" in {
      Await.result(
        Source(1 to 10)
          .splitAfter(_ => true)
          .lift
          .mapAsync(1)(_.runWith(Sink.head)) // Please note that this line *also* implicitly asserts nonempty substreams
          .grouped(10)
          .runWith(Sink.head),
        3.second) should ===(1 to 10)
    }

    "keep consecutive split elements in nonempty ordered substreams" in {
      val groups = Source(List(1, 2, 4, 5))
        .splitAfter(_ % 2 == 0)
        .fold(Vector.empty[Int])(_ :+ _)
        .concatSubstreams
        .runWith(Sink.seq)

      Await.result(groups, 3.seconds) shouldBe Seq(Seq(1, 2), Seq(4), Seq(5))
    }

    "finish the first group without evaluating another element after the master takes one group" in {
      val evaluated = new AtomicInteger
      val (terminated, first) = Source(List(1, 2, 3, 4))
        .watchTermination(Keep.right)
        .via(Split.after[Int] { elem =>
          val _ = evaluated.incrementAndGet()
          elem % 2 == 0
        })
        .toMat(Sink.head)(Keep.both)
        .run()

      val group = Await.result(first, remainingOrDefault)
      Await.result(group.runWith(Sink.seq), remainingOrDefault) shouldBe Seq(1, 2)
      // Wait for the upstream side of Split to terminate before checking the predicate calls.
      Await.result(terminated, remainingOrDefault) shouldBe pekko.Done
      evaluated.get() shouldBe 2
    }

    "not start an empty substream when completion follows a single split element" in {
      val groups = Source.unfold(false) {
        case false => Some((true, 2))
        case true  => None
      }.splitAfter(_ => true)
        .fold(Vector.empty[Int])(_ :+ _)
        .concatSubstreams
        .runWith(Sink.seq)

      Await.result(groups, 3.seconds) shouldBe Seq(Seq(2))
    }

    "allow the next group after a substream cancels without pulling" in {
      val boundary = Promise[Unit]()
      val timeout = 150.millis
      val split = Split.after[Int] { elem =>
        if (elem == 2) {
          val _ = boundary.trySuccess(())
        }
        elem == 2
      }
      val master = TestSubscriber.probe[Source[Int, NotUsed]]()
      Source(List(1, 2, 3))
        .via(split)
        .withAttributes(ActorAttributes.supervisionStrategy(resumingDecider) and
          ActorAttributes.streamSubscriptionTimeout(timeout, StreamSubscriptionTimeoutTerminationMode.cancel))
        .runWith(Sink.fromSubscriber(master))

      master.request(1)
      master.expectNext().runWith(Sink.cancelled)
      Await.result(boundary.future, 3.seconds)
      master.expectNoMessage(timeout * 3)
      master.request(1)
      Await.result(master.expectNext().runWith(Sink.seq), 3.seconds) shouldBe Seq(3)
      master.expectComplete()
    }

    "complete after a child cancels before pulling and no later element matches" in {
      val master = TestSubscriber.probe[Source[Int, NotUsed]]()
      Source(List(1, 3))
        .via(Split.after[Int](_ == 2))
        .withAttributes(ActorAttributes.supervisionStrategy(resumingDecider))
        .runWith(Sink.fromSubscriber(master))

      master.request(1)
      master.expectNext().runWith(Sink.cancelled)
      master.expectComplete()
    }

    "support cancelling substreams" in {
      new SubstreamsSupport(splitAfter = 5, elementCount = 8) {
        val s1 = StreamPuppet(expectSubFlow().runWith(Sink.asPublisher(false)))
        s1.cancel()
        val s2 = StreamPuppet(expectSubFlow().runWith(Sink.asPublisher(false)))

        s2.request(4)
        s2.expectNext(6)
        s2.expectNext(7)
        s2.expectNext(8)
        s2.expectComplete()

        masterSubscription.request(1)
        masterSubscriber.expectComplete()
      }
    }

    "support cancelling the master stream" in {
      new SubstreamsSupport(splitAfter = 5, elementCount = 8) {
        val s1 = StreamPuppet(expectSubFlow().runWith(Sink.asPublisher(false)))
        masterSubscription.cancel()
        s1.request(5)
        s1.expectNext(1)
        s1.expectNext(2)
        s1.expectNext(3)
        s1.expectNext(4)
        s1.expectNext(5)
        s1.request(1)
        s1.expectComplete()
      }
    }

    "fail stream when splitAfter function throws" in {
      val publisherProbeProbe = TestPublisher.manualProbe[Int]()
      val exc = TE("test")
      val publisher = Source
        .fromPublisher(publisherProbeProbe)
        .splitAfter(elem => if (elem == 3) throw exc else elem % 3 == 0)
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

    "resume stream when splitAfter function throws" in {
      val publisherProbeProbe = TestPublisher.manualProbe[Int]()
      val exc = TE("test")
      val publisher = Source
        .fromPublisher(publisherProbeProbe)
        .splitAfter(elem => if (elem == 3) throw exc else elem % 3 == 0)
        .lift
        .withAttributes(ActorAttributes.supervisionStrategy(resumingDecider))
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
      substreamPuppet1.expectNext(6)
      substreamPuppet1.expectComplete()
      upstreamSubscription.sendNext(7)
      val substream2 = subscriber.expectNext()
      val substreamPuppet2 = StreamPuppet(substream2.runWith(Sink.asPublisher(false)))
      substreamPuppet2.request(10)
      substreamPuppet2.expectNext(7)

      upstreamSubscription.sendComplete()
      subscriber.expectComplete()
      substreamPuppet2.expectComplete()
    }

    for ((position, input, expected) <- List(
        ("at stream start", Vector(-1, -2, 1, 2, 3, 4), Vector(Vector(1, 2, 3), Vector(4))),
        ("after a completed substream", Vector(1, 2, 3, -1, 4, 5, 6, 7),
          Vector(Vector(1, 2, 3), Vector(4, 5, 6), Vector(7))),
        ("at the end after a split", Vector(1, 2, 3, -1), Vector(Vector(1, 2, 3))))) {
      s"resume without opening an empty substream when the predicate throws $position" in {
        val failure = TE("unclassifiable element")
        val resumed = new AtomicInteger
        val decider: Decider = {
          case cause if cause eq failure =>
            val _ = resumed.incrementAndGet()
            Supervision.Resume
          case _ => Supervision.Stop
        }

        val groups = Source(input)
          .splitAfter(n => if (n < 0) throw failure else n % 3 == 0)
          .fold(Vector.empty[Int])(_ :+ _)
          .concatSubstreams
          .withAttributes(ActorAttributes.supervisionStrategy(decider))
          .runWith(Sink.seq)

        Await.result(groups, 3.seconds) shouldBe expected
        resumed.get() shouldBe input.count(_ < 0)
      }
    }

    "stop with the original predicate exception on the first element by default" in {
      val failure = TE("unclassifiable first element")
      val result = Source(1 to 2)
        .splitAfter(n => if (n == 1) throw failure else false)
        .concatSubstreams
        .runWith(Sink.seq)

      (intercept[TE](Await.result(result, 3.seconds)) should be).theSameInstanceAs(failure)
    }

    "pass along early cancellation" in {
      val up = TestPublisher.manualProbe[Int]()
      val down = TestSubscriber.manualProbe[Source[Int, NotUsed]]()

      val flowSubscriber = Source.asSubscriber[Int].splitAfter(_ % 3 == 0).lift.to(Sink.fromSubscriber(down)).run()

      val downstream = down.expectSubscription()
      downstream.cancel()
      up.subscribe(flowSubscriber)
      val upsub = up.expectSubscription()
      upsub.expectCancellation()
    }

    "support eager cancellation of master stream on cancelling substreams" in {
      new SubstreamsSupport(splitAfter = 5, elementCount = 8, Supervision.stoppingDecider) {
        val s1 = StreamPuppet(expectSubFlow().runWith(Sink.asPublisher(false)))
        s1.cancel()
        masterSubscriber.expectComplete()
      }
    }

    "work when last element is split-by" in {
      new SubstreamsSupport(splitAfter = 3, elementCount = 3) {
        val s1 = StreamPuppet(expectSubFlow().runWith(Sink.asPublisher(false)))
        masterSubscriber.expectNoMessage(100.millis)

        s1.request(3)
        s1.expectNext(1)
        s1.expectNext(2)
        s1.expectNext(3)
        s1.expectComplete()

        masterSubscription.request(1)
        masterSubscriber.expectComplete()
      }
    }

    "fail stream if substream not materialized in time" in {
      val testSource = Source.single(1).concat(Source.maybe).splitAfter(_ => true)
      val streamWithTightTimeout =
        testSource.lift
          .delay(1.second)
          .flatten
          .toMat(Sink.ignore)(Keep.right)
          .withAttributes(ActorAttributes
            .streamSubscriptionTimeout(500.milliseconds, StreamSubscriptionTimeoutTerminationMode.cancel))

      a[SubscriptionTimeoutException] mustBe thrownBy {
        Await.result(streamWithTightTimeout.run(), 3.seconds)
      }
    }

    "preserve substream order while executing substreams concurrently with concatSubstreams(parallelism)" in {
      val firstStarted = Promise[pekko.Done]()
      val secondStarted = Promise[pekko.Done]()
      val releaseFirst = Promise[pekko.Done]()

      val resultFuture = Source(List("a", "b", ".", "c", "."))
        .splitAfter(_ == ".")
        .fold(Vector.empty[String])(_ :+ _)
        .mapAsync(1) { group =>
          if (group.head == "a") {
            firstStarted.trySuccess(pekko.Done)
            releaseFirst.future.map(_ => group)(system.dispatcher)
          } else {
            secondStarted.trySuccess(pekko.Done)
            scala.concurrent.Future.successful(group)
          }
        }
        .concatSubstreams(2)
        .runWith(Sink.seq)

      Await.result(firstStarted.future, remainingOrDefault) shouldBe pekko.Done
      Await.result(secondStarted.future, remainingOrDefault) shouldBe pekko.Done
      releaseFirst.success(pekko.Done)

      Await.result(resultFuture, remainingOrDefault) shouldBe Seq(Vector("a", "b", "."), Vector("c", "."))
    }

  }

}
