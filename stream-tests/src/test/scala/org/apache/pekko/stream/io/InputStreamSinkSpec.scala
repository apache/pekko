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
import java.io.InputStream
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeoutException

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.stream.Attributes.inputBuffer
import pekko.stream._
import pekko.stream.impl.io.InputStreamSinkStage
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.Source
import pekko.stream.scaladsl.StreamConverters
import pekko.stream.testkit.Utils._
import pekko.stream.testkit._
import pekko.stream.testkit.scaladsl.TestSource
import pekko.testkit.TestProbe
import pekko.util.ByteString

class InputStreamSinkSpec extends StreamSpec(UnboundedMailboxConfig) {
  import system.dispatcher

  val timeout = 300.milliseconds
  def randomByteString(size: Int): ByteString = {
    val a = new Array[Byte](size)
    ThreadLocalRandom.current().nextBytes(a)
    ByteString(a)
  }

  val byteString = randomByteString(3)
  val byteArray = byteString.toArray

  def readN(is: InputStream, n: Int): (Int, ByteString) = {
    val buf = new Array[Byte](n)
    val r = is.read(buf)
    (r, ByteString.fromArray(buf, 0, r))
  }
  def testSink(probe: TestProbe) = TestSinkStage(new InputStreamSinkStage(timeout), probe)

