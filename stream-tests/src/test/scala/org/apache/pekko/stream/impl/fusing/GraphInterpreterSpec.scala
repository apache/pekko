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
import pekko.stream.SubscriptionWithCancelException.{ NoMoreElementsNeeded, StageWasCompleted }
import pekko.stream.scaladsl.{ Balance, Broadcast, Merge, MergeLatest, Zip }
import pekko.stream.testkit.StreamSpec

class GraphInterpreterSpec extends StreamSpec with GraphInterpreterSpecKit {
  import GraphStages._
  import pekko.Done

  "GraphInterpreter" must {

    // Reusable components
    val identity = GraphStages.identity[Int]
    val detach = detacher[Int]
    val zip = Zip[Int, String]()
    val bcast = Broadcast[Int](2)
    val merge = Merge[Int](2)
    val balance = Balance[Int](2)

    for ((name, sink) <- List("count" -> CountSink, "ignore" -> IgnoreSink)) {
      s"release discarded elements before the next push to the $name sink" in new TestSetup {
        val source = new UpstreamProbe[Any]("source")
        builder(sink).connect(source, sink.shape.in).init()
        stepAll()
        lastEvents() should ===(Set(RequestOne(source)))

        for (element <- List("first", "second")) {
          source.onNext(element)
          lastEvents() should ===(Set(RequestOne(source)))
          // This is the input slot after onPush and before another element arrives or the stream stops.
          interpreter.connections.head.slot should be(GraphInterpreter.Empty)
        }
        source.onComplete()
      }
    }

    "implement identity" in new TestSetup {
      val source = new UpstreamProbe[Int]("source")
      val sink = new DownstreamProbe[Int]("sink")

      builder(identity).connect(source, identity.in).connect(identity.out, sink).init()

      lastEvents() should ===(Set.empty[TestEvent])

      sink.requestOne()
      lastEvents() should ===(Set(RequestOne(source)))

      source.onNext(1)
      lastEvents() should ===(Set(OnNext(sink, 1)))
    }

    "implement chained identity" in new TestSetup {
      val source = new UpstreamProbe[Int]("source")
      val sink = new DownstreamProbe[Int]("sink")

      // Constructing an assembly by hand and resolving ambiguities
      val (logics, _, _) = GraphInterpreterSpecKit.createLogics(Array(identity), Array(source), Array(sink))
      val connections = GraphInterpreterSpecKit.createLinearFlowConnections(logics.toIndexedSeq)

      manualInit(logics, connections)

      lastEvents() should ===(Set.empty[TestEvent])

      sink.requestOne()
      lastEvents() should ===(Set(RequestOne(source)))

      source.onNext(1)
      lastEvents() should ===(Set(OnNext(sink, 1)))
    }
    "implement detacher stage" in new TestSetup {
      val source = new UpstreamProbe[Int]("source")
      val sink = new DownstreamProbe[Int]("sink")

      builder(detach).connect(source, detach.shape.in).connect(detach.shape.out, sink).init()

      lastEvents() should ===(Set.empty[TestEvent])

      sink.requestOne()
      lastEvents() should ===(Set(RequestOne(source)))

      source.onNext(1)
      lastEvents() should ===(Set(OnNext(sink, 1), RequestOne(source)))

      // Source waits
      source.onNext(2)
      lastEvents() should ===(Set.empty[TestEvent])

      // "pushAndPull"
      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, 2), RequestOne(source)))

      // Sink waits
      sink.requestOne()
      lastEvents() should ===(Set.empty[TestEvent])

      // "pushAndPull"
      source.onNext(3)
      lastEvents() should ===(Set(OnNext(sink, 3), RequestOne(source)))
    }

    "implement Zip" in new TestSetup {
      val source1 = new UpstreamProbe[Int]("source1")
      val source2 = new UpstreamProbe[String]("source2")
      val sink = new DownstreamProbe[(Int, String)]("sink")

      builder(zip).connect(source1, zip.in0).connect(source2, zip.in1).connect(zip.out, sink).init()

      lastEvents() should ===(Set.empty[TestEvent])

      sink.requestOne()
      lastEvents() should ===(Set(RequestOne(source1), RequestOne(source2)))

      source1.onNext(42)
      lastEvents() should ===(Set.empty[TestEvent])

      source2.onNext("Meaning of life")
      lastEvents() should ===(Set(OnNext(sink, (42, "Meaning of life")), RequestOne(source1), RequestOne(source2)))
    }

    "let ZipLatest backpressure an input at startup despite downstream demand" in new TestSetup {
      val readings = new UpstreamProbe[Int]("readings")
      val settings = new UpstreamProbe[String]("settings")
      val sink = new DownstreamProbe[(Int, String)]("sink")
      val latest = pekko.stream.scaladsl.ZipLatest[Int, String]()

      builder(latest).connect(readings, latest.in0).connect(settings, latest.in1).connect(latest.out, sink).init()
      stepAll()
      lastEvents() should ===(Set(RequestOne(readings), RequestOne(settings)))

      sink.requestOne()
      lastEvents() should ===(Set.empty[TestEvent])

      readings.onNext(42)
      lastEvents() should ===(Set.empty[TestEvent])

      settings.onNext("C")
      val events = lastEvents()
      events should contain(OnNext(sink, (42, "C")))
      events should contain(RequestOne(readings))

      sink.cancel()
    }

    "implement Broadcast" in new TestSetup {
      val source = new UpstreamProbe[Int]("source")
      val sink1 = new DownstreamProbe[Int]("sink1")
      val sink2 = new DownstreamProbe[Int]("sink2")

      builder(bcast).connect(source, bcast.in).connect(bcast.out(0), sink1).connect(bcast.out(1), sink2).init()

      lastEvents() should ===(Set.empty[TestEvent])

      sink1.requestOne()
      lastEvents() should ===(Set.empty[TestEvent])

      sink2.requestOne()
      lastEvents() should ===(Set(RequestOne(source)))

      source.onNext(1)
      lastEvents() should ===(Set(OnNext(sink1, 1), OnNext(sink2, 1)))

    }

    "implement broadcast-zip" in new TestSetup {
      val source = new UpstreamProbe[Int]("source")
      val sink = new DownstreamProbe[(Int, Int)]("sink")
      val zip = new Zip[Int, Int]

      builder(zip, bcast)
        .connect(source, bcast.in)
        .connect(bcast.out(0), zip.in0)
        .connect(bcast.out(1), zip.in1)
        .connect(zip.out, sink)
        .init()

      lastEvents() should ===(Set.empty[TestEvent])

      sink.requestOne()
      lastEvents() should ===(Set(RequestOne(source)))

      source.onNext(1)
      lastEvents() should ===(Set(OnNext(sink, (1, 1)), RequestOne(source)))

      sink.requestOne()
      source.onNext(2)
      lastEvents() should ===(Set(OnNext(sink, (2, 2)), RequestOne(source)))

    }

    "implement zip-broadcast" in new TestSetup {
      val source1 = new UpstreamProbe[Int]("source1")
      val source2 = new UpstreamProbe[Int]("source2")
      val sink1 = new DownstreamProbe[(Int, Int)]("sink")
      val sink2 = new DownstreamProbe[(Int, Int)]("sink2")
      val zip = new Zip[Int, Int]
      val bcast = Broadcast[(Int, Int)](2)

      builder(bcast, zip)
        .connect(source1, zip.in0)
        .connect(source2, zip.in1)
        .connect(zip.out, bcast.in)
        .connect(bcast.out(0), sink1)
        .connect(bcast.out(1), sink2)
        .init()

      lastEvents() should ===(Set.empty[TestEvent])

      sink1.requestOne()
      lastEvents() should ===(Set(RequestOne(source1), RequestOne(source2)))

      sink2.requestOne()

      source1.onNext(1)
      lastEvents() should ===(Set.empty[TestEvent])

      source2.onNext(2)
      lastEvents() should ===(
        Set(OnNext(sink1, (1, 2)), OnNext(sink2, (1, 2)), RequestOne(source1), RequestOne(source2)))

    }

    "implement merge" in new TestSetup {
      val source1 = new UpstreamProbe[Int]("source1")
      val source2 = new UpstreamProbe[Int]("source2")
      val sink = new DownstreamProbe[Int]("sink")

      builder(merge).connect(source1, merge.in(0)).connect(source2, merge.in(1)).connect(merge.out, sink).init()

      lastEvents() should ===(Set.empty[TestEvent])

      sink.requestOne()
      lastEvents() should ===(Set(RequestOne(source1), RequestOne(source2)))

      source1.onNext(1)
      lastEvents() should ===(Set(OnNext(sink, 1), RequestOne(source1)))

      source2.onNext(2)
      lastEvents() should ===(Set.empty[TestEvent])

      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, 2), RequestOne(source2)))

      sink.requestOne()
      lastEvents() should ===(Set.empty[TestEvent])

      source2.onNext(3)
      lastEvents() should ===(Set(OnNext(sink, 3), RequestOne(source2)))

      sink.requestOne()
      lastEvents() should ===(Set.empty[TestEvent])

      source1.onNext(4)
      lastEvents() should ===(Set(OnNext(sink, 4), RequestOne(source1)))

    }

    abstract class MergeLatestSetup(eagerComplete: Boolean = false) extends TestSetup {
      val left = new UpstreamProbe[Int]("left")
      val right = new UpstreamProbe[Int]("right")
      val sink = new DownstreamProbe[List[Int]]("sink")
      val latest = MergeLatest[Int](2, eagerComplete)

      builder(latest)
        .connect(left, latest.shape.in(0))
        .connect(right, latest.shape.in(1))
        .connect(latest.shape.out, sink)
        .init()
      stepAll()
      lastEvents() should ===(Set(RequestOne(left), RequestOne(right)))
    }

    "pull a MergeLatest input again only after emitting its pending list" in new MergeLatestSetup() {
      // Before both inputs have emitted, only the latest value from the left matters.
      left.onNext(1)
      lastEvents() should ===(Set(RequestOne(left)))
      left.onNext(2)
      lastEvents() should ===(Set(RequestOne(left)))

      right.onNext(10)
      left.onNext(3)
      lastEvents() should ===(Set.empty[TestEvent])

      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, List(2, 10)), RequestOne(right)))
      right.onNext(20)
      lastEvents() should ===(Set.empty[TestEvent])
      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, List(3, 10)), RequestOne(left)))
      left.onComplete()
      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, List(3, 20)), RequestOne(right)))

      right.onNext(30)
      right.onComplete()
      lastEvents() should ===(Set.empty[TestEvent])
      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, List(3, 30)), OnComplete(sink)))
    }

    "build each MergeLatest result when the update arrives, not when downstream pulls" in new TestSetup {
      val left = new UpstreamProbe[AnyRef]("left")
      val right = new UpstreamProbe[AnyRef]("right")
      val sink = new DownstreamProbe[String]("sink")
      var calls = 0
      val latest = new MergeLatest[AnyRef, String](2, false)(values => {
        calls += 1
        values.mkString(":")
      })

      builder(latest).connect(left, latest.in(0)).connect(right, latest.in(1)).connect(latest.out, sink).init()
      stepAll()
      lastEvents() should ===(Set(RequestOne(left), RequestOne(right)))
      left.onNext("a")
      calls should ===(0)
      lastEvents() should ===(Set(RequestOne(left)))
      right.onNext("b")
      calls should ===(1)
      left.onNext("c")
      calls should ===(2)
      left.onComplete()
      right.onComplete()
      lastEvents() should ===(Set.empty[TestEvent])

      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, "a:b")))
      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, "c:b"), OnComplete(sink)))
      calls should ===(2)
    }

    "drain a completed MergeLatest input's pending list and keep pulling the other input" in new MergeLatestSetup() {
      left.onNext(1)
      lastEvents() should ===(Set(RequestOne(left)))
      right.onNext(10)
      left.onNext(2)
      right.onComplete()
      lastEvents() should ===(Set.empty[TestEvent])

      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, List(1, 10))))
      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, List(2, 10)), RequestOne(left)))

      left.onNext(3)
      left.onComplete()
      lastEvents() should ===(Set.empty[TestEvent])
      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, List(3, 10)), OnComplete(sink)))
    }

    "drain accepted MergeLatest updates on eager completion without pulling again" in new MergeLatestSetup(true) {
      left.onNext(1)
      lastEvents() should ===(Set(RequestOne(left)))
      right.onNext(10)
      left.onNext(2)
      right.onComplete()
      lastEvents() should ===(Set(Cancel(left, StageWasCompleted)))

      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, List(1, 10))))
      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, List(2, 10)), OnComplete(sink)))
    }

    "cancel both MergeLatest inputs with a list pending" in new MergeLatestSetup() {
      left.onNext(1)
      lastEvents() should ===(Set(RequestOne(left)))
      right.onNext(10)
      sink.cancel()
      lastEvents() should ===(Set(Cancel(left, NoMoreElementsNeeded), Cancel(right, NoMoreElementsNeeded)))
    }

    "implement balance" in new TestSetup {
      val source = new UpstreamProbe[Int]("source")
      val sink1 = new DownstreamProbe[Int]("sink1")
      val sink2 = new DownstreamProbe[Int]("sink2")

      builder(balance).connect(source, balance.in).connect(balance.out(0), sink1).connect(balance.out(1), sink2).init()

      lastEvents() should ===(Set.empty[TestEvent])

      sink1.requestOne()
      lastEvents() should ===(Set(RequestOne(source)))

      sink2.requestOne()
      lastEvents() should ===(Set.empty[TestEvent])

      source.onNext(1)
      lastEvents() should ===(Set(OnNext(sink1, 1), RequestOne(source)))

      source.onNext(2)
      lastEvents() should ===(Set(OnNext(sink2, 2)))
    }

    "implement non-divergent cycle" in new TestSetup {
      val source = new UpstreamProbe[Int]("source")
      val sink = new DownstreamProbe[Int]("sink")

      builder(merge, balance)
        .connect(source, merge.in(0))
        .connect(merge.out, balance.in)
        .connect(balance.out(0), sink)
        .connect(balance.out(1), merge.in(1))
        .init()

      lastEvents() should ===(Set.empty[TestEvent])

      sink.requestOne()
      lastEvents() should ===(Set(RequestOne(source)))

      source.onNext(1)
      lastEvents() should ===(Set(OnNext(sink, 1), RequestOne(source)))

      // Token enters merge-balance cycle and gets stuck
      source.onNext(2)
      lastEvents() should ===(Set(RequestOne(source)))

      // Unstuck it
      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, 2)))

    }

    "implement divergent cycle" in new TestSetup {
      val source = new UpstreamProbe[Int]("source")
      val sink = new DownstreamProbe[Int]("sink")

      builder(detach, balance, merge)
        .connect(source, merge.in(0))
        .connect(merge.out, balance.in)
        .connect(balance.out(0), sink)
        .connect(balance.out(1), detach.shape.in)
        .connect(detach.shape.out, merge.in(1))
        .init()

      lastEvents() should ===(Set.empty[TestEvent])

      sink.requestOne()
      lastEvents() should ===(Set(RequestOne(source)))

      source.onNext(1)
      lastEvents() should ===(Set(OnNext(sink, 1), RequestOne(source)))

      // Token enters merge-balance cycle and spins until event limit
      // Without the limit this would spin forever (where forever = Int.MaxValue iterations)
      source.onNext(2, eventLimit = 1000)
      lastEvents() should ===(Set(RequestOne(source)))

      // The cycle is still alive and kicking, just suspended due to the event limit
      interpreter.isSuspended should be(true)

      // Do to the fairness properties of both the interpreter event queue and the balance stage
      // the element will eventually leave the cycle and reaches the sink.
      // This should not hang even though we do not have an event limit set
      sink.requestOne()
      lastEvents() should ===(Set(OnNext(sink, 2)))

      // The cycle is now empty
      interpreter.isSuspended should be(false)
    }

    "release all stage references when finishing an active interpreter" in new TestSetup {
      val source = new UpstreamProbe[Int]("source")
      val sink = new DownstreamProbe[Int]("sink")
      val identityStage = GraphStages.identity[Int]

      builder(identityStage)
        .connect(source, identityStage.in)
        .connect(identityStage.out, sink)
        .init()

      lastEvents() should ===(Set.empty[TestEvent])

      sink.requestOne()
      lastEvents() should ===(Set(RequestOne(source)))

      // Leave an element queued so finish() also has to release connection payloads
      source.onNext(1, eventLimit = 0)
      interpreter.isSuspended should be(true)
      lastEvents() should ===(Set.empty[TestEvent])
      interpreter.activeStage should not be null
      interpreter.connections.filter(_ ne null).exists(_.slot != GraphInterpreter.Empty) should be(true)

      val logics = interpreter.logics

      // All logics should be non-null initially
      logics.foreach(logic => logic should not be null)

      // Abort the still-running interpreter and release all stage references
      interpreter.finish()

      // After finish(), all stage logics should have been released (set to null)
      logics.foreach(logic => logic should be(null))
      interpreter.activeStage should be(null)

      // Connection-level references should also be nulled to fully break Connection -> GraphStageLogic chains
      interpreter.connections.filter(_ ne null).foreach { conn =>
        conn.inOwner should be(null)
        conn.outOwner should be(null)
        conn.inHandler should be(null)
        conn.outHandler should be(null)
        conn.slot should be(GraphInterpreter.Empty)
      }

      val snapshot = interpreter.toSnapshot
      snapshot.logics.map(_.label).toSet should ===(Set("<completed>"))
      snapshot.connections should have size interpreter.connections.count(_ ne null)
      snapshot.connections.foreach { connection =>
        connection.in.label should ===("<completed>")
        connection.out.label should ===("<completed>")
      }
    }

    "snapshot connections whose stage ids cannot be resolved" in new TestSetup {
      val source = new UpstreamProbe[Int]("source")
      val sink = new DownstreamProbe[Int]("sink")
      val identityStage = GraphStages.identity[Int]

      builder(identityStage)
        .connect(source, identityStage.in)
        .connect(identityStage.out, sink)
        .init()

      interpreter.connections.head.id = -1

      val connectionSnapshot = interpreter.toSnapshot.connections.head
      connectionSnapshot.in.label should ===("<completed>")
      connectionSnapshot.out.label should ===("<completed>")
    }

    "release references after cascading stage completion" in new TestSetup {
      val source = new UpstreamProbe[Int]("source")
      val detachStage = detacher[Int]
      val identityStage = GraphStages.identity[Int]
      val sink = new DownstreamProbe[Int]("sink")

      builder(detachStage, identityStage)
        .connect(source, detachStage.shape.in)
        .connect(detachStage.shape.out, identityStage.in)
        .connect(identityStage.out, sink)
        .init()

      lastEvents() should ===(Set.empty[TestEvent])

      sink.requestOne()
      lastEvents() should ===(Set(RequestOne(source)))

      val logics = interpreter.logics

      // All logics should be non-null initially
      logics.foreach(logic => logic should not be null)

      source.onNext(1)
      lastEvents() should ===(Set(OnNext(sink, 1), RequestOne(source)))

      // Complete the source - this triggers completion of detacher and identity stages.
      // afterStageHasRun releases logics during normal stage completion (not just in finish()).
      source.onComplete()
      lastEvents() should ===(Set(OnComplete(sink)))
      interpreter.isCompleted should be(true)

      // After normal stage completion via afterStageHasRun, all stage logics should be released
      logics.foreach(logic => logic should be(null))

      // Connection-level references should also be nulled when both sides are finalized
      interpreter.connections.filter(_ ne null).foreach { conn =>
        conn.inOwner should be(null)
        conn.outOwner should be(null)
        conn.inHandler should be(null)
        conn.outHandler should be(null)
        conn.slot should be(GraphInterpreter.Empty)
      }
    }

    "allow partial wiring before a watched stage starts" in {
      val (logics, _, _) = GraphInterpreterSpecKit.createLogics(Array(identity), Array.empty, Array.empty)
      val reporter = new TerminationReporterLogic(logics(0), identity)
      // Ports exist, but connections have not been installed by this interpreter fixture.
      reporter.beforePreStart()
    }

    "report each nested stage only once" in {
      val (logics, _, _) = GraphInterpreterSpecKit.createLogics(Array(identity), Array.empty, Array.empty)
      val inner = new TerminationReporterLogic(logics(0), identity)
      val outer = new TerminationReporterLogic(inner, identity)
      val first = new TerminationTracker(2)
      val second = new TerminationTracker(2)
      inner.tracker = first
      outer.tracker = second

      outer.reportTermination()
      outer.reportTermination()
      first.future.isCompleted shouldBe false
      second.future.isCompleted shouldBe false

      val remaining = new RuntimeException("other stage")
      first.stageStopped(remaining)
      second.stageStopped(null)
      first.future.failed.futureValue shouldBe remaining
      second.future.futureValue shouldBe Done
    }

    for (failed <- List(false, true)) {
      s"complete watched-stage callbacks outside the tracker monitor (failed: $failed)" in {
        val tracker = new TerminationTracker(2)
        val completedUnderLock = tracker.future.transform(_ => scala.util.Success(Thread.holdsLock(tracker)))(
          scala.concurrent.ExecutionContext.parasitic)
        tracker.stageStopped(null)
        completedUnderLock.isCompleted shouldBe false
        tracker.stageStopped(if (failed) new RuntimeException("stage failed") else null)
        completedUnderLock.futureValue shouldBe false
      }
    }

    for (eventLimited <- List(false, true)) {
      s"release watched stage references after an async self-stop (event limited: $eventLimited)" in new TestSetup {
        import pekko.stream.{ Attributes, Inlet, Shape, SinkShape }
        import pekko.stream.stage.{ GraphStage, GraphStageLogic, GraphStageWithMaterializedValue, InHandler }

        val source = new UpstreamProbe[Int]("source")
        var inner: GraphStageLogic = null
        val stage: GraphStage[SinkShape[Int]] = new GraphStage[SinkShape[Int]] {
          val in = Inlet[Int]("watched.in")
          override val shape = SinkShape(in)
          override def createLogic(attributes: Attributes): GraphStageLogic = {
            inner = new GraphStageLogic(shape) with InHandler {
              override def onPush(): Unit = ()
              setHandler(in, this)
            }
            inner
          }
        }
        val watched = new TerminationReporterStage(stage.asInstanceOf[GraphStageWithMaterializedValue[Shape, Any]])
        val (logics, _, _) = GraphInterpreterSpecKit.createLogics(Array(watched), Array(source), Array.empty)
        val tracker = new TerminationTracker(1)
        logics(1).asInstanceOf[TerminationReporterLogic].tracker = tracker
        val connections = GraphInterpreterSpecKit.createLinearFlowConnections(logics.toIndexedSeq)
        manualInit(logics, connections)

        // A watched stage keeps the original handler on the element-processing path.
        (connections(0).inOwner should be).theSameInstanceAs(inner)
        (connections(0).inHandler should be).theSameInstanceAs(inner.inHandler(0))
        if (eventLimited) {
          val handler = new GraphInterpreter.EventLimitHandler {
            override def apply(event: Any): Unit = inner.completeStage()
            override def apply(event: Any, eventLimit: Int): Int = {
              inner.completeStage()
              eventLimit - 1
            }
            override def isWaitingForInterpreter: Boolean = false
            override def onInterpreterIdle(): Unit = ()
          }
          interpreter.runAsyncInput(inner, (), GraphStageLogic.NoPromise, handler, 10) shouldBe 9
        } else
          interpreter.runAsyncInput(inner, (), GraphStageLogic.NoPromise, (_: Any) => inner.completeStage())

        tracker.future.value shouldBe Some(scala.util.Success(Done))
        connections(0).inOwner shouldBe null
        connections(0).inHandler shouldBe null
        interpreter.activeStage shouldBe null
        interpreter.execute(10)
        logics.foreach(_ shouldBe null)
        connections(0).outOwner shouldBe null
        connections(0).outHandler shouldBe null
      }
    }

  }

}
