/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package docs.stream.operators.flow

import org.apache.pekko
import pekko.NotUsed
import pekko.stream.scaladsl.Flow
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source
import pekko.testkit.PekkoSpec

import scala.concurrent.Future
import scala.concurrent.Promise

class FutureFlow extends PekkoSpec {
  import system.dispatcher

  // #base-on-first-element
  // For input 1 to 10, look up the label for id 1 and apply it to values 2 to 10.
  def process(input: Source[Int, NotUsed])(loadLabel: Int => Future[String]): Source[String, NotUsed] =
    input.prefixAndTail(1).flatMapConcat { case (prefix, tail) =>
      prefix.headOption match {
        case Some(id) =>
          val processingFlow = loadLabel(id).map(label => Flow[Int].map(n => s"$label, value: $n"))
          tail.via(Flow.futureFlow(processingFlow))
        case None => Source.empty
      }
    }
  // #base-on-first-element

  "Flow.futureFlow" must {
    "configure the tail using the first element" in {
      val requestedId = Promise[Int]()
      val label = Promise[String]()
      val source = process(Source(1 to 10)) { id =>
        requestedId.success(id)
        label.future
      }
      val result = source.runWith(Sink.seq)

      requestedId.future.futureValue shouldBe 1
      result.isCompleted shouldBe false
      label.success("id: 1")
      result.futureValue shouldBe (2 to 10).map(n => s"id: 1, value: $n")
    }

    "complete without a lookup for empty input" in {
      process(Source.empty[Int])(_ => fail("unexpected lookup")).runWith(Sink.seq).futureValue shouldBe empty
    }

    "propagate a failed lookup" in {
      val cause = new RuntimeException("lookup failed")
      process(Source(1 to 2))(_ => Future.failed(cause)).runWith(Sink.seq).failed.futureValue shouldBe cause
    }
  }
}
