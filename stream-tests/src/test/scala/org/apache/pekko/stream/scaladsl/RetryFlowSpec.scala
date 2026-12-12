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

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS

import scala.concurrent.duration._
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.ActorRef
import pekko.stream.{ ActorAttributes, Attributes, FlowShape, Inlet, Outlet, OverflowStrategy, SourceShape }
import pekko.stream.SubscriptionWithCancelException.NoMoreElementsNeeded
import pekko.stream.stage.{ AsyncCallback, GraphStageLogic, GraphStageWithMaterializedValue, InHandler, OutHandler }
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped
import pekko.stream.testkit.{ StreamSpec, TestPublisher, TestSubscriber }
import pekko.testkit.{ ExplicitlyTriggeredScheduler, TestProbe }

import org.scalatest.matchers.{ MatchResult, Matcher }

class RetryFlowSpec extends StreamSpec("""
    pekko.stream.materializer.initial-input-buffer-size = 1
    pekko.stream.materializer.max-input-buffer-size = 1
  """) with CustomMatchers {

  final val Failed = new Exception("prepared failure")
  final val FailedElem: Try[Int] = Failure(Failed)

  val failEvenValuesFlow: FlowWithContext[Int, Int, Try[Int], Int, NotUsed] =
    FlowWithContext.fromTuples(Flow.fromFunction {
      case (i, ctx) if i % 2 == 0 => (FailedElem, ctx)
      case (i, ctx)               => (Success(i), ctx)
    })

  val failAllValuesFlow: FlowWithContext[Int, Int, Try[Int], Int, NotUsed] =
    FlowWithContext.fromTuples(Flow.fromFunction {
      case (_, j) => (FailedElem, j)
    })

  val alwaysRecoveringFunc: ((Int, Int), (Try[Int], Int)) => Option[(Int, Int)] = {
    case (_, (Failure(_), i)) => Some(i -> i)
    case _                    => None
  }

  /** increments the value and the context with every failure */
  def incrementFailedValues[OutData](in: (Int, Int), out: (Try[OutData], Int)): Option[(Int, Int)] = {
    (in, out) match {
      case ((in, _), (Failure(_), outCtx)) => Some((in + 1, outCtx + 1))
      case _                               => None
    }
  }

  "RetryFlow.withBackoff" should {

    val failEvenValuesFlow: Flow[Int, Try[Int], NotUsed] =
      Flow.fromFunction {
        case i if i % 2 == 0 => FailedElem
        case i               => Success(i)
      }

    def incrementFailedValues[OutData](in: Int, out: Try[OutData]): Option[Int] = {
      (in, out) match {
        case (in, Failure(_)) => Some(in + 1)
        case _                => None
      }
    }

    "send elements through" in {
      val sink =
        Source(List(13, 17, 19, 23, 27))
          .via(
            RetryFlow.withBackoff(10.millis, 5.second, 0d, maxRetries = 3, failEvenValuesFlow)(incrementFailedValues))
          .runWith(Sink.seq)
      sink.futureValue should contain inOrderElementsOf List(
        Success(13),
        Success(17),
        Success(19),
        Success(23),
        Success(27))
    }

    "allow retrying a successful element" in {
      // #withBackoff-demo
      val flow: Flow[Int, Int, NotUsed] = // ???
        // #withBackoff-demo
        Flow.fromFunction(i => i / 2)

      // #withBackoff-demo

      val retryFlow: Flow[Int, Int, NotUsed] =
        RetryFlow.withBackoff(minBackoff = 10.millis, maxBackoff = 5.seconds, randomFactor = 0d, maxRetries = 3, flow)(
          decideRetry = {
            case (_, result) if result > 0 => Some(result)
            case _                         => None
          })
      // #withBackoff-demo

      val (source, sink) = TestSource[Int]().via(retryFlow).toMat(TestSink())(Keep.both).run()

      sink.request(4)

      source.sendNext(5)
      sink.expectNext(0)

      source.sendNext(2)
      sink.expectNext(0)

      source.sendComplete()
      sink.expectComplete()
    }

    "retry up to maxRetries times and then return failed element" in {

      // The flow will ignore input and always return -1
      val flow: Flow[Int, Int, NotUsed] = Flow[Int].map(_ => -1)

      // The retry flow will retry on negative input values
      val retryFlow: Flow[Int, Int, NotUsed] =
        RetryFlow.withBackoff(minBackoff = 10.millis, maxBackoff = 100.millis, randomFactor = 0d, maxRetries = 5, flow)(
          decideRetry = {
            case (x, result) if result < 0 => Some(x)
            case (_, _)                    => None
          })

      val (source, sink) = TestSource[Int]().via(retryFlow).toMat(TestSink())(Keep.both).run()

      sink.request(5)

      source.sendNext(1)

      // The sink will get -1 after the retryFlow has retried maxRetries number of times
      sink.expectNext(-1)

      source.sendComplete()
      sink.expectComplete()
    }
  }

  "RetryFlow.withBackoffAndContext" should {

    "send elements through" in {
      val sink =
        Source(List(13, 17, 19, 23, 27).map(_ -> 0))
          .via(RetryFlow.withBackoffAndContext(10.millis, 5.second, 0d, maxRetries = 3, failEvenValuesFlow)(
            incrementFailedValues))
          .runWith(Sink.seq)
      sink.futureValue should contain inOrderElementsOf List(
        Success(13) -> 0,
        Success(17) -> 0,
        Success(19) -> 0,
        Success(23) -> 0,
        Success(27) -> 0)
    }

    "send failures through (after retrying)" in {
      val maxRetries = 2
      val sink =
        Source(List(13, 17).map(_ -> 0))
          .via(RetryFlow.withBackoffAndContext(1.millis, 5.millis, 0d, maxRetries, failAllValuesFlow)(
            incrementFailedValues))
          .runWith(Sink.seq)
      sink.futureValue should contain inOrderElementsOf List(FailedElem -> maxRetries, FailedElem -> maxRetries)
    }

    "send elements through (with retrying)" in {
      val sink =
        Source(List(12, 13, 14).map(_ -> 0))
          .via(RetryFlow.withBackoffAndContext(1.millis, 5.millis, 0d, maxRetries = 3, failEvenValuesFlow)(
            incrementFailedValues))
          .runWith(Sink.seq)
      sink.futureValue should contain inOrderElementsOf List(Success(13) -> 1, Success(13) -> 0, Success(15) -> 1)
    }

    "allow retrying a successful element" in {
      class SomeContext

      // #retry-success
      val flow: FlowWithContext[Int, SomeContext, Int, SomeContext, NotUsed] = // ???
        // #retry-success
        FlowWithContext.fromTuples[Int, SomeContext, Int, SomeContext, NotUsed](Flow.fromFunction {
          case (i, ctx) => i / 2 -> ctx
        })

      // #retry-success

      val retryFlow: FlowWithContext[Int, SomeContext, Int, SomeContext, NotUsed] =
        RetryFlow.withBackoffAndContext(
          minBackoff = 10.millis,
          maxBackoff = 5.seconds,
          randomFactor = 0d,
          maxRetries = 3,
          flow)(decideRetry = {
          case ((_, _), (result, ctx)) if result > 0 => Some(result -> ctx)
          case _                                     => None
        })
      // #retry-success

      val (source, sink) = TestSource[(Int, SomeContext)]().via(retryFlow).toMat(TestSink())(Keep.both).run()

      sink.request(4)

      val ctx = new SomeContext
      source.sendNext(5 -> ctx)
      sink.expectNext(0 -> ctx)

      source.sendNext(2 -> ctx)
      sink.expectNext(0 -> ctx)

      source.sendComplete()
      sink.expectComplete()
    }

    "work with a buffer in the inner flow" in {
      val flow: FlowWithContext[Int, Int, Try[Int], Int, NotUsed] =
        FlowWithContext.fromTuples(Flow[(Int, Int)].buffer(10, OverflowStrategy.backpressure).via(failEvenValuesFlow))
      val (source, sink) = TestSource[(Int, Int)]()
        .via(RetryFlow.withBackoffAndContext(10.millis, 5.seconds, 0d, 3, flow)((_, _) => None))
        .toMat(TestSink())(Keep.both)
        .run()

      sink.request(99)

      source.sendNext(1 -> 0)
      source.sendNext(3 -> 0)
      sink.expectNext(Success(1) -> 0)
      sink.expectNext(Success(3) -> 0)
    }

  }

  "Backing off" should {
    "have min backoff" in {
      val minBackoff = 200.millis
      val (source, sink) = TestSource[(Int, Int)]()
        .via(RetryFlow.withBackoffAndContext(minBackoff, 5.second, 0d, 3, failEvenValuesFlow)(incrementFailedValues))
        .toMat(TestSink())(Keep.both)
        .run()

      sink.request(99)

      source.sendNext(1 -> 0)
      sink.expectNext(80.millis, Success(1) -> 0)

      source.sendNext(2 -> 0)
      sink.expectNoMessage(minBackoff)
      sink.expectNext(Success(3) -> 1)
    }

    "use min backoff for every try" in {
      val minBackoff = 50.millis
      val maxRetries = 3
      val (source, sink) = TestSource[(Int, Int)]()
        .via(RetryFlow.withBackoffAndContext(minBackoff, 5.seconds, 0d, maxRetries, failAllValuesFlow)(
          incrementFailedValues))
        .toMat(TestSink())(Keep.both)
        .run()

      sink.request(1)

      source.sendNext(10 -> 0)
      sink.expectNoMessage(minBackoff * maxRetries)
      sink.expectNext(FailedElem -> maxRetries)
    }

    "exponentially backoff between retries" in {
      val NumRetries = 7

      val nanoTimeOffset = System.nanoTime()
      case class State(retriedAt: List[Long])

      val flow = FlowWithContext.fromTuples[State, NotUsed, State, NotUsed, NotUsed](Flow.fromFunction {
        case (State(retriedAt), _) => State(System.nanoTime - nanoTimeOffset :: retriedAt) -> NotUsed
      })

      val (source, sink) = TestSource[(State, NotUsed)]()
        .via(RetryFlow.withBackoffAndContext(10.millis, 5.seconds, 0d, NumRetries, flow) {
          case (_, (s, _)) => Some(s -> NotUsed)
        })
        .toMat(TestSink())(Keep.both)
        .run()

      sink.request(1)

      source.sendNext(State(Nil) -> NotUsed)
      val (State(retriedAt), _) = sink.expectNext()

      val timesBetweenRetries = retriedAt
        .sliding(2)
        .collect {
          case before :: after :: Nil => before - after
        }
        .toIndexedSeq

      timesBetweenRetries.reverse should strictlyIncrease

      source.sendComplete()
      sink.expectComplete()
    }

  }

  "Aborting" should {
    "propagate error from upstream" in {
      val retryFlow: FlowWithContext[Int, Int, Try[Int], Int, NotUsed] =
        RetryFlow.withBackoffAndContext(
          minBackoff = 10.millis,
          maxBackoff = 5.seconds,
          randomFactor = 0d,
          maxRetries = 3,
          flow = failEvenValuesFlow)(decideRetry = {
          case ((in, _), (Failure(_), ctx)) => Some((in + 1, ctx))
          case _                            => None
        })

      val (source, sink) = TestSource[(Int, Int)]().via(retryFlow).toMat(TestSink())(Keep.both).run()

      sink.request(99)

      source.sendNext(1 -> 1)
      sink.expectNext(Success(1) -> 1)

      source.sendNext(2 -> 2)
      sink.expectNext(Success(3) -> 2)

      source.sendError(Failed)
      sink.expectError(Failed)
    }

    "propagate error from upstream on start" in new AllSucceedBench[Int, Int, Int] {
      externalOut.request(99)
      externalIn.sendError(Failed)
      externalOut.expectError(Failed)
    }

    "propagate error from upstream before start" in new AllSucceedBench[Int, Int, Int] {
      externalIn.sendError(Failed)
      externalOut.request(1)
      externalOut.expectError(Failed)
    }

    "propagate error on the inner flow after start" in new AllSucceedBench[Int, Int, Int] {
      externalOut.request(99)

      // send one element through
      externalIn.sendNext(1 -> 0)
      internalOut.requestNext(1 -> 0)
      internalIn.sendNext(1 -> 0)
      externalOut.expectNext(1 -> 0)

      // fail inner flow
      internalIn.sendError(Failed)
      externalOut.expectError(Failed)
      externalIn.expectCancellation()
    }

    "propagate error on the inner flow on start" in new AllSucceedBench[Int, Int, Int] {
      externalOut.request(29)
      internalIn.sendError(Failed)
      externalOut.expectError(Failed)
      externalIn.expectCancellation()
    }

    "propagate non-error cancel on the inner flow on start" in new AllSucceedBench[Int, Int, Int] {
      externalOut.request(29)
      internalOut.cancel()
      externalOut.expectComplete()
      externalIn.expectCancellation()
    }

    "propagate error on the inner flow before start" in new AllSucceedBench[Int, Int, Int] {
      internalIn.sendError(Failed)
      externalOut.request(13)
      externalOut.expectError(Failed)
      externalIn.expectCancellation()
    }

    "propagate error before the RetryFlow, while on retry spin" in new ConstructBench[Int, Int, Int]((v, _) =>
      Some(v)) {
      externalOut.request(92)
      // spinning message
      externalIn.sendNext(1 -> 0)
      internalOut.requestNext(1 -> 0)
      internalIn.sendNext(1 -> 0)
      internalOut.requestNext(1 -> 0)

      externalOut.expectNoMessage()
      externalIn.sendError(Failed)
      externalOut.expectError(Failed)
    }

    "propagate error on the inner flow, while on retry spin" in new ConstructBench[Int, Int, Int]((v, _) => Some(v)) {
      externalOut.request(35)
      // spinning message
      externalIn.sendNext(1 -> 0)
      internalOut.requestNext(1 -> 0)
      internalIn.sendNext(1 -> 0)
      internalOut.requestNext(1 -> 0)

      externalOut.expectNoMessage()
      internalIn.sendError(Failed)
      externalOut.expectError(Failed)
      externalIn.expectCancellation()
    }

    "allow for downstream cancel while element is in flow" in new ConstructBench[Int, Int, Int]((v, _) => Some(v)) {
      externalOut.request(78)
      // spinning message
      externalIn.sendNext(1 -> 0)
      internalOut.requestNext(1 -> 0)

      externalOut.cancel()

      internalIn.expectCancellation()
      externalIn.expectCancellation()
    }

    "allow for downstream cancel while retry is backing off" in new ConstructBench[Int, Int, Int]((v, _) => Some(v)) {
      externalOut.request(35)
      // spinning message
      externalIn.sendNext(1 -> 0)
      internalOut.requestNext(1 -> 0)
      internalIn.sendNext(1 -> 0)

      externalOut.cancel()

      internalIn.expectCancellation()
      externalIn.expectCancellation()
    }

    "finish only after processing all elements in stream" in new AllSucceedBench[Int, Int, Int] {
      externalOut.request(32)

      // send one element and complete
      externalIn.sendNext(1 -> 0)
      externalIn.sendComplete()

      internalOut.requestNext(1 -> 0)
      internalIn.sendNext(1 -> 0)
      externalOut.requestNext(1 -> 0)

      externalOut.expectComplete()
    }
  }

  "Coordinator" should {

    type InData = String
    type Ctx2 = Int
    type OutData = Try[String]

    "send elements across" in new AllSucceedBench[InData, Ctx2, OutData] {
      // push element
      val elA = "A" -> 123
      externalIn.sendNext(elA)

      // let element go via retryable flow
      internalOut.requestNext(elA)
      private val resA = Success("result A") -> 123
      internalIn.sendNext(resA)

      // expect result
      externalOut.requestNext(resA)
    }

    "retry for a failure" in new ConstructBench[InData, Ctx2, OutData]((_, out) =>
      out._1 match {
        case Success(_) => None
        case Failure(_) => Some("A'" -> 2)
      }) {
      // demand on stream end
      externalOut.request(1)

      // push element
      val element1 = "A" -> 1
      externalIn.sendNext(element1)

      // let element go via retryable flow
      internalOut.requestNext(element1)
      internalIn.sendNext(Failure(new RuntimeException("boom")) -> 1)

      // let element go via retryable flow
      val try2 = internalOut.requestNext(3.seconds)
      try2._1 shouldBe "A'"
      try2._2 shouldBe 2
      val res1 = Success("Ares") -> 1
      internalIn.sendNext(res1)

      // expect result
      externalOut.requestNext(res1)
    }

    "fail if inner flow emits twice" in new AllSucceedBench[InData, Ctx2, OutData] {
      externalOut.request(99)

      // push element
      val elA = "A" -> 123
      externalIn.sendNext(elA)

      // let element go via retryable flow
      internalOut.requestNext(elA)
      val resA = Success("result A") -> 123
      internalIn.sendNext(resA)
      internalIn.sendNext(Success("result B") -> 222)

      // expect result
      externalOut.requestNext(resA)
      externalOut.expectError() shouldBe an[IllegalStateException]
    }

    "allow more demand in inner flow (but never pass in more than one element into the retrying cycle)" in
    new AllSucceedBench[
      InData, Ctx2, OutData] {
      externalOut.request(1)
      internalIn.expectRequest() shouldBe 1L
      internalOut.request(1)
      externalIn.expectRequest() shouldBe 1L

      // push element
      val elA = "A" -> 123
      externalIn.sendNext(elA)

      // let element go via retryable flow
      internalOut.expectNext(elA)

      // more demand on retryable flow
      internalOut.request(1)
      internalOut.expectNoMessage(50.millis)

      // emit from retryable flow, push to external
      val resA = Success("result A") -> 123
      internalIn.sendNext(resA)

      // element should NOT reach internal before pushed from externalOut
      internalOut.expectNoMessage(50.millis)

      // put a new element in external in buffer
      val elB = "B" -> 567
      externalIn.sendNext(elB)
      // element reaches internal flow before elA has bean fetched from externalOut
      internalOut.expectNext(elB)

      externalOut.expectNext(resA)
    }
  }

  class ConstructBench[In, Ctx, Out](retryWith: ((In, Ctx), (Out, Ctx)) => Option[(In, Ctx)]) {

    val throughDangerousFlow
        : FlowWithContext[In, Ctx, Out, Ctx, (TestSubscriber.Probe[(In, Ctx)], TestPublisher.Probe[(Out, Ctx)])] =
      FlowWithContext.fromTuples(
        Flow.fromSinkAndSourceMat(TestSink[(In, Ctx)](), TestSource[(Out, Ctx)]())(Keep.both))

    val ((externalIn, (internalOut, internalIn)), externalOut) =
      TestSource[(In, Ctx)]()
        .viaMat(
          RetryFlow.withBackoffAndContext(
            minBackoff = 10.millis,
            maxBackoff = 1.second,
            randomFactor = 0d,
            maxRetries = 3,
            throughDangerousFlow)(retryWith))(Keep.both)
        .toMat(TestSink[(Out, Ctx)]())(Keep.both)
        .run()
  }

  class AllSucceedBench[In, Ctx, Out] extends ConstructBench[In, Ctx, Out]((_, _) => None)

}

