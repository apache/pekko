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

package jdocs.stream.operators.converters;

import static org.apache.pekko.util.ByteString.emptyByteString;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import jdocs.AbstractJavaTest;
import org.apache.pekko.NotUsed;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.japi.Pair;
import org.apache.pekko.stream.IOResult;
import org.apache.pekko.stream.javadsl.Flow;
import org.apache.pekko.stream.javadsl.Keep;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;
import org.apache.pekko.stream.javadsl.StreamConverters;
import org.apache.pekko.testkit.javadsl.TestKit;
import org.apache.pekko.util.ByteString;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

public class ToFromJavaIOStreams extends AbstractJavaTest {

  static ActorSystem system;

  @BeforeAll
  public static void setup() {
    system = ActorSystem.create("ToFromJavaIOStreams");
  }

  @AfterAll
  public static void tearDown() {
    TestKit.shutdownActorSystem(system);
    system = null;
  }

  @Test
  public void demonstrateFromJavaIOStreams()
      throws InterruptedException, ExecutionException, TimeoutException {
    Charset charset = Charset.defaultCharset();
    byte[] bytes = "Some random input".getBytes(charset);
    Flow<ByteString, ByteString, NotUsed> toUpperCase =
        Flow.<ByteString>create()
            .map(
                bs -> {
                  String str = bs.decodeString(charset).toUpperCase();
                  return ByteString.fromString(str, charset);
                });

    // #tofromJavaIOStream
    java.io.InputStream inputStream = new ByteArrayInputStream(bytes);
    Source<ByteString, CompletionStage<IOResult>> source =
        StreamConverters.fromInputStream(() -> inputStream);

    // Given a ByteString produces a ByteString with the upperCase representation
    // Removed from the sample for brevity.
    // Flow<ByteString, ByteString, NotUsed> toUpperCase = ...

    java.io.OutputStream outputStream = new ByteArrayOutputStream();
    Sink<ByteString, CompletionStage<IOResult>> sink =
        StreamConverters.fromOutputStream(() -> outputStream);

    CompletionStage<IOResult> ioResultCompletionStage =
        source.via(toUpperCase).runWith(sink, system);
    // When the ioResultCompletionStage completes, the byte array backing the outputStream
    // will contain the uppercase representation of the bytes read from the inputStream.
    // #tofromJavaIOStream
    ioResultCompletionStage.toCompletableFuture().get(5, TimeUnit.SECONDS);
    assertEquals(
        "SOME RANDOM INPUT",
        new String(((ByteArrayOutputStream) outputStream).toByteArray(), charset));
  }

  @Test
  public void demonstrateAsJavaInputStream() throws Exception {
    ExecutorService blockingIo = Executors.newSingleThreadExecutor();
    try {
      // #asJavaInputStream
      InputStream input =
          Source.single(ByteString.fromString("A"))
              .runWith(StreamConverters.asInputStream(), system);

      Future<List<Integer>> firstAndEof =
          blockingIo.submit(
              () -> {
                try (input) {
                  return List.of(input.read(), input.read());
                }
              });
      // #asJavaInputStream

      assertEquals(List.of(65, -1), firstAndEof.get(5, TimeUnit.SECONDS));
    } finally {
      blockingIo.shutdown();
    }
  }

  @Test
  public void demonstrateAsJavaOutputStream() throws Exception {
    ExecutorService blockingIo = Executors.newSingleThreadExecutor();
    try {
      // #asJavaOutputStream
      Source<ByteString, OutputStream> source = StreamConverters.asOutputStream();
      Sink<ByteString, CompletionStage<ByteString>> sink =
          Sink.fold(emptyByteString(), ByteString::concat);
      Pair<OutputStream, CompletionStage<ByteString>> output =
          source.toMat(sink, Keep.both()).run(system);

      Future<Void> written =
          blockingIo.submit(
              () -> {
                try (OutputStream out = output.first()) {
                  out.write(new byte[] {0x41, 0x42});
                }
                return null;
              });
      // #asJavaOutputStream

      written.get(5, TimeUnit.SECONDS);
      ByteString result = output.second().toCompletableFuture().get(5, TimeUnit.SECONDS);
      assertArrayEquals(new byte[] {65, 66}, result.toArray());
    } finally {
      blockingIo.shutdown();
    }
  }
}
