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

package org.apache.pekko.persistence.testkit.query

import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.scaladsl.adapter._
import pekko.persistence.AtomicWrite
import pekko.persistence.FilteredPayload
import pekko.persistence.JournalProtocol
import pekko.persistence.Persistence
import pekko.persistence.PersistentRepr
import pekko.persistence.journal.Tagged
import pekko.persistence.query.NoOffset
import pekko.persistence.query.PersistenceQuery
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.testkit.query.scaladsl.PersistenceTestKitReadJournal
import pekko.persistence.typed.PersistenceId
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source
import pekko.stream.testkit.scaladsl.TestSink

import org.scalatest.wordspec.AnyWordSpecLike

object FilteredPayloadQuerySpec {
  val Tag = "tag"

  /**
   * An ordinary event whose `equals` claims equality with anything and counts its calls, so a test can tell
   * whether the journal used it to detect the `FilteredPayload` marker.
   */
  final class EqualsSpy {
    val equalsCalls = new AtomicInteger
    override def equals(other: Any): Boolean = {
      equalsCalls.incrementAndGet()
      true
    }
    override def hashCode: Int = 0
    override def toString: String = "EqualsSpy"
  }
}

class FilteredPayloadQuerySpec
    extends ScalaTestWithActorTestKit(EventsByPersistenceIdSpec.config)
    with LogCapturing
    with AnyWordSpecLike {
  import FilteredPayloadQuerySpec._

  implicit val classic: pekko.actor.ActorSystem = system.classicSystem

  private val queries =
    PersistenceQuery(system).readJournalFor[PersistenceTestKitReadJournal](PersistenceTestKitReadJournal.Identifier)

  private val persistence = Persistence(system)
  private val maxSlice = persistence.numberOfSlices - 1

  /**
   * Writes, through the journal, `evt-1`, a `FilteredPayload` placeholder and an [[EqualsSpy]] event, each with
   * its own metadata value. Returns the spy.
   */
  private def setup(persistenceId: String, tagged: Boolean): EqualsSpy = {
    val spy = new EqualsSpy
    val events = Seq[Any]("evt-1", FilteredPayload, spy)
    val reprs = events.zipWithIndex.map { case (evt, i) =>
      val seqNr = i + 1L
      val payload = if (tagged) Tagged(evt, Set(Tag)) else evt
      PersistentRepr(payload, seqNr, persistenceId, writerUuid = "writer").withMetadata(s"meta-$seqNr")
    }
    val probe = createTestProbe[Any]()
    persistence.journalFor("") ! JournalProtocol.WriteMessages(
      reprs.map(r => AtomicWrite(r)),
      probe.ref.toClassic,
      actorInstanceId = 1)
    probe.expectMessage(JournalProtocol.WriteMessagesSuccessful)
    probe.receiveMessages(reprs.size).foreach(_ shouldBe a[JournalProtocol.WriteMessageSuccess])
    spy.equalsCalls.set(0)
    spy
  }

  private def verify(
      envelopes: Seq[EventEnvelope[Any]],
      persistenceId: String,
      tagged: Boolean,
      spy: EqualsSpy): Unit = {
    val expectedTags = if (tagged) Set(Tag) else Set.empty[String]
    envelopes.map(_.sequenceNr) should ===(Seq(1L, 2L, 3L))
    envelopes.foreach { env =>
      env.persistenceId should ===(persistenceId)
      env.offset shouldBe a[TimestampOffset]
      env.entityType should ===(PersistenceId.extractEntityType(persistenceId))
      env.slice should ===(persistence.sliceForPersistenceId(persistenceId))
      env.tags should ===(expectedTags)
    }
    envelopes.map(_.eventMetadata) should ===(Seq(Some("meta-1"), Some("meta-2"), Some("meta-3")))
    envelopes.map(_.filtered) should ===(Seq(false, true, false))
    envelopes(0).eventOption should ===(Some("evt-1"))
    envelopes(1).eventOption should ===(None)
    // compare by reference, so that the assertion does not call the spy's equals itself
    (envelopes(2).eventOption.get.asInstanceOf[AnyRef] should be).theSameInstanceAs(spy)
    spy.equalsCalls.get should ===(0)
  }

  private def liveResult(source: Source[EventEnvelope[Any], ?]): Seq[EventEnvelope[Any]] = {
    val probe = source.runWith(TestSink[EventEnvelope[Any]]())
    val result = probe.request(3).expectNextN(3)
    probe.cancel()
    result
  }

  Seq(false, true).foreach { tagged =>
    val suffix = if (tagged) "tagged" else "plain"
    val description = if (tagged) "a Tagged FilteredPayload" else "a FilteredPayload"

    s"Persistent test kit typed queries with $description" must {
      "flag it as filtered in currentEventsByPersistenceIdTyped" in {
        val pid = s"FilteredCurrentPid-$suffix|a"
        val spy = setup(pid, tagged)
        val result =
          queries.currentEventsByPersistenceIdTyped[Any](pid, 0L, Long.MaxValue).runWith(Sink.seq).futureValue
        verify(result, pid, tagged, spy)
      }

      "flag it as filtered in eventsByPersistenceIdTyped" in {
        val pid = s"FilteredLivePid-$suffix|a"
        val spy = setup(pid, tagged)
        verify(liveResult(queries.eventsByPersistenceIdTyped[Any](pid, 0L, Long.MaxValue)), pid, tagged, spy)
      }

      "flag it as filtered in currentEventsBySlices" in {
        val entityType = s"FilteredCurrentSlices-$suffix"
        val pid = s"$entityType|a"
        val spy = setup(pid, tagged)
        val result =
          queries.currentEventsBySlices[Any](entityType, 0, maxSlice, NoOffset).runWith(Sink.seq).futureValue
        verify(result, pid, tagged, spy)
      }

      "flag it as filtered in eventsBySlices" in {
        val entityType = s"FilteredLiveSlices-$suffix"
        val pid = s"$entityType|a"
        val spy = setup(pid, tagged)
        verify(liveResult(queries.eventsBySlices[Any](entityType, 0, maxSlice, NoOffset)), pid, tagged, spy)
      }
    }
  }
}
