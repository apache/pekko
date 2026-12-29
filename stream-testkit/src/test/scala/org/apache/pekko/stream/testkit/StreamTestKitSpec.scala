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

package org.apache.pekko.stream.testkit

import java.util

import scala.concurrent.duration._
import scala.concurrent.{ Await, Promise }
import scala.util.Try

import org.apache.pekko
import pekko.Done
import pekko.actor.ActorSystem
import pekko.event.Logging
import pekko.stream.Materializer
import pekko.stream.scaladsl.{ Keep, Sink, Source }
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler }
import pekko.stream.testkit.scaladsl.TestSink
import pekko.stream.{ Attributes, Inlet, SinkShape }
import pekko.testkit.TestEvent.Mute
import pekko.testkit.TestEvent.UnMute
import pekko.testkit._

import org.scalatest.events.{ Event, TestCanceled, TestFailed, TestPending, TestSucceeded }
import org.scalatest.{ Args, Assertion, Reporter }

object StreamTestKitSpec {
  // Use ScalaTest's runner so it constructs the NoArgTest and reports the outcome returned by withFixture.
  private def runFixture(body: ActorSystem => Assertion, beforeShutdown: () => Unit = () => (),
      strict: Boolean = false, atSuiteStart: ActorSystem => Unit = _ => ()): List[Event] = {
    var calls = 0
    val events = List.newBuilder[Event]
    val reporter = new Reporter {
      override def apply(event: Event): Unit = events += event
    }
    class Fixture extends StreamSpec("pekko.stream.testkit.all-stages-stopped-timeout = 1 s") {
      "fixture body" in {
        calls += 1
        body(system)
      }
      override protected def atStartup(): Unit = atSuiteStart(system)
      override protected def beforeTermination(): Unit = beforeShutdown()
    }
    val suite = if (strict) new Fixture {
      override protected def checkAllStagesStoppedAfterTest: Boolean = true
    }
    else new Fixture
    val status = suite.run(None, Args(reporter))
    status.waitUntilCompleted()
    status.unreportedException.foreach(throw _)
    assert(calls == 1, s"fixture body ran $calls times")
    events.result()
  }
}

class StreamTestKitSpec extends PekkoSpec {
  import StreamTestKitSpec.runFixture

  private def withLiveSystemStream(result: => Assertion, strict: Boolean = false): List[Event] = {
    val completion = Promise[Done]()
    var cleaned = false
    val events = runFixture(
      sys => {
        completion.completeWith(Source.never[Int].runWith(Sink.ignore)(Materializer.matFromSystem(sys)))
        result
      },
      // Observe actual termination before PekkoSpec shuts down the actor system.
      () => cleaned = Try(Await.ready(completion.future, 3.seconds)).isSuccess,
      strict)
    cleaned shouldBe true
    events
  }

  "StreamTestKit.snapshotString" must {
    import pekko.stream.snapshot._

    def render(logics: Seq[LogicSnapshot], connections: Seq[ConnectionSnapshot]): String = {
      val shell = RunningInterpreterImpl(logics, connections, "idle", logics.size, Nil)
      scaladsl.StreamTestKit.snapshotString(StreamSnapshotImpl(system.deadLetters.path, Seq(shell), Nil))
    }

    "keep both brackets on empty lists" in {
      render(Nil, Nil) should include("logics: [\n  ],\n  connections: [\n  ]")
    }

    "keep the empty logic list of an uninitialized shell" in {
      val snapshot = StreamSnapshotImpl(system.deadLetters.path, Nil, Seq(UninitializedInterpreterImpl(Nil)))
      scaladsl.StreamTestKit.snapshotString(snapshot) should include("logics: [\n  ]\n)\n    Not initialized")
    }

    "keep the empty connection list of a portless stage" in {
      val stage = LogicSnapshotImpl(0, "Portless", Attributes.none)
      render(Seq(stage), Nil) should include("Portless attrs: []\n  ],\n  connections: [\n  ]")
    }

    "close a single connection without changing the logic separators" in {
      val source = LogicSnapshotImpl(0, "Source", Attributes.none)
      val sink = LogicSnapshotImpl(1, "Sink", Attributes.none)
      val link = ConnectionSnapshotImpl(0, sink, source, ConnectionSnapshot.ShouldPull)
      val rendered = render(Seq(source, sink), Seq(link))
      rendered should include("Source attrs: [],\n    Sink attrs: []\n  ],")
      rendered should include("connections: [\n    Connection(0, Sink, Source, ShouldPull)\n  ]")
    }

    "close every connection on its own line" in {
      val source = LogicSnapshotImpl(0, "Source", Attributes.none)
      val map = LogicSnapshotImpl(1, "Map", Attributes.none)
      val sink = LogicSnapshotImpl(2, "Sink", Attributes.none)
      val first = ConnectionSnapshotImpl(0, map, source, ConnectionSnapshot.ShouldPull)
      val last = ConnectionSnapshotImpl(1, sink, map, ConnectionSnapshot.ShouldPush)
      render(Seq(source, map, sink), Seq(first, last)) should include(
        "Connection(0, Map, Source, ShouldPull)\n    Connection(1, Sink, Map, ShouldPush)\n  ]")
    }
  }

