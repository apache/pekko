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
    import org.apache.pekko
    import pekko.NotUsed
    import pekko.stream.scaladsl.Flow
    import pekko.stream.scaladsl.FlowWithContext
    // a regular flow with pairs as elements
    val flow: Flow[(String, Int), (String, Int), NotUsed] = // ???
      // #asFlowWithContext
      Flow[(String, Int)]
    // #asFlowWithContext

    // Declare the "flow with context"
    // ingoing: String and Integer
    // outgoing: String and Integer
    val flowWithContext: FlowWithContext[String, Int, String, Int, NotUsed] =
      // convert the flow of pairs into a "flow with context"
      flow
        .asFlowWithContext[String, Int, Int](
          // at the end of this flow: put the elements and the context back into a tuple
          collapseContext = Tuple2.apply)(
          // pick the second element of the incoming pair as context
          extractContext = _._2)
        .map(_._1) // keep the first pair element as stream element

    val mapped = flowWithContext
      // regular operators apply to the element without seeing the context
      .map(_.reverse)

    // running the flow with some sample data and asserting the outcome
    import pekko.stream.scaladsl.Source
    import pekko.stream.scaladsl.Sink

    val values: Seq[(String, Int)] = Seq("eins" -> 1, "zwei" -> 2, "drei" -> 3)
    val source = Source(values).asSourceWithContext(_._2).map(_._1)

    val result = source.via(mapped).runWith(Sink.seq)
    result.futureValue should contain theSameElementsInOrderAs Seq("snie" -> 1, "iewz" -> 2, "ierd" -> 3)
    // #asFlowWithContext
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
}
