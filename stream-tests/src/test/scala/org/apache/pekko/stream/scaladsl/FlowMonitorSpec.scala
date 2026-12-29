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

import org.apache.pekko
import pekko.stream.FlowMonitorState
import pekko.stream.FlowMonitorState._
import pekko.stream.Materializer
import pekko.stream.SubscriptionWithCancelException
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped
import pekko.stream.testkit.scaladsl.TestSink
import pekko.stream.testkit.scaladsl.TestSource

class FlowMonitorSpec extends StreamSpec {

  override protected def checkAllStagesStoppedAfterTest: Boolean = true

  "A FlowMonitor" must {
    "return Finished when stream is completed" in {
      val ((source, monitor), sink) =
        TestSource[Any]().monitorMat(Keep.both).toMat(TestSink[Any]())(Keep.both).run()
      source.sendComplete()
      awaitAssert(monitor.state shouldBe Finished, 3.seconds)
      sink.expectSubscriptionAndComplete()
    }

    "return Finished when stream is cancelled from downstream" in {
      val ((source, monitor), sink) =
        TestSource[Any]().monitorMat(Keep.both).toMat(TestSink[Any]())(Keep.both).run()
      sink.cancel()
      source.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
      monitor.state shouldBe Finished
    }

    "return Finished when a downstream stage completes and cancels upstream" in {
      val ((source, monitor), sink) =
        TestSource[Int]().monitorMat(Keep.both).take(1).toMat(TestSink[Int]())(Keep.both).run()
      source.sendNext(1)
      sink.requestNext(1)
      sink.expectComplete()
      source.expectCancellationWithCause(SubscriptionWithCancelException.StageWasCompleted)
      monitor.state shouldBe Finished
    }

    "return Failed when stream fails, and propagate the error" in {
      val ((source, monitor), sink) =
        TestSource[Any]().monitorMat(Keep.both).toMat(TestSink[Any]())(Keep.both).run()
      val ex = new Exception("Source failed")
      source.sendError(ex)
      awaitAssert(monitor.state shouldBe Failed(ex), 3.seconds)
      sink.expectSubscriptionAndError(ex)
    }

    for (async <- List(false, true)) {
      val mode = if (async) "across async boundaries" else "in a fused graph"

      s"return Failed when a downstream operator fails $mode" in assertAllStagesStopped {
        val ex = new IllegalStateException("Downstream failed")
        val input = TestSource[Int]()
        val failDownstream = Flow[Int].map[Int](_ => throw ex)
        val source = if (async) input.async else input
        val downstream = if (async) failDownstream.async else failDownstream
        val ((probe, monitor), done) =
          source.monitorMat(Keep.both).via(downstream).toMat(Sink.ignore)(Keep.both).run()

        probe.sendNext(1)
        done.failed.futureValue shouldBe theSameInstanceAs(ex)
        probe.expectCancellationWithCause(ex)
        monitor.state match {
          case Failed(cause) => cause shouldBe theSameInstanceAs(ex)
          case state         => fail(s"Expected Failed, got $state")
        }
      }
    }

    "return Failed when the Java monitor's downstream cancels with an error before the first element" in
    assertAllStagesStopped {
      val ex = new IllegalStateException("Downstream cancelled with an error")
      val (monitorAndSource, sink) =
        TestSource[Int]().asJava.monitor().asScala.toMat(TestSink[Int]())(Keep.both).run()

      sink.cancel(ex)
      monitorAndSource.first.expectCancellationWithCause(ex)
      monitorAndSource.second.state match {
        case Failed(cause) => cause shouldBe theSameInstanceAs(ex)
        case state         => fail(s"Expected Failed, got $state")
      }
    }

    "return Initialized for an empty stream" in {
      val ((source, monitor), sink) =
        TestSource[Any]().monitorMat(Keep.both).toMat(TestSink[Any]())(Keep.both).run()
      awaitAssert(monitor.state shouldBe Initialized, 3.seconds)
      source.expectRequest()
      sink.expectSubscription().cancel()
      source.expectCancellation()
    }

    "return Received after receiving a message" in {
      val ((source, monitor), sink) =
        TestSource[Any]().monitorMat(Keep.both).toMat(TestSink[Any]())(Keep.both).run()
      val msg = "message"
      source.sendNext(msg)
      sink.requestNext(msg)
      awaitAssert(monitor.state shouldBe Received(msg), 3.seconds)
      sink.cancel()
      source.expectCancellation()
    }

    // Check a stream that processes StreamState messages specifically, to make sure the optimization in FlowMonitorImpl
    // (to avoid allocating an object for each message) doesn't introduce a bug
    "return Received after receiving a StreamState message" in {
      val ((source, monitor), sink) =
        TestSource[Any]().monitorMat(Keep.both).toMat(TestSink[Any]())(Keep.both).run()
      val msg = Received("message")
      source.sendNext(msg)
      sink.requestNext(msg)
      awaitAssert(monitor.state shouldBe Received(msg), 3.seconds)
      sink.cancel()
      source.expectCancellation()
    }

    "return Failed when stream is abruptly terminated" in {
      val mat = Materializer(system)
      val (_, monitor) = // notice that `monitor` is like a Keep.both
        TestSource[Any]().monitor.to(Sink.ignore).run()(mat)
      mat.shutdown()

      awaitAssert(monitor.state shouldBe a[FlowMonitorState.Failed], remainingOrDefault)
    }

  }
}
