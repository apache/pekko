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

package org.apache.pekko.stream.impl

import scala.concurrent.duration.Duration

import org.apache.pekko
import pekko.NotUsed
import pekko.stream._
import pekko.stream.impl.fusing._
import pekko.stream.scaladsl._
import pekko.stream.stage.GraphStageLogic.{ EagerTerminateInput, EagerTerminateOutput }
import pekko.stream.stage._
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.scaladsl.TestSink

import org.scalatest.concurrent.ScalaFutures

class GraphStageLogicSpec extends StreamSpec with GraphInterpreterSpecKit with ScalaFutures {

  object emit1234 extends GraphStage[FlowShape[Int, Int]] {
    val in = Inlet[Int]("in")
    val out = Outlet[Int]("out")
    override val shape = FlowShape(in, out)
    override def createLogic(attr: Attributes) = new GraphStageLogic(shape) {
      setHandler(in, eagerTerminateInput)
      setHandler(out, eagerTerminateOutput)
      override def preStart(): Unit = {
        emit(out, 1, () => emit(out, 2))
        emit(out, 3, () => emit(out, 4))
      }
    }
  }

  class SubstreamEmit extends GraphStage[SourceShape[Source[Int, NotUsed]]] {
    val out = Outlet[Source[Int, NotUsed]]("out")
    override val shape = SourceShape(out)

    override def createLogic(attr: Attributes) = new GraphStageLogic(shape) with OutHandler {

      setHandler(out, this)

      override def onPull(): Unit = {
        val subOut = new SubSourceOutlet[Int]("subOut")
        subOut.setHandler(new OutHandler {
          override def onPull(): Unit = {
            ()
          }
        })
        subOut.push(1)
        subOut.push(2) // expecting this to fail!

        ???
      }
    }
  }

  object emit5678 extends GraphStage[FlowShape[Int, Int]] {
    val in = Inlet[Int]("in")
    val out = Outlet[Int]("out")
    override val shape = FlowShape(in, out)
    override def createLogic(attr: Attributes) = new GraphStageLogic(shape) {
      setHandler(in,
        new InHandler {
          override def onPush(): Unit = push(out, grab(in))
          override def onUpstreamFinish(): Unit = {
            emit(out, 5, () => emit(out, 6))
            emit(out, 7, () => emit(out, 8))
            completeStage()
          }
        })
      setHandler(out,
        new OutHandler {
          override def onPull(): Unit = pull(in)
        })
    }
  }

  object passThrough extends GraphStage[FlowShape[Int, Int]] {
    val in = Inlet[Int]("in")
    val out = Outlet[Int]("out")
    override val shape = FlowShape(in, out)
    override def createLogic(attr: Attributes) = new GraphStageLogic(shape) {
      setHandler(in,
        new InHandler {
          override def onPush(): Unit = push(out, grab(in))
          override def onUpstreamFinish(): Unit = complete(out)
          override def toString = "InHandler"
        })
      setHandler(out,
        new OutHandler {
          override def onPull(): Unit = pull(in)
          override def toString = "OutHandler"
        })
      override def toString = "GraphStageLogicSpec.passthroughLogic"
    }
    override def toString = "GraphStageLogicSpec.passthrough"
  }

  object emitEmptyIterable extends GraphStage[SourceShape[Int]] {
    val out = Outlet[Int]("out")
    override val shape = SourceShape(out)
    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic = new GraphStageLogic(shape) {

      setHandler(out,
        new OutHandler {
          override def onPull(): Unit = emitMultiple(out, Iterator.empty, () => emit(out, 42, () => completeStage()))
        })
    }
    override def toString = "GraphStageLogicSpec.emitEmptyIterable"
  }

  object EmitSplitIterator extends GraphStage[SourceShape[Int]] {
    val out = Outlet[Int]("out")
    override val shape = SourceShape(out)
    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic = new GraphStageLogic(shape) {
      setHandler(out,
        new OutHandler {
          override def onPull(): Unit = emitMultiple(
            out,
            java.util.stream.Stream.of(1, 2, 3).spliterator(), () => emit(out, 42, () => completeStage()))
        })
    }
    override def toString = "GraphStageLogicSpec.emitEmptyIterable"
  }

