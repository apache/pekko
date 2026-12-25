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

package jdocs.stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import jdocs.AbstractJavaTest;
import org.apache.pekko.Done;
import org.apache.pekko.NotUsed;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.stream.javadsl.Flow;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;
import org.apache.pekko.testkit.javadsl.TestKit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

public class SubstreamDocTest extends AbstractJavaTest {

  static ActorSystem system;

  @BeforeAll
  public static void setup() {
    system = ActorSystem.create("FlowDocTest");
  }

  @AfterAll
  public static void tearDown() {
    TestKit.shutdownActorSystem(system);
    system = null;
  }

  @Test
  public void demonstrateGroupBy() throws Exception {
    // #groupBy1
    Source.from(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10)).groupBy(3, elem -> elem % 3);
    // #groupBy1

    // #groupBy2
    Source.from(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10))
        .groupBy(3, elem -> elem % 3)
        .to(Sink.ignore())
        .run(system);
    // #groupBy2

    // #groupBy3
    Source.from(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10))
        .groupBy(3, elem -> elem % 3)
        .mergeSubstreams()
        .runWith(Sink.ignore(), system);
    // #groupBy3

    // #boundedMerge
    var result =
        Source.from(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10))
            .groupBy(3, elem -> elem % 3)
            .mergeSubstreamsWithParallelism(3)
            .runWith(Sink.seq(), system);
    // #boundedMerge

    var elements = result.toCompletableFuture().get(5, java.util.concurrent.TimeUnit.SECONDS);
    Assertions.assertEquals(10, elements.size());
    for (var expected : List.of(List.of(1, 4, 7, 10), List.of(2, 5, 8), List.of(3, 6, 9))) {
      Assertions.assertEquals(expected, elements.stream().filter(expected::contains).toList());
    }

    // #groupBy4
    var groups = Source.from(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10)).groupBy(3, elem -> elem % 3);
    var twoSlots = groups.mergeSubstreamsWithParallelism(2);
    var oneSlot = groups.concatSubstreams();
    // #groupBy4
  }

  // #lineLengths
  private static Source<Integer, ?> lineLengths(String text) {
    return Source.fromIterator(() -> text.chars().iterator())
        .splitAfter(ch -> ch == '\n')
        .filter(ch -> ch != '\n')
        .fold(0, (count, ch) -> count + 1)
        .concatSubstreams();
  }

  // #lineLengths

  @Test
  public void demonstrateSplitWhenAfter() throws Exception {
    // #splitWhenAfter
    Source.from(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10)).splitWhen(elem -> elem == 3);

    Source.from(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10)).splitAfter(elem -> elem == 3);
    // #splitWhenAfter

    // #wordCount
    String text =
        """
        This is the first line.
        The second line.
        There is also the 3rd line
        """;

    var counts = lineLengths(text).runWith(Sink.seq(), system);
    // #wordCount

    var seconds = java.util.concurrent.TimeUnit.SECONDS;
    Assertions.assertEquals(List.of(23, 16, 26), counts.toCompletableFuture().get(3, seconds));
    Assertions.assertEquals(
        List.of(0, 2),
        lineLengths("\nbc").runWith(Sink.seq(), system).toCompletableFuture().get(3, seconds));
    Assertions.assertEquals(
        List.of(1, 0, 2),
        lineLengths("a\n\nbc").runWith(Sink.seq(), system).toCompletableFuture().get(3, seconds));
    Assertions.assertEquals(
        List.of(1, 0),
        lineLengths("a\n\n").runWith(Sink.seq(), system).toCompletableFuture().get(3, seconds));
    Assertions.assertEquals(
        List.of(),
        lineLengths("").runWith(Sink.seq(), system).toCompletableFuture().get(3, seconds));
  }

  // #segmentSink
  private static <T> Flow<String, T, NotUsed> runPerSegment(Sink<String, CompletionStage<T>> sink) {
    return Flow.of(String.class)
        .splitAfter(String::isEmpty)
        .prefixAndTail(0)
        .map(pair -> pair.second())
        .concatSubstreams()
        .mapAsync(1, segment -> segment.filterNot(String::isEmpty).runWith(sink, system));
  }

  // #segmentSink

  @Test
  public void observeSegmentResults() throws Exception {
    // #segmentResults
    Sink<String, CompletionStage<Long>> sum =
        Sink.fold(0L, (total, line) -> total + Long.parseLong(line));
    Source<String, NotUsed> lines = Source.from(List.of("2", "3", "", "7", "", "", "11"));
    CompletionStage<Done> printed =
        lines.via(runPerSegment(sum)).runForeach(System.out::println, system);
    // #segmentResults

    printed.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals(
        List.of(5L, 7L, 0L, 11L),
        lines
            .via(runPerSegment(sum))
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(
        List.of(),
        Source.<String>empty()
            .via(runPerSegment(sum))
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));

    IllegalStateException failure = new IllegalStateException("last segment");
    Sink<String, CompletionStage<Long>> failing =
        sum.mapMaterializedValue(
            result ->
                result.thenApply(
                    total -> {
                      if (total == 11L) throw failure;
                      return total;
                    }));
    CompletionStage<Done> done = lines.via(runPerSegment(failing)).runWith(Sink.ignore(), system);
    ExecutionException error =
        assertThrows(
            ExecutionException.class, () -> done.toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertSame(failure, error.getCause());
  }

  @Test
  public void demonstrateflatMapConcatMerge() throws Exception {
    // #flatMapConcat
    Source.from(List.of(1, 2))
        .flatMapConcat(i -> Source.from(List.of(i, i, i)))
        .runWith(Sink.ignore(), system);
    // #flatMapConcat

    // #flatMapMerge
    Source.from(List.of(1, 2))
        .flatMapMerge(2, i -> Source.from(List.of(i, i, i)))
        .runWith(Sink.ignore(), system);
    // #flatMapMerge
  }
}
