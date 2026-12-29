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

package jdocs.stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import jdocs.AbstractJavaTest;
import org.apache.pekko.NotUsed;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.japi.function.Creator;
import org.apache.pekko.japi.function.Function;
import org.apache.pekko.japi.pf.PFBuilder;
import org.apache.pekko.stream.ActorAttributes;
import org.apache.pekko.stream.Supervision;
import org.apache.pekko.stream.TooManySubstreamsOpenException;
import org.apache.pekko.stream.javadsl.*;
import org.apache.pekko.testkit.javadsl.TestKit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

public class FlowErrorDocTest extends AbstractJavaTest {

  private static ActorSystem system;

  @BeforeAll
  public static void setup() {
    system = ActorSystem.create("FlowDocTest");
  }

  @AfterAll
  public static void tearDown() {
    TestKit.shutdownActorSystem(system);
    system = null;
  }

  @Test
  public void demonstrateFailStream() {
    Assertions.assertThrows(
        ExecutionException.class,
        () -> {
          // #stop
          final Source<Integer, NotUsed> source =
              Source.from(List.of(0, 1, 2, 3, 4, 5)).map(elem -> 100 / elem);
          final Sink<Integer, CompletionStage<Integer>> fold =
              Sink.<Integer, Integer>fold(0, (acc, elem) -> acc + elem);
          final CompletionStage<Integer> result = source.runWith(fold, system);
          // division by zero will fail the stream and the
          // result here will be a CompletionStage failed with ArithmeticException
          // #stop

          result.toCompletableFuture().get(3, TimeUnit.SECONDS);
        });
  }

