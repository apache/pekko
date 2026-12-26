/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.impl.fusing

import java.util.concurrent.{ CountDownLatch, TimeUnit }

import scala.concurrent.{ Await, Future, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.actor.ActorRef
import pekko.stream._
import pekko.stream.scaladsl.{ Keep, Sink, Source }
import pekko.stream.stage._
import pekko.stream.testkit.Utils.TE
import pekko.stream.testkit.{ TestPublisher, TestSubscriber }
import pekko.stream.testkit.scaladsl.TestSink
import pekko.testkit._

class AsyncCallbackSpec extends PekkoSpec("""
    pekko.stream.materializer.debug.fuzzing-mode = off
  """) {

  case object Started
  case class Elem(n: Int)
  case object Stopped

  private class GraphStageLogicWithAsyncCallback(shape: Shape) extends GraphStageLogic(shape) {
    def callback: AsyncCallback[AnyRef] = null
    def callbacks: Set[AsyncCallback[AnyRef]] = Set.empty
  }

  class AsyncCallbackGraphStage(probe: ActorRef, early: Option[AsyncCallback[AnyRef] => Unit] = None)
      extends GraphStageWithMaterializedValue[FlowShape[Int, Int], AsyncCallback[AnyRef]] {

    val in = Inlet[Int]("in")
    val out = Outlet[Int]("out")
    val shape = FlowShape(in, out)

    def createLogicAndMaterializedValue(inheritedAttributes: Attributes): (GraphStageLogic, AsyncCallback[AnyRef]) = {
      val logic = new GraphStageLogicWithAsyncCallback(shape) {
        override val callback = getAsyncCallback {
          case t: Throwable     => throw t
          case "fail-the-stage" => failStage(new RuntimeException("failing the stage"))
          case anythingElse     => probe ! anythingElse
        }

        early.foreach(cb => cb(callback))

        override def preStart(): Unit = {
          probe ! Started
        }

        override def postStop(): Unit = {
          probe ! Stopped
        }

        setHandlers(in, out,
          new InHandler with OutHandler {
            def onPush(): Unit = {
              val n = grab(in)
              probe ! Elem(n)
              push(out, n)
            }

            def onPull(): Unit = {
              pull(in)
            }
          })
      }

      (logic, logic.callback)
    }
  }

  "The support for async callbacks" must {

    "invoke without feedback, happy path" in {
      val probe = TestProbe()
      val in = TestPublisher.probe[Int]()
      val out = TestSubscriber.probe[Int]()
      val callback = Source
        .fromPublisher(in)
        .viaMat(new AsyncCallbackGraphStage(probe.ref))(Keep.right)
        .to(Sink.fromSubscriber(out))
        .run()

      probe.expectMsg(Started)
      out.request(1)
      in.expectRequest()

      (0 to 10).foreach { n =>
        val msg = "whatever" + n
        callback.invoke(msg)
        probe.expectMsg(msg)
      }

      in.sendComplete()
      out.expectComplete()

      probe.expectMsg(Stopped)
    }

    "invoke with feedback, happy path" in {
      val probe = TestProbe()
      val in = TestPublisher.probe[Int]()
      val out = TestSubscriber.probe[Int]()
      val callback = Source
        .fromPublisher(in)
        .viaMat(new AsyncCallbackGraphStage(probe.ref))(Keep.right)
        .to(Sink.fromSubscriber(out))
        .run()

      probe.expectMsg(Started)
      out.request(1)
      in.expectRequest()

      (0 to 10).foreach { n =>
        val msg = "whatever" + n
        val feedbackF = callback.invokeWithFeedback(msg)
        probe.expectMsg(msg)
        feedbackF.futureValue should ===(Done)
      }

      // test it can be used from Java too
      val completionStage = callback.invokeWithFeedbackCompletionStage("whatever")
      probe.expectMsg("whatever")
      import scala.jdk.FutureConverters._
      completionStage.asScala.futureValue should ===(Done)

      in.sendComplete()
      out.expectComplete()

      probe.expectMsg(Stopped)
    }

    "keep the order of events invoked before, during and after the start" in {
      val probe = TestProbe()
      val starting = new CountDownLatch(1)
      val continue = new CountDownLatch(1)
      val stage = new GraphStageWithMaterializedValue[SourceShape[Int], AsyncCallback[Int]] {
        private val out = Outlet[Int]("out")
        override val shape: SourceShape[Int] = SourceShape(out)

        override def createLogicAndMaterializedValue(attributes: Attributes): (GraphStageLogic, AsyncCallback[Int]) = {
          var callback: AsyncCallback[Int] = null
          val logic = new GraphStageLogic(shape) with OutHandler {
            callback = getAsyncCallback[Int](probe.ref ! _)
            (0 until 10).foreach(callback.invoke)

            override def preStart(): Unit = {
              callback.invoke(10)
              starting.countDown()
              continue.await(10.seconds.dilated.toMillis, TimeUnit.MILLISECONDS)
            }
            override def onPull(): Unit = ()
            setHandler(out, this)
          }
          (logic, callback)
        }
      }

      val (callback, out) = Source
        .fromGraph(stage)
        .toMat(TestSink[Int]())(Keep.both)
        // Events that the actor dispatches to itself give way to its mailbox after each step.
        .withAttributes(ActorAttributes.syncProcessingLimit(1))
        .run()

      try {
        starting.await(3.seconds.dilated.toMillis, TimeUnit.MILLISECONDS) shouldBe true
        (11 to 20).foreach(callback.invoke)
      } finally continue.countDown()

      (0 to 20).foreach(n => probe.expectMsg(n))
      out.cancel()
    }

    "keep the order of events invoked before and while another stream starts on the same actor" in {
      val probe = TestProbe()
      val stage = new GraphStage[SourceShape[Int]] {
        private val out = Outlet[Int]("out")
        override val shape: SourceShape[Int] = SourceShape(out)

        override def createLogic(attributes: Attributes): GraphStageLogic =
          new GraphStageLogic(shape) with OutHandler {
            private val callback = getAsyncCallback[Int](probe.ref ! _)

            override def onPull(): Unit = {
              Await.result(Future(callback.invoke(1))(system.dispatcher), 3.seconds.dilated)
              Source
                .fromMaterializer { (_, _) =>
                  callback.invoke(2)
                  Source.empty[Int]
                }
                .runWith(Sink.ignore)(subFusingMaterializer)
            }
            setHandler(out, this)
          }
      }

      val out = Source.fromGraph(stage).runWith(TestSink[Int]())
      out.request(1)
      probe.expectMsg(1)
      probe.expectMsg(2)
      out.cancel()
    }

    "fail the feedback future if stage is stopped" in {
      val probe = TestProbe()
      val callback = Source.empty.viaMat(new AsyncCallbackGraphStage(probe.ref))(Keep.right).to(Sink.ignore).run()

      probe.expectMsg(Started)
      probe.expectMsg(Stopped)

      val feedbakF = callback.invokeWithFeedback("whatever")
      feedbakF.failed.futureValue shouldBe a[StreamDetachedException]
    }

    "invoke early" in {
      val probe = TestProbe()
      val in = TestPublisher.probe[Int]()
      val callback = Source
        .fromPublisher(in)
        .viaMat(new AsyncCallbackGraphStage(probe.ref, Some(asyncCb => asyncCb.invoke("early"))))(Keep.right)
        .to(Sink.ignore)
        .run()

      // and deliver in order
      callback.invoke("later")

      probe.expectMsg(Started)
      probe.expectMsg("early")
      probe.expectMsg("later")

      in.sendComplete()
      probe.expectMsg(Stopped)

    }

    "invoke with feedback early" in {
      val probe = TestProbe()
      val earlyFeedback = Promise[Done]()
      val in = TestPublisher.probe[Int]()
      val callback = Source
        .fromPublisher(in)
        .viaMat(
          new AsyncCallbackGraphStage(
            probe.ref,
            Some(asyncCb => earlyFeedback.completeWith(asyncCb.invokeWithFeedback("early")))))(Keep.right)
        .to(Sink.ignore)
        .run()

      // and deliver in order
      val laterFeedbackF = callback.invokeWithFeedback("later")

      probe.expectMsg(Started)
      probe.expectMsg("early")
      earlyFeedback.future.futureValue should ===(Done)

      probe.expectMsg("later")
      laterFeedbackF.futureValue should ===(Done)

      in.sendComplete()
      probe.expectMsg(Stopped)
    }

    "accept concurrent input" in {
      val probe = TestProbe()
      val in = TestPublisher.probe[Int]()
      val callback =
        Source.fromPublisher(in).viaMat(new AsyncCallbackGraphStage(probe.ref))(Keep.right).to(Sink.ignore).run()

      import system.dispatcher
      val feedbacks = (1 to 100).map { n =>
        Future {
          callback.invokeWithFeedback(n.toString)
        }.flatMap(d => d)
      }

      probe.expectMsg(Started)
      Future.sequence(feedbacks).futureValue should have size 100
      (1 to 100).map(_ => probe.expectMsgType[String]).toSet should have size 100

      in.sendComplete()
      probe.expectMsg(Stopped)
    }

    "fail the feedback if the handler throws" in {
      val probe = TestProbe()
      val in = TestPublisher.probe()
      val callback =
        Source.fromPublisher(in).viaMat(new AsyncCallbackGraphStage(probe.ref))(Keep.right).to(Sink.ignore).run()

      probe.expectMsg(Started)
      callback.invokeWithFeedback("happy-case").futureValue should ===(Done)
      probe.expectMsg("happy-case")

      val feedbackF = callback.invokeWithFeedback(TE("oh my gosh, whale of a wash!"))
      val failure = feedbackF.failed.futureValue
      failure shouldBe a[TE]
      failure.getMessage should ===("oh my gosh, whale of a wash!")

      in.expectCancellation()
    }

    "fail the feedback if the handler fails the stage" in {
      val probe = TestProbe()
      val callback = Source.empty.viaMat(new AsyncCallbackGraphStage(probe.ref))(Keep.right).to(Sink.ignore).run()

      probe.expectMsg(Started)
      probe.expectMsg(Stopped)

      val feedbakF = callback.invokeWithFeedback("fail-the-stage")
      val failure = feedbakF.failed.futureValue
      failure shouldBe a[StreamDetachedException]
    }

    "behave with multiple async callbacks" in {
      import system.dispatcher

      class ManyAsyncCallbacksStage(probe: ActorRef)
          extends GraphStageWithMaterializedValue[SourceShape[String], Set[AsyncCallback[AnyRef]]] {
        val out = Outlet[String]("out")
        val shape = SourceShape(out)
        def createLogicAndMaterializedValue(inheritedAttributes: Attributes) = {
          val logic = new GraphStageLogicWithAsyncCallback(shape) {
            override val callbacks = (0 to 10).map(_ => getAsyncCallback[AnyRef](probe ! _)).toSet
            setHandler(out,
              new OutHandler {
                def onPull(): Unit = ()
              })
          }
          (logic, logic.callbacks)
        }
      }

      val acbProbe = TestProbe()

      val out = TestSubscriber.probe[String]()

      val acbs =
        Source.fromGraph(new ManyAsyncCallbacksStage(acbProbe.ref)).toMat(Sink.fromSubscriber(out))(Keep.left).run()

      val happyPathFeedbacks =
        acbs.map(acb => Future { acb.invokeWithFeedback("bö") }.flatMap(identity))
      Future.sequence(happyPathFeedbacks).futureValue // will throw on fail or timeout on not completed

      for (_ <- 0 to 10) acbProbe.expectMsg("bö")

      val (half, otherHalf) = acbs.splitAt(4)
      val firstHalfFutures = half.map(_.invokeWithFeedback("ba"))
      out.cancel() // cancel in the middle
      val otherHalfFutures = otherHalf.map(_.invokeWithFeedback("ba"))
      val unhappyPath = firstHalfFutures ++ otherHalfFutures

      // all futures should either be completed or failed with StreamDetachedException
      unhappyPath.foreach { future =>
        try {
          val done = Await.result(future, remainingOrDefault)
          done should ===(Done)
        } catch {
          case _: StreamDetachedException => // this is fine
        }
      }

    }

  }
}
