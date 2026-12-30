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

package org.apache.pekko.stream.scaladsl

import java.util.stream.Collectors

import scala.util.Using

import org.apache.pekko
import pekko.actor.ActorRef
import pekko.stream._
import pekko.stream.impl.PhasedFusingActorMaterializer
import pekko.stream.impl.StreamSupervisor
import pekko.stream.impl.StreamSupervisor.Children
import pekko.stream.testkit.Utils._
import pekko.stream.testkit._
import pekko.stream.testkit.scaladsl.TestSource
import pekko.util.ByteString

class SinkAsJavaStreamSpec extends StreamSpec(UnboundedMailboxConfig) {

  override protected def checkAllStagesStoppedAfterTest: Boolean = true

  "Java Stream Sink" must {

    "work in happy case" in {
      val javaSource = Source(1 to 100).runWith(StreamConverters.asJavaStream())
      javaSource.count() should ===(100L)
    }

    "read elements sequentially through Sink.asJavaStream" in {
      val result = Using.resource(Source(1 to 3).runWith(Sink.asJavaStream[Int]()))(_.toList())
      result should ===(java.util.List.of(1, 2, 3))
    }

    "propagate upstream failure through Sink.asJavaStream" in {
      val failure = TE("upstream failure")
      val observed = Using.resource(Source.failed[Int](failure).runWith(Sink.asJavaStream[Int]())) { stream =>
        intercept[TE](stream.findFirst())
      }
      assert(observed eq failure)
    }

    "cancel upstream when a short-circuited Java stream from Sink.asJavaStream is closed" in {
      val (upstream, stream) = TestSource[Int]().toMat(Sink.asJavaStream[Int]())(Keep.both).run()
      upstream.sendNext(1)
      Using.resource(stream)(_.findFirst().get()) should ===(1)
      upstream.expectCancellation()
    }

    "fail if parent stream is failed" in {
      val javaSource = Source(1 to 100).map(_ => throw TE("")).runWith(StreamConverters.asJavaStream())
      a[TE] shouldBe thrownBy {
        javaSource.findFirst()
      }
    }

    "work with collector that is assigned to materialized value" in {
      val javaSource = Source(1 to 100).map(_.toString).runWith(StreamConverters.asJavaStream())
      javaSource.collect(Collectors.joining(", ")) should ===((1 to 100).mkString(", "))
    }

    "work with empty stream" in {
      val javaSource = Source.empty.runWith(StreamConverters.asJavaStream())
      javaSource.count() should ===(0L)
    }

    "work with endless stream" in {
      val javaSource = Source.repeat(1).runWith(StreamConverters.asJavaStream())
      javaSource.limit(10).count() should ===(10L)
      javaSource.close()
    }

    "allow overriding the dispatcher using Attributes" in {
      val dispatcher = "pekko.actor.default-dispatcher"
      // Keep another asJavaStream sink alive so the actor name alone cannot identify the new stream.
      withJavaStreamSink(StreamConverters.asJavaStream()) { existing =>
        assertDispatcher(existing, ActorAttributes.IODispatcher.dispatcher)
        withJavaStreamSink(StreamConverters.asJavaStream().addAttributes(ActorAttributes.dispatcher(dispatcher))) {
          ref =>
            ref should not be existing
            assertDispatcher(ref, dispatcher)
        }
      }
    }

    "work in separate IO dispatcher" in {
      withJavaStreamSink(StreamConverters.asJavaStream()) { ref =>
        assertDispatcher(ref, ActorAttributes.IODispatcher.dispatcher)
      }
    }
  }

  private def asJavaStreamChildren(): Set[ActorRef] = {
    SystemMaterializer(system).materializer
      .asInstanceOf[PhasedFusingActorMaterializer]
      .supervisor
      .tell(StreamSupervisor.GetChildren, testActor)
    expectMsgType[Children].children.filter(_.path.toString contains "asJavaStream").toSet
  }

  private def withJavaStreamSink(sink: Sink[ByteString, java.util.stream.Stream[ByteString]])(
      check: ActorRef => Unit): Unit = {
    val before = asJavaStreamChildren()
    val stream = Source.maybe[ByteString].toMat(sink)(Keep.both).run()
    var watched = Option.empty[ActorRef]
    // Preserve an assertion failure if waiting for the stream also fails.
    Using.resource(stream) { _ =>
      val ref = awaitAssert {
        val added = asJavaStreamChildren().diff(before)
        withClue(added) {
          added.size shouldBe 1
          added.head
        }
      }
      watched = Some(watch(ref))
      check(ref)
    } { case (end, javaStream) =>
      Using.resource(watched) { _ =>
        try javaStream.close()
        finally end.trySuccess(None)
      } { _.foreach(ref => expectTerminated(ref)) }
    }
  }
}
