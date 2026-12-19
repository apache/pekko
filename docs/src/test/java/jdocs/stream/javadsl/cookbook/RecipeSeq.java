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

package jdocs.stream.javadsl.cookbook;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;
import org.apache.pekko.testkit.javadsl.TestKit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

public class RecipeSeq extends RecipeTest {
  static ActorSystem system;

  @BeforeAll
  public static void setup() {
    system = ActorSystem.create("RecipeLoggingElements");
  }

  @AfterAll
  public static void tearDown() {
    TestKit.shutdownActorSystem(system);
    system = null;
  }

  @Test
  public void drainSourceToList() throws Exception {
    // #collect-all
    final CompletionStage<List<String>> all =
        Source.from(List.of("a", "b", "c")).runWith(Sink.seq(), system);
    // #collect-all
    assertEquals(List.of("a", "b", "c"), all.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void drainSourceToListWithTake() throws Exception {
    // #collect-bounded
    final CompletionStage<List<String>> prefix =
        Source.from(List.of("a", "b", "c")).take(2).runWith(Sink.seq(), system);
    // #collect-bounded
    assertEquals(List.of("a", "b"), prefix.toCompletableFuture().get(1, TimeUnit.SECONDS));
  }

  @Test
  public void drainSourceToListWithLimit() throws Exception {
    // #collect-bounded
    final CompletionStage<List<String>> limited =
        Source.from(List.of("a", "b", "c")).limit(3L).runWith(Sink.seq(), system);
    // #collect-bounded
    assertEquals(List.of("a", "b", "c"), limited.toCompletableFuture().get(1, TimeUnit.SECONDS));
  }
}