  private abstract class EmissionSource extends GraphStage[SourceShape[Int]] {
    protected val out = Outlet[Int]("out")
    override val shape = SourceShape(out)
    protected abstract class Logic extends GraphStageLogic(shape) {
      setHandler(out, eagerTerminateOutput)
    }
  }

  private case class ReadNEmitN(n: Int) extends GraphStage[FlowShape[Int, Int]] {
    override val shape = FlowShape(Inlet[Int]("readN.in"), Outlet[Int]("readN.out"))

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) {
        setHandler(shape.in, EagerTerminateInput)
        setHandler(shape.out, EagerTerminateOutput)
        override def preStart(): Unit =
          readN(shape.in, n)(e => emitMultiple(shape.out, e.iterator, () => completeStage()), _ => ())
      }
  }

  private case class ReadNEmitRestOnComplete(n: Int) extends GraphStage[FlowShape[Int, Int]] {
    override val shape = FlowShape(Inlet[Int]("readN.in"), Outlet[Int]("readN.out"))

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) {
        setHandler(shape.in, EagerTerminateInput)
        setHandler(shape.out, EagerTerminateOutput)
        override def preStart(): Unit =
          readN(shape.in, n)(
            _ => failStage(new IllegalStateException("Shouldn't happen!")),
            e => emitMultiple(shape.out, e.iterator, () => completeStage()))
      }
  }

  "A GraphStageLogic" must {

    "read N and emit N before completing" in {
      Source(1 to 10).via(ReadNEmitN(2)).runWith(TestSink()).request(10).expectNext(1, 2).expectComplete()
    }

    "read N should not emit if upstream completes before N is sent" in {
      Source(1 to 5).via(ReadNEmitN(6)).runWith(TestSink()).request(10).expectComplete()
    }

    "read N should not emit if upstream fails before N is sent" in {
      val error = new IllegalArgumentException("Don't argue like that!")
      Source(1 to 5)
        .map(x => if (x > 3) throw error else x)
        .via(ReadNEmitN(6))
        .runWith(TestSink())
        .request(10)
        .expectError(error)
    }

    "read N should provide elements read if onComplete happens before N elements have been seen" in {
      Source(1 to 5)
        .via(ReadNEmitRestOnComplete(6))
        .runWith(TestSink())
        .request(10)
        .expectNext(1, 2, 3, 4, 5)
        .expectComplete()
    }

    "emit all things before completing" in {

      Source.empty
        .via(emit1234.named("testStage"))
        .runWith(TestSink())
        .request(5)
        .expectNext(1)
        // emitting with callback gives nondeterminism whether 2 or 3 will be pushed first
        .expectNextUnordered(2, 3)
        .expectNext(4)
        .expectComplete()

    }

    "preserve queued emissions when successive callbacks enqueue more elements" in new TestSetup {
      val stage: GraphStage[SourceShape[Int]] = new GraphStage[SourceShape[Int]] {
        val out = Outlet[Int]("out")
        override val shape = SourceShape(out)
        override def createLogic(attr: Attributes): GraphStageLogic = new GraphStageLogic(shape) {
          setHandler(out, eagerTerminateOutput)
          override def preStart(): Unit = {
            emit(out, 1,
              () => {
                emit(out, 3)
                emit(out, 4)
              })
            emit(out, 2, () => emit(out, 5))
            complete(out)
          }
        }
      }
      val sink = new DownstreamProbe[Int]("sink")
      builder(stage).connect(stage.shape.out, sink).init()

      (1 to 4).foreach { expected =>
        sink.requestOne()
        lastEvents() should ===(Set(OnNext(sink, expected)))
      }
      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, 5), OnComplete(sink)))
    }

    "complete without extra demand after repeated completion while emitting" in new TestSetup {
      val stage: GraphStage[SourceShape[Int]] = new GraphStage[SourceShape[Int]] {
        val out = Outlet[Int]("out")
        override val shape = SourceShape(out)
        override def createLogic(attr: Attributes): GraphStageLogic = new GraphStageLogic(shape) {
          setHandler(out, eagerTerminateOutput)
          override def preStart(): Unit = {
            emit(out, 1)
            complete(out)
            completeStage()
          }
        }
      }
      val sink = new DownstreamProbe[Int]("sink")
      builder(stage).connect(stage.shape.out, sink).init()
      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, 1), OnComplete(sink)))
    }

    for (finishStage <- List(false, true)) {
      val finish = if (finishStage) "completeStage" else "complete"
      s"drain earlier emissions before $finish from a callback" in new TestSetup {
        val stage = new EmissionSource {
          override def createLogic(attr: Attributes): GraphStageLogic = new Logic {
            override def preStart(): Unit = {
              emit(out, 1,
                () => {
                  assert(getHandler(out) eq eagerTerminateOutput)
                  if (finishStage) completeStage() else complete(out)
                })
              emit(out, 2)
            }
          }
        }
        val sink = new DownstreamProbe[Int]("sink")
        builder(stage).connect(stage.shape.out, sink).init()
        sink.requestOne()
        lastEvents() should ===(Set(OnNext(sink, 1)))
        sink.requestOne()
        lastEvents() should ===(Set(OnNext(sink, 2), OnComplete(sink)))
      }

      for (abortFirst <- List(false, true)) {
        val order = if (abortFirst) "after" else "before"
        s"deliver $finish requested $order abortEmitting in the same callback" in new TestSetup {
          val stage = new EmissionSource {
            override def createLogic(attr: Attributes): GraphStageLogic = new Logic {
              override def preStart(): Unit = {
                emit(out, 1,
                  () => {
                    if (abortFirst) abortEmitting(out)
                    if (finishStage) completeStage() else complete(out)
                    if (!abortFirst) abortEmitting(out)
                  })
                emit(out, 2)
              }
            }
          }
          val sink = new DownstreamProbe[Int]("sink")
          builder(stage).connect(stage.shape.out, sink).init()
          sink.requestOne()
          lastEvents() should ===(Set(OnNext(sink, 1), OnComplete(sink)))
        }
      }
    }

    "abort older emissions from a callback without dropping later emissions" in new TestSetup {
      val stage = new EmissionSource {
        override def createLogic(attr: Attributes): GraphStageLogic = new Logic {
          override def preStart(): Unit = {
            emit(out, 1,
              () => {
                abortEmitting(out)
                emit(out, 3)
              })
            emit(out, 2)
            complete(out)
          }
        }
      }
      val sink = new DownstreamProbe[Int]("sink")
      builder(stage).connect(stage.shape.out, sink).init()
      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, 1)))
      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, 3), OnComplete(sink)))
    }

    "preserve a handler installed inside a callback as the queue drains" in new TestSetup {
      val stage: GraphStage[SourceShape[Int]] = new GraphStage[SourceShape[Int]] {
        val out = Outlet[Int]("out")
        override val shape = SourceShape(out)
        override def createLogic(attr: Attributes): GraphStageLogic = new GraphStageLogic(shape) {
          val replacement = new OutHandler {
            override def onPull(): Unit = {
              push(out, 3)
              completeStage()
            }
          }
          setHandler(out, eagerTerminateOutput)
          override def preStart(): Unit = {
            emit(out, 1,
              () => {
                assert(getHandler(out) eq eagerTerminateOutput)
                setHandler(out, replacement)
                assert(getHandler(out) eq replacement)
                ()
              })
            emit(out, 2)
          }
        }
      }
      val sink = new DownstreamProbe[Int]("sink")
      builder(stage).connect(stage.shape.out, sink).init()
      (1 to 2).foreach { n =>
        sink.requestOne()
        lastEvents() should ===(Set(OnNext(sink, n)))
      }
      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, 3), OnComplete(sink)))
    }

    "hand an exhausted spliterator's pull to queued emissions without overtaking them" in new TestSetup {
      val stage = new EmissionSource {
        override def createLogic(attr: Attributes): GraphStageLogic = new Logic {
          override def preStart(): Unit = {
            emitMultiple(out, java.util.stream.Stream.of(1).spliterator(), () => emit(out, 4))
            emitMultiple(out, java.util.stream.Stream.empty[Int]().spliterator(),
              () => {
                emitMultiple(out, Iterator(5, 6))
                emitMultiple(out, java.util.stream.Stream.of(7).spliterator(), () => ())
                emit(out, 8)
              })
            emit(out, 2)
            emit(out, 3, () => completeStage())
          }
        }
      }
      val sink = new DownstreamProbe[Int]("sink")
      builder(stage).connect(stage.shape.out, sink).init()
      (1 to 7).foreach { n =>
        sink.requestOne()
        lastEvents() should ===(Set(OnNext(sink, n)))
      }
      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, 8), OnComplete(sink)))
    }

    "reuse a single pull across queued empty spliterators" in new TestSetup {
      val stage = new EmissionSource {
        override def createLogic(attr: Attributes): GraphStageLogic = new Logic {
          override def preStart(): Unit = {
            (1 to 16).foreach { _ =>
              emitMultiple(out, java.util.stream.Stream.empty[Int]().spliterator(), () => ())
            }
            emit(out, 1)
            complete(out)
          }
        }
      }
      val sink = new DownstreamProbe[Int]("sink")
      builder(stage).connect(stage.shape.out, sink).init()
      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, 1), OnComplete(sink)))
    }

    "propagate a callback failure ahead of queued emissions and completion" in new TestSetup {
      val failure = new RuntimeException("callback failed")
      val stage: GraphStage[SourceShape[Int]] = new GraphStage[SourceShape[Int]] {
        val out = Outlet[Int]("out")
        override val shape = SourceShape(out)
        override def createLogic(attr: Attributes): GraphStageLogic = new GraphStageLogic(shape) {
          setHandler(out, eagerTerminateOutput)
          override def preStart(): Unit = {
            emit(out, 1, () => fail(out, failure))
            emit(out, 2)
            completeStage()
          }
        }
      }
      val sink = new DownstreamProbe[Int]("sink")
      builder(stage).connect(stage.shape.out, sink).init()
      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, 1), OnError(sink, failure)))
    }

    "drain both secondary inputs of a backpressured MergePreferred before completing" in new TestSetup {
      val merge = MergePreferred[Int](2)
      val preferred = new UpstreamProbe[Int]("preferred")
      val first = new UpstreamProbe[Int]("first")
      val second = new UpstreamProbe[Int]("second")
      val sink = new DownstreamProbe[Int]("sink")
      builder(merge)
        .connect(preferred, merge.preferred)
        .connect(first, merge.in(0))
        .connect(second, merge.in(1))
        .connect(merge.out, sink)
        .init()
      stepAll()
      lastEvents() should ===(Set(RequestOne(preferred), RequestOne(first), RequestOne(second)))

      preferred.onNext(1)
      first.onNext(10)
      second.onNext(20)
      preferred.onComplete()
      first.onComplete()
      second.onComplete()
      clearEvents()

      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, 1)))
      sink.requestOne()
      val firstSecondary = lastEvents()
      firstSecondary should not contain OnComplete(sink)
      sink.requestOne()
      val lastSecondary = lastEvents()
      lastSecondary should contain(OnComplete(sink))
      (firstSecondary ++ lastSecondary) should ===(Set(OnNext(sink, 10), OnNext(sink, 20), OnComplete(sink)))
    }

    "emit properly after empty iterable" in {

      Source.fromGraph(emitEmptyIterable).runWith(Sink.seq).futureValue should ===(List(42))

    }

    "emit properly when using split iterator" in {

      Source.fromGraph(EmitSplitIterator).runWith(Sink.seq).futureValue should ===(List(1, 2, 3, 42))

    }

    "invoke lifecycle hooks in the right order" in {
      val g = new GraphStage[FlowShape[Int, Int]] {
        val in = Inlet[Int]("in")
        val out = Outlet[Int]("out")
        override val shape = FlowShape(in, out)
        override def createLogic(attr: Attributes) = new GraphStageLogic(shape) {
          setHandler(in, eagerTerminateInput)
          setHandler(out,
            new OutHandler {
              override def onPull(): Unit = {
                completeStage()
                testActor ! "pulled"
              }
            })
          override def preStart(): Unit = testActor ! "preStart"
          override def postStop(): Unit = testActor ! "postStop"
        }
      }
      Source.single(1).via(g).runWith(Sink.ignore)
      expectMsg("preStart")
      expectMsg("pulled")
      expectMsg("postStop")
    }

    "not double-terminate a single stage" in new Builder {
      object g extends GraphStage[FlowShape[Int, Int]] {
        val in = Inlet[Int]("in")
        val out = Outlet[Int]("out")
        override val shape = FlowShape(in, out)
        override def createLogic(attr: Attributes) = new GraphStageLogic(shape) {
          setHandler(in, eagerTerminateInput)
          setHandler(out, eagerTerminateOutput)
          override def postStop(): Unit = testActor ! "postStop2"
        }
      }

      builder(g, passThrough)
        .connect(Upstream, g.in)
        .connect(g.out, passThrough.in)
        .connect(passThrough.out, Downstream)
        .init()

      // note: a bit dangerous assumptions about connection and logic positions here
      // if anything around creating the logics and connections in the builder changes this may fail
      // Save references before execute() since afterStageHasRun releases completed logics
      val gLogic = interpreter.logics(1)
      val passThroughLogic = interpreter.logics(2)
      interpreter.complete(interpreter.connections(0))
      interpreter.cancel(interpreter.connections(1), SubscriptionWithCancelException.NoMoreElementsNeeded)
      interpreter.execute(1)

      expectMsg("postStop2")
      interpreter.isSuspended should ===(true)
      interpreter.isStageCompleted(gLogic) should ===(true)
      interpreter.isStageCompleted(passThroughLogic) should ===(false)
      interpreter.logics(gLogic.stageId) should be(null)
      interpreter.logics(passThroughLogic.stageId) shouldBe theSameInstanceAs(passThroughLogic)
      interpreter.activeStage should be(null)

      val upstreamConnection = interpreter.connections(0)
      upstreamConnection.inOwner should be(null)
      upstreamConnection.inHandler should be(null)

      val partiallyReleasedConnection = interpreter.connections(1)
      partiallyReleasedConnection.outOwner should be(null)
      partiallyReleasedConnection.outHandler should be(null)
      partiallyReleasedConnection.inOwner shouldBe theSameInstanceAs(passThroughLogic)
      partiallyReleasedConnection.inHandler should not be null

      val snapshot = interpreter.toSnapshot
      val partiallyReleasedConnectionSnapshot = snapshot.connections(1)
      partiallyReleasedConnectionSnapshot.out should ===(snapshot.logics(gLogic.stageId))
      partiallyReleasedConnectionSnapshot.in should ===(snapshot.logics(passThroughLogic.stageId))
      partiallyReleasedConnectionSnapshot.out.label should ===("<completed>")
      partiallyReleasedConnectionSnapshot.in.label should not be "<completed>"

      interpreter.execute(1)
      expectNoMessage(Duration.Zero)
      interpreter.isCompleted should ===(false)
      interpreter.isSuspended should ===(false)
    }

    "not allow push from constructor" in {
      object source extends GraphStage[SourceShape[Int]] {
        val out = Outlet[Int]("out")
        override val shape = SourceShape(out)
        override def createLogic(attr: Attributes) = new GraphStageLogic(shape) {
          push(out, 1)
        }
      }

      val ex = intercept[IllegalStateException] { Source.fromGraph(source).runWith(Sink.ignore) }
      ex.getMessage should startWith("not yet initialized: only setHandler is allowed in GraphStageLogic constructor")
    }

    "not allow pull from constructor" in {
      object sink extends GraphStage[SinkShape[Int]] {
        val in = Inlet[Int]("in")
        override val shape = SinkShape(in)
        override def createLogic(attr: Attributes) = new GraphStageLogic(shape) {
          pull(in)
        }
      }

      val ex = intercept[IllegalStateException] { Source.single(1).runWith(sink) }
      ex.getMessage should startWith("not yet initialized: only setHandler is allowed in GraphStageLogic constructor")
    }

    "give a good error message if in handler missing" in {
      val ex = intercept[IllegalStateException] {
        Source
          .maybe[String]
          .via(new GraphStage[FlowShape[String, String]] {
            val in = Inlet[String]("in")
            val out = Outlet[String]("out")
            override val shape: FlowShape[String, String] = FlowShape(in, out)

            override def createLogic(inheritedAttributes: Attributes) =
              new GraphStageLogic(shape) {
                // ups, we forgot to actually set the handlers
              }

            override def toString = "stage-name"
          })
          .runWith(Sink.ignore)
      }
      ex.getMessage should startWith("No handler defined in stage [").and(include("] for in port [in"))
    }

    "give a good error message if out handler missing" in {
      val ex = intercept[IllegalStateException] {
        Source
          .maybe[String]
          .via(new GraphStage[FlowShape[String, String]] {
            val in = Inlet[String]("in")
            val out = Outlet[String]("out")
            override val shape: FlowShape[String, String] = FlowShape(in, out)

            override def createLogic(inheritedAttributes: Attributes) =
              new GraphStageLogic(shape) {
                setHandler(in,
                  new InHandler {
                    override def onPush() = ???
                  })
                // ups we forgot the out handler
              }

            override def toString = "stage-name"
          })
          // just to have another graphstage downstream
          .map(_ => "whatever")
          .runWith(Sink.ignore)
      }
      ex.getMessage should startWith("No handler defined in stage [").and(include("] for out port [out"))
    }

    "give a good error message if out handler missing with downstream boundary" in {
      val ex = intercept[IllegalStateException] {
        Source
          .maybe[String]
          .via(new GraphStage[FlowShape[String, String]] {
            val in = Inlet[String]("in")
            val out = Outlet[String]("out")
            override val shape: FlowShape[String, String] = FlowShape(in, out)

            override def createLogic(inheritedAttributes: Attributes) =
              new GraphStageLogic(shape) {
                setHandler(in,
                  new InHandler {
                    override def onPush() = ???
                  })
                // ups we forgot the out handler
              }

            override def toString = "stage-name"
          })
          .runWith(Sink.ignore.async)
      }
      ex.getMessage should startWith("No handler defined in stage [").and(include("] for out port [out"))
    }

    "give a good error message if handler missing with downstream publisher" in {
      val ex = intercept[IllegalStateException] {
        Source
          .maybe[String]
          .async
          .via(new GraphStage[FlowShape[String, String]] {
            val in = Inlet[String]("in")
            val out = Outlet[String]("out")
            override val shape: FlowShape[String, String] = FlowShape(in, out)

            override def createLogic(inheritedAttributes: Attributes) =
              new GraphStageLogic(shape) {
                setHandler(in,
                  new InHandler {
                    override def onPush() = ???
                  })
                // ups we forgot the out handler
              }

            override def toString = "stage-name"
          })
          .runWith(Sink.ignore)
      }
      ex.getMessage should startWith("No handler defined in stage [").and(include("] for out port [out"))
    }

    "give a good error message if handler missing when stage is an island" in {
      val ex = intercept[IllegalStateException] {
        Source
          .maybe[String]
          .via(new GraphStage[FlowShape[String, String]] {
            val in = Inlet[String]("in")
            val out = Outlet[String]("out")
            override val shape: FlowShape[String, String] = FlowShape(in, out)

            override def createLogic(inheritedAttributes: Attributes) =
              new GraphStageLogic(shape) {
                setHandler(in,
                  new InHandler {
                    override def onPush() = ???
                  })
                // ups we forgot the out handler
              }

            override def toString = "stage-name"
          })
          .async
          .runWith(Sink.ignore)
      }
      ex.getMessage should startWith("No handler defined in stage [").and(include("] for out port [out"))
    }

    "give a good error message if sub source is pushed twice" in {
      intercept[Exception] {
        Source.fromGraph(new SubstreamEmit()).async.runWith(Sink.ignore).futureValue
      }.getCause.getMessage should startWith(
        "Cannot push port (SubSourceOutlet(subOut)) twice, or before it being pulled")
    }

  }

}
