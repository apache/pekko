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

package org.apache.pekko.stream.impl.fusing

import org.apache.pekko
import pekko.stream._
import pekko.stream.scaladsl.GraphDSL
import pekko.stream.scaladsl.RunnableGraph
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source
import pekko.stream.stage.GraphStage
import pekko.stream.stage.GraphStageLogic
import pekko.stream.stage.InHandler
import pekko.stream.stage.OutHandler
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.Utils.TE
import pekko.testkit.PekkoSpec

class ChasingEventsSpec extends PekkoSpec("""
    pekko.stream.materializer.debug.fuzzing-mode = off
  """) {

  class CancelInChasedPull extends GraphStage[FlowShape[Int, Int]] {
    val in = Inlet[Int]("Propagate.in")
    val out = Outlet[Int]("Propagate.out")
    override val shape: FlowShape[Int, Int] = FlowShape(in, out)

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with InHandler with OutHandler {
        private var first = true
        override def onPush(): Unit = push(out, grab(in))
        override def onPull(): Unit = {
          pull(in)
          if (!first) cancel(in)
          first = false
        }

        setHandlers(in, out, this)
      }
  }

  class CompleteInChasedPush extends GraphStage[FlowShape[Int, Int]] {
    val in = Inlet[Int]("Propagate.in")
    val out = Outlet[Int]("Propagate.out")
    override val shape: FlowShape[Int, Int] = FlowShape(in, out)

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with InHandler with OutHandler {
        override def onPush(): Unit = {
          push(out, grab(in))
          complete(out)
        }
        override def onPull(): Unit = pull(in)

        setHandlers(in, out, this)
      }
  }

  class FailureInChasedPush extends GraphStage[FlowShape[Int, Int]] {
    val in = Inlet[Int]("Propagate.in")
    val out = Outlet[Int]("Propagate.out")
    override val shape: FlowShape[Int, Int] = FlowShape(in, out)

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with InHandler with OutHandler {
        override def onPush(): Unit = {
          push(out, grab(in))
          fail(out, TE("test failure"))
        }
        override def onPull(): Unit = pull(in)

        setHandlers(in, out, this)
      }
  }

  class ChasableSink extends GraphStage[SinkShape[Int]] {
    val in = Inlet[Int]("Chaseable.in")
    override val shape: SinkShape[Int] = SinkShape(in)

    @throws(classOf[Exception])
    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with InHandler {
        override def preStart(): Unit = pull(in)
        override def onPush(): Unit = pull(in)
        setHandler(in, this)
      }
  }

  // In a one-stage feedback loop the two ends of one connection are available to the same handler.
  // Pulling once in preStart seeds the loop; every subsequent signal originates in a real port callback.
  private def runFeedbackLoop(logic: FlowShape[Int, Int] => GraphStageLogic): Unit = {
    val stage = new GraphStage[FlowShape[Int, Int]] {
      override val shape = FlowShape(Inlet[Int]("loop.in"), Outlet[Int]("loop.out"))
      override def createLogic(inheritedAttributes: Attributes): GraphStageLogic = logic(shape)
    }
    RunnableGraph.fromGraph(GraphDSL.create() { implicit b =>
      import GraphDSL.Implicits._
      val loop = b.add(stage)
      loop.out ~> loop.in
      ClosedShape
    }).run()
    ()
  }

  "Event chasing" must {

    for ((termination, failure) <-
        List("completion" -> None, "failure" -> Some(new RuntimeException("failed outlet")))) {
      s"propagate $termination instead of dispatching a pull to a closed outlet" in {
        runFeedbackLoop { loop =>
          new GraphStageLogic(loop) with InHandler with OutHandler {
            override def preStart(): Unit = pull(loop.in)
            override def onPull(): Unit =
              if (isClosed(loop.out)) {
                testActor ! "onPull after closing"
                completeStage()
              } else push(loop.out, 1)
            override def onPush(): Unit = {
              grab(loop.in)
              pull(loop.in)
              failure.fold(complete(loop.out))(fail(loop.out, _))
            }
            override def onUpstreamFinish(): Unit = testActor ! None
            override def onUpstreamFailure(ex: Throwable): Unit = testActor ! Some(ex)
            setHandlers(loop.in, loop.out, this)
          }
        }
        expectMsg(failure)
      }
    }

    "propagate cancellation instead of dispatching a push to a cancelled inlet" in {
      val cause = new RuntimeException("cancelled inlet")
      runFeedbackLoop { loop =>
        new GraphStageLogic(loop) with InHandler with OutHandler {
          override def preStart(): Unit = pull(loop.in)
          override def onPull(): Unit = {
            push(loop.out, 1)
            cancel(loop.in, cause)
          }
          override def onPush(): Unit = {
            testActor ! "onPush after cancelling"
            completeStage()
          }
          override def onDownstreamFinish(ex: Throwable): Unit = testActor ! ex
          setHandlers(loop.in, loop.out, this)
        }
      }
      expectMsg(cause)
    }

    "propagate cancel if enqueued immediately after pull" in {
      val upstream = TestPublisher.probe[Int]()

      Source.fromPublisher(upstream).via(new CancelInChasedPull).runWith(Sink.ignore)

      upstream.sendNext(0)
      upstream.expectCancellation()

    }

    "propagate complete if enqueued immediately after push" in {
      val downstream = TestSubscriber.probe[Int]()

      Source(1 to 10).via(new CompleteInChasedPush).runWith(Sink.fromSubscriber(downstream))

      downstream.requestNext(1)
      downstream.expectComplete()

    }

    "propagate failure if enqueued immediately after push" in {
      val downstream = TestSubscriber.probe[Int]()

      Source(1 to 10).via(new FailureInChasedPush).runWith(Sink.fromSubscriber(downstream))

      downstream.requestNext(1)
      downstream.expectError()

    }

  }

}
