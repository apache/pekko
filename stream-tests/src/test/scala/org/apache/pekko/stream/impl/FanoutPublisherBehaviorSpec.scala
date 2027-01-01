/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.stream.impl

import scala.concurrent.{ Await, Future }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.stream.stage.AsyncCallback
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.RunnableGraph
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source
import pekko.stream.snapshot.MaterializerState
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.Utils.TE
import pekko.stream.testkit.scaladsl.TestSink
import pekko.stream.{
  AbruptStageTerminationException,
  ActorAttributes,
  Attributes,
  Materializer,
  StreamSubscriptionTimeoutTerminationMode
}
import pekko.Done
import pekko.testkit.{ EventFilter, TestProbe }

import org.reactivestreams.{ Subscriber, Subscription }

class FanoutPublisherBehaviorSpec extends StreamSpec {

  private class RecordingSubscriber(failAt: String = "") extends Subscriber[Int] {
    val events = TestSubscriber.manualProbe[Int]()

    private def after(signal: String): Unit =
      if (failAt == signal) throw TE(signal)

    def onSubscribe(s: Subscription): Unit = {
      events.onSubscribe(s)
      after("onSubscribe")
    }
    def onNext(n: Int): Unit = {
      events.onNext(n)
      after("onNext")
    }
    def onError(ex: Throwable): Unit = {
      events.onError(ex)
      after("onError")
    }
    def onComplete(): Unit = {
      events.onComplete()
      after("onComplete")
    }
  }

  private def retainsCallback(publisher: AnyRef): Boolean =
    publisher.getClass.getDeclaredFields.exists { field =>
      classOf[AsyncCallback[?]].isAssignableFrom(field.getType) && {
        field.setAccessible(true)
        field.get(publisher) ne null
      }
    }

  private def fanoutAttributes(graph: RunnableGraph[?]): Attributes = {
    val mat = Materializer(system)
    try {
      graph.run()(mat)
      awaitAssert {
        val streams = MaterializerState.streamSnapshots(mat).futureValue
        streams should have size 2
        val connections = streams.map { stream =>
          stream.activeInterpreters should have size 1
          val interpreter = stream.activeInterpreters.head
          interpreter.logics should have size 2
          interpreter.connections should have size 1
          interpreter.connections.head
        }

        // Each actor has one operator and one end of the same async boundary, not a round trip via Identity.
        val (upstream, fanout) = connections.partition(_.out.label.contains("MaybeSource"))
        upstream should have size 1
        upstream.head.in.label should startWith("ActorOutputBoundary")
        fanout should have size 1
        fanout.head.out.label should startWith("BatchingActorInputBoundary")
        fanout.head.in.label should include("FanoutPublisherBridgeStage")
        fanout.head.in.attributes
      }
    } finally mat.shutdown()
  }

