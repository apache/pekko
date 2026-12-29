/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2020-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package docs.stream.operators.converters

// #import
import java.io.{ ByteArrayInputStream, ByteArrayOutputStream, InputStream, OutputStream }
import java.util.concurrent.Executors

import scala.concurrent.{ ExecutionContext, Future, Promise }
import scala.util.Using

import org.apache.pekko
import pekko.NotUsed
import pekko.stream.IOResult
import pekko.stream.scaladsl.{ Flow, Keep, Sink, Source, StreamConverters }
import pekko.util.ByteString
// #import
import pekko.testkit.PekkoSpec

import org.scalatest.concurrent.Futures

class ToFromJavaIOStreams extends PekkoSpec with Futures {

  "demonstrate conversion from java.io.streams" in {

    // #tofromJavaIOStream
    val bytes = "Some random input".getBytes
    val outputStream = new ByteArrayOutputStream()

    val source: Source[ByteString, Future[IOResult]] =
      StreamConverters.fromInputStream(() => new ByteArrayInputStream(bytes))

    val toUpperCase: Flow[ByteString, ByteString, NotUsed] = Flow[ByteString].map(_.map(_.toChar.toUpper.toByte))

    val sink: Sink[ByteString, Future[IOResult]] = StreamConverters.fromOutputStream(() => outputStream)

    val eventualResult = source.via(toUpperCase).runWith(sink)

    // #tofromJavaIOStream
    whenReady(eventualResult) { _ =>
      outputStream.toByteArray.map(_.toChar).mkString should be("SOME RANDOM INPUT")
    }

  }

  "open a fresh input stream for each materialization" in {
    val path = java.nio.file.Files.createTempFile("input-stream", ".tmp")
    try {
      // #named-pipe
      val input: Source[ByteString, Future[IOResult]] =
        StreamConverters.fromInputStream(() => java.nio.file.Files.newInputStream(path))
      // #named-pipe

      for (expected <- List(ByteString("first"), ByteString("second"))) {
        java.nio.file.Files.write(path, expected.toArray)
        input.runFold(ByteString.empty)(_ ++ _).futureValue shouldBe expected
      }
    } finally java.nio.file.Files.delete(path)
  }

  "demonstrate usage as java.io.InputStream" in {
    val blockingIo = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())
    try {
      // #asJavaInputStream
      val input: InputStream = Source.single(ByteString("A")).runWith(StreamConverters.asInputStream())

      val firstAndEof = Future {
        Using.resource(input)(in => (in.read(), in.read()))
      }(blockingIo)
      // #asJavaInputStream

      firstAndEof.futureValue shouldBe (65, -1)
    } finally blockingIo.shutdown()
  }

  "pull input before the first read" in {
    val seen = Promise[ByteString]()
    val input = Source
      .single(ByteString("A"))
      .map { bytes =>
        seen.success(bytes)
        bytes
      }
      .runWith(StreamConverters.asInputStream())

    Using.resource(input) { in =>
      seen.future.futureValue shouldBe ByteString(0x41)
      in.read() shouldBe 65
      in.read() shouldBe -1
    }
  }

  "demonstrate usage as java.io.OutputStream" in {
    val blockingIo = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())
    try {
      // #asJavaOutputStream
      val source: Source[ByteString, OutputStream] = StreamConverters.asOutputStream()
      val sink = Sink.fold[ByteString, ByteString](ByteString.empty)(_ ++ _)
      val (output, result) = source.toMat(sink)(Keep.both).run()

      val written = Future {
        Using.resource(output)(out => out.write(Array[Byte](0x41, 0x42)))
      }(blockingIo)
      // #asJavaOutputStream

      written.futureValue
      result.futureValue shouldBe ByteString("AB")
    } finally blockingIo.shutdown()
  }
}
