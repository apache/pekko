/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.stream.scaladsl

import scala.concurrent.{ Future, Promise }

import org.apache.pekko
import pekko.Done
import pekko.stream.AbruptStageTerminationException
import pekko.stream.Attributes
import pekko.stream.Inlet
import pekko.stream.Materializer
import pekko.stream.Outlet
import pekko.stream.SinkShape
import pekko.stream.SourceShape
import pekko.stream.SubscriptionWithCancelException.NoMoreElementsNeeded
import pekko.stream.stage.AsyncCallback
import pekko.stream.stage.GraphStageLogic
import pekko.stream.stage.GraphStageWithMaterializedValue
import pekko.stream.stage.InHandler
import pekko.stream.stage.OutHandler
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.Utils._
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped

class EagerFutureSinkSpec extends StreamSpec("""
    pekko.stream.materializer.initial-input-buffer-size = 1
    pekko.stream.materializer.max-input-buffer-size = 1
  """) {

  val ex = TE("")

  private final class SourceControl(
      val firstPull: Future[Done],
      val secondPull: Future[Done],
      val cancelled: Future[Throwable],
      signal: AsyncCallback[(Option[Int], Boolean)],
      signalFailure: AsyncCallback[Throwable]) {
    def send(value: Int, last: Boolean = false): Future[Done] =
      signal.invokeWithFeedback((Some(value), last))

    def awaitProcessedEvents(): Future[Done] = signal.invokeWithFeedback((None, false))
    def finish(): Future[Done] = signal.invokeWithFeedback((None, true))
    def fail(cause: Throwable): Future[Done] = signalFailure.invokeWithFeedback(cause)
  }

  private final class ControlledSource extends GraphStageWithMaterializedValue[SourceShape[Int], SourceControl] {
    private val out = Outlet[Int]("eagerSinkTestSource.out")
    override val shape: SourceShape[Int] = SourceShape(out)

    override def createLogicAndMaterializedValue(inheritedAttributes: Attributes): (GraphStageLogic, SourceControl) = {
      val firstPull = Promise[Done]()
      val secondPull = Promise[Done]()
      val cancelled = Promise[Throwable]()
      class Logic extends GraphStageLogic(shape) with OutHandler {
        val signal: AsyncCallback[(Option[Int], Boolean)] = getAsyncCallback {
          case (element, last) =>
            element.foreach(push(out, _))
            if (last) completeStage()
        }
        val signalFailure: AsyncCallback[Throwable] = getAsyncCallback(failStage)
        override def onPull(): Unit = {
          if (!firstPull.trySuccess(Done)) secondPull.trySuccess(Done)
          ()
        }
        override def onDownstreamFinish(cause: Throwable): Unit = {
          val _ = cancelled.trySuccess(cause)
          super.onDownstreamFinish(cause)
        }
        setHandler(out, this)
      }
      val logic = new Logic
      (logic,
        new SourceControl(firstPull.future, secondPull.future, cancelled.future, logic.signal, logic.signalFailure))
    }
  }

  private final class SinkControl(
      val demand: AsyncCallback[Unit],
      received: Vector[Future[Int]],
      val completed: Future[Done]) {
    def receivedAt(index: Int): Future[Int] = received(index)
  }

  private final class ControlledSink(expectedElements: Int)
      extends GraphStageWithMaterializedValue[SinkShape[Int], SinkControl] {
    private val in = Inlet[Int]("eagerSinkTestSink.in")
    override val shape: SinkShape[Int] = SinkShape(in)

    override def createLogicAndMaterializedValue(inheritedAttributes: Attributes): (GraphStageLogic, SinkControl) = {
      val received = Vector.fill(expectedElements)(Promise[Int]())
      val completed = Promise[Done]()
      class Logic extends GraphStageLogic(shape) with InHandler {
        private var nextElement = 0
        val demand: AsyncCallback[Unit] = getAsyncCallback(_ => pull(in))
        override def onPush(): Unit = {
          received(nextElement).success(grab(in))
          nextElement += 1
        }
        override def onUpstreamFinish(): Unit = {
          completed.success(Done)
          completeStage()
        }
        override def onUpstreamFailure(ex: Throwable): Unit = {
          received.foreach(_.tryFailure(ex))
          completed.tryFailure(ex)
          failStage(ex)
        }
        setHandler(in, this)
      }
      val logic = new Logic
      (logic, new SinkControl(logic.demand, received.map(_.future), completed.future))
    }
  }

  private def startHandoff(expectedElements: Int = 1): (SourceControl, SinkControl) = {
    val sinkPromise = Promise[Sink[Int, SinkControl]]()
    // No async boundary: both controlled stages and the eager sink's substream use the same
    // interpreter actor. It processes the current graph events before the next test callback.
    val (upstream, inner) = Source.fromGraph(new ControlledSource)
      .toMat(Sink.eagerFutureSink(sinkPromise.future))(Keep.both)
      .run()
    upstream.firstPull.futureValue shouldBe Done
    sinkPromise.success(Sink.fromGraph(new ControlledSink(expectedElements)))
    (upstream, inner.futureValue)
  }

  "Sink.eagerFutureSink" must {

    "work with an already-completed future" in {
      val result = Source(List(1, 2, 3))
        .toMat(Sink.eagerFutureSink(Future.successful(Sink.seq[Int])))(Keep.right)
        .run()
        .flatten

      result.futureValue shouldBe Seq(1, 2, 3)
    }

    "deliver the prefetched and subsequent elements in order when the sink is selected late" in assertAllStagesStopped {
      val sinkPromise = Promise[Sink[Int, Future[Seq[Int]]]]()
      val (upstream, result) = Source.fromGraph(new ControlledSource)
        .toMat(Sink.eagerFutureSink(sinkPromise.future))(Keep.both)
        .run()

      upstream.firstPull.futureValue shouldBe Done
      upstream.send(1).futureValue shouldBe Done
      upstream.awaitProcessedEvents().futureValue shouldBe Done
      upstream.secondPull.isCompleted shouldBe false
      sinkPromise.success(Sink.seq[Int])
      upstream.secondPull.futureValue shouldBe Done
      upstream.send(2, last = true).futureValue shouldBe Done
      result.flatten.futureValue shouldBe Seq(1, 2)
    }

    "deliver the buffered last element when upstream finishes before sink selection" in assertAllStagesStopped {
      val sinkPromise = Promise[Sink[Int, Future[Seq[Int]]]]()
      val (upstream, result) = Source.fromGraph(new ControlledSource)
        .toMat(Sink.eagerFutureSink(sinkPromise.future))(Keep.both)
        .run()

      upstream.firstPull.futureValue shouldBe Done
      // The fused interpreter dispatches the last push and completion before the next async input.
      upstream.send(42, last = true).futureValue shouldBe Done
      sinkPromise.success(Sink.seq[Int])
      result.flatten.futureValue shouldBe Seq(42)
    }

    "stop when the selected sink cancels after upstream has sent its last element" in assertAllStagesStopped {
      val sinkPromise = Promise[Sink[Int, pekko.NotUsed]]()
      val (upstream, result) = Source.fromGraph(new ControlledSource)
        .toMat(Sink.eagerFutureSink(sinkPromise.future))(Keep.both)
        .run()

      upstream.firstPull.futureValue shouldBe Done
      upstream.send(42, last = true).futureValue shouldBe Done
      sinkPromise.success(Sink.cancelled[Int])
      result.futureValue shouldBe pekko.NotUsed
    }

    "reuse the outstanding prefetch when the inner sink requests first" in assertAllStagesStopped {
      val (upstream, inner) = startHandoff()

      inner.demand.invokeWithFeedback(()).futureValue shouldBe Done
      upstream.send(1).futureValue shouldBe Done
      inner.receivedAt(0).futureValue shouldBe 1
      upstream.finish().futureValue shouldBe Done
      inner.completed.futureValue shouldBe Done
    }

    "buffer the prefetched element when it arrives before the inner sink requests" in assertAllStagesStopped {
      val (upstream, inner) = startHandoff()

      upstream.send(2).futureValue shouldBe Done
      inner.demand.invokeWithFeedback(()).futureValue shouldBe Done
      inner.receivedAt(0).futureValue shouldBe 2
      upstream.finish().futureValue shouldBe Done
      inner.completed.futureValue shouldBe Done
    }

    "deliver a buffered last element before completing the inner sink" in assertAllStagesStopped {
      val (upstream, inner) = startHandoff()

      upstream.send(3, last = true).futureValue shouldBe Done
      inner.demand.invokeWithFeedback(()).futureValue shouldBe Done
      inner.receivedAt(0).futureValue shouldBe 3
      inner.completed.futureValue shouldBe Done
    }

    "resume upstream demand after delivering a buffered element" in assertAllStagesStopped {
      val (upstream, inner) = startHandoff(expectedElements = 2)

      upstream.send(20).futureValue shouldBe Done
      inner.demand.invokeWithFeedback(()).futureValue shouldBe Done
      inner.receivedAt(0).futureValue shouldBe 20

      // Observe pending graph events before making the second inner request.
      upstream.awaitProcessedEvents().futureValue shouldBe Done
      upstream.secondPull.isCompleted shouldBe false
      inner.demand.invokeWithFeedback(()).futureValue shouldBe Done
      upstream.secondPull.futureValue shouldBe Done

      upstream.send(21).futureValue shouldBe Done
      inner.receivedAt(1).futureValue shouldBe 21
      upstream.finish().futureValue shouldBe Done
      inner.completed.futureValue shouldBe Done
    }

    "allow sink selection to depend on the first upstream element with one-element prefetch" in assertAllStagesStopped {
      for (explicit <- List(false, true)) {
        val selected = Promise[Sink[Int, Future[Int]]]()
        val source = Source.lazySingle(() => {
          selected.success(Sink.head[Int])
          73
        })
        val sink =
          if (explicit) Sink.eagerFutureSink(selected.future, prefetch = 1)
          else Sink.eagerFutureSink(selected.future)

        withClue(s"Explicit prefetch: $explicit. ") {
          source.runWith(sink).flatten.futureValue shouldBe 73
        }
      }
    }

    "wait for each inner request when prefetch is zero" in assertAllStagesStopped {
      val selected = Promise[Sink[Int, SinkControl]]()
      val (upstream, materialized) = Source.fromGraph(new ControlledSource)
        .toMat(Sink.eagerFutureSink(selected.future, prefetch = 0))(Keep.both)
        .run()

      // The fused interpreter processes earlier graph events before this callback.
      upstream.awaitProcessedEvents().futureValue shouldBe Done
      upstream.firstPull.isCompleted shouldBe false
      selected.success(Sink.fromGraph(new ControlledSink(expectedElements = 2)))
      val inner = materialized.futureValue
      upstream.awaitProcessedEvents().futureValue shouldBe Done
      upstream.firstPull.isCompleted shouldBe false

      inner.demand.invokeWithFeedback(()).futureValue shouldBe Done
      upstream.firstPull.futureValue shouldBe Done
      upstream.send(11).futureValue shouldBe Done
      inner.receivedAt(0).futureValue shouldBe 11
      upstream.awaitProcessedEvents().futureValue shouldBe Done
      upstream.secondPull.isCompleted shouldBe false

      inner.demand.invokeWithFeedback(()).futureValue shouldBe Done
      upstream.secondPull.futureValue shouldBe Done
      upstream.send(22, last = true).futureValue shouldBe Done
      inner.receivedAt(1).futureValue shouldBe 22
      inner.completed.futureValue shouldBe Done
    }

    "cancel without pulling if the selected sink cancels with zero prefetch" in assertAllStagesStopped {
      val selected = Promise[Sink[Int, pekko.NotUsed]]()
      val (upstream, materialized) = Source.fromGraph(new ControlledSource)
        .toMat(Sink.eagerFutureSink(selected.future, prefetch = 0))(Keep.both)
        .run()

      selected.success(Sink.cancelled[Int])
      materialized.futureValue shouldBe pekko.NotUsed
      upstream.cancelled.futureValue shouldBe NoMoreElementsNeeded
      upstream.firstPull.isCompleted shouldBe false
    }

    "deliver a terminal signal received before selection even with zero prefetch" in assertAllStagesStopped {
      for (terminal <- List(None, Some(ex))) {
        val selected = Promise[Sink[Int, SinkControl]]()
        val source = terminal.fold(Source.empty[Int])(Source.failed[Int])
        val (terminated, materialized) = source.watchTermination(Keep.right)
          .toMat(Sink.eagerFutureSink(selected.future, prefetch = 0))(Keep.both)
          .run()

        terminal match {
          case None          => terminated.futureValue shouldBe Done
          case Some(failure) => terminated.failed.futureValue shouldBe theSameInstanceAs(failure)
        }
        selected.success(Sink.fromGraph(new ControlledSink(expectedElements = 0)))
        val inner = materialized.futureValue
        terminal match {
          case None          => inner.completed.futureValue shouldBe Done
          case Some(failure) => inner.completed.failed.futureValue shouldBe theSameInstanceAs(failure)
        }
      }
    }

    "discover a pull-driven empty upstream on the first inner pull with zero prefetch" in assertAllStagesStopped {
      val evaluated = Promise[Done]()
      val source = Source.unfold[Unit, Int](()) { _ =>
        evaluated.success(Done)
        None
      }
      val sink = Sink.fromGraph(new ControlledSink(expectedElements = 0))
      val inner = source.runWith(Sink.eagerFutureSink(Future.successful(sink), prefetch = 0)).futureValue

      evaluated.isCompleted shouldBe false
      inner.demand.invokeWithFeedback(()).futureValue shouldBe Done
      evaluated.future.futureValue shouldBe Done
      inner.completed.futureValue shouldBe Done
    }

    "reject prefetch counts other than zero or one at construction" in {
      val selected = Future.successful(Sink.ignore)
      for (invalid <- List(-1, 2))
        intercept[IllegalArgumentException](Sink.eagerFutureSink(selected, prefetch = invalid))
    }

    "handle an empty stream with an already-completed future" in {
      val result = Source
        .empty[Int]
        .toMat(Sink.eagerFutureSink(Future.successful(Sink.seq[Int])))(Keep.right)
        .run()
        .flatten

      result.futureValue shouldBe Seq.empty
    }

    "handle an empty stream with a pending future" in assertAllStagesStopped {
      val sinkPromise = Promise[Sink[Int, Future[Seq[Int]]]]()
      val (upstreamFinished, result) = Source
        .empty[Int]
        .watchTermination(Keep.right)
        .toMat(Sink.eagerFutureSink(sinkPromise.future))(Keep.both)
        .run()

      upstreamFinished.futureValue shouldBe Done
      sinkPromise.success(Sink.seq[Int])
      result.flatten.futureValue shouldBe Seq.empty
    }

    "propagate failure when the future fails" in {
      val result = Source(List(1, 2, 3))
        .toMat(Sink.eagerFutureSink(Future.failed[Sink[Int, Future[Seq[Int]]]](ex)))(Keep.right)
        .run()
        .flatten

      result.failed.futureValue shouldBe ex
    }

    "propagate upstream failure" in {
      val result = Source
        .failed[Int](ex)
        .toMat(Sink.eagerFutureSink(Future.successful(Sink.seq[Int])))(Keep.right)
        .run()
        .flatten

      result.failed.futureValue shouldBe ex
    }

    "propagate upstream failure when the future is still pending" in {
      val sinkPromise = Promise[Sink[Int, Future[Seq[Int]]]]()
      val result = Source
        .failed[Int](ex)
        .toMat(Sink.eagerFutureSink(sinkPromise.future))(Keep.right)
        .run()
        .flatten

      sinkPromise.success(Sink.seq[Int])
      result.failed.futureValue shouldBe ex
    }

    "fail the selected sink without delivering an element buffered before upstream failed" in assertAllStagesStopped {
      val sinkPromise = Promise[Sink[Int, Future[Int]]]()
      val (upstream, result) = Source.fromGraph(new ControlledSource)
        .toMat(Sink.eagerFutureSink(sinkPromise.future))(Keep.both)
        .run()

      upstream.firstPull.futureValue shouldBe Done
      upstream.send(1).futureValue shouldBe Done
      upstream.awaitProcessedEvents().futureValue shouldBe Done
      upstream.fail(ex).futureValue shouldBe Done
      // Sink.head would succeed if the buffered element were delivered before the failure.
      sinkPromise.success(Sink.head[Int])
      result.futureValue.failed.futureValue shouldBe theSameInstanceAs(ex)
    }

    "propagate upstream failure while the prefetched element is waiting for inner demand" in assertAllStagesStopped {
      val (upstream, inner) = startHandoff()
      val failure = TE("upstream failed after sink selection")

      // The selected sink does not request elements; the eager sink still has its initial pull.
      upstream.send(1).futureValue shouldBe Done
      upstream.awaitProcessedEvents().futureValue shouldBe Done
      upstream.fail(failure).futureValue shouldBe Done

      inner.completed.failed.futureValue shouldBe theSameInstanceAs(failure)
      inner.receivedAt(0).failed.futureValue shouldBe theSameInstanceAs(failure)
    }

    "work with Sink.fold on a non-empty stream" in {
      val result = Source(List(1, 2, 3))
        .toMat(Sink.eagerFutureSink(Future.successful(Sink.fold[Int, Int](0)(_ + _))))(Keep.right)
        .run()
        .flatten

      result.futureValue shouldBe 6
    }

    "work with Sink.fold on an empty stream" in {
      val result = Source
        .empty[Int]
        .toMat(Sink.eagerFutureSink(Future.successful(Sink.fold[Int, Int](0)(_ + _))))(Keep.right)
        .run()
        .flatten

      result.futureValue shouldBe 0
    }

    "not throw NeverMaterializedException on empty stream (unlike futureSink)" in {
      val result = Source
        .empty[Int]
        .toMat(Sink.eagerFutureSink(Future.successful(Sink.seq[Int])))(Keep.right)
        .run()
        .flatten

      result.futureValue shouldBe Seq.empty
    }

    "materialize inner sink immediately when the future is already completed (even with no elements yet)" in {
      val innerMatPromise = Promise[Unit]()
      val sink = Sink.foreach[Int](_ => ()).mapMaterializedValue(_ => innerMatPromise.success(()))
      val sinkFuture = Future.successful(sink)

      Source.maybe[Int]
        .toMat(Sink.eagerFutureSink(sinkFuture))(Keep.right)
        .run()

      innerMatPromise.future.futureValue shouldBe (())
    }

    "cancel upstream when inner sink cancels" in {
      val result = Source(List(1, 2, 3, 4, 5))
        .toMat(Sink.eagerFutureSink(Future.successful(Sink.head[Int])))(Keep.right)
        .run()
        .flatten

      result.futureValue shouldBe 1
    }

    "preserve the selected sink failure when cancelling an open upstream" in assertAllStagesStopped {
      val failure = TE("selected sink failed")
      val sinkPromise = Promise[Sink[Int, Future[Done]]]()
      val (upstream, result) = Source.fromGraph(new ControlledSource)
        .toMat(Sink.eagerFutureSink(sinkPromise.future))(Keep.both)
        .run()

      upstream.firstPull.futureValue shouldBe Done
      sinkPromise.success(Sink.foreach[Int](_ => throw failure))
      val selectedResult = result.futureValue
      // Do not end the upstream: its outlet must be open when the selected sink fails.
      upstream.send(1).futureValue shouldBe Done

      selectedResult.failed.futureValue shouldBe theSameInstanceAs(failure)
      upstream.cancelled.futureValue shouldBe theSameInstanceAs(failure)
    }

    "propagate failure when the future fails late" in {
      val sinkPromise = Promise[Sink[Int, Future[Seq[Int]]]]()
      val result = Source(List(1, 2, 3))
        .toMat(Sink.eagerFutureSink(sinkPromise.future))(Keep.right)
        .run()

      sinkPromise.failure(ex)
      result.failed.futureValue shouldBe ex
    }

    "fail the materialized value on abrupt termination with an element buffered before sink selection" in {
      val mat = Materializer(system)
      val sinkPromise = Promise[Sink[Int, Future[Seq[Int]]]]()
      val result = try {
        val (upstream, result) = Source.fromGraph(new ControlledSource)
          .toMat(Sink.eagerFutureSink(sinkPromise.future))(Keep.both)
          .run()(mat)

        upstream.firstPull.futureValue shouldBe Done
        upstream.send(1).futureValue shouldBe Done
        upstream.awaitProcessedEvents().futureValue shouldBe Done
        result
      } finally mat.shutdown()

      result.failed.futureValue shouldBe an[AbruptStageTerminationException]
    }
  }
}
