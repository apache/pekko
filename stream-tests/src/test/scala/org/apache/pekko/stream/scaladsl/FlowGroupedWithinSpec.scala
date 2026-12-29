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

import java.time.{ Duration => JavaDuration }
import java.util.Collections
import java.util.concurrent.ThreadLocalRandom.{ current => random }

import scala.concurrent.duration._

import org.apache.pekko
import pekko.NotUsed
import pekko.stream.ActorAttributes
import pekko.stream.Supervision
import pekko.stream.ThrottleMode
import pekko.stream.testkit._
import pekko.stream.testkit.scaladsl.TestSink
import pekko.testkit.{ ExplicitlyTriggeredScheduler, TimingTest }
import pekko.util.ConstantFun

class FlowGroupedWithinSpec extends StreamSpec with ScriptedTest {

  "A GroupedWithin" must {

    "group elements within the duration" taggedAs TimingTest in {
      val input = Iterator.from(1)
      val p = TestPublisher.manualProbe[Int]()
      val c = TestSubscriber.manualProbe[Seq[Int]]()
      Source.fromPublisher(p).groupedWithin(1000, 1.second).to(Sink.fromSubscriber(c)).run()
      val pSub = p.expectSubscription()
      val cSub = c.expectSubscription()
      cSub.request(100)
      val demand1 = pSub.expectRequest().toInt
      (1 to demand1).foreach { _ =>
        pSub.sendNext(input.next())
      }
      val demand2 = pSub.expectRequest().toInt
      (1 to demand2).foreach { _ =>
        pSub.sendNext(input.next())
      }
      val demand3 = pSub.expectRequest().toInt
      c.expectNext((1 to (demand1 + demand2).toInt).toVector)
      (1 to demand3).foreach { _ =>
        pSub.sendNext(input.next())
      }
      c.expectNoMessage(300.millis)
      c.expectNext(((demand1 + demand2 + 1).toInt to (demand1 + demand2 + demand3).toInt).toVector)
      c.expectNoMessage(300.millis)
      pSub.expectRequest()
      val last = input.next()
      pSub.sendNext(last)
      pSub.sendComplete()
      c.expectNext(List(last))
      c.expectComplete()
      c.expectNoMessage(200.millis)
    }

    "deliver buffered elements onComplete before the timeout" taggedAs TimingTest in {
      val c = TestSubscriber.manualProbe[Seq[Int]]()
      Source(1 to 3).groupedWithin(1000, 10.second).to(Sink.fromSubscriber(c)).run()
      val cSub = c.expectSubscription()
      cSub.request(100)
      c.expectNext((1 to 3).toList)
      c.expectComplete()
      c.expectNoMessage(200.millis)
    }

    "buffer groups until requested from downstream" taggedAs TimingTest in {
      val input = Iterator.from(1)
      val p = TestPublisher.manualProbe[Int]()
      val c = TestSubscriber.manualProbe[Seq[Int]]()
      Source.fromPublisher(p).groupedWithin(1000, 1.second).to(Sink.fromSubscriber(c)).run()
      val pSub = p.expectSubscription()
      val cSub = c.expectSubscription()
      cSub.request(1)
      val demand1 = pSub.expectRequest().toInt
      (1 to demand1).foreach { _ =>
        pSub.sendNext(input.next())
      }
      c.expectNext((1 to demand1).toVector)
      val demand2 = pSub.expectRequest().toInt
      (1 to demand2).foreach { _ =>
        pSub.sendNext(input.next())
      }
      c.expectNoMessage(300.millis)
      cSub.request(1)
      c.expectNext(((demand1 + 1) to (demand1 + demand2)).toVector)
      pSub.sendComplete()
      c.expectComplete()
      c.expectNoMessage(100.millis)
    }

    "drop empty groups" taggedAs TimingTest in {
      val p = TestPublisher.manualProbe[Int]()
      val c = TestSubscriber.manualProbe[Seq[Int]]()
      Source.fromPublisher(p).groupedWithin(1000, 500.millis).to(Sink.fromSubscriber(c)).run()
      val pSub = p.expectSubscription()
      val cSub = c.expectSubscription()
      cSub.request(2)
      pSub.expectRequest()
      c.expectNoMessage(600.millis)
      pSub.sendNext(1)
      pSub.sendNext(2)
      c.expectNext(List(1, 2))
      // nothing more requested
      c.expectNoMessage(1100.millis)
      cSub.request(3)
      c.expectNoMessage(600.millis)
      pSub.sendComplete()
      c.expectComplete()
    }

    "not emit empty group when finished while not being pushed" taggedAs TimingTest in {
      val p = TestPublisher.manualProbe[Int]()
      val c = TestSubscriber.manualProbe[Seq[Int]]()
      Source.fromPublisher(p).groupedWithin(1000, 50.millis).to(Sink.fromSubscriber(c)).run()
      val pSub = p.expectSubscription()
      val cSub = c.expectSubscription()
      cSub.request(1)
      pSub.expectRequest()
      pSub.sendComplete()
      c.expectComplete()
    }

    "reset time window when max elements reached" taggedAs TimingTest in {
      val upstream = TestPublisher.probe[Int]()
      val downstream = TestSubscriber.probe[Seq[Int]]()
      Source.fromPublisher(upstream).groupedWithin(3, 2.second).to(Sink.fromSubscriber(downstream)).run()

      downstream.request(2)
      downstream.expectNoMessage(1000.millis)

      (1 to 4).foreach(upstream.sendNext)
      downstream.within(1000.millis) {
        downstream.expectNext((1 to 3).toVector)
      }

      downstream.expectNoMessage(1500.millis)

      downstream.within(1000.millis) {
        downstream.expectNext(List(4))
      }

      upstream.sendComplete()
      downstream.expectComplete()
      downstream.expectNoMessage(100.millis)
    }

    "reset time window when exact max elements reached" taggedAs TimingTest in {
      val upstream = TestPublisher.probe[Int]()
      val downstream = TestSubscriber.probe[Seq[Int]]()
      Source.fromPublisher(upstream).groupedWithin(3, 1.second).to(Sink.fromSubscriber(downstream)).run()

      downstream.request(2)

      (1 to 3).foreach(upstream.sendNext)
      downstream.within(1000.millis) {
        downstream.expectNext((1 to 3).toVector)
      }

      upstream.sendComplete()
      downstream.expectComplete()
    }

    "group evenly" taggedAs TimingTest in {
      def script =
        Script(TestConfig.RandomTestRange.map { _ =>
          val x, y, z = random.nextInt(); Seq(x, y, z) -> Seq(Seq(x, y, z))
        }: _*)
      TestConfig.RandomTestRange.foreach(_ => runScript(script)(_.groupedWithin(3, 10.minutes)))
    }

    "group with rest" taggedAs TimingTest in {
      def script =
        Script((TestConfig.RandomTestRange.map { _ =>
          val x, y, z = random.nextInt(); Seq(x, y, z) -> Seq(Seq(x, y, z))
        }
        :+ { val x = random.nextInt(); Seq(x) -> Seq(Seq(x)) }): _*)
      TestConfig.RandomTestRange.foreach(_ => runScript(script)(_.groupedWithin(3, 10.minutes)))
    }

    "group with small groups with backpressure" taggedAs TimingTest in {
      Source(1 to 10)
        .groupedWithin(1, 1.day)
        .throttle(1, 110.millis, 0, ThrottleMode.Shaping)
        .runWith(Sink.seq)
        .futureValue should ===((1 to 10).map(List(_)))
    }

  }

