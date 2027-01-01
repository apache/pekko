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

import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicInteger

import scala.annotation.tailrec
import scala.collection.mutable
import scala.concurrent.Await
import scala.concurrent.Promise
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.ActorSystem
import pekko.stream.Attributes._
import pekko.stream.Supervision.resumingDecider
import pekko.stream._
import pekko.stream.impl.SinkModule
import pekko.stream.impl.fusing.GraphStages.SimpleLinearGraphStage
import pekko.stream.impl.fusing.GroupBy
import pekko.stream.stage.{ GraphStageLogic, InHandler, OutHandler }
import pekko.stream.testkit.Utils._
import pekko.stream.testkit._
import pekko.stream.testkit.scaladsl.TestSink
import pekko.stream.testkit.scaladsl.TestSource
import pekko.testkit.ExplicitlyTriggeredScheduler
import pekko.testkit.TestLatch
import pekko.util.ByteString

import org.reactivestreams.Publisher

import org.scalatest.concurrent.PatienceConfiguration.Timeout

object FlowGroupBySpec {

  implicit class Lift[M](val f: SubFlow[Int, M, Source[Int, M]#Repr, RunnableGraph[M]]) extends AnyVal {
    def lift(key: Int => Int) =
      f.prefixAndTail(1).map(p => key(p._1.head) -> (Source.single(p._1.head) ++ p._2)).concatSubstreams
  }

}

class FlowGroupBySpec extends StreamSpec("""
    pekko.stream.materializer.initial-input-buffer-size = 2
    pekko.stream.materializer.max-input-buffer-size = 2
  """) {
  import FlowGroupBySpec._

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

  class SubstreamsSupport(groupCount: Int = 2, elementCount: Int = 6, maxSubstreams: Int = -1) {
    val source = Source(1 to elementCount).runWith(Sink.asPublisher(false))
    val max = if (maxSubstreams > 0) maxSubstreams else groupCount
    val groupStream =
      Source.fromPublisher(source).groupBy(max, _ % groupCount).lift(_ % groupCount).runWith(Sink.asPublisher(false))
    val masterSubscriber = TestSubscriber.manualProbe[(Int, Source[Int, ?])]()

    groupStream.subscribe(masterSubscriber)
    val masterSubscription = masterSubscriber.expectSubscription()

    def getSubFlow(expectedKey: Int): Source[Int, ?] = {
      masterSubscription.request(1)
      expectSubFlow(expectedKey)
    }

    def expectSubFlow(expectedKey: Int): Source[Int, ?] = {
      val (key, substream) = masterSubscriber.expectNext()
      key should be(expectedKey)
      substream
    }

  }

  def randomByteString(size: Int): ByteString = {
    val a = new Array[Byte](size)
    ThreadLocalRandom.current().nextBytes(a)
    ByteString(a)
  }

  private def onGroupLimit(directive: => Supervision.Directive): Attributes =
    ActorAttributes.supervisionStrategy {
      case _: TooManySubstreamsOpenException => directive
      case _                                 => Supervision.Stop
    }

  "groupBy" must {
    "work in the happy case" in {
      new SubstreamsSupport(groupCount = 2) {
        val s1 = StreamPuppet(getSubFlow(1).runWith(Sink.asPublisher(false)))
        masterSubscriber.expectNoMessage(100.millis)

        s1.expectNoMessage(100.millis)
        s1.request(1)
        s1.expectNext(1)
        s1.expectNoMessage(100.millis)

        val s2 = StreamPuppet(getSubFlow(0).runWith(Sink.asPublisher(false)))

        s2.expectNoMessage(100.millis)
        s2.request(2)
        s2.expectNext(2)

        // Important to request here on the OTHER stream because the buffer space is exactly one without the fanout box
        s1.request(1)
        s2.expectNext(4)

        s2.expectNoMessage(100.millis)

        s1.expectNext(3)

        s2.request(1)
        // Important to request here on the OTHER stream because the buffer space is exactly one without the fanout box
        s1.request(1)
        s2.expectNext(6)
        s2.expectComplete()

        s1.expectNext(5)
        s1.expectComplete()

        masterSubscription.request(1)
        masterSubscriber.expectComplete()
      }
    }

    "work in normal user scenario" in {
      Source(List("Aaa", "Abb", "Bcc", "Cdd", "Cee"))
        .groupBy(3, _.substring(0, 1))
        .grouped(10)
        .mergeSubstreams
        .grouped(10)
        .runWith(Sink.head)
        .futureValue(Timeout(3.seconds))
        .sortBy(_.head) should ===(List(List("Aaa", "Abb"), List("Bcc"), List("Cdd", "Cee")))
    }

    "fail when key function return null" in {
      val down = Source(List("Aaa", "Abb", "Bcc", "Cdd", "Cee"))
        .groupBy(3, e => if (e.startsWith("A")) null else e.substring(0, 1))
        .grouped(10)
        .mergeSubstreams
        .runWith(TestSink[Seq[String]]())
      down.request(1)
      val ex = down.expectError()
      ex.getMessage.indexOf("Key cannot be null") should not be -1
      ex.isInstanceOf[IllegalArgumentException] should be(true)
    }

    "accept cancellation of substreams" in {
      new SubstreamsSupport(groupCount = 2, maxSubstreams = 3) {
        StreamPuppet(getSubFlow(1).runWith(Sink.asPublisher(false))).cancel()

        val substream = StreamPuppet(getSubFlow(0).runWith(Sink.asPublisher(false)))
        substream.request(2)
        substream.expectNext(2)
        substream.expectNext(4)
        substream.expectNoMessage(100.millis)

        substream.request(2)
        substream.expectNext(6)
        substream.expectComplete()

        masterSubscription.request(1)
        masterSubscriber.expectComplete()
      }
    }

    "accept cancellation of master stream when not consumed anything" in {
      val publisherProbeProbe = TestPublisher.manualProbe[Int]()
      val publisher =
        Source.fromPublisher(publisherProbeProbe).groupBy(2, _ % 2).lift(_ % 2).runWith(Sink.asPublisher(false))
      val subscriber = TestSubscriber.manualProbe[(Int, Source[Int, ?])]()
      publisher.subscribe(subscriber)

      val upstreamSubscription = publisherProbeProbe.expectSubscription()
      val downstreamSubscription = subscriber.expectSubscription()
      downstreamSubscription.cancel()
      upstreamSubscription.expectCancellation()
    }

    "work with empty input stream" in {
      val publisher = Source(List.empty[Int]).groupBy(2, _ % 2).lift(_ % 2).runWith(Sink.asPublisher(false))
      val subscriber = TestSubscriber.manualProbe[(Int, Source[Int, ?])]()
      publisher.subscribe(subscriber)

      subscriber.expectSubscriptionAndComplete()
    }

    "abort on onError from upstream" in {
      val publisherProbeProbe = TestPublisher.manualProbe[Int]()
      val publisher =
        Source.fromPublisher(publisherProbeProbe).groupBy(2, _ % 2).lift(_ % 2).runWith(Sink.asPublisher(false))
      val subscriber = TestSubscriber.manualProbe[(Int, Source[Int, ?])]()
      publisher.subscribe(subscriber)

      val upstreamSubscription = publisherProbeProbe.expectSubscription()

      val downstreamSubscription = subscriber.expectSubscription()
      downstreamSubscription.request(100)

      val e = TE("test")
      upstreamSubscription.sendError(e)

      subscriber.expectError(e)
    }

    "abort on onError from upstream when substreams are running" in {
      val publisherProbeProbe = TestPublisher.manualProbe[Int]()
      val publisher =
        Source.fromPublisher(publisherProbeProbe).groupBy(2, _ % 2).lift(_ % 2).runWith(Sink.asPublisher(false))
      val subscriber = TestSubscriber.manualProbe[(Int, Source[Int, ?])]()
      publisher.subscribe(subscriber)

      val upstreamSubscription = publisherProbeProbe.expectSubscription()

      val downstreamSubscription = subscriber.expectSubscription()
      downstreamSubscription.request(100)

      upstreamSubscription.sendNext(1)

      val (_, substream) = subscriber.expectNext()
      val substreamPuppet = StreamPuppet(substream.runWith(Sink.asPublisher(false)))

      substreamPuppet.request(1)
      substreamPuppet.expectNext(1)

      val e = TE("test")
      upstreamSubscription.sendError(e)

      substreamPuppet.expectError(e)
      subscriber.expectError(e)

    }

    "fail stream when groupBy function throws" in {
      val publisherProbeProbe = TestPublisher.manualProbe[Int]()
      val exc = TE("test")
      val publisher = Source
        .fromPublisher(publisherProbeProbe)
        .groupBy(2, elem => if (elem == 2) throw exc else elem % 2)
        .lift(_ % 2)
        .runWith(Sink.asPublisher(false))
      val subscriber = TestSubscriber.manualProbe[(Int, Source[Int, NotUsed])]()
      publisher.subscribe(subscriber)

      val upstreamSubscription = publisherProbeProbe.expectSubscription()

      val downstreamSubscription = subscriber.expectSubscription()
      downstreamSubscription.request(100)

      upstreamSubscription.sendNext(1)

      val (_, substream) = subscriber.expectNext()
      val substreamPuppet = StreamPuppet(substream.runWith(Sink.asPublisher(false)))

      substreamPuppet.request(1)
      substreamPuppet.expectNext(1)

      upstreamSubscription.sendNext(2)

      subscriber.expectError(exc)
      substreamPuppet.expectError(exc)
      upstreamSubscription.expectCancellation()
    }

    "resume stream when groupBy function throws" in {
      val publisherProbeProbe = TestPublisher.manualProbe[Int]()
      val exc = TE("test")
      val publisher = Source
        .fromPublisher(publisherProbeProbe)
        .groupBy(2, elem => if (elem == 2) throw exc else elem % 2)
        .lift(_ % 2)
        .withAttributes(ActorAttributes.supervisionStrategy(resumingDecider))
        .runWith(Sink.asPublisher(false))
      val subscriber = TestSubscriber.manualProbe[(Int, Source[Int, NotUsed])]()
      publisher.subscribe(subscriber)

      val upstreamSubscription = publisherProbeProbe.expectSubscription()

      val downstreamSubscription = subscriber.expectSubscription()
      downstreamSubscription.request(100)

      upstreamSubscription.sendNext(1)

      val (_, substream1) = subscriber.expectNext()
      val substreamPuppet1 = StreamPuppet(substream1.runWith(Sink.asPublisher(false)))
      substreamPuppet1.request(10)
      substreamPuppet1.expectNext(1)

      upstreamSubscription.sendNext(2)
      upstreamSubscription.sendNext(4)

      val (_, substream2) = subscriber.expectNext()
      val substreamPuppet2 = StreamPuppet(substream2.runWith(Sink.asPublisher(false)))
      substreamPuppet2.request(10)
      substreamPuppet2.expectNext(4) // note that 2 was dropped

      upstreamSubscription.sendNext(3)
      substreamPuppet1.expectNext(3)

      upstreamSubscription.sendNext(6)
      substreamPuppet2.expectNext(6)

      upstreamSubscription.sendComplete()
      subscriber.expectComplete()
      substreamPuppet1.expectComplete()
      substreamPuppet2.expectComplete()
    }

    "pass along early cancellation" in {
      val up = TestPublisher.manualProbe[Int]()
      val down = TestSubscriber.manualProbe[(Int, Source[Int, NotUsed])]()

      val flowSubscriber = Source.asSubscriber[Int].groupBy(2, _ % 2).lift(_ % 2).to(Sink.fromSubscriber(down)).run()

      val downstream = down.expectSubscription()
      downstream.cancel()
      up.subscribe(flowSubscriber)
      val upsub = up.expectSubscription()
      upsub.expectCancellation()
    }

    "fail when exceeding maxSubstreams" in {
      val (up, down) =
        Flow[Int].groupBy(1, _ % 2).prefixAndTail(0).mergeSubstreams.runWith(TestSource[Int](), TestSink())

      down.request(2)

      up.sendNext(1)
      val first = down.expectNext()
      val s1 = StreamPuppet(first._2.runWith(Sink.asPublisher(false)))

      s1.request(1)
      s1.expectNext(1)

      up.sendNext(2)
      val ex = down.expectError()
      ex shouldBe a[TooManySubstreamsOpenException]
      ex.getMessage should include("too many substreams")
      s1.expectError(ex)
      up.expectCancellation()
    }

    "resume when exceeding maxSubstreams" in {
      val (up, down) = Flow[Int]
        .groupBy(0, identity)
        .mergeSubstreams
        .withAttributes(ActorAttributes.supervisionStrategy(resumingDecider))
        .runWith(TestSource[Int](), TestSink())

      down.request(1)

      up.sendNext(1)
      down.expectNoMessage(1.second)
      up.sendComplete()
      down.expectComplete()
    }

    "not limit the number of active substreams if maxSubstreams is -1" in {
      // No substream completes before upstream does.
      Source(1 to 2000)
        .concat(Source(1 to 2000))
        .groupBy(-1, identity)
        .fold(0)(_ + _)
        .mergeSubstreams
        .runWith(Sink.seq)
        .futureValue should contain theSameElementsAs (2 to 4000 by 2)
    }

    "not limit the number of closed substreams if maxSubstreams is -1" in {
      def firstTwoOfEachKey(allowClosedSubstreamRecreation: Boolean) =
        Source(1 to 2000)
          .mapConcat(key => List(key, key, key))
          .groupBy(-1, identity, allowClosedSubstreamRecreation)
          .take(2)
          .mergeSubstreams
          .runWith(Sink.seq)
          .futureValue

      firstTwoOfEachKey(false) should contain theSameElementsAs (1 to 2000).flatMap(key => List(key, key))
      firstTwoOfEachKey(true).toSet should ===((1 to 2000).toSet)
    }

    "reject a maxSubstreams below -1" in {
      an[IllegalArgumentException] should be thrownBy Flow[Int].groupBy(-2, identity)
      an[IllegalArgumentException] should be thrownBy Flow[Int].groupBy(Int.MinValue, identity, true)
    }

    // Characterize the current Restart branch separately from the documented Resume behavior.
    List(Supervision.Resume, Supervision.Restart).foreach { directive =>
      s"keep the active substream when exceeding maxSubstreams with $directive" in {
        val decisions = new AtomicInteger()
        val (up, groups) = Flow[String]
          .groupBy(1, _.head)
          .prefixAndTail(0)
          .mergeSubstreams
          .withAttributes(onGroupLimit {
            decisions.incrementAndGet()
            directive
          })
          .runWith(TestSource[String](), TestSink())

        groups.request(2)
        up.sendNext("A1")
        val a = groups.expectNext()._2.runWith(TestSink[String]())
        a.request(2).expectNext("A1")

        up.sendNext("B1")
        up.sendNext("A2")
        a.expectNext("A2")
        up.sendComplete()
        a.expectComplete()
        groups.expectComplete()
        decisions.get() shouldBe 1
      }
    }

    "still stop on a key function error when resuming only on the group limit" in {
      val error = TE("key failed")
      val (up, groups) = Flow[String]
        .groupBy(1, elem => if (elem == "bad") throw error else elem.head)
        .prefixAndTail(0)
        .mergeSubstreams
        .withAttributes(onGroupLimit(Supervision.Resume))
        .runWith(TestSource[String](), TestSink())

      groups.request(2)
      up.sendNext("A1")
      val a = groups.expectNext()._2.runWith(TestSink[String]())
      a.request(2).expectNext("A1")
      up.sendNext("bad")
      (groups.expectError() should be).theSameInstanceAs(error)
      (a.expectError() should be).theSameInstanceAs(error)
      up.expectCancellation()
    }

    "emit subscribe before completed" in {
      val futureGroupSource =
        Source.single(0).groupBy(1, _ => "all").prefixAndTail(0).map(_._2).concatSubstreams.runWith(Sink.head)
      val pub: Publisher[Int] = Await.result(futureGroupSource, 3.seconds).runWith(Sink.asPublisher(false))
      val probe = TestSubscriber.manualProbe[Int]()
      pub.subscribe(probe)
      val sub = probe.expectSubscription()
      sub.request(1)
      probe.expectNext(0)
      probe.expectComplete()

    }

    "work under fuzzing stress test" in {
      val publisherProbe = TestPublisher.manualProbe[ByteString]()
      val subscriber = TestSubscriber.manualProbe[ByteString]()

      val publisher = Source
        .fromPublisher[ByteString](publisherProbe)
        .groupBy(256, elem => elem.head)
        .map(_.reverse)
        .mergeSubstreams
        .groupBy(256, elem => elem.head)
        .map(_.reverse)
        .mergeSubstreams
        .runWith(Sink.asPublisher(false))
      publisher.subscribe(subscriber)

      val upstreamSubscription = publisherProbe.expectSubscription()
      val downstreamSubscription = subscriber.expectSubscription()

      downstreamSubscription.request(300)
      for (_ <- 1 to 300) {
        val byteString = randomByteString(10)
        upstreamSubscription.expectRequest()
        upstreamSubscription.sendNext(byteString)
        subscriber.expectNext() should ===(byteString)
      }
      upstreamSubscription.sendComplete()
    }

    "work if pull is exercised from both substream and main stream (#20829)" in {
      val upstream = TestPublisher.probe[Int]()
      val downstreamMaster = TestSubscriber.probe[Source[Int, NotUsed]]()

      Source
        .fromPublisher(upstream)
        .via(new GroupBy[Int, Boolean](2, elem => elem == 0))
        .runWith(Sink.fromSubscriber(downstreamMaster))

      val substream = TestSubscriber.probe[Int]()

      downstreamMaster.request(1)
      upstream.sendNext(1)
      downstreamMaster.expectNext().runWith(Sink.fromSubscriber(substream))

      // Read off first buffered element from subsource
      substream.request(1)
      substream.expectNext(1)

      // Both will attempt to pull upstream
      substream.request(1)
      substream.expectNoMessage(100.millis)
      downstreamMaster.request(1)
      downstreamMaster.expectNoMessage(100.millis)

      // Cleanup, not part of the actual test
      substream.cancel()
      downstreamMaster.cancel()
      upstream.sendComplete()
    }

    "work if pull is exercised from multiple substreams while downstream is backpressuring (#24353)" in {
      val upstream = TestPublisher.probe[Int]()
      val downstreamMaster = TestSubscriber.probe[Source[Int, NotUsed]]()

      Source
        .fromPublisher(upstream)
        .via(new GroupBy[Int, Int](10, elem => elem))
        .runWith(Sink.fromSubscriber(downstreamMaster))

      val substream1 = TestSubscriber.probe[Int]()
      downstreamMaster.request(1)
      upstream.sendNext(1)
      downstreamMaster.expectNext().runWith(Sink.fromSubscriber(substream1))

      val substream2 = TestSubscriber.probe[Int]()
      downstreamMaster.request(1)
      upstream.sendNext(2)
      downstreamMaster.expectNext().runWith(Sink.fromSubscriber(substream2))

      substream1.request(1)
      substream1.expectNext(1)
      substream2.request(1)
      substream2.expectNext(2)

      // Both substreams pull
      substream1.request(1)
      substream2.request(1)

      // Upstream sends new groups
      upstream.sendNext(3)
      upstream.sendNext(4)

      val substream3 = TestSubscriber.probe[Int]()
      val substream4 = TestSubscriber.probe[Int]()
      downstreamMaster.request(1)
      downstreamMaster.expectNext().runWith(Sink.fromSubscriber(substream3))
      downstreamMaster.request(1)
      downstreamMaster.expectNext().runWith(Sink.fromSubscriber(substream4))

      substream3.request(1)
      substream3.expectNext(3)
      substream4.request(1)
      substream4.expectNext(4)

      // Cleanup, not part of the actual test
      substream1.cancel()
      substream2.cancel()
      substream3.cancel()
      substream4.cancel()
      downstreamMaster.cancel()
      upstream.sendComplete()
    }

    "allow to recreate an already closed substream (#24758)" in {
      val (up, down) = Flow[Int]
        .groupBy(2, identity, true)
        .take(1) // close the substream after 1 element
        .mergeSubstreams
        .runWith(TestSource[Int](), TestSink())

      down.request(4)

      // Creates and closes substream "1"
      up.sendNext(1)
      down.expectNext(1)

      // Creates and closes substream "2"
      up.sendNext(2)
      down.expectNext(2)

      // Recreates and closes substream "1" twice
      up.sendNext(1)
      down.expectNext(1)
      up.sendNext(1)
      down.expectNext(1)

      // Cleanup, not part of the actual test
      up.sendComplete()
      down.expectComplete()
    }

    "drain every emitted group when upstream and the master outlet are closed" in {
      // The finite source completes with b1; take closes the outer stream after receiving the two groups.
      val master = Source(List("a1", "b1"))
        .via(new GroupBy[String, Char](2, _.head))
        .take(2)
        .runWith(TestSink())
      master.request(2)

      val a = master.expectNext()
      val b = master.expectNext()
      master.expectComplete()

      a.runWith(TestSink()).requestNext("a1").expectComplete()
      b.runWith(TestSink()).requestNext("b1").expectComplete()
    }

    for (maxSubstreams <- 2 to 3) {
      s"skip new keys after the master cancels (max substreams: $maxSubstreams)" in {
        val (upstream, master) = TestSource[String]()
          .via(new GroupBy[String, Char](maxSubstreams, _.head))
          .take(2)
          .toMat(TestSink())(Keep.both)
          .run()
        master.request(2)
        upstream.sendNext("a1").sendNext("b1")

        val a = master.expectNext().runWith(TestSink())
        val b = master.expectNext().runWith(TestSink())
        master.expectComplete()
        a.request(2).expectNext("a1")
        b.request(2).expectNext("b1")

        upstream.sendNext("c1").sendNext("a2")
        a.expectNext("a2")
        upstream.sendNext("b2")
        b.expectNext("b2")
        upstream.sendComplete()
        a.expectComplete()
        b.expectComplete()
      }
    }

    for (upstreamFinished <- List(false, true)) {
      s"discard a group waiting when the master cancels (upstream finished: $upstreamFinished)" in {
        val (upstream, master) = TestSource[String]()
          .via(new GroupBy[String, Char](2,
            elem => {
              if (elem == "b1") testActor ! elem
              elem.head
            }))
          .toMat(TestSink())(Keep.both)
          .run()
        master.request(1)
        upstream.sendNext("a1")
        val a = master.expectNext().runWith(TestSink())
        a.request(2).expectNext("a1")

        // a's outstanding demand reaches b1, but the master hasn't requested another group.
        upstream.sendNext("b1")
        expectMsg("b1")
        if (upstreamFinished) upstream.sendComplete()
        master.cancel()

        if (!upstreamFinished) {
          upstream.sendNext("a2")
          a.expectNext("a2")
          upstream.sendComplete()
        }
        a.expectComplete()
      }
    }

    "cancel upstream with the last emitted group's cause if the master has cancelled" in {
      val (upstream, master) = TestSource[Int]()
        .via(new GroupBy[Int, Int](1, identity))
        .take(1)
        .toMat(TestSink())(Keep.both)
        .run()
      master.request(1)
      upstream.sendNext(1)
      val group = master.expectNext()
      master.expectComplete()

      val cause = TE("last group failed")
      group.map[Int](_ => throw cause).runWith(TestSink()).request(1).expectError(cause)
      upstream.expectCancellationWithCause(cause)
    }

    "cancel if downstream has cancelled & all substreams cancel" in {
      val upstream = TestPublisher.probe[Int]()
      val downstreamMaster = TestSubscriber.probe[Source[Int, NotUsed]]()

      Source
        .fromPublisher(upstream)
        .via(new GroupBy[Int, Int](10, elem => elem))
        .runWith(Sink.fromSubscriber(downstreamMaster))

      val substream1 = TestSubscriber.probe[Int]()
      downstreamMaster.request(1)
      upstream.sendNext(1)
      downstreamMaster.expectNext().runWith(Sink.fromSubscriber(substream1))

      val substream2 = TestSubscriber.probe[Int]()
      downstreamMaster.request(1)
      upstream.sendNext(2)
      downstreamMaster.expectNext().runWith(Sink.fromSubscriber(substream2))

      // Cancel downstream
      downstreamMaster.cancel()

      // Both substreams still work
      substream1.request(1)
      substream1.expectNext(1)
      substream2.request(1)
      substream2.expectNext(2)

      // New keys are ignored
      upstream.sendNext(3)
      upstream.sendNext(4)

      // Cancel all substreams
      substream1.cancel()
      substream2.cancel()

      // Upstream gets cancelled
      upstream.expectCancellation()
    }

    "work with random demand" in {
      val probes = IndexedSeq.fill(100)(Promise[TestSubscriber.Probe[ByteString]]())

      final class ProbeSink(val attributes: Attributes, shape: SinkShape[ByteString])(implicit system: ActorSystem)
          extends SinkModule[ByteString, TestSubscriber.Probe[ByteString]](shape) {

        // materialized on demand by GroupBy so we need thread safety here
        val materializationCounter = new AtomicInteger(0)

        override def create(context: MaterializationContext) = {
          val index = materializationCounter.getAndIncrement()
          val promise = probes(index)
          val probe = TestSubscriber.probe[ByteString]()
          promise.success(probe)
          (probe, probe)
        }
        override def withAttributes(attr: Attributes): SinkModule[ByteString, TestSubscriber.Probe[ByteString]] =
          new ProbeSink(attr, amendShape(attr))
      }

      case class SubFlowState(probe: TestSubscriber.Probe[ByteString], hasDemand: Boolean, firstElement: ByteString)
      val map = mutable.Map.empty[Int, SubFlowState]
      var blockingNextElement: ByteString = null.asInstanceOf[ByteString]
      @tailrec
      def randomDemand(): Unit = {
        val nextIndex = ThreadLocalRandom.current().nextInt(0, map.size)
        val key = map.keySet.toIndexedSeq(nextIndex)
        if (!map(key).hasDemand) {
          val state = map(key)
          map.put(key, SubFlowState(state.probe, true, state.firstElement))

          state.probe.request(1)

          // need to verify elements that are first element in subFlow or is in nextElement buffer before
          // pushing next element from upstream
          if (state.firstElement != null) {
            state.probe.expectNext() should ===(state.firstElement)
            map.put(key, SubFlowState(state.probe, false, null))
            randomDemand()
          } else if (blockingNextElement != null && Math.abs(blockingNextElement.head % 100) == key) {
            state.probe.expectNext() should ===(blockingNextElement)
            blockingNextElement = null
            map.put(key, SubFlowState(state.probe, false, null))
            randomDemand()
          } else if (blockingNextElement != null) randomDemand()
        } else randomDemand()
      }

      val publisherProbe = TestPublisher.manualProbe[ByteString]()
      val runnable = Source
        .fromPublisher[ByteString](publisherProbe)
        .groupBy(100, elem => Math.abs(elem.head % 100))
        .to(Sink.fromGraph(new ProbeSink(none, SinkShape(Inlet("ProbeSink.in")))))

      runnable.withAttributes(Attributes.inputBuffer(1, 1)).run()

      val upstreamSubscription = publisherProbe.expectSubscription()

      var probeIndex = 0
      for (_ <- 1 to 400) {
        val byteString = randomByteString(10)
        val index = Math.abs(byteString.head % 100)

        upstreamSubscription.expectRequest()
        upstreamSubscription.sendNext(byteString)

        if (!map.contains(index)) {
          val probe: TestSubscriber.Probe[ByteString] = Await.result(probes(probeIndex).future, 300.millis)
          probeIndex += 1
          map.put(index, SubFlowState(probe, false, byteString))
          // stream automatically requests next element
        } else {
          val state = map(index)
          if (state.firstElement != null) { // first element in subFlow
            if (!state.hasDemand) blockingNextElement = byteString
            randomDemand()
          } else if (state.hasDemand) {
            if (blockingNextElement == null) {
              state.probe.expectNext() should ===(byteString)
              map.put(index, SubFlowState(state.probe, false, null))
              randomDemand()
            } else fail("INVALID CASE")
          } else {
            blockingNextElement = byteString
            randomDemand()
          }
        }
      }

      // complete has some try to feed downstream logic, we're not testing that here
      // we just want to kill all substreams so lets fail the stream instead
      upstreamSubscription.sendError(TE("killing this stream"))
      map.values.foreach { subFlowState =>
        // not all may have seen a subscription because random selection above
        subFlowState.probe.ensureSubscription()
        subFlowState.probe.expectError()

      }
    }

    "not block all substreams when one is blocked but has a buffer in front" in {
      case class Elem(id: Int, substream: Int, f: () => Any)
      val queue = Source
        .queue[Elem](3)
        .groupBy(2, _.substream)
        .buffer(2, OverflowStrategy.backpressure)
        .map { _.f() }
        .async
        .to(Sink.ignore)
        .run()

      val threeProcessed = Promise[Done]()
      val blockSubStream1 = TestLatch()
      List(Elem(1, 1,
        () => {
          // timeout just to not wait forever if something is wrong, not really relevant for test
          Await.result(blockSubStream1, 10.seconds)
          1
        }), Elem(2, 1, () => 2),
        Elem(3, 2,
          () => {
            threeProcessed.success(Done)
            3
          })).foreach(queue.offer)
      // two and three are processed as fast as possible, not blocked by substream 1 being clogged
      threeProcessed.future.futureValue should ===(Done)
      // let 1 pass so stream can complete
      blockSubStream1.open()
      queue.complete()
    }

    "should not fail when one sub stream completed" in {
      Source(1 to 10)
        .groupBy(2, _ % 2, allowClosedSubstreamRecreation = false)
        .take(2)
        .mergeSubstreams
        .fold(Set.empty[Int])((set, elem) => set + elem)
        .runWith(TestSink())
        .ensureSubscription()
        .request(10)
        .expectNext(Set(1, 2, 3, 4))
        .expectComplete()
    }

    "not throw tooManySubstreamsOpenException for element on closed substream" in {
      val publisher = TestPublisher.Probe[(Int, Boolean)]()
      val outProbe =
        Source.fromPublisher(publisher).groupBy(2, _._1).takeWhile(_._2 != false).mergeSubstreams.runWith(TestSink())
      outProbe.request(4)
      publisher.sendNext((1, true))
      outProbe.expectNext((1, true))
      publisher.sendNext((2, true))
      outProbe.expectNext((2, true))
      publisher.sendNext((2, false)) // substream 2 completed
      publisher.sendNext((2, false)) // should be dropped, not crash the stream
      publisher.sendNext((1, true))
      outProbe.expectNext((1, true))

      outProbe.cancel()
    }

  }

}

class GroupByParkedDemandSpec extends StreamSpec("""
    pekko.scheduler.implementation = "org.apache.pekko.testkit.ExplicitlyTriggeredScheduler"
    pekko.stream.materializer.subscription-timeout.timeout = 1 second
  """) {
  "groupBy with a timed-out subscription" must {
    "let the original substream drain its buffered element when it materializes late" in {
      val (upstream, master) = TestSource[String]()
        .via(new GroupBy[String, Char](2,
          elem => {
            if (elem == "a2") testActor ! elem
            elem.head
          }))
        .take(2)
        .toMat(TestSink())(Keep.both)
        .run()
      master.request(2)
      upstream.sendNext("a1").sendNext("b1")

      val a = master.expectNext()
      val b = master.expectNext().runWith(TestSink())
      master.expectComplete()
      b.request(2).expectNext("b1")
      upstream.sendNext("a2")
      expectMsg("a2")

      // Only a still has a subscription timer. Its second element is already parked.
      system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(1.second)
      val lateA = a.runWith(TestSink())
      lateA.request(2).expectNext("a1", "a2")

      upstream.sendNext("b2")
      b.expectNext("b2")
      upstream.sendComplete()
      lateA.expectComplete()
      b.expectComplete()
    }

    "complete a drained group without discarding the first element of its retired peer" in {
      val (up, master) = TestSource[String]()
        .via(new GroupBy[String, Char](2, _.head)).take(2).toMat(TestSink())(Keep.both).run()
      master.request(2)
      up.sendNext("a1").sendNext("b1")
      val a = master.expectNext()
      val b = master.expectNext().runWith(TestSink())
      master.expectComplete()

      b.request(2).expectNext("b1")
      system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(1.second)
      // A non-retired A would park a2 and prevent b2 from reaching B.
      up.sendNext("a2").sendNext("b2")
      b.expectNext("b2")
      up.sendComplete()
      b.expectComplete()
      a.runWith(TestSink()).request(2).expectNext("a1").expectComplete()
    }

    for (subscription <- List("after EOF", "before EOF without demand", "before EOF with one demand")) {
      s"complete a drained peer without discarding parked data ($subscription)" in {
        val (up, master) = TestSource[String]()
          .via(new GroupBy[String, Char](2,
            e => {
              if (e == "a2") testActor ! e
              e.head
            })).take(2).toMat(TestSink())(Keep.both).run()
        master.request(2)
        up.sendNext("a1").sendNext("b1")
        val a = master.expectNext()
        val b = master.expectNext().runWith(TestSink())
        master.expectComplete()
        b.request(2).expectNext("b1")
        up.sendNext("a2")
        expectMsg("a2")

        system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(1.second)
        val earlyA = if (subscription == "after EOF") None else Some(a.runWith(TestSink()).ensureSubscription())
        if (subscription == "before EOF with one demand") earlyA.get.request(1).expectNext("a1")
        up.sendComplete()
        b.expectComplete()

        val lateA = earlyA.getOrElse(a.runWith(TestSink())).request(2)
        if (subscription != "before EOF with one demand") lateA.expectNext("a1")
        lateA.expectNext("a2").expectComplete()
      }
    }

    for (materializeBeforeEof <- List(false, true)) {
      s"claim an accepted tail once when the subscriber takes one element (materialized before EOF: $materializeBeforeEof)" in {
        val (up, master) = TestSource[String]()
          .via(new GroupBy[String, Char](2,
            elem => {
              if (elem == "a2") testActor ! elem
              elem.head
            })).toMat(TestSink())(Keep.both).run()
        master.request(2)
        up.sendNext("a1").sendNext("b1")
        val a = master.expectNext()
        val b = master.expectNext().runWith(TestSink())
        b.request(2).expectNext("b1")
        up.sendNext("a2")
        expectMsg("a2")
        system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(1.second)

        val early = if (materializeBeforeEof) {
          // An async callback in the same island acknowledges startup without pulling the first element.
          val started = Promise[Unit]()
          val barrier = new SimpleLinearGraphStage[String] {
            override def createLogic(attributes: Attributes): GraphStageLogic =
              new GraphStageLogic(shape) with InHandler with OutHandler {
                override def preStart(): Unit = getAsyncCallback[Unit](_ => {
                  val _ = started.trySuccess(())
                }).invoke(())
                override def onPush(): Unit = push(out, grab(in))
                override def onPull(): Unit = pull(in)
                setHandlers(in, out, this)
              }
          }
          val sub = a.via(barrier).runWith(TestSink()).ensureSubscription()
          started.future.futureValue
          Some(sub)
        } else None

        up.sendComplete()
        b.expectComplete()
        master.expectComplete()
        val claimant = early.getOrElse(a.runWith(TestSink()))
        claimant.request(1).expectNext("a1")
        claimant.cancel()
        a.runWith(TestSink()).request(2).expectError() shouldBe an[IllegalStateException]
      }
    }

    "finish the master and deliver a retired group's accepted elements on later demand" in {
      val (up, master) = TestSource[String]()
        .via(new GroupBy[String, Char](2, _.head))
        .toMat(TestSink())(Keep.both).run()
      master.request(2)
      up.sendNext("a1").sendNext("b1")
      val a = master.expectNext()
      val b = master.expectNext().runWith(TestSink())
      b.request(2).expectNext("b1")
      up.sendComplete()
      // The drained peer observes EOF before the timer is advanced.
      b.expectComplete()
      system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(1.second)
      master.expectComplete()
      a.runWith(TestSink()).request(1).expectNext("a1").expectComplete()
      a.runWith(TestSink()).request(1).expectError() shouldBe an[IllegalStateException]
    }

    "propagate the master's cancellation cause if the remaining group retires" in {
      val (up, master) = TestSource[String]()
        .via(new GroupBy[String, Char](2, _.head)).toMat(TestSink())(Keep.both).run()
      master.request(1)
      up.sendNext("a1")
      master.expectNext()
      val cause = TE("master cancelled")
      master.cancel(cause)
      system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(1.second)
      up.expectCancellationWithCause(cause)
    }

    "cancel upstream when the last published group's subscription window ends after master cancellation" in {
      val (up, master) = TestSource[String]()
        .via(new GroupBy[String, Char](2, _.head))
        .take(1)
        .toMat(TestSink())(Keep.both).run()
      master.request(1)
      up.sendNext("a1")
      master.expectNext()
      master.expectComplete()
      system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(1.second)
      up.expectCancellation()
    }

    "still finish when every group was already retired before EOF" in {
      val (up, master) = TestSource[String]()
        .via(new GroupBy[String, Char](2,
          e => {
            if (e == "a3") testActor ! e
            e.head
          })).toMat(TestSink())(Keep.both).run()
      master.request(2)
      up.sendNext("a1")
      val a = master.expectNext()
      system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(1.second)
      // Reaching a3 on the real stage proves it skipped a2 for the retired key.
      up.sendNext("a2").sendNext("a3")
      expectMsg("a3")
      up.sendComplete()
      master.expectComplete()
      a.runWith(TestSink()).request(2).expectNext("a1").expectComplete()
    }

    "unblock active peers when a timed-out unmaterialized substream owns a parked element" in {
      val (up, master) = TestSource[String]()
        .via(new GroupBy[String, Char](2,
          e => {
            if (e == "a2") testActor ! e
            e.head
          })).take(2).toMat(TestSink())(Keep.both).run()
      master.request(2)
      up.sendNext("a1").sendNext("b1")
      val _ = master.expectNext() // abandoned unmaterialized substream a
      val b = master.expectNext().runWith(TestSink())
      master.expectComplete()
      b.request(2).expectNext("b1")
      up.sendNext("a2")
      expectMsg("a2")

      // Timing out a must detach its parked element and resume pulling upstream for active peer b.
      system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(1.second)
      up.sendNext("b2")
      b.expectNext("b2")
      up.sendComplete()
      b.expectComplete()
    }

    "complete a retired substream after draining buffered elements without pulling upstream" in {
      val (up, master) = TestSource[String]()
        .via(new GroupBy[String, Char](2,
          e => {
            if (e == "a2") testActor ! e
            e.head
          })).take(2).toMat(TestSink())(Keep.both).run()
      master.request(2)
      up.sendNext("a1").sendNext("b1")
      val a = master.expectNext()
      val b = master.expectNext().runWith(TestSink())
      master.expectComplete()
      b.request(1).expectNext("b1")
      // Park a2 for a while b has one pending pull.
      b.request(1)
      up.sendNext("a2")
      expectMsg("a2")
      system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(1.second)
      up.sendNext("b2")
      b.expectNext("b2")
      // Now master is closed, b has 0 demand, and upstream is still open.
      // Materializing retired a with extra demand must drain ["a1", "a2"] and complete without pulling upstream.
      val retiredA = a.runWith(TestSink())
      retiredA.request(5).expectNext("a1", "a2").expectComplete()
      up.expectNoMessage(100.millis)
      b.cancel()
      up.expectCancellation()
    }

    "complete retired substreams normally when downstream cancels with failure after upstream EOF" in {
      val (up, master) = TestSource[String]()
        .via(new GroupBy[String, Char](2, _.head)).toMat(TestSink())(Keep.both).run()
      master.request(2)
      up.sendNext("a1").sendNext("b1")
      val a = master.expectNext()
      val b = master.expectNext().runWith(TestSink())
      // Pull b1 so b cancels its subscription timer, then park b2 so GroupBy stays alive across EOF.
      b.request(1).expectNext("b1")
      master.request(1)
      up.sendNext("b2")
      system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(1.second)
      up.sendComplete()
      // GroupBy is still running with isClosed(in) == true while b holds parked b2.
      master.cancel(TE("master failure"))
      b.cancel(TE("peer failure"))
      // Retired substream a must still deliver its accepted element and complete normally.
      a.runWith(TestSink()).request(2).expectNext("a1").expectComplete()
    }

    "continue pulling upstream for open master demand after an active substream satisfies its demand" in {
      val (up, master) = TestSource[String]()
        .via(new GroupBy[String, Char](2, _.head)).toMat(TestSink())(Keep.both).run()
      master.request(2)
      up.sendNext("a1")
      val a = master.expectNext().runWith(TestSink())
      a.request(2)
      a.expectNext("a1")
      // Delivering a2 drops waitingSubstreamPulls to 0 while master still has demand for a second substream.
      up.sendNext("a2")
      a.expectNext("a2")
      up.sendNext("b1")
      val b = master.expectNext().runWith(TestSink())
      b.request(1).expectNext("b1")
      up.sendComplete()
      a.expectComplete()
      b.expectComplete()
      master.expectComplete()
    }
  }
}
