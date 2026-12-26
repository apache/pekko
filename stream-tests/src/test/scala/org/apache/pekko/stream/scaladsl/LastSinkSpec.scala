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

import scala.concurrent.Await
import scala.concurrent.ExecutionContextExecutor
import scala.concurrent.Future
import scala.concurrent.duration._

import org.apache.pekko
import pekko.stream.testkit._

class LastSinkSpec extends StreamSpec with ScriptedTest {

  implicit val ec: ExecutionContextExecutor = system.dispatcher

  checkLast("last", Sink.last[Int], 42)
  checkLast("lastOption", Sink.lastOption[Int], Some(42))

  private def checkLast[R](name: String, sink: Sink[Int, Future[R]], expected: R): Unit = {
    s"Sink.$name" must {
      "yield the only element" in {
        Source.single(42).runWith(sink).futureValue shouldBe expected
      }

      "propagate failure before receiving an element" in {
        val ex = new RuntimeException("upstream failure")
        (Source.failed[Int](ex).runWith(sink).failed.futureValue should be).theSameInstanceAs(ex)
      }

      "propagate failure after receiving an element" in {
        val ex = new RuntimeException("upstream failure")
        val source = Source(1 to 2).map(n => if (n == 2) throw ex else n)
        (source.runWith(sink).failed.futureValue should be).theSameInstanceAs(ex)
      }
    }
  }

  "A Flow with Sink.last" must {

    "yield the last value" in {
      // #last-operator-example
      val source = Source(1 to 10)
      val result: Future[Int] = source.runWith(Sink.last)
      result.map(println)
      // 10
      // #last-operator-example
      result.futureValue shouldEqual 10
    }

    "fail on an empty stream even after a previous materialization received elements" in {
      val sink = Sink.last[Int]
      Source(1 to 3).runWith(sink).futureValue shouldBe 3
      intercept[NoSuchElementException] {
        Await.result(Source.empty[Int].runWith(sink), 1.second)
      }.getMessage should be("last of empty stream")
    }

  }
  "A Flow with Sink.lastOption" must {

    "distinguish a final None element from an empty stream" in {
      val sink = Sink.lastOption[Option[Int]]
      Source(List(Some(42), None)).runWith(sink).futureValue shouldBe Some(None)
      Source.empty[Option[Int]].runWith(sink).futureValue shouldBe None
    }

    "yield the last value" in {
      Await.result(Source(1 to 42).map(identity).runWith(Sink.lastOption), 1.second) should be(Some(42))
    }

    "yield None for empty stream" in {
      // #lastOption-operator-example
      val source = Source.empty[Int]
      val result: Future[Option[Int]] = source.runWith(Sink.lastOption)
      result.map(println)
      // None
      // #lastOption-operator-example
      result.futureValue shouldEqual None
    }

  }

}