  "A GroupedWeightedWithin" must {
    "handle elements larger than the limit" taggedAs TimingTest in {
      val downstream = TestSubscriber.probe[Seq[Int]]()
      Source(List(1, 2, 3, 101, 4, 5, 6))
        .groupedWeightedWithin(100, 100.millis)(_.toLong)
        .to(Sink.fromSubscriber(downstream))
        .run()

      downstream.request(1)
      downstream.expectNext((1 to 3).toVector)
      downstream.request(1)
      downstream.expectNext(Vector(101))
      downstream.request(1)
      downstream.expectNext((4 to 6).toVector)
      downstream.expectComplete()
    }

    "not drop a pending last element on upstream finish" taggedAs TimingTest in {
      val upstream = TestPublisher.probe[Long]()
      val downstream = TestSubscriber.probe[Seq[Long]]()
      Source
        .fromPublisher(upstream)
        .groupedWeightedWithin(5, 50.millis)(identity)
        .to(Sink.fromSubscriber(downstream))
        .run()

      downstream.ensureSubscription()
      downstream.expectNoMessage(100.millis)
      upstream.sendNext(1)
      upstream.sendNext(2)
      upstream.sendNext(3)
      upstream.sendComplete()
      downstream.request(1)
      downstream.expectNext(Vector(1, 2): Seq[Long])
      downstream.expectNoMessage(100.millis)
      downstream.request(1)
      downstream.expectNext(Vector(3): Seq[Long])
      downstream.expectComplete()
    }

    "append zero weighted elements to a full group before timeout received, if downstream hasn't pulled yet" taggedAs
    TimingTest in {
      val upstream = TestPublisher.probe[String]()
      val downstream = TestSubscriber.probe[Seq[String]]()
      Source
        .fromPublisher(upstream)
        .groupedWeightedWithin(5, 50.millis)(_.length.toLong)
        .to(Sink.fromSubscriber(downstream))
        .run()

      downstream.ensureSubscription()
      upstream.sendNext("333")
      upstream.sendNext("22")
      upstream.sendNext("")
      upstream.sendNext("")
      upstream.sendNext("")
      downstream.request(1)
      downstream.expectNext(Vector("333", "22", "", "", ""): Seq[String])
      upstream.sendNext("")
      upstream.sendNext("")
      upstream.sendComplete()
      downstream.request(1)
      downstream.expectNext(Vector("", ""): Seq[String])
      downstream.expectComplete()
    }

    "not emit an empty group if first element is heavier than maxWeight" taggedAs TimingTest in {
      val upstream = TestPublisher.probe[Long]()
      val downstream = TestSubscriber.probe[Seq[Long]]()
      Source
        .fromPublisher(upstream)
        .groupedWeightedWithin(10, 50.millis)(identity)
        .to(Sink.fromSubscriber(downstream))
        .run()

      downstream.ensureSubscription()
      downstream.request(1)
      upstream.sendNext(11)
      downstream.expectNext(Vector(11): Seq[Long])
      upstream.sendComplete()
      downstream.expectComplete()
    }

    "not group an element with others when the total weight overflows" in {
      // 1 + Long.MaxValue overflows to a negative total
      Source(List(1L, Long.MaxValue, 2L))
        .groupedWeightedWithin(10L, 1.minute)(identity)
        .runWith(TestSink[Seq[Long]]())
        .request(4)
        .expectNext(Seq(1L))
        .expectNext(Seq(Long.MaxValue))
        .expectNext(Seq(2L))
        .expectComplete()
    }

    "start a new group when elements within maxWeight overflow the total weight" in {
      Source(List(Long.MaxValue - 1, 2L, Long.MaxValue - 2, 1L, 1L, 1L))
        .groupedWeightedWithin(Long.MaxValue, 1.minute)(identity)
        .runWith(TestSink[Seq[Long]]())
        .request(4)
        .expectNext(Seq(Long.MaxValue - 1))
        .expectNext(Seq(2L, Long.MaxValue - 2))
        .expectNext(Seq(1L, 1L, 1L))
        .expectComplete()
    }

    "handle zero cost function to get only timed based grouping without limit" taggedAs TimingTest in {
      val upstream = TestPublisher.probe[String]()
      val downstream = TestSubscriber.probe[Seq[String]]()
      Source
        .fromPublisher(upstream)
        .groupedWeightedWithin(1, 100.millis)(ConstantFun.zeroLong)
        .to(Sink.fromSubscriber(downstream))
        .run()

      downstream.ensureSubscription()
      downstream.request(1)
      upstream.sendNext("333")
      upstream.sendNext("22")
      upstream.sendNext("333")
      upstream.sendNext("22")
      downstream.expectNoMessage(50.millis)
      downstream.expectNext(Vector("333", "22", "333", "22"): Seq[String])
      upstream.sendComplete()
      downstream.expectComplete()
    }

    "group by max weight and max number of elements reached" taggedAs TimingTest in {
      val upstream = TestPublisher.probe[Long]()
      val downstream = TestSubscriber.probe[Seq[Long]]()
      Source
        .fromPublisher(upstream)
        .groupedWeightedWithin(10, 3, 30.seconds)(identity)
        .to(Sink.fromSubscriber(downstream))
        .run()

      downstream.ensureSubscription()
      upstream.sendNext(1)
      upstream.sendNext(2)
      upstream.sendNext(3)
      upstream.sendNext(4)
      upstream.sendNext(5)
      upstream.sendNext(6)
      upstream.sendNext(11)
      upstream.sendNext(7)
      upstream.sendNext(2)
      upstream.sendComplete()
      downstream.request(1)
      // split because of maxNumber: 3 element
      downstream.expectNext(Vector(1, 2, 3): Seq[Long])
      downstream.request(1)
      // split because of maxWeight: 9=4+5, one more element did not fit
      downstream.expectNext(Vector(4, 5): Seq[Long])
      downstream.request(1)
      // split because of maxWeight: 6, one more element did not fit
      downstream.expectNext(Vector(6): Seq[Long])
      downstream.request(1)
      // split because of maxWeight: 11
      downstream.expectNext(Vector(11): Seq[Long])
      downstream.request(1)
      // no split
      downstream.expectNext(Vector(7, 2): Seq[Long])
      downstream.expectComplete()
    }

    // These supervision tests use a 30.seconds window that never fires, so they are deterministic and
    // intentionally NOT tagged TimingTest — they must run in PR validation as regression guards.
    "stop when cost function throws and supervision is Stop" in {
      val ex = new RuntimeException("cost function boom")
      val upstream = TestPublisher.probe[Long]()
      val downstream = TestSubscriber.probe[Seq[Long]]()
      Source
        .fromPublisher(upstream)
        .groupedWeightedWithin(100, 3, 30.seconds) { elem =>
          if (elem == 99L) throw ex
          else elem
        }
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.stoppingDecider))
        .to(Sink.fromSubscriber(downstream))
        .run()

