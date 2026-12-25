/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2019-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.scaladsl

import org.apache.pekko
import pekko.stream.testkit.scaladsl.StreamTestKit._
import pekko.stream.testkit.{ BaseTwoStreamsSetup, TestPublisher, TestSubscriber }

import org.reactivestreams.Publisher

class FlowZipAllSpec extends BaseTwoStreamsSetup {
  override type Outputs = (Int, Int)

  override def setup(p1: Publisher[Int], p2: Publisher[Int]) = {
    val subscriber = TestSubscriber.probe[Outputs]()
    Source.fromPublisher(p1)
      .zipAll(Source.fromPublisher(p2), -1, -2)
      .runWith(Sink.fromSubscriber(subscriber))
    subscriber
  }

  "A zipAll for Flow" must {
    commonTests()

    "pad an immediately completed left publisher" in assertAllStagesStopped {
      val subscriber = setup(completedPublisher, nonemptyPublisher(List(1, 2)))
      subscriber.request(3).expectNext((-1, 1), (-1, 2)).expectComplete()
    }

    "pad a delayed completed right publisher" in assertAllStagesStopped {
      val subscriber = setup(nonemptyPublisher(List(1, 2)), soonToCompletePublisher)
      subscriber.request(3).expectNext((1, -2), (2, -2)).expectComplete()
    }

    "propagate an immediate failure from either publisher" in assertAllStagesStopped {
      setup(failedPublisher, nonemptyPublisher(List(1, 2))).expectSubscriptionAndError(TestException)
      setup(nonemptyPublisher(List(1, 2)), failedPublisher).expectSubscriptionAndError(TestException)
    }

    "propagate a delayed failure from either publisher" in assertAllStagesStopped {
      setup(soonToFailPublisher, nonemptyPublisher(List(1, 2))).expectSubscriptionAndError(TestException)
      setup(nonemptyPublisher(List(1, 2)), soonToFailPublisher).expectSubscriptionAndError(TestException)
    }

    "cancel both publishers when downstream cancels" in assertAllStagesStopped {
      val left = TestPublisher.probe[Int]()
      val right = TestPublisher.probe[Int]()
      val subscriber = setup(left, right)
      subscriber.request(1)
      left.sendNext(1)
      right.sendNext(2)
      subscriber.expectNext((1, 2))
      subscriber.cancel()
      left.expectCancellation()
      right.expectCancellation()
    }

    "combine both materialized values with zipAllMat" in assertAllStagesStopped {
      val ((leftMat, rightMat), result) = Source(List(1, 2))
        .mapMaterializedValue(_ => "left")
        .zipAllMat(Source.single("A").mapMaterializedValue(_ => 42), -1, "MISSING")(Keep.both)
        .toMat(Sink.seq)(Keep.both)
        .run()

      (leftMat, rightMat) shouldBe (("left", 42))
      result.futureValue shouldBe Seq((1, "A"), (2, "MISSING"))
    }

    "work for shorter left side" in assertAllStagesStopped {
      val probe = TestSubscriber.manualProbe[(Int, String)]()
      Source(1 to 4)
        .zipAll(Source(List("A", "B", "C", "D", "E", "F")), -1, "MISSING")
        .runWith(Sink.fromSubscriber(probe))
      val subscription = probe.expectSubscription()

      subscription.request(2)
      probe.expectNext((1, "A"))
      probe.expectNext((2, "B"))

      subscription.request(1)
      probe.expectNext((3, "C"))
      subscription.request(1)
      probe.expectNext((4, "D"))

      subscription.request(2)
      probe.expectNext((-1, "E"))
      probe.expectNext((-1, "F"))

      subscription.request(1)
      probe.expectComplete()
    }

    "work for shorter right side" in assertAllStagesStopped {
      val probe = TestSubscriber.manualProbe[(Int, String)]()
      Source(1 to 8)
        .zipAll(Source(List("A", "B", "C", "D", "E", "F")), -1, "MISSING")
        .runWith(Sink.fromSubscriber(probe))
      val subscription = probe.expectSubscription()

      subscription.request(2)
      probe.expectNext((1, "A"))
      probe.expectNext((2, "B"))

      subscription.request(1)
      probe.expectNext((3, "C"))
      subscription.request(1)
      probe.expectNext((4, "D"))

      subscription.request(2)
      probe.expectNext((5, "E"))
      probe.expectNext((6, "F"))

      subscription.request(2)
      probe.expectNext((7, "MISSING"))
      probe.expectNext((8, "MISSING"))

      subscription.request(1)
      probe.expectComplete()
    }

    "work for equal lengths" in assertAllStagesStopped {
      val probe = TestSubscriber.manualProbe[(Int, String)]()
      Source(1 to 6)
        .zipAll(Source(List("A", "B", "C", "D", "E", "F")), -1, "MISSING")
        .runWith(Sink.fromSubscriber(probe))
      val subscription = probe.expectSubscription()

      subscription.request(2)
      probe.expectNext((1, "A"))
      probe.expectNext((2, "B"))

      subscription.request(1)
      probe.expectNext((3, "C"))
      subscription.request(1)
      probe.expectNext((4, "D"))

      subscription.request(2)
      probe.expectNext((5, "E"))
      probe.expectNext((6, "F"))

      subscription.request(1)
      probe.expectComplete()
    }
  }

}