  "StreamSpec" must {
    "run each body once and preserve its outcome, even when cleanup is needed" in {
      runFixture(_ => succeed).count(_.isInstanceOf[TestSucceeded]) shouldBe 1
      val original = new IllegalStateException("original failure")
      val failures = withLiveSystemStream(throw original).collect { case event: TestFailed => event.throwable }
      failures should have size 1
      (failures.head.get should be).theSameInstanceAs(original)
    }

    for (strict <- List(false, true)) {
      s"preserve a shared stream and the outcome of a pending test (strict = $strict)" in {
        withSuiteStream(pending, strict).count(_.isInstanceOf[TestPending]) shouldBe 1
      }

      s"preserve a shared stream and the outcome of a canceled test (strict = $strict)" in {
        withSuiteStream(cancel("cancelled"), strict).count(_.isInstanceOf[TestCanceled]) shouldBe 1
      }
    }

    "report a live system stream before cleaning it up when checks are enabled" in {
      val failures = withLiveSystemStream(succeed, strict = true).collect { case event: TestFailed => event.message }
      failures should have size 1
      failures.head should include("expected no StreamSupervisor children")
    }

    "allow a system stream to remain usable until teardown by default" in {
      withSuiteStream(succeed, strict = false).count(_.isInstanceOf[TestSucceeded]) shouldBe 1
    }

    "leave streams on an explicitly owned materializer alone even with checks enabled" in {
      withSuiteStream(succeed, strict = true, custom = true).count(_.isInstanceOf[TestSucceeded]) shouldBe 1
    }
  }

  private def withSuiteStream(result: => Assertion, strict: Boolean, custom: Boolean = false): List[Event] = {
    var finish: () => Unit = () => ()
    var completed = false
    val events = runFixture(
      _ => result,
      () => finish(),
      strict,
      atSuiteStart = sys => {
        val owner = if (custom) Materializer(sys) else Materializer.matFromSystem(sys)
        val (input, output) = Source.maybe[Int].toMat(Sink.head)(Keep.both).run()(owner)
        finish = () =>
          try completed = input.trySuccess(Some(42)) && Try(Await.result(output, 3.seconds)).toOption.contains(42)
          finally if (custom) owner.shutdown()
      })

    completed shouldBe true
    events
  }

  val ex = new Exception("Boom!")

