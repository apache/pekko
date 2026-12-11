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

package jdocs.stream.operators;

import static org.hamcrest.CoreMatchers.hasItems;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import jdocs.AbstractJavaTest;
import org.apache.pekko.NotUsed;
import org.apache.pekko.actor.ActorSystem;
// #imports
import org.apache.pekko.japi.Pair;
import org.apache.pekko.stream.javadsl.*;
// #imports
import org.apache.pekko.testkit.javadsl.TestKit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

public class WithContextTest extends AbstractJavaTest {

  static ActorSystem system;

  @BeforeAll
  public static void setup() {
    system = ActorSystem.create("WithContextTest");
  }

  @AfterAll
  public static void tearDown() {
    TestKit.shutdownActorSystem(system);
    system = null;
  }

  @Test
  public void documentAsSourceWithContext() throws Exception {
    // #asSourceWithContext

    // values with their contexts as pairs
    Collection<Pair<String, Integer>> values =
        List.of(Pair.create("eins", 1), Pair.create("zwei", 2), Pair.create("drei", 3));

    // a regular source with pairs as elements
    Source<Pair<String, Integer>, NotUsed> source = Source.from(values);

    // split the pair into stream elements and their context
    SourceWithContext<String, Integer, NotUsed> sourceWithContext =
        source
            .asSourceWithContext(Pair::second) // pick the second pair element as context
            .map(Pair::first); // keep the first pair element as stream element

    SourceWithContext<String, Integer, NotUsed> mapped =
        sourceWithContext
            // regular operators apply to the element without seeing the context
            .map(s -> s.replace('e', 'y'));

    // running the source and asserting the outcome
    CompletionStage<List<Pair<String, Integer>>> result = mapped.runWith(Sink.seq(), system);
    List<Pair<String, Integer>> list = result.toCompletableFuture().get(1, TimeUnit.SECONDS);
    assertThat(
        list, hasItems(Pair.create("yins", 1), Pair.create("zwyi", 2), Pair.create("dryi", 3)));
    // #asSourceWithContext
  }

  @Test
  public void documentAsFlowWithContext() throws Exception {
    // #asFlowWithContext

    // a regular flow with pairs as elements
    Flow<Pair<String, Integer>, Pair<String, Integer>, NotUsed> flow = // ...
        // #asFlowWithContext
        Flow.create();
    // #asFlowWithContext

    // Declare the "flow with context"
    // ingoing: String and Integer
    // outgoing: String and Integer
    FlowWithContext<String, Integer, String, Integer, NotUsed> flowWithContext =
        // convert the flow of pairs into a "flow with context"
        flow.<String, Integer, Integer>asFlowWithContext(
                // at the end of this flow: put the elements and the context back into a pair
                Pair::create,
                // pick the second element of the incoming pair as context
                Pair::second)
            // keep the first pair element as stream element
            .map(Pair::first);

    FlowWithContext<String, Integer, String, Integer, NotUsed> mapped =
        flowWithContext
            // regular operators apply to the element without seeing the context
            .map(s -> s.replace('e', 'y'));

    // running the flow with some sample data and asserting the outcome
    Collection<Pair<String, Integer>> values =
        List.of(Pair.create("eins", 1), Pair.create("zwei", 2), Pair.create("drei", 3));

    SourceWithContext<String, Integer, NotUsed> source =
        Source.from(values).asSourceWithContext(Pair::second).map(Pair::first);

    CompletionStage<List<Pair<String, Integer>>> result =
        source.via(mapped).runWith(Sink.seq(), system);
    List<Pair<String, Integer>> list = result.toCompletableFuture().get(1, TimeUnit.SECONDS);
    assertThat(
        list, hasItems(Pair.create("yins", 1), Pair.create("zwyi", 2), Pair.create("dryi", 3)));
    // #asFlowWithContext
  }