      downstream.ensureSubscription()
      downstream.request(1)
      upstream.sendNext(1L)
      upstream.sendNext(99L)
      downstream.expectError(ex)
    }

    "stop when cost function throws with default supervision" in {
      val ex = new RuntimeException("cost function boom")
      Source(List(1L, 99L, 2L))
        .groupedWeightedWithin(100, 3, 30.seconds) { elem =>
          if (elem == 99L) throw ex
          else elem
        }
        .runWith(Sink.ignore)
        .failed
        .futureValue shouldBe ex
    }

    "resume when cost function throws and keep current group" in {
      val ex = new RuntimeException("cost function boom")
      val upstream = TestPublisher.probe[Long]()
      val downstream = TestSubscriber.probe[Seq[Long]]()
      Source
        .fromPublisher(upstream)
        .groupedWeightedWithin(100, 3, 30.seconds) { elem =>
          if (elem == 99L) throw ex
          else elem
        }
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .to(Sink.fromSubscriber(downstream))
        .run()

      downstream.ensureSubscription()
      upstream.sendNext(1L)
      upstream.sendNext(2L)
      upstream.sendNext(99L)
      upstream.sendNext(3L)
      upstream.sendNext(4L)
      upstream.sendNext(5L)
      upstream.sendComplete()

      downstream.request(1)
      downstream.expectNext(Vector(1L, 2L, 3L): Seq[Long])
      downstream.request(1)
      downstream.expectNext(Vector(4L, 5L): Seq[Long])
      downstream.expectComplete()
    }

    "resume keeps weight accounting when cost function throws" in {
      val ex = new RuntimeException("cost function boom")
      val upstream = TestPublisher.probe[Long]()
      val downstream = TestSubscriber.probe[Seq[Long]]()
      Source
        .fromPublisher(upstream)
        // maxWeight=5, large maxNumber so grouping is weight-driven; identity cost
        .groupedWeightedWithin(5, 100, 30.seconds) { elem =>
          if (elem == 99L) throw ex
          else elem
        }
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .to(Sink.fromSubscriber(downstream))
        .run()

      downstream.ensureSubscription()
      upstream.sendNext(2L)
      upstream.sendNext(2L)
      upstream.sendNext(99L) // skipped; its weight must NOT be counted, [2,2] (weight 4) kept
      upstream.sendNext(3L) // 4 + 3 = 7 > maxWeight 5 -> [2,2] flushed, 3 starts a new group
      upstream.sendComplete()

      downstream.request(1)
      downstream.expectNext(Vector(2L, 2L): Seq[Long])
      downstream.request(1)
      downstream.expectNext(Vector(3L): Seq[Long])
      downstream.expectComplete()
    }

    "restart when cost function throws and drop current group" in {
      val ex = new RuntimeException("cost function boom")
      val upstream = TestPublisher.probe[Long]()
      val downstream = TestSubscriber.probe[Seq[Long]]()
      Source
        .fromPublisher(upstream)
        .groupedWeightedWithin(100, 3, 30.seconds) { elem =>
          if (elem == 99L) throw ex
          else elem
        }
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.restartingDecider))
        .to(Sink.fromSubscriber(downstream))
        .run()

      downstream.ensureSubscription()
      upstream.sendNext(1L)
      upstream.sendNext(2L)
      upstream.sendNext(99L)
      upstream.sendNext(3L)
      upstream.sendNext(4L)
      upstream.sendNext(5L)
      upstream.sendNext(6L)
      upstream.sendComplete()

      downstream.request(1)
      downstream.expectNext(Vector(3L, 4L, 5L): Seq[Long])
      downstream.request(1)
      downstream.expectNext(Vector(6L): Seq[Long])
      downstream.expectComplete()
    }
  }
}