  "A TestSink Probe" must {
    "#toStrict" in {
      Source(1 to 4).runWith(TestSink()).toStrict(remainingOrDefault) should ===(List(1, 2, 3, 4))
    }

    "#toStrict with failing source" in {
      system.eventStream.publish(Mute(EventFilter[Exception]()))
      try {
        val error = intercept[AssertionError] {
          Source
            .fromIterator(() =>
              new Iterator[Int] {
                var i = 0

                override def hasNext: Boolean = true

                override def next(): Int = {
                  i += 1
                  i match {
                    case 3 => throw ex
                    case n => n
                  }
                }
              })
            .runWith(TestSink())
            .toStrict(remainingOrDefault)
        }

        error.getMessage should startWith("toStrict received OnError")
        error.getMessage should include("List(1, 2)")
        error.getCause should ===(ex)
      } finally {
        system.eventStream.publish(UnMute(EventFilter[Exception]()))
      }
    }

    "#toStrict when subscription was already obtained" in {
      val p = Source(1 to 4).runWith(TestSink())
      p.expectSubscription()
      p.toStrict(remainingOrDefault) should ===(List(1, 2, 3, 4))
    }

    "reuse an explicitly observed subscription for successive requests" in {
      val p = Source(1 to 2).runWith(TestSink[Int]())
      p.expectSubscription()
      p.request(1).expectNext(1)
      p.request(1).expectNext(2).expectComplete()
    }

    "switch from direct subscription demand to requestNext on the same probe" in {
      val p = Source(List(7, 4, 9)).runWith(TestSink[Int]())
      val subscription = p.expectSubscription()
      subscription.request(1)
      p.expectNext(7)
      p.requestNext(4)
      p.requestNext() should ===(9)
      p.expectComplete()
    }

    "send only the requested demand after observing the subscription" in {
      val upstream = TestPublisher.manualProbe[Int]()
      val p = Source.fromPublisher(upstream).runWith(TestSink[Int]())
      val subscription = upstream.expectSubscription()
      p.expectSubscription()
      p.ensureSubscription().request(1)
      upstream.expectRequest(subscription, 1)
      subscription.sendNext(42)
      subscription.sendComplete()
      p.expectNext(42).expectComplete()
      upstream.expectNoMessage()
    }

    "cancel an explicitly observed subscription without requesting elements" in {
      val upstream = TestPublisher.manualProbe[Int]()
      val p = Source.fromPublisher(upstream).runWith(TestSink[Int]())
      val subscription = upstream.expectSubscription()
      val observed = p.expectSubscription()
      var cancelled = false
      try {
        p.cancel()
        val actual = upstream.expectEventPF { case TestPublisher.CancelSubscription(s, _) => s }
        assert(actual eq subscription)
        cancelled = true
      } finally {
        if (!cancelled) observed.cancel()
      }
    }

    "#expectNextOrError with right element" in {
      Source(1 to 4).runWith(TestSink()).request(4).expectNextOrError(1, ex)
    }

    "#expectNextOrError with right exception" in {
      Source.failed[Int](ex).runWith(TestSink()).request(4).expectNextOrError(1, ex)
    }

    "#expectNextOrError fail if the next element is not the expected one" in {
      intercept[AssertionError] {
        Source(1 to 4).runWith(TestSink()).request(4).expectNextOrError(100, ex)
      }.getMessage should include("OnNext(1)")
    }

    "#expectError" in {
      Source.failed[Int](ex).runWith(TestSink()).request(1).expectError() should ===(ex)
    }

    "#expectError fail if no error signalled" in {
      intercept[AssertionError] {
        Source(1 to 4).runWith(TestSink()).request(1).expectError()
      }.getMessage should include("OnNext")
    }

    "#expectComplete should fail if error signalled" in {
      intercept[AssertionError] {
        Source.failed[Int](ex).runWith(TestSink()).request(1).expectComplete()
      }.getMessage should include("OnError")
    }

    "#expectComplete should fail if next element signalled" in {
      intercept[AssertionError] {
        Source(1 to 4).runWith(TestSink()).request(1).expectComplete()
      }.getMessage should include("OnNext")
    }

    "#expectNextOrComplete with right element" in {
      Source(1 to 4).runWith(TestSink()).request(4).expectNextOrComplete(1)
    }

    "#expectNextOrComplete with completion" in {
      Source.single(1).runWith(TestSink()).request(4).expectNextOrComplete(1).expectNextOrComplete(1337)
    }

    "#expectNextPF should pass with right element" in {
      val result = Source.single(1).runWith(TestSink()).request(1).expectNextPF {
        case 1 => "success"
      }
      result should be("success")
    }

    "#expectNextPF should fail with wrong element" in {
      intercept[AssertionError] {
        Source.single(1).runWith(TestSink()).request(1).expectNextPF {
          case 2 =>
        }
      }.getMessage should include("message matching partial function")
    }

    "#expectNextWithTimeoutPF should fail after timeout when element delayed" in {
      intercept[AssertionError] {
        val timeout = 100.millis
        // Initial delay is longer than the timeout so an exception will be thrown.
        // It also needs to be dilated since the testkit will dilate the timeout
        // accordingly to `-Dpekko.test.timefactor` value.
        val initialDelay = (timeout * 2).dilated
        val pf: PartialFunction[Any, Unit] = {
          case 1 =>
            system.log.info("Message received :(")
        }
        Source
          .tick(initialDelay, 1.millis, 1)
          .runWith(TestSink())
          .request(1)
          .expectNextWithTimeoutPF(timeout, pf)

      }.getMessage should include("timeout")
    }

    "#expectNextChainingPF should pass with right element" in {
      Source.single(1).runWith(TestSink()).request(1).expectNextChainingPF {
        case 1 =>
      }
    }

    "#expectNextChainingPF should allow to chain test methods" in {
      Source(1 to 2)
        .runWith(TestSink())
        .request(2)
        .expectNextChainingPF {
          case 1 =>
        }
        .expectNext(2)
    }

    "#expectNextChainingPF should fail with wrong element" in {
      intercept[AssertionError] {
        Source.single(1).runWith(TestSink()).request(1).expectNextChainingPF {
          case 2 =>
        }
      }.getMessage should include("message matching partial function")
    }

    "#expectNextChainingPF should fail after timeout when element delayed" in {
      intercept[AssertionError] {
        val timeout = 100.millis
        // Initial delay is longer than the timeout so an exception will be thrown.
        // It also needs to be dilated since the testkit will dilate the timeout
        // accordingly to `-Dpekko.test.timefactor` value.
        val initialDelay = (timeout * 2).dilated
        val pf: PartialFunction[Any, Unit] = {
          case 1 =>
            system.log.info("Message received :(")
        }
        Source
          .tick(initialDelay, 1.millis, 1)
          .runWith(TestSink())
          .request(1)
          .expectNextChainingPF(timeout, pf)
      }.getMessage should include("timeout")
    }

    "#expectNextN given a number of elements" in {
      Source(1 to 4).runWith(TestSink()).request(4).expectNextN(4) should ===(List(1, 2, 3, 4))
    }

    "#expectNextN given specific elements" in {
      Source(1 to 4).runWith(TestSink()).request(4).expectNextN(4) should ===(List(1, 2, 3, 4))
    }

    "#expectNextN given specific elements for java list" in {
      Source(1 to 4).runWith(TestSink[Int]())
        .request(4)
        .expectNextN(util.Arrays.asList(1, 2, 3, 4))
        .expectComplete()
    }
  }

