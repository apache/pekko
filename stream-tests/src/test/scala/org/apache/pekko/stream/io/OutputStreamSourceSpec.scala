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

package org.apache.pekko.stream.io

import java.io.IOException
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeoutException

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.duration.Duration.Zero
import scala.concurrent.duration._
import scala.util.Random

import org.apache.pekko
import pekko.stream.Attributes.inputBuffer
import pekko.stream._
import pekko.stream.impl.io.OutputStreamSourceStage
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.StreamConverters
import pekko.stream.testkit.Utils._
import pekko.stream.testkit._
import pekko.stream.testkit.scaladsl.TestSink
import pekko.util.ByteString

class OutputStreamSourceSpec extends StreamSpec(UnboundedMailboxConfig) {

  import system.dispatcher

  val timeout = 3.seconds
  val bytesArray = Array.fill[Byte](3)(Random.nextInt(1024).asInstanceOf[Byte])
  val byteString = ByteString(bytesArray)

  def expectTimeout[T](f: Future[T], timeout: Duration) =
    the[Exception] thrownBy Await.result(f, timeout) shouldBe a[TimeoutException]

  def expectSuccess[T](f: Future[T], value: T) =
    Await.result(f, remainingOrDefault) should be(value)

  def assertNoBlockedThreads(): Unit = {
    def threadsBlocked =
      ManagementFactory.getThreadMXBean
        .dumpAllThreads(true, true)
        .toSeq
        .filter(t =>
          t.getThreadName.startsWith("OutputStreamSourceSpec") &&
          t.getLockName != null &&
          t.getLockName.startsWith("java.util.concurrent.locks.AbstractQueuedSynchronizer") &&
          t.getStackTrace.exists(s => s.getClassName.startsWith(classOf[OutputStreamSourceStage].getName)))

    awaitAssert(threadsBlocked should ===(Seq()), 5.seconds, interval = 500.millis)
  }

