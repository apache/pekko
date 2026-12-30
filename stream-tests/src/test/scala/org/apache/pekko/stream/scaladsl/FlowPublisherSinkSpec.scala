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

import java.util.concurrent.{ CountDownLatch, Flow => JFlow, TimeUnit }

import scala.concurrent.{ Await, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.stream.{ ActorAttributes, Attributes }
import pekko.stream.testkit.{ StreamSpec, Utils }
import pekko.stream.testkit.scaladsl.TestSink
import pekko.testkit.TestProbe

import com.typesafe.config.ConfigFactory

object FlowPublisherSinkSpec {
  // Subscribers with the same tag compare equal (Reactive Streams rule 2.12 object equality).
  private final case class Subscriber(tag: String)(events: TestProbe) extends JFlow.Subscriber[Int] {
    override def onSubscribe(s: JFlow.Subscription): Unit = events.ref ! (tag -> s)
    override def onNext(n: Int): Unit = events.ref ! (tag -> n)
    override def onError(t: Throwable): Unit = events.ref ! (tag -> t)
    override def onComplete(): Unit = events.ref ! (tag -> Done)
  }
}

class FlowPublisherSinkSpec
    extends StreamSpec(
      ConfigFactory
        .parseString("""
          fanout-admission-test-dispatcher {
            type = Dispatcher
            executor = "thread-pool-executor"
            thread-pool-executor.fixed-pool-size = 1
          }
          """)
        .withFallback(Utils.UnboundedMailboxConfig)) {
  import FlowPublisherSinkSpec.Subscriber

  "A FlowPublisherSink" must {

    "work with SubscriberSource" in {
      val (sub, pub) =
        JavaFlowSupport.Source.asSubscriber[Int].toMat(JavaFlowSupport.Sink.asPublisher(false))(Keep.both).run()
      Source(1 to 100).to(JavaFlowSupport.Sink.fromSubscriber(sub)).run()
      Await.result(JavaFlowSupport.Source.fromPublisher(pub).limit(1000).runWith(Sink.seq), 3.seconds) should ===(
        1 to 100)
    }

    for (buffered <- List(false, true)) {
      s"reject the same Java subscriber while ${if (buffered) "draining after completion" else "upstream is open"}" in {
        val events = TestProbe()
        val (input, publisher) =
          Source.maybe[Int].toMat(JavaFlowSupport.Sink.asPublisher(fanout = true))(Keep.both).run()
        val peer = Subscriber("peer")(events)
        val again = Subscriber("again")(events)
        val equalAgain = Subscriber("again")(events)
        again should equal(equalAgain)
        (peer should not).equal(again)
        try {
          publisher.subscribe(peer)
          val peerSub = events.expectMsgPF() { case ("peer", s: JFlow.Subscription) => s }
          publisher.subscribe(again)
          val oldSub = events.expectMsgPF() { case ("again", s: JFlow.Subscription) => s }
          peerSub.request(1)
          if (buffered) {
            input.success(Some(42))
            events.expectMsg("peer" -> 42)
            events.expectMsg("peer" -> Done)
          }

          publisher.subscribe(equalAgain)
          events.expectMsgPF() { case ("again", _: IllegalStateException) => () }
          oldSub.request(1)
          if (!buffered) {
            input.success(Some(42))
            events.expectMsg("peer" -> 42)
            events.expectMsg("peer" -> Done)
          }
          events.expectNoMessage(100.millis)
        } finally input.trySuccess(None)
      }
    }

    for (buffered <- List(false, true)) {
      s"signal a new Java subscriber in order after rejecting the last one (${if (buffered) "draining" else "open"})" in {
        val events = TestProbe()
        val (input, publisher) =
          Source.maybe[Int].toMat(JavaFlowSupport.Sink.asPublisher(fanout = true))(Keep.both).run()
        val again = Subscriber("again")(events)
        try {
          publisher.subscribe(again)
          events.expectMsgPF() { case ("again", _: JFlow.Subscription) => () }
          if (buffered) {
            publisher.subscribe(Subscriber("drain")(events))
            events.expectMsgPF() { case ("drain", s: JFlow.Subscription) => s }.request(1)
            input.success(Some(42))
            events.expectMsg("drain" -> 42)
            events.expectMsg("drain" -> Done)
          }

          publisher.subscribe(again)
          events.expectMsgPF() { case ("again", _: IllegalStateException) => () }
          publisher.subscribe(Subscriber("late")(events))
          events.expectMsgPF() { case ("late", _: JFlow.Subscription) => () }
          events.expectMsgPF() { case ("late", _: IllegalStateException) => () }
        } finally input.trySuccess(None)
      }
    }

    "release a duplicated Pekko Java Flow subscriber without blocking a live peer" in {
      val events = TestProbe()
      val start = Promise[Done]()
      val publisher = Source
        .future(start.future)
        .flatMapConcat(_ => Source(1 to 64))
        .runWith(JavaFlowSupport.Sink.asPublisher(fanout = true).withAttributes(Attributes.inputBuffer(2, 2)))
      val (again, completion) = JavaFlowSupport.Source
        .asSubscriber[Int]
        .withAttributes(Attributes.inputBuffer(1, 1))
        .toMat(Sink.ignore)(Keep.both)
        .run()
      val peer = Subscriber("peer")(events)
      try {
        publisher.subscribe(again)
        publisher.subscribe(peer)
        val sub = events.expectMsgPF() { case ("peer", s: JFlow.Subscription) => s }

        publisher.subscribe(again)
        completion.failed.futureValue shouldBe a[IllegalStateException]
        sub.request(64)
        start.success(Done)
        (1 to 64).foreach(n => events.expectMsg("peer" -> n))
        events.expectMsg("peer" -> Done)
      } finally start.trySuccess(Done)
    }

    "reject a duplicated Pekko Java Flow subscriber while the publisher is draining" in {
      val events = TestProbe()
      val start = Promise[Done]()
      val publisher = Source
        .future(start.future)
        .flatMapConcat(_ => Source(1 to 32))
        .runWith(JavaFlowSupport.Sink.asPublisher(fanout = true).withAttributes(Attributes.inputBuffer(32, 32)))
      val (again, downstream) = JavaFlowSupport.Source
        .asSubscriber[Int]
        .withAttributes(Attributes.inputBuffer(1, 1))
        .toMat(TestSink[Int]())(Keep.both)
        .run()
      val peer = Subscriber("peer")(events)
      try {
        publisher.subscribe(again)
        downstream.ensureSubscription()
        publisher.subscribe(peer)
        events.expectMsgPF() { case ("peer", s: JFlow.Subscription) => s }.request(32)
        start.success(Done)
        (1 to 32).foreach(n => events.expectMsg("peer" -> n))
        events.expectMsg("peer" -> Done)

        publisher.subscribe(again)
        downstream.expectError() shouldBe a[IllegalStateException]
      } finally start.trySuccess(Done)
    }

    "admit a detached pending subscriber in the same batch when an earlier registration throws from onSubscribe" in {
      val events = TestProbe()
      val (input, publisher) = Source
        .maybe[Int]
        .toMat(JavaFlowSupport.Sink.asPublisher(fanout = true))(Keep.both)
        .withAttributes(ActorAttributes.dispatcher("fanout-admission-test-dispatcher"))
        .run()
      val occupied = new CountDownLatch(1)
      val resume = new CountDownLatch(1)
      val failing = new JFlow.Subscriber[Int] {
        override def onSubscribe(subscription: JFlow.Subscription): Unit = {
          events.ref ! "failing onSubscribe"
          throw new IllegalStateException("test callback")
        }
        override def onNext(n: Int): Unit = events.ref ! ("failing" -> n)
        override def onComplete(): Unit = events.ref ! ("failing" -> Done)
        override def onError(t: Throwable): Unit = events.ref ! ("failing" -> t)
      }
      try {
        // Both subscribe calls are queued before this single-threaded interpreter can detach the registrations.
        system.dispatchers.lookup("fanout-admission-test-dispatcher").execute(() => {
          occupied.countDown()
          val _ = resume.await(10, TimeUnit.SECONDS)
        })
        occupied.await(5, TimeUnit.SECONDS) shouldBe true
        publisher.subscribe(failing)
        publisher.subscribe(Subscriber("next")(events))
        resume.countDown()

        events.expectMsg("failing onSubscribe")
        val nextSub = events.expectMsgPF() { case ("next", s: JFlow.Subscription) => s }
        nextSub.request(1)
        input.success(Some(42))
        events.expectMsg("next" -> 42)
        events.expectMsg("next" -> Done)
        events.expectNoMessage(100.millis)
      } finally {
        resume.countDown()
        input.trySuccess(None)
      }
    }

    "keep unrelated subscriptions when the duplicate subscriber throws from onError" in {
      val events = TestProbe()
      val (input, publisher) =
        Source.maybe[Int].toMat(JavaFlowSupport.Sink.asPublisher(fanout = true))(Keep.both).run()
      val receiver = Subscriber("duplicate")(events)
      val failing = new JFlow.Subscriber[Int] {
        override def onSubscribe(subscription: JFlow.Subscription): Unit = receiver.onSubscribe(subscription)
        override def onNext(n: Int): Unit = receiver.onNext(n)
        override def onComplete(): Unit = receiver.onComplete()
        override def onError(t: Throwable): Unit = {
          receiver.onError(t)
          throw new IllegalStateException("test callback")
        }
      }
      try {
        publisher.subscribe(failing)
        events.expectMsgPF() { case ("duplicate", _: JFlow.Subscription) => () }
        publisher.subscribe(Subscriber("peer")(events))
        val peer = events.expectMsgPF() { case ("peer", s: JFlow.Subscription) => s }

        publisher.subscribe(failing)
        events.expectMsgPF() { case ("duplicate", _: IllegalStateException) => () }
        peer.request(1)
        input.success(Some(42))
        events.expectMsg("peer" -> 42)
        events.expectMsg("peer" -> Done)
      } finally input.trySuccess(None)
    }

    "throw synchronously when a null subscriber is passed to Java Flow fan-out" in {
      val (input, publisher) =
        Source.maybe[Int].toMat(JavaFlowSupport.Sink.asPublisher(fanout = true))(Keep.both).run()
      try {
        intercept[NullPointerException](publisher.subscribe(null))
        val events = TestProbe()
        publisher.subscribe(Subscriber("peer")(events))
        events.expectMsgPF() { case ("peer", s: JFlow.Subscription) => s }.request(1)
        input.success(Some(42))
        events.expectMsg("peer" -> 42)
        events.expectMsg("peer" -> Done)
      } finally input.trySuccess(None)
    }

    "be able to use Publisher in materialized value transformation" in {
      val f = Source(1 to 3).runWith(
        JavaFlowSupport.Sink.asPublisher[Int](false).mapMaterializedValue { p =>
          JavaFlowSupport.Source.fromPublisher(p).runFold(0)(_ + _)
        })

      Await.result(f, 3.seconds) should be(6)
    }
  }

}