  "TestSinkStage" must {
    def failureSink(onFailure: Throwable => Unit): GraphStage[SinkShape[Int]] =
      new GraphStage[SinkShape[Int]] {
        private val input = Inlet[Int]("failureSink.in")
        override val shape: SinkShape[Int] = SinkShape(input)

        override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
          new GraphStageLogic(shape) with InHandler {
            setHandler(input, this)
            override def preStart(): Unit = pull(input)
            override def onPush(): Unit = throw new AssertionError("unexpected element")
            override def onUpstreamFailure(cause: Throwable): Unit = onFailure(cause)
          }
      }

    "report the upstream failure separately from a thrown callback exception" in {
      val upstream = new RuntimeException("failed")
      val callback = new RuntimeException("failed")
      val received = TestProbe()
      val events = TestProbe()
      val stage = failureSink { cause =>
        received.ref ! cause
        throw callback
      }

      EventFilter.custom({ case error: Logging.Error => error.cause eq callback }, occurrences = 1).intercept {
        Source.failed[Int](upstream).runWith(TestSinkStage(stage, events))
      }
      received.expectMsgType[Throwable] shouldBe theSameInstanceAs(upstream)
      events.expectMsgPF() {
        case GraphStageMessages.StageFailure(GraphStageMessages.Failure(cause), thrown) =>
          cause shouldBe theSameInstanceAs(upstream)
          thrown shouldBe theSameInstanceAs(callback)
      }
    }

    "report the upstream failure when the callback returns normally" in {
      val upstream = new RuntimeException("failed")
      val events = TestProbe()
      Source.failed[Int](upstream).runWith(TestSinkStage(failureSink(_ => ()), events))
      events.expectMsgType[GraphStageMessages.Failure].ex shouldBe theSameInstanceAs(upstream)
    }
  }
}
