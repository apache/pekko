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

package org.apache.pekko.pattern;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.apache.pekko.pattern.Patterns.ask;
import static org.apache.pekko.pattern.Patterns.pipe;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.pekko.actor.*;
import org.apache.pekko.dispatch.CompletionStages;
import org.apache.pekko.testkit.PekkoJUnitJupiterActorSystemResource;
import org.apache.pekko.testkit.PekkoSpec;
import org.apache.pekko.testkit.TestProbe;
import org.apache.pekko.util.Timeout;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import scala.concurrent.Await;
import scala.concurrent.ExecutionContext;
import scala.concurrent.Future;
import scala.concurrent.duration.FiniteDuration;

/** Copyright (C) 2009-2018 Lightbend Inc. <https://www.lightbend.com> */
public class PatternsTest {

  public static final class ExplicitAskTestActor extends AbstractActor {

    public static final class Message implements NoSerializationVerificationNeeded {

      public Message(final String text, ActorRef replyTo) {
        this.text = text;
        this.replyTo = replyTo;
      }

      public final String text;
      public final ActorRef replyTo;
    }

    public Receive createReceive() {
      return receiveBuilder()
          .match(Message.class, message -> message.replyTo.tell(message.text, getSelf()))
          .build();
    }
  }

  public static final class StopActor extends AbstractActor {

    @Override
    public Receive createReceive() {
      return receiveBuilder()
          .match(String.class, message -> sender().tell("Pong", getSelf()))
          .build();
    }
  }

  @RegisterExtension
  static PekkoJUnitJupiterActorSystemResource actorSystemResource =
      new PekkoJUnitJupiterActorSystemResource("JavaAPI", PekkoSpec.testConf());

  private final ActorSystem system = actorSystemResource.getSystem();

  private final ExecutionContext ec = system.dispatcher();

  @Test
  public void useAsk() throws Exception {
    ActorRef testActor = system.actorOf(Props.create(JavaAPITestActor.class), "test");
    scala.concurrent.duration.Duration timeout =
        scala.concurrent.duration.Duration.create(3, "seconds");
    assertEquals(
        JavaAPITestActor.ANSWER,
        Await.result(ask(testActor, "hey!", 3000), timeout),
        "Ask should return expected answer");
  }

  @Test
  public void useAskWithActorSelection() throws Exception {
    scala.concurrent.duration.Duration timeout =
        scala.concurrent.duration.Duration.create(3, "seconds");
    ActorRef testActor = system.actorOf(Props.create(JavaAPITestActor.class), "test2");
    ActorSelection selection = system.actorSelection("/user/test2");
    ActorIdentity id =
        (ActorIdentity) Await.result(ask(selection, new Identify("yo!"), 3000), timeout);
    assertEquals(
        testActor, id.getActorRef().get(), "Ask (Identify) should return the proper ActorIdentity");
  }

  @Test
  public void testCSAsk() throws Exception {
    ActorRef target = system.actorOf(Props.create(JavaAPITestActor.class));
    CompletionStage<String> result =
        Patterns.ask(target, "hello", Duration.ofSeconds(3)).thenApply(o -> (String) o);

    String actual = result.toCompletableFuture().get(3, SECONDS);
    assertEquals(JavaAPITestActor.ANSWER, actual);
  }

  @Test
  public void testCSAskWithActorSelection() throws Exception {
    ActorRef target = system.actorOf(Props.create(JavaAPITestActor.class), "test3");

    ActorSelection selection = system.actorSelection("/user/test3");
    ActorIdentity id =
        Patterns.ask(selection, new Identify("hello"), Duration.ofSeconds(3))
            .toCompletableFuture()
            .thenApply(o -> (ActorIdentity) o)
            .get(3, SECONDS);

    assertEquals(target, id.getActorRef().get());
  }

  @Test
  public void testCSAskWithReplyToTimeout() throws Exception {
    final String expected = "hello";

    final ActorRef echo = system.actorOf(Props.create(ExplicitAskTestActor.class));
    final CompletionStage<String> response =
        Patterns.askWithReplyTo(
                echo,
                replyTo -> new ExplicitAskTestActor.Message(expected, replyTo),
                Duration.ofSeconds(3))
            .thenApply(o -> (String) o);

    final String actual = response.toCompletableFuture().get(3, SECONDS);
    assertEquals(expected, actual);
  }

