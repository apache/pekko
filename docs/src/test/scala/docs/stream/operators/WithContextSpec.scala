/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2018-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package docs.stream.operators

import org.apache.pekko
import pekko.testkit.PekkoSpec

class WithContextSpec extends PekkoSpec {

  "use asSourceWithContext" in {
    // #asSourceWithContext
    import org.apache.pekko
    import pekko.NotUsed
    import pekko.stream.scaladsl.Source
    import pekko.stream.scaladsl.SourceWithContext

    // values with their contexts as tuples
    val values: Seq[(String, Int)] = Seq("eins" -> 1, "zwei" -> 2, "drei" -> 3)

    // a regular source with the tuples as elements
    val source: Source[(String, Int), NotUsed] = Source(values)

    // split the tuple into stream elements and their context
    val sourceWithContext: SourceWithContext[String, Int, NotUsed] =
      source
        .asSourceWithContext(_._2) // pick the second tuple element as context
        .map(_._1) // keep the first tuple element as stream element

    val mapped: SourceWithContext[String, Int, NotUsed] = sourceWithContext
      // regular operators apply to the element without seeing the context
      .map(s => s.reverse)

    // running the source and asserting the outcome
    import org.apache.pekko.stream.scaladsl.Sink
    val result = mapped.runWith(Sink.seq)
    result.futureValue should contain theSameElementsInOrderAs Seq("snie" -> 1, "iewz" -> 2, "ierd" -> 3)
    // #asSourceWithContext
  }

  "use asFlowWithContext" in {
    // #asFlowWithContext
    import org.apache.pekko.stream.scaladsl.{ Flow, Sink, Source, SourceWithContext }

    val flow = Flow[(String, Int)].map { case (text, tag) => (text + "!", tag + 100) }

    val adapted = flow.asFlowWithContext[String, Int, Int](
      // Build the input to the regular flow.
      collapseContext = Tuple2.apply)(
      // Read the context from each output of the regular flow.
      extractContext = _._2)

    val messages = adapted.map(_._1) // keep the text and the extracted context
    val source = SourceWithContext.fromTuples(Source.single(("order", 7)))
    val result = source.via(messages).runWith(Sink.seq)
    // #asFlowWithContext

    result.futureValue shouldBe Seq(("order!", 107))
  }

  "group within a count or time window while preserving context" in {
    // #groupedWithinWithContext
    import scala.concurrent.duration._

    import org.apache.pekko.NotUsed
    import org.apache.pekko.stream.scaladsl.{ Flow, Source, SourceWithContext }

    val records = SourceWithContext.fromTuples(
      Source(Seq("same" -> 101, "same" -> 103, "last" -> 200)))
    val batchPairs = Flow[(String, Int)].groupedWithin(2, 1.second).map(_.unzip)
    val batches: SourceWithContext[Seq[String], Seq[Int], NotUsed] = records.via(batchPairs)
    // #groupedWithinWithContext

    import scala.concurrent.Promise

    import org.apache.pekko.stream.scaladsl.Sink

    batches.runWith(Sink.seq).futureValue shouldBe
    Seq((Seq("same", "same"), Seq(101, 103)), (Seq("last"), Seq(200)))

    val nextRecord = Promise[(String, Int)]()
    val firstBatch = Promise[(Seq[String], Seq[Int])]()
    val result = SourceWithContext
      .fromTuples(Source.single("first" -> 7).concat(Source.future(nextRecord.future)))
      .via(batchPairs)
      .asSource
      .map { batch =>
        val _ = firstBatch.trySuccess(batch)
        batch
      }
      .runWith(Sink.seq)

    try firstBatch.future.futureValue shouldBe ((Seq("first"), Seq(7)))
    finally { val _ = nextRecord.trySuccess("next" -> 8) }
    result.futureValue shouldBe Seq((Seq("first"), Seq(7)), (Seq("next"), Seq(8)))
  }

