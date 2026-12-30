/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2021-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.testkit.state.scaladsl

import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.ExtendedActorSystem
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.query.{ DeletedDurableState, DurableStateChange, NoOffset, Sequence, UpdatedDurableState }
import pekko.persistence.testkit.PersistenceTestKitDurableStateStorePlugin
import pekko.stream.scaladsl.Sink
import pekko.stream.testkit.scaladsl.TestSink

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.ConfigFactory

object PersistenceTestKitDurableStateStoreSpec {
  val config =
    PersistenceTestKitDurableStateStorePlugin.config.withFallback(ConfigFactory.parseString("""
    pekko.loglevel = DEBUG
      """))
  case class Record(id: Int, name: String)
}

class PersistenceTestKitDurableStateStoreSpec
    extends ScalaTestWithActorTestKit(PersistenceTestKitDurableStateStoreSpec.config)
    with LogCapturing
    with AnyWordSpecLike {

  import PersistenceTestKitDurableStateStoreSpec._

  implicit val classic: pekko.actor.ActorSystem = system.classicSystem

  "Persistent test kit state store" must {
    "find individual objects" in {
      val stateStore = new PersistenceTestKitDurableStateStore[Record](classic.asInstanceOf[ExtendedActorSystem])
      val record = Record(1, "name-1")
      val tag = "tag-1"
      val persistenceId = "record-1"
      stateStore.upsertObject(persistenceId, 1L, record, tag).futureValue
      val updated = stateStore.getObject(persistenceId).futureValue
      updated.value should be(Some(record))
      updated.revision should be(1L)
    }

    "find tagged state changes ordered by upsert" in {
      val stateStore = new PersistenceTestKitDurableStateStore[Record](classic.asInstanceOf[ExtendedActorSystem])
      val record = Record(1, "name-1")
      val recordChange = Record(1, "my-name-1")
      val tag = "tag-1"
      stateStore.upsertObject("record-1", 1L, record, tag)
      val testSink = stateStore
        .changes(tag, NoOffset)
        .collect { case u: UpdatedDurableState[Record] => u }
        .runWith(TestSink[UpdatedDurableState[Record]]())

      val firstStateChange = testSink.request(1).expectNext()
      firstStateChange.value should be(record)
      firstStateChange.revision should be(1L)

      stateStore.upsertObject("record-1", 2L, recordChange, tag)
      val secondStateChange = testSink.request(1).expectNext()
      secondStateChange.value should be(recordChange)
      secondStateChange.revision should be(2L)
      secondStateChange.offset
        .asInstanceOf[Sequence]
        .value should be >= (firstStateChange.offset.asInstanceOf[Sequence].value)
    }

    "find tagged state changes for deleted object" in {
      val stateStore = new PersistenceTestKitDurableStateStore[Record](classic.asInstanceOf[ExtendedActorSystem])
      val record = Record(1, "name-1")
      val tag = "tag-1"
      val persistenceId = "record-1"
      val testSink = stateStore.changes(tag, NoOffset).runWith(TestSink[DurableStateChange[Record]]())

      stateStore.upsertObject(persistenceId, 1L, record, tag)
      val updatedDurableState = testSink.request(1).expectNext().asInstanceOf[UpdatedDurableState[Record]]
      updatedDurableState.persistenceId should be(persistenceId)
      updatedDurableState.value should be(record)
      updatedDurableState.revision should be(1L)

      stateStore.deleteObject(persistenceId, 2L)
      val deletedDurableState = testSink.request(1).expectNext().asInstanceOf[DeletedDurableState[Record]]
      deletedDurableState.persistenceId should be(persistenceId)
      deletedDurableState.revision should be(2L)
      deletedDurableState.timestamp should be >= updatedDurableState.timestamp
    }

    "find tagged current state changes ordered by upsert" in {
      val stateStore = new PersistenceTestKitDurableStateStore[Record](classic.asInstanceOf[ExtendedActorSystem])
      val record = Record(1, "name-1")
      val tag = "tag-1"

      stateStore.upsertObject("record-1", 1L, record, tag)

      val testSinkCurrentChanges =
        stateStore
          .currentChanges(tag, NoOffset)
          .collect { case u: UpdatedDurableState[Record] => u }
          .runWith(TestSink[UpdatedDurableState[Record]]())

      stateStore.upsertObject("record-1", 2L, record.copy(name = "my-name-1-2"), tag)
      stateStore.upsertObject("record-1", 3L, record.copy(name = "my-name-1-3"), tag)

      val currentStateChange = testSinkCurrentChanges.request(1).expectNext()

      currentStateChange.value should be(record)
      currentStateChange.revision should be(1L)
      testSinkCurrentChanges.request(1).expectComplete()

      val pastLastChange =
        stateStore
          .currentChanges(tag, Sequence(100L))
          .collect { case u: UpdatedDurableState[Record] => u }
          .runWith(TestSink[UpdatedDurableState[Record]]())
      pastLastChange.request(1).expectComplete()
    }

    "complete a current tag query even when the last write has another tag" in {
      val stateStore = new PersistenceTestKitDurableStateStore[Record](classic.asInstanceOf[ExtendedActorSystem])
      val record = Record(1, "name-1")
      stateStore.upsertObject("Test|a", 1L, record, "blue").futureValue
      stateStore.upsertObject("Test|b", 1L, record, "blue").futureValue
      stateStore.deleteObject("Test|a", 2L).futureValue
      stateStore.upsertObject("Test|c", 1L, record, "green").futureValue

      val probe = stateStore.currentChanges("blue", NoOffset).runWith(TestSink[DurableStateChange[Record]]())
      val update = probe.request(3).expectNext().asInstanceOf[UpdatedDurableState[Record]]
      update.persistenceId shouldBe "Test|b"
      val deletion = probe.expectNext().asInstanceOf[DeletedDurableState[Record]]
      deletion.persistenceId shouldBe "Test|a"
      deletion.revision shouldBe 2L
      probe.expectComplete()

      stateStore.currentChanges("blue", deletion.offset).runWith(Sink.seq).futureValue shouldBe empty
    }

    "take a fresh snapshot for each materialization of a current query" in {
      val stateStore = new PersistenceTestKitDurableStateStore[Record](classic.asInstanceOf[ExtendedActorSystem])
      val query = stateStore.currentChanges("blue", NoOffset)
      query.runWith(Sink.seq).futureValue shouldBe empty

      val record = Record(1, "name-1")
      stateStore.upsertObject("Test|a", 1L, record, "blue").futureValue
      val first = query.runWith(TestSink[DurableStateChange[Record]]())
      stateStore.upsertObject("Test|a", 2L, record, "blue").futureValue

      first.request(2).expectNext().offset shouldBe Sequence(1L)
      first.expectComplete()
      query.runWith(Sink.seq).futureValue.map(_.offset) shouldBe Seq(Sequence(2L))
    }

    "return current changes when there are no further changes" in {
      val stateStore = new PersistenceTestKitDurableStateStore[Record](classic.asInstanceOf[ExtendedActorSystem])
      val record = Record(1, "name-1")
      val tag = "tag-1"

      stateStore.upsertObject("record-1", 1L, record, tag)

      val testSinkCurrentChanges =
        stateStore
          .currentChanges(tag, NoOffset)
          .collect { case u: UpdatedDurableState[Record] => u }
          .runWith(TestSink[UpdatedDurableState[Record]]())

      val currentStateChange = testSinkCurrentChanges.request(1).expectNext()

      currentStateChange.value should be(record)
      currentStateChange.revision should be(1L)
      testSinkCurrentChanges.request(1).expectComplete()
    }

    "find state changes by slice ordered by upsert" in {
      val stateStore = new PersistenceTestKitDurableStateStore[Record](classic.asInstanceOf[ExtendedActorSystem])
      val record = Record(1, "name-1")
      val recordChange = Record(1, "my-name-1")
      stateStore.upsertObject("Test|record-1", 1L, record, "")
      val maxSlice = stateStore.sliceRanges(1).head.max
      val testSink = stateStore
        .changesBySlices("Test", 0, maxSlice, NoOffset)
        .collect { case u: UpdatedDurableState[Record] => u }
        .runWith(TestSink[UpdatedDurableState[Record]]())

      val firstStateChange = testSink.request(1).expectNext()
      firstStateChange.value should be(record)
      firstStateChange.revision should be(1L)

      stateStore.upsertObject("Test|record-1", 2L, recordChange, "")
      val secondStateChange = testSink.request(1).expectNext()
      secondStateChange.value should be(recordChange)
      secondStateChange.revision should be(2L)
      secondStateChange.offset
        .asInstanceOf[Sequence]
        .value should be >= (firstStateChange.offset.asInstanceOf[Sequence].value)
    }

    "find current state changes by slice ordered by upsert" in {
      val stateStore = new PersistenceTestKitDurableStateStore[Record](classic.asInstanceOf[ExtendedActorSystem])
      val record = Record(1, "name-1")

      stateStore.upsertObject("Test|record-1", 1L, record, "")

      val maxSlice = stateStore.sliceRanges(1).head.max
      val testSinkCurrentChanges =
        stateStore
          .currentChangesBySlices("Test", 0, maxSlice, NoOffset)
          .collect { case u: UpdatedDurableState[Record] => u }
          .runWith(TestSink[UpdatedDurableState[Record]]())

      stateStore.upsertObject("record-1", 2L, record.copy(name = "my-name-1-2"), "")
      stateStore.upsertObject("record-1", 3L, record.copy(name = "my-name-1-3"), "")

      val currentStateChange = testSinkCurrentChanges.request(1).expectNext()

      currentStateChange.value should be(record)
      currentStateChange.revision should be(1L)
      testSinkCurrentChanges.request(1).expectComplete()

      val pastLastChange =
        stateStore
          .currentChangesBySlices("Test", 0, maxSlice, Sequence(100L))
          .collect { case u: UpdatedDurableState[Record] => u }
          .runWith(TestSink[UpdatedDurableState[Record]]())
      pastLastChange.request(1).expectComplete()
    }

    "complete a current slice query even when the last write has another entity type" in {
      val stateStore = new PersistenceTestKitDurableStateStore[Record](classic.asInstanceOf[ExtendedActorSystem])
      val record = Record(1, "name-1")
      stateStore.upsertObject("Test|a", 1L, record, "blue").futureValue
      stateStore.upsertObject("Other|b", 1L, record, "blue").futureValue

      val maxSlice = stateStore.sliceRanges(1).head.max
      val probe = stateStore
        .currentChangesBySlices("Test", 0, maxSlice, NoOffset)
        .runWith(TestSink[DurableStateChange[Record]]())
      val change = probe.request(2).expectNext()
      change.persistenceId shouldBe "Test|a"
      probe.expectComplete()

      stateStore.currentChangesBySlices("Test", 0, maxSlice, change.offset).runWith(Sink.seq).futureValue shouldBe empty
      stateStore.currentChangesBySlices("Missing", 0, maxSlice, NoOffset).runWith(Sink.seq).futureValue shouldBe empty
    }

    "return current changes by slice when there are no further changes" in {
      val stateStore = new PersistenceTestKitDurableStateStore[Record](classic.asInstanceOf[ExtendedActorSystem])
      val record = Record(1, "name-1")
      val tag = "tag-1"

      stateStore.upsertObject("Test|record-1", 1L, record, tag)

      val maxSlice = stateStore.sliceRanges(1).head.max
      val testSinkCurrentChanges =
        stateStore
          .currentChangesBySlices("Test", 0, maxSlice, NoOffset)
          .collect { case u: UpdatedDurableState[Record] => u }
          .runWith(TestSink[UpdatedDurableState[Record]]())

      val currentStateChange = testSinkCurrentChanges.request(1).expectNext()

      currentStateChange.value should be(record)
      currentStateChange.revision should be(1L)
      testSinkCurrentChanges.request(1).expectComplete()
    }

    "return all current persistence ids" in {
      val stateStore = new PersistenceTestKitDurableStateStore[Record](classic.asInstanceOf[ExtendedActorSystem])

      val record = Record(1, "name-1")
      val tag = "tag-1"
      val ids = (1 to 20).map(i => s"id-$i")
      for (id <- ids) {
        stateStore.upsertObject(id, 1, record, tag)
      }

      val resultIds = stateStore.currentPersistenceIds(None, Long.MaxValue).runWith(Sink.seq).futureValue
      resultIds should have size 20
      resultIds should contain allElementsOf ids
    }

    "return paged current persistence ids" in {
      val stateStore = new PersistenceTestKitDurableStateStore[Record](classic.asInstanceOf[ExtendedActorSystem])

      val record = Record(1, "name-1")
      val tag = "tag-1"
      val ids = (1 to 20).map(i => s"id-$i")
      for (id <- ids) {
        stateStore.upsertObject(id, 1, record, tag)
      }

      val page1 = stateStore.currentPersistenceIds(None, 9).runWith(Sink.seq).futureValue
      page1 should have size 9
      val page2 = stateStore.currentPersistenceIds(page1.lastOption, 9).runWith(Sink.seq).futureValue
      page2 should have size 9
      val page3 = stateStore.currentPersistenceIds(page2.lastOption, 9).runWith(Sink.seq).futureValue
      page3 should have size 2

      (page1 ++ page2 ++ page3) should contain allElementsOf ids
    }

    "not drop records in changes under backpressure bursts larger than 512" in {
      val stateStore = new PersistenceTestKitDurableStateStore[Record](classic.asInstanceOf[ExtendedActorSystem])
      val tag = "burst-tag"
      val otherTag = "other-tag"
      val burstSize = 600

      val liveSink = stateStore.changes(tag, NoOffset).runWith(TestSink[DurableStateChange[Record]]())
      val nonMatchingSink = stateStore.changes(otherTag, NoOffset).runWith(TestSink[DurableStateChange[Record]]())
      nonMatchingSink.request(1)

      for (i <- 1 to burstSize) {
        stateStore.upsertObject(s"pid-$i", 1L, Record(i, s"name-$i"), tag).futureValue
      }

      liveSink.request(burstSize.toLong)
      val received = (1 to burstSize).map(_ => liveSink.expectNext())
      received.map(_.persistenceId) shouldBe (1 to burstSize).map(i => s"pid-$i")
      liveSink.cancel()

      stateStore.upsertObject("other-pid", 1L, Record(0, "other"), otherTag).futureValue
      nonMatchingSink.expectNext().persistenceId shouldBe "other-pid"
      nonMatchingSink.cancel()
    }

    "not drop records in changesBySlices under backpressure bursts larger than 512" in {
      val stateStore = new PersistenceTestKitDurableStateStore[Record](classic.asInstanceOf[ExtendedActorSystem])
      val maxSlice = stateStore.sliceRanges(1).head.max
      val burstSize = 600

      val liveSink = stateStore
        .changesBySlices("Burst", 0, maxSlice, NoOffset)
        .runWith(TestSink[DurableStateChange[Record]]())
      val nonMatchingSink = stateStore
        .changesBySlices("Other", 0, maxSlice, NoOffset)
        .runWith(TestSink[DurableStateChange[Record]]())
      nonMatchingSink.request(1)

      for (i <- 1 to burstSize) {
        stateStore.upsertObject(s"Burst|pid-$i", 1L, Record(i, s"name-$i"), "").futureValue
      }

      liveSink.request(burstSize.toLong)
      val received = (1 to burstSize).map(_ => liveSink.expectNext())
      received.map(_.persistenceId) shouldBe (1 to burstSize).map(i => s"Burst|pid-$i")
      liveSink.cancel()

      stateStore.upsertObject("Other|after", 1L, Record(0, "other"), "").futureValue
      nonMatchingSink.expectNext().persistenceId shouldBe "Other|after"
      nonMatchingSink.cancel()
    }

    "take a fresh view on each materialization of changes and isolate clears" in {
      val stateStore = new PersistenceTestKitDurableStateStore[Record](classic.asInstanceOf[ExtendedActorSystem])
      val maxSlice = stateStore.sliceRanges(1).head.max
      val changesSource = stateStore.changes("blue", NoOffset)
      val changesBySlicesSource = stateStore.changesBySlices("Test", 0, maxSlice, NoOffset)
      val eventsBySlicesSource = stateStore.eventsBySlices[String]("Test", 0, maxSlice, NoOffset)

      stateStore.upsertObject("Test|p1", 1L, Record(1, "v1"), "blue", "evt-1").futureValue
      stateStore.upsertObject("Test|p2", 1L, Record(2, "v2"), "blue", "evt-2").futureValue

      val probe1 = changesSource.runWith(TestSink[DurableStateChange[Record]]())
      probe1.request(2)
      probe1.expectNext().persistenceId shouldBe "Test|p1"
      probe1.expectNext().persistenceId shouldBe "Test|p2"
      probe1.cancel()

      stateStore.clearByPersistenceId("Test|p1")
      val probe2 = changesBySlicesSource.runWith(TestSink[DurableStateChange[Record]]())
      probe2.request(1).expectNext().persistenceId shouldBe "Test|p2"
      probe2.cancel()

      val evtProbe1 = eventsBySlicesSource.runWith(TestSink[EventEnvelope[String]]())
      evtProbe1.request(1).expectNext().event shouldBe "evt-2"
      evtProbe1.cancel()

      stateStore.clearAll()
      stateStore.upsertObject("Test|p3", 1L, Record(3, "v3"), "blue", "evt-3").futureValue

      val probe3 = changesSource.runWith(TestSink[DurableStateChange[Record]]())
      probe3.request(1).expectNext().persistenceId shouldBe "Test|p3"
      probe3.cancel()

      val evtProbe2 = eventsBySlicesSource.runWith(TestSink[EventEnvelope[String]]())
      evtProbe2.request(1).expectNext().event shouldBe "evt-3"
      evtProbe2.cancel()
    }

    "handle Long.MaxValue offset without overflow" in {
      val stateStore = new PersistenceTestKitDurableStateStore[Record](classic.asInstanceOf[ExtendedActorSystem])
      val maxSlice = stateStore.sliceRanges(1).head.max
      stateStore.upsertObject("Test|p1", 1L, Record(1, "v1"), "tag-1", "evt-1").futureValue

      val maxOffset = Sequence(Long.MaxValue)
      stateStore.currentChanges("tag-1", maxOffset).runWith(Sink.seq).futureValue shouldBe empty
      stateStore.currentChangesBySlices("Test", 0, maxSlice, maxOffset).runWith(Sink.seq).futureValue shouldBe empty
      stateStore
        .currentEventsBySlices[String]("Test", 0, maxSlice, maxOffset)
        .runWith(Sink.seq)
        .futureValue shouldBe empty

      val liveChanges = stateStore.changes("tag-1", maxOffset).runWith(TestSink[DurableStateChange[Record]]())
      liveChanges.request(1).expectNoMessage(100.millis)
      liveChanges.cancel()

      val liveChangesBySlices = stateStore
        .changesBySlices("Test", 0, maxSlice, maxOffset)
        .runWith(TestSink[DurableStateChange[Record]]())
      liveChangesBySlices.request(1).expectNoMessage(100.millis)
      liveChangesBySlices.cancel()

      val liveEvents = stateStore
        .eventsBySlices[String]("Test", 0, maxSlice, maxOffset)
        .runWith(TestSink[EventEnvelope[String]]())
      liveEvents.request(1).expectNoMessage(100.millis)
      liveEvents.cancel()
    }
  }
}
