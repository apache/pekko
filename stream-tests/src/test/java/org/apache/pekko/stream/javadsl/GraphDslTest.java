/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2018-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.javadsl;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.pekko.Done;
import org.apache.pekko.NotUsed;
import org.apache.pekko.japi.Pair;
import org.apache.pekko.stream.*;
import org.apache.pekko.testkit.PekkoJUnitJupiterActorSystemResource;
import org.apache.pekko.testkit.PekkoSpec;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

public class GraphDslTest extends StreamTestJupiter {
  public GraphDslTest() {
    super(actorSystemResource);
  }

  @RegisterExtension
  static PekkoJUnitJupiterActorSystemResource actorSystemResource =
      new PekkoJUnitJupiterActorSystemResource("GraphDslTest", PekkoSpec.testConf());

  @Test
  public void demonstrateBuildSimpleGraph() throws Exception {
    // #simple-graph-dsl
    final Source<Integer, NotUsed> in = Source.from(List.of(1, 2, 3, 4, 5));
    final Sink<List<String>, CompletionStage<List<String>>> sink = Sink.head();
    final Flow<Integer, Integer, NotUsed> f1 = Flow.of(Integer.class).map(elem -> elem + 10);
    final Flow<Integer, Integer, NotUsed> f2 = Flow.of(Integer.class).map(elem -> elem + 20);
    final Flow<Integer, String, NotUsed> f3 = Flow.of(Integer.class).map(elem -> elem.toString());
    final Flow<Integer, Integer, NotUsed> f4 = Flow.of(Integer.class).map(elem -> elem + 30);

    final RunnableGraph<CompletionStage<List<String>>> result =
        RunnableGraph.fromGraph(
            GraphDSL // create() function binds sink, out which is sink's out port and builder DSL
                .create( // we need to reference out's shape in the builder DSL below (in to()
                // function)
                sink, // previously created sink (Sink)
                (builder, out) -> { // variables: builder (GraphDSL.Builder) and out (SinkShape)
                  final UniformFanOutShape<Integer, Integer> bcast =
                      builder.add(Broadcast.create(2));
                  final UniformFanInShape<Integer, Integer> merge = builder.add(Merge.create(2));

                  final Outlet<Integer> source = builder.add(in).out();
                  builder
                      .from(source)
                      .via(builder.add(f1))
                      .viaFanOut(bcast)
                      .via(builder.add(f2))
                      .viaFanIn(merge)
                      .via(builder.add(f3.grouped(1000)))
                      .to(out); // to() expects a SinkShape
                  builder.from(bcast).via(builder.add(f4)).toFanIn(merge);
                  return ClosedShape.getInstance();
                }));
    // #simple-graph-dsl
    final List<String> list = result.run(system).toCompletableFuture().get(3, TimeUnit.SECONDS);
    final String[] res = list.toArray(String[]::new);
    Arrays.sort(res, null);
    assertArrayEquals(
        new String[] {"31", "32", "33", "34", "35", "41", "42", "43", "44", "45"}, res);
  }

