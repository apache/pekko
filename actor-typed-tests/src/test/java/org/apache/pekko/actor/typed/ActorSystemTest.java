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

package org.apache.pekko.actor.typed;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletionStage;
import org.apache.pekko.Done;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.junit.jupiter.api.Test;

public class ActorSystemTest {

  @Test
  public void testGetWhenTerminated() throws Exception {
    final ActorSystem<Void> system =
        ActorSystem.create(Behaviors.empty(), "GetWhenTerminatedSystem");
    system.terminate();
    final CompletionStage<Done> cs = system.getWhenTerminated();
    cs.toCompletableFuture().get(2, SECONDS);
  }

  @Test
  public void testGetWhenTerminatedBeforeClose() throws Exception {
    final CompletionStage<Done> terminated;
    try (ActorSystem<Void> system =
        ActorSystem.create(Behaviors.empty(), "GetWhenTerminatedBeforeClose")) {
      terminated = system.getWhenTerminated();
      assertFalse(terminated.toCompletableFuture().isDone());
    }
    assertEquals(Done.done(), terminated.toCompletableFuture().get(2, SECONDS));
  }

  @Test
  public void testTryWithResources() throws Exception {
    ActorSystem<Void> system = null;
    try (ActorSystem<Void> actorSystem =
        ActorSystem.create(Behaviors.empty(), "TryWithResourcesSystem")) {
      system = actorSystem;
    }
    final CompletionStage<Done> cs = system.getWhenTerminated();
    assertTrue(cs.toCompletableFuture().isDone());
  }
}
