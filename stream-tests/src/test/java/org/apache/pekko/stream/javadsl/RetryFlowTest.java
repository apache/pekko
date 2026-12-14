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

import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.pekko.NotUsed;
import org.apache.pekko.japi.Pair;
import org.apache.pekko.stream.StreamTestJupiter;
import org.apache.pekko.stream.testkit.TestPublisher;
import org.apache.pekko.stream.testkit.TestSubscriber;
import org.apache.pekko.stream.testkit.javadsl.TestSink;
import org.apache.pekko.stream.testkit.javadsl.TestSource;
import org.apache.pekko.testkit.PekkoJUnitJupiterActorSystemResource;
import org.apache.pekko.testkit.PekkoSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import scala.util.Failure;
import scala.util.Success;
import scala.util.Try;

public class RetryFlowTest extends StreamTestJupiter {
  public RetryFlowTest() {
    super(actorSystemResource);
  }

  @RegisterExtension
  static PekkoJUnitJupiterActorSystemResource actorSystemResource =
      new PekkoJUnitJupiterActorSystemResource("RetryFlowTest", PekkoSpec.testConf());

  public static
  // #withBackoff-signature
  <In, Out, Mat> Flow<In, Out, Mat> withBackoff(
      Duration minBackoff,
      Duration maxBackoff,
      double randomFactor,
      int maxRetries,
      Flow<In, Out, Mat> flow,
      org.apache.pekko.japi.function.Function2<In, Out, Optional<In>> decideRetry)
        // #withBackoff-signature
      {
    return RetryFlow.<In, Out, Mat>withBackoff(
        minBackoff, maxBackoff, randomFactor, maxRetries, flow, decideRetry);
  }

  public static
  // #signature
  <In, InCtx, Out, OutCtx, Mat> FlowWithContext<In, InCtx, Out, OutCtx, Mat> withBackoffAndContext(
      Duration minBackoff,
      Duration maxBackoff,
      double randomFactor,
      int maxRetries,
      FlowWithContext<In, InCtx, Out, OutCtx, Mat> flow,
      org.apache.pekko.japi.function.Function2<
              Pair<In, InCtx>, Pair<Out, OutCtx>, Optional<Pair<In, InCtx>>>
          decideRetry)
        // #signature
      {
    return RetryFlow.<In, InCtx, Out, OutCtx, Mat>withBackoffAndContext(
        minBackoff, maxBackoff, randomFactor, maxRetries, flow, decideRetry);
  }

  @Test
  public void withBackoffShouldLetTheDeciderStopRetriesForANegativeLimit() {
    final Flow<Integer, Integer, NotUsed> flow = Flow.of(Integer.class).map(i -> i + 1);
    final Flow<Integer, Integer, NotUsed> retryFlow =
        RetryFlow.withBackoff(
            Duration.ofMillis(1),
            Duration.ofSeconds(1),
            0d,
            -1,
            flow,
            (in, out) -> out < 10 ? Optional.of(out) : Optional.empty());

    final TestSubscriber.Probe<Integer> sink =
        Source.single(7).via(retryFlow).runWith(TestSink.create(system), system);
    sink.request(2);
    sink.expectNext(10);
    sink.expectComplete();
  }

  @Test
  public void withBackoffAndContextShouldLetTheDeciderStopRetriesForANegativeLimit() {
    final FlowWithContext<Integer, String, Integer, String, NotUsed> flow =
        FlowWithContext.<Integer, String>create().map(i -> i + 1);
    final FlowWithContext<Integer, String, Integer, String, NotUsed> retryFlow =
        RetryFlow.withBackoffAndContext(
            Duration.ofMillis(1),
            Duration.ofSeconds(1),
            0d,
            -2,
            flow,
            (in, out) -> out.first() < 11 ? Optional.of(out) : Optional.empty());

    final TestSubscriber.Probe<Pair<Integer, String>> sink =
        Source.single(Pair.create(7, "order"))
            .via(retryFlow)
            .runWith(TestSink.create(system), system);
    sink.request(2);
    sink.expectNext(Pair.create(11, "order"));
    sink.expectComplete();
  }

  @Test
  public void withBackoffShouldRetry() {
    final Duration minBackoff = Duration.ofMillis(10);
    final Duration maxBackoff = Duration.ofSeconds(5);
    final double randomFactor = 0d;
    final int maxRetries = 3;

    // #withBackoff-demo
    Flow<Integer, Integer, NotUsed> flow = // ...
        // the wrapped flow
        // #withBackoff-demo
        Flow.fromFunction(in -> in / 2);

    // #withBackoff-demo

    Flow<Integer, Integer, NotUsed> retryFlow =
        RetryFlow.withBackoff(
            minBackoff,
            maxBackoff,
            randomFactor,
            maxRetries,
            flow,
            (in, out) -> {
              if (out > 0) return Optional.of(out);
              else return Optional.empty();
            });
    // #withBackoff-demo

    final Pair<TestPublisher.Probe<Integer>, TestSubscriber.Probe<Integer>> probes =
        TestSource.<Integer>create(system)
            .via(retryFlow)
            .toMat(TestSink.create(system), Keep.both())
            .run(system);

    final TestPublisher.Probe<Integer> source = probes.first();
    final TestSubscriber.Probe<Integer> sink = probes.second();

    sink.request(4);

    source.sendNext(5);
    assertEquals(0, sink.expectNext().intValue());

    source.sendComplete();
    sink.expectComplete();
  }

