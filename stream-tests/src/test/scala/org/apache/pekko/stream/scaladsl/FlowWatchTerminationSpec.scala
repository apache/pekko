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

import scala.concurrent.duration._
import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.Done
import pekko.pattern.pipe
import pekko.stream._
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.scaladsl.TestSink
import pekko.stream.testkit.scaladsl.TestSource

class FlowWatchTerminationSpec extends StreamSpec {

  private def watchOpenFlow() = {
    val ((upstream, termination), downstream) = TestSource[Int]()
      .viaMat(Flow[Int].watchTermination(Keep.right))(Keep.both)
      .toMat(TestSink[Int]())(Keep.both)
      .run()
    downstream.request(1)
    upstream.sendNext(1)
    downstream.expectNext(1)
    (upstream, termination, downstream)
  }

  "A WatchTermination" must {

    "complete future when stream is completed" in {
      val (future, p) = Source(1 to 4).watchTermination(Keep.right).toMat(TestSink[Int]())(Keep.both).run()
      p.request(4).expectNext(1, 2, 3, 4)
      future.futureValue should ===(Done)
      p.expectComplete()
    }

    "complete future when stream is cancelled from downstream" in {
      val (future, p) = Source(1 to 4).watchTermination(Keep.right).toMat(TestSink[Int]())(Keep.both).run()
      p.request(3).expectNext(1, 2, 3).cancel()
      future.futureValue should ===(Done)
    }

    "fail future when stream is failed" in {
      val ex = new RuntimeException("Stream failed.") with NoStackTrace
      val (p, future) = TestSource[Int]().watchTermination(Keep.both).to(Sink.ignore).run()
      p.sendNext(1)
      p.sendError(ex)
      whenReady(future.failed) { _ shouldBe ex }
    }

    "succeed on ordinary cancellation while the producer is still open" in {
      val (upstream, termination, downstream) = watchOpenFlow()
      downstream.cancel()
      upstream.expectCancellation()
      termination.futureValue shouldBe Done
    }

    "fail with the cause of downstream cancellation" in {
      val (upstream, termination, downstream) = watchOpenFlow()
      val cause = new RuntimeException("downstream") with NoStackTrace
      downstream.cancel(cause)
      upstream.expectCancellationWithCause(cause)
      termination.failed.futureValue shouldBe theSameInstanceAs(cause)
    }

    "report the same upstream failure to the watch and the downstream" in {
      val (upstream, termination, downstream) = watchOpenFlow()
      val cause = new RuntimeException("upstream") with NoStackTrace
      upstream.sendError(cause)
      downstream.expectError() shouldBe theSameInstanceAs(cause)
      termination.failed.futureValue shouldBe theSameInstanceAs(cause)
    }

    "complete the future for an empty stream" in {
      val (future, p) = Source.empty[Int].watchTermination(Keep.right).toMat(TestSink[Int]())(Keep.both).run()
      p.request(1)
      future.futureValue should ===(Done)
    }

    "complete future for graph" in {
      implicit val ec = system.dispatcher

      val ((sourceProbe, future), sinkProbe) = TestSource[Int]()
        .watchTermination(Keep.both)
        .concat(Source(2 to 5))
        .toMat(TestSink[Int]())(Keep.both)
        .run()
      future.pipeTo(testActor)
      sinkProbe.request(5)
      sourceProbe.sendNext(1)
      sinkProbe.expectNext(1)
      expectNoMessage(300.millis)

      sourceProbe.sendComplete()
      expectMsg(Done)

      sinkProbe.expectNextN(2 to 5).expectComplete()
    }

    "fail future when stream abruptly terminated" in {
      val mat = Materializer(system)

      val (_, future) = TestSource[Int]().watchTermination(Keep.both).to(Sink.ignore).run()(mat)
      mat.shutdown()

      future.failed.futureValue shouldBe an[AbruptTerminationException]
    }

  }

}
