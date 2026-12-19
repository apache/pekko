/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2014-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.scaladsl

import java.util.concurrent.ConcurrentLinkedQueue

import scala.concurrent.Future
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.stream.impl.PhasedFusingActorMaterializer
import pekko.stream.impl.fusing.GraphInterpreter
import pekko.stream.stage.{ GraphStage, GraphStageLogic, OutHandler }
import pekko.stream.testkit._
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped
import pekko.stream.{ AbruptStageTerminationException, Attributes, Materializer, Outlet, SourceShape }
import pekko.testkit.{ EventFilter, TestProbe }

class FlowOnCompleteSpec extends StreamSpec("""
    pekko.stream.materializer.initial-input-buffer-size = 2
  """) with ScriptedTest {

  private def checkThrowingCallback(input: Source[Int, ?], expected: Try[Done]): Unit = {
    val results = new ConcurrentLinkedQueue[Try[Done]]
    EventFilter[IllegalStateException](occurrences = 1).intercept {
      assertAllStagesStopped {
        input.runWith(Sink.onComplete[Int] { result =>
          results.add(result)
          throw new IllegalStateException("callback failed") with NoStackTrace
        })
      }
      results.asScala.toList shouldBe List(expected)
    }
  }

  "A Flow with onComplete" must {

    "not retry a callback that throws on completion" in {
      checkThrowingCallback(Source.single(42), Success(Done))
    }

    "not retry a callback that throws on upstream failure" in {
      val cause = new RuntimeException("upstream failed") with NoStackTrace
      checkThrowingCallback(Source.failed[Int](cause), Failure(cause))
    }

    "notify the callback once if stopped before any terminal signal" in {
      val mat = Materializer(system)
      val observer = TestProbe()
      val supervisor = mat.asInstanceOf[PhasedFusingActorMaterializer].supervisor
      observer.watch(supervisor)
      val results = new ConcurrentLinkedQueue[Try[Done]]
      try {
        // A fused source with no publisher boundary to inject an upstream failure on shutdown.
        Source.unfoldAsync[Done, Int](Done) { _ =>
          observer.ref ! Done
          Future.never
        }.runWith(Sink.onComplete[Int](result => results.add(result)))(mat)
        observer.expectMsg(Done)
      } finally mat.shutdown()

      observer.expectTerminated(supervisor)
      results.size() shouldBe 1
      results.remove().failed.get shouldBe an[AbruptStageTerminationException]
    }

    "invoke callback on normal completion" in {
      val onCompleteProbe = TestProbe()
      val p = TestPublisher.manualProbe[Int]()
      Source.fromPublisher(p).to(Sink.onComplete[Int](onCompleteProbe.ref ! _)).run()
      val proc = p.expectSubscription()
      proc.expectRequest()
      proc.sendNext(42)
      onCompleteProbe.expectNoMessage(100.millis)
      proc.sendComplete()
      onCompleteProbe.expectMsg(Success(Done))
    }

    "materialize as a single sink stage and release each discarded element before requesting the next one" in {
      val slots = TestProbe()
      val completed = TestProbe()
      val input = Source.fromGraph(new GraphStage[SourceShape[Int]] {
        val out: Outlet[Int] = Outlet("onCompleteTest.out")
        override val shape: SourceShape[Int] = SourceShape(out)

        override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
          new GraphStageLogic(shape) with OutHandler {
            private var next = 1

            override def preStart(): Unit = slots.ref ! interpreter.logics.length

            override def onPull(): Unit = {
              // The fused stage requested again, but no new element has overwritten the slot.
              val connection = interpreter.connections.find(c => (c ne null) && (c.outOwner eq this)).get
              slots.ref ! connection.slot
              if (next <= 2) {
                push(out, next)
                next += 1
              } else completeStage()
            }

            setHandler(out, this)
          }
      })

      input.runWith(Sink.onComplete[Int](completed.ref ! _)) shouldBe NotUsed
      slots.expectMsg(2) // the fused source and a single sink
      slots.expectMsg(GraphInterpreter.Empty) // initial demand
      slots.expectMsg(GraphInterpreter.Empty) // after the first element
      slots.expectMsg(GraphInterpreter.Empty) // after the second element, before upstream completion
      completed.expectMsg(Success(Done))
    }

    "yield the first error" in {
      val onCompleteProbe = TestProbe()
      val p = TestPublisher.manualProbe[Int]()
      Source.fromPublisher(p).to(Sink.onComplete[Int](onCompleteProbe.ref ! _)).run()
      val proc = p.expectSubscription()
      proc.expectRequest()
      val ex = new RuntimeException("ex") with NoStackTrace
      proc.sendError(ex)
      onCompleteProbe.expectMsg(Failure(ex))
      onCompleteProbe.expectNoMessage(100.millis)
    }

    "invoke callback for an empty stream" in {
      val onCompleteProbe = TestProbe()
      val p = TestPublisher.manualProbe[Int]()
      Source.fromPublisher(p).to(Sink.onComplete[Int](onCompleteProbe.ref ! _)).run()
      val proc = p.expectSubscription()
      proc.expectRequest()
      proc.sendComplete()
      onCompleteProbe.expectMsg(Success(Done))
      onCompleteProbe.expectNoMessage(100.millis)
    }

    "invoke callback after transform and foreach steps " in {
      val onCompleteProbe = TestProbe()
      val p = TestPublisher.manualProbe[Int]()
      import system.dispatcher // for the Future.onComplete
      val foreachSink = Sink.foreach[Int] { x =>
        onCompleteProbe.ref ! ("foreach-" + x)
      }
      val future = Source
        .fromPublisher(p)
        .map { x =>
          onCompleteProbe.ref ! ("map-" + x)
          x
        }
        .runWith(foreachSink)
      future.onComplete { onCompleteProbe.ref ! _ }
      val proc = p.expectSubscription()
      proc.expectRequest()
      proc.sendNext(42)
      proc.sendComplete()
      onCompleteProbe.expectMsg("map-42")
      onCompleteProbe.expectMsg("foreach-42")
      onCompleteProbe.expectMsg(Success(Done))
    }

    "yield error on abrupt termination" in {
      val mat = Materializer(system)
      val onCompleteProbe = TestProbe()
      val p = TestPublisher.manualProbe[Int]()
      Source.fromPublisher(p).to(Sink.onComplete[Int](onCompleteProbe.ref ! _)).run()(mat)
      val proc = p.expectSubscription()
      proc.expectRequest()
      mat.shutdown()

      onCompleteProbe.expectMsgType[Failure[?]]
    }

  }

}
