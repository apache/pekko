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

package jdocs.stream.operators;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.TimeUnit;
import jdocs.AbstractJavaTest;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.testkit.javadsl.TestKit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

// #import
import java.util.List;
import java.util.concurrent.CompletionStage;
import org.apache.pekko.NotUsed;
import org.apache.pekko.japi.Pair;
import org.apache.pekko.stream.FlowShape;
import org.apache.pekko.stream.UniformFanInShape;
import org.apache.pekko.stream.UniformFanOutShape;
import org.apache.pekko.stream.javadsl.Flow;
import org.apache.pekko.stream.javadsl.GraphDSL;
import org.apache.pekko.stream.javadsl.MergeSequence;
import org.apache.pekko.stream.javadsl.Partition;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;

// #import

public class MergeSequenceDocExample extends AbstractJavaTest {

  private final ActorSystem system = ActorSystem.create("MergeSequenceDocExample");

  @AfterEach
  public void tearDown() {
    TestKit.shutdownActorSystem(system);
  }

  @Test
  public void mergeSequenceExample() throws Exception {
    // #merge-sequence
    Flow<Pair<String, Long>, Pair<String, Long>, NotUsed> processOrder =
        Flow.<Pair<String, Long>>create()
            .map(message -> Pair.create("processed:" + message.first(), message.second()));

    Flow<Pair<String, Long>, Pair<String, Long>, NotUsed> route =
        Flow.fromGraph(
            GraphDSL.create(
                builder -> {
                  UniformFanOutShape<Pair<String, Long>, Pair<String, Long>> partition =
                      builder.add(
                          Partition.create(
                              2, message -> message.first().startsWith("order-") ? 0 : 1));
                  UniformFanInShape<Pair<String, Long>, Pair<String, Long>> merge =
                      builder.add(MergeSequence.create(2, Pair::second));

                  builder.from(partition.out(0)).via(builder.add(processOrder)).viaFanIn(merge);
                  builder.from(partition.out(1)).viaFanIn(merge);
                  return FlowShape.of(partition.in(), merge.out());
                }));

    CompletionStage<List<String>> toAcknowledge =
        Source.from(List.of("order-7", "info-3", "order-2", "info-9"))
            .zipWithIndex()
            .via(route)
            .map(Pair::first)
            .runWith(Sink.seq(), system);
    // #merge-sequence
    assertEquals(
        List.of("processed:order-7", "info-3", "processed:order-2", "info-9"),
        toAcknowledge.toCompletableFuture().get(5, TimeUnit.SECONDS));
  }
}