  @Test
  public void withBackoffShouldEmitTheLastResultWhenTheFlowStops() {
    final Flow<Integer, Integer, NotUsed> retryFlow =
        RetryFlow.withBackoff(
            Duration.ZERO,
            Duration.ofSeconds(1),
            0d,
            1,
            Flow.<Integer>create().take(1),
            (in, out) -> Optional.of(in + 1));

    final Pair<TestPublisher.Probe<Integer>, TestSubscriber.Probe<Integer>> probes =
        TestSource.<Integer>create(system)
            .via(retryFlow)
            .toMat(TestSink.create(system), Keep.both())
            .run(system);

    final TestPublisher.Probe<Integer> source = probes.first();
    final TestSubscriber.Probe<Integer> sink = probes.second();

    sink.request(1);
    source.sendNext(10);
    assertEquals(10, sink.expectNext().intValue());
    sink.expectComplete();
    source.expectCancellation();
  }

  @Test
  public void withBackoffAndContextShouldRetry() {
    final Duration minBackoff = Duration.ofMillis(10);
    final Duration maxBackoff = Duration.ofSeconds(5);
    final double randomFactor = 0d;
    final int maxRetries = 3;

    class SomeContext {}

    // #retry-success
    FlowWithContext<Integer, SomeContext, Integer, SomeContext, NotUsed> flow = // ...
        // the wrapped flow
        // #retry-success
        FlowWithContext.fromPairs(
            Flow.fromFunction(
                in -> {
                  final Integer request = in.first();
                  return Pair.create(request / 2, in.second());
                }));

    // #retry-success

    FlowWithContext<Integer, SomeContext, Integer, SomeContext, NotUsed> retryFlow =
        RetryFlow.withBackoffAndContext(
            minBackoff,
            maxBackoff,
            randomFactor,
            maxRetries,
            flow,
            (in, out) -> {
              Integer value = out.first();
              SomeContext context = out.second();
              if (value > 0) {
                return Optional.of(Pair.create(value, context));
              } else {
                return Optional.empty();
              }
            });
    // #retry-success

    final Pair<TestPublisher.Probe<Integer>, TestSubscriber.Probe<Pair<Integer, SomeContext>>>
        probes =
            TestSource.<Integer>create(system)
                .map(i -> Pair.create(i, new SomeContext()))
                .via(retryFlow)
                .toMat(TestSink.create(system), Keep.both())
                .run(system);

    final TestPublisher.Probe<Integer> source = probes.first();
    final TestSubscriber.Probe<Pair<Integer, SomeContext>> sink = probes.second();

    sink.request(4);

    source.sendNext(5);
    assertEquals(0, sink.expectNext().first().intValue());

    source.sendComplete();
    sink.expectComplete();
  }

  // #lookup-outcome
  sealed interface LookupResult {}

  record Found(String value) implements LookupResult {}

  record TimedOut(TimeoutException cause) implements LookupResult {}

  // #lookup-outcome

  private final class ScriptedLookup {
    private final Iterator<CompletionStage<String>> remaining;
    final List<String> calls = new CopyOnWriteArrayList<>();
    final AtomicInteger decisions = new AtomicInteger();

    ScriptedLookup(List<CompletionStage<String>> replies) {
      remaining = replies.iterator();
    }

    private CompletionStage<String> lookup(String key) {
      calls.add(key);
      return remaining.next();
    }

    TestSubscriber.Probe<LookupResult> run(String... keys) {
      // #async-lookup
      Flow<String, LookupResult, NotUsed> attempt =
          Flow.of(String.class)
              .mapAsync(
                  1,
                  key ->
                      lookup(key)
                          .handle(
                              (value, error) -> {
                                if (error == null) return new Found(value);
                                Throwable cause =
                                    error instanceof CompletionException ? error.getCause() : error;
                                if (cause instanceof TimeoutException timeout)
                                  return new TimedOut(timeout);
                                throw new CompletionException(error);
                              }));

      Flow<String, LookupResult, NotUsed> retrying =
          RetryFlow.withBackoff(
              Duration.ofMillis(10),
              Duration.ofSeconds(1),
              0d,
              1,
              attempt,
              (key, result) -> {
                // #async-lookup
                decisions.incrementAndGet();
                // #async-lookup
                return result instanceof TimedOut ? Optional.of(key) : Optional.empty();
              });
      // #async-lookup

      return Source.from(List.of(keys)).via(retrying).runWith(TestSink.create(system), system);
    }
  }

