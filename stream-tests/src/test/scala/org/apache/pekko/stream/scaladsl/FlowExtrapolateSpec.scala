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

import scala.concurrent.Await
import scala.concurrent.duration._

import org.apache.pekko
import pekko.stream.ActorAttributes
import pekko.stream.Supervision
import pekko.stream.testkit._
import pekko.stream.testkit.scaladsl.TestSink
import pekko.stream.testkit.scaladsl.TestSource

class FlowExtrapolateSpec extends StreamSpec("""
    pekko.stream.materializer.initial-input-buffer-size = 2
    pekko.stream.materializer.max-input-buffer-size = 2
    # see the ordering guarantee needed by the for loop below
    pekko.stream.materializer.debug.fuzzing-mode = off
  """) {

  "Extrapolate" must {

    "pass-through elements unchanged when there is no rate difference" in {
      val publisher = TestPublisher.probe[Int]()
      val subscriber = TestSubscriber.probe[Int]()

      // Provide an empty stream
      Source.fromPublisher(publisher).extrapolate(_ => Iterator.empty).to(Sink.fromSubscriber(subscriber)).run()

      for (i <- 1 to 100) {
        // Order is important here: If the request comes first it will be extrapolated!
        publisher.sendNext(i)
        subscriber.requestNext(i)
      }

      subscriber.cancel()
    }

    "extrapolate from elements while upstream is silent" in {
      val publisher = TestPublisher.probe[Int]()
      val subscriber = TestSubscriber.probe[Int]()

      // Simply repeat the last element as an extrapolation step
      Source
        .fromPublisher(publisher)
        .extrapolate(e => Iterator.continually(e + 1))
        .to(Sink.fromSubscriber(subscriber))
        .run()

      publisher.sendNext(42)
      subscriber.requestNext(42)

      for (_ <- 1 to 100) {
        subscriber.requestNext(42 + 1)
      }

      publisher.sendNext(-42)

      // The request below is otherwise in race with the above sendNext
      subscriber.expectNoMessage(500.millis)
      subscriber.requestNext(-42)

      subscriber.cancel()
    }

    "always emit the initial element first" in {
      val publisher = TestPublisher.probe[Int]()
      val subscriber = TestSubscriber.probe[Int]()

      val testInit = 44

      // Simply repeat the last element as an extrapolation step
      Source
        .fromPublisher(publisher)
        .extrapolate(Iterator.continually(_), initial = Some(testInit))
        .to(Sink.fromSubscriber(subscriber))
        .run()

      publisher.sendNext(42)
      subscriber.requestNext(testInit)
      subscriber.requestNext(42)

      subscriber.cancel()
    }

    "do not drop the last element" in {
      val publisher = TestPublisher.probe[Int]()
      val subscriber = TestSubscriber.probe[Int]()

      // Simply repeat the last element as an extrapolation step
      Source.fromPublisher(publisher).extrapolate(_ => Iterator.empty).to(Sink.fromSubscriber(subscriber)).run()

      publisher.sendNext(1)
      subscriber.requestNext(1)

      publisher.sendNext(2)
      publisher.sendComplete()

      // The request below is otherwise in race with the above sendNext(2) (and completion)
      subscriber.expectNoMessage(500.millis)

      subscriber.requestNext(2)
      subscriber.expectComplete()
    }

    "complete without draining the extrapolated elements after the last input" in {
      val sink = Source.single(7).extrapolate(_ => Iterator(8, 9)).runWith(TestSink[Int]())

      sink.request(1).expectNext(7).expectComplete()
    }

    "work on a variable rate chain" in {
      val future = Source(1 to 100)
        .map { i =>
          if (ThreadLocalRandom.current().nextBoolean()) Thread.sleep(10); i
        }
        .extrapolate(Iterator.continually(_))
        .runFold(Set.empty[Int])(_ + _)

      Await.result(future, 10.seconds) should contain theSameElementsAs (1 to 100).toSet
    }

    "backpressure publisher when subscriber is slower" in {
      val publisher = TestPublisher.probe[Int]()
      val subscriber = TestSubscriber.probe[Int]()

      Source.fromPublisher(publisher).extrapolate(Iterator.continually(_)).to(Sink.fromSubscriber(subscriber)).run()

      publisher.sendNext(1)
      subscriber.requestNext(1)
      subscriber.requestNext(1)

      var pending = publisher.pending
      // Deplete pending requests coming from input buffer
      while (pending > 0) {
        publisher.unsafeSendNext(2)
        pending -= 1
      }

      // The above sends are absorbed in the input buffer, and will result in two one-sized batch requests
      pending += publisher.expectRequest()
      pending += publisher.expectRequest()
      while (pending > 0) {
        publisher.unsafeSendNext(2)
        pending -= 1
      }

      publisher.expectNoMessage(1.second)

      subscriber.request(2)
      subscriber.expectNext(2)
      subscriber.expectNext(2)

      // Now production is resumed
      publisher.expectRequest()

    }

    "work properly with finite extrapolations" in {
      val (source, sink) =
        TestSource[Int]().expand(i => Iterator.from(0).map(i -> _).take(3)).toMat(TestSink())(Keep.both).run()
      source.sendNext(1)
      sink.request(4).expectNext(1 -> 0, 1 -> 1, 1 -> 2).expectNoMessage(100.millis)
      source.sendNext(2).sendComplete()
      sink.expectNext(2 -> 0).expectComplete()
    }

    "stop when extrapolator throws during iterator evaluation" in {
      val ex = new RuntimeException("boom")
      val publisher = TestPublisher.probe[Int]()
      val subscriber = TestSubscriber.probe[Int]()

      Source
        .fromPublisher(publisher)
        .extrapolate(i =>
          if (i == 3)
            new Iterator[Int] {
              override def hasNext: Boolean = throw ex
              override def next(): Int = throw ex
            }
          else Iterator.empty)
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.stoppingDecider))
        .to(Sink.fromSubscriber(subscriber))
        .run()

      publisher.sendNext(3)
      subscriber.requestNext(3)
      subscriber.request(1)
      subscriber.expectError(ex)
    }

    "resume when extrapolator throws during iterator evaluation" in {
      val ex = new RuntimeException("boom")
      val publisher = TestPublisher.probe[Int]()
      val subscriber = TestSubscriber.probe[Int]()

      Source
        .fromPublisher(publisher)
        .extrapolate(i =>
          if (i == 3)
            new Iterator[Int] {
              override def hasNext: Boolean = throw ex
              override def next(): Int = throw ex
            }
          else Iterator.empty)
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .to(Sink.fromSubscriber(subscriber))
        .run()

      publisher.sendNext(3)
      subscriber.requestNext(3)
      subscriber.request(1)
      subscriber.expectNoMessage(300.millis)
      publisher.sendNext(4)
      subscriber.requestNext(4)
      subscriber.cancel()
    }

    "restart when extrapolator throws during iterator evaluation" in {
      val ex = new RuntimeException("boom")
      val publisher = TestPublisher.probe[Int]()
      val subscriber = TestSubscriber.probe[Int]()

      Source
        .fromPublisher(publisher)
        .extrapolate(i =>
          if (i == 3)
            new Iterator[Int] {
              override def hasNext: Boolean = throw ex
              override def next(): Int = throw ex
            }
          else Iterator.empty)
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.restartingDecider))
        .to(Sink.fromSubscriber(subscriber))
        .run()

      publisher.sendNext(3)
      subscriber.requestNext(3)
      subscriber.request(1)
      subscriber.expectNoMessage(300.millis)
      publisher.sendNext(4)
      subscriber.requestNext(4)
      subscriber.cancel()
    }

    "fail stream when extrapolator iterator throws during upstream completion" in {
      val ex = new RuntimeException("boom")
      val publisher = TestPublisher.probe[Int]()
      val subscriber = TestSubscriber.probe[Int]()

      Source
        .fromPublisher(publisher)
        .extrapolate(_ =>
          new Iterator[Int] {
            private var calls = 0
            override def hasNext: Boolean = {
              calls += 1
              if (calls >= 2) throw ex else true
            }
            override def next(): Int = 99
          })
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.stoppingDecider))
        .to(Sink.fromSubscriber(subscriber))
        .run()

      subscriber.request(2) // demand for original element + one extrapolated
      publisher.sendNext(1)
      subscriber.expectNext(1) // original element (Iterator.single(1) ++ extrapolator(1))
      subscriber.expectNext(99) // first extrapolated element -> hasNext #1 true, next returns 99
      publisher.sendComplete() // onUpstreamFinish -> hasNext #2 throws -> failStage
      subscriber.expectError(ex)
    }
  }

}
