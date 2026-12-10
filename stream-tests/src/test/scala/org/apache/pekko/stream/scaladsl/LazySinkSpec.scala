/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2016-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.scaladsl

import scala.concurrent.Future
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.stream.Attributes.{ Attribute, CancellationStrategy }
import pekko.stream._
import pekko.stream.scaladsl.AttributesSpec.AttributesSink
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.scaladsl.StreamTestKit.assertAllStagesStopped
import pekko.stream.testkit.Utils._

class LazySinkSpec extends StreamSpec("""
    pekko.stream.materializer.initial-input-buffer-size = 1
    pekko.stream.materializer.max-input-buffer-size = 1
  """) {

  import system.dispatcher
  val ex = TE("")
  case class MyAttribute() extends Attribute
  val myAttributes = Attributes(MyAttribute())

  "A LazySink" must {
    val afterDelay = Attributes(CancellationStrategy(CancellationStrategy.AfterDelay(50.millis,
      CancellationStrategy.PropagateFailure)))
    for ((strategy, attributes) <- List("default" -> Attributes.none, "delayed" -> afterDelay)) {
      s"propagate the inner cancellation cause and stop ($strategy)" in assertAllStagesStopped {
        val upstream = TestPublisher.probe[Int]()
        val downstream = TestSubscriber.probe[Int]()
        Source.fromPublisher(upstream).runWith(
          Sink.lazySink(() => Sink.fromSubscriber(downstream)).addAttributes(attributes))

        upstream.sendNext(1)
        downstream.request(1).expectNext(1)
        val cause = new RuntimeException("inner sink stopped")
        downstream.cancel(cause)
        upstream.expectCancellationWithCause(cause)
      }
    }

    "stop when the inner sink cancels without requesting the buffered last element" in assertAllStagesStopped {
      Source.single(1).runWith(Sink.lazySink(() => Sink.cancelled[Int]).addAttributes(afterDelay)).futureValue shouldBe
      NotUsed
    }

    "provide attributes to inner sink" in {
      val attributes = Source
        .single(Done)
        .toMat(Sink.lazyFutureSink(() => Future(Sink.fromGraph(new AttributesSink()))))(Keep.right)
        .addAttributes(myAttributes)
        .run()

      val attribute = attributes.futureValue.get[MyAttribute]
      attribute should contain(MyAttribute())
    }
  }

}
