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

import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }

import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.stream.ActorAttributes
import pekko.stream.Supervision
import pekko.stream.testkit._
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped
import pekko.stream.testkit.scaladsl.TestSink
import pekko.stream.testkit.scaladsl.TestSource

class FlowMapConcatSpec extends StreamSpec("""
    pekko.stream.materializer.initial-input-buffer-size = 2
  """) with ScriptedTest {

  "A MapConcat" must {

    "map and concat" in {
      val script = Script(
        Seq(0) -> Seq(),
        Seq(1) -> Seq(1),
        Seq(2) -> Seq(2, 2),
        Seq(3) -> Seq(3, 3, 3),
        Seq(2) -> Seq(2, 2),
        Seq(1) -> Seq(1))
      TestConfig.RandomTestRange.foreach(_ => runScript(script)(_.mapConcat(x => (1 to x).map(_ => x))))
    }

    "map and concat iterator" in {
      val script = Script(
        Seq(0) -> Seq(),
        Seq(1) -> Seq(1),
        Seq(2) -> Seq(2, 2),
        Seq(3) -> Seq(3, 3, 3),
        Seq(2) -> Seq(2, 2),
        Seq(1) -> Seq(1))
      TestConfig.RandomTestRange.foreach(_ => runScript(script)(_.mapConcat(x => Iterator.fill(x)(x))))
    }

    "map and concat grouping with slow downstream" in {
      val s = TestSubscriber.manualProbe[Int]()
      val input = (1 to 20).grouped(5).toList
      Source(input).mapConcat(identity).map(x => { Thread.sleep(10); x }).runWith(Sink.fromSubscriber(s))
      val sub = s.expectSubscription()
      sub.request(100)
      for (i <- 1 to 20) s.expectNext(i)
      s.expectComplete()
    }

    "be able to resume" in {
      val ex = new Exception("TEST") with NoStackTrace

      Source(1 to 5)
        .mapConcat(x => if (x == 3) throw ex else List(x))
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .runWith(TestSink[Int]())
        .request(4)
        .expectNext(1, 2, 4, 5)
        .expectComplete()
    }

    "be able to resume (iterator)" in {
      val ex = new Exception("TEST") with NoStackTrace

      Source(1 to 5)
        .mapConcat(x => if (x == 3) throw ex else scala.collection.Iterator(x))
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .runWith(TestSink[Int]())
        .request(4)
        .expectNext(1, 2, 4, 5)
        .expectComplete()
    }

    for ((strategy, directive) <- List("resume" -> Supervision.Resume, "restart" -> Supervision.Restart)) {
      s"wait for demand before inspecting another iterator element when using $strategy" in assertAllStagesStopped {
        val failure = new Exception("cannot find next element") with NoStackTrace
        val attempts = new AtomicInteger
        val (upstream, downstream) = TestSource[Int]()
          .mapConcat {
            case 1 =>
              Iterator(10, 11).filter { n =>
                if (n == 11) {
                  attempts.incrementAndGet()
                  throw failure
                }
                true
              }
            case n => Iterator.single(n * 10)
          }
          .withAttributes(ActorAttributes.supervisionStrategy { cause =>
            if (cause eq failure) directive else Supervision.Stop
          })
          .toMat(TestSink[Int]())(Keep.both)
          .run()

        downstream.request(1)
        upstream.sendNext(1).sendNext(2).sendComplete()

        downstream.expectNext(10)
        attempts.get() shouldBe 0

        downstream.request(1).expectNext(20).expectComplete()
        attempts.get() shouldBe 1
      }

      s"discard the rest of an iterator that yielded an invalid element when using $strategy" in
      assertAllStagesStopped {
        val (upstream, downstream) = TestSource[Int]()
          .mapConcat(_ => List(null, "discarded"))
          .withAttributes(ActorAttributes.supervisionStrategy { cause =>
            testActor ! cause
            directive
          })
          .toMat(TestSink[String]())(Keep.both)
          .run()

        downstream.request(1)
        upstream.sendNext(1)
        expectMsgType[NullPointerException]

        upstream.sendComplete()
        downstream.expectComplete()
      }

      s"supervise iterator errors while handling upstream completion when using $strategy" in assertAllStagesStopped {
        val failHasNext = new AtomicBoolean
        val failure = new Exception("iterator no longer readable") with NoStackTrace
        val (upstream, downstream) = TestSource[Int]()
          .mapConcat { n =>
            new Iterator[Int] {
              override def hasNext: Boolean = if (failHasNext.get()) throw failure else true
              override def next(): Int = n
            }
          }
          .withAttributes(ActorAttributes.supervisionStrategy { cause =>
            testActor ! cause
            if (cause eq failure) directive else Supervision.Stop
          })
          .toMat(TestSink[Int]())(Keep.both)
          .run()

        downstream.request(1)
        upstream.sendNext(1)
        downstream.expectNext(1)

        failHasNext.set(true)
        upstream.sendComplete()
        downstream.expectComplete()
        expectMsg(failure)
      }
    }

  }

}
