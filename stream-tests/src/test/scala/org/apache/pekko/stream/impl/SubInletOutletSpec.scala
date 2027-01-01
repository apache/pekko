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

package org.apache.pekko.stream.impl

import scala.concurrent.ExecutionContext
import scala.concurrent.Promise
import scala.util.Failure
import scala.util.Success

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.stream.Attributes
import pekko.stream.ClosedShape
import pekko.stream.FlowShape
import pekko.stream.Inlet
import pekko.stream.Outlet
import pekko.stream.SinkShape
import pekko.stream.SubscriptionWithCancelException.NoMoreElementsNeeded
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.RunnableGraph
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source
import pekko.stream.stage.GraphStage
import pekko.stream.stage.GraphStageLogic
import pekko.stream.stage.InHandler
import pekko.stream.stage.OutHandler
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.Utils.TE
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped

class SubInletOutletSpec extends StreamSpec {

  "Substream boundaries" should {
    import pekko.stream.impl.fusing.SubSink
    import pekko.stream.scaladsl.Flow

    "pass messages and terminal signals as elements without consulting their equality" in {
      val tricky = new AnyRef {
        override def equals(other: Any): Boolean = throw new AssertionError("compared an element with a signal")
        override def hashCode(): Int = 0
      }
      val elements = List[AnyRef](
        tricky,
        ActorSubscriberMessage.OnComplete,
        ActorSubscriberMessage.OnError(TE("data")),
        ActorSubscriberMessage.OnNext("data"),
        SubSink.SubstreamComplete,
        new SubSink.SubstreamFailure(TE("also data")),
        new Object)
      // SetupFlowStage crosses a SubSourceOutlet and then a SubSinkInlet.
      val flow = Flow.fromMaterializer((_, _) => Flow[AnyRef])
      val result = Source(elements).via(flow).runWith(Sink.seq).futureValue
      result.size shouldBe elements.size
      result.zip(elements).foreach { case (actual, expected) => assert(actual eq expected) }
    }

    "preserve the message protocol of the original SubSink constructor" in {
      val events = pekko.testkit.TestProbe()
      val sink = new SubSink[AnyRef](name = "legacy", externalCallback = events.ref ! _)
      sink.pullSubstream()
      Source.single(ActorSubscriberMessage.OnComplete).runWith(Sink.fromGraph(sink))
      events.expectMsg(ActorSubscriberMessage.OnNext(ActorSubscriberMessage.OnComplete))
      events.expectMsg(ActorSubscriberMessage.OnComplete)
    }
  }

