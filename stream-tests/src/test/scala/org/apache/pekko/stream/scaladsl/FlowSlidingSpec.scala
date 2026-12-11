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

import scala.annotation.nowarn
import scala.concurrent.duration.DurationInt

import org.scalacheck.Gen
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import org.apache.pekko
import pekko.pattern.pipe
import pekko.stream.testkit._
import pekko.stream.testkit.scaladsl.TestSink
import pekko.stream.{ ActorMaterializer, ActorMaterializerSettings, Materializer }
import pekko.testkit.TestProbe

import com.typesafe.config.ConfigFactory

@nowarn
class FlowSlidingSpec
    extends StreamSpec(ConfigFactory.parseString("""
    pekko.stream.materializer.initial-input-buffer-size = 2
    pekko.stream.materializer.max-input-buffer-size = 16
    """))
    with ScalaCheckPropertyChecks {
  import system.dispatcher
  val settings = ActorMaterializerSettings(system)

  implicit val materializer: Materializer = ActorMaterializer(settings)

  "Sliding" must {
    import org.scalacheck.Shrink.shrinkAny
    def check(gen: Gen[(Int, Int, Int)]): Unit =
      forAll(gen, minSize(1000), sizeRange(0)) {
        case (len, win, step) =>
          val af = Source
            .fromIterator(() => Iterator.from(0).take(len))
            .sliding(win, step)
            .runFold(Seq.empty[Seq[Int]])(_ :+ _)
          val cf = Source
            .fromIterator(() => Iterator.from(0).take(len).sliding(win, step))
            .runFold(Seq.empty[Seq[Int]])(_ :+ _)
          af.futureValue should be(cf.futureValue)
      }

    "behave just like collections sliding with step < window" in {
      check(for {
        len <- Gen.choose(0, 31)
        win <- Gen.choose(1, 61)
        step <- Gen.choose(1, (win - 1) max 1)
      } yield (len, win, step))
    }

    "behave just like collections sliding with step == window" in {
      check(for {
        len <- Gen.choose(0, 31)
        win <- Gen.choose(1, 61)
        step <- Gen.const(win)
      } yield (len, win, step))
    }

    "behave just like collections sliding with step > window" in {
      check(for {
        len <- Gen.choose(0, 31)
        win <- Gen.choose(1, 61)
        step <- Gen.choose(win + 1, 127)
      } yield (len, win, step))
    }

    "pull only enough elements for the requested gapped window" in {
      val reads = TestProbe()
      val downstream = Source
        .fromIterator(() =>
          (1 to 7).iterator.map { element =>
            reads.ref ! element
            element
          })
        .sliding(n = 2, step = 4)
        .runWith(TestSink[Seq[Int]]())

      downstream.request(1).expectNext(Vector(1, 2))
      reads.expectMsg(1)
      reads.expectMsg(2)
      reads.expectNoMessage(50.millis)

      downstream.request(1).expectNext(Vector(5, 6))
      reads.expectMsg(3)
      reads.expectMsg(4)
      reads.expectMsg(5)
      reads.expectMsg(6)
      reads.expectNoMessage(50.millis)

      downstream.request(1).expectComplete()
      reads.expectMsg(7)
    }

    "emit a partial gapped window only after collecting its first element" in {
      Source(1 to 4).sliding(n = 2, step = 4).runWith(Sink.seq).futureValue shouldBe Seq(Vector(1, 2))
      Source(1 to 5).sliding(n = 2, step = 4).runWith(Sink.seq).futureValue shouldBe Seq(Vector(1, 2), Vector(5))
    }

    "work with empty sources" in {
      Source.empty.sliding(1).runForeach(testActor ! _).map(_ => "done").pipeTo(testActor)
      expectMsg("done")
    }
  }
}
