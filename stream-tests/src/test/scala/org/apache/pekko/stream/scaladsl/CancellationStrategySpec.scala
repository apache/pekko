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

import java.util.concurrent.{ ConcurrentLinkedDeque, RejectedExecutionException }

import scala.concurrent.duration._

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.Cancellable
import pekko.stream.Attributes
import pekko.stream.Attributes.CancellationStrategy
import pekko.stream.Attributes.CancellationStrategy.FailStage
import pekko.stream.BidiShape
import pekko.stream.ClosedShape
import pekko.stream.Inlet
import pekko.stream.Materializer
import pekko.stream.Outlet
import pekko.stream.SharedKillSwitch
import pekko.stream.SubscriptionWithCancelException
import pekko.stream.UniformFanOutShape
import pekko.stream.impl.fusing.GraphStages.SimpleLinearGraphStage
import pekko.stream.impl.fusing.NoMaterializer
import pekko.stream.snapshot.ConnectionSnapshot
import pekko.stream.snapshot.MaterializerState
import pekko.stream.stage.GraphStage
import pekko.stream.stage.GraphStageLogic
import pekko.stream.stage.InHandler
import pekko.stream.stage.OutHandler
import pekko.stream.stage.StageLogging
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.Utils.TE
import pekko.testkit.WithLogCapturing
import pekko.testkit._

