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

package org.apache.pekko.persistence.journal

import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.ActorRef
import pekko.persistence.JournalProtocol._
import pekko.persistence.{ AtomicWrite, Persistence, PersistentRepr }
import pekko.testkit.{ PekkoSpec, TestProbe }

import com.typesafe.config.ConfigFactory

object SteppingInmemJournalSpec {
  val JournalId = "stepping-inmem-journal-spec"

  val config =
    SteppingInmemJournal
      .config(JournalId)
      .withFallback(ConfigFactory.parseString("""
        pekko.persistence.journal.stepping-inmem {
          replay-filter.mode = off
        }
      """))
}

class SteppingInmemJournalSpec extends PekkoSpec(SteppingInmemJournalSpec.config) {

  private def awaitTokenConsumed(journal: ActorRef, tokenProbe: TestProbe): Unit = {
    journal.tell(SteppingInmemJournal.Token, tokenProbe.ref)
    tokenProbe.expectMsg(3.seconds, SteppingInmemJournal.TokenConsumed)
  }

  "SteppingInmemJournal" should {
    "serialize off-thread unbatched asyncReplayMessages with concurrent Token messages" in {
      val journal = Persistence(system).journalFor("")
      val writer = TestProbe()
      val tokenProbe = TestProbe()
      val persistenceId = "unbatched-replay-token-race"

      journal.tell(
        WriteMessages(
          Seq(AtomicWrite(PersistentRepr(payload = "a", sequenceNr = 1L, persistenceId = persistenceId))),
          writer.ref,
          actorInstanceId = 1),
        writer.ref)
      awaitTokenConsumed(journal, tokenProbe)
      writer.expectMsg(WriteMessagesSuccessful)
      writer.expectMsgType[WriteMessageSuccess]

      val receiver = TestProbe()
      // Unbatched ReplayMessages invokes asyncReplayMessages inside Future.flatMap on context.dispatcher.
      // Repeated back-to-back step transitions exercise the race between Token handling on the actor
      // thread and off-thread asyncReplayMessages enqueuing.
      (1 to 200).foreach { _ =>
        journal.tell(
          ReplayMessages(1L, Long.MaxValue, Long.MaxValue, persistenceId, receiver.ref),
          receiver.ref)
        awaitTokenConsumed(journal, tokenProbe) // read highest sequence number
        awaitTokenConsumed(journal, tokenProbe) // replay messages
        receiver.expectMsgType[ReplayedMessage].persistent.payload shouldBe "a"
        receiver.expectMsg(RecoverySuccess(1L))
      }
    }

    "consume pre-queued tokens in FIFO order and handle off-thread unbatched replay" in {
      val journal = Persistence(system).journalFor("")
      val writer = TestProbe()
      val persistenceId = "prequeued-tokens-unbatched-replay"

      val token1 = TestProbe()
      val token2 = TestProbe()
      journal.tell(SteppingInmemJournal.Token, token1.ref)
      journal.tell(SteppingInmemJournal.Token, token2.ref)

      // A single operation must wake token1 first and leave token2 waiting.
      journal.tell(
        WriteMessages(
          Seq(AtomicWrite(PersistentRepr(payload = "b", sequenceNr = 1L, persistenceId = persistenceId))),
          writer.ref,
          actorInstanceId = 2),
        writer.ref)
      token1.expectMsg(3.seconds, SteppingInmemJournal.TokenConsumed)
      token2.expectNoMessage(100.millis)
      writer.expectMsg(WriteMessagesSuccessful)
      writer.expectMsgType[WriteMessageSuccess]

      // An empty-stream replay consumes only the highest-sequence-number read and wakes token2.
      val emptyReceiver = TestProbe()
      journal.tell(
        ReplayMessages(1L, Long.MaxValue, Long.MaxValue, "empty-fifo-check", emptyReceiver.ref),
        emptyReceiver.ref)
      token2.expectMsg(3.seconds, SteppingInmemJournal.TokenConsumed)
      emptyReceiver.expectMsg(RecoverySuccess(0L))

      val receiver = TestProbe()
      (1 to 200).foreach { _ =>
        journal.tell(
          ReplayMessages(1L, Long.MaxValue, Long.MaxValue, persistenceId, receiver.ref),
          receiver.ref)
        journal.tell(SteppingInmemJournal.Token, token1.ref)
        journal.tell(SteppingInmemJournal.Token, token2.ref)
        token1.expectMsg(3.seconds, SteppingInmemJournal.TokenConsumed)
        token2.expectMsg(3.seconds, SteppingInmemJournal.TokenConsumed)
        receiver.expectMsgType[ReplayedMessage].persistent.payload shouldBe "b"
        receiver.expectMsg(RecoverySuccess(1L))
      }
    }
  }
}
