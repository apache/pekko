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

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.pekko.Done;
import org.apache.pekko.NotUsed;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.japi.pf.PFBuilder;
import org.apache.pekko.stream.BackpressureTimeoutException;
import org.apache.pekko.stream.javadsl.Keep;
import org.apache.pekko.stream.javadsl.Source;
import org.apache.pekko.stream.testkit.TestSubscriber;
import org.apache.pekko.stream.testkit.javadsl.TestSink;
import org.apache.pekko.testkit.javadsl.TestKit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

public class RecipeAdhocSourceTest extends RecipeTest {
  static ActorSystem system;
  Duration duration200mills = Duration.ofMillis(200);

  @BeforeAll
  public static void setup() {
    system = ActorSystem.create("RecipeAdhocSource");
  }

  @AfterAll
  public static void tearDown() {
    TestKit.shutdownActorSystem(system);
    system = null;
  }

  // #adhoc-source
  public <T> Source<T, ?> adhocSource(Source<T, ?> source, Duration timeout, int maxRetries) {
    return Source.lazySource(
        () ->
            source
                .backpressureTimeout(timeout)
                .recoverWithRetries(
                    maxRetries,
                    PFBuilder.<Throwable, Source<T, NotUsed>>create()
                        .match(
                            TimeoutException.class,
                            ex ->
                                Source.lazySource(() -> source.backpressureTimeout(timeout))
                                    .mapMaterializedValue(v -> NotUsed.getInstance()))
                        .build()));
  }

  // #adhoc-source

  @Test
  public void materializeEmptySourceOnlyOnDemand() {
    AtomicInteger starts = new AtomicInteger();
    Source<String, ?> source =
        Source.<String>empty().mapMaterializedValue(ignored -> starts.incrementAndGet());
    TestSubscriber.Probe<String> probe =
        adhocSource(source, duration200mills, 3).runWith(TestSink.create(system), system);

    probe.ensureSubscription();
    assertEquals(0, starts.get());
    probe.request(1).expectComplete();
    assertEquals(1, starts.get());
  }

  @Test
  public void materializeEachRunOnItsOwnDemand() {
    AtomicInteger starts = new AtomicInteger();
    Source<String, ?> source =
        Source.single("a").mapMaterializedValue(ignored -> starts.incrementAndGet());
    Source<String, ?> recipe = adhocSource(source, duration200mills, 3);
    TestSubscriber.Probe<String> first = recipe.runWith(TestSink.create(system), system);
    TestSubscriber.Probe<String> second = recipe.runWith(TestSink.create(system), system);

    first.ensureSubscription();
    second.ensureSubscription();
    assertEquals(0, starts.get());
    first.requestNext("a").expectComplete();
    assertEquals(1, starts.get());
    second.requestNext("a").expectComplete();
    assertEquals(2, starts.get());
  }

  @Test
  @Disabled
  public void shutdownStream() throws Exception {
    new TestKit(system) {
      {
        CompletableFuture<Done> shutdown = new CompletableFuture<>();
        TestSubscriber.Probe<String> probe =
            adhocSource(
                    Source.repeat("a")
                        .watchTermination(
                            (a, term) -> term.thenRun(() -> shutdown.complete(Done.getInstance()))),
                    duration200mills,
                    3)
                .toMat(TestSink.create(system), Keep.right())
                .run(system);

        probe.requestNext("a");
        Thread.sleep(300);
        shutdown.get(3, TimeUnit.SECONDS);
      }
    };
  }

  @Test
  @Disabled
  public void notShutDownStream() throws Exception {
    new TestKit(system) {
      {
        CompletableFuture<Done> shutdown = new CompletableFuture<>();
        TestSubscriber.Probe<String> probe =
            adhocSource(
                    Source.repeat("a")
                        .watchTermination(
                            (a, term) -> term.thenRun(() -> shutdown.complete(Done.getInstance()))),
                    duration200mills,
                    3)
                .toMat(TestSink.create(system), Keep.right())
                .run(system);

        probe.requestNext("a");
        Thread.sleep(100);
        probe.requestNext("a");
        Thread.sleep(100);
        probe.requestNext("a");
        Thread.sleep(100);
        probe.requestNext("a");
        Thread.sleep(100);
        probe.requestNext("a");
        Thread.sleep(100);

        assertEquals(false, shutdown.isDone());
      }
    };
  }

  @Test
  @Disabled
  public void restartUponDemand() throws Exception {
    new TestKit(system) {
      {
        CompletableFuture<Done> shutdown = new CompletableFuture<>();
        AtomicInteger startedCount = new AtomicInteger(0);

        Source<String, ?> source =
            Source.<String>empty()
                .mapMaterializedValue(x -> startedCount.incrementAndGet())
                .concat(Source.repeat("a"));

        TestSubscriber.Probe<String> probe =
            adhocSource(
                    source.watchTermination(
                        (a, term) -> term.thenRun(() -> shutdown.complete(Done.getInstance()))),
                    duration200mills,
                    3)
                .toMat(TestSink.create(system), Keep.right())
                .run(system);

        probe.requestNext("a");
        assertEquals(1, startedCount.get());
        Thread.sleep(200);
        shutdown.get(3, TimeUnit.SECONDS);
      }
    };
  }

  @Test
  @Disabled
  public void restartUptoMaxRetries() throws Exception {
    new TestKit(system) {
      {
        CompletableFuture<Done> shutdown = new CompletableFuture<>();
        AtomicInteger startedCount = new AtomicInteger(0);

        Source<String, ?> source =
            Source.<String>empty()
                .mapMaterializedValue(x -> startedCount.incrementAndGet())
                .concat(Source.repeat("a"));

        TestSubscriber.Probe<String> probe =
            adhocSource(
                    source.watchTermination(
                        (a, term) -> term.thenRun(() -> shutdown.complete(Done.getInstance()))),
                    duration200mills,
                    3)
                .toMat(TestSink.create(system), Keep.right())
                .run(system);

        probe.requestNext("a");
        assertEquals(1, startedCount.get());

        Thread.sleep(500);
        assertEquals(true, shutdown.isDone());

        Thread.sleep(500);
        probe.requestNext("a");
        assertEquals(2, startedCount.get());

        Thread.sleep(500);
        probe.requestNext("a");
        assertEquals(3, startedCount.get());

        Thread.sleep(500);
        probe.requestNext("a");
        assertEquals(4, startedCount.get()); // startCount == 4, which means "re"-tried 3 times

        Thread.sleep(500);
        assertEquals(BackpressureTimeoutException.class, probe.expectError().getClass());
        probe.request(1); // send demand
        probe.expectNoMessage(Duration.ofMillis(200)); // but no more restart
      }
    };
  }
}