class CancellationStrategySpec extends StreamSpec("""pekko.loglevel = DEBUG
       pekko.loggers = ["org.apache.pekko.testkit.SilenceAllTestEventListener"]""") with WithLogCapturing {
  "CancellationStrategyAttribute" should {
    "support strategies" should {
      "CompleteStage" should {
        "complete if no failure cancellation" in new TestSetup(CancellationStrategy.CompleteStage) {
          out1Probe.cancel()
          inProbe.expectCancellation()
          out2Probe.expectComplete()
        }
        "complete and propagate cause if failure cancellation" in new TestSetup(CancellationStrategy.CompleteStage) {
          val theError = TE("This is a TestException")
          out1Probe.cancel(theError)
          inProbe.expectCancellationWithCause(theError)
          out2Probe.expectComplete()
        }
      }
      "FailStage" should {
        "fail if no failure cancellation" in new TestSetup(CancellationStrategy.FailStage) {
          out1Probe.cancel()
          inProbe.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
          out2Probe.expectError(SubscriptionWithCancelException.NoMoreElementsNeeded)
        }
        "fail if failure cancellation" in new TestSetup(CancellationStrategy.FailStage) {
          val theError = TE("This is a TestException")
          out1Probe.cancel(theError)
          inProbe.expectCancellationWithCause(theError)
          out2Probe.expectError(theError)
        }
      }
      "PropagateFailure" should {
        "complete if no failure" in new TestSetup(CancellationStrategy.PropagateFailure) {
          out1Probe.cancel()
          inProbe.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
          out2Probe.expectComplete()
        }
        "propagate failure" in new TestSetup(CancellationStrategy.PropagateFailure) {
          val theError = TE("This is a TestException")
          out1Probe.cancel(theError)
          inProbe.expectCancellationWithCause(theError)
          out2Probe.expectError(theError)
        }
      }
      "AfterDelay" should {
        "schedule only the first cancellation of an open inlet" in {
          val test = new DelayedInlet(completeAfterCancel = true)
          val upstream = TestPublisher.probe[Int]()
          val name = "pending-delayed-inlet"
          val completed = Source.fromPublisher(upstream).via(test.flow.named(name)).runWith(Sink.ignore)
          upstream.sendNext(1)
          completed.futureValue

          // Grabbing the element leaves the inlet ready to pull, even while its cancellation is pending.
          val snapshots = MaterializerState.streamSnapshots(system).futureValue
          val connections = snapshots.flatMap(_.activeInterpreters).flatMap(_.connections)
          connections.collect {
            case connection if connection.in.attributes.get[Attributes.Name].contains(Attributes.Name(name)) =>
              connection.state
          } shouldBe Seq(ConnectionSnapshot.ShouldPull)

          val registrations = test.timers.size()
          test.deliverTimersInReverse()
          upstream.expectCancellationWithCause(test.first)
          registrations shouldBe 1
        }

        "not schedule a cancellation for an already closed inlet" in {
          val test = new DelayedInlet(completeAfterCancel = true)
          Source.empty[Int].via(test.flow).runWith(Sink.ignore).futureValue
          test.timers.isEmpty shouldBe true
        }

        for (failure <- List(None, Some(TE("upstream failed")))) {
          val terminal = if (failure.isEmpty) "complete" else "fail"
          s"let upstream $terminal while a delayed cancellation is pending" in {
            val test = new DelayedInlet(completeAfterCancel = false)
            val upstream = TestPublisher.probe[Int]()
            val downstream = TestSubscriber.probe[Int]()
            Source.fromPublisher(upstream).via(test.flow).runWith(Sink.fromSubscriber(downstream))
            downstream.request(1)
            upstream.sendNext(1)
            downstream.expectNext(1)

            failure match {
              case Some(ex) =>
                upstream.sendError(ex)
                downstream.expectError(ex)
              case None =>
                upstream.sendComplete()
                downstream.expectComplete()
            }
            test.timers.size() shouldBe 1
            test.deliverTimersInReverse()
          }
        }

        "not remember a cancellation whose timer registration was rejected" in {
          val rejected = TE("timer rejected")
          val test = new DelayedInlet(completeAfterCancel = true, rejectFirst = Some(rejected))
          val upstream = TestPublisher.probe[Int]()
          val completed = Source.fromPublisher(upstream).via(test.flow).runWith(Sink.ignore)
          upstream.sendNext(1)
          completed.failed.futureValue shouldBe rejected
          test.timers.size() shouldBe 1
          test.deliverTimersInReverse()
          upstream.expectCancellationWithCause(rejected)
        }

        "keep the original inlet handler when a rejected cancellation is caught" in {
          val stage = new SimpleLinearGraphStage[Int] {
            override def createLogic(attributes: Attributes): GraphStageLogic =
              new GraphStageLogic(shape) with InHandler with OutHandler {
                override protected val materializer: Materializer = new NoMaterializer(system) {
                  override def scheduleOnce(delay: FiniteDuration, task: Runnable): Cancellable =
                    throw new RejectedExecutionException("timer rejected")
                }

                override def preStart(): Unit =
                  try cancel(in)
                  catch { case _: RejectedExecutionException => () }

                override def onPull(): Unit = pull(in)
                override def onPush(): Unit = push(out, grab(in))
                setHandlers(in, out, this)
              }
          }

          val delayed = Attributes(CancellationStrategy(CancellationStrategy.AfterDelay(1.second, FailStage)))
          Source.single(42).via(Flow.fromGraph(stage).addAttributes(delayed)).runWith(Sink.seq).futureValue shouldBe
          Seq(42)
        }

        "apply given strategy after delay" in new TestSetup(CancellationStrategy.AfterDelay(500.millis, FailStage)) {
          out1Probe.cancel()
          inProbe.expectNoMessage(200.millis)
          out2Probe.expectNoMessage(200.millis)

          inProbe.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
          out2Probe.expectError(SubscriptionWithCancelException.NoMoreElementsNeeded)
        }
        "prevent further elements from coming through" in new TestSetup(
          CancellationStrategy.AfterDelay(500.millis, FailStage)) {
          out1Probe.request(1)
          out2Probe.request(1)
          out1Probe.cancel()
          inProbe.sendNext(B(123))
          inProbe.expectNoMessage(200.millis) // cancellation should not have propagated yet
          out2Probe.expectNext(B(123)) // so the element still goes to out2
          out1Probe.expectNoMessage(200.millis) // but not to out1 which has already cancelled

          // after delay cancellation and error should have propagated
          inProbe.expectCancellationWithCause(SubscriptionWithCancelException.NoMoreElementsNeeded)
          out2Probe.expectError(SubscriptionWithCancelException.NoMoreElementsNeeded)
        }
      }
    }

    "cancellation races with BidiStacks" should {
      "accidentally convert errors to completions when CompleteStage strategy is chosen (2.5 default)" in
      new RaceTestSetup(
        CancellationStrategy.CompleteStage) {
        val theError = TE("Duck meowed")
        killSwitch.abort(theError)
        toStream.expectCancellationWithCause(theError)

        // this asserts the previous broken behavior (which can still be seen with CompleteStage strategy)
        fromStream.expectComplete()
      }
      "be prevented by PropagateFailure strategy (default in Akka 2.6)" in new RaceTestSetup(
        CancellationStrategy.PropagateFailure) {
        val theError = TE("Duck meowed")
        killSwitch.abort(theError)
        toStream.expectCancellationWithCause(theError)
        fromStream.expectError(theError)
      }
      "be prevented by AfterDelay strategy" in new RaceTestSetup(
        CancellationStrategy.AfterDelay(500.millis.dilated, CancellationStrategy.CompleteStage)) {
        val theError = TE("Duck meowed")
        killSwitch.abort(theError)
        toStream.expectCancellationWithCause(theError)
        fromStream.expectError(theError)
      }

      class RaceTestSetup(cancellationStrategy: CancellationStrategy.Strategy) {
        val toStream = TestPublisher.probe[A]()
        val fromStream = TestSubscriber.probe[B]()

        val bidi: BidiFlow[A, A, B, B, NotUsed] = BidiFlow.fromGraph(new NaiveBidiStage)

        val killSwitch = new SharedKillSwitch("test")
        def errorPropagationDelay: FiniteDuration = 200.millis.dilated

        Source
          .fromPublisher(toStream)
          .via(
            bidi
              .atop(BidiFlow.fromFlows(
                new DelayCompletionSignal[A](errorPropagationDelay),
                new DelayCompletionSignal[B](errorPropagationDelay)))
              .join(Flow[A].via(killSwitch.flow).map(_.toB)))
          .to(Sink.fromSubscriber(fromStream))
          .addAttributes(Attributes(CancellationStrategy(cancellationStrategy))) // fails for `CompleteStage`
          .run()

        fromStream.request(1)
        toStream.sendNext(A("125"))
        fromStream.expectNext(B(125))
      }
    }
  }

  case class A(str: String) {
    def toB: B = B(str.toInt)
  }
  case class B(i: Int)

  // Only the scheduler is controlled; the real stage and interpreter deliver cancellation and terminal signals.
  private final class DelayedInlet(completeAfterCancel: Boolean, rejectFirst: Option[Throwable] = None) {
    val timers = new ConcurrentLinkedDeque[Runnable]()
    val first = TE("first cancellation")

    val flow = Flow.fromGraph(new SimpleLinearGraphStage[Int] {
      override def createLogic(attributes: Attributes): GraphStageLogic =
        new GraphStageLogic(shape) with InHandler with OutHandler {
          override protected val materializer: Materializer = new NoMaterializer(system) {
            private var rejected = false
            override def scheduleOnce(delay: FiniteDuration, task: Runnable): Cancellable = {
              if (!rejected) rejectFirst.foreach { ex =>
                rejected = true
                throw ex
              }
              timers.addLast(task)
              Cancellable.alreadyCancelled
            }
          }
          setHandlers(in, out, this)
          override def onPull(): Unit = pull(in)
          override def onPush(): Unit = {
            val element = grab(in)
            cancel(in, first)
            if (completeAfterCancel) completeStage() else push(out, element)
          }
          override def onUpstreamFinish(): Unit = completeStage()
        }
    }).withAttributes(Attributes(CancellationStrategy(CancellationStrategy.AfterDelay(1.second, FailStage))))

    // Equal-delay scheduler callbacks are not required to run FIFO.
    def deliverTimersInReverse(): Unit = while (!timers.isEmpty) timers.removeLast().run()
  }

  class TestSetup(cancellationStrategy: Option[CancellationStrategy.Strategy]) {
    def this(strategy: CancellationStrategy.Strategy) = this(Some(strategy))

    val inProbe = TestPublisher.probe[B]()
    val out1Probe = TestSubscriber.probe[B]()
    val out2Probe = TestSubscriber.probe[B]()

    def materializer: Materializer = Materializer.matFromSystem(system)

    RunnableGraph
      .fromGraph {
        GraphDSL.create() { implicit b =>
          import GraphDSL.Implicits._
          val fanOut = b.add(new TestFanOut)

          Source.fromPublisher(inProbe) ~> fanOut.in
          fanOut.out(0)                 ~> Sink.fromSubscriber(out1Probe)
          fanOut.out(1)                 ~> Sink.fromSubscriber(out2Probe)

          ClosedShape
        }
      }
      .addAttributes(Attributes(cancellationStrategy.toList.map(CancellationStrategy(_))))
      .run()(materializer)

    // some basic testing that data flow
    out1Probe.request(1)
    out2Probe.request(1)

    inProbe.expectRequest()
    inProbe.sendNext(B(42))
    out1Probe.expectNext(B(42))
    out2Probe.expectNext(B(42))
  }

  // a simple broadcast stage
  class TestFanOut extends GraphStage[UniformFanOutShape[B, B]] {
    val in = Inlet[B]("in")
    val out1 = Outlet[B]("out1")
    val out2 = Outlet[B]("out2")

    val shape = UniformFanOutShape(in, out1, out2)

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with InHandler with OutHandler with StageLogging {
        setHandler(in, this)
        setHandler(out1, this)
        setHandler(out2, this)

        var waitingForPulls = 2
        override def onPush(): Unit = {
          val el = grab(in)
          push(out1, el)
          push(out2, el)
          waitingForPulls = 2
        }

        override def onPull(): Unit = {
          waitingForPulls -= 1
          require(waitingForPulls >= 0)
          if (waitingForPulls == 0)
            pull(in)
        }
      }
  }
  class NaiveBidiStage extends GraphStage[BidiShape[A, A, B, B]] {
    val upIn = Inlet[A]("upIn")
    val upOut = Outlet[A]("upOut")

    val downIn = Inlet[B]("downIn")
    val downOut = Outlet[B]("downOut")

    val shape = BidiShape(upIn, upOut, downIn, downOut)

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with StageLogging {
        def connect[T](in: Inlet[T], out: Outlet[T]): Unit = {
          val handler = new InHandler with OutHandler {
            override def onPull(): Unit = pull(in)
            override def onPush(): Unit = push(out, grab(in))
          }
          setHandlers(in, out, handler)
        }
        connect(upIn, upOut)
        connect(downIn, downOut)
      }
  }

  /** A simple stage that delays completion signals */
  class DelayCompletionSignal[T](delay: FiniteDuration) extends SimpleLinearGraphStage[T] {
    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with InHandler with OutHandler with StageLogging {
        setHandlers(in, out, this)

        override def onPull(): Unit = pull(in)
        override def onPush(): Unit = push(out, grab(in))

        val callback = getAsyncCallback[Option[Throwable]] { signal =>
          log.debug(s"Now executing delayed action $signal")
          signal match {
            case Some(ex) => failStage(ex)
            case None     => completeStage()
          }
        }

        override def onUpstreamFinish(): Unit = {
          log.debug(s"delaying completion")
          materializer.scheduleOnce(delay, () => callback.invoke(None))
        }
        override def onUpstreamFailure(ex: Throwable): Unit = {
          log.debug(s"delaying error $ex")
          materializer.scheduleOnce(delay, () => callback.invoke(Some(ex)))
        }
      }
  }
}
