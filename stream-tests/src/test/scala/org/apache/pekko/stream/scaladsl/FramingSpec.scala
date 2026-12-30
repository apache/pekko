/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2014-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.scaladsl

import java.nio.ByteOrder
import java.util.concurrent.ThreadLocalRandom

import scala.annotation.nowarn
import scala.collection.immutable
import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.Random

import org.apache.pekko
import pekko.stream._
import pekko.stream.scaladsl.Framing.FramingException
import pekko.stream.stage.GraphStage
import pekko.stream.stage._
import pekko.stream.testkit.StreamSpec
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.TestSubscriber
import pekko.testkit.TestDuration
import pekko.util.ByteString
import pekko.util.ByteStringBuilder

class FramingSpec extends StreamSpec {

  class Rechunker extends GraphStage[FlowShape[ByteString, ByteString]] {

    val out: Outlet[ByteString] = Outlet("Rechunker.out")
    val in: Inlet[ByteString] = Inlet("Rechunker.in")

    override val shape: FlowShape[ByteString, ByteString] = FlowShape(in, out)

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with InHandler with OutHandler {

        private var rechunkBuffer = ByteString.empty

        private def rechunk() = {
          if (!isClosed(in) && ThreadLocalRandom.current().nextBoolean()) pull(in)
          else {
            val nextChunkSize =
              if (rechunkBuffer.isEmpty) 0
              else ThreadLocalRandom.current().nextInt(0, rechunkBuffer.size + 1)
            val newChunk = rechunkBuffer.take(nextChunkSize).compact
            rechunkBuffer = rechunkBuffer.drop(nextChunkSize).compact
            if (isClosed(in) && rechunkBuffer.isEmpty) {
              push(out, newChunk)
              completeStage()
            } else push(out, newChunk)
          }
        }

        override def onPush(): Unit = {
          rechunkBuffer ++= grab(in)
          rechunk()
        }

        override def onPull(): Unit = {
          rechunk()
        }

        override def onUpstreamFinish(): Unit = {
          if (rechunkBuffer.isEmpty) completeStage()
          else if (isAvailable(out))
            onPull()
        }

        setHandlers(in, out, this)
      }
  }

  val rechunk = Flow[ByteString].via(new Rechunker).named("rechunker")

  override def expectedTestDuration = 2.minutes

