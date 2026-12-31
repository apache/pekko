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

package org.apache.pekko.stream.impl.fusing

import scala.concurrent.{ Await, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.event.{ Logging, LoggingAdapter }
import pekko.stream._
import pekko.stream.impl.fusing.GraphStages.SimpleLinearGraphStage
import pekko.stream.scaladsl._
import pekko.stream.stage.GraphStageLogic
import pekko.stream.stage.InHandler
import pekko.stream.stage.OutHandler
import pekko.stream.testkit.StreamSpec
import pekko.testkit.EventFilter
import pekko.util.Clock

class StageErrorLogThrottleSpec extends StreamSpec("""
    pekko.stream.materializer.stage-errors-log-throttle-period = 2s
    pekko.loglevel = DEBUG
  """) with GraphInterpreterSpecKit {

  private def mkFailingStage: SimpleLinearGraphStage[Int] = failWith("test failure")

  private def failWith(reason: String): SimpleLinearGraphStage[Int] = new SimpleLinearGraphStage[Int] {
    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with InHandler with OutHandler {
        setHandlers(in, out, this)
        override def onPush(): Unit = throw new IllegalArgumentException(reason)
        override def onPull(): Unit = pull(in)
      }
  }

  private class RecordingLog(warningsEnabled: Boolean) extends LoggingAdapter {
    var messages = Vector.empty[(Logging.LogLevel, String)]

    override def isErrorEnabled: Boolean = true
    override def isWarningEnabled: Boolean = warningsEnabled
    override def isInfoEnabled: Boolean = false
    override def isDebugEnabled: Boolean = false

    override protected def notifyError(message: String): Unit = messages :+= Logging.ErrorLevel -> message
    override protected def notifyError(cause: Throwable, message: String): Unit =
      fail(s"The suppression summary must not carry a cause: ${cause.getClass.getName}")
    override protected def notifyWarning(message: String): Unit = messages :+= Logging.WarningLevel -> message
    override protected def notifyInfo(message: String): Unit = ()
    override protected def notifyDebug(message: String): Unit = ()
  }

  private val interpreterLog = new RecordingLog(warningsEnabled = true) {
    override protected def notifyError(cause: Throwable, message: String): Unit =
      messages :+= Logging.ErrorLevel -> cause.getMessage
  }
  override val logger: LoggingAdapter = interpreterLog

  "Stage error log throttling" must {

    "flush the old window before admitting an error at the next window boundary" in {
      val log = new RecordingLog(warningsEnabled = true)
      val throttle = new GraphInterpreter.StageErrorLogThrottle(10L, log)

      throttle.shouldLog(-5L) shouldBe true
      throttle.shouldLog(-4L) shouldBe false
      log.messages shouldBe empty

      throttle.shouldLog(5L) shouldBe true
      log.messages shouldBe Vector(
        Logging.WarningLevel -> "1 additional stage error(s) were suppressed during throttle period")
      throttle.flush()
      log.messages.size shouldBe 1
    }

    "preserve the summary with ERROR-only logging and flush it once" in {
      val log = new RecordingLog(warningsEnabled = false)
      val throttle = new GraphInterpreter.StageErrorLogThrottle(10L, log)

      throttle.shouldLog(40L) shouldBe true
      throttle.shouldLog(41L) shouldBe false
      throttle.flush()
      throttle.flush()
      log.messages shouldBe Vector(
        Logging.ErrorLevel -> "1 additional stage error(s) were suppressed during throttle period")
    }

    "flush before logging at the boundary while the interpreter is still running" in new TestSetup {
      val source = new UpstreamProbe[Int]("source")
      val live = new DownstreamProbe[Int]("live")
      val split = Partition[Int](6, i => i)
      val failures = Vector.tabulate(5)(i => failWith(s"failure-$i"))
      val sinks = failures.indices.map(i => new DownstreamProbe[Int](s"sink-$i"))
      val operators = split +: failures
      val graph = new AssemblyBuilder(operators).connect(source, split.in).connect(split.out(5), live)
      failures.indices.foreach { i =>
        graph.connect(split.out(i), failures(i).in).connect(failures(i).out, sinks(i))
      }
      graph.init()
      var now = 0L
      interpreter.initErrorLogThrottle(new Clock {
        override def currentTime(): Long = now
        override def earlierTime(duration: FiniteDuration): Long = now - duration.toNanos
      })
      interpreterLog.messages = Vector.empty
      val period = 2.seconds.toNanos
      def failAt(index: Int, nanos: Long): Unit = {
        now = nanos
        source.onNext(index)
        val errors = lastEvents().collect { case OnError(sink, cause) => sink -> cause.getMessage }
        errors shouldBe Set(sinks(index) -> s"failure-$index")
        interpreter.isCompleted shouldBe false
      }

      val first = Vector(Logging.ErrorLevel -> "failure-0")
      val rolledOver = first ++ Vector(
        Logging.WarningLevel -> "1 additional stage error(s) were suppressed during throttle period",
        Logging.ErrorLevel -> "failure-2")

      // Distinct outlets fail in one connected interpreter. The last outlet survives both windows.
      try {
        live.requestOne()
        sinks.foreach(_.requestOne())
        failAt(0, 0L)
        failAt(1, period - 1L)
        interpreterLog.messages shouldBe first

        failAt(2, period)
        interpreterLog.messages shouldBe rolledOver
        failAt(3, period + 1L)
        failAt(4, period * 2 - 1L)
        source.onNext(5)
        lastEvents() shouldBe Set(OnNext(live, 5))
        interpreterLog.messages shouldBe rolledOver
        source.onComplete()
        lastEvents() shouldBe Set(OnComplete(live))
        interpreter.isCompleted shouldBe true
      } finally interpreter.finish()

      val last = Logging.WarningLevel -> "2 additional stage error(s) were suppressed during throttle period"
      interpreterLog.messages shouldBe (rolledOver :+ last)
    }

    "suppress repeated errors and flush count on stream finish" in {
      // Use Broadcast to fan-out to 5 independent failing stages sharing one interpreter.
      // Only the first error should be logged; the remaining 4 are suppressed by throttling.
      EventFilter.warning(
        message = "4 additional stage error(s) were suppressed during throttle period",
        occurrences = 1).intercept {
        EventFilter[IllegalArgumentException](pattern = "Error in stage.*", occurrences = 1).intercept {
          val done = RunnableGraph
            .fromGraph(GraphDSL.createGraph(Sink.ignore) { implicit b => sink =>
              import GraphDSL.Implicits._
              val bcast = b.add(Broadcast[Int](5, eagerCancel = false))
              Source.single(1) ~> bcast
              bcast.out(0)     ~> b.add(mkFailingStage) ~> sink
              for (i <- 1 until 5) {
                bcast.out(i) ~> b.add(mkFailingStage) ~> b.add(Sink.ignore)
              }
              ClosedShape
            })
            .run()
          Await.ready(done, 3.seconds)
        }
      }
    }

    "not let an Off stage consume the error log budget" in {
      val first = Promise[Int]()
      val second = Promise[Int]()
      val off = Attributes.logLevels(onFailure = Attributes.LogLevels.Off)
      EventFilter.warning(start = "1 additional stage error(s)", occurrences = 0).intercept {
        EventFilter[IllegalArgumentException](pattern = "Error in stage.*", occurrences = 1).intercept {
          val (firstDone, secondDone) = RunnableGraph
            .fromGraph(GraphDSL.createGraph(Sink.ignore, Sink.ignore)(Keep.both) { implicit b => (left, right) =>
              import GraphDSL.Implicits._
              Source.future(first.future)  ~> mkFailingStage.withAttributes(off) ~> left
              Source.future(second.future) ~> mkFailingStage                     ~> right
              ClosedShape
            })
            .run()
          first.success(1)
          Await.result(firstDone.failed, 3.seconds).getMessage shouldBe "test failure"
          second.success(2)
          Await.result(secondDone.failed, 3.seconds).getMessage shouldBe "test failure"
        }
      }
    }

    "not summarize failures that were all set to Off" in {
      val off = Attributes.logLevels(onFailure = Attributes.LogLevels.Off)
      EventFilter.warning(pattern = ".*additional stage error.*", occurrences = 0).intercept {
        EventFilter[IllegalArgumentException](pattern = "Error in stage.*", occurrences = 0).intercept {
          val done = Source.single(1)
            .alsoTo(Flow[Int].via(mkFailingStage.withAttributes(off)).to(Sink.ignore))
            .via(mkFailingStage.withAttributes(off))
            .runWith(Sink.ignore)
          Await.result(done.failed, 3.seconds).getMessage shouldBe "test failure"
        }
      }
    }

    "always log a single error even with throttling enabled" in {
      EventFilter[IllegalArgumentException](pattern = "Error in stage.*", occurrences = 1).intercept {
        val result = Source.single(1).via(mkFailingStage).runWith(Sink.ignore)
        Await.ready(result, 3.seconds)
      }
    }
  }
}

class StageErrorLogThrottleSubstreamSpec extends StreamSpec("""
    pekko.stream.materializer.stage-errors-log-throttle-period = 1d
    pekko.loglevel = DEBUG
  """) {

  "Stage error log throttling" must {
    "log the first error of each interpreter sharing an actor" in {
      val parentReady, childReady = Promise[GraphInterpreter]()
      val parentInput, releaseChild = Promise[Int]()
      val childFailure = Promise[Throwable]()
      val childDone = Promise[pekko.Done]()
      val parentCause = new IllegalArgumentException("parent failure")
      val childCause = new IllegalArgumentException("child failure")

      def failing(cause: Throwable, ready: Promise[GraphInterpreter], start: Materializer => Unit) =
        new SimpleLinearGraphStage[Int] {
          override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
            new GraphStageLogic(shape) with InHandler with OutHandler {
              setHandlers(in, out, this)
              override def preStart(): Unit = {
                ready.success(interpreter)
                start(subFusingMaterializer)
              }
              override def onPush(): Unit = throw cause
              override def onPull(): Unit = pull(in)
            }
        }

      val child = failing(childCause, childReady, _ => ())
      val parent = failing(parentCause, parentReady,
        subMat => {
          // Keep both shells alive until both failures have been logged; stopping a shell could reset its window.
          val (failed, done) = Source.single(1).via(child)
            .watchTermination(Keep.right)
            .recover { case ex if ex eq childCause => 0 }
            .mapAsync(1)(_ => releaseChild.future)
            .toMat(Sink.ignore)(Keep.both).run()(subMat)
          val _ = childFailure.completeWith(failed.failed)
          val _ = childDone.completeWith(done)
        })

      def error(cause: Throwable) = EventFilter.custom(
        { case e: Logging.Error => (e.cause eq cause) && e.message.toString.startsWith("Error in stage") },
        occurrences = 1)
      error(childCause).intercept {
        error(parentCause).intercept {
          val startedAt = System.nanoTime()
          val parentDone = Source.future(parentInput.future).via(parent).runWith(Sink.ignore)
          try {
            val first = Await.result(parentReady.future, 3.seconds)
            val second = Await.result(childReady.future, 3.seconds)
            (first ne second) shouldBe true
            (first.context ne null) shouldBe true
            (first.context eq second.context) shouldBe true
            Await.result(childFailure.future, 3.seconds) shouldBe childCause
            parentDone.isCompleted shouldBe false
            parentInput.success(1)
            Await.result(parentDone.failed, 3.seconds) shouldBe parentCause
            (System.nanoTime() - startedAt) should be < 1.day.toNanos
            childDone.isCompleted shouldBe false
            releaseChild.success(1)
            Await.result(childDone.future, 3.seconds) shouldBe pekko.Done
          } finally {
            parentInput.trySuccess(1)
            releaseChild.trySuccess(1)
            ()
          }
        }
      }
    }
  }
}

class StageErrorLogThrottleDisabledSpec extends StreamSpec("""
    pekko.stream.materializer.stage-errors-log-throttle-period = off
  """) {

  private def mkFailingStage: SimpleLinearGraphStage[Int] = new SimpleLinearGraphStage[Int] {
    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with InHandler with OutHandler {
        setHandlers(in, out, this)
        override def onPush(): Unit = throw new IllegalArgumentException("test failure")
        override def onPull(): Unit = pull(in)
      }
  }

  "Stage error log throttling when disabled" must {

    "log every error individually without suppression" in {
      // With throttling disabled, each stage error should be logged individually.
      // Using 5 parallel failing stages via Broadcast, all 5 errors should appear.
      EventFilter[IllegalArgumentException](pattern = "Error in stage.*", occurrences = 5).intercept {
        val done = RunnableGraph
          .fromGraph(GraphDSL.createGraph(Sink.ignore) { implicit b => sink =>
            import GraphDSL.Implicits._
            val bcast = b.add(Broadcast[Int](5, eagerCancel = false))
            Source.single(1) ~> bcast
            bcast.out(0)     ~> b.add(mkFailingStage) ~> sink
            for (i <- 1 until 5) {
              bcast.out(i) ~> b.add(mkFailingStage) ~> b.add(Sink.ignore)
            }
            ClosedShape
          })
          .run()
        Await.ready(done, 3.seconds)
      }
    }

    "log single error without suppression warning" in {
      EventFilter[IllegalArgumentException](pattern = "Error in stage.*", occurrences = 1).intercept {
        val result = Source.single(1).via(mkFailingStage).runWith(Sink.ignore)
        Await.ready(result, 3.seconds)
      }
    }
  }
}

class StageErrorLogThrottleInvalidSpec extends StreamSpec("""
    pekko.stream.materializer.stage-errors-log-throttle-period = "not a duration"
  """) {
  "An invalid error log throttle setting" must {
    "leave failure logging enabled and preserve each original stream failure" in {
      EventFilter[IllegalArgumentException](pattern = "Error in stage.*", occurrences = 2).intercept {
        for (_ <- 1 to 2) {
          val expected = new IllegalArgumentException("original stage error")
          val stage = new SimpleLinearGraphStage[Int] {
            override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
              new GraphStageLogic(shape) with InHandler with OutHandler {
                setHandlers(in, out, this)
                override def onPush(): Unit = throw expected
                override def onPull(): Unit = pull(in)
              }
          }
          val failure = Source.single(1).via(stage).runWith(Sink.ignore)
          (Await.result(failure.failed, 3.seconds) should be).theSameInstanceAs(expected)
        }
      }
    }
  }
}
