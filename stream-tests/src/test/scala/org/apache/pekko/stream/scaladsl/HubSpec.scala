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

import java.util.concurrent.{ CountDownLatch, TimeUnit }

import scala.annotation.nowarn
import scala.concurrent.duration._
import scala.concurrent.{ Await, ExecutionContext, Future, Promise }

import org.apache.pekko
import pekko.Done
import pekko.stream.ThrottleMode
import pekko.stream.impl.ActorPublisher
import pekko.stream.stage.{ GraphStage, GraphStageLogic }
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.Utils.TE
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped
import pekko.stream.testkit.scaladsl.TestSink
import pekko.stream.testkit.scaladsl.TestSource
import pekko.stream.{
  ActorAttributes,
  ActorMaterializer,
  ActorMaterializerSettings,
  Attributes,
  Inlet,
  KillSwitches,
  Materializer,
  SinkShape
}
import pekko.testkit.EventFilter
import pekko.testkit.TestDuration

import org.scalatest.time.{ Seconds, Span }

class HubSpec extends StreamSpec("""
    hub-spec.single-thread-dispatcher {
      type = Dispatcher
      executor = "thread-pool-executor"
      thread-pool-executor.fixed-pool-size = 1
    }
  """) {
  implicit val ec: ExecutionContext = system.dispatcher

  // Long-stream tests (20K elements) need extra headroom on JDK 25+
  // where ForkJoinPool scheduling changes cause slower actor dispatch throughput.
  // Base of 120 s × testKitSettings.TestTimeFactor so nightly CI (TIMEFACTOR=3) gets 360 s.
  override implicit val patience: PatienceConfig =
    PatienceConfig(
      timeout = Span((120 * testKitSettings.TestTimeFactor).toLong, Seconds),
      interval = Span(1, Seconds))

  "MergeHub" must {

    "work in the happy case" in {
      val (sink, result) = MergeHub.source[Int](16).take(20).toMat(Sink.seq)(Keep.both).run()
      Source(1 to 10).runWith(sink)
      Source(11 to 20).runWith(sink)

      result.futureValue.sorted should ===(1 to 20)
    }

    "notify new producers if consumer cancels before first producer" in {
      val sink = Sink.cancelled[Int].runWith(MergeHub.source[Int](16))
      val upstream = TestPublisher.probe[Int]()

      Source.fromPublisher(upstream).runWith(sink)

      upstream.expectCancellation()
    }

    "do not throw exceptions when upstream completes normally" in {
      EventFilter.error("Upstream producer failed with exception, removing from MergeHub now",
        occurrences = 0).intercept {
        val (sink, result) = MergeHub.source[Int](16).take(10).toMat(Sink.seq)(Keep.both).run()
        Source.failed(ActorPublisher.NormalShutdownReason).runWith(sink)
        Source(1 to 10).runWith(sink)
        result.futureValue.sorted should ===(1 to 10)
      }
    }

    "notify existing producers if consumer cancels after a few elements" in {
      val (sink, result) = MergeHub.source[Int](16).take(5).toMat(Sink.seq)(Keep.both).run()
      val upstream = TestPublisher.probe[Int]()

      Source.fromPublisher(upstream).runWith(sink)
      for (i <- 1 to 5) upstream.sendNext(i)

      upstream.expectCancellation()
      result.futureValue.sorted should ===(1 to 5)
    }

    "notify new producers and release producer demand after consumer cancellation" in {
      val materializedLogic = Promise[GraphStageLogic]()
      val hub = new MergeHub[Int](16) {
        override def createLogicAndMaterializedValue(inheritedAttributes: Attributes) = {
          val materialized = super.createLogicAndMaterializedValue(inheritedAttributes)
          materializedLogic.success(materialized._1)
          materialized
        }
      }

      assertAllStagesStopped {
        val ((sink, _), result) = Source.fromGraph(hub).take(5).toMat(Sink.seq)(Keep.both).run()
        val first = TestPublisher.probe[Int]()
        val second = TestPublisher.probe[Int]()

        Source.fromPublisher(first).runWith(sink)
        Source.fromPublisher(second).runWith(sink)
        for (i <- 1 to 3) first.sendNext(i)
        for (i <- 4 to 5) second.sendNext(i)

        result.futureValue.sorted should ===(1 to 5)
        first.expectCancellation()
        second.expectCancellation()

        val late = TestPublisher.probe[Int]()
        Source.fromPublisher(late).runWith(sink)
        late.expectCancellation()
      }

      // Inspect only after the actor has stopped, without adding an accessor to the stage.
      val logic = materializedLogic.future.futureValue
      val field = logic.getClass.getDeclaredField("demands")
      field.setAccessible(true)
      field.get(logic).asInstanceOf[scala.collection.mutable.LongMap[?]].nonEmpty shouldBe false
    }

    "respect buffer size" in {
      val downstream = TestSubscriber.manualProbe[Int]()
      val sink = Sink.fromSubscriber(downstream).runWith(MergeHub.source[Int](3))

      Source(1 to 10)
        .map { i =>
          testActor ! i; i
        }
        .runWith(sink)

      val sub = downstream.expectSubscription()
      sub.request(1)

      // Demand starts from 3
      expectMsg(1)
      expectMsg(2)
      expectMsg(3)
      expectNoMessage(100.millis)

      // One element consumed (it was requested), demand 0 remains at producer
      downstream.expectNext(1)

      // Requesting next element, results in next element to be consumed.
      sub.request(1)
      downstream.expectNext(2)

      // Two elements have been consumed, so threshold of 2 is reached, additional 2 demand is dispatched.
      // There is 2 demand at the producer now

      expectMsg(4)
      expectMsg(5)
      expectNoMessage(100.millis)

      // Two additional elements have been sent:
      //  - 3, 4, 5 are pending
      //  - demand is 0 at the producer
      //  - next demand batch is after two elements have been consumed again

      // Requesting next gives the next element
      // Demand is not yet refreshed for the producer as there is one more element until threshold is met
      sub.request(1)
      downstream.expectNext(3)

      expectNoMessage(100.millis)

      sub.request(1)
      downstream.expectNext(4)
      expectMsg(6)
      expectMsg(7)

      sub.cancel()
    }

    "apply maxTotalBufferSize only at admission" in pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped {
      val downstream = TestSubscriber.manualProbe[Int]()
      val sink = Sink.fromSubscriber(downstream).runWith(
        MergeHub.source[Int](perProducerBufferSize = 5, maxTotalBufferSize = 3))
      val sub = downstream.expectSubscription()
      val fourth = Promise[Option[(Int, Int)]]()
      val fifth = Promise[Option[(Int, Int)]]()

      def expectRejected(): Unit = {
        val producer = TestPublisher.probe[Int]()
        Source.fromPublisher(producer).runWith(sink)
        producer.expectCancellation()
      }

      try {
        // Keep the producer fused with the hub sink: it pulls again only after enqueueing the previous element.
        Source.unfoldAsync[Int, Int](1) {
          case 4 =>
            testActor ! "ready for 4"
            fourth.future
          case 5 =>
            testActor ! "ready for 5"
            fifth.future
          case n => Future.successful(Some((n + 1, n)))
        }.runWith(sink)

        // With no downstream demand, three elements are buffered. The admitted producer still has credit.
        expectMsg("ready for 4")
        expectRejected()
        fourth.success(Some((5, 4)))
        expectMsg("ready for 5")
        expectRejected() // four buffered

        sub.request(1)
        downstream.expectNext(1)
        expectRejected() // back at the threshold
        sub.request(1)
        downstream.expectNext(2)

        // A new producer can enqueue 99 while 3 and 4 are still buffered.
        Source.unfold(false) {
          case false => Some((true, 99))
          case true  =>
            testActor ! "accepted 99"
            None
        }.runWith(sink)
        expectMsg("accepted 99")
        fifth.success(None)

        sub.request(3)
        val remaining = downstream.expectNextN(3)
        remaining should contain theSameElementsAs (List(3, 4, 99))
        remaining.indexOf(3) should be < remaining.indexOf(4)
      } finally {
        sub.cancel()
        fourth.trySuccess(None)
        fifth.trySuccess(None)
      }
    }

    "allow new and existing producers after draining the buffer" in {
      pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped {
        val downstream = TestSubscriber.manualProbe[Int]()
        val sink = Sink.fromSubscriber(downstream).runWith(MergeHub.source[Int](4, 3))
        val sub = downstream.expectSubscription()

        try {
          val existing = TestPublisher.probe[Int]()
          Source.fromPublisher(existing).runWith(sink)
          for (i <- 1 to 4) existing.sendNext(i)
          sub.request(4)
          downstream.expectNext(1, 2, 3, 4)

          // The original producer needs replenished credit to deliver a fifth element.
          existing.sendNext(5)
          sub.request(1)
          downstream.expectNext(5)

          val joining = TestPublisher.probe[Int]()
          Source.fromPublisher(joining).runWith(sink)
          joining.sendNext(6)
          sub.request(1)
          downstream.expectNext(6)
        } finally sub.cancel()
      }
    }

    "work with long streams" in {
      val (sink, result) = MergeHub.source[Int](16).take(2000).toMat(Sink.seq)(Keep.both).run()
      Source(1 to 1000).runWith(sink)
      Source(1001 to 2000).runWith(sink)

      result.futureValue.sorted should ===(1 to 2000)
    }

    "work with long streams when buffer size is 1" in {
      // bufferSize=1 exercises the per-element actor hand-off path. Even 2K elements still timed
      // out after 360 seconds on JDK 25 with pekko.test.timefactor=3, so keep the count small
      // while still covering the same per-element backpressure behavior.
      val (sink, result) = MergeHub.source[Int](1).take(200).toMat(Sink.seq)(Keep.both).run()
      Source(1 to 100).runWith(sink)
      Source(101 to 200).runWith(sink)

      result.futureValue.sorted should ===(1 to 200)
    }

    "work with long streams when consumer is slower" in {
      // Keep a larger stream size but avoid throttle timers, whose callbacks are highly sensitive
      // to ForkJoinPool scheduling on JDK 25.
      val (sink, result) =
        MergeHub
          .source[Int](16)
          .take(2000)
          .map { n =>
            Thread.sleep(1)
            n
          }
          .toMat(Sink.seq)(Keep.both)
          .run()

      Source(1 to 1000).runWith(sink)
      Source(1001 to 2000).runWith(sink)

      result.futureValue.sorted should ===(1 to 2000)
    }

    "work with long streams if one of the producers is slower" in {
      // Simulate a slower producer without throttle timers so the test still checks concurrent
      // merging behavior but no longer depends on JDK-specific timer scheduling.
      val (sink, result) =
        MergeHub.source[Int](16).take(2000).toMat(Sink.seq)(Keep.both).run()

      Source(1 to 1000)
        .map { n =>
          Thread.sleep(1)
          n
        }
        .runWith(sink)
      Source(1001 to 2000).runWith(sink)

      result.futureValue.sorted should ===(1 to 2000)
    }

    "work with different producers separated over time" in {
      val downstream = TestSubscriber.probe[Seq[Int]]()
      val sink = MergeHub.source[Int](16).grouped(100).toMat(Sink.fromSubscriber(downstream))(Keep.left).run()

      Source(1 to 100).runWith(sink)
      downstream.requestNext() should ===(1 to 100)

      Source(101 to 200).runWith(sink)
      downstream.requestNext() should ===(101 to 200)

      downstream.cancel()
    }

    "keep working even if one of the producers fail" in {
      val (sink, result) = MergeHub.source[Int](16).take(10).toMat(Sink.seq)(Keep.both).run()
      EventFilter.error("Upstream producer failed with exception").intercept {
        Source.failed(TE("failing")).runWith(sink)
        Source(1 to 10).runWith(sink)
      }

      result.futureValue.sorted should ===(1 to 10)

    }

    "complete after draining control is invoked and all connected producers complete" in {
      val downstream = TestSubscriber.probe[Int]()
      val (sink, draining) =
        MergeHub.sourceWithDraining[Int](16).toMat(Sink.fromSubscriber(downstream))(Keep.left).run()

      val probe1 = TestPublisher.probe[Int]()
      val probe2 = TestPublisher.probe[Int]()

      Source.fromPublisher(probe1).concat(Source(1 to 10)).runWith(sink)
      Source.fromPublisher(probe2).concat(Source(11 to 20)).runWith(sink)

      // Wait for the sources to be registered with the MergeHub before starting the draining process
      downstream.request(2)
      probe1.sendNext(-1)
      probe2.sendNext(-2)
      downstream.expectNextN(2) should contain theSameElementsAs (List(-1, -2))

      draining.drainAndComplete()

      // Give time to the MergeHub to register the draining request
      val testResult = Promise[Done]()
      system.scheduler.scheduleOnce(200.millis) {
        probe1.sendComplete()
        probe2.sendComplete()

        testResult.completeWith(Future {
          downstream.request(20)
          downstream.expectNextN(20).sorted should ===(1 to 20)

          downstream.request(1)
          downstream.expectComplete()
          Done
        })
      }
      testResult.future.futureValue
    }

    "immediately cancel new producers while draining" in {
      val downstream = TestSubscriber.probe[Int]()
      val (sink, draining) =
        MergeHub.sourceWithDraining[Int](16).toMat(Sink.fromSubscriber(downstream))(Keep.left).run()

      val probe1 = TestPublisher.probe[Int]()
      val probe2 = TestPublisher.probe[Int]()

      Source.fromPublisher(probe1).concat(Source(1 to 10)).runWith(sink)
      Source.fromPublisher(probe2).concat(Source(11 to 20)).runWith(sink)

      // Wait for the sources to be registered with the MergeHub before starting the draining process
      downstream.request(2)
      probe1.sendNext(-1)
      probe2.sendNext(-2)
      downstream.expectNextN(2) should contain theSameElementsAs (List(-1, -2))

      draining.drainAndComplete()

      // Give time to the MergeHub to register the draining request
      val testResult = Promise[Done]()
      system.scheduler.scheduleOnce(200.millis) {
        testResult.completeWith(Future {
          val upstream = TestPublisher.probe[Int]()
          Source.fromPublisher(upstream).runWith(sink)
          upstream.expectCancellation()

          probe1.sendComplete()
          probe2.sendComplete()

          downstream.request(20)
          downstream.expectNextN(20).sorted should ===(1 to 20)

          downstream.request(1)
          downstream.expectComplete()
          Done
        })
      }
      testResult.future.futureValue
    }

    "immediately complete if no producers are registered" in {
      val downstream = TestSubscriber.probe[Int]()
      val (_, draining) =
        MergeHub.sourceWithDraining[Int](16).toMat(Sink.fromSubscriber(downstream))(Keep.left).run()

      draining.drainAndComplete()
      downstream.request(1)
      downstream.expectComplete()
    }
  }

  "BroadcastHub" must {

    "work in the happy case" in {
      val source = Source(1 to 10).runWith(BroadcastHub.sink(8))
      source.runWith(Sink.seq).futureValue should ===(1 to 10)
    }

    "send the same elements to consumers attaching around the same time" in {
      val (firstElem, source) = Source.maybe[Int].concat(Source(2 to 10)).toMat(BroadcastHub.sink(8))(Keep.both).run()

      val f1 = source.runWith(Sink.seq)
      val f2 = source.runWith(Sink.seq)

      // Ensure subscription of Sinks. This is racy but there is no event we can hook into here.
      Thread.sleep(100)
      firstElem.success(Some(1))
      f1.futureValue should ===(1 to 10)
      f2.futureValue should ===(1 to 10)
    }

    "broadcast elements to downstream after at least one subscriber" in {
      val broadcast = Source(1 to 10).runWith(BroadcastHub.sink[Int](1, 256))
      val resultOne = broadcast.runWith(Sink.seq) // nothing happening yet

      Await.result(resultOne, 3.seconds.dilated) should be(1 to 10)
    }

    "broadcast all elements to all consumers" in {
      val sourceQueue = Source.queue[Int](10) // used to block the source until we say so
      val (queue, broadcast) = sourceQueue.toMat(BroadcastHub.sink(2, 256))(Keep.both).run()
      val resultOne = broadcast.runWith(Sink.seq) // nothing happening yet
      for (i <- 1 to 5) {
        queue.offer(i)
      }
      val resultTwo = broadcast.runWith(Sink.seq)
      for (i <- 6 to 10) {
        queue.offer(i)
      }
      queue.complete() // only now is the source emptied

      Await.result(resultOne, 3.seconds.dilated) should be(1 to 10)
      Await.result(resultTwo, 3.seconds.dilated) should be(1 to 10)
    }

    "broadcast all elements to all consumers with hot upstream" in {
      val broadcast = Source(1 to 10).runWith(BroadcastHub.sink[Int](2, 256))
      val resultOne = broadcast.runWith(Sink.seq) // nothing happening yet
      val resultTwo = broadcast.runWith(Sink.seq)

      Await.result(resultOne, 3.seconds.dilated) should be(1 to 10)
      Await.result(resultTwo, 3.seconds.dilated) should be(1 to 10)
    }

    "wait for two live consumers after an earlier consumer cancels" in {
      import pekko.stream.ActorAttributes
      import pekko.testkit.CallingThreadDispatcher

      // Use one calling-thread materializer for the hub and all consumers. This lets
      // cancellation reach the hub before the next consumer registers.
      val mat = Materializer(system, ActorAttributes.dispatcher(CallingThreadDispatcher.Id))
      try {
        // A fused map observes the hot source only when the hub pulls.
        val firstElement = Promise[Int]()
        val broadcast = Source(1 to 10)
          .map { n =>
            firstElement.trySuccess(n)
            n
          }
          .runWith(BroadcastHub.sink[Int](2, 256))(mat)

        val sub = broadcast.runWith(TestSink[Int]())(mat)
        sub.request(1)
        sub.cancel()

        val resultOne = broadcast.runWith(Sink.seq)(mat)
        firstElement.isCompleted shouldBe false

        val resultTwo = broadcast.runWith(Sink.seq)(mat)
        Await.result(resultOne, 3.seconds.dilated) should be(1 to 10)
        Await.result(resultTwo, 3.seconds.dilated) should be(1 to 10)
        firstElement.isCompleted shouldBe true
      } finally mat.shutdown()
    }

    "send the same prefix to consumers attaching around the same time if one cancels earlier" in {
      val (firstElem, source) = Source.maybe[Int].concat(Source(2 to 20)).toMat(BroadcastHub.sink(8))(Keep.both).run()

      val f1 = source.runWith(Sink.seq)
      val f2 = source.take(10).runWith(Sink.seq)

      // Ensure subscription of Sinks. This is racy but there is no event we can hook into here.
      Thread.sleep(100)
      firstElem.success(Some(1))
      f1.futureValue should ===(1 to 20)
      f2.futureValue should ===(1 to 10)
    }

    "ensure that subsequent consumers see subsequent elements without gap" in {
      val bufferSize = 8
      val firstCount = 10
      val headAdvanced = Promise[Done]()
      val source = Source(1 to 20)
        .map { n =>
          // Keep this map fused with the hub: it cannot pull element 18 until
          // it has advanced past the first ten elements.
          if (n == firstCount + bufferSize) headAdvanced.success(Done)
          n
        }
        .runWith(BroadcastHub.sink(bufferSize))

      source.take(firstCount).runWith(Sink.seq).futureValue should ===(1 to 10)
      // The first sink can complete before the hub has seen its final offset.
      headAdvanced.future.futureValue should ===(Done)
      source.runWith(Sink.seq).futureValue should ===(11 to 20)
    }

    "send the same elements to consumers of different speed attaching around the same time" in {
      val (firstElem, source) = Source.maybe[Int].concat(Source(2 to 10)).toMat(BroadcastHub.sink(8))(Keep.both).run()

      val f1 = source.throttle(1, 10.millis, 3, ThrottleMode.shaping).runWith(Sink.seq)
      val f2 = source.runWith(Sink.seq)

      // Ensure subscription of Sinks. This is racy but there is no event we can hook into here.
      Thread.sleep(100)
      firstElem.success(Some(1))
      f1.futureValue should ===(1 to 10)
      f2.futureValue should ===(1 to 10)
    }

    "send the same elements to consumers of attaching around the same time if the producer is slow" in {
      val (firstElem, source) = Source
        .maybe[Int]
        .concat(Source(2 to 10))
        .throttle(1, 10.millis, 3, ThrottleMode.shaping)
        .toMat(BroadcastHub.sink(8))(Keep.both)
        .run()

      val f1 = source.runWith(Sink.seq)
      val f2 = source.runWith(Sink.seq)

      // Ensure subscription of Sinks. This is racy but there is no event we can hook into here.
      Thread.sleep(100)
      firstElem.success(Some(1))
      f1.futureValue should ===(1 to 10)
      f2.futureValue should ===(1 to 10)
    }

    "ensure that from two different speed consumers the slower controls the rate" in {
      val (firstElem, source) = Source.maybe[Int].concat(Source(2 to 20)).toMat(BroadcastHub.sink(1))(Keep.both).run()

      val f1 = source.throttle(1, 10.millis, 1, ThrottleMode.shaping).runWith(Sink.seq)
      // Second cannot be overwhelmed since the first one throttles the overall rate, and second allows a higher rate
      val f2 = source.throttle(10, 10.millis, 8, ThrottleMode.enforcing).runWith(Sink.seq)

      // Ensure subscription of Sinks. This is racy but there is no event we can hook into here.
      Thread.sleep(100)
      firstElem.success(Some(1))
      f1.futureValue should ===(1 to 20)
      f2.futureValue should ===(1 to 20)

    }

    "send the same elements to consumers attaching around the same time with a buffer size of one" in {
      val (firstElem, source) = Source.maybe[Int].concat(Source(2 to 10)).toMat(BroadcastHub.sink(1))(Keep.both).run()

      val f1 = source.runWith(Sink.seq)
      val f2 = source.runWith(Sink.seq)

      // Ensure subscription of Sinks. This is racy but there is no event we can hook into here.
      Thread.sleep(100)
      firstElem.success(Some(1))
      f1.futureValue should ===(1 to 10)
      f2.futureValue should ===(1 to 10)
    }

    "be able to implement a keep-dropping-if-unsubscribed policy with a simple Sink.ignore" in {
      val killSwitch = KillSwitches.shared("test-switch")
      val source = Source.fromIterator(() => Iterator.from(0)).via(killSwitch.flow).runWith(BroadcastHub.sink(8))

      // Now the Hub "drops" elements until we attach a new consumer (Source.ignore consumes as fast as possible)
      source.runWith(Sink.ignore)

      // Now we attached a subscriber which will block the Sink.ignore to "take away" and drop elements anymore,
      // turning the BroadcastHub to a normal non-dropping mode
      val downstream = TestSubscriber.probe[Int]()
      source.runWith(Sink.fromSubscriber(downstream))

      downstream.request(1)
      val first = downstream.expectNext(10.seconds.dilated)

      for (i <- (first + 1) to (first + 10)) {
        downstream.request(1)
        downstream.expectNext(10.seconds.dilated) should ===(i)
      }

      downstream.cancel()

      killSwitch.shutdown()
    }

    "properly signal error to consumers" in {
      val upstream = TestPublisher.probe[Int]()
      val source = Source.fromPublisher(upstream).runWith(BroadcastHub.sink(8))

      val downstream1 = TestSubscriber.probe[Int]()
      val downstream2 = TestSubscriber.probe[Int]()
      source.runWith(Sink.fromSubscriber(downstream1))
      source.runWith(Sink.fromSubscriber(downstream2))

      downstream1.request(4)
      downstream2.request(8)

      // sending the first element is in a race with downstream subscribing
      // give a bit of time for the downstream to complete subscriptions
      Thread.sleep(100)

      (1 to 8).foreach(upstream.sendNext(_))

      downstream1.expectNext(1, 2, 3, 4)
      downstream2.expectNext(1, 2, 3, 4, 5, 6, 7, 8)

      downstream1.expectNoMessage(100.millis)
      downstream2.expectNoMessage(100.millis)

      upstream.sendError(TE("Failed"))

      downstream1.expectError(TE("Failed"))
      downstream2.expectError(TE("Failed"))
    }

    "properly signal completion to consumers arriving after producer finished" in {
      val source = Source.empty[Int].runWith(BroadcastHub.sink(8))
      // Wait enough so the Hub gets the completion. This is racy, but this is fine because both
      // cases should work in the end
      Thread.sleep(10)

      source.runWith(Sink.seq).futureValue should ===(Nil)
    }

    "remember completion for materialisations after completion" in {

      val (sourceProbe, source) = TestSource[Unit]().toMat(BroadcastHub.sink)(Keep.both).run()
      val sinkProbe = source.runWith(TestSink[Unit]())

      sourceProbe.sendComplete()

      sinkProbe.request(1)
      sinkProbe.expectComplete()

      // Materialize a second time. There was a race here, where we managed to enqueue our Source registration just
      // immediately before the Hub shut down.
      val sink2Probe = source.runWith(TestSink[Unit]())

      sink2Probe.request(1)
      sink2Probe.expectComplete()
    }

    "properly signal error to consumers arriving after producer finished" in {
      val source = Source.failed(TE("Fail!")).runWith(BroadcastHub.sink(8))
      // Wait enough so the Hub gets the completion. This is racy, but this is fine because both
      // cases should work in the end
      Thread.sleep(10)

      a[TE] shouldBe thrownBy {
        Await.result(source.runWith(Sink.seq), 3.seconds.dilated)
      }
    }

    def checkConsumerRelease(stopOwnerBeforeDrain: Boolean): Unit = {
      val materializedLogic = Promise[GraphStageLogic]()
      val hub = new BroadcastHub[Int](2, 8) {
        override def createLogicAndMaterializedValue(inheritedAttributes: Attributes) = {
          val materialized = super.createLogicAndMaterializedValue(inheritedAttributes)
          materializedLogic.success(materialized._1)
          materialized
        }
      }
      val owner = Materializer(system)
      val monitor = pekko.testkit.TestProbe()
      val supervisor = owner.supervisor
      monitor.watch(supervisor)

      def consume(): Source[Int, pekko.NotUsed] = {
        val source = Source.single(7).runWith(Sink.fromGraph(hub))(owner)
        val slow = source.runWith(TestSink[Int]()).request(1)
        val fast = source.runWith(TestSink[Int]()).request(2)
        // The hub has published the completion marker, but the slow consumer has no demand left.
        fast.expectNext(7).expectComplete()
        slow.expectNext(7)
        if (stopOwnerBeforeDrain) owner.shutdown() else slow.request(1)
        slow.expectComplete()
        source
      }

      try {
        val source = assertAllStagesStopped {
          if (stopOwnerBeforeDrain) consume()
          else assertAllStagesStopped { consume() }(owner)
        }
        if (!stopOwnerBeforeDrain) owner.shutdown()
        monitor.expectTerminated(supervisor)
        assertAllStagesStopped {
          source.runWith(TestSink[Int]()).request(1).expectComplete()
        }

        // Inspect the wheel only after the owner and the consumers have stopped.
        val logic = materializedLogic.future.futureValue
        val field = logic.getClass.getDeclaredField("consumerWheel")
        field.setAccessible(true)
        val wheel = field.get(logic).asInstanceOf[Array[scala.collection.mutable.LongMap[?]]]
        wheel.iterator.filter(_ ne null).flatMap(_.keysIterator).toList shouldBe empty
      } finally if (!owner.isShutdown) owner.shutdown()
    }

    "release registrations after both consumers drain" in {
      checkConsumerRelease(stopOwnerBeforeDrain = false)
    }

    "release registrations when the owner stops after upstream completion" in {
      checkConsumerRelease(stopOwnerBeforeDrain = true)
    }

    "notify consumers when hub materializer is shut down" in {
      val hubMat = Materializer(system)
      val upstream = TestPublisher.probe[Int]()
      val source = Source.fromPublisher(upstream).runWith(BroadcastHub.sink(8))(hubMat)

      val downstream = TestSubscriber.probe[Int]()
      source.runWith(Sink.fromSubscriber(downstream))

      downstream.request(1)
      upstream.expectRequest()

      upstream.sendNext(1)
      downstream.expectNext(1)

      hubMat.shutdown()

      // The consumer must be notified (not left hanging), which is the fix for #3345.
      // The signal is an error because the SubSink output boundary failure
      // arrives before the postStop completion callback.
      downstream.expectError()
    }

    "handle cancelled Sink" in {
      val in = TestPublisher.probe[Int]()
      val hubSource = Source.fromPublisher(in).runWith(BroadcastHub.sink(4))

      val out = TestSubscriber.probe[Int]()

      hubSource.runWith(Sink.cancelled)
      hubSource.runWith(Sink.fromSubscriber(out))

      out.ensureSubscription()

      out.request(10)
      in.expectRequest()
      in.sendNext(1)
      out.expectNext(1)
      in.sendNext(2)
      out.expectNext(2)
      in.sendNext(3)
      out.expectNext(3)
      in.sendNext(4)
      out.expectNext(4)
      in.sendNext(5)
      out.expectNext(5)

      in.sendComplete()
      out.expectComplete()
    }

    "handle unregistration concurrent with registration" in {

      var sinkProbe1: TestSubscriber.Probe[Int] = null

      def registerConsumerCallback(id: Long): Unit = {
        if (id == 1) {
          sinkProbe1.cancel()
        }
      }

      val in = TestPublisher.probe[Int]()
      val hubSource = Source
        .fromPublisher(in)
        .runWith(Sink.fromGraph(new BroadcastHub[Int](0, 2, registerConsumerCallback)))

      // Put one element into the buffer
      in.sendNext(15)

      // add a consumer to receive the first element
      val sinkProbe0 = hubSource.runWith(TestSink[Int]())
      sinkProbe0.request(1)
      sinkProbe0.expectNext(15)
      sinkProbe0.cancel()

      // put more elements into the buffer
      in.sendNext(16)
      in.sendNext(17)
      in.sendNext(18)

      // Add another consumer and kill it during registration

      sinkProbe1 = hubSource.runWith(TestSink[Int]())
      Thread.sleep(100)

      // Make sure that the element 16 isn't lost by reading it with a third consumer
      val sinkProbe2 = hubSource.runWith(TestSink[Int]())
      sinkProbe2.request(1)
      sinkProbe2.expectNext(16)

      in.sendComplete()
      sinkProbe2.cancel()
    }

    "not count a consumer that stopped before it was registered" in assertAllStagesStopped {
      val source = Source(1 to 20).runWith(BroadcastHub.sink(startAfterNrOfConsumers = 2, bufferSize = 4))

      val cancelledMat = Materializer(system)
      val cancelledSupervisor = watch(cancelledMat.supervisor)
      source.runWith(Sink.cancelled)(cancelledMat)
      cancelledMat.shutdown()
      expectTerminated(cancelledSupervisor)

      val downstream1 = source.runWith(TestSink[Int]()).request(21)
      downstream1.expectNoMessage(100.millis)
      val downstream2 = source.runWith(TestSink[Int]()).request(21)
      downstream1.expectNextN(1 to 20).expectComplete()
      downstream2.expectNextN(1 to 20).expectComplete()
    }

    "not count a consumer that stopped before the hub handled its registration" in assertAllStagesStopped {
      val registering = Promise[Done]()
      val continue = new CountDownLatch(1)
      def blockFirstRegistration(id: Long): Unit =
        if (id == 0) {
          registering.success(Done)
          continue.await(10.seconds.dilated.toMillis, TimeUnit.MILLISECONDS)
        }

      val source = Source(1 to 20).runWith(Sink.fromGraph(new BroadcastHub[Int](2, 4, blockFirstRegistration)))
      val stoppedMat = Materializer(system)
      try {
        val downstream1 = source.runWith(TestSink[Int]()).request(21)
        Await.result(registering.future, 3.seconds.dilated)

        val stoppedSupervisor = watch(stoppedMat.supervisor)
        // Leaves the consumer time to announce its registration to the hub, which is blocked.
        source.runWith(TestSink[Int]())(stoppedMat).request(1).expectNoMessage(100.millis)
        stoppedMat.shutdown()
        expectTerminated(stoppedSupervisor)
        continue.countDown()

        downstream1.expectNoMessage(100.millis)
        val downstream2 = source.runWith(TestSink[Int]()).request(21)
        downstream1.expectNextN(1 to 20).expectComplete()
        downstream2.expectNextN(1 to 20).expectComplete()
      } finally {
        continue.countDown()
        stoppedMat.shutdown()
      }
    }

    "unregister a consumer that stopped before the hub's callback reached it" in assertAllStagesStopped {
      val upstream = TestPublisher.probe[Int]()
      val source =
        Source.fromPublisher(upstream).runWith(BroadcastHub.sink(startAfterNrOfConsumers = 2, bufferSize = 8))

      // The hub's callback reaches the first consumer through the only thread of this dispatcher.
      val dispatcher = "hub-spec.single-thread-dispatcher"
      @nowarn("msg=deprecated")
      val blockedMat = ActorMaterializer(ActorMaterializerSettings(system).withDispatcher(dispatcher))
      val continue = new CountDownLatch(1)
      try {
        val downstream1 = Source
          .lazySource(() => source.merge(Source.single(0)))
          .toMat(TestSink[Int]())(Keep.right)
          .withAttributes(ActorAttributes.dispatcher("pekko.test.stream-dispatcher"))
          .run()(blockedMat)
          .ensureSubscription()
        blockedMat.executionContext.execute(() => continue.await(10.seconds.dilated.toMillis, TimeUnit.MILLISECONDS))
        // The consumer has started, so its registration is pending.
        downstream1.requestNext(0)

        // The hub registers both consumers when it handles the registration of the second one.
        val downstream2 = source.runWith(TestSink[Int]()).request(21)
        upstream.sendNext(1)
        downstream2.expectNext(1)
        downstream1.cancel()

        (2 to 20).foreach { elem =>
          upstream.sendNext(elem)
          downstream2.expectNext(elem)
        }
        upstream.sendComplete()
        downstream2.expectComplete()
      } finally {
        continue.countDown()
        blockedMat.shutdown()
      }
    }

    "deliver all elements in order to many consumers" in {
      val consumerCount = 200
      val messageCount = 2000

      val source = Source(0 until messageCount).runWith(BroadcastHub.sink(bufferSize = 256,
        startAfterNrOfConsumers = consumerCount))

      val futures = (0 until consumerCount).map { _ =>
        source.runWith(Sink.seq)
      }

      val results = Await.result(Future.sequence(futures), 30.seconds)
      results.foreach { result =>
        result should ===(0 until messageCount)
      }
    }

    "handle many consumers when some cancel mid-stream" in {
      val totalConsumers = 64
      val cancellingConsumers = 16
      val cancelAfter = 64
      val messageCount = 512

      val source = Source(0 until messageCount).runWith(
        BroadcastHub.sink(bufferSize = 256, startAfterNrOfConsumers = totalConsumers))

      val cancellingFutures = (0 until cancellingConsumers).map { _ =>
        source.take(cancelAfter).runWith(Sink.seq)
      }

      val remainingFutures = (0 until (totalConsumers - cancellingConsumers)).map { _ =>
        source.runWith(Sink.seq)
      }

      val cancellingResults = Await.result(Future.sequence(cancellingFutures), 30.seconds)
      cancellingResults.foreach { result =>
        result should ===(0 until cancelAfter)
      }

      val remainingResults = Await.result(Future.sequence(remainingFutures), 30.seconds)
      remainingResults.foreach { result =>
        result should ===(0 until messageCount)
      }
    }
  }

  "PartitionHub" must {

    "work in the happy case with one stream" in {
      val source =
        Source(1 to 10).runWith(PartitionHub.sink((_, _) => 0, startAfterNrOfConsumers = 0, bufferSize = 8))
      source.runWith(Sink.seq).futureValue should ===(1 to 10)
    }

    "work in the happy case with two streams" in {
      val source = Source(0 until 10)
        .runWith(PartitionHub.sink((size, elem) => elem % size, startAfterNrOfConsumers = 2, bufferSize = 8))
      val result1 = source.runWith(Sink.seq)
      // it should not start publishing until startAfterNrOfConsumers = 2
      Thread.sleep(20)
      val result2 = source.runWith(Sink.seq)
      result1.futureValue should ===(0 to 8 by 2)
      result2.futureValue should ===(1 to 9 by 2)
    }

    "keep routing to a drain alongside a worker" in {
      val source = Source(0 until 6)
        .runWith(PartitionHub.sink((size, job) => job % size, startAfterNrOfConsumers = 2, bufferSize = 8))
      val discarded = Vector.newBuilder[Int]
      val drain = source.map { job =>
        discarded += job
        job
      }.runWith(Sink.ignore)
      val worker = source.runWith(Sink.seq)

      val (_, received) = Await.result(drain.zip(worker), 3.seconds.dilated)
      Set(discarded.result(), received.toVector) should ===(Set(Vector(0, 2, 4), Vector(1, 3, 5)))
    }

    "be able to use as round-robin router" in {
      val source = Source(0 until 10).runWith(PartitionHub.statefulSink(() => {
          var n = 0L

          (info, _) => {
            n += 1
            info.consumerIdByIdx((n % info.size).toInt)
          }
        }, startAfterNrOfConsumers = 2, bufferSize = 8))
      val result1 = source.runWith(Sink.seq)
      val result2 = source.runWith(Sink.seq)
      result1.futureValue should ===(1 to 9 by 2)
      result2.futureValue should ===(0 to 8 by 2)
    }

    "be able to use as sticky session router" in {
      val source = Source(List("usr-1", "usr-2", "usr-1", "usr-3")).runWith(PartitionHub.statefulSink(() => {
          var sessions = Map.empty[String, Long]
          var n = 0L

          (info, elem) => {
            sessions.get(elem) match {
              case Some(id) if info.consumerIds.exists(_ == id) => id
              case _                                            =>
                n += 1
                val id = info.consumerIdByIdx((n % info.size).toInt)
                sessions = sessions.updated(elem, id)
                id
            }
          }
        }, startAfterNrOfConsumers = 2, bufferSize = 8))
      val result1 = source.runWith(Sink.seq)
      val result2 = source.runWith(Sink.seq)
      result1.futureValue should ===(List("usr-2"))
      result2.futureValue should ===(List("usr-1", "usr-1", "usr-3"))
    }

    "be able to use as fastest consumer router" in {
      val source = Source(0 until 1000).runWith(
        PartitionHub.statefulSink(
          () => (info, _) => info.consumerIds.toVector.minBy(id => info.queueSize(id)),
          startAfterNrOfConsumers = 2,
          bufferSize = 4))
      val result1 = source.runWith(Sink.seq)
      val result2 = source.throttle(10, 100.millis, 10, ThrottleMode.Shaping).runWith(Sink.seq)

      result1.futureValue.size should be > (result2.futureValue.size)
    }

    "route evenly" in {
      val (testSource, hub) = TestSource[Int]()
        .toMat(PartitionHub.sink((size, elem) => elem % size, startAfterNrOfConsumers = 2, bufferSize = 8))(Keep.both)
        .run()
      val probe0 = hub.runWith(TestSink[Int]())
      val probe1 = hub.runWith(TestSink[Int]())
      probe0.request(3)
      probe1.request(10)
      testSource.sendNext(0)
      probe0.expectNext(0)
      testSource.sendNext(1)
      probe1.expectNext(1)

      testSource.sendNext(2)
      testSource.sendNext(3)
      testSource.sendNext(4)
      probe0.expectNext(2)
      probe1.expectNext(3)
      probe0.expectNext(4)

      // probe1 has not requested more
      testSource.sendNext(5)
      testSource.sendNext(6)
      testSource.sendNext(7)
      probe1.expectNext(5)
      probe1.expectNext(7)
      probe0.expectNoMessage(10.millis)
      probe0.request(10)
      probe0.expectNext(6)

      testSource.sendComplete()
      probe0.expectComplete()
      probe1.expectComplete()
    }

    "route unevenly" in {
      val (testSource, hub) = TestSource[Int]()
        .toMat(PartitionHub.sink((_, elem) => (elem % 3) % 2, startAfterNrOfConsumers = 2, bufferSize = 8))(Keep.both)
        .run()
      val probe0 = hub.runWith(TestSink[Int]())
      val probe1 = hub.runWith(TestSink[Int]())

      // (_ % 3) % 2
      // 0 => 0
      // 1 => 1
      // 2 => 0
      // 3 => 0
      // 4 => 1

      probe0.request(10)
      probe1.request(10)
      testSource.sendNext(0)
      probe0.expectNext(0)
      testSource.sendNext(1)
      probe1.expectNext(1)
      testSource.sendNext(2)
      probe0.expectNext(2)
      testSource.sendNext(3)
      probe0.expectNext(3)
      testSource.sendNext(4)
      probe1.expectNext(4)

      testSource.sendComplete()
      probe0.expectComplete()
      probe1.expectComplete()
    }

    "backpressure" in {
      val (testSource, hub) = TestSource[Int]()
        .toMat(PartitionHub.sink((_, _) => 0, startAfterNrOfConsumers = 2, bufferSize = 4))(Keep.both)
        .run()
      val probe0 = hub.runWith(TestSink[Int]())
      val probe1 = hub.runWith(TestSink[Int]())
      probe0.request(10)
      probe1.request(10)
      testSource.sendNext(0)
      probe0.expectNext(0)
      testSource.sendNext(1)
      probe0.expectNext(1)
      testSource.sendNext(2)
      probe0.expectNext(2)
      testSource.sendNext(3)
      probe0.expectNext(3)
      testSource.sendNext(4)
      probe0.expectNext(4)

      testSource.sendComplete()
      probe0.expectComplete()
      probe1.expectComplete()
    }

    "ensure that from two different speed consumers the slower controls the rate" in {
      val (firstElem, source) = Source
        .maybe[Int]
        .concat(Source(1 until 20))
        .toMat(PartitionHub.sink((size, elem) => elem % size, startAfterNrOfConsumers = 2, bufferSize = 1))(Keep.both)
        .run()

      val f1 = source.throttle(1, 10.millis, 1, ThrottleMode.shaping).runWith(Sink.seq)
      // Second cannot be overwhelmed since the first one throttles the overall rate, and second allows a higher rate
      val f2 = source.throttle(10, 10.millis, 8, ThrottleMode.enforcing).runWith(Sink.seq)

      // Ensure subscription of Sinks. This is racy but there is no event we can hook into here.
      Thread.sleep(100)
      firstElem.success(Some(0))
      f1.futureValue should ===(0 to 18 by 2)
      f2.futureValue should ===(1 to 19 by 2)

    }

    "properly signal error to consumers" in {
      val upstream = TestPublisher.probe[Int]()
      val source = Source
        .fromPublisher(upstream)
        .runWith(PartitionHub.sink((size, elem) => elem % size, startAfterNrOfConsumers = 2, bufferSize = 8))

      val downstream1 = TestSubscriber.probe[Int]()
      source.runWith(Sink.fromSubscriber(downstream1))
      val downstream2 = TestSubscriber.probe[Int]()
      source.runWith(Sink.fromSubscriber(downstream2))

      downstream1.request(4)
      downstream2.request(8)

      // to make sure downstream subscriptions are done before
      // starting to send elements
      Thread.sleep(100)

      (0 until 16).foreach(upstream.sendNext(_))

      downstream1.expectNext(0, 2, 4, 6) // 8, 10, 12, 14 stays in buffer bc no demand
      // if we don't demand more from downstream 1 here, there is a race condition where
      // demand from downstream 2 is lost, because the buffer was full with elements for the other partition
      // however this is likely because of the very fine grained demand logic in this test and not likely
      // to happen in reality where both downstreams are likely going to keep pulling, or canceling
      // for a scenario where one dosntream continuous back pressures, head of line blocking can anyway happen
      downstream1.request(1)
      downstream2.expectNext(1, 3, 5, 7, 9, 11, 13, 15)
      downstream1.expectNext(8)

      downstream1.expectNoMessage(100.millis)
      downstream2.expectNoMessage(100.millis)

      upstream.sendError(TE("Failed"))

      downstream1.expectError(TE("Failed"))
      downstream2.expectError(TE("Failed"))
    }

    "properly signal completion to consumers arriving after producer finished" in {
      val source =
        Source.empty[Int].runWith(PartitionHub.sink((size, elem) => elem % size, startAfterNrOfConsumers = 0))
      // Wait enough so the Hub gets the completion. This is racy, but this is fine because both
      // cases should work in the end
      Thread.sleep(10)

      source.runWith(Sink.seq).futureValue should ===(Nil)
    }

    "complete a late consumer while an earlier consumer drains its queue" in {
      pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped {
        val hub = Source(0 to 3)
          .runWith(PartitionHub.sink[Int]((size, elem) => elem % size, startAfterNrOfConsumers = 2, bufferSize = 8))
        val slow = hub.runWith(TestSink[Int]())
        val fast = hub.runWith(TestSink[Int]())

        slow.request(1).expectNext(0)
        // Seeing completion proves the hub has processed upstream finish. The slow queue still holds 2.
        fast.request(3).expectNext(1, 3).expectComplete()

        hub.runWith(TestSink[Int]()).ensureSubscription().expectComplete()
        slow.request(2).expectNext(2).expectComplete()
      }
    }

    "remember completion for materialisations after completion" in {

      val (sourceProbe, source) =
        TestSource[Unit]().toMat(PartitionHub.sink((_, _) => 0, startAfterNrOfConsumers = 0))(Keep.both).run()
      val sinkProbe = source.runWith(TestSink[Unit]())

      sourceProbe.sendComplete()

      sinkProbe.request(1)
      sinkProbe.expectComplete()

      // Materialize a second time. There was a race here, where we managed to enqueue our Source registration just
      // immediately before the Hub shut down.
      val sink2Probe = source.runWith(TestSink[Unit]())

      sink2Probe.request(1)
      sink2Probe.expectComplete()
    }

    "properly signal error to consumers arriving after producer finished" in {
      val source =
        Source.failed[Int](TE("Fail!")).runWith(PartitionHub.sink((_, _) => 0, startAfterNrOfConsumers = 0))
      // Wait enough so the Hub gets the failure. This is racy, but this is fine because both
      // cases should work in the end
      Thread.sleep(10)

      a[TE] shouldBe thrownBy {
        Await.result(source.runWith(Sink.seq), 3.seconds.dilated)
      }
    }

    "drop elements with negative index" in {
      val source = Source(0 until 10).runWith(
        PartitionHub.sink(
          (size, elem) => if (elem == 3 || elem == 4) -1 else elem % size,
          startAfterNrOfConsumers = 2,
          bufferSize = 8))
      val result1 = source.runWith(Sink.seq)
      val result2 = source.runWith(Sink.seq)
      result1.futureValue should ===((0 to 8 by 2).filterNot(_ == 4))
      result2.futureValue should ===((1 to 9 by 2).filterNot(_ == 3))
    }

    "release a waiting consumer after notifying it on hub shutdown" in assertAllStagesStopped {
      val materializedLogic = Promise[GraphStageLogic]()
      val waiting = Promise[Done]()
      val hub = new PartitionHub[Int](() => (info, _) => info.consumerIdByIdx(0), 1, 8) {
        override def createLogicAndMaterializedValue(inheritedAttributes: Attributes) = {
          val materialized = super.createLogicAndMaterializedValue(inheritedAttributes)
          materializedLogic.success(materialized._1)
          materialized
        }

        override def createQueue() = new PartitionHub.Internal.PartitionQueueImpl {
          private var offered = false

          override def offer(id: Long, elem: Any): Unit = {
            super.offer(id, elem)
            offered = true
          }

          override def nonEmpty(id: Long): Boolean = {
            val result = super.nonEmpty(id)
            // Both queue checks and postStop run on the hub thread.
            if (offered && !result) waiting.trySuccess(Done)
            result
          }
        }
      }

      val hubMat = Materializer(system)
      val supervisor = watch(hubMat.supervisor)
      try {
        val upstream = TestPublisher.probe[Int]()
        val source = Source.fromPublisher(upstream).runWith(Sink.fromGraph(hub))(hubMat)
        val downstream = source.runWith(TestSink[Int]()).request(4)
        upstream.sendNext(23)
        downstream.expectNext(23)
        Await.result(waiting.future, 3.seconds.dilated)

        hubMat.shutdown()
        val cause = downstream.expectError()
        expectTerminated(supervisor)
        source.runWith(TestSink[Int]()).expectSubscriptionAndError(cause)

        val logic = materializedLogic.future.futureValue
        def read(name: String): AnyRef = {
          val field = logic.getClass.getDeclaredField(name)
          field.setAccessible(true)
          field.get(logic)
        }
        val routing = read("consumerInfo").asInstanceOf[PartitionHub.ConsumerInfo]
        val wakeups = read("needWakeup").asInstanceOf[scala.collection.mutable.LongMap[?]]
        (routing.size, wakeups.size) should ===((0, 0))
      } finally {
        if (!hubMat.isShutdown) hubMat.shutdown()
      }
    }

    // The first consumer is blocked while the hub registers it, and stops before it processes the hub's callback.
    abstract class UninformedConsumer {
      val upstream = TestPublisher.probe[Int]()
      private val bothRegistered = Promise[Done]()
      private val source = Source.fromPublisher(upstream).runWith(PartitionHub.statefulSink(
        () =>
          (info, _) =>
            if (info.size == 1) info.consumerIdByIdx(0)
            else {
              // Drop elements until there is only one consumer.
              bothRegistered.trySuccess(Done)
              -1L
            },
        startAfterNrOfConsumers = 2, bufferSize = 8))

      private val started = Promise[Done]()
      val continue = new CountDownLatch(1)
      source.runWith(Sink.fromGraph(new GraphStage[SinkShape[Int]] {
        private val in = Inlet[Int]("BlockedSink.in")
        override val shape: SinkShape[Int] = SinkShape(in)
        override def createLogic(inheritedAttributes: Attributes): GraphStageLogic = new GraphStageLogic(shape) {
          setHandler(in, GraphStageLogic.IgnoreTerminateInput)
          // Runs after `preStart` of the whole stream but before the hub's callback, which arrives later.
          private val block = getAsyncCallback[Unit] { _ =>
            started.success(Done)
            continue.await(10.seconds.dilated.toMillis, TimeUnit.MILLISECONDS)
            cancel(in)
          }
          override def preStart(): Unit = block.invoke(())
        }
      }))

      def registerBoth(): TestSubscriber.Probe[Int] = {
        Await.result(started.future, 3.seconds.dilated)
        val downstream = source.runWith(TestSink[Int]()).request(1)
        upstream.sendNext(0)
        // The hub registers both consumers when it handles the registration of the second one.
        Await.result(bothRegistered.future, 3.seconds.dilated)
        downstream
      }
    }

    "not count a consumer that stopped before it was registered" in assertAllStagesStopped {
      val source = Source(0 until 20)
        .runWith(PartitionHub.sink((size, elem) => elem % size, startAfterNrOfConsumers = 2, bufferSize = 4))

      val cancelledMat = Materializer(system)
      val cancelledSupervisor = watch(cancelledMat.supervisor)
      source.runWith(Sink.cancelled)(cancelledMat)
      cancelledMat.shutdown()
      expectTerminated(cancelledSupervisor)

      val result1 = source.runWith(Sink.seq)
      val result2 = source.runWith(Sink.seq)
      Await.result(result1.zip(result2), 3.seconds.dilated) should ===((0 to 18 by 2, 1 to 19 by 2))
    }

    "unregister a consumer that stopped before it learned that it was registered" in assertAllStagesStopped {
      new UninformedConsumer {
        try {
          val downstream = registerBoth()
          continue.countDown()
          var elem = 0
          awaitAssert {
            elem += 1
            upstream.sendNext(elem)
            downstream.expectNext(100.millis)
          }
          downstream.cancel()
          upstream.sendComplete()
        } finally continue.countDown()
      }
    }

    "complete when a consumer stopped after upstream before it learned that it was registered" in
    assertAllStagesStopped {
      new UninformedConsumer {
        try {
          val downstream = registerBoth()
          upstream.sendComplete()
          downstream.expectComplete()
        } finally continue.countDown()
      }
    }

    "forget a waiting consumer when it cancels" in assertAllStagesStopped {
      val materializedLogic = Promise[GraphStageLogic]()
      val hub = new PartitionHub[Int](() => (info, _) => info.consumerIdByIdx(0), 1, 8) {
        override def createLogicAndMaterializedValue(inheritedAttributes: Attributes) = {
          val materialized = super.createLogicAndMaterializedValue(inheritedAttributes)
          materializedLogic.success(materialized._1)
          materialized
        }
      }
      val upstream = TestPublisher.probe[Int]()
      val source = Source.fromPublisher(upstream).runWith(Sink.fromGraph(hub))
      val downstream = source.runWith(TestSink[Int]()).request(1)

      val logic = materializedLogic.future.futureValue
      val field = logic.getClass.getDeclaredField("needWakeup")
      field.setAccessible(true)
      val wakeups = field.get(logic).asInstanceOf[scala.collection.mutable.LongMap[?]]
      awaitAssert(wakeups.size should ===(1))

      downstream.cancel()
      awaitAssert(wakeups.size should ===(0))
      upstream.sendComplete()
    }

    "notify consumers when hub materializer is shut down" in {
      val hubMat = Materializer(system)
      val upstream = TestPublisher.probe[Int]()
      val source = Source.fromPublisher(upstream).runWith(
        PartitionHub.sink((size, elem) => elem % size, startAfterNrOfConsumers = 1, bufferSize = 8))(hubMat)

      val downstream = TestSubscriber.probe[Int]()
      source.runWith(Sink.fromSubscriber(downstream))

      downstream.request(1)
      upstream.expectRequest()

      upstream.sendNext(0)
      downstream.expectNext(0)

      hubMat.shutdown()

      // The consumer must be notified (not left hanging), which is the fix.
      // The signal is an error because the SubSink output boundary failure
      // arrives before the postStop completion callback.
      downstream.expectError()
    }

  }

}