  @Test
  public void documentGroupedWithinWithContext() throws Exception {
    // #groupedWithinWithContext
    SourceWithContext<String, Integer, NotUsed> records =
        SourceWithContext.fromPairs(
            Source.from(
                List.of(
                    Pair.create("same", 101), Pair.create("same", 103), Pair.create("last", 200))));

    Flow<Pair<String, Integer>, Pair<List<String>, List<Integer>>, NotUsed> batchPairs =
        Flow.<Pair<String, Integer>>create()
            .groupedWithin(2, Duration.ofSeconds(1))
            .map(
                batch -> {
                  List<String> values = new ArrayList<>(batch.size());
                  List<Integer> offsets = new ArrayList<>(batch.size());
                  for (Pair<String, Integer> item : batch) {
                    values.add(item.first());
                    offsets.add(item.second());
                  }
                  return Pair.create(values, offsets);
                });
    SourceWithContext<List<String>, List<Integer>, NotUsed> batches = records.via(batchPairs);
    // #groupedWithinWithContext

    assertEquals(
        List.of(
            Pair.create(List.of("same", "same"), List.of(101, 103)),
            Pair.create(List.of("last"), List.of(200))),
        batches.runWith(Sink.seq(), system).toCompletableFuture().get(3, TimeUnit.SECONDS));

    var nextRecord = new CompletableFuture<Pair<String, Integer>>();
    var firstBatch = new CompletableFuture<Pair<List<String>, List<Integer>>>();
    var result =
        SourceWithContext.fromPairs(
                Source.single(Pair.create("first", 7)).concat(Source.completionStage(nextRecord)))
            .via(batchPairs)
            .asSource()
            .map(
                batch -> {
                  firstBatch.complete(batch);
                  return batch;
                })
            .runWith(Sink.seq(), system);

    try {
      assertEquals(Pair.create(List.of("first"), List.of(7)), firstBatch.get(3, TimeUnit.SECONDS));
    } finally {
      nextRecord.complete(Pair.create("next", 8));
    }
    assertEquals(
        List.of(
            Pair.create(List.of("first"), List.of(7)), Pair.create(List.of("next"), List.of(8))),
        result.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void documentWithContextOperators() throws Exception {
    // #withContextOperators
    Collection<Pair<String, Integer>> values =
        List.of(
            Pair.create("eins", 1),
            Pair.create("eins", 2),
            Pair.create("zwei", 3),
            Pair.create("drei", 4));

    SourceWithContext<String, Integer, NotUsed> filtered =
        Source.from(values)
            .asSourceWithContext(Pair::second)
            .map(Pair::first)
            .dropRepeated()
            .mapOption(
                word -> word.startsWith("z") ? Optional.empty() : Optional.of(word.toUpperCase()))
            .take(2);

    CompletionStage<List<Pair<String, Integer>>> result = filtered.runWith(Sink.seq(), system);
    List<Pair<String, Integer>> list = result.toCompletableFuture().get(1, TimeUnit.SECONDS);
    assertEquals(List.of(Pair.create("EINS", 1), Pair.create("DREI", 4)), list);
    // #withContextOperators
  }

  @Test
  public void documentCombiningContextMaterializedValues() throws Exception {
    // #withContextViaMat
    SourceWithContext<String, Integer, String> source =
        SourceWithContext.fromPairs(Source.single(Pair.create("order", 3)))
            .mapMaterializedValue(ignored -> "source");

    Flow<Pair<String, Integer>, Pair<String, Integer>, Long> flow =
        Flow.<Pair<String, Integer>>create()
            .map(pair -> Pair.create(pair.first() + "!", pair.second()))
            .mapMaterializedValue(ignored -> 7L);

    SourceWithContext<String, Integer, Pair<String, Long>> combined =
        SourceWithContext.fromPairs(source.asSource().viaMat(flow, Keep.both()));
    // #withContextViaMat

    var sourceRun = combined.mapContext(n -> n + 1).toMat(Sink.head(), Keep.both()).run(system);
    assertEquals(Pair.create("source", 7L), sourceRun.first());
    assertEquals(
        Pair.create("order!", 4),
        sourceRun.second().toCompletableFuture().get(3, TimeUnit.SECONDS));

    FlowWithContext<String, Integer, String, Integer, String> initialFlow =
        FlowWithContext.<String, Integer>create().mapMaterializedValue(ignored -> "flow");
    FlowWithContext<String, Integer, String, Integer, Pair<String, Long>> combinedFlow =
        FlowWithContext.fromPairs(initialFlow.asFlow().viaMat(flow, Keep.both()));

    var flowRun =
        Source.single(Pair.create("order", 3))
            .viaMat(combinedFlow.mapContext(n -> n + 1), Keep.right())
            .toMat(Sink.head(), Keep.both())
            .run(system);
    assertEquals(Pair.create("flow", 7L), flowRun.first());
    assertEquals(
        Pair.create("order!", 4), flowRun.second().toCompletableFuture().get(3, TimeUnit.SECONDS));
  }
}