  @Test
  public void testCSAskWithReplyToTimeoutMillis() throws Exception {
    final String expected = "hello";

    final ActorRef echo = system.actorOf(Props.create(ExplicitAskTestActor.class));
    final CompletionStage<String> response =
        Patterns.askWithReplyTo(
                echo,
                replyTo -> new ExplicitAskTestActor.Message(expected, replyTo),
                Duration.ofSeconds(3))
            .thenApply(o -> (String) o);

    final String actual = response.toCompletableFuture().get(3, SECONDS);
    assertEquals(expected, actual);
  }

  @Test
  public void testCSAskSelectionWithReplyToTimeoutMillis() throws Exception {
    final String expected = "hello";

    final ActorRef echo = system.actorOf(Props.create(ExplicitAskTestActor.class));
    final ActorSelection selection = system.actorSelection(echo.path());
    final CompletionStage<String> response =
        Patterns.askWithReplyTo(
                selection,
                replyTo -> new ExplicitAskTestActor.Message(expected, replyTo),
                Duration.ofSeconds(3))
            .thenApply(o -> (String) o);

    final String actual = response.toCompletableFuture().get(3, SECONDS);
    assertEquals(expected, actual);
  }

  @Test
  public void testAskWithReplyToTimeoutMillis() throws Exception {
    final String expected = "hello";

    final ActorRef echo = system.actorOf(Props.create(ExplicitAskTestActor.class));
    final Future<Object> response =
        Patterns.askWithReplyTo(
            echo, replyTo -> new ExplicitAskTestActor.Message(expected, replyTo), 3000);

    final Object actual = Await.result(response, FiniteDuration.apply(3, SECONDS));
    assertEquals(expected, actual);
  }

  @Test
  public void testAskSelectionWithReplyToTimeoutMillis() throws Exception {
    final String expected = "hello";

    final ActorRef echo = system.actorOf(Props.create(ExplicitAskTestActor.class));
    final ActorSelection selection = system.actorSelection(echo.path());
    final Future<Object> response =
        Patterns.askWithReplyTo(
            selection, replyTo -> new ExplicitAskTestActor.Message(expected, replyTo), 3000);

    final Object actual = Await.result(response, FiniteDuration.apply(3, SECONDS));
    assertEquals(expected, actual);
  }

  @Test
  public void testAskWithReplyToTimeout() throws Exception {
    final String expected = "hello";

    final ActorRef echo = system.actorOf(Props.create(ExplicitAskTestActor.class));
    final Future<Object> response =
        Patterns.askWithReplyTo(
            echo,
            replyTo -> new ExplicitAskTestActor.Message(expected, replyTo),
            Timeout.apply(3, SECONDS));

    final Object actual = Await.result(response, FiniteDuration.apply(3, SECONDS));
    assertEquals(expected, actual);
  }

  @Test
  public void usePipe() throws Exception {
    TestProbe probe = new TestProbe(system);
    pipe(CompletableFuture.completedFuture("ho!"), system.dispatcher()).to(probe.ref());
    probe.expectMsg("ho!");
  }

  @Test
  public void usePipeWithActorSelection() throws Exception {
    TestProbe probe = new TestProbe(system);
    ActorSelection selection = system.actorSelection(probe.ref().path());
    pipe(CompletableFuture.completedFuture("hi!"), system.dispatcher()).to(selection);
    probe.expectMsg("hi!");
  }

  @Test
  public void testCSPipeToActorRef() throws Exception {
    TestProbe probe = new TestProbe(system);
    CompletableFuture<String> f = new CompletableFuture<>();
    f.complete("ho!");
    Patterns.pipe(f, ec).to(probe.ref());
    probe.expectMsg("ho!");
  }

  @Test
  public void testCSPipeToActorSelection() throws Exception {
    TestProbe probe = new TestProbe(system);
    ActorSelection selection = system.actorSelection(probe.ref().path());
    CompletableFuture<String> f = new CompletableFuture<>();
    f.complete("hi!");
    Patterns.pipe(f, ec).to(selection);
    probe.expectMsg("hi!");
  }

