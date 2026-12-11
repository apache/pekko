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

import org.apache.pekko
import pekko.stream.testkit.scaladsl.TestSink
import pekko.stream.testkit.scaladsl.TestSource
import pekko.testkit.PekkoSpec

import scala.annotation.nowarn

@nowarn // for keeping imports
class FlowPrependSpec extends PekkoSpec {

//#prepend

//#prepend

  "An Prepend flow" should {

    "keep both materialized values without pulling the original source until the prefix completes" in {
      val tail = Source.lazySource(() => Source.single(2).mapMaterializedValue(_ => "tail"))
      val ((tailMat, prefix), out) =
        tail.prependLazyMat(TestSource[Int]())(Keep.both).toMat(TestSink[Int]())(Keep.both).run()

      out.request(2)
      prefix.sendNext(1)
      out.expectNext(1)
      tailMat.isCompleted shouldBe false

      prefix.sendComplete()
      out.expectNext(2).expectComplete()
      tailMat.futureValue shouldBe "tail"
    }

    "work in entrance example" in {
      // #prepend
      val ladies = Source(List("Emma", "Emily"))
      val gentlemen = Source(List("Liam", "William"))

      gentlemen.prepend(ladies).runWith(Sink.foreach(println))
      // this will print "Emma", "Emily", "Liam", "William"
      // #prepend
    }

    "work in lazy entrance example" in {
      // #prependLazy
      val ladies = Source(List("Emma", "Emily"))
      val gentlemen = Source(List("Liam", "William"))

      gentlemen.prependLazy(ladies).runWith(Sink.foreach(println))
      // this will print "Emma", "Emily", "Liam", "William"
      // #prependLazy
    }
  }
}