  @Test
  public void retryTimedOutLookupBeforeProcessingNextKey() {
    ScriptedLookup script =
        new ScriptedLookup(
            List.of(
                CompletableFuture.failedFuture(
                    new CompletionException(new TimeoutException("first"))),
                CompletableFuture.completedFuture("alpha"),
                CompletableFuture.completedFuture("beta")));

    script
        .run("A", "B")
        .request(2)
        .expectNext(new Found("alpha"))
        .expectNext(new Found("beta"))
        .expectComplete();
    assertEquals(List.of("A", "A", "B"), script.calls);
    assertEquals(2, script.decisions.get());
  }

  @Test
  public void emitLastLookupTimeoutWhenRetryBudgetIsExhausted() {
    TimeoutException last = new TimeoutException("second");
    ScriptedLookup script =
        new ScriptedLookup(
            List.of(
                CompletableFuture.failedFuture(new TimeoutException("first")),
                CompletableFuture.failedFuture(last)));

    script.run("A").request(1).expectNext(new TimedOut(last)).expectComplete();
    assertEquals(List.of("A", "A"), script.calls);
    assertEquals(1, script.decisions.get());
  }

  @Test
  public void failOnUnexpectedLookupErrorWithoutAskingForRetry() {
    IllegalArgumentException cause = new IllegalArgumentException("invalid key");
    ScriptedLookup script = new ScriptedLookup(List.of(CompletableFuture.failedFuture(cause)));

    Throwable error = script.run("A").request(1).expectError();
    while (error != cause && error.getCause() != null) error = error.getCause();
    assertEquals(cause, error);
    assertEquals(List.of("A"), script.calls);
    assertEquals(0, script.decisions.get());
  }

  @Test
  public void retryFailedResponses() {
    final Duration minBackoff = Duration.ofMillis(10);
    final Duration maxBackoff = Duration.ofSeconds(5);
    final double randomFactor = 0d;
    final int maxRetries = 3;
    final FlowWithContext<Integer, Integer, Try<Integer>, Integer, NotUsed> failEvenValuesFlow =
        FlowWithContext.fromPairs(
            Flow.fromFunction(
                in -> {
                  final Integer request = in.first();
                  if (request % 2 == 0)
                    return Pair.create(Failure.apply(new Error("Failed response")), in.second());
                  else return Pair.create(Success.apply(request), in.second());
                }));

    final FlowWithContext<Integer, Integer, Try<Integer>, Integer, NotUsed> retryFlow =
        RetryFlow.withBackoffAndContext(
            minBackoff,
            maxBackoff,
            randomFactor,
            maxRetries,
            failEvenValuesFlow,
            (in, out) -> {
              if (out.first().isFailure()) {
                return Optional.of(Pair.create(in.first() + 1, out.second()));
              } else {
                return Optional.empty();
              }
            });

    final Pair<TestPublisher.Probe<Integer>, TestSubscriber.Probe<Pair<Try<Integer>, Integer>>>
        probes =
            TestSource.<Integer>create(system)
                .map(i -> Pair.create(i, i))
                .via(retryFlow)
                .toMat(TestSink.create(system), Keep.both())
                .run(system);

    final TestPublisher.Probe<Integer> source = probes.first();
    final TestSubscriber.Probe<Pair<Try<Integer>, Integer>> sink = probes.second();

    sink.request(1);
    source.sendNext(8);

    Pair<Try<Integer>, Integer> response = sink.expectNext();
    assertEquals(9, response.first().get().intValue());
    assertEquals(8, response.second().intValue());

    source.sendComplete();
    sink.expectComplete();
  }

  @Test
  public void supportFlowWithContext() {
    final Duration minBackoff = Duration.ofMillis(10);
    final Duration maxBackoff = Duration.ofSeconds(5);
    final double randomFactor = 0d;
    final int maxRetries = 5;
    final FlowWithContext<Integer, Integer, Try<Integer>, Integer, NotUsed> flow =
        Flow.<Integer>create()
            .<Integer, Integer, Integer>asFlowWithContext((el, ctx) -> el, ctx -> ctx)
            .map(
                i -> {
                  if (i > 0) return Failure.apply(new RuntimeException("i is larger than 0"));
                  else return Success.apply(i);
                });

    final Pair<TestPublisher.Probe<Integer>, TestSubscriber.Probe<Pair<Try<Integer>, Integer>>>
        probes =
            TestSource.<Integer>create(system)
                .asSourceWithContext(ctx -> ctx)
                .via(
                    RetryFlow.withBackoffAndContext(
                        minBackoff,
                        maxBackoff,
                        randomFactor,
                        maxRetries,
                        flow,
                        (in, out) -> {
                          if (out.first().isFailure()) {
                            if (out.second() > 0) {
                              return Optional.of(Pair.create(out.second() / 2, out.second() / 2));
                            }
                          }
                          return Optional.empty();
                        }))
                .toMat(TestSink.create(system), Keep.both())
                .run(system);

    final TestPublisher.Probe<Integer> source = probes.first();
    final TestSubscriber.Probe<Pair<Try<Integer>, Integer>> sink = probes.second();

    sink.request(1);
    source.sendNext(8);

    Pair<Try<Integer>, Integer> response = sink.expectNext();
    assertEquals(0, response.first().get().intValue());
    assertEquals(0, response.second().intValue());

    source.sendComplete();
    sink.expectComplete();
  }
}