  @Test
  public void testRetryCompletionStageNoDelay() throws Exception {
    final String expected = "hello";

    CompletionStage<String> retriedFuture =
        Patterns.retry(() -> CompletableFuture.completedFuture(expected), 3, ec);

    String actual = retriedFuture.toCompletableFuture().get(3, SECONDS);
    assertEquals(expected, actual);
  }

  @Test
  public void testRetryCompletionStageNoDelayUsesAttemptsAfterInitialAttempt() {
    final AtomicInteger counter = new AtomicInteger(0);

    CompletionStage<String> retriedFuture =
        Patterns.retry(
            () -> {
              final int attempt = counter.incrementAndGet();
              final CompletableFuture<String> failed = new CompletableFuture<>();
              failed.completeExceptionally(new RuntimeException(String.valueOf(attempt)));
              return failed;
            },
            3,
            ec);

    ExecutionException exception =
        assertThrows(
            ExecutionException.class, () -> retriedFuture.toCompletableFuture().get(3, SECONDS));
    assertEquals("4", exception.getCause().getMessage());
    assertEquals(4, counter.get());
  }

  @Test
  public void testRetryCompletionStageRandomDelay() throws Exception {
    final String expected = "hello";
    final AtomicInteger counter = new AtomicInteger(0);
    CompletionStage<String> retriedFuture =
        Patterns.retry(
            () -> {
              if (counter.incrementAndGet() <= 3) {
                final CompletableFuture<String> empty = new CompletableFuture<>();
                empty.completeExceptionally(new RuntimeException("failed by purpose."));
                return empty;
              } else {
                return CompletableFuture.completedFuture(expected);
              }
            },
            3,
            Duration.ofMillis(100),
            Duration.ofMillis(200),
            0.2d,
            system.scheduler(),
            ec);

    String actual = retriedFuture.toCompletableFuture().get(3, SECONDS);
    assertEquals(expected, actual);
  }

  @Test
  public void testRetry() throws Exception {
    final String expected = "hello";

    Future<String> retriedFuture =
        Patterns.retry(
            () -> scala.concurrent.Future$.MODULE$.successful(expected),
            3,
            scala.concurrent.duration.Duration.apply(200, "millis"),
            system.scheduler(),
            ec);

    String actual = Await.result(retriedFuture, FiniteDuration.apply(3, SECONDS));
    assertEquals(expected, actual);
  }

  @Test
  public void testCSRetry() throws Exception {
    final String expected = "hello";

    Callable<CompletionStage<String>> attempt = () -> CompletableFuture.completedFuture(expected);

    CompletionStage<String> retriedStage =
        Patterns.retry(attempt, 3, Duration.ofMillis(200), system.scheduler(), ec);

    final String actual = retriedStage.toCompletableFuture().get(3, SECONDS);
    assertEquals(expected, actual);
  }

  @Test
  public void testShortCircuitRetry() throws Exception {
    AtomicInteger failureCounter = new AtomicInteger();

    final CompletableFuture<Object> ise = new CompletableFuture<>();
    final CompletableFuture<Object> iae = new CompletableFuture<>();
    ise.completeExceptionally(new IllegalStateException());
    iae.completeExceptionally(new IllegalArgumentException());

    CompletionStage<Object> retriedAttempts =
        Patterns.retry(
            () -> {
              if ((failureCounter.getAndIncrement() % 3) < 2) {
                return ise;
              } else {
                return iae;
              }
            },
            (result, ex) -> !(ex instanceof IllegalArgumentException),
            10,
            ec);

    try {
      retriedAttempts.toCompletableFuture().get(3, SECONDS);
      throw new AssertionError("future should have failed!");
    } catch (java.util.concurrent.ExecutionException e) {
      assertEquals(IllegalArgumentException.class, e.getCause().getClass());
    }

    assertEquals(3, failureCounter.get());
  }

  @Test
  public void testAfterFailedCallable() throws Exception {
    Callable<CompletionStage<String>> failedCallable =
        () -> CompletableFuture.failedStage(new IllegalStateException("Illegal!"));

    CompletionStage<String> delayedFuture =
        Patterns.after(Duration.ofMillis(200), system.scheduler(), ec, failedCallable);

    CompletionStage<String> resultFuture =
        CompletionStages.firstCompletedOf(List.of(delayedFuture));

    assertThrows(
        IllegalStateException.class,
        () -> {
          try {
            resultFuture.toCompletableFuture().get(3, SECONDS);
          } catch (ExecutionException e) {
            throw (IllegalStateException) e.getCause();
          }
        });
  }

