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

package org.apache.pekko.pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.typesafe.config.ConfigFactory;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import org.apache.pekko.actor.*;
import org.apache.pekko.testkit.PekkoJUnitJupiterActorSystemResource;
import org.apache.pekko.testkit.PekkoSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import scala.concurrent.Await;
import scala.jdk.javaapi.DurationConverters;
import scala.jdk.javaapi.FutureConverters;

public class CircuitBreakerTest {

  @RegisterExtension
  static PekkoJUnitJupiterActorSystemResource actorSystemResource =
      new PekkoJUnitJupiterActorSystemResource(
          "JavaAPI",
          ConfigFactory.parseString(
                  "pekko.circuit-breaker.identified {\n"
                      + "  max-failures = 1\n"
                      + "  call-timeout = 100 ms\n"
                      + "  reset-timeout = 200 ms\n"
                      + "}\n")
              .withFallback(PekkoSpec.testConf()));

  private final ActorSystem system = actorSystemResource.getSystem();

  @Test
  public void useCircuitBreakerWithCompletableFuture() throws Exception {
    final Duration fiveSeconds = Duration.ofSeconds(5);
    final Duration fiveHundredMillis = Duration.ofMillis(500);
    final CircuitBreaker breaker =
        new CircuitBreaker(
            system.dispatcher(), system.scheduler(), 1, fiveSeconds, fiveHundredMillis);

    final CompletableFuture<String> f = new CompletableFuture<>();
    f.complete("hello");
    final CompletionStage<String> res = breaker.callWithCircuitBreakerCS(() -> f);
    assertEquals(
        "hello",
        Await.result(FutureConverters.asScala(res), DurationConverters.toScala(fiveSeconds)));
  }

  @Test
  public void useCircuitBreakerWithCompletableFutureAndCustomDefineFailure() throws Exception {
    final Duration fiveSeconds = Duration.ofSeconds(5);
    final Duration fiveHundredMillis = Duration.ofMillis(500);
    final CircuitBreaker breaker =
        new CircuitBreaker(
            system.dispatcher(), system.scheduler(), 1, fiveSeconds, fiveHundredMillis);

    final BiFunction<Optional<String>, Optional<Throwable>, java.lang.Boolean> fn =
        (result, err) -> (result.isPresent() && result.get().equals("hello"));

    final CompletableFuture<String> f = new CompletableFuture<>();
    f.complete("hello");
    final CompletionStage<String> res = breaker.callWithCircuitBreakerCS(() -> f, fn);
    assertEquals(
        "hello",
        Await.result(FutureConverters.asScala(res), DurationConverters.toScala(fiveSeconds)));
    assertEquals(1, breaker.currentFailureCount());
  }

  @Test
  public void customFailurePredicateAcceptsSuccessfulNull() throws Exception {
    final CircuitBreaker breaker =
        new CircuitBreaker(
            system.dispatcher(), system.scheduler(), 1, Duration.ofSeconds(5), Duration.ofMillis(500));
    final AtomicBoolean checked = new AtomicBoolean(false);
    final BiFunction<Optional<Void>, Optional<Throwable>, Boolean> fn =
        (result, error) -> {
          assertTrue(result.isEmpty());
          assertTrue(error.isEmpty());
          checked.set(true);
          return false;
        };

    final CompletionStage<Void> result =
        breaker.callWithCircuitBreakerCS(() -> CompletableFuture.completedFuture(null), fn);
    assertNull(result.toCompletableFuture().get(5, TimeUnit.SECONDS));
    assertTrue(checked.get());
  }

  @Test
  public void lookupNamedCircuitBreakerWithClassicProviderAndExtendedSystem() {
    final ClassicActorSystemProvider provider = system;
    final ExtendedActorSystem extendedSystem = (ExtendedActorSystem) system;

    final CircuitBreaker fromClassic = CircuitBreaker.lookup("identified", system);
    final CircuitBreaker fromProvider = CircuitBreaker.lookup("identified", provider);
    @SuppressWarnings("deprecation")
    final CircuitBreaker fromExtended = CircuitBreaker.lookup("identified", extendedSystem);

    assertSame(fromClassic, fromProvider);
    assertSame(fromClassic, fromExtended);
    assertEquals(Duration.ofMillis(200), DurationConverters.toJava(fromClassic.resetTimeout()));
  }
}
