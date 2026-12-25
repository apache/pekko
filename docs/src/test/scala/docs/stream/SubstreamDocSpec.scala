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

import scala.concurrent.{ ExecutionContext, Future }

import org.apache.pekko
import pekko.{ Done, NotUsed }
import pekko.stream.scaladsl.{ Flow, Keep, Sink, Source }
import pekko.stream.testkit.scaladsl.TestSource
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
    def lineLengths(text: String) =
      Source(text.toList)
        .splitAfter(_ == '\n')
        .filter(_ != '\n')
        .fold(0)((count, _) => count + 1)
        .concatSubstreams

    val text =
      "This is the first line.\n" +
      "The second line.\n" +
      "There is also the 3rd line\n"

    val counts = lineLengths(text).runWith(Sink.seq)
    // #wordCount

    counts.futureValue shouldBe Seq(23, 16, 26)
    lineLengths("\nbc").runWith(Sink.seq).futureValue shouldBe Seq(0, 2)
    lineLengths("a\n\nbc").runWith(Sink.seq).futureValue shouldBe Seq(1, 0, 2)
    lineLengths("a\n\n").runWith(Sink.seq).futureValue shouldBe Seq(1, 0)
    lineLengths("").runWith(Sink.seq).futureValue shouldBe empty
  }

  // #segmentSink
  private def runPerSegment[T](sink: Sink[String, Future[T]]): Flow[String, T, NotUsed] =
    Flow[String]
      .splitAfter(_.isEmpty)
      .prefixAndTail(0)
      .map(_._2)
      .concatSubstreams
      .mapAsync(1)(segment => segment.filterNot(_.isEmpty).runWith(sink))
  // #segmentSink

  "observe a sink result for each segment" in {
    // #segmentResults
    val sum = Sink.fold[Long, String](0L)((total, line) => total + line.toLong)
    val lines = Source(List("2", "3", "", "7", "", "", "11"))
    val printed = lines.via(runPerSegment(sum)).runForeach(println)
    // #segmentResults

    printed.futureValue shouldBe Done
    lines.via(runPerSegment(sum)).runWith(Sink.seq).futureValue shouldBe Seq(5L, 7L, 0L, 11L)
    Source.empty[String].via(runPerSegment(sum)).runWith(Sink.seq).futureValue shouldBe empty
    Source(List("3", "")).via(runPerSegment(sum)).runWith(Sink.seq).futureValue shouldBe Seq(3L)

    val failure = new IllegalStateException("last segment")
    val failing = sum.mapMaterializedValue(_.map { total =>
      if (total == 11L) throw failure
      total
    }(ExecutionContext.parasitic))
    lines.via(runPerSegment(failing)).runWith(Sink.ignore).failed.futureValue shouldBe failure
  }

  "cancel the input when downstream stops after the first segment" in {
    val sum = Sink.fold[Long, String](0L)((total, line) => total + line.toLong)
    val (input, first) = TestSource[String]().via(runPerSegment(sum)).toMat(Sink.head)(Keep.both).run()
    input.sendNext("3").sendNext("")
    first.futureValue shouldBe 3L
    input.expectCancellation()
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