  "SubSinkInlet" should {
    "deliver an element before completion when both arrived before the parent started" in {
      val events = pekko.testkit.TestProbe()
      class Parent extends GraphStageLogic(ClosedShape) {
        val subIn = new SubSinkInlet[String]("early")
        subIn.setHandler(new InHandler {
          override def onPush(): Unit = events.ref ! subIn.grab()
          override def onUpstreamFinish(): Unit = {
            events.ref ! Done
            completeStage()
          }
        })
        subIn.pull()
        override def preStart(): Unit = setKeepGoing(true)
      }

      val parent = new Parent
      // Finish the side stream first so both signals must wait for the parent's beforePreStart.
      assertAllStagesStopped {
        Source.single("first").runWith(Sink.fromGraph(parent.subIn.sink))
      }
      pekko.stream.scaladsl.RunnableGraph.fromGraph(new GraphStage[ClosedShape] {
        override val shape = ClosedShape
        override def createLogic(attributes: Attributes): GraphStageLogic = parent
      }).run()
      events.expectMsg("first")
      events.expectMsg(Done)
    }

    // a contrived custom graph stage just to observe what happens to the SubSinkInlet,
    // it consumes commands from upstream telling it to fail or complete etc. and forwards elements from a side channel
    // downstream through a SubSinkInlet
    class PassAlongSubInStage(sideChannel: Source[String, NotUsed]) extends GraphStage[FlowShape[String, String]] {
      val in = Inlet[String]("in")
      val out = Outlet[String]("out")

      @volatile var subCompletion: AnyRef = _

      override val shape = FlowShape(in, out)

      override def createLogic(inheritedAttributes: Attributes): GraphStageLogic = new GraphStageLogic(shape) {
        val subIn = new SubSinkInlet[String]("subin")
        subIn.setHandler(new InHandler {
          override def onPush(): Unit =
            push(out, subIn.grab())
        })

        override def preStart(): Unit = {
          sideChannel
            .watchTermination { (_, done) =>
              done.onComplete(c => subCompletion = c)(ExecutionContext.parasitic)
              NotUsed
            }
            .runWith(Sink.fromGraph(subIn.sink))
          pull(in) // eager pull of commands from upstream as downstream demand goes to subIn
        }

        setHandler(
          in,
          new InHandler {
            override def onPush(): Unit = {
              val cmd = grab(in)
              // we never push to out here
              cmd match {
                case "completeStage" => completeStage()
                case "cancelStage"   => cancelStage(NoMoreElementsNeeded)
                case "failStage"     => failStage(TE("boom"))
                case "closeAll"      =>
                  cancel(in)
                  complete(out)
                case _ => // ignore
              }
              if (isAvailable(in))
                pull(in)
            }
          })

        setHandler(out,
          new OutHandler {
            override def onPull(): Unit = {
              if (!subIn.hasBeenPulled)
                subIn.pull()
            }
          })
      }
    }

    class TestSetup {
      val upstream = TestPublisher.probe[String]()
      val sidechannel = TestPublisher.probe[String]()
      val downstream = TestSubscriber.probe[String]()

      val passAlong = new PassAlongSubInStage(Source.fromPublisher(sidechannel))
      Source.fromPublisher(upstream).via(passAlong).runWith(Sink.fromSubscriber(downstream))

    }

    "keep the first cause when a pull and two cancellations precede child materialization" in {
      val first = TE("first")
      val stopped = Promise[Done]()
      val owner = new GraphStage[ClosedShape] {
        override val shape = ClosedShape

        override def createLogic(attributes: Attributes): GraphStageLogic = new GraphStageLogic(shape) {
          override def preStart(): Unit = {
            val child = new SubSinkInlet[String]("child")
            child.setHandler(eagerTerminateInput)
            child.pull()
            child.cancel(first)
            child.cancel(TE("later"))

            val watched = Source.never[String].watchTermination(Keep.right)
            stopped.completeWith(watched.to(child.sink).run()(subFusingMaterializer))
            completeStage()
          }
        }
      }

      RunnableGraph.fromGraph(owner).run()
      stopped.future.failed.futureValue shouldBe theSameInstanceAs(first)
    }

    "complete automatically when parent stage completes" in new TestSetup {
      downstream.request(1L)
      sidechannel.expectRequest()
      upstream.expectRequest()
      sidechannel.sendNext("a one")
      downstream.expectNext("a one")
      upstream.sendNext("completeStage")
      awaitAssert(passAlong.subCompletion should equal(Success(Done)))
    }

    "complete automatically when parent stage cancels" in new TestSetup {
      downstream.request(1L)
      sidechannel.expectRequest()
      upstream.expectRequest()
      sidechannel.sendNext("a one")
      downstream.expectNext("a one")
      upstream.sendNext("cancelStage")
      awaitAssert(passAlong.subCompletion should equal(Success(Done)))
    }

    "fail automatically when parent stage fails" in new TestSetup {
      downstream.request(1L)
      sidechannel.expectRequest()
      upstream.expectRequest()
      sidechannel.sendNext("a one")
      downstream.expectNext("a one")
      upstream.sendNext("failStage")
      awaitAssert(passAlong.subCompletion should equal(Failure(TE("boom"))))
    }

    "complete automatically when all parent ins and outs are closed" in new TestSetup {
      downstream.request(1L)
      sidechannel.expectRequest()
      upstream.expectRequest()
      sidechannel.sendNext("a one")
      downstream.expectNext("a one")
      upstream.sendNext("closeAll")
      awaitAssert(passAlong.subCompletion should equal(Success(Done)))
    }

  }

  "SubSourceOutlet" should {

    // a contrived custom sink graph stage just to observe what happens to the SubSourceOutlet when its parent
    // fails/completes
    class ContrivedSubSourceStage extends GraphStage[SinkShape[String]] {
      val in = Inlet[String]("in")

      override val shape = SinkShape(in)

      @volatile var subCompletion: AnyRef = _

      override def createLogic(inheritedAttributes: Attributes): GraphStageLogic = new GraphStageLogic(shape) {
        val subOut = new SubSourceOutlet[String]("subout")

        override def preStart(): Unit = {
          Source
            .fromGraph(subOut.source)
            .runWith(Sink.ignore)
            .onComplete(t => subCompletion = t)(ExecutionContext.parasitic)
          subOut.setHandler(new OutHandler {
            override def onPull(): Unit = pull(in)
          })
        }

        setHandler(in,
          new InHandler {
            override def onPush(): Unit = {
              val elem = grab(in)
              elem match {
                case "completeStage" => completeStage()
                case "cancelStage"   => cancelStage(NoMoreElementsNeeded)
                case "failStage"     => failStage(TE("boom"))
                case "completeAll"   => cancel(in)
                case other           => subOut.push(other)
              }
            }
          })
      }
    }

    "complete automatically when parent stage completes" in {
      val stage = new ContrivedSubSourceStage
      Source("element" :: "completeStage" :: Nil).runWith(Sink.fromGraph(stage))
      awaitAssert(stage.subCompletion should equal(Success(Done)))
    }
    "complete automatically when parent stage cancels" in {
      val stage = new ContrivedSubSourceStage
      Source("element" :: "cancelStage" :: Nil).runWith(Sink.fromGraph(stage))
      awaitAssert(stage.subCompletion should equal(Success(Done)))
    }
    "fail automatically when parent stage fails" in {
      val stage = new ContrivedSubSourceStage
      Source("element" :: "failStage" :: Nil).runWith(Sink.fromGraph(stage))
      awaitAssert(stage.subCompletion should equal(Failure(TE("boom"))))
    }
    "cancel automatically when all parent ins and outs are closed" in {
      val stage = new ContrivedSubSourceStage
      Source("element" :: "completeAll" :: Nil).runWith(Sink.fromGraph(stage))
      awaitAssert(stage.subCompletion should equal(Success(Done)))
    }
  }

}
