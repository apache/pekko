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
import scala.concurrent.ExecutionContextExecutor
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.NotUsed
import pekko.stream.ActorAttributes.supervisionStrategy
import pekko.stream.Supervision
import pekko.stream.Supervision.restartingDecider
import pekko.stream.Supervision.resumingDecider
import pekko.stream.impl.ReactiveStreamsCompliance
import pekko.stream.testkit.Utils._
import pekko.stream.testkit._
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.testkit.LongRunningTest

import org.scalatest.concurrent.PatienceConfiguration.Timeout

class FlowFoldAsyncSpec extends StreamSpec {

  implicit def ec: ExecutionContextExecutor = system.dispatcher
  val timeout = Timeout(3.seconds)

  "A FoldAsync" must {
    val input = 1 to 100
    val expected = input.sum
    val inputSource = Source(input)
    val foldSource = inputSource.foldAsync[Int](0) { (a, b) =>
      Future(a + b)
    }
    val flowDelayMS = 100L
    val foldFlow = Flow[Int].foldAsync(0) { (a, b) =>
      Future { Thread.sleep(flowDelayMS); a + b }
    }
    val foldSink = Sink.foldAsync[Int, Int](0) { (a, b) =>
      Future(a + b)
    }

    "work when using Source.foldAsync" in {
      foldSource.runWith(Sink.head).futureValue(timeout) should ===(expected)
    }

    "work when using Sink.foldAsync" in {
      inputSource.runWith(foldSink).futureValue(timeout) should ===(expected)
    }

    "work when using Flow.foldAsync" taggedAs LongRunningTest in {
      val flowTimeout =
        Timeout((flowDelayMS * input.size).milliseconds + 3.seconds)

      inputSource.via(foldFlow).runWith(Sink.head).futureValue(flowTimeout) should ===(expected)
    }

    "work when using Source.foldAsync + Flow.foldAsync + Sink.foldAsync" in {
      foldSource.via(foldFlow).runWith(foldSink).futureValue(timeout) should ===(expected)
    }

    "propagate an error" in {
      val error = TE("Boom!")
      val future = inputSource.map(x => if (x > 50) throw error else x).runFoldAsync[NotUsed](NotUsed)(noneAsync)
      the[Exception] thrownBy Await.result(future, 3.seconds) should be(error)
    }

    "complete future with failure when folding function throws" in {
      val error = TE("Boom!")
      val future = inputSource.runFoldAsync(0) { (x, y) =>
        if (x > 50) Future.failed(error) else Future(x + y)
      }

      the[Exception] thrownBy Await.result(future, 3.seconds) should be(error)
    }

    "not blow up with high request counts" in {
      val probe = TestSubscriber.manualProbe[Long]()
      var i = 0

      Source
        .fromIterator(() => Iterator.fill[Int](10000) { i += 1; i })
        .foldAsync(1L) { (a, b) =>
          Future(a + b)
        }
        .runWith(Sink.asPublisher(true))
        .subscribe(probe)

      val subscription = probe.expectSubscription()
      subscription.request(Int.MaxValue)

      probe.expectNext(50005001L)
      probe.expectComplete()
    }

    "signal future failure" in {
      val probe = TestSubscriber.probe[Int]()
      implicit val ec = system.dispatcher
      Source(1 to 5)
        .foldAsync(0) { (_, n) =>
          Future(if (n == 3) throw TE("err1") else n)
        }
        .to(Sink.fromSubscriber(probe))
        .run()

      val sub = probe.expectSubscription()
      sub.request(10)
      probe.expectError().getMessage should be("err1")
    }

    "signal error from foldAsync" in {
      val probe = TestSubscriber.probe[Int]()
      implicit val ec = system.dispatcher
      Source(1 to 5)
        .foldAsync(0) { (_, n) =>
          if (n == 3) throw new RuntimeException("err2") with NoStackTrace
          Future(n + 1)
        }
        .to(Sink.fromSubscriber(probe))
        .run()

      val sub = probe.expectSubscription()
      sub.request(10)
      probe.expectError().getMessage should be("err2")
    }

    "resume after future failure" in {
      val probe = TestSubscriber.probe[(Int, Int)]()
      implicit val ec = system.dispatcher
      Source(1 to 5)
        .foldAsync(0 -> 1) {
          case ((i, res), n) =>
            Future {
              if (n == 3) throw new RuntimeException("err3") with NoStackTrace
              else n -> (i + (res * n))
            }
        }
        .withAttributes(supervisionStrategy(resumingDecider))
        .to(Sink.fromSubscriber(probe))
        .run()

      val sub = probe.expectSubscription()
      sub.request(10)
      probe.expectNext(5 -> 74)
      probe.expectComplete()
    }

    "restart after future failure" in {
      val probe = TestSubscriber.probe[(Int, Int)]()
      implicit val ec = system.dispatcher
      Source(1 to 5)
        .foldAsync(0 -> 1) {
          case ((i, res), n) =>
            Future {
              if (n == 3) throw new RuntimeException("err3") with NoStackTrace
              else n -> (i + (res * n))
            }
        }
        .withAttributes(supervisionStrategy(restartingDecider))
        .to(Sink.fromSubscriber(probe))
        .run()

      val sub = probe.expectSubscription()
      sub.request(10)
      probe.expectNext(5 -> 24)
      probe.expectComplete()
    }

    "resume after multiple failures" in {
      val futures: List[Future[String]] = List(
        Future.failed(Utils.TE("failure1")),
        Future.failed(Utils.TE("failure2")),
        Future.failed(Utils.TE("failure3")),
        Future.failed(Utils.TE("failure4")),
        Future.failed(Utils.TE("failure5")),
        Future.successful("happy!"))

      Source(futures)
        .foldAsync("") { (_, s) =>
          s
        }
        .withAttributes(supervisionStrategy(resumingDecider))
        .runWith(Sink.head)
        .futureValue(timeout) should ===("happy!")
    }

    "finish after future failure" in {
      Source(1 to 3)
        .foldAsync(1) { (_, n) =>
          Future {
            if (n == 3) throw new RuntimeException("err3b") with NoStackTrace
            else n
          }
        }
        .withAttributes(supervisionStrategy(resumingDecider))
        .grouped(10)
        .runWith(Sink.head)
        .futureValue(Timeout(1.second)) should ===(Seq(2))
    }

    "resume when foldAsync throws" in {
      val c = TestSubscriber.manualProbe[(Int, Int)]()
      implicit val ec = system.dispatcher
      Source(1 to 5)
        .foldAsync(0 -> 1) {
          case ((i, res), n) =>
            if (n == 3) throw new RuntimeException("err4") with NoStackTrace
            else Future(n -> (i + (res * n)))
        }
        .withAttributes(supervisionStrategy(resumingDecider))
        .to(Sink.fromSubscriber(c))
        .run()
      val sub = c.expectSubscription()
      sub.request(10)
      c.expectNext(5 -> 74)
      c.expectComplete()
    }

    "restart when foldAsync throws" in {
      val c = TestSubscriber.manualProbe[(Int, Int)]()
      implicit val ec = system.dispatcher
      Source(1 to 5)
        .foldAsync(0 -> 1) {
          case ((i, res), n) =>
            if (n == 3) throw new RuntimeException("err4") with NoStackTrace
            else Future(n -> (i + (res * n)))
        }
        .withAttributes(supervisionStrategy(restartingDecider))
        .to(Sink.fromSubscriber(c))
        .run()
      val sub = c.expectSubscription()
      sub.request(10)
      c.expectNext(5 -> 24)
      c.expectComplete()
    }

    "signal NPE when future is completed with null" in {
      val c = TestSubscriber.manualProbe[String]()
      Source(List("a", "b"))
        .foldAsync("") { (_, _) =>
          Future.successful(null.asInstanceOf[String])
        }
        .to(Sink.fromSubscriber(c))
        .run()
      val sub = c.expectSubscription()
      sub.request(10)
      c.expectError().getMessage should be(ReactiveStreamsCompliance.ElementMustNotBeNullMsg)
    }

    "resume when future is completed with null" in {
      val c = TestSubscriber.manualProbe[String]()
      Source(List("a", "b", "c"))
        .foldAsync("") { (str, elem) =>
          if (elem == "b") Future.successful(null.asInstanceOf[String])
          else Future.successful(str + elem)
        }
        .withAttributes(supervisionStrategy(resumingDecider))
        .to(Sink.fromSubscriber(c))
        .run()
      val sub = c.expectSubscription()
      sub.request(10)
      c.expectNext("ac") // 1: "" + "a"; 2: null => resume "a"; 3: "a" + "c"
      c.expectComplete()
    }

    "restart when future is completed with null" in {
      val c = TestSubscriber.manualProbe[String]()
      Source(List("a", "b", "c"))
        .foldAsync("") { (str, elem) =>
          if (elem == "b") Future.successful(null.asInstanceOf[String])
          else Future.successful(str + elem)
        }
        .withAttributes(supervisionStrategy(restartingDecider))
        .to(Sink.fromSubscriber(c))
        .run()
      val sub = c.expectSubscription()
      sub.request(10)
      c.expectNext("c") // 1: "" + "a"; 2: null => restart ""; 3: "" + "c"
      c.expectComplete()
    }

    "should handle cancel properly" in {
      val pub = TestPublisher.manualProbe[Int]()
      val sub = TestSubscriber.manualProbe[Int]()

      Source
        .fromPublisher(pub)
        .foldAsync(0) { (_, n) =>
          Future.successful(n)
        }
        .runWith(Sink.fromSubscriber(sub))

      val upstream = pub.expectSubscription()
      upstream.expectRequest()

      sub.expectSubscription().cancel()

      upstream.expectCancellation()
    }

    "wait for demand before emitting zero when upstream completes empty" in {
      val folded = Source.empty[Int].foldAsync(7)((acc, n) => Future.successful(acc + n))
      // concatLazy does not pull the folded source until the prefix completes.
      val (prefix, out) = TestSource[Int]().concatLazy(folded).toMat(TestSink[Int]())(Keep.both).run()
      out.request(2)
      prefix.sendNext(1)
      out.expectNext(1)
      prefix.sendComplete()
      out.expectNext(7).expectComplete()
    }

    "supervise a null seed on empty input even without demand" in {
      val sub = TestSubscriber.manualProbe[String]()
      val handled = Promise[Throwable]()
      Source.empty[String]
        .foldAsync(null: String)((_, x) => Future.successful(x))
        .withAttributes(supervisionStrategy { ex =>
          handled.success(ex)
          Supervision.Resume
        })
        .runWith(Sink.fromSubscriber(sub))
      sub.expectSubscription()
      sub.expectError() shouldBe handled.future.futureValue(timeout)
      handled.future.futureValue(timeout).getMessage shouldBe ReactiveStreamsCompliance.ElementMustNotBeNullMsg
    }

    "wait for the final fold step when upstream has already completed" in {
      val pending = Promise[Int]()
      val (finished, result) = Source.single(1)
        .watchTermination(Keep.right)
        .foldAsync(0)((_, _) => pending.future)
        .toMat(Sink.head)(Keep.both)
        .run()
      finished.futureValue(timeout)
      pending.success(42)
      result.futureValue(timeout) shouldBe 42
    }

    "emit zero after restarting on a synchronous failure in the final step" in {
      Source(List(1, 2))
        .foldAsync(0)((acc, n) => if (n == 2) throw TE("last step") else Future.successful(acc + n))
        .withAttributes(supervisionStrategy(restartingDecider))
        .runWith(Sink.head)
        .futureValue(timeout) shouldBe 0
    }

    "not supervise a failed future again on upstream completion" in {
      val error = TE("failed step")
      val handled = Promise[Throwable]()
      val (in, result) = TestSource[Int]()
        .foldAsync(7)((_, _) => Future.failed(error))
        .withAttributes(supervisionStrategy { ex =>
          if (handled.trySuccess(ex)) Supervision.Resume else Supervision.Stop
        })
        .toMat(Sink.head)(Keep.both)
        .run()
      in.sendNext(1)
      handled.future.futureValue(timeout) shouldBe error
      in.sendComplete()
      result.futureValue(timeout) shouldBe 7
    }

    "keep the accumulator when resuming after the final step returns a null future" in {
      Source(List(1, 2))
        .foldAsync(0)((acc, n) => if (n == 2) null else Future.successful(acc + n))
        .withAttributes(supervisionStrategy(resumingDecider))
        .runWith(Sink.head)
        .futureValue(timeout) shouldBe 1
    }

    "complete future and return zero given an empty stream" in {
      val futureValue =
        Source.fromIterator[Int](() => Iterator.empty).runFoldAsync(0)((acc, elem) => Future.successful(acc + elem))

      Await.result(futureValue, remainingOrDefault) should be(0)
    }

    "complete future and return zero + item given a stream of one item" in {
      val futureValue =
        Source.single(100).runFoldAsync(5)((acc, elem) => Future.successful(acc + elem))

      Await.result(futureValue, remainingOrDefault) should be(105)
    }
  }

  // Keep
  def noneAsync[L, R]: (L, R) => Future[NotUsed] = { (_: Any, _: Any) =>
    Future.successful(NotUsed)
  }.asInstanceOf[(L, R) => Future[NotUsed]]

}
