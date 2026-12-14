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

import java.util.concurrent.CountDownLatch

import scala.concurrent.Await
import scala.concurrent.Promise
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.stream._
import pekko.stream.impl.ReactiveStreamsCompliance.SpecViolation
import pekko.stream.impl.fusing.GraphStages.SimpleLinearGraphStage
import pekko.stream.impl.{ CancelledSubscription, PhasedFusingActorMaterializer, StreamSupervisor }
import pekko.stream.scaladsl._
import pekko.stream.stage.GraphStage
import pekko.stream.stage.GraphStageLogic
import pekko.stream.stage.InHandler
import pekko.stream.stage.OutHandler
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.Utils._
import pekko.testkit.{ EventFilter, TestLatch }

import org.reactivestreams.Publisher
import org.reactivestreams.Subscriber
import org.reactivestreams.Subscription

class ActorGraphInterpreterSpec extends StreamSpec {
  "ActorGraphInterpreter" must {

    "reject an additional subscriber at the uninitialized output boundary" in {
      val shell = new GraphInterpreterShell(
        Array.empty, Array.empty, Attributes.inputBuffer(1, 1),
        Materializer(system).asInstanceOf[PhasedFusingActorMaterializer])
      val boundary = new ActorGraphInterpreter.ActorOutputBoundary(shell, "test")

      final class RecordingSubscriber extends Subscriber[Any] {
        var signals = Vector.empty[Either[Subscription, Throwable]]
        override def onSubscribe(subscription: Subscription): Unit = signals :+= Left(subscription)
        override def onError(cause: Throwable): Unit = signals :+= Right(cause)
        override def onNext(value: Any): Unit = fail(s"Unexpected element: $value")
        override def onComplete(): Unit = fail("Unexpected completion")
      }

      val first = new RecordingSubscriber
      val additional = new RecordingSubscriber
      // Exercise the boundary directly, without scheduling or running an actor.
      boundary.publisher.subscribe(first)
      boundary.publisher.subscribe(additional)
      boundary.subscribePending()

      first.signals match {
        case Vector(Left(subscription)) => (subscription ne CancelledSubscription) shouldBe true
        case other                      => fail(s"Expected only the original subscription, got $other")
      }
      additional.signals match {
        case Vector(Left(subscription), Right(error)) =>
          (subscription eq CancelledSubscription) shouldBe true
          error shouldBe an[IllegalStateException]
        case other => fail(s"Expected a cancelled subscription then an error, got $other")
      }
    }

    "be able to interpret a simple identity graph stage" in {
      val identity = GraphStages.identity[Int]

      Await.result(Source(1 to 100).via(identity).grouped(200).runWith(Sink.head), 3.seconds) should ===(1 to 100)

    }

    "be able to reuse a simple identity graph stage" in {
      val identity = GraphStages.identity[Int]

      Await.result(
        Source(1 to 100).via(identity).via(identity).via(identity).grouped(200).runWith(Sink.head),
        3.seconds) should ===(1 to 100)
    }

    "be able to interpret a simple bidi stage" in {
      val identityBidi = new GraphStage[BidiShape[Int, Int, Int, Int]] {
        val in1 = Inlet[Int]("in1")
        val in2 = Inlet[Int]("in2")
        val out1 = Outlet[Int]("out1")
        val out2 = Outlet[Int]("out2")
        val shape = BidiShape(in1, out1, in2, out2)

        override def createLogic(inheritedAttributes: Attributes): GraphStageLogic = new GraphStageLogic(shape) {
          setHandler(in1,
            new InHandler {
              override def onPush(): Unit = push(out1, grab(in1))
              override def onUpstreamFinish(): Unit = complete(out1)
            })

          setHandler(in2,
            new InHandler {
              override def onPush(): Unit = push(out2, grab(in2))
              override def onUpstreamFinish(): Unit = complete(out2)
            })

          setHandler(out1,
            new OutHandler {
              override def onPull(): Unit = pull(in1)
              override def onDownstreamFinish(cause: Throwable): Unit = cancel(in1, cause)
            })

          setHandler(out2,
            new OutHandler {
              override def onPull(): Unit = pull(in2)
              override def onDownstreamFinish(cause: Throwable): Unit = cancel(in2, cause)
            })
        }

        override def toString = "IdentityBidi"
      }

      val identity = BidiFlow
        .fromGraph(identityBidi)
        .join(Flow[Int].map { x =>
          x
        })

      Await.result(Source(1 to 10).via(identity).grouped(100).runWith(Sink.head), 3.seconds) should ===(1 to 10)

    }

    "be able to interpret and reuse a simple bidi stage" in {
      val identityBidi = new GraphStage[BidiShape[Int, Int, Int, Int]] {
        val in1 = Inlet[Int]("in1")
        val in2 = Inlet[Int]("in2")
        val out1 = Outlet[Int]("out1")
        val out2 = Outlet[Int]("out2")
        val shape = BidiShape(in1, out1, in2, out2)

        override def createLogic(inheritedAttributes: Attributes): GraphStageLogic = new GraphStageLogic(shape) {
          setHandler(in1,
            new InHandler {
              override def onPush(): Unit = push(out1, grab(in1))

              override def onUpstreamFinish(): Unit = complete(out1)
            })

          setHandler(in2,
            new InHandler {
              override def onPush(): Unit = push(out2, grab(in2))

              override def onUpstreamFinish(): Unit = complete(out2)
            })

          setHandler(out1,
            new OutHandler {
              override def onPull(): Unit = pull(in1)

              override def onDownstreamFinish(cause: Throwable): Unit = cancel(in1, cause)
            })

          setHandler(out2,
            new OutHandler {
              override def onPull(): Unit = pull(in2)

              override def onDownstreamFinish(cause: Throwable): Unit = cancel(in2, cause)
            })
        }

        override def toString = "IdentityBidi"
      }

      val identityBidiF = BidiFlow.fromGraph(identityBidi)
      val identity = identityBidiF
        .atop(identityBidiF)
        .atop(identityBidiF)
        .join(Flow[Int].map { x =>
          x
        })

      Await.result(Source(1 to 10).via(identity).grouped(100).runWith(Sink.head), 3.seconds) should ===(1 to 10)

    }

    "be able to interpret a rotated identity bidi stage" in {
      // This is a "rotated" identity BidiStage, as it loops back upstream elements
      // to its upstream, and loops back downstream elementd to its downstream.

      val rotatedBidi = new GraphStage[BidiShape[Int, Int, Int, Int]] {
        val in1 = Inlet[Int]("in1")
        val in2 = Inlet[Int]("in2")
        val out1 = Outlet[Int]("out1")
        val out2 = Outlet[Int]("out2")
        val shape = BidiShape(in1, out1, in2, out2)

        override def createLogic(inheritedAttributes: Attributes): GraphStageLogic = new GraphStageLogic(shape) {
          setHandler(in1,
            new InHandler {
              override def onPush(): Unit = push(out2, grab(in1))

              override def onUpstreamFinish(): Unit = complete(out2)
            })

          setHandler(in2,
            new InHandler {
              override def onPush(): Unit = push(out1, grab(in2))

              override def onUpstreamFinish(): Unit = complete(out1)
            })

          setHandler(out1,
            new OutHandler {
              override def onPull(): Unit = pull(in2)

              override def onDownstreamFinish(cause: Throwable): Unit = cancel(in2, cause)
            })

          setHandler(out2,
            new OutHandler {
              override def onPull(): Unit = pull(in1)

              override def onDownstreamFinish(cause: Throwable): Unit = cancel(in1, cause)
            })
        }

        override def toString = "IdentityBidi"
      }

      val takeAll = Flow[Int].grouped(200).toMat(Sink.head)(Keep.right)

      val (f1, f2) = RunnableGraph
        .fromGraph(GraphDSL.createGraph(takeAll, takeAll)(Keep.both) { implicit b => (out1, out2) =>
          import GraphDSL.Implicits._
          val bidi = b.add(rotatedBidi)

          Source(1 to 10) ~> bidi.in1
          out2 <~ bidi.out2

          bidi.in2 <~ Source(1 to 100)
          bidi.out1 ~> out1
          ClosedShape
        })
        .run()

      Await.result(f1, 3.seconds) should ===(1 to 100)
      Await.result(f2, 3.seconds) should ===(1 to 10)
    }

    "be able to properly report errors if an error happens for an already completed stage" in {

      val failyStage = new GraphStage[SourceShape[Int]] {
        override val shape: SourceShape[Int] = new SourceShape(Outlet[Int]("test.out"))

        override def createLogic(inheritedAttributes: Attributes): GraphStageLogic = new GraphStageLogic(shape) {

          setHandler(shape.out,
            new OutHandler {
              override def onPull(): Unit = {
                completeStage()
                // This cannot be propagated now since the stage is already closed
                push(shape.out, -1)
              }
            })

        }
      }

      EventFilter[IllegalArgumentException](pattern = "Error in stage.*", occurrences = 1).intercept {
        Await.result(Source.fromGraph(failyStage).runWith(Sink.ignore), 3.seconds)
      }
    }

    "be able to properly handle case where a stage fails before subscription happens" in {

      val te = TE("Test failure in preStart")

      val evilLatch = new CountDownLatch(1)

      /*
       * This is a somewhat tricky test setup. We need the following conditions to be met:
       *  - the stage should fail its output port before the ExposedPublisher message is processed
       *  - the enclosing actor (and therefore the stage) should be kept alive until a stray SubscribePending arrives
       *    that has been enqueued after ExposedPublisher message has been enqueued, but before it has been processed
       *
       * To achieve keeping alive the stage for long enough, we use an extra input and output port and instead
       * of failing the stage, we fail only the output port under test.
       *
       * To delay the startup long enough, so both ExposedPublisher and SubscribePending are enqueued, we use an evil
       * latch to delay the preStart() (which in turn delays the enclosing actor's preStart).
       *
       */

      val failyStage = new GraphStage[FanOutShape2[Int, Int, Int]] {
        override val shape: FanOutShape2[Int, Int, Int] =
          new FanOutShape2(Inlet[Int]("test.in"), Outlet[Int]("test.out0"), Outlet[Int]("test.out1"))

        override def createLogic(inheritedAttributes: Attributes): GraphStageLogic = new GraphStageLogic(shape) {

          override def preStart(): Unit = {
            pull(shape.in)
            evilLatch.await()
            fail(shape.out0, te)
          }

          setHandler(shape.out0, ignoreTerminateOutput) // We fail in preStart anyway
          setHandler(shape.out1, ignoreTerminateOutput) // We fail in preStart anyway
          passAlong(shape.in, shape.out1)
        }
      }

      val downstream0 = TestSubscriber.probe[Int]()
      val downstream1 = TestSubscriber.probe[Int]()

      val upstream = TestPublisher.probe[Int]()

      RunnableGraph
        .fromGraph(GraphDSL.create() { implicit b =>
          import GraphDSL.Implicits._
          val faily = b.add(failyStage)

          Source.fromPublisher(upstream) ~> faily.in
          faily.out0                     ~> Sink.fromSubscriber(downstream0)
          faily.out1                     ~> Sink.fromSubscriber(downstream1)

          ClosedShape
        })
        // Fuzzing needs to be off, so that the failure can propagate to the output boundary before the ExposedPublisher
        // message.
        .withAttributes(ActorAttributes.fuzzingMode(false))
        .run()

      evilLatch.countDown()
      downstream0.expectSubscriptionAndError(te)

      // If an NPE would happen due to unset exposedPublisher (see #19338) this would receive a failure instead
      // of the actual element
      downstream1.request(1)
      upstream.sendNext(42)
      downstream1.expectNext(42)

      upstream.sendComplete()
      downstream1.expectComplete()

    }

    "be able to handle Publisher spec violations without leaking" in {
      val filthyPublisher = new Publisher[Int] {
        override def subscribe(s: Subscriber[? >: Int]): Unit = {
          s.onSubscribe(new Subscription {
            override def cancel(): Unit = ()
            override def request(n: Long): Unit = throw TE("violating your spec")
          })
        }
      }

      val upstream = TestPublisher.probe[Int]()
      val downstream = TestSubscriber.probe[Int]()

      Source
        .combine(Source.fromPublisher(filthyPublisher), Source.fromPublisher(upstream))(count => Merge(count))
        .runWith(Sink.fromSubscriber(downstream))

      upstream.ensureSubscription()
      upstream.expectCancellation()

      downstream.ensureSubscription()

      val ise = downstream.expectError()
      ise shouldBe an[IllegalStateException]
      ise.getCause shouldBe a[SpecViolation]
      ise.getCause.getCause shouldBe a[TE]
      ise.getCause.getCause should (have.message("violating your spec"))
    }

    "be able to handle Subscriber spec violations without leaking" in {
      val filthySubscriber = new Subscriber[Int] {
        override def onSubscribe(s: Subscription): Unit = s.request(1)
        override def onError(t: Throwable): Unit = ()
        override def onComplete(): Unit = ()
        override def onNext(t: Int): Unit = throw TE("violating your spec")
      }

      val upstream = TestPublisher.probe[Int]()
      val downstream = TestSubscriber.probe[Int]()

      EventFilter[NullPointerException](occurrences = 0).intercept {
        Source
          .fromPublisher(upstream)
          .alsoTo(Sink.fromSubscriber(downstream))
          .runWith(Sink.fromSubscriber(filthySubscriber))

        upstream.sendNext(0)

        downstream.requestNext(0)
        val ise = downstream.expectError()
        ise shouldBe an[IllegalStateException]
        ise.getCause shouldBe a[SpecViolation]
        ise.getCause.getCause shouldBe a[TE]
        ise.getCause.getCause should (have.message("violating your spec"))

        upstream.expectCancellation()
      }
    }

    "trigger postStop in all stages when abruptly terminated (and no upstream boundaries)" in {
      val mat = Materializer(system)
      val gotStop = TestLatch(1)

      object PostStopSnitchFlow extends SimpleLinearGraphStage[String] {
        override def createLogic(inheritedAttributes: Attributes): GraphStageLogic = new GraphStageLogic(shape) {
          setHandler(in,
            new InHandler {
              override def onPush(): Unit = push(out, grab(in))
            })
          setHandler(out,
            new OutHandler {
              override def onPull(): Unit = pull(in)
            })

          override def postStop(): Unit = {
            gotStop.countDown()
          }
        }
      }

      val downstream = TestSubscriber.probe[String]()

      Source.repeat("whatever").via(PostStopSnitchFlow).to(Sink.fromSubscriber(downstream)).run()(mat)

      downstream.requestNext()

      mat.shutdown()
      Await.ready(gotStop, remainingOrDefault)

      val propagatedError = downstream.expectError()
      propagatedError shouldBe an[AbruptTerminationException]
    }

    // reproduces #24719
    "not allow a second subscriber" in {
      val done = Promise[Done]()
      Source
        .single(Source.fromPublisher(new Publisher[Int] {
          def subscribe(s: Subscriber[? >: Int]): Unit = {
            s.onSubscribe(new Subscription {
              def cancel(): Unit = ()
              def request(n: Long): Unit = ()
            })
            // reactive streams 2.5 - must cancel if called with onSubscribe when already have one running
            s.onSubscribe(new Subscription {
              def cancel(): Unit =
                done.trySuccess(Done)
              def request(n: Long): Unit =
                done.tryFailure(new IllegalStateException("request should not have been invoked"))
            })
          }
        }))
        .flatten
        .runWith(Sink.ignore)
      done.future.futureValue // would throw on failure
    }

    "terminate actor graph interpreter when initial shell completes without subfused interpreters" in {
      val mat = Materializer(system).asInstanceOf[PhasedFusingActorMaterializer]

      Source.empty[Int].to(Sink.ignore).run()(mat)

      // Wait briefly for the stream to complete and the actor to stop
      mat.supervisor.tell(StreamSupervisor.GetChildren, testActor)
      val children = expectMsgType[StreamSupervisor.Children]
      // After Source.empty completes, the actor should have stopped already
      // (preStart calls context.stop(self) when activeInterpreters is empty)
      // If children is empty, actor already stopped; otherwise watch and expect termination
      if (children.children.nonEmpty) {
        val interpreterRef = children.children.head
        watch(interpreterRef)
        expectTerminated(interpreterRef, remainingOrDefault)
      }
    }

    "continue working with subfused interpreters after initial shell reference is released" in {
      val mat = Materializer(system).asInstanceOf[PhasedFusingActorMaterializer]

      // flatMapConcat triggers subfusing: the inner Source is materialized via
      // SubFusingActorMaterializerImpl, which registers additional shells into
      // the same ActorGraphInterpreter actor via registerShell.
      val upstream = TestPublisher.probe[Int]()
      val downstream = TestSubscriber.probe[Int]()

      Source
        .fromPublisher(upstream)
        .flatMapConcat(i => Source.single(i * 10))
        .to(Sink.fromSubscriber(downstream))
        .run()(mat)

      mat.supervisor.tell(StreamSupervisor.GetChildren, testActor)
      val children = expectMsgType[StreamSupervisor.Children]
      val interpreterRef = children.children.head
      watch(interpreterRef)

      // Process elements through subfused inner sources
      downstream.request(3)
      upstream.sendNext(1)
      downstream.expectNext(10)
      upstream.sendNext(2)
      downstream.expectNext(20)
      upstream.sendNext(3)
      downstream.expectNext(30)

      // Complete the upstream: initial shell completes, subfused shells finish
      upstream.sendComplete()
      downstream.expectComplete()

      // Actor should terminate: all shells (initial + subfused) have completed
      expectTerminated(interpreterRef, remainingOrDefault)
    }

  }
}