  @Test
  public void mustKeepFlowingWhenNonEagerBroadcastOutputCancels() throws Exception {
    final Source<Integer, NotUsed> source = Source.from(Arrays.asList(1, 2, 3));
    final Sink<Integer, CompletionStage<List<Integer>>> sink = Sink.seq();

    final RunnableGraph<CompletionStage<List<Integer>>> graph =
        RunnableGraph.fromGraph(
            GraphDSL.create(
                sink,
                (builder, out) -> {
                  final UniformFanOutShape<Integer, Integer> broadcast =
                      builder.add(Broadcast.create(2, true, Collections.singleton(1)));
                  builder.from(builder.add(source)).viaFanOut(broadcast).to(out);
                  builder.from(broadcast).to(builder.add(Sink.<Integer>cancelled()));
                  return ClosedShape.getInstance();
                }));

    assertEquals(
        Arrays.asList(1, 2, 3), graph.run(system).toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  @SuppressWarnings("unused")
  public void demonstrateConnectErrors() {
    IllegalStateException exception =
        Assertions.assertThrows(
            IllegalStateException.class,
            () -> {
              // #simple-graph
              final RunnableGraph<NotUsed> g =
                  RunnableGraph.fromGraph(
                      GraphDSL.create(
                          (b) -> {
                            final SourceShape<Integer> source1 =
                                b.add(Source.from(List.of(1, 2, 3, 4, 5)));
                            final SourceShape<Integer> source2 =
                                b.add(Source.from(List.of(1, 2, 3, 4, 5)));
                            final FanInShape2<Integer, Integer, Pair<Integer, Integer>> zip =
                                b.add(Zip.create());
                            b.from(source1).toInlet(zip.in0());
                            b.from(source2).toInlet(zip.in1());
                            return ClosedShape.getInstance();
                          }));
              // unconnected zip.out (!) => "The inlets [] and outlets [] must correspond to the
              // inlets []
              // and outlets [ZipWith2.out]"
              // #simple-graph
            },
            "expected IllegalStateException");
    assertNotNull(exception.getMessage());
    assertTrue(exception.getMessage().contains("ZipWith2.out"));
  }

  @Test
  public void demonstrateReusingFlowInGraph() throws Exception {
    // #graph-dsl-reusing-a-flow
    final Sink<Integer, CompletionStage<Integer>> topHeadSink = Sink.head();
    final Sink<Integer, CompletionStage<Integer>> bottomHeadSink = Sink.head();
    final Flow<Integer, Integer, NotUsed> sharedDoubler =
        Flow.of(Integer.class).map(elem -> elem * 2);

    final RunnableGraph<Pair<CompletionStage<Integer>, CompletionStage<Integer>>> g =
        RunnableGraph.fromGraph(
            GraphDSL.create(
                topHeadSink, // import this sink into the graph
                bottomHeadSink, // and this as well
                Keep.both(),
                (b, top, bottom) -> {
                  final UniformFanOutShape<Integer, Integer> bcast = b.add(Broadcast.create(2));

                  b.from(b.add(Source.single(1)))
                      .viaFanOut(bcast)
                      .via(b.add(sharedDoubler))
                      .to(top);
                  b.from(bcast).via(b.add(sharedDoubler)).to(bottom);
                  return ClosedShape.getInstance();
                }));
    // #graph-dsl-reusing-a-flow
    final Pair<CompletionStage<Integer>, CompletionStage<Integer>> pair = g.run(system);
    assertEquals(Integer.valueOf(2), pair.first().toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(Integer.valueOf(2), pair.second().toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void demonstrateMatValue() throws Exception {
    // #graph-dsl-matvalue
    final Sink<Integer, CompletionStage<Integer>> foldSink =
        Sink.fold(
            0,
            (a, b) -> {
              return a + b;
            });

    final Flow<CompletionStage<Integer>, Integer, NotUsed> flatten =
        Flow.<CompletionStage<Integer>>create().mapAsync(4, x -> x);

    final Flow<Integer, Integer, CompletionStage<Integer>> foldingFlow =
        Flow.fromGraph(
            GraphDSL.create(
                foldSink,
                (b, fold) -> {
                  return FlowShape.of(
                      fold.in(), b.from(b.materializedValue()).via(b.add(flatten)).out());
                }));
    // #graph-dsl-matvalue

    // #graph-dsl-matvalue-cycle
    // This cannot produce any value:
    final Source<Integer, CompletionStage<Integer>> cyclicSource =
        Source.fromGraph(
            GraphDSL.create(
                foldSink,
                (b, fold) -> {
                  // - Fold cannot complete until its upstream mapAsync completes
                  // - mapAsync cannot complete until the materialized Future produced by
                  //   fold completes
                  // As a result this Source will never emit anything, and its materialited
                  // Future will never complete
                  b.from(b.materializedValue()).via(b.add(flatten)).to(fold);
                  return SourceShape.of(b.from(b.materializedValue()).via(b.add(flatten)).out());
                }));

    // #graph-dsl-matvalue-cycle
  }

  @Test
  public void beAbleToUseMergeSortedWithGraphDSL() throws Exception {
    final Source<Integer, NotUsed> sourceA = Source.from(List.of(1, 3, 5, 7, 9));
    final Source<Integer, NotUsed> sourceB = Source.from(List.of(2, 4, 6, 8, 10));

    final Source<Integer, NotUsed> source =
        Source.fromGraph(
            GraphDSL.create(
                sourceA,
                sourceB,
                Keep.none(),
                (builder, a, b) -> {
                  final FanInShape2<Integer, Integer, Integer> mergeSorted =
                      builder.add(MergeSorted.create());
                  builder.from(a).toInlet(mergeSorted.in0());
                  builder.from(b).toInlet(mergeSorted.in1());
                  return SourceShape.of(mergeSorted.out());
                }));
    final List<Integer> result =
        source.runWith(Sink.seq(), system).toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10), result);
  }

  @Test
  public void beAbleToUseOrElseWithGraphDSL() throws Exception {
    final Source<Integer, NotUsed> sourceA = Source.from(List.of(1, 3, 5, 7, 9));
    final Source<Integer, NotUsed> sourceB = Source.from(List.of(2, 4, 6, 8, 10));
    final Source<Integer, NotUsed> source =
        Source.fromGraph(
            GraphDSL.create(
                sourceA,
                sourceB,
                Keep.none(),
                (builder, a, b) -> {
                  final UniformFanInShape<Integer, Integer> orElse = builder.add(OrElse.create());
                  builder.from(a).toInlet(orElse.in(0));
                  builder.from(b).toInlet(orElse.in(1));
                  return SourceShape.of(orElse.out());
                }));
    final List<Integer> result =
        source.runWith(Sink.seq(), system).toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals(List.of(1, 3, 5, 7, 9), result);
  }

  // Keep the lambda in Java so FlowSpec can verify its source location.
  public static Flow<String, String, NotUsed> mapOptionFlow() {
    return Flow.<String>create().mapOption(s -> Optional.of(s));
  }

  // Keep the lambda in Java so FlowWireTapSpec can verify its source location.
  public static Flow<Integer, Integer, NotUsed> wireTapFlow() {
    return Flow.<Integer>create().wireTap(n -> {});
  }

  @Test
  public void wireTapProcedureShouldStopOnFailureAndForwardEveryElement() throws Exception {
    final List<Integer> seen = new ArrayList<>();
    final List<Integer> result =
        Source.from(List.of(1, 2, 3))
            .wireTap(
                n -> {
                  seen.add(n);
                  if (n == 2) throw new IllegalStateException("Boom!");
                })
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals(List.of(1, 2, 3), result);
    assertEquals(List.of(1, 2), seen);
  }

  @Test
  public void beAbleToUseWireTapWithGraphDSL() throws Exception {
    final Source<Integer, NotUsed> sourceA = Source.from(List.of(1, 2, 3, 4, 5));
    final Sink<Integer, CompletionStage<Done>> sink = Sink.ignore();
    final Source<Integer, NotUsed> source =
        Source.fromGraph(
            GraphDSL.create(
                sourceA,
                sink,
                Keep.none(),
                (builder, sourceShape, sinkShape) -> {
                  final FanOutShape2<Integer, Integer, Integer> wireTap =
                      builder.add(WireTap.create());
                  builder.from(sourceShape).toInlet(wireTap.in());
                  builder.from(wireTap.out1()).to(sinkShape);
                  return SourceShape.of(wireTap.out0());
                }));
    final List<Integer> result =
        source.runWith(Sink.seq(), system).toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals(List.of(1, 2, 3, 4, 5), result);
  }

  @Test
  public void beAbleToUseInterleaveWithGraphDSL() throws Exception {
    final Source<Integer, NotUsed> sourceA = Source.from(List.of(1, 2, 3, 4));
    final Source<Integer, NotUsed> sourceB = Source.from(List.of(10, 20, 30, 40));
    final Source<Integer, NotUsed> source =
        Source.fromGraph(
            GraphDSL.create(
                sourceA,
                sourceB,
                Keep.none(),
                (builder, a, b) -> {
                  final UniformFanInShape<Integer, Integer> interleave =
                      builder.add(Interleave.create(2, 2));
                  builder.from(a).toInlet(interleave.in(0));
                  builder.from(b).toInlet(interleave.in(1));
                  return SourceShape.of(interleave.out());
                }));
    final List<Integer> result =
        source.runWith(Sink.seq(), system).toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals(List.of(1, 2, 10, 20, 3, 4, 30, 40), result);
  }

  @Test
  public void beAbleToConstructClosedGraphFromList() throws Exception {
    // #graph-from-list
    // create the source
    final Source<String, NotUsed> in = Source.from(List.of("ax", "bx", "cx"));
    // generate the sinks from code
    List<String> prefixes = List.of("a", "b", "c");
    final List<Sink<String, CompletionStage<String>>> list = new ArrayList<>();
    for (String prefix : prefixes) {
      final Sink<String, CompletionStage<String>> sink =
          Flow.of(String.class)
              .filter(str -> str.startsWith(prefix))
              .toMat(Sink.head(), Keep.right());
      list.add(sink);
    }

    final RunnableGraph<List<CompletionStage<String>>> g =
        RunnableGraph.fromGraph(
            GraphDSL.create(
                list,
                (GraphDSL.Builder<List<CompletionStage<String>>> builder,
                    List<SinkShape<String>> outs) -> {
                  final UniformFanOutShape<String, String> bcast =
                      builder.add(Broadcast.create(outs.size()));

                  final Outlet<String> source = builder.add(in).out();
                  builder.from(source).viaFanOut(bcast);

                  for (SinkShape<String> sink : outs) {
                    builder.from(bcast).to(sink);
                  }

                  return ClosedShape.getInstance();
                }));
    List<CompletionStage<String>> result = g.run(system);
    // #graph-from-list

    assertEquals(3, result.size());
    assertEquals("ax", result.get(0).toCompletableFuture().get(1, TimeUnit.SECONDS));
    assertEquals("bx", result.get(1).toCompletableFuture().get(1, TimeUnit.SECONDS));
    assertEquals("cx", result.get(2).toCompletableFuture().get(1, TimeUnit.SECONDS));
  }

  @Test
  public void canUseMapMaterializedValueOnGraphs() throws Exception {
    final AtomicInteger calls = new AtomicInteger();
    final Graph<SourceShape<Integer>, NotUsed> source = Source.from(List.of(3, 1, 2));
    final Graph<SourceShape<Integer>, Integer> mapped =
        Graph.mapMaterializedValue(
            source,
            value -> {
              assertSame(NotUsed.getInstance(), value);
              return calls.incrementAndGet();
            });
    final RunnableGraph<Pair<Integer, CompletionStage<List<Integer>>>> graph =
        Source.fromGraph(mapped).toMat(Sink.seq(), Keep.both());

    assertEquals(0, calls.get());
    for (int run = 1; run <= 2; run++) {
      final Pair<Integer, CompletionStage<List<Integer>>> pair = graph.run(system);
      assertEquals(run, pair.first());
      assertEquals(List.of(3, 1, 2), pair.second().toCompletableFuture().get(3, TimeUnit.SECONDS));
      assertEquals(run, calls.get());
    }
  }
}