  "use filtering and truncating operators with context" in {
    // #withContextOperators
    import org.apache.pekko
    import pekko.NotUsed
    import pekko.stream.scaladsl.Sink
    import pekko.stream.scaladsl.Source
    import pekko.stream.scaladsl.SourceWithContext

    val values: Seq[(String, Int)] =
      Seq("eins" -> 1, "eins" -> 2, "zwei" -> 3, "drei" -> 4)

    val filtered: SourceWithContext[String, Int, NotUsed] =
      Source(values)
        .asSourceWithContext(_._2)
        .map(_._1)
        .dropRepeated()
        .mapOption(word => if (word.startsWith("z")) None else Some(word.toUpperCase))
        .take(2)

    val result = filtered.runWith(Sink.seq)
    result.futureValue should contain theSameElementsInOrderAs Seq("EINS" -> 1, "DREI" -> 4)
    // #withContextOperators
  }

  "use RestartSourceWithContext.withBackoff" in {
    // #restartSourceWithContextWithBackoff
    import java.util.concurrent.atomic.AtomicLong

    import scala.concurrent.duration._

    import org.apache.pekko
    import pekko.NotUsed
    import pekko.stream.RestartSettings
    import pekko.stream.scaladsl.RestartSourceWithContext
    import pekko.stream.scaladsl.Sink
    import pekko.stream.scaladsl.Source
    import pekko.stream.scaladsl.SourceWithContext

    case class Offset(value: Long)

    val nextOffset = new AtomicLong(1)

    // each attempt reads the next two records, with their offsets as context, and then completes
    def readBatch(): SourceWithContext[String, Offset, NotUsed] = {
      val first = nextOffset.getAndAdd(2)
      SourceWithContext.fromTuples(
        Source(List(s"record-$first" -> Offset(first), s"record-${first + 1}" -> Offset(first + 1))))
    }

    val settings = RestartSettings(minBackoff = 100.millis, maxBackoff = 1.second, randomFactor = 0.1)

    // the factory is called for the first attempt and again each time the wrapped source completes or fails
    val records: SourceWithContext[String, Offset, NotUsed] =
      RestartSourceWithContext.withBackoff(settings)(() => readBatch())

    val result = records.take(5).runWith(Sink.seq)
    // #restartSourceWithContextWithBackoff

    result.futureValue shouldBe Seq(
      "record-1" -> Offset(1),
      "record-2" -> Offset(2),
      "record-3" -> Offset(3),
      "record-4" -> Offset(4),
      "record-5" -> Offset(5))
  }

  "use RestartSourceWithContext.onFailuresWithBackoff" in {
    // #restartSourceWithContextOnFailuresWithBackoff
    import java.util.concurrent.atomic.AtomicInteger

    import scala.concurrent.duration._

    import org.apache.pekko
    import pekko.NotUsed
    import pekko.stream.RestartSettings
    import pekko.stream.scaladsl.RestartSourceWithContext
    import pekko.stream.scaladsl.Sink
    import pekko.stream.scaladsl.Source
    import pekko.stream.scaladsl.SourceWithContext

    case class Offset(value: Long)

    val attempts = new AtomicInteger()

    // each attempt reads the records "a", "b" and "c" with their offsets as context,
    // the first attempt loses its connection when it reads "c"
    def readRecords(): SourceWithContext[String, Offset, NotUsed] = {
      val attempt = attempts.incrementAndGet()
      SourceWithContext
        .fromTuples(Source(List("a" -> Offset(1), "b" -> Offset(2), "c" -> Offset(3))))
        .map { elem =>
          if (attempt == 1 && elem == "c") throw new RuntimeException("Connection lost")
          else elem
        }
    }

    val settings = RestartSettings(minBackoff = 100.millis, maxBackoff = 1.second, randomFactor = 0.1)

    // the factory is called for the first attempt and again each time the wrapped source fails
    val records: SourceWithContext[String, Offset, NotUsed] =
      RestartSourceWithContext.onFailuresWithBackoff(settings)(() => readRecords())

    // regular operators apply to the record without seeing its offset
    val result = records.map(_.toUpperCase).runWith(Sink.seq)
    // #restartSourceWithContextOnFailuresWithBackoff

    // the second attempt reads from the start again, and the stream completes when it completes
    result.futureValue shouldBe Seq(
      "A" -> Offset(1),
      "B" -> Offset(2),
      "A" -> Offset(1),
      "B" -> Offset(2),
      "C" -> Offset(3))
  }
}