  "Sink.asPublisher(fanout = true)" must {

    "isolate the bridge behind one async boundary" in {
      val sink = Sink.asPublisher[Int](true)
      sink.getAttributes shouldBe Attributes.none
      fanoutAttributes(Source.maybe[Int].toMat(sink)(Keep.right))
    }

    "keep the bridge isolated when replacing attributes, including on an async graph" in {
      val mode = StreamSubscriptionTimeoutTerminationMode.NoopTermination
      val timeout = ActorAttributes.streamSubscriptionTimeout(23.seconds, mode)
      val sink = Sink.asPublisher[Int](true).withAttributes(Attributes.inputBuffer(1, 4) and timeout)
      val graph = Source.maybe[Int].toMat(sink)(Keep.right)
      for (g <- List(graph, graph.async)) {
        val attributes = fanoutAttributes(g)
        attributes.get[Attributes.Name] shouldBe Some(Attributes.Name("fanoutPublisherSink"))
        attributes.mandatoryAttribute[Attributes.InputBuffer] shouldBe Attributes.InputBuffer(1, 4)
        attributes.mandatoryAttribute[ActorAttributes.StreamSubscriptionTimeout] shouldBe
        ActorAttributes.StreamSubscriptionTimeout(23.seconds, mode)
      }
    }

    "surface upstream failure to late subscribers without subscriptions" in {
      val boom = TE("boom")
      val (promise, publisher) = Source.maybe[Int].toMat(Sink.asPublisher(true))(Keep.both).run()
      promise.failure(boom)

      Source.fromPublisher(publisher).runWith(Sink.ignore).failed.futureValue shouldBe boom
    }

    "propagate upstream failure to active and late subscribers" in {
      val boom = TE("boom")
      val (promise, publisher) = Source.maybe[Int].toMat(Sink.asPublisher(true))(Keep.both).run()
      val running = Source.fromPublisher(publisher).runWith(Sink.ignore)
      promise.failure(boom)

      running.failed.futureValue shouldBe boom
      Source.fromPublisher(publisher).runWith(Sink.ignore).failed.futureValue shouldBe boom
    }

    "propagate upstream failure to all active subscribers" in {
      val boom = TE("boom")
      val (promise, publisher) = Source.maybe[Int].toMat(Sink.asPublisher(true))(Keep.both).run()
      val running1 = Source.fromPublisher(publisher).runWith(Sink.ignore)
      val running2 = Source.fromPublisher(publisher).runWith(Sink.ignore)
      promise.failure(boom)

      running1.failed.futureValue shouldBe boom
      running2.failed.futureValue shouldBe boom
      Source.fromPublisher(publisher).runWith(Sink.ignore).failed.futureValue shouldBe boom
    }

    "complete late subscribers after completed upstream without subscriptions" in {
      val (promise, publisher) = Source.maybe[Int].toMat(Sink.asPublisher(true))(Keep.both).run()
      promise.success(None)

      Source.fromPublisher(publisher).runWith(Sink.seq).futureValue should ===(Nil)
    }

    "complete active and late subscribers after completed upstream" in {
      val (promise, publisher) = Source.maybe[Int].toMat(Sink.asPublisher(true))(Keep.both).run()
      val completed = Source.fromPublisher(publisher).runWith(Sink.ignore)

      promise.success(None)

      completed.futureValue
      Source.fromPublisher(publisher).runWith(Sink.seq).futureValue should ===(Nil)
    }

    "complete multiple active subscribers after completed upstream" in {
      val (promise, publisher) = Source.maybe[Int].toMat(Sink.asPublisher(true))(Keep.both).run()
      val completed1 = Source.fromPublisher(publisher).runWith(Sink.ignore)
      val completed2 = Source.fromPublisher(publisher).runWith(Sink.ignore)
      promise.success(None)

      completed1.futureValue
      completed2.futureValue
      Source.fromPublisher(publisher).runWith(Sink.seq).futureValue should ===(Nil)
    }

    "keep remaining subscribers running when one of multiple subscriptions cancels before upstream completes" in {
      val upstream = TestPublisher.probe[Int]()
      val publisher = Source
        .fromPublisher(upstream)
        .runWith(Sink.asPublisher(true).withAttributes(Attributes.inputBuffer(1, 1)))
      val cancellingSubscriber = Source.fromPublisher(publisher).runWith(TestSink[Int]())
      val remainingSubscriber = Source.fromPublisher(publisher).runWith(TestSink[Int]())

      val cancellingSubscription = cancellingSubscriber.ensureSubscription()
      val remainingSubscription = remainingSubscriber.ensureSubscription()

      upstream.expectRequest()
      remainingSubscription.request(2)
      cancellingSubscription.cancel()

      upstream.sendNext(1)
      remainingSubscriber.expectNext(1)
      upstream.expectRequest()
      upstream.sendNext(2)
      remainingSubscriber.expectNext(2)
      upstream.sendComplete()
      remainingSubscriber.expectComplete()
      Source.fromPublisher(publisher).runWith(Sink.seq).futureValue should ===(Nil)
    }

    "deliver the same elements to concurrent active subscribers" in {
      val upstream = TestPublisher.probe[Int]()
      val publisher = Source
        .fromPublisher(upstream)
        .runWith(Sink.asPublisher(true).withAttributes(Attributes.inputBuffer(4, 4)))
      val subscriber1 = Source.fromPublisher(publisher).runWith(TestSink[Int]())
      val subscriber2 = Source.fromPublisher(publisher).runWith(TestSink[Int]())

      subscriber1.ensureSubscription().request(3)
      subscriber2.ensureSubscription().request(3)

      upstream.expectRequest()
      upstream.sendNext(1)
      upstream.sendNext(2)
      upstream.sendNext(3)

      subscriber1.expectNext(1)
      subscriber1.expectNext(2)
      subscriber1.expectNext(3)
      subscriber2.expectNext(1)
      subscriber2.expectNext(2)
      subscriber2.expectNext(3)

      upstream.sendComplete()
      subscriber1.expectComplete()
      subscriber2.expectComplete()
    }

    "bound subscriber lag while readers join and the oldest readers cancel" in {
      val (start, publisher) = Source
        .maybe[Int]
        .concat(Source(1 to 16))
        .toMat(Sink.asPublisher[Int](true).withAttributes(Attributes.inputBuffer(1, 4)))(Keep.both)
        .run()
      val fast = TestSubscriber.manualProbe[Int]()
      val slow = TestSubscriber.manualProbe[Int]()
      publisher.subscribe(fast)
      fast.expectSubscription().request(Long.MaxValue)
      publisher.subscribe(slow)
      val slowSubscription = slow.expectSubscription()
      start.success(None)

      fast.expectNext(1, 2, 3, 4)
      fast.expectNoMessage()
      slowSubscription.request(1)
      slow.expectNext(1)
      fast.expectNext(5)

      val joining = TestSubscriber.manualProbe[Int]()
      publisher.subscribe(joining)
      val joiningSubscription = joining.expectSubscription()
      joiningSubscription.request(1)
      joining.expectNext(2)
      slowSubscription.cancel()
      fast.expectNext(6)
      fast.expectNoMessage()
      joiningSubscription.cancel()
      fast.expectNextN(7 to 16)
      fast.expectComplete()
    }

    "shut down late subscribers normally after buffered active subscribers drain a completed upstream" in {
      val upstream = TestPublisher.probe[Int]()
      val publisher = Source
        .fromPublisher(upstream)
        .runWith(Sink.asPublisher(true).withAttributes(Attributes.inputBuffer(4, 4)))
      val fastSubscriber = Source.fromPublisher(publisher).runWith(TestSink[Int]())
      val slowSubscriber = Source.fromPublisher(publisher).runWith(TestSink[Int]())

      fastSubscriber.ensureSubscription().request(2)
      val slowSubscription = slowSubscriber.ensureSubscription()

      upstream.expectRequest()
      upstream.sendNext(1)
      upstream.sendNext(2)
      upstream.sendComplete()

      fastSubscriber.expectNext(1)
      fastSubscriber.expectNext(2)
      fastSubscriber.expectComplete()

      slowSubscription.request(2)
      slowSubscriber.expectNext(1)
      slowSubscriber.expectNext(2)
      slowSubscriber.expectComplete()

      Source.fromPublisher(publisher).runWith(Sink.head).failed.futureValue should
      ===(ActorPublisher.NormalShutdownReason)
    }

    "shut down normally when the last subscriber fails downstream" in {
      val upstream = TestPublisher.probe[Int]()
      val publisher = Source.fromPublisher(upstream).runWith(Sink.asPublisher(true))
      val boom = TE("boom")

      val failed = Source.fromPublisher(publisher).map(_ => throw boom).runWith(Sink.ignore)
      upstream.expectRequest()
      upstream.sendNext(1)
      failed.failed.futureValue shouldBe boom
      upstream.expectCancellation()
      Source.fromPublisher(publisher).runWith(Sink.head).failed.futureValue should
      ===(ActorPublisher.NormalShutdownReason)
    }

    "fail with SubscriptionTimeoutException on subscriber timeout" in {
      val shortTimeout = 300.millis
      val timeoutAttributes = ActorAttributes.streamSubscriptionTimeout(
        shortTimeout, StreamSubscriptionTimeoutTerminationMode.CancelTermination)
      val upstream = TestPublisher.probe[Int]()
      val publisher = Source.fromPublisher(upstream).runWith(Sink.asPublisher(true).addAttributes(timeoutAttributes))
      upstream.expectCancellation()

      val result = Source.fromPublisher(publisher).runWith(Sink.head)
      val ex = intercept[SubscriptionTimeoutException] {
        Await.result(result, 3.seconds)
      }
      ex.getMessage should include("Subscription timeout expired")
    }

    "continue accepting subscribers after WarnTermination timeout" in {
      val shortTimeout = 300.millis
      val timeoutAttributes = ActorAttributes.streamSubscriptionTimeout(
        shortTimeout, StreamSubscriptionTimeoutTerminationMode.WarnTermination)
      val upstream = TestPublisher.probe[Int]()
      val publisher = EventFilter.warning(start = "Subscription timeout for", occurrences = 1).intercept {
        Source.fromPublisher(upstream).runWith(Sink.asPublisher(true).addAttributes(timeoutAttributes))
      }

      val subscriber = Source.fromPublisher(publisher).runWith(TestSink[Int]())
      subscriber.ensureSubscription().request(1)
      upstream.expectRequest()
      upstream.sendNext(42)
      subscriber.expectNext(42)
      upstream.sendComplete()
      subscriber.expectComplete()
    }

    "retire a duplicate Reactive Streams subscriber without stalling healthy peers" in {
      val upstream = TestPublisher.probe[Int]()
      val publisher = Source
        .fromPublisher(upstream)
        .runWith(Sink.asPublisher(true).withAttributes(Attributes.inputBuffer(1, 2)))
      val duplicate = TestSubscriber.manualProbe[Int]()
      val peer = TestSubscriber.manualProbe[Int]()

      publisher.subscribe(duplicate)
      val duplicateSub = duplicate.expectSubscription()
      publisher.subscribe(peer)
      val peerSub = peer.expectSubscription()

      // Duplicate subscription retires the original cursor so peer can drain past maxBufferSize.
      publisher.subscribe(duplicate)
      duplicate.expectError() shouldBe an[IllegalStateException]
      duplicateSub.request(1)

      peerSub.request(6)
      for (n <- 1 to 6) {
        upstream.sendNext(n)
        peer.expectNext(n)
      }
      upstream.sendComplete()
      peer.expectComplete()
      duplicate.expectNoMessage(100.millis)
    }

    "reject and retire a duplicate Reactive Streams subscriber while draining after completion" in {
      val upstream = TestPublisher.probe[Int]()
      val publisher = Source
        .fromPublisher(upstream)
        .runWith(Sink.asPublisher(true).withAttributes(Attributes.inputBuffer(4, 4)))
      val fast = TestSubscriber.manualProbe[Int]()
      val duplicate = TestSubscriber.manualProbe[Int]()

      publisher.subscribe(fast)
      val fastSub = fast.expectSubscription()
      publisher.subscribe(duplicate)
      val duplicateSub = duplicate.expectSubscription()

      fastSub.request(2)
      upstream.sendNext(1)
      upstream.sendNext(2)
      upstream.sendComplete()
      fast.expectNext(1)
      fast.expectNext(2)
      fast.expectComplete()

      publisher.subscribe(duplicate)
      duplicate.expectError() shouldBe an[IllegalStateException]
      duplicateSub.request(2)
      duplicate.expectNoMessage(100.millis)

      // Retiring the last draining subscriber shuts down consistently with NormalShutdownReason.
      val late = TestSubscriber.manualProbe[Int]()
      publisher.subscribe(late)
      late.expectSubscriptionAndError() should ===(ActorPublisher.NormalShutdownReason)
    }

    "reject an equal Reactive Streams subscriber based on object equality without stalling peers" in {
      final case class EqualSubscriber(id: Int)(val probe: TestSubscriber.ManualProbe[Int]) extends Subscriber[Int] {
        override def onSubscribe(s: Subscription): Unit = probe.onSubscribe(s)
        override def onNext(t: Int): Unit = probe.onNext(t)
        override def onError(t: Throwable): Unit = probe.onError(t)
        override def onComplete(): Unit = probe.onComplete()
      }
      val upstream = TestPublisher.probe[Int]()
      val publisher = Source
        .fromPublisher(upstream)
        .runWith(Sink.asPublisher(true).withAttributes(Attributes.inputBuffer(1, 2)))
      val first = EqualSubscriber(1)(TestSubscriber.manualProbe[Int]())
      val equalDup = EqualSubscriber(1)(TestSubscriber.manualProbe[Int]())
      val peer = EqualSubscriber(2)(TestSubscriber.manualProbe[Int]())
      first should equal(equalDup)

      publisher.subscribe(first)
      val firstSub = first.probe.expectSubscription()
      publisher.subscribe(peer)
      val peerSub = peer.probe.expectSubscription()

      publisher.subscribe(equalDup)
      first.probe.expectError() shouldBe an[IllegalStateException]
      firstSub.request(1)

      peerSub.request(4)
      for (n <- 1 to 4) {
        upstream.sendNext(n)
        peer.probe.expectNext(n)
      }
      upstream.sendComplete()
      peer.probe.expectComplete()
      equalDup.probe.expectNoMessage(100.millis)
    }

    "keep healthy peers running when a duplicate Reactive Streams subscriber throws from onError" in {
      val events = TestProbe()
      val (input, publisher) = Source.maybe[Int].toMat(Sink.asPublisher[Int](true))(Keep.both).run()
      val failing = new Subscriber[Int] {
        override def onSubscribe(s: Subscription): Unit = events.ref ! ("failing", s)
        override def onNext(t: Int): Unit = events.ref ! ("failing", t)
        override def onComplete(): Unit = events.ref ! ("failing", Done)
        override def onError(t: Throwable): Unit = {
          events.ref ! ("failing", t)
          throw new IllegalStateException("test callback")
        }
      }
      val peer = TestSubscriber.manualProbe[Int]()
      try {
        publisher.subscribe(failing)
        events.expectMsgPF() { case ("failing", _: Subscription) => () }
        publisher.subscribe(peer)
        val peerSub = peer.expectSubscription()

        publisher.subscribe(failing)
        events.expectMsgPF() { case ("failing", _: IllegalStateException) => () }

        peerSub.request(1)
        input.success(Some(42))
        peer.expectNext(42)
        peer.expectComplete()
      } finally input.trySuccess(None)
    }

  }

