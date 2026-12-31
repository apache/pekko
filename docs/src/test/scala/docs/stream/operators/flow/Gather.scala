/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package docs.stream.operators.flow

import org.apache.pekko.stream.scaladsl.{ GatherCollector, Gatherer, Sink, Source }
import org.apache.pekko.testkit.PekkoSpec

class Gather extends PekkoSpec {
  "Source.gather" must {
    "number every stop from zero on each trip" in {
      // #zipWithIndex
      val trip = Source(List("Pier", "Market", "Pier")).gather { () =>
        val positions = Iterator.iterate(0L)(_ + 1L)
        Gatherer.oneToOne((stop: String) => stop -> positions.next())
      }

      val itinerary = trip.runWith(Sink.seq)
      // (Pier, 0), (Market, 1), (Pier, 2)
      // #zipWithIndex

      val expected = Seq(("Pier", 0L), ("Market", 1L), ("Pier", 2L))
      itinerary.futureValue shouldBe expected
      trip.runWith(Sink.seq).futureValue shouldBe expected
    }

    "dispatch consecutive parcels for the same zone together, including the final batch" in {
      // #bufferUntilChanged
      val parcels = Source(List("west", "west", "east", "west"))
      val shipments = parcels.gather { () =>
        new Gatherer[String, Vector[String]] {
          private var batch = Vector.empty[String]

          override def apply(zone: String, out: GatherCollector[Vector[String]]): Unit = {
            if (batch.headOption.exists(_ != zone)) {
              out.push(batch)
              batch = Vector.empty
            }
            batch :+= zone
          }

          override def onComplete(out: GatherCollector[Vector[String]]): Unit =
            if (batch.nonEmpty) out.push(batch)
        }
      }

      val batches = shipments.runWith(Sink.seq)
      // [west, west], [east], [west]
      // #bufferUntilChanged

      batches.futureValue shouldBe Seq(Vector("west", "west"), Vector("east"), Vector("west"))
    }

    "report transitions, including a return to a previous machine state" in {
      // #distinctUntilChanged
      val readings = Source(List("idle", "idle", "running", "running", "idle"))
      val transitions = readings.gather { () =>
        var previous = Option.empty[String]
        (state: String, out: GatherCollector[String]) =>
          if (!previous.contains(state)) {
            out.push(state)
            previous = Some(state)
          }
      }

      val changes = transitions.runWith(Sink.seq)
      // idle, running, idle
      // #distinctUntilChanged

      changes.futureValue shouldBe Seq("idle", "running", "idle")
    }
  }
}