  "OutputStreamSource" must {
    "read bytes from OutputStream" in {
      val (outputStream, probe) = StreamConverters.asOutputStream().toMat(TestSink[ByteString]())(Keep.both).run()
      val s = probe.expectSubscription()

      outputStream.write(bytesArray)
      s.request(1)
      probe.expectNext(byteString)
      outputStream.close()
      probe.expectComplete()
    }

    for ((name, buffer, off, len) <- Seq(
        ("negative offset", Array[Byte](6, 7, 8), -1, 1),
        ("negative length", Array[Byte](6, 7, 8), 0, -1),
        ("slice exceeds the array", Array[Byte](6, 7, 8), 2, 2),
        ("empty slice starts past the array", Array[Byte](6, 7, 8), 4, 0),
        ("nonempty slice of an empty array", Array.emptyByteArray, 0, 1))) {
      s"reject invalid bulk writes without emitting data ($name)" in {
        val (out, chunks) = StreamConverters.asOutputStream().toMat(Sink.seq[ByteString])(Keep.both).run()
        try {
          intercept[IndexOutOfBoundsException] {
            out.write(buffer, off, len)
          }
          out.write(9)
        } finally {
          out.close()
        }

        chunks.futureValue shouldBe Seq(ByteString(9))
      }
    }

    "reject null arrays before checking bulk write bounds" in {
      val (out, chunks) = StreamConverters.asOutputStream().toMat(Sink.seq[ByteString])(Keep.both).run()
      try {
        intercept[NullPointerException] {
          out.write(null, 0, 0)
        }
        intercept[NullPointerException] {
          out.write(null, -1, 1)
        }
        out.write(9)
      } finally {
        out.close()
      }

      chunks.futureValue shouldBe Seq(ByteString(9))
    }

    // https://github.com/akka/akka/issues/25983
    "not truncate the stream on close" in {
      for (_ <- 1 to 10) {
        val (outputStream, result) =
          StreamConverters
            .asOutputStream()
            .toMat(Sink.fold[ByteString, ByteString](ByteString.empty)(_ ++ _))(Keep.both)
            .run()
        outputStream.write(bytesArray)
        outputStream.close()
        result.futureValue should be(ByteString(bytesArray))
      }
    }

    for ((kind, bytes) <- List("empty" -> ByteString.empty, "nonempty" -> ByteString(1, 2, 3))) {
      s"ignore another close after normal completion with $kind output" in {
        val (outputStream, received) =
          StreamConverters.asOutputStream().toMat(Sink.seq[ByteString])(Keep.both).run()
        if (bytes.nonEmpty) outputStream.write(bytes.toArray)

        outputStream.close()
        received.futureValue.foldLeft(ByteString.empty)(_ ++ _) shouldBe bytes
        outputStream.close()
      }
    }

    "drain pending bytes after another close before the first request" in {
      val (outputStream, probe) = StreamConverters
        .asOutputStream(timeout)
        .addAttributes(inputBuffer(2, 2))
        .toMat(TestSink[ByteString]())(Keep.both)
        .run()
      val subscription = probe.expectSubscription()
      try {
        outputStream.write(Array[Byte](1, 2, 3))
        outputStream.close()
        outputStream.close()

        subscription.request(1)
        probe.expectNext(ByteString(1, 2, 3)).expectComplete()
      } finally subscription.cancel()
    }

    "not block flushes when buffer is empty" in {
      val (outputStream, probe) = StreamConverters.asOutputStream().toMat(TestSink[ByteString]())(Keep.both).run()
      val s = probe.expectSubscription()

      outputStream.write(bytesArray)

      val f = Future(outputStream.flush())
      s.request(1)
      expectSuccess(f, ())
      probe.expectNext(byteString)

      val f2 = Future(outputStream.flush())
      expectSuccess(f2, ())

      outputStream.close()
      probe.expectComplete()
    }

    "block writes when buffer is full" in {
      val (outputStream, probe) = StreamConverters
        .asOutputStream()
        .toMat(TestSink[ByteString]())(Keep.both)
        .withAttributes(Attributes.inputBuffer(16, 16))
        .run()
      val s = probe.expectSubscription()

      (1 to 16).foreach { _ =>
        outputStream.write(bytesArray)
      }

      // blocked call
      val f = Future(outputStream.write(bytesArray))

      expectTimeout(f, timeout)
      probe.expectNoMessage(Zero)

      s.request(17)
      expectSuccess(f, ())
      probe.expectNextN(List.fill(17)(byteString).toSeq)

      outputStream.close()
      probe.expectComplete()
    }

    "throw error when write after stream is closed" in {
      val (outputStream, probe) = StreamConverters.asOutputStream().toMat(TestSink[ByteString]())(Keep.both).run()

      probe.expectSubscription()
      outputStream.close()
      probe.expectComplete()
      the[Exception] thrownBy outputStream.write(bytesArray) shouldBe a[IOException]
      the[Exception] thrownBy outputStream.write(bytesArray, bytesArray.length, 0) shouldBe a[IOException]
    }

    "throw IOException when writing to the stream after the subscriber has cancelled the reactive stream" in {
      val (outputStream, sink) = StreamConverters.asOutputStream().toMat(TestSink[ByteString]())(Keep.both).run()

      val s = sink.expectSubscription()

      outputStream.write(bytesArray)
      s.request(1)

      sink.expectNext(byteString)
      s.cancel()

      awaitAssert {
        the[Exception] thrownBy outputStream.write(bytesArray) shouldBe a[IOException]
      }
    }

    "fail to materialize with zero sized input buffer" in {
      an[IllegalArgumentException] shouldBe thrownBy {
        StreamConverters.asOutputStream(timeout).withAttributes(inputBuffer(0, 0)).runWith(Sink.head)
        /*
             With Sink.head we test the code path in which the source
             itself throws an exception when being materialized. If
             Sink.ignore is used, the same exception is thrown by
             Materializer.
         */
      }
    }

    "not leave blocked threads" in {
      // make sure previous tests didn't leak
      assertNoBlockedThreads()

      val (_, probe) =
        StreamConverters.asOutputStream(timeout).toMat(TestSink[ByteString]())(Keep.both).run()

      val sub = probe.expectSubscription()

      // triggers a blocking read on the queue
      // and then cancel the stage before we got anything
      sub.request(1)
      sub.cancel()

      assertNoBlockedThreads()
    }

    "not leave blocked threads when materializer shutdown" in {
      val materializer2 = Materializer(system)
      val (_, probe) =
        StreamConverters.asOutputStream(timeout).toMat(TestSink[ByteString]())(Keep.both).run()(materializer2)

      val sub = probe.expectSubscription()

      // triggers a blocking read on the queue
      // and then shutdown the materializer before we got anything
      sub.request(1)
      materializer2.shutdown()

      assertNoBlockedThreads()
    }

    "correctly complete the stage after close" in {
      // actually this was a race, so it only happened in at least one of 20 runs

      val bufSize = 4
      val (outputStream, probe) = StreamConverters
        .asOutputStream(timeout)
        .addAttributes(Attributes.inputBuffer(bufSize, bufSize))
        .toMat(TestSink[ByteString]())(Keep.both)
        .run()

      // fill the buffer up
      (1 to (bufSize - 1)).foreach(outputStream.write)
      Future {
        outputStream.close()
      }
      // here is the race, has the elements reached the stage buffer yet?
      Thread.sleep(500)
      probe.request(bufSize - 1)
      probe.expectNextN(bufSize - 1)
      probe.expectComplete()
    }

  }
}
