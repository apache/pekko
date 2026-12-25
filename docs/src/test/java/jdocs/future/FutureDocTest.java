/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package jdocs.future;

import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.dispatch.CompletionStages;
import org.apache.pekko.pattern.Patterns;
import org.apache.pekko.testkit.PekkoJUnitJupiterActorSystemResource;
import org.apache.pekko.testkit.PekkoSpec;
import jdocs.AbstractJavaTest;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;

import static org.apache.pekko.actor.typed.javadsl.Adapter.toTyped;
// #imports

// #imports
import static java.util.concurrent.TimeUnit.SECONDS;

public class FutureDocTest extends AbstractJavaTest {

  @RegisterExtension
  static PekkoJUnitJupiterActorSystemResource actorSystemResource =
      new PekkoJUnitJupiterActorSystemResource("FutureDocTest", PekkoSpec.testConf());

  private final ActorSystem<Void> system = toTyped(actorSystemResource.getSystem());

  @Test
  @SuppressWarnings("deprecation")
  public void useAfter() {
    Assertions.assertThrows(
        IllegalStateException.class,
        () -> {
          // #after
          CompletionStage<String> failWithException =
              CompletableFuture.supplyAsync(
                  () -> {
                    throw new IllegalStateException("OHNOES1");
                  });
          CompletionStage<String> delayed =
              Patterns.after(Duration.ofMillis(200), system, () -> failWithException);
          // #after
          CompletionStage<String> future =
              CompletableFuture.supplyAsync(
                  () -> {
                    try {
                      Thread.sleep(1000);
                    } catch (Throwable ex) {
                      // ignore
                    }
                    return "foo";
                  });
          CompletionStage<String> result =
              CompletionStages.firstCompletedOf(List.of(future, delayed));
          try {
            result.toCompletableFuture().get(2, SECONDS);
          } catch (Throwable ex) {
            throw (Exception) ex.getCause();
          }
        });
  }

  @Test
  public void useRetry() throws Exception {
    // #retry-basic
    Callable<CompletionStage<String>> attempt = () -> CompletableFuture.completedFuture("test");

    CompletionStage<String> retriedFuture =
        Patterns.retry(attempt, 3, java.time.Duration.ofMillis(200), system);
    // #retry-basic

    Assertions.assertEquals("test", retriedFuture.toCompletableFuture().get(2, SECONDS));
  }

  @Test
  public void useRetryWithPredicate() throws Exception {
    // #retry-result
    AtomicInteger calls = new AtomicInteger();
    Callable<CompletionStage<String>> lookup =
        () -> CompletableFuture.completedFuture(calls.incrementAndGet() == 1 ? "pending" : "ready");

    CompletionStage<String> status =
        Patterns.retry(
            lookup,
            (result, error) -> error == null && "pending".equals(result),
            3,
            java.time.Duration.ZERO,
            system);
    // #retry-result

    Assertions.assertEquals("ready", status.toCompletableFuture().get(2, SECONDS));
    Assertions.assertEquals(2, calls.get());
  }

  @Test
  public void useRetryWithPredicateWithIntFunction() throws Exception {
    // #retry-delay
    Callable<CompletionStage<String>> request = () -> CompletableFuture.completedFuture("test");

    CompletionStage<String> withDelay =
        Patterns.retry(
            request,
            (notUsed, e) -> e != null,
            3,
            current -> Optional.of(java.time.Duration.ofMillis(200)),
            system.classicSystem().scheduler(),
            system.executionContext());
    // #retry-delay

    Assertions.assertEquals("test", withDelay.toCompletableFuture().get(2, SECONDS));
  }
}