  "FanoutPublisherBridgeStage" must {

    "keep distributing a live element if a subscriber fails while receiving it" in {
      val (start, publisher) = Source.maybe[Int].concat(Source(1 to 2))
        .toMat(Sink.asPublisher[Int](true))(Keep.both).run()
      val healthy = TestSubscriber.manualProbe[Int]()
      val failing = new RecordingSubscriber("onNext")
      publisher.subscribe(healthy)
      val sub = healthy.expectSubscription()
      publisher.subscribe(failing)
      failing.events.expectSubscription().request(2)
      sub.request(2)
      // Acknowledge the preceding demand callbacks in the stage before releasing the first element.
      val barrier = TestSubscriber.manualProbe[Int]()
      publisher.subscribe(barrier)
      barrier.expectSubscription().cancel()
      start.success(None)
      failing.events.expectNext(1)
      healthy.expectNext(1, 2).expectComplete()
      failing.events.expectNoMessage(50.millis)
    }

    for (completed <- List(false, true)) {
      s"stop just the failing reader when draining buffered elements (completed = $completed)" in {
        val upstream = TestPublisher.probe[Int]()
        val publisher = Source.fromPublisher(upstream).runWith(Sink.asPublisher(true))
        val healthy = TestSubscriber.manualProbe[Int]()
        val failing = new RecordingSubscriber("onNext")
        publisher.subscribe(failing)
        val slow = failing.events.expectSubscription()
        publisher.subscribe(healthy)
        healthy.expectSubscription().request(2)
        upstream.sendNext(1)
        healthy.expectNext(1)
        if (completed) {
          upstream.sendComplete()
          healthy.expectComplete()
        }
        slow.request(1)
        failing.events.expectNext(1)
        if (completed) {
          val late = TestSubscriber.manualProbe[Int]()
          publisher.subscribe(late)
          late.expectSubscriptionAndError(false) shouldBe ActorPublisher.NormalShutdownReason
        } else {
          upstream.sendNext(2)
          healthy.expectNext(2)
          upstream.sendComplete()
          healthy.expectComplete()
        }
        failing.events.expectNoMessage(50.millis)
      }
    }

    "deliver completion to the remaining subscribers even if one callback fails" in {
      val (finish, publisher) = Source.maybe[Int].toMat(Sink.asPublisher(true))(Keep.both).run()
      val healthy = TestSubscriber.manualProbe[Int]()
      val failing = new RecordingSubscriber("onComplete")
      publisher.subscribe(healthy)
      healthy.expectSubscription()
      publisher.subscribe(failing)
      failing.events.expectSubscription()
      finish.success(None)
      failing.events.expectComplete()
      healthy.expectComplete()
      val late = TestSubscriber.manualProbe[Int]()
      publisher.subscribe(late)
      late.expectSubscriptionAndComplete(false)
      awaitAssert(retainsCallback(publisher) shouldBe false)
      failing.events.expectNoMessage(50.millis)
    }

    "deliver the original failure to active and late subscribers despite a failed error callback" in {
      val (finish, publisher) = Source.maybe[Int].toMat(Sink.asPublisher(true))(Keep.both).run()
      val healthy = TestSubscriber.manualProbe[Int]()
      val failing = new RecordingSubscriber("onError")
      publisher.subscribe(healthy)
      healthy.expectSubscription()
      publisher.subscribe(failing)
      failing.events.expectSubscription()
      val boom = TE("upstream")
      finish.failure(boom)
      failing.events.expectError() shouldBe theSameInstanceAs(boom)
      healthy.expectError() shouldBe theSameInstanceAs(boom)
      val late = TestSubscriber.manualProbe[Int]()
      publisher.subscribe(late)
      late.expectSubscriptionAndError(false) shouldBe theSameInstanceAs(boom)
      awaitAssert(retainsCallback(publisher) shouldBe false)
    }

    "keep the other subscription after rejecting invalid demand or a duplicate" in {
      val (finish, publisher) = Source.maybe[Int].toMat(Sink.asPublisher(true))(Keep.both).run()
      val healthy = TestSubscriber.manualProbe[Int]()
      publisher.subscribe(healthy)
      healthy.expectSubscription().request(1)
      val invalid = new RecordingSubscriber("onError")
      publisher.subscribe(invalid)
      invalid.events.expectSubscription().request(0)
      invalid.events.expectError() shouldBe an[IllegalArgumentException]
      val duplicate = new RecordingSubscriber("onError")
      publisher.subscribe(duplicate)
      duplicate.events.expectSubscription().request(1)
      publisher.subscribe(duplicate)
      duplicate.events.expectError() shouldBe an[IllegalStateException]
      finish.success(Some(42))
      healthy.expectNext(42).expectComplete()
      duplicate.events.expectNoMessage(50.millis)
    }

    "reject an equal duplicate during drain without stranding the other reader" in {
      final case class Reader(id: Int) extends RecordingSubscriber
      val first = Reader(1)
      val duplicate = Reader(1)
      val slow = TestSubscriber.manualProbe[Int]()
      val fast = TestSubscriber.manualProbe[Int]()
      val (finish, publisher) = Source.maybe[Int].toMat(Sink.asPublisher(true))(Keep.both).run()
      publisher.subscribe(first)
      val original = first.events.expectSubscription()
      publisher.subscribe(slow)
      val remaining = slow.expectSubscription()
      publisher.subscribe(fast)
      fast.expectSubscription().request(1)
      finish.success(Some(42))
      fast.expectNext(42).expectComplete()
      publisher.subscribe(duplicate)
      first.events.expectError() shouldBe an[IllegalStateException]
      original.request(1)
      remaining.request(1)
      slow.expectNext(42).expectComplete()
      duplicate.events.expectNoMessage(50.millis)
      first.events.expectNoMessage(50.millis)
    }

    "isolate an onSubscribe failure in a pending batch and shut down only if no healthy reader remains" in {
      val first = new RecordingSubscriber("onSubscribe")
      val healthy = TestSubscriber.manualProbe[Int]()
      // Queue both before preStart, while the materialized value is being computed in this island.
      val (input, publisher) =
        Source.maybe[Int].toMat(Sink.fromGraph(new FanoutPublisherBridgeStage[Int]).mapMaterializedValue { p =>
          p.subscribe(first)
          p.subscribe(healthy)
          p
        })(Keep.both).run()
      first.events.expectSubscription()
      healthy.expectSubscription().request(1)
      input.success(Some(42))
      healthy.expectNext(42).expectComplete()

      val failing1 = new RecordingSubscriber("onSubscribe")
      val failing2 = new RecordingSubscriber("onSubscribe")
      val allFailingPublisher =
        Source.maybe[Int].runWith(Sink.fromGraph(new FanoutPublisherBridgeStage[Int]).mapMaterializedValue { p =>
          p.subscribe(failing1)
          p.subscribe(failing2)
          p
        })
      failing1.events.expectSubscription()
      failing2.events.expectSubscription()
      val late = TestSubscriber.manualProbe[Int]()
      allFailingPublisher.subscribe(late)
      late.expectSubscriptionAndError(false) shouldBe ActorPublisher.NormalShutdownReason
    }

    "preserve the cause without sending a raw protocol violation to readers" in {
      val (finish, publisher) =
        Source.maybe[Int].toMat(Sink.fromGraph(new FanoutPublisherBridgeStage[Int]))(Keep.both).run()
      val healthy = TestSubscriber.manualProbe[Int]()
      publisher.subscribe(healthy)
      healthy.expectSubscription()
      val failure = new ReactiveStreamsCompliance.SignalThrewException("signal", TE("callback"))
      finish.failure(failure)
      val reported = healthy.expectError()
      reported should not be a[ReactiveStreamsCompliance.SpecViolation]
      reported.getCause shouldBe theSameInstanceAs(failure)
      val late = TestSubscriber.manualProbe[Int]()
      publisher.subscribe(late)
      late.expectSubscriptionAndError(false) shouldBe theSameInstanceAs(reported)
    }

    "shut down pending registrations in FIFO order, once, and release the callback" in {
      val publisher = new FanoutPublisherBridgePublisher[Int](new AsyncCallback[Unit] {
        def invoke(msg: Unit): Unit = ()
        def invokeWithFeedback(msg: Unit): Future[Done] = Future.successful(Done)
      })
      val seen = Vector.newBuilder[Int]
      val readers = List(1, 2, 3).map { id =>
        new RecordingSubscriber {
          override def onError(ex: Throwable): Unit = {
            seen += id
            super.onError(ex)
          }
        }
      }
      retainsCallback(publisher) shouldBe true
      publisher.subscribe(readers.head)
      publisher.subscribe(readers(1))
      val boom = TE("shutdown")
      publisher.shutdown(Some(boom))
      publisher.shutdown(None)
      publisher.subscribe(readers.last)
      seen.result() shouldBe Vector(1, 2, 3)
      readers.foreach { reader =>
        reader.events.expectSubscription() shouldBe CancelledSubscription
        reader.events.expectError() shouldBe theSameInstanceAs(boom)
      }
      awaitAssert(retainsCallback(publisher) shouldBe false)
    }

    "fail active and late subscribers on abrupt materializer shutdown" in {
      val mat = Materializer(system)
      val publisher = Source.maybe[Int].runWith(Sink.fromGraph(new FanoutPublisherBridgeStage[Int]))(mat)
      val subscriber = TestSubscriber.manualProbe[Int]()

      publisher.subscribe(subscriber)
      subscriber.expectSubscription()
      retainsCallback(publisher) shouldBe true
      mat.shutdown()

      subscriber.expectError() shouldBe an[AbruptStageTerminationException]
      val lateSubscriber = TestSubscriber.manualProbe[Int]()
      publisher.subscribe(lateSubscriber)
      lateSubscriber.expectSubscriptionAndError() shouldBe an[AbruptStageTerminationException]
      awaitAssert(retainsCallback(publisher) shouldBe false)
    }

    "complete a late reader registered in the same batch as the rejected last lagging reader" in {
      val upstream = TestPublisher.probe[Int]()
      val publisher = Source.fromPublisher(upstream)
        .runWith(Sink.fromGraph(new FanoutPublisherBridgeStage[Int]))
      val lagging = TestSubscriber.manualProbe[Int]()
      val late = TestSubscriber.manualProbe[Int]()
      val fast = new RecordingSubscriber {
        // Runs in the stage, so both registrations land in one pending batch.
        override def onComplete(): Unit = {
          publisher.subscribe(lagging)
          publisher.subscribe(late)
          super.onComplete()
        }
      }
      publisher.subscribe(lagging)
      lagging.expectSubscription()
      publisher.subscribe(fast)
      fast.events.expectSubscription().request(2)
      upstream.sendNext(1)
      fast.events.expectNext(1)
      upstream.sendComplete()
      fast.events.expectComplete()
      lagging.expectError() shouldBe an[IllegalStateException]
      late.expectSubscription()
      late.expectComplete() // without any demand
    }

  }

}