class FlowGroupedWithinEagerSpec
    extends StreamSpec(s"""
    pekko.scheduler.implementation = "${classOf[ExplicitlyTriggeredScheduler].getName}"
    pekko.stream.materializer.initial-input-buffer-size = 1
    pekko.stream.materializer.max-input-buffer-size = 1
  """) {

  private val window = 1.second

  private def startScala(group: Source[Long, NotUsed] => Source[Seq[Long], NotUsed])
      : (TestPublisher.Probe[Long], TestSubscriber.Probe[Seq[Long]]) = {
    val upstream = TestPublisher.probe[Long]()
    val downstream = TestSubscriber.probe[Seq[Long]]()
    group(Source.fromPublisher(upstream)).runWith(Sink.fromSubscriber(downstream))
    upstream.expectRequest() shouldBe 1L
    downstream.ensureSubscription()
    (upstream, downstream)
  }

  private def send(upstream: TestPublisher.Probe[Long], element: Long): Unit = {
    upstream.sendNext(element)
    // The replacement request acknowledges this element leaving the one-slot input boundary.
    upstream.expectRequest() shouldBe 1L
  }

  "groupedWithin" must {
    "emit the promoted single-element group on demand before the timer" in {
      val (upstream, downstream) = startScala(_.groupedWithin(1, window))
      send(upstream, 1L)
      send(upstream, 2L)

      downstream.request(1).expectNext(Vector(1L))
      downstream.request(1).expectNext(Vector(2L))

      upstream.sendComplete()
      downstream.expectComplete()
    }
  }

  "groupedWeightedWithin" must {
    "emit a promoted group at the weight limit on demand before the timer" in {
      val (upstream, downstream) = startScala(_.groupedWeightedWithin(10L, window)(identity))
      send(upstream, 6L)
      send(upstream, 10L)

      downstream.request(1).expectNext(Vector(6L))
      downstream.request(1).expectNext(Vector(10L))

      upstream.sendComplete()
      downstream.expectComplete()
    }

    "emit an overweight promoted group on demand before the timer through the Java DSL" in {
      val upstream = TestPublisher.probe[Long]()
      val downstream = TestSubscriber.probe[java.util.List[Long]]()
      pekko.stream.javadsl.Source
        .fromPublisher(upstream)
        .groupedWeightedWithin(10L, 10, (value: Long) => java.lang.Long.valueOf(value), JavaDuration.ofSeconds(1))
        .runWith(pekko.stream.javadsl.Sink.fromSubscriber(downstream), system)
      upstream.expectRequest() shouldBe 1L
      downstream.ensureSubscription()
      send(upstream, 6L)
      send(upstream, 15L)

      downstream.request(1).expectNext(Collections.singletonList(6L))
      downstream.request(1).expectNext(Collections.singletonList(15L))

      upstream.sendComplete()
      downstream.expectComplete()
    }

    "append zero-weight elements to a promoted full group while backpressured" in {
      val (upstream, downstream) = startScala(_.groupedWeightedWithin(10L, 3, window)(identity))
      send(upstream, 6L)
      send(upstream, 10L)
      downstream.request(1).expectNext(Vector(6L))

      send(upstream, 0L)
      downstream.request(1).expectNext(Vector(10L, 0L))

      upstream.sendComplete()
      downstream.expectComplete()
    }

    "still wait for the timer if a promoted group is below both limits" in {
      val (upstream, downstream) = startScala(_.groupedWeightedWithin(10L, 3, window)(identity))
      send(upstream, 6L)
      send(upstream, 5L)
      downstream.request(1).expectNext(Vector(6L))

      downstream.request(1).expectNoMessage(50.millis)
      system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(window)
      downstream.expectNext(Vector(5L))

      upstream.sendComplete()
      downstream.expectComplete()
    }
  }
}