  "Delimiter bytes based framing" must {

    val delimiterBytes = List("\n", "\r\n", "FOO").map(ByteString(_))
    val baseTestSequences = List("", "foo", "hello world").map(ByteString(_))

    // Helper to simplify testing
    def simpleLines(delimiter: String, maximumBytes: Int, allowTruncation: Boolean = true) =
      Framing.delimiter(ByteString(delimiter), maximumBytes, allowTruncation).map(_.utf8String).named("lineFraming")

    def completeTestSequences(delimiter: ByteString): immutable.Iterable[ByteString] =
      for (prefix <- delimiter.indices; s <- baseTestSequences)
        yield delimiter.take(prefix) ++ s

    "work with various delimiters and test sequences" in {
      import system.dispatcher
      val resultFutures = for {
        delimiter <- delimiterBytes
        _ <- 1 to 5
      } yield {
        val testSequence = completeTestSequences(delimiter)
        val f =
          Source(testSequence).map(_ ++ delimiter).via(rechunk).via(Framing.delimiter(delimiter, 256)).runWith(Sink.seq)

        f.map(result => (result, testSequence, delimiter))
      }

      val futureResults = Future.sequence(resultFutures)
      futureResults.futureValue.foreach {
        case (result, expected, delimiter) =>
          withClue(s"delimiter: $delimiter") {
            result should ===(expected)
          }
      }

    }

    "Respect maximum line settings" in {
      // The buffer will contain more than 1 bytes, but the individual frames are less
      Source
        .single(ByteString("a\nb\nc\nd\n"))
        .via(simpleLines("\n", 1))
        .limit(100)
        .runWith(Sink.seq)
        .futureValue should ===(List("a", "b", "c", "d"))

      Source
        .single(ByteString("ab\n"))
        .via(simpleLines("\n", 1))
        .limit(100)
        .runWith(Sink.seq)
        .failed
        .futureValue shouldBe a[FramingException]

      Source
        .single(ByteString("aaa"))
        .via(simpleLines("\n", 2))
        .limit(100)
        .runWith(Sink.seq)
        .failed
        .futureValue shouldBe a[FramingException]

    }

    "work with empty streams" in {
      Source.empty.via(simpleLines("\n", 256)).runFold(Vector.empty[String])(_ :+ _).futureValue should ===(
        Vector.empty)
    }

    "report truncated frames" in {
      Source
        .single(ByteString("I have no end"))
        .via(simpleLines("\n", 256, allowTruncation = false))
        .grouped(1000)
        .runWith(Sink.head)
        .failed
        .futureValue shouldBe a[FramingException]
    }

    "allow truncated frames if configured so" in {
      Source
        .single(ByteString("I have no end"))
        .via(simpleLines("\n", 256, allowTruncation = true))
        .grouped(1000)
        .runWith(Sink.head)
        .futureValue should ===(List("I have no end"))
    }

    "efficiently advance past a false delimiter start in large frames" in {
      val frameSize = 256 * 1024
      val bytes = Array.fill(frameSize)('a'.toByte)
      bytes(250 * 1024) = '\r'.toByte
      bytes(250 * 1024 + 1) = 'x'.toByte
      val longFrame = ByteString.fromArrayUnsafe(bytes)
      val secondFrame = ByteString("second")
      val singlePair = longFrame ++ ByteString("\r\n") ++ secondFrame ++ ByteString("\r\n")
      val repetitions = 4

      val result = Source
        .repeat(singlePair)
        .take(repetitions)
        .via(Framing.delimiter(ByteString("\r\n"), maximumFrameLength = frameSize + 1024))
        .runWith(Sink.seq)

      val expected = Seq.fill(repetitions)(Seq(longFrame, secondFrame)).flatten
      Await.result(result, 3.seconds.dilated) should ===(expected)
    }

    "handle self-overlapping delimiters, false starts, and maximumFrameLength across every chunk split" in {
      val cases = Seq(
        ByteString("\r\n") -> Seq("a\rb", "\r", "foo\r\r", "", "end").map(ByteString(_)),
        ByteString("abc") -> Seq("xab", "a", "ab", "abxab", "end").map(ByteString(_)),
        ByteString("aab") -> Seq("a", "aa", "xaay", "aaa", "end").map(ByteString(_)),
        ByteString("abac") -> Seq("ab", "aba", "xabay", "abab", "end").map(ByteString(_)))

      cases.foreach {
        case (delimiter, expected) =>
          val fullInput = expected.foldLeft(ByteString.empty)((acc, frame) => acc ++ frame ++ delimiter)

          // Exhaustive 2-chunk splits at every byte offset
          for (split <- 0 to fullInput.length) {
            val chunks = Seq(fullInput.take(split), fullInput.drop(split))
            val res = Source(chunks).via(Framing.delimiter(delimiter, 256)).runWith(Sink.seq).futureValue
            withClue(s"delimiter=${delimiter.utf8String}, 2-chunk split=$split") {
              res should ===(expected)
            }
          }

          // Exhaustive 3-chunk splits cutting across every delimiter / false-start boundary
          for {
            i <- 0 to fullInput.length
            j <- (i + 1) to math.min(fullInput.length, i + delimiter.length)
          } {
            val chunks = Seq(fullInput.take(i), fullInput.slice(i, j), fullInput.drop(j))
            val res = Source(chunks).via(Framing.delimiter(delimiter, 256)).runWith(Sink.seq).futureValue
            withClue(s"delimiter=${delimiter.utf8String}, 3-chunk split=($i, $j)") {
              res should ===(expected)
            }
          }

          // Single-byte chunks
          val singleBytes = fullInput.map(b => ByteString(b))
          val singleByteRes = Source(singleBytes).via(Framing.delimiter(delimiter, 256)).runWith(Sink.seq).futureValue
          withClue(s"delimiter=${delimiter.utf8String}, 1-byte chunks") {
            singleByteRes should ===(expected)
          }
      }

      // Exact maximumFrameLength boundary with false starts (single chunk and byte-by-byte)
      val exactMaxInput = ByteString("12\r45\r\n1234\r\r\n")
      val exactExpected = Seq("12\r45", "1234\r")
      Source
        .single(exactMaxInput)
        .via(simpleLines("\r\n", 5, allowTruncation = false))
        .runWith(Sink.seq)
        .futureValue should ===(exactExpected)
      Source(exactMaxInput.map(b => ByteString(b)))
        .via(simpleLines("\r\n", 5, allowTruncation = false))
        .runWith(Sink.seq)
        .futureValue should ===(exactExpected)

      // Exceeding maximumFrameLength with false starts must still fail identically
      val oversizedInputs = Seq(ByteString("12\r456\r\n"), ByteString("1234\rX"), ByteString("12345\rX"))
      oversizedInputs.foreach { oversized =>
        val singleEx = Source
          .single(oversized)
          .via(simpleLines("\r\n", 5, allowTruncation = true))
          .runWith(Sink.seq)
          .failed
          .futureValue
        singleEx shouldBe a[FramingException]
        singleEx.getMessage should include("more than 5")

        val byteByByteEx = Source(oversized.map(b => ByteString(b)))
          .via(simpleLines("\r\n", 5, allowTruncation = true))
          .runWith(Sink.seq)
          .failed
          .futureValue
        byteByByteEx shouldBe a[FramingException]
        byteByByteEx.getMessage should include("more than 5")
      }
    }

    "handle dense consecutive false delimiter starts across chunked ByteStrings" in {
      val repeatedLength = 256 * 1024
      val chunkSize = 4096
      // Use distinct ByteString1C instances so ByteString1.++ does not coalesce slices of one backing array
      val chunks =
        Vector.fill(repeatedLength / chunkSize)(ByteString.fromArrayUnsafe(Array.fill(chunkSize)('\r'.toByte))) :+
        ByteString("\n")
      chunks.reduce(_ ++ _) shouldBe a[ByteString.ByteStrings]
      val expectedFrame = ByteString.fromArrayUnsafe(Array.fill(repeatedLength - 1)('\r'.toByte))

      val result = Source(chunks)
        .via(Framing.delimiter(ByteString("\r\n"), maximumFrameLength = repeatedLength))
        .runWith(Sink.seq)

      Await.result(result, 3.seconds.dilated) should ===(Seq(expectedFrame))
    }

    "handle multi-byte delimiters via matchesAt across ByteString1C, ByteString1, ByteString2, and ByteStrings" in {
      val longDelimiter = ByteString("--boundary-0123456789abcdef012\r\n")
      val expectedFrames = Seq(
        ByteString("head--boundaXmid--boundary-01234Xtail"),
        ByteString("--boundary-0123456789abcdef012\rX"),
        ByteString(""),
        ByteString("end--boundary-0123456789abcdef012"))
      val fullInput = expectedFrames.foldLeft(ByteString.empty)((acc, frame) => acc ++ frame ++ longDelimiter).compact

      // 1. Compact ByteString1C
      fullInput shouldBe a[ByteString.ByteString1C]
      Source
        .single(fullInput)
        .via(Framing.delimiter(longDelimiter, 1024))
        .runWith(Sink.seq)
        .futureValue should ===(expectedFrames)

      // 2. Sliced ByteString1 with non-zero startIndex
      val padded = ByteString("PAD") ++ fullInput ++ ByteString("END")
      val sliced = padded.compact.slice(3, 3 + fullInput.length)
      sliced shouldBe a[ByteString.ByteString1]
      Source
        .single(sliced)
        .via(Framing.delimiter(longDelimiter, 1024))
        .runWith(Sink.seq)
        .futureValue should ===(expectedFrames)

      // 3. Two-fragment ByteString2 (distinct backing arrays)
      val mid = fullInput.length / 2
      val bs2 =
        ByteString.fromArrayUnsafe(fullInput.take(mid).toArray) ++
        ByteString.fromArrayUnsafe(fullInput.drop(mid).toArray)
      bs2 shouldBe a[ByteString.ByteString2]
      Source
        .single(bs2)
        .via(Framing.delimiter(longDelimiter, 1024))
        .runWith(Sink.seq)
        .futureValue should ===(expectedFrames)

      // 4. Non-compact composite and sliced delimiters across ByteString1C, ByteString1, ByteString2, and ByteStrings
      val compositeLongDelimiter =
        ByteString("--boundary") ++ ByteString("-012345678") ++ ByteString("9abcdef012\r\n")
      compositeLongDelimiter shouldBe a[ByteString.ByteStrings]
      compositeLongDelimiter.isCompact should ===(false)
      val slicedLongDelimiter = (ByteString("XX") ++ longDelimiter ++ ByteString("YY")).compact.slice(2,
        2 + longDelimiter.length)
      slicedLongDelimiter shouldBe a[ByteString.ByteString1]
      slicedLongDelimiter.isCompact should ===(false)

      val chunked = (0 until fullInput.length by 7)
        .map(i => ByteString(fullInput.slice(i, math.min(i + 7, fullInput.length)).toArray))
      chunked.reduce(_ ++ _) shouldBe a[ByteString.ByteStrings]

      for (delim <- Seq(compositeLongDelimiter, slicedLongDelimiter)) {
        // Exercises !separatorBytes.isCompact -> separatorBytes.compact.toArrayUnsafe() -> buffer.matchesAt
        Source
          .single(fullInput)
          .via(Framing.delimiter(delim, 1024))
          .runWith(Sink.seq)
          .futureValue should ===(expectedFrames)

        Source
          .single(sliced)
          .via(Framing.delimiter(delim, 1024))
          .runWith(Sink.seq)
          .futureValue should ===(expectedFrames)

        Source
          .single(bs2)
          .via(Framing.delimiter(delim, 1024))
          .runWith(Sink.seq)
          .futureValue should ===(expectedFrames)

        Source(chunked)
          .via(Framing.delimiter(delim, 1024))
          .runWith(Sink.seq)
          .futureValue should ===(expectedFrames)
      }

      // 5. Exact matchesAt word-boundary lengths: 2 (len=1), 8 (len=7), 9 (1x 8-byte word, 0 tail), 17 (2x 8-byte words, 0 tail)
      val boundaryDelimiters = Seq(
        ByteString("\r\n"),
        ByteString("12345678"),
        ByteString("123456789"),
        ByteString("123456789abcdef01"))
      for (delim <- boundaryDelimiters) {
        val falseTail = delim.dropRight(1) ++ ByteString("X")
        val frames = Seq(ByteString("a") ++ falseTail ++ ByteString("b"), ByteString(""), ByteString("tail"))
        val compactIn = frames.foldLeft(ByteString.empty)((acc, f) => acc ++ f ++ delim).compact
        compactIn shouldBe a[ByteString.ByteString1C]
        val slicedIn = (ByteString("ZZ") ++ compactIn ++ ByteString("WW")).compact.slice(2, 2 + compactIn.length)
        slicedIn shouldBe a[ByteString.ByteString1]
        val half = compactIn.length / 2
        val bs2In =
          ByteString.fromArrayUnsafe(compactIn.take(half).toArray) ++
          ByteString.fromArrayUnsafe(compactIn.drop(half).toArray)
        bs2In shouldBe a[ByteString.ByteString2]
        val fragmentedIn = (0 until compactIn.length by 5)
          .map(i => ByteString.fromArrayUnsafe(compactIn.slice(i, math.min(i + 5, compactIn.length)).toArray))
        fragmentedIn.reduce(_ ++ _) shouldBe a[ByteString.ByteStrings]

        Source.single(compactIn).via(Framing.delimiter(delim, 1024)).runWith(Sink.seq).futureValue should ===(frames)
        Source.single(slicedIn).via(Framing.delimiter(delim, 1024)).runWith(Sink.seq).futureValue should ===(frames)
        Source.single(bs2In).via(Framing.delimiter(delim, 1024)).runWith(Sink.seq).futureValue should ===(frames)
        Source(fragmentedIn).via(Framing.delimiter(delim, 1024)).runWith(Sink.seq).futureValue should ===(frames)
      }
    }

    "preserve reset cursor translation, composite delimiters, and backpressured emitMultiple completion" in {
      // Multi-frame batching + reset() cursor shift with trailing false start and split delimiter
      val trailingPayload = "x" * 100 + "\rX" + "y" * 100
      val batchChunk1 = ByteString(s"f1\r\nf2\r\n$trailingPayload\r")
      val batchChunk2 = ByteString("\nf3\r\n")
      Source(Seq(batchChunk1, batchChunk2))
        .via(simpleLines("\r\n", 512, allowTruncation = false))
        .runWith(Sink.seq)
        .futureValue should ===(Seq("f1", "f2", trailingPayload, "f3"))

      // More than 256 frames (indices buffer capacity) in a single chunk plus trailing false start
      val manyFrames = (1 to 300).map(i => s"line-$i\r$i")
      val manyChunk1 = ByteString(manyFrames.mkString("", "\r\n", "\r\n") + "tail\rX\r")
      val manyChunk2 = ByteString("\n")
      Source(Seq(manyChunk1, manyChunk2))
        .via(simpleLines("\r\n", 64, allowTruncation = false))
        .runWith(Sink.seq)
        .futureValue should ===(manyFrames :+ "tail\rX")

      // Non-compact composite short delimiter (ByteStrings) with false starts
      val compositeDelimiter = ByteString("a") ++ ByteString("a") ++ ByteString("b")
      Source(Seq(ByteString("xaa"), ByteString("abya"), ByteString("aab")))
        .via(Framing.delimiter(compositeDelimiter, 64))
        .runWith(Sink.seq)
        .futureValue should ===(Seq(ByteString("xa"), ByteString("ya")))

      // Backpressured emitMultiple with upstream completion arriving mid-batch and trailing false start
      for (allowTruncation <- Seq(true, false)) {
        val publisher = TestPublisher.probe[ByteString]()
        val subscriber = TestSubscriber.manualProbe[ByteString]()
        Source
          .fromPublisher(publisher)
          .via(Framing.delimiter(ByteString("\r\n"), 64, allowTruncation = allowTruncation))
          .to(Sink.fromSubscriber(subscriber))
          .run()

        val subscription = subscriber.expectSubscription()
        subscription.request(1)
        publisher.sendNext(ByteString("f1\r\nf2\r\ntail\rX"))
        subscriber.expectNext(ByteString("f1"))
        publisher.sendComplete()
        subscription.request(1)
        subscriber.expectNext(ByteString("f2"))
        subscription.request(1)
        if (allowTruncation) {
          subscriber.expectNext(ByteString("tail\rX"))
          subscriber.expectComplete()
        } else {
          subscriber.expectError() shouldBe a[FramingException]
        }
      }
    }

  }