  @Test
  public void testAfterFailedFuture() throws Exception {

    CompletionStage<String> delayedFuture =
        Patterns.after(
            Duration.ofMillis(200),
            system.scheduler(),
            ec,
            () -> CompletableFuture.failedStage(new IllegalStateException("Illegal!")));

    CompletionStage<String> resultFuture =
        CompletionStages.firstCompletedOf(List.of(delayedFuture));

    assertThrows(
        IllegalStateException.class,
        () -> {
          try {
            resultFuture.toCompletableFuture().get(3, SECONDS);
          } catch (ExecutionException e) {
            throw (IllegalStateException) e.getCause();
          }
        });
  }

  @Test
  @SuppressWarnings("deprecation")
  public void testAfterSuccessfulCallable() throws Exception {
    final String expected = "Hello";

    CompletionStage<String> delayedFuture =
        Patterns.after(
            Duration.ofMillis(200),
            system.scheduler(),
            ec,
            () -> CompletableFuture.completedFuture(expected));

    CompletionStage<String> resultFuture =
        CompletionStages.firstCompletedOf(List.of(delayedFuture));
    final String actual = resultFuture.toCompletableFuture().get(3, SECONDS);

    assertEquals(expected, actual);
  }

  @Test
  @SuppressWarnings("deprecation")
  public void testAfterSuccessfulFuture() throws Exception {
    final String expected = "Hello";

    CompletionStage<String> delayedFuture =
        Patterns.after(
            Duration.ofMillis(200),
            system.scheduler(),
            ec,
            () -> CompletableFuture.completedFuture(expected));

    CompletionStage<String> resultFuture =
        CompletionStages.firstCompletedOf(List.of(delayedFuture));

    final String actual = resultFuture.toCompletableFuture().get(3, SECONDS);
    assertEquals(expected, actual);
  }

  @Test
  @SuppressWarnings("deprecation")
  public void testAfterFiniteDuration() throws Exception {
    final String expected = "Hello";

    CompletionStage<String> delayedFuture =
        Patterns.after(
            Duration.ofMillis(200),
            system.scheduler(),
            ec,
            () -> CompletableFuture.completedFuture("world"));

    CompletionStage<String> immediateFuture = CompletableFuture.completedFuture(expected);

    CompletionStage<String> resultFuture =
        CompletionStages.firstCompletedOf(List.of(delayedFuture, immediateFuture));

    final String actual = resultFuture.toCompletableFuture().get(3, SECONDS);
    assertEquals(expected, actual);
  }

  @Test
  public void testCSAfterFailedCallable() throws Exception {
    Callable<CompletionStage<String>> failedCallable =
        () -> {
          CompletableFuture<String> f = new CompletableFuture<>();
          f.completeExceptionally(new IllegalStateException("Illegal!"));
          return f;
        };

    CompletionStage<String> delayedStage =
        Patterns.after(Duration.ofMillis(200), system.scheduler(), ec, failedCallable);

    ExecutionException exception =
        assertThrows(
            ExecutionException.class, () -> delayedStage.toCompletableFuture().get(3, SECONDS));
    assertEquals("Illegal!", exception.getCause().getMessage());
  }

  @Test
  public void testCSAfterFailedFuture() throws Exception {
    Callable<CompletionStage<String>> failedFuture =
        () -> {
          CompletableFuture<String> f = new CompletableFuture<>();
          f.completeExceptionally(new IllegalStateException("Illegal!"));
          return f;
        };

    CompletionStage<String> delayedStage =
        Patterns.after(Duration.ofMillis(200), system.scheduler(), ec, failedFuture);

    ExecutionException exception =
        assertThrows(
            ExecutionException.class, () -> delayedStage.toCompletableFuture().get(3, SECONDS));
    assertEquals("Illegal!", exception.getCause().getMessage());
  }

  @Test
  public void testCSAfterSuccessfulCallable() throws Exception {
    final String expected = "Hello";

    final Callable<CompletionStage<String>> cf =
        () -> {
          CompletableFuture<String> f = CompletableFuture.completedFuture(expected);
          return f;
        };

    CompletionStage<String> delayedStage =
        Patterns.after(Duration.ofMillis(200), system.scheduler(), ec, cf);

    final String actual = delayedStage.toCompletableFuture().get(3, SECONDS);
    assertEquals(expected, actual);
  }

