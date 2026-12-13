/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2016-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.scaladsl

import java.nio.charset.StandardCharsets

import org.apache.pekko
import pekko.stream.impl.io.compression.{ DeflateCompressor, GzipCompressor, ZstdCompressor }
import pekko.stream.testkit.StreamSpec
import pekko.util.ByteString

class CompressionSpec extends StreamSpec {

  def gzip(s: String): ByteString = new GzipCompressor().compressAndFinish(ByteString(s))

  def deflate(s: String): ByteString = new DeflateCompressor().compressAndFinish(ByteString(s))

  def zstd(s: String): ByteString = new ZstdCompressor().compressAndFinish(ByteString(s))

  val data = "hello world"

  "Auto-flushing compression" must {
    val level = java.util.zip.Deflater.NO_COMPRESSION
    sealed trait Framing
    case object Zlib extends Framing
    case object Raw extends Framing
    case object Gzip extends Framing
    val encoders = Seq(
      ("Scala deflate", Compression.deflate(level, nowrap = false), Zlib),
      ("Scala raw deflate", Compression.deflate(level, nowrap = true, autoFlush = true), Raw),
      ("Scala gzip", Compression.gzip(level), Gzip),
      ("Java deflate", pekko.stream.javadsl.Compression.deflate(level, false).asScala, Zlib),
      ("Java raw deflate", pekko.stream.javadsl.Compression.deflate(level, true, true).asScala, Raw),
      ("Java gzip", pekko.stream.javadsl.Compression.gzip(level).asScala, Gzip))

    encoders.foreach {
      case (name, encoder, framing) =>
        s"flush each complete element with ${name}" in {
          val first = ByteString.fromArray(Array.fill[Byte](2048)('a'.toByte))
          val second = ByteString("the next element")
          val (upstream, downstream) = pekko.stream.testkit.scaladsl.TestSource[ByteString]()
            .via(encoder)
            .toMat(pekko.stream.testkit.scaladsl.TestSink[ByteString]())(Keep.both)
            .run()
          val inflater = new java.util.zip.Inflater(framing != Zlib)

          def verifyPrefix(bytes: ByteString, expected: ByteString): Unit = {
            inflater.setInput(bytes.toArray)
            val decompressed = new Array[Byte](expected.length + 1)
            val count = inflater.inflate(decompressed)
            count shouldBe expected.length
            ByteString.fromArray(decompressed, 0, count) shouldBe expected
          }

          try {
            downstream.request(1)
            upstream.sendNext(first)
            val firstEncoded = downstream.expectNext()
            // Check the prefix before sending another input or completing upstream.
            // A GZIP stream emitted by this flow starts with a fixed ten-byte header.
            verifyPrefix(if (framing == Gzip) firstEncoded.drop(10) else firstEncoded, first)

            downstream.request(1)
            upstream.sendNext(second)
            val secondEncoded = downstream.expectNext()
            verifyPrefix(secondEncoded, second)

            upstream.sendComplete()
            val tail = downstream.requestNext()
            downstream.expectComplete()
            val complete = firstEncoded ++ secondEncoded ++ tail
            // The JDK raw inflater can require one byte of lookahead at EOF.
            val input = if (framing == Raw) complete ++ ByteString(0) else complete
            val encoded = new java.io.ByteArrayInputStream(input.toArray)
            val decoded =
              if (framing == Gzip) new java.util.zip.GZIPInputStream(encoded)
              else {
                inflater.reset()
                new java.util.zip.InflaterInputStream(encoded, inflater)
              }
            try ByteString.fromArray(decoded.readNBytes(first.length + second.length + 1)) shouldBe first ++ second
            finally decoded.close()
          } finally {
            inflater.end()
            downstream.cancel()
          }
        }
    }
  }

  "Gzip decompression" must {
    "be able to decompress a gzipped stream" in {
      val source =
        Source.single(gzip(data)).via(Compression.gzipDecompress()).map(_.decodeString(StandardCharsets.UTF_8))

      val res = source.runFold("")(_ + _)
      res.futureValue should ===(data)
    }
  }

  "Deflate decompression" must {
    "be able to decompress a deflated stream" in {
      val source = Source.single(deflate(data)).via(Compression.inflate()).map(_.decodeString(StandardCharsets.UTF_8))

      val res = source.runFold("")(_ + _)
      res.futureValue should ===(data)
    }
  }

  "Zstd decompression" must {
    "be able to decompress a zstd stream" in {
      val source =
        Source.single(zstd(data)).via(Compression.zstdDecompress()).map(_.decodeString(StandardCharsets.UTF_8))

      val res = source.runFold("")(_ + _)
      res.futureValue should ===(data)
    }
  }
}