  @Test
  public void demonstrateResumeStream() throws Exception {
    // #resume
    final Function<Throwable, Supervision.Directive> decider =
        exc -> {
          if (exc instanceof ArithmeticException) return Supervision.resume();
          else return Supervision.stop();
        };
    final Source<Integer, NotUsed> source =
        Source.from(List.of(0, 1, 2, 3, 4, 5))
            .map(elem -> 100 / elem)
            .withAttributes(ActorAttributes.withSupervisionStrategy(decider));
    final Sink<Integer, CompletionStage<Integer>> fold = Sink.fold(0, (acc, elem) -> acc + elem);

    final RunnableGraph<CompletionStage<Integer>> runnableGraph = source.toMat(fold, Keep.right());

    final RunnableGraph<CompletionStage<Integer>> withCustomSupervision =
        runnableGraph.withAttributes(ActorAttributes.withSupervisionStrategy(decider));

    final CompletionStage<Integer> result = withCustomSupervision.run(system);
    // the element causing division by zero will be dropped
    // result here will be a CompletionStage completed with 228
    // #resume

    assertEquals(Integer.valueOf(228), result.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void resumeOnlyAtTheGroupBySubstreamLimit() throws Exception {
    // #groupBy-limit
    Function<Throwable, Supervision.Directive> decider =
        error ->
            error instanceof TooManySubstreamsOpenException
                ? Supervision.resume()
                : Supervision.stop();

    var result =
        Source.from(List.of("A1", "B1", "A2"))
            .groupBy(1, value -> value.charAt(0))
            .mergeSubstreams()
            .withAttributes(ActorAttributes.withSupervisionStrategy(decider))
            .runWith(Sink.seq(), system);
    // #groupBy-limit

    assertEquals(List.of("A1", "A2"), result.toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(Supervision.stop(), decider.apply(new IllegalArgumentException("invalid key")));
  }

  @Test
  public void demonstrateResumeSectionStream() throws Exception {
    // #resume-section
    final Function<Throwable, Supervision.Directive> decider =
        exc -> {
          if (exc instanceof ArithmeticException) return Supervision.resume();
          else return Supervision.stop();
        };
    final Flow<Integer, Integer, NotUsed> flow =
        Flow.of(Integer.class)
            .filter(elem -> 100 / elem < 50)
            .map(elem -> 100 / (5 - elem))
            .withAttributes(ActorAttributes.withSupervisionStrategy(decider));
    final Source<Integer, NotUsed> source = Source.from(List.of(0, 1, 2, 3, 4, 5)).via(flow);
    final Sink<Integer, CompletionStage<Integer>> fold =
        Sink.<Integer, Integer>fold(0, (acc, elem) -> acc + elem);
    final CompletionStage<Integer> result = source.runWith(fold, system);
    // the elements causing division by zero will be dropped
    // result here will be a Future completed with 150
    // #resume-section

    assertEquals(Integer.valueOf(150), result.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void demonstrateRestartSectionStream() throws Exception {
    // #restart-section
    final Function<Throwable, Supervision.Directive> decider =
        exc -> {
          if (exc instanceof IllegalArgumentException) return Supervision.restart();
          else return Supervision.stop();
        };
    final Flow<Integer, Integer, NotUsed> flow =
        Flow.of(Integer.class)
            .scan(
                0,
                (acc, elem) -> {
                  if (elem < 0) throw new IllegalArgumentException("negative not allowed");
                  else return acc + elem;
                })
            .withAttributes(ActorAttributes.withSupervisionStrategy(decider));
    final Source<Integer, NotUsed> source = Source.from(List.of(1, 3, -1, 5, 7)).via(flow);
    final CompletionStage<List<Integer>> result =
        source.grouped(1000).runWith(Sink.<List<Integer>>head(), system);
    // the negative element cause the scan stage to be restarted,
    // i.e. start from 0 again
    // result here will be a Future completed with List(0, 1, 4, 0, 5, 12)
    // #restart-section

    assertEquals(List.of(0, 1, 4, 0, 5, 12), result.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void demonstrateRecover() {
    // #recover
    Source.from(List.of(0, 1, 2, 3, 4, 5, 6))
        .map(
            n -> {
              // assuming `4` and `5` are unexpected values that could throw exception
              if (List.of(4, 5).contains(n))
                throw new RuntimeException("Boom! Bad value found: %s".formatted(n));
              else return n.toString();
            })
        .recover(
            PFBuilder.<Throwable, String>create()
                .match(RuntimeException.class, Throwable::getMessage)
                .build())
        .runForeach(System.out::println, system);
    // #recover

    /*
    Output:
    //#recover-output
    0
    1
    2
    3                         // last element before failure
    Boom! Bad value found: 4  // first element on failure
    //#recover-output
    */
  }

  @Test
  public void demonstrateRecoverWithRetries() throws Exception {
    // #recoverWithRetries
    Source<String, NotUsed> input =
        Source.from(List.of(0, 1, 2, 3, 4, 5, 6))
            .map(
                n -> {
                  if (n < 5) return n.toString();
                  else throw new RuntimeException("Boom!");
                });
    Source<String, NotUsed> planB = Source.from(List.of("five", "six", "seven", "eight"));

    CompletionStage<List<String>> result =
        input
            .recoverWithRetries(
                1, // max attempts
                PFBuilder.<Throwable, Source<String, NotUsed>>create()
                    .match(RuntimeException.class, ex -> planB)
                    .build())
            .runWith(Sink.seq(), system);
    // #recoverWithRetries

    // #recoverWithRetries-creator
    CompletionStage<List<String>> resultWithCreator =
        input
            .recoverWithRetries(
                1,
                RuntimeException.class,
                () -> Source.from(List.of("five", "six", "seven", "eight")))
            .runWith(Sink.seq(), system);
    // #recoverWithRetries-creator

    List<String> expected = List.of("0", "1", "2", "3", "4", "five", "six", "seven", "eight");
    assertEquals(expected, result.toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(expected, resultWithCreator.toCompletableFuture().get(3, TimeUnit.SECONDS));

    /*
    Output:
    //#recoverWithRetries-output
    0
    1
    2
    3
    4
    five
    six
    seven
    eight
    //#recoverWithRetries-output
     */
  }

  @Test
  public void recoverOnlyMatchingFailuresWithinTheAttemptLimit() {
    var original = new IllegalArgumentException("original");
    var replacement = new IllegalArgumentException("replacement");
    var calls = new AtomicInteger();
    Source<String, NotUsed> source = Source.failed(original);
    Creator<Source<String, NotUsed>> fallback =
        () -> {
          calls.incrementAndGet();
          return Source.failed(replacement);
        };

    Assertions.assertSame(
        original, failureOf(source.recoverWithRetries(1, IllegalStateException.class, fallback)));
    assertEquals(0, calls.get());

    Assertions.assertSame(
        original, failureOf(source.recoverWithRetries(0, RuntimeException.class, fallback)));
    assertEquals(0, calls.get());

    Assertions.assertSame(
        replacement, failureOf(source.recoverWithRetries(1, RuntimeException.class, fallback)));
    assertEquals(1, calls.get());
  }

  private static Throwable failureOf(Source<String, NotUsed> source) {
    CompletionStage<List<String>> result = source.runWith(Sink.seq(), system);
    return Assertions.assertThrows(
            ExecutionException.class, () -> result.toCompletableFuture().get(3, TimeUnit.SECONDS))
        .getCause();
  }
}