  "Length field based framing" must {

    val referenceChunk = ByteString(scala.util.Random.nextString(0x100001))

    val byteOrders = List(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)
    val frameLengths = List(0, 1, 2, 3, 0xFF, 0x100, 0x101, 0xFFF, 0x1000, 0x1001, 0xFFFF, 0x10000, 0x10001)
    val fieldLengths = List(1, 2, 3, 4)
    val fieldOffsets = List(0, 1, 2, 3, 15, 16, 31, 32, 44, 107)

    def encode(payload: ByteString, fieldOffset: Int, fieldLength: Int, byteOrder: ByteOrder): ByteString = {
      encodeComplexFrame(payload, fieldLength, byteOrder, ByteString(new Array[Byte](fieldOffset)), ByteString.empty)
    }

    def encodeComplexFrame(
        payload: ByteString,
        fieldLength: Int,
        byteOrder: ByteOrder,
        offset: ByteString,
        tail: ByteString): ByteString = {
      val header = {
        val h = (new ByteStringBuilder).putInt(payload.size)(byteOrder).result()
        byteOrder match {
          case ByteOrder.LITTLE_ENDIAN => h.take(fieldLength)
          case ByteOrder.BIG_ENDIAN    => h.drop(4 - fieldLength)
          case unexpected              => throw new RuntimeException(s"Unexpected: $unexpected")
        }
      }
      offset ++ header ++ payload ++ tail
    }

    "work with various byte orders, frame lengths and offsets" in {
      import system.dispatcher
      val resultFutures = for {
        byteOrder <- byteOrders
        lengthFieldOffset <- fieldOffsets
        fieldLength <- fieldLengths
      } yield {

        val encodedFrames = frameLengths.filter(_ < (1L << (fieldLength * 8))).map { length =>
          val payload = referenceChunk.take(length)
          encode(payload, lengthFieldOffset, fieldLength, byteOrder)
        }

        Source(encodedFrames)
          .via(rechunk)
          .via(Framing.lengthField(fieldLength, lengthFieldOffset, Int.MaxValue, byteOrder))
          .grouped(10000)
          .runWith(Sink.head)
          .map(result => (result, encodedFrames, (byteOrder, lengthFieldOffset, fieldLength)))

      }

      val futureResults = Future.sequence(resultFutures)
      futureResults.futureValue.foreach {
        case (result, expected, (byteOrder, fieldOffset, fieldLength)) =>
          withClue(s"byteOrder: $byteOrder, fieldOffset: $fieldOffset, fieldLength: $fieldLength") {
            result should ===(expected)
          }
      }

    }

    "work with various byte orders, frame lengths and offsets using computeFrameSize" in {
      import system.dispatcher
      val resultFutures = for {
        byteOrder <- byteOrders
        fieldOffset <- fieldOffsets
        fieldLength <- fieldLengths
      } yield {

        def computeFrameSize(offset: Array[Byte], length: Int): Int = {
          val sizeWithoutTail = offset.length + fieldLength + length
          if (offset.length > 0) offset(0) + sizeWithoutTail else sizeWithoutTail
        }

        def offset(): Array[Byte] = {
          val arr = new Array[Byte](fieldOffset)
          if (arr.length > 0) arr(0) = Random.nextInt(128).toByte
          arr
        }

        val encodedFrames = frameLengths.filter(_ < (1L << (fieldLength * 8))).map { length =>
          val payload = referenceChunk.take(length)
          val offsetBytes = offset()
          val tailBytes = if (offsetBytes.length > 0) new Array[Byte](offsetBytes(0)) else Array.empty[Byte]
          encodeComplexFrame(payload, fieldLength, byteOrder, ByteString(offsetBytes), ByteString(tailBytes))
        }

        Source(encodedFrames)
          .via(rechunk)
          .via(Framing.lengthField(fieldLength, fieldOffset, Int.MaxValue, byteOrder, computeFrameSize))
          .grouped(10000)
          .runWith(Sink.head)
          .map(result => (result, encodedFrames, (byteOrder, fieldOffset, fieldLength)))
      }

      val futureResults = Future.sequence(resultFutures)
      futureResults.futureValue.foreach {
        case (result, encodedFrames, (byteOrder, fieldOffset, fieldLength)) =>
          withClue(s"byteOrder: $byteOrder, fieldOffset: $fieldOffset, fieldLength: $fieldLength") {
            result should ===(encodedFrames)
          }
      }

    }

    "work with empty streams" in {
      Source.empty
        .via(Framing.lengthField(4, 0, Int.MaxValue, ByteOrder.BIG_ENDIAN))
        .runFold(Vector.empty[ByteString])(_ :+ _)
        .futureValue should ===(Vector.empty)
    }

    "work with grouped frames" in {
      val groupSize = 5
      val single = encode(referenceChunk.take(100), 0, 1, ByteOrder.BIG_ENDIAN)
      val groupedFrames = (1 to groupSize).map(_ => single).fold(ByteString.empty)((result, bs) => result ++ bs)

      val publisher = TestPublisher.probe[ByteString]()
      val substriber = TestSubscriber.manualProbe[ByteString]()

      Source
        .fromPublisher(publisher)
        .via(Framing.lengthField(1, 0, Int.MaxValue, ByteOrder.BIG_ENDIAN))
        .to(Sink.fromSubscriber(substriber))
        .run()

      val subscription = substriber.expectSubscription()

      publisher.sendNext(groupedFrames)
      publisher.sendComplete()
      for (_ <- 1 to groupSize) {
        subscription.request(1)
        substriber.expectNext(single)
      }
      substriber.expectComplete()
      subscription.cancel()
    }

    "report oversized frames" in {
      Source
        .single(encode(referenceChunk.take(100), 0, 1, ByteOrder.BIG_ENDIAN))
        .via(Framing.lengthField(1, 0, 99, ByteOrder.BIG_ENDIAN))
        .runFold(Vector.empty[ByteString])(_ :+ _)
        .failed
        .futureValue shouldBe a[FramingException]

      Source
        .single(encode(referenceChunk.take(100), 49, 1, ByteOrder.BIG_ENDIAN))
        .via(Framing.lengthField(1, 0, 100, ByteOrder.BIG_ENDIAN))
        .runFold(Vector.empty[ByteString])(_ :+ _)
        .failed
        .futureValue shouldBe a[FramingException]
    }

    "report truncated frames" in {
      import system.dispatcher
      val resultFutures: List[Future[(Throwable, (ByteOrder, Int, Int, Int))]] = for {
        // _ <- 1 to 10
        byteOrder <- byteOrders
        fieldOffset <- fieldOffsets
        fieldLength <- fieldLengths
        frameLength <- frameLengths if frameLength < (1L << (fieldLength * 8)) && (frameLength != 0)
      } yield {

        val fullFrame = encode(referenceChunk.take(frameLength), fieldOffset, fieldLength, byteOrder)
        val partialFrame = fullFrame.dropRight(1)

        Source(List(fullFrame, partialFrame))
          .via(rechunk)
          .via(Framing.lengthField(fieldLength, fieldOffset, Int.MaxValue, byteOrder))
          .grouped(10000)
          .runWith(Sink.head)
          .failed
          .map(ex => (ex, (byteOrder, fieldOffset, fieldLength, frameLength)))
      }

      val results = Future.sequence(resultFutures).futureValue
      val expected = for {
        byteOrder <- byteOrders
        fieldLength <- fieldLengths
      } yield (byteOrder, fieldLength)
      results.map { case (_, (order, _, width, _)) => (order, width) }.toSet shouldBe expected.toSet

      results.foreach {
        case (ex, (byteOrder, fieldOffset, fieldLength, frameLength)) =>
          withClue(
            s"byteOrder: $byteOrder, fieldOffset: $fieldOffset, fieldLength: $fieldLength, frameLength: $frameLength") {
            ex shouldBe a[FramingException]
          }
      }

    }

    "support simple framing adapter" in {
      val rechunkBidi = BidiFlow.fromFlowsMat(rechunk, rechunk)(Keep.left)
      val codecFlow =
        Framing
          .simpleFramingProtocol(1024)
          .atop(rechunkBidi)
          .atop(Framing.simpleFramingProtocol(1024).reversed)
          .join(Flow[ByteString]) // Loopback

      val testMessages = List.fill(100)(referenceChunk.take(Random.nextInt(1024)))
      Source(testMessages).via(codecFlow).limit(1000).runWith(Sink.seq).futureValue should ===(testMessages)
    }

    "fail the stage on negative length field values (#22367)" in {
      implicit val bo = java.nio.ByteOrder.LITTLE_ENDIAN

      // A 4-byte message containing only an Int specifying the length of the payload
      // The issue shows itself if length in message is less than or equal
      // to -4 (if expected length field is length 4)
      val bs = ByteString.newBuilder.putInt(-4).result()

      val res =
        Source.single(bs).via(Flow[ByteString].via(Framing.lengthField(4, 0, 1000))).runWith(Sink.seq)

      val ex = res.failed.futureValue
      ex shouldBe a[FramingException]
      ex.getMessage should ===("Decoded frame header reported negative size -4")
    }

    "ignore length field value when provided computeFrameSize (#27884)" in {
      implicit val bo = java.nio.ByteOrder.LITTLE_ENDIAN

      def computeFrameSize(@nowarn("msg=never used") arr: Array[Byte], @nowarn("msg=never used") l: Int): Int = 8

      val bs = ByteString.newBuilder.putInt(0xFF010203).putInt(0x04050607).result()

      val res =
        Source
          .single(bs)
          .via(Flow[ByteString].via(Framing.lengthField(4, 0, 1000, bo, computeFrameSize)))
          .runWith(Sink.seq)

      res.futureValue should equal(Seq(bs))
    }

    "fail the stage on computeFrameSize values less than minimum chunk size" in {
      implicit val bo = java.nio.ByteOrder.LITTLE_ENDIAN

      def computeFrameSize(@nowarn("msg=never used") arr: Array[Byte], @nowarn("msg=never used") l: Int): Int = 3

      // A 4-byte message containing only an Int specifying the length of the payload
      val bs = ByteString.newBuilder.putInt(4).result()

      val res =
        Source
          .single(bs)
          .via(Flow[ByteString].via(Framing.lengthField(4, 0, 1000, bo, computeFrameSize)))
          .runWith(Sink.seq)

      val ex = res.failed.futureValue
      ex shouldBe a[FramingException]
      ex.getMessage should ===("Computed frame size 3 is less than minimum chunk size 4")
    }

    "let zero length field values pass through (#22367)" in {
      implicit val bo = java.nio.ByteOrder.LITTLE_ENDIAN

      // Interleave empty frames with a frame with data
      val encodedPayload = encode(ByteString(42), 0, 4, bo)
      val emptyFrame = encode(ByteString(), 0, 4, bo)
      val bs = Vector(emptyFrame, encodedPayload, emptyFrame)

      val res =
        Source(bs).via(Flow[ByteString].via(Framing.lengthField(4, 0, 1000))).runWith(Sink.seq)

      res.futureValue should equal(Seq(emptyFrame, encodedPayload, emptyFrame))

    }
  }

}
