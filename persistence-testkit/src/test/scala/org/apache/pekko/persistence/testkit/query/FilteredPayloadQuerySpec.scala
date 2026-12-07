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

import org.apache.pekko
import pekko.Done
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorRef
import pekko.actor.typed.Behavior
import pekko.persistence.FilteredPayload
import pekko.persistence.Persistence
import pekko.persistence.query.NoOffset
import pekko.persistence.query.PersistenceQuery
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.testkit.query.scaladsl.PersistenceTestKitReadJournal
import pekko.persistence.typed.PersistenceId
import pekko.persistence.typed.scaladsl.Effect
import pekko.persistence.typed.scaladsl.EventSourcedBehavior
import pekko.stream.scaladsl.Sink
import pekko.stream.testkit.scaladsl.TestSink

import org.scalatest.wordspec.AnyWordSpecLike

object FilteredPayloadQuerySpec {
  final case class Command(evt: Any, ack: ActorRef[Done])
  final case class State()

  val Tag = "tag"

  def testBehavior(persistenceId: String, tagged: Boolean): Behavior[Command] =
    EventSourcedBehavior[Command, Any, State](
      PersistenceId.ofUniqueId(persistenceId),
      State(),
      (_, command) =>
        Effect.persist(command.evt).thenRun { _ =>
          command.ack ! Done
        },
      (state, _) => state).withTagger(_ => if (tagged) Set(Tag) else Set.empty)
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

  /** Persists `evt-1`, a `FilteredPayload` placeholder and `evt-3`. */
  private def setup(persistenceId: String, tagged: Boolean): Unit = {
    val probe = createTestProbe[Done]()
    val ref = spawn(testBehavior(persistenceId, tagged))
    ref ! Command("evt-1", probe.ref)
    ref ! Command(FilteredPayload, probe.ref)
    ref ! Command("evt-3", probe.ref)
    probe.receiveMessages(3)
  }

  private def verify(envelopes: Seq[EventEnvelope[String]], persistenceId: String, tagged: Boolean): Unit = {
    val expectedTags = if (tagged) Set(Tag) else Set.empty[String]
    envelopes.map(_.sequenceNr) should ===(Seq(1L, 2L, 3L))
    envelopes.foreach { env =>
      env.persistenceId should ===(persistenceId)
      env.offset shouldBe a[TimestampOffset]
      env.entityType should ===(PersistenceId.extractEntityType(persistenceId))
      env.slice should ===(persistence.sliceForPersistenceId(persistenceId))
      env.tags should ===(expectedTags)
    }
    envelopes.map(_.filtered) should ===(Seq(false, true, false))
    envelopes.map(_.eventOption) should ===(Seq(Some("evt-1"), None, Some("evt-3")))
  }

  private def liveResult(
      source: pekko.stream.scaladsl.Source[EventEnvelope[String], ?]): Seq[EventEnvelope[String]] = {
    val probe = source.runWith(TestSink[EventEnvelope[String]]())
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
        setup(pid, tagged)
        val result =
          queries.currentEventsByPersistenceIdTyped[String](pid, 0L, Long.MaxValue).runWith(Sink.seq).futureValue
        verify(result, pid, tagged)
      }

      "flag it as filtered in eventsByPersistenceIdTyped" in {
        val pid = s"FilteredLivePid-$suffix|a"
        setup(pid, tagged)
        verify(liveResult(queries.eventsByPersistenceIdTyped[String](pid, 0L, Long.MaxValue)), pid, tagged)
      }

      "flag it as filtered in currentEventsBySlices" in {
        val entityType = s"FilteredCurrentSlices-$suffix"
        val pid = s"$entityType|a"
        setup(pid, tagged)
        val result =
          queries.currentEventsBySlices[String](entityType, 0, maxSlice, NoOffset).runWith(Sink.seq).futureValue
        verify(result, pid, tagged)
      }

      "flag it as filtered in eventsBySlices" in {
        val entityType = s"FilteredLiveSlices-$suffix"
        val pid = s"$entityType|a"
        setup(pid, tagged)
        verify(liveResult(queries.eventsBySlices[String](entityType, 0, maxSlice, NoOffset)), pid, tagged)
      }
    }
  }
}
