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

import scala.annotation.nowarn
import scala.concurrent.Await

import org.apache.pekko
import pekko.stream.StreamLimitReachedException
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.scaladsl.TestSink

class FlowLimitSpec extends StreamSpec("""
    pekko.stream.materializer.initial-input-buffer-size = 2
  """) {

  "Limit" must {
    "accept explicitly typed Int and Long method values from the Java DSL" in {
      val source = pekko.stream.javadsl.Source.single(42)
      @nowarn("cat=deprecation")
      val intLimit: Int => pekko.stream.javadsl.Source[Int, pekko.NotUsed] = source.limit
      val longLimit: Long => pekko.stream.javadsl.Source[Int, pekko.NotUsed] = source.limit

      Await.result(intLimit(1).asScala.runWith(Sink.head), remainingOrDefault) shouldBe 42
      Await.result(longLimit(Int.MaxValue.toLong + 1).asScala.runWith(Sink.head), remainingOrDefault) shouldBe 42
    }

    "produce empty sequence when source is empty and n = 0" in {
      val input = Range(0, 0, 1)
      val n = input.length
      val future = Source(input).limit(n).grouped(Integer.MAX_VALUE).runWith(Sink.headOption)
      val result = Await.result(future, remainingOrDefault)
      result should be(None)
    }

    "produce output that is identical to the input when n = input.length" in {
      val input = 1 to 6
      val n = input.length
      val future = Source(input).limit(n).grouped(Integer.MAX_VALUE).runWith(Sink.head)
      val result = Await.result(future, remainingOrDefault)
      result should be(input.toSeq)
    }

    "produce output that is identical to the input when n > input.length" in {
      val input = 1 to 6
      val n = input.length + 2 // n > input.length
      val future = Source(input).limit(n).grouped(Integer.MAX_VALUE).runWith(Sink.head)
      val result = Await.result(future, remainingOrDefault)
      result should be(input.toSeq)
    }

    "produce n messages before throwing a StreamLimitReachedException when n < input.size" in {
      val input = 1 to 6
      val n = input.length - 2 // n < input.length

      val probe = Source(input).limit(n).runWith(TestSink[Int]())

      probe
        .request(n + 1)
        .expectNextN(input.take(n))
      probe.expectError() shouldBe a[StreamLimitReachedException]
    }

    "throw a StreamLimitReachedException when n < 0" in {
      val input = 1 to 6
      val n = -1

      val future = Source(input).limit(n).grouped(Integer.MAX_VALUE).runWith(Sink.head)
      a[StreamLimitReachedException] shouldBe thrownBy {
        Await.result(future, remainingOrDefault)
      }
    }
  }
}