  "InputStreamSink" must {
    "read bytes from InputStream" in {
      val inputStream = Source.single(byteString).runWith(StreamConverters.asInputStream())
      readN(inputStream, byteString.size) should ===((byteString.size, byteString))
      inputStream.close()
    }

    "read bytes correctly if requested by InputStream not in chunk size" in {
      val sinkProbe = TestProbe()
      val byteString2 = randomByteString(3)
      val inputStream = Source(byteString :: byteString2 :: Nil).runWith(testSink(sinkProbe))

      sinkProbe.expectMsgAllOf(GraphStageMessages.Push, GraphStageMessages.Push)

      readN(inputStream, 2) should ===((2, byteString.take(2)))
      readN(inputStream, 2) should ===((2, byteString.drop(2) ++ byteString2.take(1)))
      readN(inputStream, 2) should ===((2, byteString2.drop(1)))

      inputStream.close()
    }

    "returns less than was expected when the data source has provided some but not enough data" in {
      val inputStream = Source.single(byteString).runWith(StreamConverters.asInputStream())

      val arr = new Array[Byte](byteString.size + 1)
      inputStream.read(arr) should ===(arr.size - 1)
      ByteString(arr) should ===(byteString :+ 0)

      inputStream.close()
    }

    "block read until get requested number of bytes from upstream" in {
      val (probe, inputStream) = TestSource[ByteString]().toMat(StreamConverters.asInputStream())(Keep.both).run()
      val f = Future(inputStream.read(new Array[Byte](byteString.size)))

      the[Exception] thrownBy Await.result(f, timeout) shouldBe a[TimeoutException]
      probe.sendNext(byteString)
      Await.result(f, remainingOrDefault) should ===(byteString.size)

      probe.sendComplete()
      inputStream.read() should ===(-1)
      inputStream.close()
    }

    "ignore an empty ByteString" in {
      val (probe, inputStream) = TestSource[ByteString]().toMat(StreamConverters.asInputStream())(Keep.both).run()
      probe.sendNext(ByteString.empty)
      val f = Future(inputStream.read())

      the[Exception] thrownBy Await.result(f, timeout) shouldBe a[TimeoutException]
      probe.sendComplete()
      Await.result(f, remainingOrDefault) should ===(-1)
      inputStream.close()
    }

    "fill up buffer by default" in {
      val byteString2 = randomByteString(3)
      val inputStream = Source(byteString :: byteString2 :: Nil).runWith(StreamConverters.asInputStream())

      readN(inputStream, 3) should ===((3, byteString))
      readN(inputStream, 3) should ===((3, byteString2))

      inputStream.close()
    }

    "throw error when reactive stream is closed" in {
      val (probe, inputStream) = TestSource[ByteString]().toMat(StreamConverters.asInputStream())(Keep.both).run()
      probe.sendNext(byteString)
      inputStream.close()
      probe.expectCancellation()
      the[Exception] thrownBy inputStream.read() shouldBe a[IOException]
    }

    "return all data when upstream is completed" in {
      val sinkProbe = TestProbe()
      val (probe, inputStream) = TestSource[ByteString]().toMat(testSink(sinkProbe))(Keep.both).run()
      val bytes = randomByteString(1)

      probe.sendNext(bytes)
      sinkProbe.expectMsg(GraphStageMessages.Push)

      probe.sendComplete()
      sinkProbe.expectMsg(GraphStageMessages.UpstreamFinish)

      readN(inputStream, 3) should ===((1, bytes))
    }

    "work when read chunks smaller than stream chunks" in {
      val bytes = randomByteString(10)
      val inputStream = Source.single(bytes).runWith(StreamConverters.asInputStream())

      for (expect <- bytes.sliding(3, 3))
        readN(inputStream, 3) should ===((expect.size, expect))

      inputStream.close()
    }

    "reject invalid destinations with the specified exceptions" in {
      val inputStream = Source.single(byteString).runWith(StreamConverters.asInputStream())
      val buf = new Array[Byte](3)
      try {
        an[NullPointerException] shouldBe thrownBy(inputStream.read(null, 0, 0))
        an[IndexOutOfBoundsException] shouldBe thrownBy(inputStream.read(buf, -1, 2))
        an[IndexOutOfBoundsException] shouldBe thrownBy(inputStream.read(buf, 0, 5))
        an[IndexOutOfBoundsException] shouldBe thrownBy(inputStream.read(Array.emptyByteArray, 0, 1))
        an[IndexOutOfBoundsException] shouldBe thrownBy(inputStream.read(buf, 0, -1))
        an[IndexOutOfBoundsException] shouldBe thrownBy(inputStream.read(buf, buf.length + 1, 0))
      } finally inputStream.close()
    }

    "reject overflowing destination ranges before consuming bytes" in {
      val inputStream = Source.single(byteString).runWith(StreamConverters.asInputStream())
      val buf = Array.fill[Byte](3)(-1)
      try {
        an[IndexOutOfBoundsException] shouldBe thrownBy(inputStream.read(buf, Int.MaxValue, 1))
        an[IndexOutOfBoundsException] shouldBe thrownBy(inputStream.read(buf, 1, Int.MaxValue))
        buf.toSeq should ===(Seq[Byte](-1, -1, -1))
        readN(inputStream, byteString.size) should ===((byteString.size, byteString))
      } finally inputStream.close()
    }

    "successfully read several chunks at once" in {
      val bytes = List.fill(4)(randomByteString(4))
      val sinkProbe = TestProbe()
      val inputStream = Source[ByteString](bytes).runWith(testSink(sinkProbe))

      // need to wait while all elements arrive to sink
      bytes.foreach { _ =>
        sinkProbe.expectMsg(GraphStageMessages.Push)
      }

      for (i <- 0 to 1)
        readN(inputStream, 8) should ===((8, bytes(i * 2) ++ bytes(i * 2 + 1)))

      inputStream.close()
    }

    "work when read chunks bigger than stream chunks" in {
      val bytes1 = randomByteString(10)
      val bytes2 = randomByteString(10)
      val sinkProbe = TestProbe()
      val inputStream = Source(bytes1 :: bytes2 :: Nil).runWith(testSink(sinkProbe))

      // need to wait while both elements arrive to sink
      sinkProbe.expectMsgAllOf(GraphStageMessages.Push, GraphStageMessages.Push)

      readN(inputStream, 15) should ===((15, bytes1 ++ bytes2.take(5)))
      readN(inputStream, 15) should ===((5, bytes2.drop(5)))

      inputStream.close()
    }

    "return -1 when read after stream is completed" in {
      val inputStream = Source.single(byteString).runWith(StreamConverters.asInputStream())

      readN(inputStream, byteString.size) should ===((byteString.size, byteString))
      inputStream.read() should ===(-1)

      inputStream.close()
    }

    "return IOException when stream is failed" in {
      val sinkProbe = TestProbe()
      val (probe, inputStream) = TestSource[ByteString]().toMat(testSink(sinkProbe))(Keep.both).run()
      val ex = new RuntimeException("Stream failed.") with NoStackTrace

      probe.sendNext(byteString)
      sinkProbe.expectMsg(GraphStageMessages.Push)

      readN(inputStream, byteString.size) should ===((byteString.size, byteString))

      probe.sendError(ex)
      sinkProbe.expectMsg(GraphStageMessages.Failure(ex))
      val e = intercept[IOException] { Await.result(Future(inputStream.read()), timeout) }
      e.getCause should ===(ex)
    }

    "work when more bytes pulled from InputStream than available" in {
      val inputStream = Source.single(byteString).runWith(StreamConverters.asInputStream())

      readN(inputStream, byteString.size * 2) should ===((byteString.size, byteString))
      inputStream.read() should ===(-1)

      inputStream.close()
    }

    "read next byte as an int from InputStream" in {
      val bytes = ByteString(0, 100, 200, 255)
      val inputStream = Source.single(bytes).runWith(StreamConverters.asInputStream())
      List.fill(5)(inputStream.read()) should ===(List(0, 100, 200, 255, -1))
      inputStream.close()
    }

    "fail to materialize with zero sized input buffer" in {
      an[IllegalArgumentException] shouldBe thrownBy {
        Source.single(byteString).runWith(StreamConverters.asInputStream(timeout).withAttributes(inputBuffer(0, 0)))
        /*
         With Source.single we test the code path in which the sink
         itself throws an exception when being materialized. If
         Source.empty is used, the same exception is thrown by
         Materializer.
         */
      }
    }

    "throw from inputstream read if terminated abruptly" in {
      val mat = Materializer(system)
      val probe = TestPublisher.probe[ByteString]()
      val inputStream = Source.fromPublisher(probe).runWith(StreamConverters.asInputStream())(mat)
      mat.shutdown()

      intercept[IOException] {
        inputStream.read()
      }
    }

    for (firstRead <- List(true, false)) {
      val which = if (firstRead) "the first read" else "a subsequent read"
      s"report interruption during $which as an IOException" in {
        val (probe, inputStream) = TestSource[ByteString]().toMat(StreamConverters.asInputStream())(Keep.both).run()
        try {
          if (!firstRead) {
            probe.sendNext(ByteString(1))
            inputStream.read() should ===(1)
          }
          val ex = intercept[IOException] {
            Thread.currentThread().interrupt()
            try inputStream.read()
            finally {
              val _ = Thread.interrupted() // Do not leave the test thread interrupted.
            }
          }
          ex.getCause shouldBe a[InterruptedException]
          probe.sendNext(ByteString(2))
          inputStream.read() should ===(2)
        } finally inputStream.close()
      }
    }

    "propagate error to InputStream" in {
      val readTimeout = 3.seconds
      val (probe, inputStream: InputStream) =
        TestSource[ByteString]().toMat(StreamConverters.asInputStream(readTimeout))(Keep.both).run()
      val error = new RuntimeException("failure")
      try {
        probe.sendError(error)
        val thrown = intercept[IOException] {
          inputStream.read(new Array[Byte](5))
        }
        (thrown.getCause should be).theSameInstanceAs(error)
        inputStream.read() should ===(-1)
      } finally inputStream.close()
    }

    "remain at EOF after a read that observed failure after copying bytes" in {
      val sinkProbe = TestProbe()
      val (probe, inputStream) = TestSource[ByteString]().toMat(testSink(sinkProbe))(Keep.both).run()
      val error = new RuntimeException("failure")
      try {
        probe.sendNext(ByteString(11, 22))
        sinkProbe.expectMsg(GraphStageMessages.Push)
        probe.sendError(error)
        sinkProbe.expectMsg(GraphStageMessages.Failure(error))

        val buffer = Array.fill[Byte](5)(99)
        val thrown = intercept[IOException] {
          inputStream.read(buffer, 1, 4)
        }
        (thrown.getCause should be).theSameInstanceAs(error)
        buffer.toList should ===(List[Byte](99, 11, 22, 99, 99))
        inputStream.read() should ===(-1)
      } finally inputStream.close()
    }

    "a read of length 0 should not request bytes from upstream" in {
      val (probe, inputStream) = TestSource[ByteString]().toMat(StreamConverters.asInputStream())(Keep.both).run()
      probe.ensureSubscription()
      probe.expectRequest()

      inputStream.read(Array.emptyByteArray) should ===(0)
      inputStream.read(Array.emptyByteArray, 0, 0) should ===(0)
      inputStream.read(new Array[Byte](byteString.size), byteString.size, 0) should ===(0)
      probe.expectNoMessage()

      inputStream.close()
      probe.expectCancellation()
    }
  }

}
