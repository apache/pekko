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

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._

import org.apache.pekko
import pekko.stream.AbruptStageTerminationException
import pekko.stream.AbruptTerminationException
import pekko.stream.Attributes
import pekko.stream.Materializer
import pekko.stream.testkit._

class HeadSinkSpec extends StreamSpec("""
    pekko.stream.materializer.initial-input-buffer-size = 2
  """) with ScriptedTest {

  checkHead("head", Sink.head[Int], identity[Int])
  checkHead("headOption", Sink.headOption[Int], (n: Int) => Some(n))

  private def checkHead[R](name: String, sink: Sink[Int, Future[R]], expected: Int => R): Unit = {
    s"Sink.$name" must {
      "use a one-element input buffer" in {
        sink.getAttributes.get[Attributes.InputBuffer] shouldBe Some(Attributes.InputBuffer(1, 1))
      }

      "request one element and cancel after receiving it" in {
        val publisher = TestPublisher.manualProbe[Int]()
        val result = Source.fromPublisher(publisher).runWith(sink)
        val subscription = publisher.expectSubscription()
        subscription.expectRequest(1)
        subscription.sendNext(42)
        result.futureValue shouldBe expected(42)
        subscription.expectCancellation()
      }

      "return the first element independently on each materialization" in {
        Source(1 to 3).runWith(sink).futureValue shouldBe expected(1)
        Source(4 to 6).runWith(sink).futureValue shouldBe expected(4)
      }

      "propagate failure before receiving an element" in {
        val ex = new RuntimeException("upstream failure")
        (Source.failed[Int](ex).runWith(sink).failed.futureValue should be).theSameInstanceAs(ex)
      }

      "fail when stopped while waiting for the first element" in {
        val mat = Materializer(system)
        val waiting = Promise[Unit]()
        val result = try {
          val future = Source.unfoldAsync[Int, Int](0) { _ =>
            waiting.success(())
            Future.never
          }.runWith(sink)(mat)
          waiting.future.futureValue
          future
        } finally mat.shutdown()

        result.failed.futureValue shouldBe an[AbruptStageTerminationException]
      }
    }
  }

  "A Flow with Sink.head" must {

    "yield the first value for simple source" in {
      implicit val ec = system.dispatcher
      // #head-operator-example
      val source = Source(1 to 10)
      val result: Future[Int] = source.runWith(Sink.head)
      result.map(println)
      // 1
      // #head-operator-example
      result.futureValue shouldEqual 1
    }

    "yield the first value when actively constructing" in {
      val p = TestPublisher.manualProbe[Int]()
      val f = Sink.head[Int]
      val s = Source.asSubscriber[Int]
      val (subscriber, future) = s.toMat(f)(Keep.both).run()

      p.subscribe(subscriber)
      val proc = p.expectSubscription()
      proc.expectRequest()
      proc.sendNext(42)
      Await.result(future, 100.millis) should be(42)
      proc.expectCancellation()
    }

    "yield NoSuchElementException for empty stream" in {
      intercept[NoSuchElementException] {
        Await.result(Source.empty[Int].runWith(Sink.head), 1.second)
      }.getMessage should be("head of empty stream")
    }

  }
  "A Flow with Sink.headOption" must {

    "yield None for empty stream" in {
      Await.result(Source.empty[Int].runWith(Sink.headOption), 1.second) should be(None)
    }

    "propagate abrupt termination from the publisher input boundary" in {
      val mat = Materializer(system)
      val source = TestPublisher.probe()
      val f = Source.fromPublisher(source).runWith(Sink.headOption)(mat)
      mat.shutdown()

      f.failed.futureValue shouldBe an[AbruptTerminationException]
    }

  }

}
