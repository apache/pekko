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

import java.util.List;
import jdocs.AbstractJavaTest;
import org.apache.pekko.actor.ActorSystem;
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

    Source.from(List.of(text.split("")))
        .map(x -> x.charAt(0))
        .splitAfter(x -> x == '\n')
        .filter(x -> x != '\n')
        .map(x -> 1)
        .reduce((x, y) -> x + y)
        .to(Sink.foreach(x -> System.out.println(x)))
        .run(system);
    // #wordCount
    Thread.sleep(1000);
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
