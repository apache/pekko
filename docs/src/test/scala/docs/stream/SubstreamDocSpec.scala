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

package docs.stream

import org.apache.pekko
import pekko.stream.scaladsl.{ Sink, Source }
import pekko.testkit.PekkoSpec

class SubstreamDocSpec extends PekkoSpec {

  "generate substreams by groupBy" in {
    // #groupBy1
    val source = Source(1 to 10).groupBy(3, _ % 3)
    // #groupBy1

    // #groupBy2
    Source(1 to 10).groupBy(3, _ % 3).to(Sink.ignore).run()
    // #groupBy2

    // #groupBy3
    Source(1 to 10).groupBy(3, _ % 3).mergeSubstreams.runWith(Sink.ignore)
    // #groupBy3

    // #boundedMerge
    val result = Source(1 to 10).groupBy(3, _ % 3).mergeSubstreamsWithParallelism(3).runWith(Sink.seq)
    // #boundedMerge

    val elements = result.futureValue
    elements.size shouldBe 10
    Seq(Seq(1, 4, 7, 10), Seq(2, 5, 8), Seq(3, 6, 9)).foreach { expected =>
      elements.filter(expected.contains(_)) shouldBe expected
    }

    // #groupBy4
    val groups = Source(1 to 10).groupBy(3, _ % 3)
    val twoSlots = groups.mergeSubstreamsWithParallelism(2)
    val oneSlot = groups.concatSubstreams
    // #groupBy4
  }

  "generate substreams by splitWhen and splitAfter" in {
    // #splitWhenAfter
    Source(1 to 10).splitWhen(_ == 3)

    Source(1 to 10).splitAfter(_ == 3)
    // #splitWhenAfter

    // #wordCount
    val text =
      "This is the first line.\n" +
      "The second line.\n" +
      "There is also the 3rd line\n"

    val charCount = Source(text.toList)
      .splitAfter { _ == '\n' }
      .filter(_ != '\n')
      .map(_ => 1)
      .reduce(_ + _)
      .to(Sink.foreach(println))
      .run()
    // #wordCount
  }

  "generate substreams by flatMapConcat and flatMapMerge" in {
    // #flatMapConcat
    Source(1 to 2).flatMapConcat(i => Source(List.fill(3)(i))).runWith(Sink.ignore)
    // #flatMapConcat

    // #flatMapMerge
    Source(1 to 2).flatMapMerge(2, i => Source(List.fill(3)(i))).runWith(Sink.ignore)
    // #flatMapMerge
  }
}
