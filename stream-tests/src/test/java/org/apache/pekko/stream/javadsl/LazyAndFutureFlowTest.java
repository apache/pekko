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

package org.apache.pekko.stream.javadsl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.apache.pekko.stream.NeverMaterializedException;
import org.apache.pekko.stream.StreamTestJupiter;
import org.apache.pekko.testkit.PekkoJUnitJupiterActorSystemResource;
import org.apache.pekko.testkit.PekkoSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

public class LazyAndFutureFlowTest extends StreamTestJupiter {

  @RegisterExtension
  static PekkoJUnitJupiterActorSystemResource actorSystemResource =
      new PekkoJUnitJupiterActorSystemResource("LazyAndFutureFlowTest", PekkoSpec.testConf());

  public LazyAndFutureFlowTest() {
    super(actorSystemResource);
  }

  @Test
  public void completionStageFlow() throws Exception {
    CompletionStage<List<String>> result =
        Source.single("one")
            .via(
                Flow.completionStageFlow(
                    CompletableFuture.completedFuture(Flow.fromFunction(str -> str))))
            .runWith(Sink.seq(), system);

    assertEquals(List.of("one"), result.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void completionStageFlowCanRecoverAnUpstreamFailure() throws Exception {
    final var inputError = new IllegalArgumentException("input");
    final var gate = new CompletableFuture<Flow<Integer, Integer, String>>();
    final var result =
        Source.<Integer>failed(inputError)
            .viaMat(Flow.completionStageFlow(gate), Keep.right())
            .toMat(Sink.seq(), Keep.both())
            .run(system);

    gate.complete(
        Flow.of(Integer.class)
            .recover(IllegalArgumentException.class, 99)
            .mapMaterializedValue(ignored -> "loaded"));

    assertEquals("loaded", result.first().toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(List.of(99), result.second().toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void completionStageFlowFailsWhenTheSuppliedStageFails() {
    final var loadError = new IllegalStateException("loading the flow");
    final var gate = new CompletableFuture<Flow<Integer, Integer, String>>();
    final var result =
        Source.single(42)
            .viaMat(Flow.completionStageFlow(gate), Keep.right())
            .toMat(Sink.seq(), Keep.both())
            .run(system);

    gate.completeExceptionally(loadError);

    final var materialization =
        assertThrows(
            ExecutionException.class,
            () -> result.first().toCompletableFuture().get(3, TimeUnit.SECONDS));
    final var failure =
        assertInstanceOf(NeverMaterializedException.class, materialization.getCause());
    assertSame(loadError, failure.getCause());
    final var downstream =
        assertThrows(
            ExecutionException.class,
            () -> result.second().toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertSame(loadError, downstream.getCause());
  }

  @Test
  public void lazyFlow() throws Exception {
    CompletionStage<List<String>> result =
        Source.single("one")
            .via(Flow.lazyFlow(() -> Flow.fromFunction(str -> str)))
            .runWith(Sink.seq(), system);

    assertEquals(List.of("one"), result.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void lazyCompletionStageFlow() throws Exception {
    CompletionStage<List<String>> result =
        Source.single("one")
            .via(
                Flow.lazyCompletionStageFlow(
                    () -> CompletableFuture.completedFuture(Flow.fromFunction(str -> str))))
            .runWith(Sink.seq(), system);

    assertEquals(List.of("one"), result.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }
}
