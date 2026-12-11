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

import java.util.concurrent.{ Flow => JFlow }

import scala.concurrent.Await
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.stream.testkit.StreamSpec
import pekko.testkit.TestProbe

object FlowPublisherSinkSpec {
  // Equal but distinct subscribers remain independent; only the same instance is already subscribed.
  private final case class Subscriber()(tag: String, events: TestProbe) extends JFlow.Subscriber[Int] {
    override def onSubscribe(s: JFlow.Subscription): Unit = events.ref ! (tag -> s)
    override def onNext(n: Int): Unit = events.ref ! (tag -> n)
    override def onError(t: Throwable): Unit = events.ref ! (tag -> t)
    override def onComplete(): Unit = events.ref ! (tag -> Done)
  }
}

class FlowPublisherSinkSpec extends StreamSpec {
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
        val peer = Subscriber()("peer", events)
        val again = Subscriber()("again", events)
        peer should equal(again)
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

          publisher.subscribe(again)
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
        val again = Subscriber()("again", events)
        try {
          publisher.subscribe(again)
          events.expectMsgPF() { case ("again", _: JFlow.Subscription) => () }
          if (buffered) {
            publisher.subscribe(Subscriber()("drain", events))
            events.expectMsgPF() { case ("drain", s: JFlow.Subscription) => s }.request(1)
            input.success(Some(42))
            events.expectMsg("drain" -> 42)
            events.expectMsg("drain" -> Done)
          }

          publisher.subscribe(again)
          events.expectMsgPF() { case ("again", _: IllegalStateException) => () }
          publisher.subscribe(Subscriber()("late", events))
          events.expectMsgPF() { case ("late", _: JFlow.Subscription) => () }
          if (buffered) events.expectMsg("late" -> Done)
          else events.expectMsgPF() { case ("late", _: IllegalStateException) => () }
        } finally input.trySuccess(None)
      }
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