  @Test
  public void testCSAfterSuccessfulFuture() throws Exception {
    final String expected = "Hello";

    final CompletionStage<String> f = CompletableFuture.completedFuture(expected);

    CompletionStage<String> delayedStage =
        Patterns.after(
            Duration.ofMillis(200),
            system.scheduler(),
            ec,
            () -> CompletableFuture.completedFuture(expected));

    final String actual = delayedStage.toCompletableFuture().get(3, SECONDS);
    assertEquals(expected, actual);
  }

  @Test
  public void testCSAfterSuccessfulNullResult() throws Exception {
    CompletionStage<Void> delayedStage =
        Patterns.after(
            Duration.ofMillis(10), system, () -> CompletableFuture.completedFuture(null));

    assertNull(delayedStage.toCompletableFuture().get(3, SECONDS));
  }

  @Test
  public void testCSAfterDuration() throws Exception {
    final String expected = "Hello";

    final CompletionStage<String> f = CompletableFuture.completedFuture("world!");

    CompletionStage<String> delayedStage =
        Patterns.after(
            Duration.ofMillis(200),
            system.scheduler(),
            ec,
            () -> CompletableFuture.completedFuture("world!"));

    CompletableFuture<String> immediateStage = CompletableFuture.completedFuture(expected);
    CompletableFuture<Object> resultStage =
        CompletableFuture.anyOf(delayedStage.toCompletableFuture(), immediateStage);

    final String actual = (String) resultStage.get(3, SECONDS);
    assertEquals(expected, actual);
  }

  @Test
  @SuppressWarnings("deprecation")
  public void testCompletedStageWithTimeout() throws Exception {
    final String expected = "Hello";
    final CompletionStage<String> delayedStage =
        Patterns.timeout(
            Duration.ofMillis(200),
            system.scheduler(),
            ec,
            () -> CompletableFuture.completedFuture(expected));
    final String actual = delayedStage.toCompletableFuture().get(3, SECONDS);
    assertEquals(expected, actual);
  }

  @Test
  @SuppressWarnings("deprecation")
  public void testFailedCompletedStageWithTimeout() throws Exception {
    final CompletionStage<String> delayedStage =
        Patterns.timeout(
            Duration.ofMillis(200),
            system.scheduler(),
            ec,
            () -> {
              CompletableFuture<String> f = new CompletableFuture<>();
              f.completeExceptionally(new IllegalStateException("Illegal!"));
              return f;
            });
    try {
      delayedStage.toCompletableFuture().get(3, SECONDS);
    } catch (ExecutionException e) {
      assertInstanceOf(IllegalStateException.class, e.getCause());
      assertEquals("Illegal!", e.getCause().getMessage());
    }
  }

  @Test
  @SuppressWarnings("deprecation")
  public void testCompletedWithTimeout() throws Exception {
    final CompletionStage<String> delayedStage =
        Patterns.timeout(Duration.ofMillis(200), system.scheduler(), ec, CompletableFuture::new);
    try {
      delayedStage.toCompletableFuture().get(3, SECONDS);
    } catch (ExecutionException e) {
      assertInstanceOf(TimeoutException.class, e.getCause());
      assertEquals("Timeout of PT0.2S expired", e.getCause().getMessage());
    }
  }

  @Test
  public void testGracefulStop() throws Exception {
    ActorRef target = system.actorOf(Props.create(StopActor.class));
    Future<Boolean> result =
        Patterns.gracefulStop(target, FiniteDuration.apply(200, TimeUnit.MILLISECONDS));

    Boolean actual = Await.result(result, FiniteDuration.apply(3, SECONDS));
    assertEquals(true, actual);
  }

  @Test
  public void testCSGracefulStop() throws Exception {
    ActorRef target = system.actorOf(Props.create(StopActor.class));
    CompletionStage<Boolean> result = Patterns.gracefulStop(target, Duration.ofMillis(200));

    Boolean actual = result.toCompletableFuture().get(3, SECONDS);
    assertEquals(true, actual);
  }
}
