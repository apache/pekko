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

import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.Done
import pekko.stream.impl.TraversalTestUtils
import pekko.stream.javadsl.GraphDslTest
import pekko.stream.testkit.Utils._
import pekko.stream.testkit._
import pekko.stream.testkit.scaladsl.{ TestSink, TestSource }
import pekko.stream.{ ActorAttributes, Attributes, Supervision }

class FlowWireTapSpec extends StreamSpec {

  import system.dispatcher

  "A wireTap" must {

    "materialize one linear stage between source and sink" in {
      val graph = Source.single(1).wireTap(_ => ()).to(Sink.ignore)
      val result = TraversalTestUtils.testMaterialize(graph.traversalBuilder)
      result.attributesAssignments should have size 3
      result.connections shouldEqual 2
    }

    "retain the port names, tap name and callback location in both DSLs" in {
      val scalaFlow = Flow[Integer].wireTap(_ => ())
      val javaFlow = GraphDslTest.wireTapFlow().asScala
      for ((flow, file) <- Seq(scalaFlow -> "FlowWireTapSpec.scala", javaFlow -> "GraphDslTest.java")) {
        flow.shape.in.s shouldBe "WireTapFunction.in"
        flow.shape.out.s shouldBe "WireTapFunction.out"

        val graph = Source.single(Integer.valueOf(1)).via(flow).to(Sink.ignore)
        val result = TraversalTestUtils.testMaterialize(graph.traversalBuilder)
        val taps =
          result.attributesAssignments.map(_._2).filter(_.get[Attributes.Name].contains(Attributes.Name("wireTap")))
        taps should have size 1
        taps.head.get[Attributes.SourceLocation].get.locationName should include(s"$file:")
      }
    }

    for (stop <- Seq(false, true)) {
      val state = if (stop) "after Stop" else "while the tap is active"
      s"propagate the downstream cancellation cause upstream $state" in {
        val (upstream, downstream) = TestSource[Int]()
          .wireTap { _ =>
            if (stop) throw TE("Stop tapping")
          }
          .toMat(TestSink[Int]())(Keep.both)
          .run()

        downstream.request(1)
        upstream.sendNext(1)
        downstream.expectNext(1)
        val cause = TE("Downstream cancelled")
        downstream.cancel(cause)
        upstream.expectCancellationWithCause(cause)
      }
    }

    "disable a failing tap by default while forwarding every element" in {
      val seen = Vector.newBuilder[Int]
      val result = Source(1 to 4).wireTap { n =>
        seen += n
        if (n == 2) throw TE("Boom!")
      }.runWith(Sink.seq).futureValue

      result shouldEqual (1 to 4)
      seen.result() shouldEqual Seq(1, 2)
    }

    "disable only the tap if its supervision decider throws" in {
      val seen = Vector.newBuilder[Int]
      val result = Source(1 to 3).wireTap { n =>
        seen += n
        throw TE("Tap failed")
      }.withAttributes(ActorAttributes.supervisionStrategy(_ => throw TE("Decider failed"))).runWith(
        Sink.seq).futureValue

      result shouldEqual (1 to 3)
      seen.result() shouldEqual Seq(1)
    }

    for (directive <- Seq(Supervision.Resume, Supervision.Restart)) {
      s"keep invoking a failing tap under $directive" in {
        val seen = Vector.newBuilder[Int]
        val result = Source(1 to 4).wireTap { n =>
          seen += n
          if (n == 2) throw TE("Boom!")
        }.withAttributes(ActorAttributes.supervisionStrategy(_ => directive)).runWith(Sink.seq).futureValue

        result shouldEqual (1 to 4)
        seen.result() shouldEqual (1 to 4)
      }
    }

    "call the procedure for each element" in {
      Source(1 to 100).wireTap(testActor ! _).runWith(Sink.ignore).futureValue
      (1 to 100).foreach { i =>
        expectMsg(i)
      }
    }

    "complete the future for an empty stream" in {
      Source.empty[String].wireTap(testActor ! _).runWith(Sink.ignore).foreach { _ =>
        testActor ! "done"
      }
      expectMsg("done")
    }

    "yield the first error" in {
      val p = TestPublisher.manualProbe[Int]()
      Source.fromPublisher(p).wireTap(testActor ! _).runWith(Sink.ignore).failed.foreach { ex =>
        testActor ! ex
      }
      val proc = p.expectSubscription()
      proc.expectRequest()
      val rte = new RuntimeException("ex") with NoStackTrace
      proc.sendError(rte)
      expectMsg(rte)
    }

    "not cause subsequent stages to be failed if throws (same as wireTap(Sink))" in {
      val error = TE("Boom!")
      val future = Source.single(1).wireTap(_ => throw error).runWith(Sink.ignore)
      future.futureValue shouldEqual Done
    }
  }

}
