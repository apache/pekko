/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2019-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package jdocs.stream.operators;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.TimeUnit;
import jdocs.AbstractJavaTest;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.testkit.javadsl.TestKit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

// #import
import java.util.concurrent.CompletionStage;
import org.apache.pekko.NotUsed;
import org.apache.pekko.japi.tuple.Tuple3;
import org.apache.pekko.stream.ClosedShape;
import org.apache.pekko.stream.UniformFanOutShape;
import org.apache.pekko.stream.javadsl.Broadcast;
import org.apache.pekko.stream.javadsl.GraphDSL;
import org.apache.pekko.stream.javadsl.RunnableGraph;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;

// #import

public class BroadcastDocExample extends AbstractJavaTest {

  private final ActorSystem system = ActorSystem.create("BroadcastDocExample");

  @AfterEach
  public void tearDown() {
    TestKit.shutdownActorSystem(system);
  }

  @Test
  public void broadcastExample() throws Exception {
    // #broadcast
    Source<Integer, NotUsed> source = Source.range(1, 10);

    Sink<Integer, CompletionStage<Integer>> countSink = Sink.fold(0, (acc, elem) -> acc + 1);
    Sink<Integer, CompletionStage<Integer>> minSink = Sink.reduce(Integer::min);
    Sink<Integer, CompletionStage<Integer>> maxSink = Sink.reduce(Integer::max);

    final Tuple3<CompletionStage<Integer>, CompletionStage<Integer>, CompletionStage<Integer>>
        result =
            RunnableGraph.fromGraph(
                    GraphDSL.create3(
                        countSink,
                        minSink,
                        maxSink,
                        Tuple3::create,
                        (builder, countS, minS, maxS) -> {
                          final UniformFanOutShape<Integer, Integer> broadcast =
                              builder.add(Broadcast.create(3));
                          builder.from(builder.add(source)).viaFanOut(broadcast);
                          builder.from(broadcast.out(0)).to(countS);
                          builder.from(broadcast.out(1)).to(minS);
                          builder.from(broadcast.out(2)).to(maxS);
                          return ClosedShape.getInstance();
                        }))
                .run(system);
    // #broadcast
    assertAggregates(result);

    // #broadcast-async
    final Tuple3<CompletionStage<Integer>, CompletionStage<Integer>, CompletionStage<Integer>>
        asyncResult =
            RunnableGraph.fromGraph(
                    GraphDSL.create3(
                        countSink.async(),
                        minSink.async(),
                        maxSink.async(),
                        Tuple3::create,
                        (builder, countS, minS, maxS) -> {
                          final UniformFanOutShape<Integer, Integer> broadcast =
                              builder.add(Broadcast.create(3));
                          builder.from(builder.add(source)).viaFanOut(broadcast);
                          builder.from(broadcast.out(0)).to(countS);
                          builder.from(broadcast.out(1)).to(minS);
                          builder.from(broadcast.out(2)).to(maxS);
                          return ClosedShape.getInstance();
                        }))
                .run(system);
    // #broadcast-async
    assertAggregates(asyncResult);
  }

  private static void assertAggregates(
      Tuple3<CompletionStage<Integer>, CompletionStage<Integer>, CompletionStage<Integer>> result)
      throws Exception {
    assertEquals(10, result.t1().toCompletableFuture().get(5, TimeUnit.SECONDS));
    assertEquals(1, result.t2().toCompletableFuture().get(5, TimeUnit.SECONDS));
    assertEquals(10, result.t3().toCompletableFuture().get(5, TimeUnit.SECONDS));
  }
}
