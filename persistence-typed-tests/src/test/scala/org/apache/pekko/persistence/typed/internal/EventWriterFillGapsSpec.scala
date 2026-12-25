/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.typed.internal

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.TimeoutException
import scala.concurrent.duration.DurationInt

import org.apache.pekko
import pekko.actor.testkit.typed.TestException
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorRef
import pekko.pattern.StatusReply
import pekko.persistence.AtomicWrite
import pekko.persistence.JournalProtocol

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.ConfigFactory

object EventWriterFillGapsSpec {
  def config =
    ConfigFactory.parseString("""
      pekko.persistence.journal.inmem.delay-writes=10ms
    """).withFallback(ConfigFactory.load()).resolve()
}

class EventWriterFillGapsSpec
    extends ScalaTestWithActorTestKit(EventWriterFillGapsSpec.config)
    with AnyWordSpecLike
    with LogCapturing {

  // gap filling is asked for in each write, not enabled in the settings
  val settings = EventWriter.EventWriterSettings(
    10,
    5.seconds,
    fillSequenceNumberGaps = false,
    latestSequenceNumberCacheCapacity = 100)
  implicit val ec: ExecutionContext = testKit.system.executionContext

  "The event writer" should {

    "handle events without gaps when starting at 1" in new TestSetup {
      sendWrite(1)
      journalAckWrite()
      clientExpectSuccess(1)

      sendWrite(2)
      journalAckWrite()
      clientExpectSuccess(1)

      sendWrite(3)
      journalAckWrite()
      clientExpectSuccess(1)
    }

    "handle events without gaps when starting at > 1" in new TestSetup {
      sendWrite(3)
      journalHighestSeqNr(2)
      journalAckWrite()
      clientExpectSuccess(1)

      sendWrite(4)
      journalAckWrite()
      clientExpectSuccess(1)
    }

    "handle duplicates" in new TestSetup {
      sendWrite(1)
      journalAckWrite()
      clientExpectSuccess(1)

      // should also be ack:ed
      sendWrite(1)
      // duplicates detected before journal write
      fakeJournal.expectNoMessage()
      clientExpectSuccess(1)
    }

    "handle batched duplicates" in new TestSetup {
      // first write, and wait for ack so that this test doesn't have to lookup latest seqNr
      sendWrite(1)
      journalAckWrite()
      clientExpectSuccess(1)

      sendWrite(2)

      // first batch
      for (n <- 3L to 10L) {
        sendWrite(n)
      }
      // 2 will be written directly
      journalAckWrite() should ===(1)
      clientExpectSuccess(1)

      // completing 1 triggers write of batch with 3-10
      // second
      for (n <- 1L to 10L) {
        sendWrite(n)
      }
      // batch 3-10 in flight, writes in the meanwhile go in a new batch
      journalAckWrite() should ===(8)
      // duplicates detected before journal write

      clientExpectSuccess(18)
    }

    "handle batches with half duplicates" in new TestSetup {
      // first write, and wait for ack so that this test doesn't have to lookup latest seqNr
      sendWrite(1)
      journalAckWrite()
      clientExpectSuccess(1)

      sendWrite(1)
      for (n <- 2L to 10L) {
        sendWrite(n)
      }
      journalAckWrite() should ===(1)
      journalAckWrite() should ===(8)
      clientExpectSuccess(9)

      for (n <- 5L until 15L) {
        sendWrite(n)
      }
      // duplicates detected before journal write
      journalAckWrite() should ===(1) // new write of 11 (non duplicates)
      journalAckWrite() should ===(3) // new write of 12-15 (non duplicates)

      // all writes succeeded
      clientExpectSuccess(10)
    }

    "pass real errors from journal back" in new TestSetup {
      sendWrite(1L)
      journalFailWrite("error error")
      // duplicate handling will ask for highest seq nr, can't know it is an actual error
      journalHighestSeqNr(0L)
      val response = clientProbe.receiveMessage()
      response.isError should ===(true)
      response.getError.getMessage should ===("Journal write failed")
    }

    "pass real errors from journal back when highestSeqNr fails" in new TestSetup {
      sendWrite(1L)
      journalFailWrite("the error")
      // duplicate handling will ask for highest seq nr, can't know it is an actual error
      journalFailHighestSeqNr("highest error")
      val response = clientProbe.receiveMessage()
      response.isError should ===(true)
      response.getError.getMessage should ===("Journal write failed")
    }

    "fill gaps when next expected is known" in new TestSetup {
      sendWrite(1)
      sendWrite(5)
      journalAckWrite()
      clientExpectSuccess(1)
      journalAckWrite(expectedSequenceNumbers = Vector(2, 3, 4, 5))
      clientExpectSuccess(1)

      sendWrite(6)
      journalAckWrite()
      clientExpectSuccess(1)
    }

    "fill gaps when next expected is unknown" in new TestSetup {
      sendWrite(5)
      journalHighestSeqNr(2)
      journalAckWrite(expectedSequenceNumbers = Vector(3, 4, 5))
      clientExpectSuccess(1)

      sendWrite(6)
      journalAckWrite()
      clientExpectSuccess(1)
    }

    "fill gaps when next expected is not trusted" in new TestSetup {
      sendWrite(1)
      journalAckWrite()
      clientExpectSuccess(1)

      // event though we know about 1 some other node might have written 2, 3, ...
      sendWrite(5)
      journalHighestSeqNr(2)
      journalAckWrite(expectedSequenceNumbers = Vector(3, 4, 5))
      clientExpectSuccess(1)

      sendWrite(6)
      journalAckWrite()
      clientExpectSuccess(1)
    }

    "fill gaps when next expected is unknown and no highest" in new TestSetup {
      sendWrite(5)
      journalHighestSeqNr(0) // no events stored
      journalAckWrite(expectedSequenceNumbers = Vector(1, 2, 3, 4, 5))
      clientExpectSuccess(1)

      sendWrite(6)
      journalAckWrite()
      clientExpectSuccess(1)
    }

    "fill gaps when next expected is unknown and more writes afterwards" in new TestSetup {
      sendWrite(4)
      sendWrite(5)
      journalHighestSeqNr(2)
      journalAckWrite(expectedSequenceNumbers = Vector(3, 4))
      journalAckWrite(expectedSequenceNumbers = Vector(5))
      clientExpectSuccess(2)

      sendWrite(6)
      journalAckWrite()
      clientExpectSuccess(1)
    }

    "fill gaps when pending write" in new TestSetup {
      sendWrite(1)

      // no ack of 1 yet, but since it's pending we don't have to lookup max
      sendWrite(5)
      journalAckWrite() shouldBe 1
      journalAckWrite() shouldBe 4
      clientExpectSuccess(2)

      sendWrite(6)
      journalAckWrite()
      clientExpectSuccess(1)
    }

    "fill gaps when pending batch" in new TestSetup {
      sendWrite(1)
      // 2 and 3 in next batch
      sendWrite(2)
      sendWrite(3)

      sendWrite(5)
      journalAckWrite() shouldBe 1
      journalAckWrite() shouldBe 4 // all go into next batch, including the filled 4
      clientExpectSuccess(4)

      sendWrite(6)
      journalAckWrite()
      clientExpectSuccess(1)
    }

    "fill gaps when more writes after max lookup" in new TestSetup {
      sendWrite(5)
      sendWrite(6)
      sendWrite(7)
      sendWrite(9) // 8 is another gap
      journalHighestSeqNr(3) // 4 is a gap
      journalAckWrite(expectedSequenceNumbers = Vector(4L, 5L))
      // remaining into next batch
      journalAckWrite() shouldBe 4
      clientExpectSuccess(4)

      sendWrite(10)
      journalAckWrite()
      clientExpectSuccess(1)
    }

    "fill gaps when duplicate detected by journal" in new TestSetup {
      sendWrite(1)
      // 2 and 3 in next batch
      sendWrite(2)
      sendWrite(3)

      sendWrite(5)
      journalAckWrite(expectedSequenceNumbers = Vector(1))
      // let's say 2 is a duplicate, detected by journal
      journalFailWrite("duplicate") shouldBe 4
      journalHighestSeqNr(2)
      journalAckWrite(expectedSequenceNumbers = Vector(3, 4, 5))
      clientExpectSuccess(4)

      sendWrite(6)
      journalAckWrite()
      clientExpectSuccess(1)
    }

    "not count filled gaps in max batch check" in new TestSetup {
      settings.maxBatchSize should ===(10)
      sendWrite(1)

      sendWrite(15)
      sendWrite(16)
      journalAckWrite(expectedSequenceNumbers = Vector(1))
      journalAckWrite(expectedSequenceNumbers = (2L to 16L).toVector)
      clientExpectSuccess(2)

      sendWrite(17)
      journalAckWrite()
      clientExpectSuccess(1)
    }

    "evict least recently used entries" in new TestSetup {
      // this test is based on capacity of 100
      settings.latestSequenceNumberCacheCapacity should ===(100)
      (1 to 13).foreach { n =>
        sendWrite(1, pid = s"pid$n")
        journalAckWrite(s"pid$n")
      }
      Thread.sleep(100) // makes the first 13 least recently used

      (14 to 110).foreach { n =>
        sendWrite(1, pid = s"pid$n")
        journalAckWrite(s"pid$n")
      }

      // touch pid1
      sendWrite(2, "pid1")
      journalAckWrite("pid1")
      // touch pid2
      sendWrite(2, "pid2")
      journalAckWrite("pid2")
      // one more
      sendWrite(1, "pid111")
      journalAckWrite(pid = "pid111")

      // now exceeded the cache threshold, and evicted entries will result in lookup
      sendWrite(2, pid = "pid3")
      journalHighestSeqNr(1)
      journalAckWrite("pid3")
      sendWrite(2, pid = "pid12")
      journalHighestSeqNr(1)
      journalAckWrite("pid12")
      sendWrite(2, pid = "pid13")
      journalHighestSeqNr(1)
      journalAckWrite("pid13")

      // still in cache
      sendWrite(2, "pid14")
      journalAckWrite("pid14")
      sendWrite(3, "pid1")
      journalAckWrite("pid1")
      sendWrite(3, "pid2")
      journalAckWrite("pid2")
    }

    "evict entries where the lookup only found duplicates" in new TestSetup {
      override def writerSettings = settings.copy(latestSequenceNumberCacheCapacity = 2)
      val pids = (1 to 6).map(n => s"pid$n")
      pids.foreach { pid =>
        sendWrite(5, pid)
        journalHighestSeqNr(5)
        clientExpectSuccess(1) // duplicate
      }

      // only the entries still in the cache are written directly, the evicted need a lookup
      pids.foreach(pid => sendWrite(6, pid))
      val journalMessages = fakeJournal.receiveMessages(6)
      journalMessages.count(_.isInstanceOf[JournalProtocol.WriteMessages]) should ===(2)
      journalMessages.count(_.isInstanceOf[JournalProtocol.ReplayMessages]) should ===(4)
    }

    "apply the max batch size to writes with gaps" in new TestSetup {
      override def writerSettings = settings.copy(maxBatchSize = 2)
      sendWrite(1)
      // 1 in flight, 3 and 5 are batched with the filled gaps 2 and 4
      sendWrite(3)
      sendWrite(5)
      sendWrite(7)
      clientExpectError(
        1,
        "Max batch reached for pid pid1, at most 2 writes for the same pid may be in flight at the same time")

      journalAckWrite(expectedSequenceNumbers = Vector(1L))
      journalAckWrite(expectedSequenceNumbers = Vector(2L, 3L, 4L, 5L))
      clientExpectSuccess(3)
    }

    "handle writes to many pids" in {
      // no flow control in this test so just no limit on batch size
      val writer = spawn(EventWriter("pekko.persistence.journal.inmem", settings.copy(maxBatchSize = Int.MaxValue)))
      val probe = createTestProbe[StatusReply[EventWriter.WriteAck]]()
      (1 to 1000).map { pidN =>
        Future {
          for (n <- 1 to 20) {
            writer ! EventWriter.Write(
              s"A|pid$pidN",
              n.toLong,
              n.toString,
              isSnapshotEvent = false,
              fillSequenceNumberGaps = true,
              None,
              Set.empty,
              probe.ref)
          }
        }
      }
      val replies = probe.receiveMessages(20 * 1000, 20.seconds)
      replies.exists(_.isError) should ===(false)
    }

    "handle writes to many pids and fill gaps" in {
      // no flow control in this test so just no limit on batch size
      val writer = spawn(EventWriter("pekko.persistence.journal.inmem", settings.copy(maxBatchSize = Int.MaxValue)))
      val probe = createTestProbe[StatusReply[EventWriter.WriteAck]]()
      (1 to 1000).map { pidN =>
        Future {
          for (n <- 1 to 20) {
            val gap =
              if (pidN <= 500 && n <= 3) true
              else if (pidN > 500 && 9 <= n && n <= 11) true
              else false

            if (!gap)
              writer ! EventWriter.Write(
                s"B|pid$pidN",
                n.toLong,
                n.toString,
                isSnapshotEvent = false,
                fillSequenceNumberGaps = true,
                None,
                Set.empty,
                probe.ref)
          }
        }
      }
      // 20 - 3 because 3 gaps for each pid
      val replies = probe.receiveMessages((20 - 3) * 1000, 20.seconds)
      replies.exists(_.isError) should ===(false)
    }
  }

  "The event writer with a failing highest sequence number lookup" should {

    "fail all writes waiting for the initial lookup and accept a later write" in new TestSetup {
      sendWrite(3)
      sendWrite(4)
      journalFailHighestSeqNr("lookup failed")
      clientExpectError(2, "Journal write failed").foreach(_.getCause.getMessage should ===("lookup failed"))

      sendWrite(5)
      journalHighestSeqNr(2)
      journalAckWrite(expectedSequenceNumbers = Vector(3L, 4L, 5L))
      clientExpectSuccess(1)
    }

    "fail the waiting write when the initial lookup times out and accept a later write" in new TestSetup {
      override def writerSettings = settings.copy(askTimeout = 300.millis)
      sendWrite(3)
      fakeJournal.expectMessageType[JournalProtocol.ReplayMessages] // no reply
      clientExpectError(1, "Journal write failed").foreach(_.getCause shouldBe a[TimeoutException])

      sendWrite(4)
      journalHighestSeqNr(2)
      journalAckWrite(expectedSequenceNumbers = Vector(3L, 4L))
      clientExpectSuccess(1)
    }
  }

  "The event writer with duplicates of pending writes" should {

    "not acknowledge a duplicate before the pending write succeeds" in new TestSetup {
      val duplicateProbe = createTestProbe[StatusReply[EventWriter.WriteAck]]()
      sendWrite(1)
      sendWrite(1, replyTo = duplicateProbe.ref)
      duplicateProbe.expectNoMessage(100.millis)

      journalAckWrite(expectedSequenceNumbers = Vector(1L))
      clientExpectSuccess(1)
      duplicateProbe.receiveMessage().isSuccess should ===(true)
    }

    "fail a duplicate when the pending write fails" in new TestSetup {
      val duplicateProbe = createTestProbe[StatusReply[EventWriter.WriteAck]]()
      sendWrite(1)
      sendWrite(1, replyTo = duplicateProbe.ref)
      duplicateProbe.expectNoMessage(100.millis)

      journalFailWrite("write failed")
      // the write was not stored
      journalHighestSeqNr(0)
      clientExpectError(1, "Journal write failed")
      duplicateProbe.receiveMessage().isError should ===(true)
    }
  }

  "The event writer with rejected writes" should {

    "fail the writes of a rejected gap fill batch and accept a later write" in new TestSetup {
      sendWrite(3)
      journalHighestSeqNr(0)
      journalRejectWrite("FilteredPayload not supported") should ===(3) // 1-2 gap fillers and 3
      clientExpectError(1, "Journal rejected write").foreach(
        _.getCause.getMessage should ===("FilteredPayload not supported"))

      sendWrite(4)
      journalHighestSeqNr(0)
      journalAckWrite(expectedSequenceNumbers = Vector(1L, 2L, 3L, 4L))
      clientExpectSuccess(1)
    }

    "re-fill gaps from journal highest sequence number for queued batch writes after in-flight rejection" in
    new TestSetup {
      sendWrite(1)
      // queued into waitingForWrite while seqNr 1 is in flight
      sendWrite(3)

      journalRejectWrite("transient rejection") should ===(1)
      clientExpectError(1, "Journal rejected write")

      // queued write 3 must re-query maxSeqNr and fill seqNr 1 as well as 2
      journalHighestSeqNr(0)
      journalAckWrite(expectedSequenceNumbers = Vector(1L, 2L, 3L))
      clientExpectSuccess(1)
    }

    "re-fill gaps from journal highest sequence number for queued batch writes after in-flight failure" in
    new TestSetup {
      sendWrite(1)
      // queued into waitingForWrite while seqNr 1 is in flight
      sendWrite(3)

      journalFailWrite("write failed") should ===(1)
      journalHighestSeqNr(0)
      clientExpectError(1, "Journal write failed")

      // queued write 3 must fill seqNr 1 as well as 2 using the looked-up maxSeqNr = 0
      journalAckWrite(expectedSequenceNumbers = Vector(1L, 2L, 3L))
      clientExpectSuccess(1)
    }
  }

  "The event writer used by producers that expect gaps and producers that don't" should {

    "only fill gaps for the persistence ids of writes that ask for it" in new TestSetup {
      val pid2 = "pid2"

      sendWrite(3)
      journalHighestSeqNr(0)
      journalAckWrite(expectedSequenceNumbers = Vector(1L, 2L, 3L))
      clientExpectSuccess(1)

      // no lookup of the highest sequence number and no gap fillers
      sendWriteNotAskingToFillGaps(3, pid2)
      journalAckWrite(pid2, expectedSequenceNumbers = Vector(3L))
      clientExpectSuccess(1)

      sendWriteNotAskingToFillGaps(7, pid2)
      journalAckWrite(pid2, expectedSequenceNumbers = Vector(7L))
      clientExpectSuccess(1)

      sendWrite(6)
      journalHighestSeqNr(3)
      journalAckWrite(expectedSequenceNumbers = Vector(4L, 5L, 6L))
      clientExpectSuccess(1)
    }

    "fill gaps for writes that don't ask for it when enabled in the settings" in new TestSetup {
      override def writerSettings = settings.copy(fillSequenceNumberGaps = true)

      sendWriteNotAskingToFillGaps(3)
      journalHighestSeqNr(0)
      journalAckWrite(expectedSequenceNumbers = Vector(1L, 2L, 3L))
      clientExpectSuccess(1)

      sendWriteNotAskingToFillGaps(6)
      journalHighestSeqNr(3)
      journalAckWrite(expectedSequenceNumbers = Vector(4L, 5L, 6L))
      clientExpectSuccess(1)
    }
  }

  trait TestSetup {
    def pid1 = "pid1"
    def writerSettings: EventWriter.EventWriterSettings = settings
    val fakeJournal = createTestProbe[JournalProtocol.Message]()
    val writer = spawn(EventWriter(fakeJournal.ref, writerSettings))
    val clientProbe = createTestProbe[StatusReply[EventWriter.WriteAck]]()
    def sendWrite(
        seqNr: Long,
        pid: String = pid1,
        replyTo: ActorRef[StatusReply[EventWriter.WriteAck]] = clientProbe.ref): Unit = {
      writer ! EventWriter.Write(
        pid,
        seqNr,
        seqNr.toString,
        isSnapshotEvent = false,
        fillSequenceNumberGaps = true,
        None,
        Set.empty,
        replyTo)
    }

    /** Write from a producer that doesn't expect gaps, with the `Write` shape that has no fill gaps flag. */
    def sendWriteNotAskingToFillGaps(seqNr: Long, pid: String = pid1): Unit = {
      writer ! EventWriter.Write(pid, seqNr, seqNr.toString, isSnapshotEvent = false, None, Set.empty, clientProbe.ref)
    }
    def journalAckWrite(pid: String = pid1, expectedSequenceNumbers: Vector[Long] = Vector.empty): Int = {
      val write = fakeJournal.expectMessageType[JournalProtocol.WriteMessages]
      write.messages should have size 1
      val atomicWrite = write.messages.head.asInstanceOf[AtomicWrite]

      val seqNrs =
        atomicWrite.payload.map { repr =>
          repr.persistenceId should ===(pid)
          write.persistentActor ! JournalProtocol.WriteMessageSuccess(repr, write.actorInstanceId)
          repr.sequenceNr
        }
      if (expectedSequenceNumbers.nonEmpty)
        seqNrs should ===(expectedSequenceNumbers)
      write.persistentActor ! JournalProtocol.WriteMessagesSuccessful
      atomicWrite.payload.size
    }

    def journalFailWrite(reason: String, pid: String = pid1): Int = {
      val write = fakeJournal.expectMessageType[JournalProtocol.WriteMessages]
      write.messages should have size 1
      val atomicWrite = write.messages.head.asInstanceOf[AtomicWrite]
      atomicWrite.payload.foreach { repr =>
        repr.persistenceId should ===(pid)
        write.persistentActor ! JournalProtocol.WriteMessageFailure(repr, TestException(reason), write.actorInstanceId)
      }
      write.persistentActor ! JournalProtocol.WriteMessagesFailed(
        TestException(reason),
        atomicWrite.payload.size)
      atomicWrite.payload.size
    }

    def journalRejectWrite(reason: String, pid: String = pid1): Int = {
      val write = fakeJournal.expectMessageType[JournalProtocol.WriteMessages]
      write.messages should have size 1
      val atomicWrite = write.messages.head.asInstanceOf[AtomicWrite]
      write.persistentActor ! JournalProtocol.WriteMessagesSuccessful
      atomicWrite.payload.foreach { repr =>
        repr.persistenceId should ===(pid)
        write.persistentActor ! JournalProtocol.WriteMessageRejected(repr, TestException(reason), write.actorInstanceId)
      }
      atomicWrite.payload.size
    }

    def clientExpectError(n: Int, message: String): Seq[Throwable] =
      clientProbe.receiveMessages(n).map { reply =>
        reply.isError should ===(true)
        reply.getError.getMessage should ===(message)
        reply.getError
      }

    def journalHighestSeqNr(highestSeqNr: Long): Unit = {
      val replay = fakeJournal.expectMessageType[JournalProtocol.ReplayMessages]
      replay.persistentActor ! JournalProtocol.RecoverySuccess(highestSeqNr)
    }

    def journalFailHighestSeqNr(reason: String): Unit = {
      val replay = fakeJournal.expectMessageType[JournalProtocol.ReplayMessages]
      replay.persistentActor ! JournalProtocol.ReplayMessagesFailure(TestException(reason))
    }

    def clientExpectSuccess(n: Int): Unit = {
      clientProbe.receiveMessages(n).foreach { reply =>
        reply.isSuccess should be(true)
      }
    }
  }

}