private object RetryFlowLifecycleSpec {
  sealed trait Command
  case object Read extends Command
  final case class Respond(value: Int) extends Command
  final case class RespondAndFailInput(value: Int) extends Command
  case object CancelInput extends Command
  final case class CloseBoth(afterCancel: () => Unit) extends Command
  case object CompleteOutput extends Command
  case object FailOutput extends Command
  case object ResponseDemand
  case object InputDemand
  case object InputCancelled
}

class RetryFlowLifecycleSpec extends StreamSpec(
      s"""pekko.scheduler.implementation = "${classOf[ExplicitlyTriggeredScheduler].getName}" """) {
  import RetryFlowLifecycleSpec._

  private val failure = new IllegalStateException("wrapped flow failed")

  // Model the wrapped flow only. Requests on the inlet and responses on the outlet are
  // driven independently, with no extra boundary or prefetch between it and RetryFlow.
  private final class ControlledInner(events: ActorRef)
      extends GraphStageWithMaterializedValue[FlowShape[Int, Int], AsyncCallback[Command]] {
    private val in = Inlet[Int]("retryTest.in")
    private val out = Outlet[Int]("retryTest.out")
    override val shape: FlowShape[Int, Int] = FlowShape(in, out)

    override def createLogicAndMaterializedValue(attributes: Attributes): (GraphStageLogic, AsyncCallback[Command]) = {
      class Logic extends GraphStageLogic(shape) {
        val control: AsyncCallback[Command] = getAsyncCallback {
          case Read                       => pull(in)
          case Respond(value)             => push(out, value)
          case CancelInput                => cancel(in, NoMoreElementsNeeded)
          case RespondAndFailInput(value) =>
            push(out, value)
            cancel(in, failure)
          case CloseBoth(afterCancel) =>
            cancel(in, NoMoreElementsNeeded)
            afterCancel()
            complete(out)
          case CompleteOutput => complete(out)
          case FailOutput     => fail(out, failure)
        }
        setHandler(in,
          new InHandler {
            override def onPush(): Unit = events ! grab(in)
            override def onUpstreamFinish(): Unit = ()
          })
        setHandler(out,
          new OutHandler {
            override def onPull(): Unit = events ! ResponseDemand
          })
      }
      val logic = new Logic
      (logic, logic.control)
    }
  }

  private final class ControlledUpstream(events: ActorRef, afterPush: () => Unit)
      extends GraphStageWithMaterializedValue[SourceShape[Int], AsyncCallback[Int]] {
    private val out = Outlet[Int]("retryTest.source.out")
    override val shape: SourceShape[Int] = SourceShape(out)

    override def createLogicAndMaterializedValue(attributes: Attributes): (GraphStageLogic, AsyncCallback[Int]) = {
      class Logic extends GraphStageLogic(shape) with OutHandler {
        val send: AsyncCallback[Int] = getAsyncCallback { value =>
          push(out, value)
          afterPush()
        }
        override def onPull(): Unit = events ! InputDemand
        override def onDownstreamFinish(cause: Throwable): Unit = {
          events ! InputCancelled
          super.onDownstreamFinish(cause)
        }
        setHandler(out, this)
      }
      val logic = new Logic
      (logic, logic.send)
    }
  }

  private final class Bench(
      backoff: FiniteDuration = Duration.Zero,
      attributes: Attributes = Attributes.none) {
    val inner = TestProbe()
    val retryFlow = RetryFlow.withBackoff(backoff, 1.second, 0d, 1, Flow.fromGraph(new ControlledInner(inner.ref))) {
      (in, result) => if (result == -1) Some(in + 1) else None
    }
    val ((upstream, control), downstream) =
      TestSource[Int]().viaMat(retryFlow)(Keep.both).toMat(TestSink[Int]())(Keep.both).withAttributes(attributes).run()

    def send(command: Command): Unit = control.invokeWithFeedback(command).futureValue shouldBe Done

    def startAttempt(): Unit = {
      downstream.request(1)
      inner.expectMsg(ResponseDemand)
      send(Read)
      upstream.sendNext(10)
      inner.expectMsg(10)
    }

    def startRetry(): Unit = {
      send(Respond(-1))
      // RetryFlow has already scheduled the retry when the wrapped flow observes this pull.
      inner.expectMsg(ResponseDemand)
    }

    def expectLastResult(result: Int): Unit = {
      downstream.expectNext(result)
      downstream.expectComplete()
      upstream.expectCancellation()
    }
  }

  "RetryFlow lifecycle" should {
    "wait for wrapped-flow demand when the zero-delay retry timer fires first" in assertAllStagesStopped {
      val bench = new Bench()
      bench.startAttempt()
      // With ExplicitlyTriggeredScheduler the zero-delay callback is enqueued in the same
      // interpreter before the test sends its next command. No elapsed wall-clock delay is needed.
      bench.startRetry()
      bench.send(Read)
      bench.inner.expectMsg(11)
      bench.send(Respond(11))
      bench.downstream.expectNext(11)

      bench.downstream.request(1)
      bench.inner.expectMsg(ResponseDemand)
      bench.send(Read)
      bench.upstream.sendNext(20)
      bench.inner.expectMsg(20)
      bench.send(Respond(20))
      bench.downstream.expectNext(20)
      bench.upstream.sendComplete()
      bench.downstream.expectComplete()
    }

    for ((backoff, state) <- Seq(1.second -> "during backoff", Duration.Zero -> "while awaiting demand")) {
      s"emit the last result and complete when the wrapped input cancels $state" in assertAllStagesStopped {
        val bench = new Bench(backoff)
        bench.startAttempt()
        bench.startRetry()
        bench.send(CancelInput)
        bench.expectLastResult(-1)
      }
    }

    for ((result, description) <- Seq(-1 -> "retryable", 42 -> "non-retryable")) {
      s"emit a final $description result after the wrapped input cancels" in assertAllStagesStopped {
        val bench = new Bench()
        bench.startAttempt()
        bench.send(CancelInput)
        bench.send(Respond(result))
        bench.expectLastResult(result)
      }
    }

    "reject another response before the retry has been sent" in assertAllStagesStopped {
      val bench = new Bench(1.second)
      bench.startAttempt()
      bench.startRetry()
      bench.send(Respond(42))
      bench.downstream.expectError().getMessage should include("the flow must be one-in one-out")
      bench.upstream.expectCancellation()
    }

    "complete when the wrapped input cancels before the first attempt can reach it" in assertAllStagesStopped {
      val firstPushQueued = new CountDownLatch(1)
      val cancelQueued = new CountDownLatch(1)
      val outer = TestProbe()
      val inner = TestProbe()
      val upstream = Source.fromGraph(new ControlledUpstream(outer.ref,
        () => {
          firstPushQueued.countDown()
          require(cancelQueued.await(5, SECONDS))
        }))
      val retry = RetryFlow.withBackoff(1.second, 1.second, 0d, 1, Flow.fromGraph(new ControlledInner(inner.ref))) {
        (_, _) => None
      }
      val ((send, wrapped), downstream) = upstream
        .viaMat(retry)(Keep.both)
        .toMat(TestSink[Int]())(Keep.both)
        .withAttributes(ActorAttributes.syncProcessingLimit(1))
        .run()

      downstream.request(1)
      inner.expectMsg(ResponseDemand)
      wrapped.invoke(Read)
      outer.expectMsg(InputDemand)
      send.invoke(10)
      try {
        firstPushQueued.await(5, SECONDS) shouldBe true
        // The cancellation callback runs before the actor resumes its queued first input push.
        wrapped.invoke(CancelInput)
      } finally cancelQueued.countDown()
      downstream.expectComplete()
    }

    "keep the last response when the timer runs before the input cancellation is delivered" in assertAllStagesStopped {
      val bench = new Bench(1.second, ActorAttributes.syncProcessingLimit(1))
      bench.startAttempt()
      bench.send(Read)
      bench.startRetry()

      val inputCancelled = new CountDownLatch(1)
      val timerEnqueued = new CountDownLatch(1)
      bench.control.invoke(CloseBoth(() => {
        inputCancelled.countDown()
        require(timerEnqueued.await(5, SECONDS))
      }))
      try {
        inputCancelled.await(5, SECONDS) shouldBe true
        // Enqueue the timer before the fused interpreter can process the cancellation on its next turn.
        system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler].timePasses(1.second)
      } finally timerEnqueued.countDown()

      bench.expectLastResult(-1)
    }

    "emit the last result when the wrapped output completes during backoff" in assertAllStagesStopped {
      val bench = new Bench(1.second)
      bench.startAttempt()
      bench.startRetry()
      bench.send(CompleteOutput)
      bench.expectLastResult(-1)
    }

    "complete without a result when the wrapped flow finishes its in-flight attempt without a response" in
    assertAllStagesStopped {
      val bench = new Bench()
      bench.startAttempt()
      bench.send(CancelInput)
      bench.send(CompleteOutput)
      bench.downstream.expectComplete()
      bench.upstream.expectCancellation()
    }

    "not replay an earlier response after a retry has been sent" in assertAllStagesStopped {
      val bench = new Bench()
      bench.startAttempt()
      bench.startRetry()
      bench.send(Read)
      bench.inner.expectMsg(11)
      bench.send(CancelInput)
      bench.send(CompleteOutput)
      bench.downstream.expectComplete()
      bench.upstream.expectCancellation()
    }

    "propagate failure of the wrapped output after input cancellation" in assertAllStagesStopped {
      val bench = new Bench()
      bench.startAttempt()
      bench.send(CancelInput)
      bench.send(FailOutput)
      bench.downstream.expectError(failure)
      bench.upstream.expectCancellation()
    }

    "preserve a queued failure after a finite source completes" in assertAllStagesStopped {
      val inner = TestProbe()
      val retry =
        RetryFlow.withBackoff(Duration.Zero, 1.second, 0d, 1, Flow.fromGraph(new ControlledInner(inner.ref))) {
          (_, _) => None
        }
      val (control, downstream) = Source.single(10)
        .viaMat(retry)(Keep.right)
        .toMat(TestSink[Int]())(Keep.both)
        .withAttributes(ActorAttributes.fuzzingMode(false))
        .run()
      downstream.request(1)
      inner.expectMsg(ResponseDemand)
      control.invokeWithFeedback(Read).futureValue shouldBe Done
      inner.expectMsg(10)
      control.invokeWithFeedback(RespondAndFailInput(10)).futureValue shouldBe Done
      // The failure may overtake the response, but must not become normal completion.
      downstream.expectNextOrError() match {
        case Left(cause)  => cause shouldBe failure
        case Right(value) =>
          value shouldBe 10
          downstream.expectError(failure)
      }
    }

    "propagate a queued input failure when the final response is emitted" in assertAllStagesStopped {
      val bench = new Bench(attributes = ActorAttributes.fuzzingMode(false))
      bench.startAttempt()
      bench.send(Read)
      bench.send(RespondAndFailInput(10))
      // A failure can overtake a buffered result, but must never become normal completion.
      bench.downstream.expectNextOrError() match {
        case Left(cause)  => cause shouldBe failure
        case Right(value) =>
          value shouldBe 10
          bench.downstream.expectError(failure)
      }
      bench.upstream.expectCancellationWithCause(failure)
    }

    "not request another input after delivering the last response from a prefetched wrapped flow" in
    assertAllStagesStopped {
      val outer = TestProbe()
      val inner = Flow[Int].buffer(1, OverflowStrategy.backpressure).take(1)
      val retry = RetryFlow.withBackoff(Duration.Zero, 1.second, 0d, 1, inner)((_, _) => None)
      val (send, downstream) = Source.fromGraph(new ControlledUpstream(outer.ref, () => ()))
        .via(retry)
        .toMat(TestSink[Int]())(Keep.both)
        .withAttributes(ActorAttributes.fuzzingMode(false))
        .run()

      downstream.request(2)
      outer.expectMsg(InputDemand)
      send.invoke(10)
      downstream.expectNext(10).expectComplete()
      outer.expectMsg(InputCancelled)
    }

    "emit the result of take even when it would otherwise be retried" in assertAllStagesStopped {
      val retry = RetryFlow.withBackoff(Duration.Zero, 1.second, 0d, 1, Flow[Int].take(1)) { (in, _) =>
        Some(in + 1)
      }
      Source(1 to 3).via(retry).runWith(Sink.seq).futureValue shouldBe Seq(1)
    }
  }
}

trait CustomMatchers {

  class StrictlyIncreasesMatcher() extends Matcher[Seq[Long]] {

    def apply(left: Seq[Long]): MatchResult = {
      val result = left.sliding(2).map(pair => pair.head < pair.last).reduceOption(_ && _).getOrElse(false)

      MatchResult(
        result,
        s"""Collection $left elements are not increasing strictly""",
        s"""Collection $left elements are increasing strictly""")
    }
  }

  def strictlyIncrease = new StrictlyIncreasesMatcher()
}
