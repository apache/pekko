/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2014-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.javadsl;

import static org.apache.pekko.NotUsed.notUsed;
import static org.apache.pekko.stream.testkit.StreamTestKit.PublisherProbeSubscription;
import static org.apache.pekko.stream.testkit.TestPublisher.ManualProbe;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.core.Is.is;
import static org.junit.jupiter.api.Assertions.*;

import com.google.common.collect.Iterables;
import com.google.common.collect.Sets;
import java.io.BufferedReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.Collections;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.apache.pekko.Done;
import org.apache.pekko.NotUsed;
import org.apache.pekko.actor.ActorRef;
import org.apache.pekko.actor.Cancellable;
import org.apache.pekko.actor.Status;
import org.apache.pekko.japi.Pair;
import org.apache.pekko.japi.function.*;
import org.apache.pekko.japi.pf.PFBuilder;
// #imports
import org.apache.pekko.stream.*;
// #imports
import org.apache.pekko.stream.scaladsl.FlowSpec;
import org.apache.pekko.stream.stage.AbstractInHandler;
import org.apache.pekko.stream.stage.AbstractOutHandler;
import org.apache.pekko.stream.stage.GraphStage;
import org.apache.pekko.stream.stage.GraphStageLogic;
import org.apache.pekko.stream.testkit.TestPublisher;
import org.apache.pekko.stream.testkit.TestSubscriber;
import org.apache.pekko.stream.testkit.javadsl.TestSink;
import org.apache.pekko.testkit.PekkoJUnitJupiterActorSystemResource;
import org.apache.pekko.testkit.PekkoSpec;
import org.apache.pekko.testkit.javadsl.TestKit;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import scala.util.Try;

@SuppressWarnings("serial")
public class SourceTest extends StreamTestJupiter {
  public SourceTest() {
    super(actorSystemResource);
  }

  @RegisterExtension
  static PekkoJUnitJupiterActorSystemResource actorSystemResource =
      new PekkoJUnitJupiterActorSystemResource("SourceTest", PekkoSpec.testConf());

  interface Fruit {}

  static class Apple implements Fruit {}
  ;

  static class Orange implements Fruit {}
  ;

  public void compileOnlyUpcast() {
    Source<Apple, NotUsed> apples = null;
    Source<Orange, NotUsed> oranges = null;
    Source<Fruit, NotUsed> appleFruits = Source.upcast(apples);
    Source<Fruit, NotUsed> orangeFruits = Source.upcast(oranges);

    Source<Fruit, NotUsed> fruits = appleFruits.merge(orangeFruits);
  }

  @Test
  public void mustBeAbleToUseFromIterable() throws Exception {
    final var result =
        Source.combine(
                Source.from(List.<String>of()),
                Source.from(Set.of("a")),
                List.of(Source.from(List.of("b", "c"))),
                x -> Concat.<String>create(x, false))
            .toMat(Sink.seq(), Keep.right())
            .run(system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertEquals(List.of("a", "b", "c"), result);
  }

  @Test
  public void mustKeepRightWhenCompositeSourceIsFollowedByIdentityFlow() throws Exception {
    final Source<Integer, Object> composite =
        Source.fromGraph(
            GraphDSL.create(
                Source.single(1).<Object>mapMaterializedValue(unused -> "source"),
                (builder, first) -> {
                  final var increment = builder.add(Flow.of(Integer.class).map(value -> value + 1));
                  builder.from(first).via(increment);
                  return SourceShape.of(increment.out());
                }));
    final var result =
        composite
            .viaMat(Flow.of(Integer.class), Keep.<Object, Object>right())
            .toMat(Sink.seq(), Keep.both())
            .run(system);

    assertEquals(List.of(2), result.second().toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertSame(NotUsed.getInstance(), result.first());
  }

  @Test
  public void mustBeAbleToUseSimpleOperators() {
    final TestKit probe = new TestKit(system);
    final String[] lookup = {"a", "b", "c", "d", "e", "f"};
    final java.lang.Iterable<Integer> input = List.of(0, 1, 2, 3, 4, 5);
    final Source<Integer, NotUsed> ints = Source.from(input);

    ints.drop(2)
        .take(3)
        .takeWithin(Duration.ofSeconds(10))
        .map(elem -> lookup[elem])
        .filter(elem -> !elem.equals("c"))
        .grouped(2)
        .mapConcat(elem -> elem)
        .groupedWithin(100, Duration.ofMillis(50))
        .mapConcat(elem -> elem)
        .runFold("", (acc, elem) -> acc + elem, system)
        .thenAccept(elem -> probe.getRef().tell(elem, ActorRef.noSender()));

    probe.expectMsgEquals("de");
  }

  @Test
  public void groupedWeightedWithinMustKeepAnOverweightElementInItsOwnGroup() throws Exception {
    assertWeightedGroups(Source.single(11L), List.of(List.of(11L)));
  }

  @Test
  public void groupedWeightedWithinMustKeepAnOverweightMiddleElement() throws Exception {
    assertWeightedGroups(
        Source.from(List.of(1L, 11L, 1L)), List.of(List.of(1L), List.of(11L), List.of(1L)));
  }

  private void assertWeightedGroups(Source<Long, NotUsed> source, List<List<Long>> expected)
      throws Exception {
    final var window = Duration.ofSeconds(30);
    final var byWeight = source.groupedWeightedWithin(10L, value -> value, window);
    final var byWeightAndCount = source.groupedWeightedWithin(10L, 3, value -> value, window);

    assertEquals(
        expected,
        byWeight.runWith(Sink.seq(), system).toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(
        expected,
        byWeightAndCount
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
  }

  @Test
  public void mustBeAbleToCompleteWhenArrayIsEmpty() {
    Source.fromArray(new String[] {})
        .runWith(TestSink.create(system), system)
        .ensureSubscription()
        .expectComplete();
  }

  @Test
  public void mustBeAbleToEmitEveryArrayElementSequentially() {
    Source.fromArray(new String[] {"a", "b", "c"})
        .runWith(TestSink.create(system), system)
        .ensureSubscription()
        .request(3)
        .expectNext("a")
        .expectNext("b")
        .expectNext("c")
        .expectComplete();
  }

  @Test
  public void mustBeAbleToUseItems() {
    Source.items("a", "b", "c")
        .runWith(TestSink.create(system), system)
        .ensureSubscription()
        .request(3)
        .expectNext("a")
        .expectNext("b")
        .expectNext("c")
        .expectComplete();
  }

  @Test
  public void mustBeAbleToUseItemsWhenEmpty() {
    Source.<String>items()
        .runWith(TestSink.create(system), system)
        .ensureSubscription()
        .request(1)
        .expectComplete();
  }

  @Test
  public void mustBeAbleToUseVoidTypeInForeach() {
    final TestKit probe = new TestKit(system);
    final java.lang.Iterable<String> input = List.of("a", "b", "c");
    Source<String, NotUsed> ints = Source.from(input);

    final CompletionStage<Done> completion =
        ints.runForeach(elem -> probe.getRef().tell(elem, ActorRef.noSender()), system);

    completion.thenAccept(elem -> probe.getRef().tell(String.valueOf(elem), ActorRef.noSender()));

    probe.expectMsgEquals("a");
    probe.expectMsgEquals("b");
    probe.expectMsgEquals("c");
    probe.expectMsgEquals("Done");
  }

  @Test
  public void mustBeAbleToUseVia() {
    final TestKit probe = new TestKit(system);
    final Iterable<Integer> input = List.of(0, 1, 2, 3, 4, 5, 6, 7);
    // duplicate each element, stop after 4 elements, and emit sum to the end
    Source.from(input)
        .via(
            new GraphStage<FlowShape<Integer, Integer>>() {
              public final Inlet<Integer> in = Inlet.create("in");
              public final Outlet<Integer> out = Outlet.create("out");

              @Override
              public GraphStageLogic createLogic(Attributes inheritedAttributes) throws Exception {
                return new GraphStageLogic(shape()) {
                  int sum = 0;
                  int count = 0;

                  {
                    setHandler(
                        in,
                        new AbstractInHandler() {
                          @Override
                          public void onPush() {
                            final Integer element = grab(in);
                            sum += element;
                            count += 1;
                            if (count == 4) {
                              emitMultiple(
                                  out,
                                  List.of(element, element, sum).iterator(),
                                  () -> completeStage());
                            } else {
                              emitMultiple(out, List.of(element, element).iterator());
                            }
                          }
                        });
                    setHandler(
                        out,
                        new AbstractOutHandler() {
                          @Override
                          public void onPull() throws Exception {
                            pull(in);
                          }
                        });
                  }
                };
              }

              @Override
              public FlowShape<Integer, Integer> shape() {
                return FlowShape.of(in, out);
              }
            })
        .runForeach(
            (Procedure<Integer>) elem -> probe.getRef().tell(elem, ActorRef.noSender()), system);

    probe.expectMsgEquals(0);
    probe.expectMsgEquals(0);
    probe.expectMsgEquals(1);
    probe.expectMsgEquals(1);
    probe.expectMsgEquals(2);
    probe.expectMsgEquals(2);
    probe.expectMsgEquals(3);
    probe.expectMsgEquals(3);
    probe.expectMsgEquals(6);
  }

  @Test
  public void mustBeAbleToUseGroupBy() throws Exception {
    final Iterable<String> input = List.of("Aaa", "Abb", "Bcc", "Cdd", "Cee");
    final Source<List<String>, NotUsed> source =
        Source.from(input)
            .groupBy(
                3,
                new Function<String, String>() {
                  public String apply(String elem) {
                    return elem.substring(0, 1);
                  }
                })
            .grouped(10)
            .mergeSubstreams();

    final CompletionStage<List<List<String>>> future =
        source.grouped(10).runWith(Sink.head(), system);
    final List<List<String>> result =
        future.toCompletableFuture().get(1, TimeUnit.SECONDS).stream()
            .sorted(Comparator.comparingInt(list -> list.get(0).charAt(0)))
            .toList();

    assertEquals(List.of(List.of("Aaa", "Abb"), List.of("Bcc"), List.of("Cdd", "Cee")), result);
  }

  @Test
  public void mustBeAbleToUseSplitWhen() throws Exception {
    final Iterable<String> input = List.of("A", "B", "C", ".", "D", ".", "E", "F");
    final Source<List<String>, NotUsed> source =
        Source.from(input)
            .splitWhen(
                new Predicate<String>() {
                  public boolean test(String elem) {
                    return elem.equals(".");
                  }
                })
            .grouped(10)
            .concatSubstreams();

    final CompletionStage<List<List<String>>> future =
        source.grouped(10).runWith(Sink.head(), system);
    final List<List<String>> result = future.toCompletableFuture().get(1, TimeUnit.SECONDS);

    assertEquals(
        List.of(List.of("A", "B", "C"), List.of(".", "D"), List.of(".", "E", "F")), result);
  }

  @Test
  public void mustBeAbleToUseSplitAfter() throws Exception {
    final Iterable<String> input = List.of("A", "B", "C", ".", "D", ".", "E", "F");
    final Source<List<String>, NotUsed> source =
        Source.from(input)
            .splitAfter(
                new Predicate<String>() {
                  public boolean test(String elem) {
                    return elem.equals(".");
                  }
                })
            .grouped(10)
            .concatSubstreams();

    final CompletionStage<List<List<String>>> future =
        source.grouped(10).runWith(Sink.head(), system);
    final List<List<String>> result = future.toCompletableFuture().get(1, TimeUnit.SECONDS);

    assertEquals(
        List.of(List.of("A", "B", "C", "."), List.of("D", "."), List.of("E", "F")), result);
  }

  @Test
  public void mustBeAbleToUseConcat() {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input1 = List.of("A", "B", "C");
    final Iterable<String> input2 = List.of("D", "E", "F");

    final Source<String, NotUsed> in1 = Source.from(input1);
    final Source<String, NotUsed> in2 = Source.from(input2);

    in1.concat(in2)
        .runForeach(
            new Procedure<String>() {
              public void apply(String elem) {
                probe.getRef().tell(elem, ActorRef.noSender());
              }
            },
            system);

    List<Object> output = probe.receiveN(6);
    assertEquals(List.of("A", "B", "C", "D", "E", "F"), output);
  }

  @Test
  public void mustBeAbleToConcatEmptySource() {
    Source.from(List.of("A", "B", "C"))
        .concat(Source.empty())
        .runWith(TestSink.create(system), system)
        .ensureSubscription()
        .request(3)
        .expectNext("A", "B", "C")
        .expectComplete();
  }

  @Test
  public void mustBeAbleToUseConcatAll() {
    final Source<Integer, NotUsed> sourceA = Source.from(List.of(1, 2, 3));
    final Source<Integer, NotUsed> sourceB = Source.from(List.of(4, 5, 6));
    final Source<Integer, NotUsed> sourceC = Source.from(List.of(7, 8, 9));
    final TestSubscriber.Probe<Integer> sub =
        sourceA.concatAllLazy(sourceB, sourceC).runWith(TestSink.create(system), system);
    sub.expectSubscription().request(9);
    sub.expectNext(1, 2, 3, 4, 5, 6, 7, 8, 9).expectComplete();
  }

  @Test
  public void mustBeAbleToUsePrepend() {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input1 = List.of("A", "B", "C");
    final Iterable<String> input2 = List.of("D", "E", "F");

    final Source<String, NotUsed> in1 = Source.from(input1);
    final Source<String, NotUsed> in2 = Source.from(input2);

    in2.prepend(in1)
        .runForeach(
            new Procedure<String>() {
              public void apply(String elem) {
                probe.getRef().tell(elem, ActorRef.noSender());
              }
            },
            system);

    List<Object> output = probe.receiveN(6);
    assertEquals(List.of("A", "B", "C", "D", "E", "F"), output);
  }

  @Test
  public void mustBeAbleToUseCallableInput() {
    final TestKit probe = new TestKit(system);
    final Iterable<Integer> input1 = List.of(4, 3, 2, 1, 0);
    final Creator<Iterator<Integer>> input =
        new Creator<Iterator<Integer>>() {
          @Override
          public Iterator<Integer> create() {
            return input1.iterator();
          }
        };
    Source.fromIterator(input)
        .runForeach(
            new Procedure<Integer>() {
              public void apply(Integer elem) {
                probe.getRef().tell(elem, ActorRef.noSender());
              }
            },
            system);

    List<Object> output = probe.receiveN(5);
    assertEquals(List.of(4, 3, 2, 1, 0), output);
    probe.expectNoMessage(Duration.ofMillis(500));
  }

  @Test
  public void mustBeAbleToUseOnCompleteSuccess() {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input = List.of("A", "B", "C");

    Source.from(input)
        .runWith(
            Sink.onComplete(
                new Procedure<Try<Done>>() {
                  @Override
                  public void apply(Try<Done> param) throws Exception {
                    probe.getRef().tell(param.get(), ActorRef.noSender());
                  }
                }),
            system);

    probe.expectMsgClass(Done.class);
  }

  @Test
  public void mustBeAbleToUseOnCompleteError() {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input = List.of("A", "B", "C");

    Source.from(input)
        .<String>map(
            in -> {
              throw new RuntimeException("simulated err");
            })
        .runWith(Sink.head(), system)
        .whenComplete(
            (s, ex) -> {
              if (ex == null) {
                probe.getRef().tell("done", ActorRef.noSender());
              } else {
                probe.getRef().tell(ex.getMessage(), ActorRef.noSender());
              }
            });

    probe.expectMsgEquals("simulated err");
  }

  @Test
  public void mustBeAbleToUseToFuture() throws Exception {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input = List.of("A", "B", "C");
    CompletionStage<String> future = Source.from(input).runWith(Sink.head(), system);
    String result = future.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals("A", result);
  }

  @Test
  public void mustBeAbleToUseSingle() throws Exception {
    // #source-single
    CompletionStage<List<String>> future = Source.single("A").runWith(Sink.seq(), system);
    CompletableFuture<List<String>> completableFuture = future.toCompletableFuture();
    completableFuture.thenAccept(result -> System.out.printf("collected elements: %s\n", result));
    // result list will contain exactly one element "A"

    // #source-single
    // DO NOT use get() directly in your production code!
    List<String> result = completableFuture.get();
    assertEquals(1, result.size());
    assertEquals("A", result.get(0));
  }

  @Test
  public void mustBeAbleToUsePrefixAndTail() throws Exception {
    final TestKit probe = new TestKit(system);
    final Iterable<Integer> input = List.of(1, 2, 3, 4, 5, 6);
    CompletionStage<Pair<List<Integer>, Source<Integer, NotUsed>>> future =
        Source.from(input).prefixAndTail(3).runWith(Sink.head(), system);
    Pair<List<Integer>, Source<Integer, NotUsed>> result =
        future.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals(List.of(1, 2, 3), result.first());

    CompletionStage<List<Integer>> tailFuture =
        result.second().limit(4).runWith(Sink.seq(), system);
    List<Integer> tailResult = tailFuture.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals(List.of(4, 5, 6), tailResult);
  }

  @Test
  public void mustBeAbleToUseConcatAllWithSources() throws Exception {
    final TestKit probe = new TestKit(system);
    final Iterable<Integer> input1 = List.of(1, 2, 3);
    final Iterable<Integer> input2 = List.of(4, 5);

    final List<Source<Integer, NotUsed>> mainInputs = new ArrayList<>();
    mainInputs.add(Source.from(input1));
    mainInputs.add(Source.from(input2));

    CompletionStage<List<Integer>> future =
        Source.from(mainInputs)
            .flatMapConcat(Function.identity())
            .grouped(6)
            .runWith(Sink.head(), system);

    List<Integer> result = future.toCompletableFuture().get(3, TimeUnit.SECONDS);

    assertEquals(List.of(1, 2, 3, 4, 5), result);
  }

  @Test
  public void mustPreserveQueuedCompletionStagesBeforeTheirCallbacksAreHandled() throws Exception {
    assertEquals(
        List.of(2, 3), runQueuedCompletionStage(p -> p.complete(2)).get(3, TimeUnit.SECONDS));
    assertEquals(
        List.of(3), runQueuedCompletionStage(p -> p.complete(null)).get(3, TimeUnit.SECONDS));
    final var cause = new IllegalStateException("inner source failed");
    final var failed = runQueuedCompletionStage(p -> p.completeExceptionally(cause));
    assertSame(
        cause,
        assertThrows(ExecutionException.class, () -> failed.get(3, TimeUnit.SECONDS)).getCause());
  }

  private CompletableFuture<List<Integer>> runQueuedCompletionStage(
      java.util.function.Consumer<CompletableFuture<Integer>> publish) throws Exception {
    final var head = new CompletableFuture<Integer>();
    final var pending = new CompletableFuture<Integer>();
    final var queued = new CompletableFuture<Void>();
    final var published = new CompletableFuture<Void>();
    final var output =
        Source.from(List.of(1, 2, 3))
            .flatMapConcat(
                3,
                n -> {
                  if (n == 1) return Source.completionStage(head);
                  if (n == 2) return Source.completionStage(pending);
                  // Keep both callbacks in the mailbox until both stages have completed.
                  queued.complete(null);
                  published.get(3, TimeUnit.SECONDS);
                  return Source.single(n);
                })
            .runWith(Sink.seq(), system)
            .toCompletableFuture();

    try {
      queued.get(3, TimeUnit.SECONDS);
      head.complete(null);
      publish.accept(pending);
    } finally {
      published.complete(null);
    }
    return output;
  }

  @Test
  public void mustBeAbleToUseFlatMapMerge() throws Exception {
    final TestKit probe = new TestKit(system);
    final Iterable<Integer> input1 = List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9);
    final Iterable<Integer> input2 = List.of(10, 11, 12, 13, 14, 15, 16, 17, 18, 19);
    final Iterable<Integer> input3 = List.of(20, 21, 22, 23, 24, 25, 26, 27, 28, 29);
    final Iterable<Integer> input4 = List.of(30, 31, 32, 33, 34, 35, 36, 37, 38, 39);

    final List<Source<Integer, NotUsed>> mainInputs = new ArrayList<>();
    mainInputs.add(Source.from(input1));
    mainInputs.add(Source.from(input2));
    mainInputs.add(Source.from(input3));
    mainInputs.add(Source.from(input4));

    CompletionStage<List<Integer>> future =
        Source.from(mainInputs)
            .flatMapMerge(3, Function.identity())
            .grouped(60)
            .runWith(Sink.head(), system);

    List<Integer> result = future.toCompletableFuture().get(3, TimeUnit.SECONDS);
    final Set<Integer> set = new HashSet<>(result);
    final Set<Integer> expected = new HashSet<>();
    for (int i = 0; i < 40; ++i) {
      expected.add(i);
    }

    assertEquals(expected, set);
  }

  @Test
  public void mustBeAbleToUseSwitchMap() throws Exception {
    final TestKit probe = new TestKit(system);
    final Iterable<Integer> mainInputs = List.of(-1, 0, 1);
    final Iterable<Integer> substreamInputs = List.of(10, 11, 12, 13, 14, 15, 16, 17, 18, 19);

    CompletionStage<List<Integer>> future =
        Source.from(mainInputs)
            .switchMap(
                new Function<Integer, Source<Integer, NotUsed>>() {
                  @Override
                  public Source<Integer, NotUsed> apply(Integer param) throws Exception {
                    return param > 0
                        ? Source.fromIterator(substreamInputs::iterator)
                        : Source.never();
                  }
                })
            .runWith(Sink.seq(), system);

    List<Integer> result = future.toCompletableFuture().get(3, TimeUnit.SECONDS);

    assertEquals(substreamInputs, result);
  }

  @Test
  public void mustBeAbleToUseBuffer() throws Exception {
    final TestKit probe = new TestKit(system);
    final List<String> input = List.of("A", "B", "C");
    final CompletionStage<List<String>> future =
        Source.from(input)
            .buffer(2, OverflowStrategy.backpressure())
            .grouped(4)
            .runWith(Sink.head(), system);

    List<String> result = future.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals(input, result);
  }

  @Test
  public void mustBeAbleToUseConflate() throws Exception {
    final TestKit probe = new TestKit(system);
    final List<String> input = List.of("A", "B", "C");
    CompletionStage<String> future =
        Source.from(input)
            .conflateWithSeed(s -> s, (aggr, in) -> aggr + in)
            .runFold("", (aggr, in) -> aggr + in, system);
    String result = future.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals("ABC", result);

    final Flow<String, String, NotUsed> flow2 = Flow.of(String.class).conflate((a, b) -> a + b);

    CompletionStage<String> future2 =
        Source.from(input)
            .conflate((String a, String b) -> a + b)
            .runFold("", (a, b) -> a + b, system);
    String result2 = future2.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals("ABC", result2);
  }

  @Test
  public void mustBeAbleToUseExpand() throws Exception {
    final TestKit probe = new TestKit(system);
    final List<String> input = List.of("A", "B", "C");
    CompletionStage<String> future =
        Source.from(input)
            .expand(in -> Stream.iterate(in, i -> i).iterator())
            .runWith(Sink.head(), system);
    String result = future.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals("A", result);
  }

  @Test
  public void mustProduceTicks() throws Exception {
    final TestKit probe = new TestKit(system);
    Source<String, Cancellable> tickSource =
        Source.tick(Duration.ofSeconds(1), Duration.ofMillis(500), "tick");
    @SuppressWarnings("unused")
    Cancellable cancellable =
        tickSource
            .to(
                Sink.foreach(
                    new Procedure<String>() {
                      public void apply(String elem) {
                        probe.getRef().tell(elem, ActorRef.noSender());
                      }
                    }))
            .run(system);
    probe.expectNoMessage(Duration.ofMillis(600));
    probe.expectMsgEquals("tick");
    probe.expectNoMessage(Duration.ofMillis(200));
    probe.expectMsgEquals("tick");
    probe.expectNoMessage(Duration.ofMillis(200));
    cancellable.cancel();
  }

  @Test
  @SuppressWarnings("unused")
  public void mustCompileMethodsWithJavaDuration() {
    Source<NotUsed, Cancellable> tickSource =
        Source.tick(Duration.ofSeconds(1), Duration.ofMillis(500), notUsed());
  }

  @Test
  public void mustBeAbleToUseMapFuture() throws Exception {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input = List.of("a", "b", "c");
    Source.from(input)
        .mapAsync(4, elem -> CompletableFuture.completedFuture(elem.toUpperCase()))
        .runForeach(elem -> probe.getRef().tell(elem, ActorRef.noSender()), system);
    probe.expectMsgEquals("A");
    probe.expectMsgEquals("B");
    probe.expectMsgEquals("C");
  }

  @Test
  public void mustBeAbleToUseMapAsyncPartitioned() throws Exception {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input = List.of("2c", "1a", "1b");
    Source.from(input)
        .mapAsyncPartitioned(
            4,
            elem -> elem.substring(0, 1),
            (elem, p) -> CompletableFuture.completedFuture(elem.toUpperCase()))
        .runForeach(elem -> probe.getRef().tell(elem, ActorRef.noSender()), system);
    probe.expectMsgEquals("2C");
    probe.expectMsgEquals("1A");
    probe.expectMsgEquals("1B");
  }

  @Test
  public void mustBeAbleToUseMapAsyncPartitionedUnordered() throws Exception {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input = List.of("1a", "1b", "2c");
    Source.from(input)
        .mapAsyncPartitionedUnordered(
            4,
            elem -> elem.substring(0, 1),
            (elem, p) -> CompletableFuture.completedFuture(elem.toUpperCase()))
        .runForeach(elem -> probe.getRef().tell(elem, ActorRef.noSender()), system);
    probe.expectMsgEquals("1A");
    probe.expectMsgEquals("1B");
    probe.expectMsgEquals("2C");
  }

  @Test
  public void mustBeAbleToUseCollectType() throws Exception {
    final TestKit probe = new TestKit(system);
    final Iterable<FlowSpec.Apple> input = List.of(new FlowSpec.Apple());
    final Source<FlowSpec.Apple, ?> appleSource = Source.from(input);
    final Source<FlowSpec.Fruit, ?> fruitSource = appleSource.collectType(FlowSpec.Fruit.class);
    fruitSource
        .collectType(FlowSpec.Apple.class)
        .collectType(FlowSpec.Apple.class)
        .runForeach(
            (elem) -> {
              probe.getRef().tell(elem, ActorRef.noSender());
            },
            system);
    probe.expectMsgAnyClassOf(FlowSpec.Apple.class);
  }

  @Test
  public void mustWorkFromFuture() throws Exception {
    final Iterable<String> input = List.of("A", "B", "C");
    CompletionStage<String> future1 = Source.from(input).runWith(Sink.head(), system);
    CompletionStage<String> future2 = Source.completionStage(future1).runWith(Sink.head(), system);
    String result = future2.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals("A", result);
  }

  @Test
  public void mustWorkFromFutureVoid() throws Exception {
    CompletionStage<Void> future = CompletableFuture.completedFuture(null);
    CompletionStage<List<Void>> future2 =
        Source.completionStage(future).runWith(Sink.seq(), system);
    List<Void> result = future2.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals(0, result.size());
  }

  @Test
  public void mustWorkFromRange() throws Exception {
    CompletionStage<List<Integer>> f = Source.range(0, 10).grouped(20).runWith(Sink.head(), system);
    final List<Integer> result = f.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals(11, result.size());
    Integer counter = 0;
    for (Integer i : result) assertEquals(i, counter++);
  }

  @Test
  public void mustWorkFromRangeWithStep() throws Exception {
    CompletionStage<List<Integer>> f =
        Source.range(0, 10, 2).grouped(20).runWith(Sink.head(), system);
    final List<Integer> result = f.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals(6, result.size());
    Integer counter = 0;
    for (Integer i : result) {
      assertEquals(i, counter);
      counter += 2;
    }
  }

  @Test
  public void mustWorkFromRangeWithNegativeStep() throws Exception {
    CompletionStage<List<Integer>> f =
        Source.range(5, 1, -2).grouped(20).runWith(Sink.head(), system);
    final List<Integer> result = f.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals(List.of(5, 3, 1), result);
  }

  @Test
  public void mustWorkFromEmptyRange() throws Exception {
    CompletionStage<List<Integer>> f = Source.range(1, 5, -1).runWith(Sink.seq(), system);
    final List<Integer> result = f.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals(0, result.size());
  }

  @Test
  public void mustRepeat() throws Exception {
    final CompletionStage<List<Integer>> f =
        Source.repeat(42).grouped(10000).runWith(Sink.head(), system);
    final List<Integer> result = f.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals(10000, result.size());
    for (Integer i : result) assertEquals(i, (Integer) 42);
  }

  @Test
  public void mustRepeatForDocs() throws Exception {
    // #repeat
    Source<Integer, NotUsed> source = Source.repeat(42);
    CompletionStage<Done> f = source.take(4).runWith(Sink.foreach(System.out::println), system);
    // 42
    // 42
    // 42
    // 42
    // #repeat
    final Done result = f.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals(Done.done(), result);
  }

  @Test
  public void mustBeAbleToUseQueue() throws Exception {
    final Pair<BoundedSourceQueue<String>, CompletionStage<List<String>>> x =
        Flow.of(String.class).runWith(Source.queue(2), Sink.seq(), system);
    final BoundedSourceQueue<String> source = x.first();
    final CompletionStage<List<String>> result = x.second();
    source.offer("hello");
    source.offer("world");
    source.complete();
    assertEquals(List.of("hello", "world"), result.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void mustBeAbleToUseActorRefSource() {
    final Source<Integer, ActorRef> actorRefSource =
        Source.actorRef(
            msg ->
                msg instanceof Status.Success
                    ? Optional.of(CompletionStrategy.draining())
                    : Optional.empty(),
            msg -> Optional.empty(),
            10,
            OverflowStrategy.fail());
    final var run = actorRefSource.toMat(TestSink.<Integer>create(system), Keep.both()).run(system);
    final ActorRef ref = run.first();
    final TestSubscriber.Probe<Integer> probe = run.second();
    probe.request(3); // Leave demand for an unexpected third element.
    ref.tell(1, ActorRef.noSender());
    probe.expectNext(1);
    ref.tell(2, ActorRef.noSender());
    probe.expectNext(2);
    ref.tell(new Status.Success("ok"), ActorRef.noSender());
    probe.expectComplete();
  }

  @Test
  public void mustBeAbleToUseStatefulMaponcat() throws Exception {
    final TestKit probe = new TestKit(system);
    final java.lang.Iterable<Integer> input = List.of(1, 2, 3, 4, 5);
    final Source<Integer, NotUsed> ints =
        Source.from(input)
            .statefulMapConcat(
                () -> {
                  int[] state = new int[] {0};
                  return (elem) -> {
                    List<Integer> list = new ArrayList<>(Collections.nCopies(state[0], elem));
                    state[0] = elem;
                    return list;
                  };
                });

    ints.runFold("", (acc, elem) -> acc + elem, system)
        .thenAccept(elem -> probe.getRef().tell(elem, ActorRef.noSender()));

    probe.expectMsgEquals("2334445555");
  }

  @Test
  public void mustBeAbleToUseStatefulMap() throws Exception {
    final java.lang.Iterable<Integer> input = List.of(1, 2, 3, 4, 5);
    final CompletionStage<String> grouped =
        Source.from(input)
            .statefulMap(
                () -> new ArrayList<Integer>(2),
                (buffer, elem) -> {
                  if (buffer.size() == 2) {
                    final ArrayList<Integer> group = new ArrayList<>(buffer);
                    buffer.clear();
                    buffer.add(elem);
                    return Pair.create(buffer, group);
                  } else {
                    buffer.add(elem);
                    return Pair.create(buffer, Collections.emptyList());
                  }
                },
                Optional::ofNullable)
            .filterNot(List::isEmpty)
            .map(String::valueOf)
            .runFold("", (acc, elem) -> acc + elem, system);
    Assertions.assertEquals(
        "[1, 2][3, 4][5]", grouped.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void mustWaitForDemandForTheFinalStatefulMapElement() throws Exception {
    final var closed = new CompletableFuture<Integer>();
    final var out =
        Source.single(2)
            .statefulMap(
                () -> 10,
                (state, elem) -> Pair.create(state + elem, elem),
                state -> {
                  closed.complete(state);
                  return Optional.of(state);
                })
            .runWith(TestSink.create(system), system);

    out.request(1).expectNext(2);
    assertEquals(12, closed.get(3, TimeUnit.SECONDS));
    out.request(1).expectNext(12).expectComplete();
  }

  @Test
  public void mustBeAbleToUseDropRepeated() throws Exception {
    final java.lang.Iterable<Integer> input = List.of(1, 1, 1, 2, 3, 3, 3, 4, 1, 5, 5, 5);
    final CompletionStage<String> result =
        Source.from(input).dropRepeated().runFold("", (acc, elem) -> acc + elem, system);
    Assertions.assertEquals("123415", result.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  @SuppressWarnings("unchecked")
  public void mustBeAbleToUseAggregateWithBoundary() {
    final java.lang.Iterable<Integer> input = List.of(1, 1, 2, 3, 3, 4, 5, 5, 6);
    // used to implement grouped(2)
    Source.from(input)
        .aggregateWithBoundary(
            () -> (List<Integer>) new ArrayList<Integer>(2),
            (agg, elem) -> {
              if (agg.size() == 1) {
                agg.add(elem);
                return Pair.create(agg, true);
              } else {
                agg.add(elem);
                return Pair.create(agg, false);
              }
            },
            Function.identity(),
            Optional.empty())
        .runWith(TestSink.create(system), system)
        .ensureSubscription()
        .request(6)
        .expectNext(List.of(1, 1), List.of(2, 3), List.of(3, 4), List.of(5, 5), List.of(6))
        .expectComplete();
  }

  @Test
  public void mustBeAbleToUseStatefulMapAsDropRepeated() throws Exception {
    final java.lang.Iterable<Integer> input = List.of(1, 1, 1, 2, 3, 3, 3, 4, 5, 5, 5);
    final CompletionStage<String> result =
        Source.from(input)
            .statefulMap(
                Optional::<Integer>empty,
                (buffer, elem) -> {
                  if (buffer.isPresent()) {
                    if (buffer.get().equals(elem)) {
                      return Pair.create(buffer, Optional.<Integer>empty());
                    } else {
                      return Pair.create(Optional.of(elem), Optional.of(elem));
                    }
                  } else {
                    return Pair.create(Optional.of(elem), Optional.of(elem));
                  }
                },
                last -> Optional.empty())
            .filter(Optional::isPresent)
            .map(Optional::get)
            .runFold("", (acc, elem) -> acc + elem, system);
    Assertions.assertEquals("12345", result.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void unfoldResourceReadsBlankLinesAndClosesAtEndOfFile(@TempDir Path directory)
      throws Exception {
    final Path path = directory.resolve("lines.txt");
    Files.writeString(path, "caf\u00e9\n\nend", StandardCharsets.UTF_8);
    final AtomicInteger closes = new AtomicInteger();

    final Source<String, NotUsed> lines =
        Source.<String, BufferedReader>unfoldResource(
            () -> Files.newBufferedReader(path, StandardCharsets.UTF_8),
            reader -> Optional.ofNullable(reader.readLine()),
            reader -> {
              reader.close();
              closes.incrementAndGet();
            });

    assertEquals(
        List.of("caf\u00e9", "", "end"),
        lines.runWith(Sink.seq(), system).toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(1, closes.get());
  }

  @Test
  public void unfoldResourceReadsAFreshQueueOnEachRun() throws Exception {
    // #unfold-resource-queue
    final List<Optional<String>> entries =
        List.of(
            Optional.of("A"),
            Optional.of("B"),
            Optional.of("A"),
            Optional.of("C"),
            Optional.empty());

    final Source<String, NotUsed> source =
        Source.unfoldResource(
            () -> new ArrayBlockingQueue<>(entries.size(), false, entries),
            BlockingQueue::take,
            queue -> {});

    final CompletionStage<List<String>> result = source.runWith(Sink.seq(), system);
    // #unfold-resource-queue

    final List<String> expected = List.of("A", "B", "A", "C");
    assertEquals(expected, result.toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(
        expected,
        source.runWith(Sink.seq(), system).toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void mustBeAbleToUseMapWithResource() {
    final AtomicBoolean gate = new AtomicBoolean(true);
    Source.from(List.of("1", "2", "3"))
        .mapWithResource(
            () -> "resource",
            (resource, elem) -> elem,
            (resource) -> {
              gate.set(false);
              return Optional.of("end");
            })
        .runWith(TestSink.create(system), system)
        .request(4)
        .expectNext("1", "2", "3", "end")
        .expectComplete();
    Assertions.assertFalse(gate.get());
  }

  @Test
  public void mapWithResourceShouldEmitCloseResultsOnRestartAndCompletion() throws Exception {
    checkResourceLifecycle(
        ActorAttributes.withSupervisionStrategy(Supervision.getResumingDecider()),
        List.of("open 1", "close 1"),
        List.of("1:1", "1:3", "close-1"));
    checkResourceLifecycle(
        ActorAttributes.withSupervisionStrategy(Supervision.getRestartingDecider()),
        List.of("open 1", "close 1", "open 2", "close 2"),
        List.of("1:1", "close-1", "2:3", "close-2"));
  }

  private void checkResourceLifecycle(
      Attributes supervision, List<String> expectedLifecycle, List<String> expectedOutput)
      throws Exception {
    var lifecycle = new ArrayList<String>();
    var inputs = new ArrayList<Integer>();
    var nextId = new AtomicInteger();
    var failOnce = new AtomicBoolean(true);
    var result =
        Source.from(List.of(1, 2, 3))
            .mapWithResource(
                () -> {
                  int id = nextId.incrementAndGet();
                  lifecycle.add("open " + id);
                  return id;
                },
                (id, input) -> {
                  inputs.add(input);
                  if (input == 2 && failOnce.getAndSet(false))
                    throw new IllegalStateException("mapper failed");
                  return id + ":" + input;
                },
                id -> {
                  lifecycle.add("close " + id);
                  return Optional.of("close-" + id);
                })
            .addAttributes(supervision)
            .runWith(Sink.seq(), system);

    assertEquals(expectedOutput, result.toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(List.of(1, 2, 3), inputs);
    assertEquals(expectedLifecycle, lifecycle);
  }

  @Test
  public void mustBeAbleToUseGather() throws Exception {
    final CompletionStage<String> result =
        Source.from(Arrays.asList(1, 2, 3, 4, 5))
            .gather(
                () ->
                    new Gatherer<Integer, Integer>() {
                      private int sum = 0;

                      @Override
                      public void apply(Integer elem, GatherCollector<Integer> collector) {
                        sum += elem;
                        collector.push(sum);
                      }
                    })
            .runFold("", (acc, elem) -> acc + elem, system);

    Assertions.assertEquals("1361015", result.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void mustBeAbleToUseOneToOneGatherOnSubSource() throws Exception {
    final CompletionStage<List<Integer>> result =
        Source.from(List.of(1, 2, 3))
            .groupBy(1, ignored -> 0)
            .gather(() -> Gatherers.oneToOne(elem -> elem + 10))
            .mergeSubstreams()
            .runWith(Sink.seq(), system);

    Assertions.assertEquals(
        List.of(11, 12, 13), result.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void mustRejectMissingGatherer() {
    Assertions.assertThrows(NullPointerException.class, () -> Source.single(1).gather(null));

    final ExecutionException failure =
        Assertions.assertThrows(
            ExecutionException.class,
            () ->
                Source.single(1)
                    .gather(() -> null)
                    .runWith(Sink.ignore(), system)
                    .toCompletableFuture()
                    .get(3, TimeUnit.SECONDS));

    Assertions.assertInstanceOf(IllegalStateException.class, failure.getCause());
    Assertions.assertEquals(
        "Gatherer factory must not return null", failure.getCause().getMessage());
  }

  @Test
  public void mustBeAbleToUseGatherAsZipWithIndex() throws Exception {
    final CompletionStage<String> result =
        Source.from(Arrays.asList("A", "B", "C", "D"))
            .gather(
                () ->
                    new Gatherer<String, String>() {
                      private long index = 0L;

                      @Override
                      public void apply(String elem, GatherCollector<String> collector) {
                        collector.push(elem + ":" + index);
                        index += 1;
                      }
                    })
            .runFold("", (acc, elem) -> acc + elem, system);

    Assertions.assertEquals("A:0B:1C:2D:3", result.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void mustBeAbleToUseMapWithAutoCloseableResource() throws Exception {
    final TestKit probe = new TestKit(system);
    final AtomicInteger closed = new AtomicInteger();
    Source.from(List.of("1", "2", "3"))
        .mapWithResource(() -> (AutoCloseable) closed::incrementAndGet, (resource, elem) -> elem)
        .runWith(Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), system)
        .toCompletableFuture()
        .get(3, TimeUnit.SECONDS);

    probe.expectMsgAllOf("1", "2", "3");
    Assertions.assertEquals(1, closed.get());
  }

  @Test
  public void mustBeAbleToUseFoldWhile() throws Exception {
    final int result =
        Source.range(1, 10)
            .foldWhile(0, acc -> acc < 10, Integer::sum)
            .toMat(Sink.head(), Keep.right())
            .run(system)
            .toCompletableFuture()
            .get(1, TimeUnit.SECONDS);
    Assertions.assertEquals(10, result);
  }

  @Test
  public void mustBeAbleToUseIntersperse() throws Exception {
    final TestKit probe = new TestKit(system);
    final Source<String, NotUsed> source =
        Source.from(List.of("0", "1", "2", "3")).intersperse("[", ",", "]");

    final CompletionStage<Done> future =
        source.runWith(
            Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), system);

    probe.expectMsgEquals("[");
    probe.expectMsgEquals("0");
    probe.expectMsgEquals(",");
    probe.expectMsgEquals("1");
    probe.expectMsgEquals(",");
    probe.expectMsgEquals("2");
    probe.expectMsgEquals(",");
    probe.expectMsgEquals("3");
    probe.expectMsgEquals("]");
    future.toCompletableFuture().get(3, TimeUnit.SECONDS);
  }

  @Test
  public void mustBeAbleToUseIntersperseAndConcat() throws Exception {
    final TestKit probe = new TestKit(system);
    final Source<String, NotUsed> source =
        Source.from(List.of("0", "1", "2", "3")).intersperse(",");

    final CompletionStage<Done> future =
        Source.single(">> ")
            .concat(source)
            .runWith(Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), system);

    probe.expectMsgEquals(">> ");
    probe.expectMsgEquals("0");
    probe.expectMsgEquals(",");
    probe.expectMsgEquals("1");
    probe.expectMsgEquals(",");
    probe.expectMsgEquals("2");
    probe.expectMsgEquals(",");
    probe.expectMsgEquals("3");
    future.toCompletableFuture().get(3, TimeUnit.SECONDS);
  }

  @Test
  public void mustBeAbleToUseInterleaveAll() {
    Source<Integer, NotUsed> sourceA = Source.from(List.of(1, 2, 7, 8));
    Source<Integer, NotUsed> sourceB = Source.from(List.of(3, 4, 9));
    Source<Integer, NotUsed> sourceC = Source.from(List.of(5, 6));
    final TestSubscriber.Probe<Integer> sub =
        sourceA
            .interleaveAll(List.of(sourceB, sourceC), 2, false)
            .runWith(TestSink.create(system), system);
    sub.expectSubscription().request(9);
    sub.expectNext(1, 2, 3, 4, 5, 6, 7, 8, 9).expectComplete();
  }

  @Test
  public void mustBeAbleToUseDropWhile() throws Exception {
    final TestKit probe = new TestKit(system);
    final Source<Integer, NotUsed> source =
        Source.from(List.of(0, 1, 2, 3))
            .dropWhile(
                new Predicate<Integer>() {
                  public boolean test(Integer elem) {
                    return elem < 2;
                  }
                });

    final CompletionStage<Done> future =
        source.runWith(
            Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), system);

    probe.expectMsgEquals(2);
    probe.expectMsgEquals(3);
    future.toCompletableFuture().get(3, TimeUnit.SECONDS);
  }

  @Test
  public void mustBeAbleToUseTakeWhile() throws Exception {
    final TestKit probe = new TestKit(system);
    final Source<Integer, NotUsed> source =
        Source.from(List.of(0, 1, 2, 3))
            .takeWhile(
                new Predicate<Integer>() {
                  public boolean test(Integer elem) {
                    return elem < 2;
                  }
                });

    final CompletionStage<Done> future =
        source.runWith(
            Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), system);

    probe.expectMsgEquals(0);
    probe.expectMsgEquals(1);

    Duration duration = Duration.ofMillis(200);

    probe.expectNoMessage(duration);
    future.toCompletableFuture().get(3, TimeUnit.SECONDS);
  }

  @Test
  public void mustBeAbleToRecover() throws Exception {
    final ManualProbe<Integer> publisherProbe = TestPublisher.manualProbe(true, system);
    final TestKit probe = new TestKit(system);

    final Source<Integer, NotUsed> source =
        Source.fromPublisher(publisherProbe)
            .map(
                elem -> {
                  if (elem == 1) throw new RuntimeException("ex");
                  else return elem;
                })
            .recoverWithRetries(
                1,
                PFBuilder.<Throwable, Source<Integer, NotUsed>>create()
                    .matchAny(ex -> Source.single(0))
                    .build());

    final CompletionStage<Done> future =
        source.runWith(
            Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), system);
    final PublisherProbeSubscription<Integer> s = publisherProbe.expectSubscription();
    s.sendNext(0);
    probe.expectMsgEquals(0);
    s.sendNext(1);
    probe.expectMsgEquals(0);

    future.toCompletableFuture().get(3, TimeUnit.SECONDS);
  }

  @Test
  public void mustBeAbleToCombine() throws Exception {
    final TestKit probe = new TestKit(system);
    final Source<Integer, NotUsed> source1 = Source.from(List.of(0, 1));
    final Source<Integer, NotUsed> source2 = Source.from(List.of(2, 3));

    final Source<Integer, NotUsed> source =
        Source.combine(source1, source2, new ArrayList<>(), width -> Merge.create(width));

    final CompletionStage<Done> future =
        source.runWith(
            Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), system);

    probe.expectMsgAllOf(0, 1, 2, 3);

    future.toCompletableFuture().get(3, TimeUnit.SECONDS);
  }

  @Test
  public void mustBeAbleToCombineMat() throws Exception {
    final TestKit probe = new TestKit(system);
    final Source<Integer, BoundedSourceQueue<Integer>> source1 = Source.queue(2);
    final Source<Integer, NotUsed> source2 = Source.from(List.of(2, 3));

    // compiler to check the correct materialized value of type = BoundedSourceQueue<Integer>
    // available
    final Source<Integer, BoundedSourceQueue<Integer>> combined =
        Source.combineMat(
            source1,
            source2,
            width -> Concat.create(width),
            Keep.left()); // Keep.left() (i.e. preserve queueSource's materialized value)

    BoundedSourceQueue<Integer> queue =
        combined
            .toMat(
                Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), Keep.left())
            .run(system);

    queue.offer(0);
    queue.offer(1);
    queue.complete(); // complete queueSource so that combined with `Concat` pulls elements from
    // queueSource

    // elements from source1 (i.e. first of combined source) come first, then source2 elements, due
    // to `Concat`
    probe.expectMsgAllOf(0, 1, 2, 3);
  }

  @Test
  public void mustBeAbleToCombineN() throws Exception {
    final Source<Integer, NotUsed> source1 = Source.single(1);
    final Source<Integer, NotUsed> source2 = Source.single(2);
    final Source<Integer, NotUsed> source3 = Source.single(3);
    final List<Source<Integer, NotUsed>> sources = List.of(source1, source2, source3);
    final CompletionStage<Integer> result =
        Source.combine(sources, Concat::create)
            .runWith(Sink.collect(Collectors.toList()), system)
            .thenApply(list -> list.stream().mapToInt(l -> l).sum());
    assertEquals(6, result.toCompletableFuture().get(3, TimeUnit.SECONDS).intValue());
  }

  // Regression test for https://github.com/apache/pekko/issues/2723
  // Verifies that Source.combine with a single source correctly applies
  // type-transforming strategies (like MergeLatest), rather than bypassing
  // them with an unsafe asInstanceOf cast.
  @Test
  public void mustBeAbleToCombineSingleSourceWithMergeLatest() throws Exception {
    final List<Source<Integer, NotUsed>> sources = List.of(Source.single(1));
    final List<List<Integer>> result =
        Source.<Integer, List<Integer>, NotUsed>combine(sources, MergeLatest::create)
            .runWith(Sink.collect(Collectors.toList()), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertEquals(List.of(List.of(1)), result);
  }

  @SuppressWarnings("unchecked")
  @Test
  public void mustBeAbleToZipN() throws Exception {
    final TestKit probe = new TestKit(system);
    final Source<Integer, NotUsed> source1 = Source.from(List.of(0, 1));
    final Source<Integer, NotUsed> source2 = Source.from(List.of(2, 3));

    final List<Source<Integer, ?>> sources = List.of(source1, source2);

    final Source<List<Integer>, ?> source = Source.zipN(sources);

    final CompletionStage<Done> future =
        source.runWith(
            Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), system);

    probe.expectMsgAllOf(List.of(0, 2), List.of(1, 3));

    future.toCompletableFuture().get(3, TimeUnit.SECONDS);
  }

  @Test
  public void mustBeAbleToZipWithN() throws Exception {
    final TestKit probe = new TestKit(system);
    final Source<Integer, NotUsed> source1 = Source.from(List.of(0, 1));
    final Source<Integer, NotUsed> source2 = Source.from(List.of(2, 3));

    final List<Source<Integer, ?>> sources = List.of(source1, source2);

    final Source<Boolean, ?> source =
        Source.zipWithN(list -> Boolean.valueOf(list.contains(0)), sources);

    final CompletionStage<Done> future =
        source.runWith(
            Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), system);

    probe.expectMsgAllOf(Boolean.TRUE, Boolean.FALSE);

    future.toCompletableFuture().get(3, TimeUnit.SECONDS);
  }

  @Test
  public void mustBeAbleToCombineRestWithConcreteSourceList() throws Exception {
    final Source<Integer, NotUsed> source1 = Source.from(List.of(0, 1));
    final Source<Integer, NotUsed> source2 = Source.from(List.of(2, 3));
    // a list typed with the concrete materialized value must be accepted as is
    final List<Source<Integer, NotUsed>> rest = List.of(Source.from(List.of(4, 5)));

    final List<Integer> result =
        Source.combine(source1, source2, rest, Concat::create)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals(List.of(0, 1, 2, 3, 4, 5), result);
  }

  @Test
  public void mustBeAbleToZipNWithConcreteSourceList() throws Exception {
    final List<Source<Integer, NotUsed>> sources =
        List.of(Source.from(List.of(0, 1)), Source.from(List.of(2, 3)));

    final List<List<Integer>> result =
        Source.zipN(sources)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals(List.of(List.of(0, 2), List.of(1, 3)), result);
  }

  @Test
  public void mustBeAbleToZipWithNWithConcreteSourceList() throws Exception {
    final List<Source<Integer, NotUsed>> sources =
        List.of(Source.from(List.of(0, 1)), Source.from(List.of(2, 3)));

    final List<Integer> result =
        Source.zipWithN((List<Integer> list) -> list.get(0) + list.get(1), sources)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals(List.of(2, 4), result);
  }

  @Test
  public void mustBeAbleToMergePrioritizedNWithConcreteSourceList() throws Exception {
    final List<Pair<Source<Integer, NotUsed>, Integer>> sourcesAndPriorities =
        List.of(
            Pair.create(Source.from(List.of(0, 1)), 1), Pair.create(Source.from(List.of(2, 3)), 2));

    final List<Integer> result =
        new ArrayList<>(
            Source.mergePrioritizedN(sourcesAndPriorities, false)
                .runWith(Sink.seq(), system)
                .toCompletableFuture()
                .get(3, TimeUnit.SECONDS));
    Collections.sort(result);

    assertEquals(List.of(0, 1, 2, 3), result);
  }

  // a partial function typed with a concrete Source result must be accepted as is
  private static scala.PartialFunction<Throwable, Source<Integer, NotUsed>> recoverWithZero() {
    return PFBuilder.<Throwable, Source<Integer, NotUsed>>create()
        .match(RuntimeException.class, ex -> Source.single(0))
        .build();
  }

  private static Integer failOnTwo(Integer elem) {
    if (elem == 2) throw new RuntimeException("ex");
    else return elem;
  }

  @Test
  public void mustAcceptConcreteIterableFunctionsInSourceAndSubSourceMapConcat() throws Exception {
    // functions typed with a concrete Iterable subtype must be accepted as is
    final Function<Integer, List<Integer>> duplicate = elem -> List.of(elem, elem);
    final Creator<Function<Integer, List<Integer>>> duplicateCreator = () -> duplicate;

    assertEquals(
        List.of(1, 1, 2, 2),
        Source.from(List.of(1, 2))
            .statefulMapConcat(duplicateCreator)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));

    assertEquals(
        List.of(1, 1, 1, 1, 2, 2, 2, 2),
        Source.from(List.of(1, 2))
            .groupBy(1, elem -> 0)
            .mapConcat(duplicate)
            .statefulMapConcat(duplicateCreator)
            .mergeSubstreams()
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
  }

  @Test
  public void subSourceRecoverWithMustAcceptConcreteSourcePartialFunction() throws Exception {
    final List<Integer> result =
        Source.from(List.of(1, 2, 3))
            .groupBy(1, elem -> 0)
            .map(SourceTest::failOnTwo)
            .recoverWith(recoverWithZero())
            .mergeSubstreams()
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertEquals(List.of(1, 0), result);
  }

  @Test
  public void subSourceRecoverWithRetriesMustAcceptConcreteSourcePartialFunction()
      throws Exception {
    final List<Integer> result =
        Source.from(List.of(1, 2, 3))
            .groupBy(1, elem -> 0)
            .map(SourceTest::failOnTwo)
            .recoverWithRetries(1, recoverWithZero())
            .mergeSubstreams()
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertEquals(List.of(1, 0), result);
  }

  @Test
  public void mustAcceptConcreteFanInStrategyInCombine() throws Exception {
    // a fan-in strategy typed with a concrete Graph subtype must be accepted as is
    final Function<Integer, org.apache.pekko.stream.scaladsl.Concat<Integer>> concat =
        width -> new org.apache.pekko.stream.scaladsl.Concat<>(width);
    final List<Source<Integer, NotUsed>> sources =
        List.of(Source.from(List.of(0, 1)), Source.from(List.of(2, 3)));

    assertEquals(
        List.of(0, 1, 2, 3),
        Source.combine(sources, concat)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
  }

  @Test
  public void mustAcceptNonListIterablesOfSources() throws Exception {
    // any Iterable of Source subtypes must be accepted, not only a List
    final Deque<Source<Integer, NotUsed>> sources =
        new ArrayDeque<>(List.of(Source.from(List.of(0, 1)), Source.from(List.of(2, 3))));
    final Deque<Pair<Source<Integer, NotUsed>, Integer>> sourcesAndPriorities =
        new ArrayDeque<>(
            List.of(
                Pair.create(Source.from(List.of(0, 1)), 1),
                Pair.create(Source.from(List.of(2, 3)), 2)));

    assertEquals(
        List.of(0, 1, 2, 3, 4),
        Source.combine(
                Source.from(List.of(0, 1)),
                Source.from(List.of(2, 3)),
                new ArrayDeque<>(List.of(Source.single(4))),
                Concat::create)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(
        List.of(0, 1, 2, 3),
        Source.combine(sources, Concat::create)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(
        List.of(List.of(0, 2), List.of(1, 3)),
        Source.zipN(sources)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(
        List.of(2, 4),
        Source.zipWithN((List<Integer> list) -> list.get(0) + list.get(1), sources)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(
        Set.of(0, 1, 2, 3),
        Source.mergePrioritizedN(sourcesAndPriorities, false)
            .runWith(Sink.collect(Collectors.toSet()), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(
        Set.of(0, 1, 2, 3, 4),
        Source.single(4)
            .mergeAll(sources, false)
            .runWith(Sink.collect(Collectors.toSet()), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(
        Set.of(0, 1, 2, 3, 4),
        Source.single(4)
            .interleaveAll(sources, 1, false)
            .runWith(Sink.collect(Collectors.toSet()), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(
        Set.of(0, 1, 2, 3, 4),
        Source.single(4)
            .groupBy(1, elem -> 0)
            .mergeAll(sources, false)
            .mergeSubstreams()
            .runWith(Sink.collect(Collectors.toSet()), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(
        Set.of(0, 1, 2, 3, 4),
        Source.single(4)
            .groupBy(1, elem -> 0)
            .interleaveAll(sources, 1, false)
            .mergeSubstreams()
            .runWith(Sink.collect(Collectors.toSet()), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
  }

  @Test
  public void mustAcceptWiderAndNarrowerTypesInSourceFactories() throws Exception {
    // element types can be widened from the argument to the target type
    final Source<Number, NotUsed> fromIterable = Source.from(List.of(1, 2));
    final Source<Number, NotUsed> fromOption = Source.fromOption(Optional.of(3));
    final Source<Number, NotUsed> fromCompletionStage =
        Source.completionStage(CompletableFuture.completedFuture(4));
    // any Graph can be supplied, not only a javadsl.Source
    final CompletionStage<Graph<SourceShape<Number>, NotUsed>> futureGraph =
        CompletableFuture.completedFuture(Source.single(5));
    final Function2<Materializer, Attributes, Graph<SourceShape<Number>, NotUsed>> factory =
        (mat, attr) -> Source.single(6);

    final List<Number> result =
        fromIterable
            .concat(fromOption)
            .concat(fromCompletionStage)
            .concat(Source.completionStageSource(futureGraph))
            .concat(Source.fromMaterializer(factory))
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals(List.of(1, 2, 3, 4, 5, 6), result);
  }

  @Test
  public void mustAcceptConcreteSourceCreatorsInRecoverWith() throws Exception {
    // a creator typed with a concrete Source result must be accepted as is
    final Creator<Source<Integer, NotUsed>> recover = () -> Source.single(0);

    assertEquals(
        List.of(1, 0),
        Source.from(List.of(1, 2, 3))
            .map(SourceTest::failOnTwo)
            .recoverWith(RuntimeException.class, recover)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(
        List.of(1, 0),
        Source.from(List.of(1, 2, 3))
            .map(SourceTest::failOnTwo)
            .recoverWithRetries(1, RuntimeException.class, recover)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
  }

  @Test
  public void mustBeAbleToZipAll() {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input1 =
        List.of("A", "B", "C", "D", "new kid on the block1", "second newbie");
    final Iterable<Integer> input2 = List.of(1, 2, 3, 4);

    Source<String, NotUsed> src1 = Source.from(input1);
    Source<Integer, NotUsed> src2 = Source.from(input2);
    Sink<Pair<String, Integer>, CompletionStage<Done>> sink =
        Sink.foreach(
            new Procedure<Pair<String, Integer>>() {
              @Override
              public void apply(Pair<String, Integer> param) throws Exception {
                probe.getRef().tell(param, ActorRef.noSender());
              }
            });
    Source<Pair<String, Integer>, NotUsed> zippedSrc = src1.zipAll(src2, "MISSING", -1);
    zippedSrc.runWith(sink, system);

    List<Object> output = probe.receiveN(6);
    List<Pair<String, Integer>> expected =
        List.of(
            new Pair<>("A", 1),
            new Pair<>("B", 2),
            new Pair<>("C", 3),
            new Pair<>("D", 4),
            new Pair<>("new kid on the block1", -1),
            new Pair<>("second newbie", -1));
    assertEquals(expected, output);
  }

  @Test
  public void createEmptySource() throws Exception {
    List<Integer> actual =
        Source.empty(Integer.class).runWith(Sink.seq(), system).toCompletableFuture().get();
    assertThat(actual, is(Collections.emptyList()));
  }

  @Test
  public void cycleSourceMustGenerateSameSequenceInRepeatedFashion() throws Exception {
    // #cycle
    final Source<Integer, NotUsed> source = Source.cycle(() -> List.of(1, 2, 3).iterator());
    CompletionStage<List<Integer>> result = source.grouped(9).runWith(Sink.head(), system);
    List<Integer> emittedValues = result.toCompletableFuture().get();
    assertThat(emittedValues, is(List.of(1, 2, 3, 1, 2, 3, 1, 2, 3)));
    // #cycle
  }

  @Test
  public void cycleSourceMustStartEachMaterializationIndependently() throws Exception {
    final Source<Integer, NotUsed> source = Source.cycle(() -> List.of(11, 22, 33).iterator());
    for (int run = 0; run < 2; run++) {
      assertEquals(
          11, source.runWith(Sink.head(), system).toCompletableFuture().get(3, TimeUnit.SECONDS));
    }
  }

  @Test
  public void cycleSourceMustThrow() {
    ExecutionException exception =
        Assertions.assertThrows(
            ExecutionException.class,
            () -> {
              // #cycle-error
              Iterator<Integer> emptyIterator = List.<Integer>of().iterator();
              Source.cycle(() -> emptyIterator)
                  .runWith(Sink.head(), system)
                  // stream will be terminated with IllegalArgumentException
                  // #cycle-error
                  .toCompletableFuture()
                  .get();
            },
            "CompletableFuture.get() should throw ExecutionException");
    assertEquals(
        IllegalArgumentException.class,
        exception.getCause().getClass(),
        "The cause of ExecutionException should be IllegalArgumentException");
  }

  @Test
  public void mustBeAbleToUseMerge() throws Exception {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input1 = List.of("A", "B", "C");
    final Iterable<String> input2 = List.of("D", "E", "F");

    Source.from(input1)
        .merge(Source.from(input2))
        .runForeach(
            new Procedure<String>() {
              public void apply(String elem) {
                probe.getRef().tell(elem, ActorRef.noSender());
              }
            },
            system);

    probe.expectMsgAllOf("A", "B", "C", "D", "E", "F");
  }

  @Test
  public void mustBeAbleToUseZipWith() throws Exception {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input1 = List.of("A", "B", "C");
    final Iterable<String> input2 = List.of("D", "E", "F");

    Source.from(input1)
        .zipWith(
            Source.from(input2),
            new Function2<String, String, String>() {
              public String apply(String s1, String s2) {
                return s1 + "-" + s2;
              }
            })
        .runForeach(
            new Procedure<String>() {
              public void apply(String elem) {
                probe.getRef().tell(elem, ActorRef.noSender());
              }
            },
            system);

    probe.expectMsgEquals("A-D");
    probe.expectMsgEquals("B-E");
    probe.expectMsgEquals("C-F");
  }

  @Test
  public void mustBeAbleToUseZip() throws Exception {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input1 = List.of("A", "B", "C");
    final Iterable<String> input2 = List.of("D", "E", "F");

    Source.from(input1)
        .zip(Source.from(input2))
        .runForeach(
            new Procedure<Pair<String, String>>() {
              public void apply(Pair<String, String> elem) {
                probe.getRef().tell(elem, ActorRef.noSender());
              }
            },
            system);

    probe.expectMsgEquals(new Pair<>("A", "D"));
    probe.expectMsgEquals(new Pair<>("B", "E"));
    probe.expectMsgEquals(new Pair<>("C", "F"));
  }

  @Test
  public void mustBeAbleToUseMerge2() {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input1 = List.of("A", "B", "C");
    final Iterable<String> input2 = List.of("D", "E", "F");

    Source.from(input1)
        .merge(Source.from(input2))
        .runForeach(
            new Procedure<String>() {
              public void apply(String elem) {
                probe.getRef().tell(elem, ActorRef.noSender());
              }
            },
            system);

    probe.expectMsgAllOf("A", "B", "C", "D", "E", "F");
  }

  @Test
  public void mustBeAbleToUseMerge3() {
    final Source<Integer, NotUsed> sourceA = Source.from(List.of(1, 2, 3));
    final Source<Integer, NotUsed> sourceB = Source.from(List.of(4, 5, 6));
    final Source<Integer, NotUsed> sourceC = Source.from(List.of(7, 8, 9));
    final TestSubscriber.Probe<Integer> sub =
        sourceA.mergeAll(List.of(sourceB, sourceC), false).runWith(TestSink.create(system), system);
    sub.expectSubscription().request(9);
    sub.expectNextUnorderedN(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9)).expectComplete();
  }

  @Test
  public void mustBeAbleToUseInitialTimeout() {
    ExecutionException exception =
        Assertions.assertThrows(
            ExecutionException.class,
            () ->
                Source.maybe()
                    .initialTimeout(Duration.ofSeconds(1))
                    .runWith(Sink.head(), system)
                    .toCompletableFuture()
                    .get(3, TimeUnit.SECONDS),
            "CompletableFuture.get() should throw ExecutionException");
    assertTrue(
        TimeoutException.class.isAssignableFrom(exception.getCause().getClass()),
        "The cause of ExecutionException should be TimeoutException");
  }

  @Test
  public void mustBeAbleToUseCompletionTimeout() {
    ExecutionException exception =
        Assertions.assertThrows(
            ExecutionException.class,
            () ->
                Source.maybe()
                    .completionTimeout(Duration.ofSeconds(1))
                    .runWith(Sink.head(), system)
                    .toCompletableFuture()
                    .get(3, TimeUnit.SECONDS),
            "CompletableFuture.get() should throw ExecutionException");
    assertTrue(
        TimeoutException.class.isAssignableFrom(exception.getCause().getClass()),
        "The cause of ExecutionException should be TimeoutException");
  }

  @Test
  public void mustBeAbleToUseIdleTimeout() {
    ExecutionException exception =
        Assertions.assertThrows(
            ExecutionException.class,
            () ->
                Source.maybe()
                    .idleTimeout(Duration.ofSeconds(1))
                    .runWith(Sink.head(), system)
                    .toCompletableFuture()
                    .get(3, TimeUnit.SECONDS),
            "CompletableFuture.get() should throw ExecutionException");
    assertTrue(
        TimeoutException.class.isAssignableFrom(exception.getCause().getClass()),
        "The cause of ExecutionException should be TimeoutException");
  }

  @Test
  public void maybeCompletesWithEmptyOnDownstreamCancellation() throws Exception {
    final var result =
        Source.<Integer>maybe().toMat(TestSink.create(system), Keep.both()).run(system);
    final var future = result.first();
    final var probe = result.second();

    probe.ensureSubscription();
    assertFalse(future.isDone());
    probe.cancel();

    assertEquals(Optional.empty(), future.get(3, TimeUnit.SECONDS));
  }

  @Test
  public void maybeEmitsSuppliedValue() {
    final var result =
        Source.<Integer>maybe().toMat(TestSink.create(system), Keep.both()).run(system);
    result.second().request(1);
    assertTrue(result.first().complete(Optional.of(42)));
    result.second().expectNext(42).expectComplete();
  }

  @Test
  public void maybeCompletesWithoutElementForEmptyOptional() {
    final var result =
        Source.<Integer>maybe().toMat(TestSink.create(system), Keep.both()).run(system);
    result.second().ensureSubscription();
    assertTrue(result.first().complete(Optional.empty()));
    result.second().expectComplete();
  }

  @Test
  public void maybePropagatesSuppliedFailure() {
    final var result =
        Source.<Integer>maybe().toMat(TestSink.create(system), Keep.both()).run(system);
    final var failure = new RuntimeException("failed");
    result.second().ensureSubscription();
    assertTrue(result.first().completeExceptionally(failure));
    assertSame(failure, result.second().expectError());
  }

  @Test
  public void maybeFailsOnMaterializerShutdown() {
    final var materializer = Materializer.createMaterializer(system);
    final CompletableFuture<Optional<Integer>> future;
    try {
      final var result =
          Source.<Integer>maybe().toMat(TestSink.create(system), Keep.both()).run(materializer);
      future = result.first();
      result.second().ensureSubscription();
      assertFalse(future.isDone());
    } finally {
      materializer.shutdown();
    }

    final var failure =
        assertThrows(ExecutionException.class, () -> future.get(3, TimeUnit.SECONDS));
    assertInstanceOf(AbruptStageTerminationException.class, failure.getCause());
  }

  @Test
  public void mustBeAbleToUseIdleInject() throws Exception {
    Integer result =
        Source.<Integer>maybe()
            .keepAlive(Duration.ofSeconds(1), () -> 0)
            .takeWithin(Duration.ofMillis(1500))
            .runWith(Sink.head(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals((Object) 0, result);
  }

  public void mustSuitablyOverrideAttributeHandlingMethods() {
    @SuppressWarnings("unused")
    final Source<Integer, NotUsed> f =
        Source.single(42)
            .withAttributes(Attributes.name(""))
            .addAttributes(Attributes.asyncBoundary())
            .named("");
  }

  @Test
  public void mustBeAbleToUseThrottle() throws Exception {
    Integer result =
        Source.from(List.of(0, 1, 2))
            .throttle(10, Duration.ofSeconds(1), 10, ThrottleMode.shaping())
            .throttle(10, Duration.ofSeconds(1), 10, ThrottleMode.enforcing())
            .runWith(Sink.head(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals((Object) 0, result);
  }

  @Test
  public void mustBeAbleToUseAlsoTo() {
    final Source<Integer, NotUsed> f = Source.<Integer>empty().alsoTo(Sink.ignore());
    final Source<Integer, String> f2 =
        Source.<Integer>empty().alsoToMat(Sink.ignore(), (i, n) -> "foo");
  }

  @Test
  public void mustBeAbleToUseAlsoToWithPropagateCancellation() {
    final Source<Integer, NotUsed> f = Source.<Integer>empty().alsoTo(Sink.ignore(), false);
    final Source<Integer, NotUsed> f2 = Source.<Integer>empty().alsoTo(Sink.ignore(), true);
    final Source<Integer, String> f3 =
        Source.<Integer>empty().alsoToMat(Sink.ignore(), false, (i, n) -> "foo");
    final Source<Integer, String> f4 =
        Source.<Integer>empty().alsoToMat(Sink.ignore(), true, (i, n) -> "foo");
  }

  @Test
  public void mustBeAbleToUseAlsoToAll() {
    final Source<Integer, NotUsed> f =
        Source.<Integer>empty().alsoToAll(Sink.ignore(), Sink.ignore());
  }

  @Test
  public void mustBeAbleToUseDivertTo() {
    final Source<Integer, NotUsed> f = Source.<Integer>empty().divertTo(Sink.ignore(), e -> true);
    final Source<Integer, String> f2 =
        Source.<Integer>empty().divertToMat(Sink.ignore(), e -> true, (i, n) -> "foo");
  }

  @Test
  public void mustBeAbleToUsePreMaterialize() {
    final Pair<NotUsed, Source<Integer, NotUsed>> p =
        Source.<Integer>empty().preMaterialize(system);
  }

  @Test
  public void mustBeAbleToUseMaterializeIntoSource() throws Exception {
    final List<Integer> input = List.of(1, 2, 3);
    final Source<List<Integer>, CompletionStage<NotUsed>> source =
        Source.from(input).materializeIntoSource(Sink.seq());
    final CompletionStage<List<Integer>> resultList = source.runWith(Sink.head(), system);

    assertEquals(input, resultList.toCompletableFuture().get(1, TimeUnit.SECONDS));
  }

  @Test
  public void mustBeAbleToConvertToJavaInJava() {
    final org.apache.pekko.stream.scaladsl.Source<Integer, NotUsed> scalaSource =
        org.apache.pekko.stream.scaladsl.Source.empty();
    Source<Integer, NotUsed> javaSource = scalaSource.asJava();
  }

  @Test
  public void mustProperlyIterate() throws Exception {
    final Creator<Iterator<Boolean>> input = () -> Iterables.cycle(false, true).iterator();

    final CompletableFuture<List<Boolean>> future =
        Source.fromIterator(input).grouped(10).runWith(Sink.head(), system).toCompletableFuture();

    assertArrayEquals(
        new Boolean[] {false, true, false, true, false, true, false, true, false, true},
        future.get(1, TimeUnit.SECONDS).toArray());
  }

  @Test
  public void mustRunSourceAndIgnoreElementsItOutputsAndOnlySignalTheCompletion() throws Exception {
    final Iterator<Integer> iterator = IntStream.range(1, 10).iterator();
    final Creator<Iterator<Integer>> input = () -> iterator;
    final Done completion =
        Source.fromIterator(input)
            .map(it -> it * 10)
            .run(system)
            .toCompletableFuture()
            .get(1, TimeUnit.SECONDS);
    assertEquals(Done.getInstance(), completion);
  }

  @Test
  public void mustRunSourceAndIgnoreElementsItOutputsAndOnlySignalTheCompletionWithMaterializer()
      throws Exception {
    final Materializer materializer = Materializer.createMaterializer(system);
    final Iterator<Integer> iterator = IntStream.range(1, 10).iterator();
    final Creator<Iterator<Integer>> input = () -> iterator;
    final Done completion =
        Source.fromIterator(input)
            .map(it -> it * 10)
            .run(materializer)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertEquals(Done.getInstance(), completion);
  }

  @Test
  public void mustGenerateAFiniteFibonacciSequenceAsynchronously() {
    final List<Integer> resultList =
        Source.unfoldAsync(
                Pair.create(0, 1),
                (pair) -> {
                  if (pair.first() > 10000000) {
                    return CompletableFuture.completedFuture(Optional.empty());
                  } else {
                    return CompletableFuture.supplyAsync(
                        () ->
                            Optional.of(
                                Pair.create(
                                    Pair.create(pair.second(), pair.first() + pair.second()),
                                    pair.first())),
                        system.dispatcher());
                  }
                })
            .runFold(
                new ArrayList<Integer>(),
                (list, next) -> {
                  list.add(next);
                  return list;
                },
                system)
            .toCompletableFuture()
            .join();
    assertEquals(
        List.of(
            0, 1, 1, 2, 3, 5, 8, 13, 21, 34, 55, 89, 144, 233, 377, 610, 987, 1597, 2584, 4181,
            6765, 10946, 17711, 28657, 46368, 75025, 121393, 196418, 317811, 514229, 832040,
            1346269, 2178309, 3524578, 5702887, 9227465),
        resultList);
  }

  @Test
  public void iterateTest() throws Exception {
    final List<Integer> resultList =
        Source.iterate(0, i -> i + 1)
            .take(10)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .join();
    assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), resultList);
    final List<Integer> emptyList =
        Source.iterate(0, i -> i < 0, i -> i + 1)
            .take(10)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .join();
    assertTrue(emptyList.isEmpty());
    assertEquals(
        List.of(0, 1),
        Source.iterate(0, i -> i < 2, i -> i + 1)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(
        List.of(0),
        Source.iterate(0, i -> i == 0, i -> i + 1)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
  }

  @Test
  public void flattenOptional() throws Exception {
    // #flattenOptional
    final CompletionStage<List<Integer>> resultList =
        Source.range(1, 10)
            .map(x -> Optional.of(x).filter(n -> n % 2 == 0))
            .via(Flow.flattenOptional())
            .runWith(Sink.seq(), system);
    // #flattenOptional
    Assertions.assertEquals(
        List.of(2, 4, 6, 8, 10), resultList.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void flattenOptionalOptional() throws Exception {
    final List<Integer> resultList =
        Source.range(1, 10)
            .map(x -> Optional.of(x).filter(n -> n % 2 == 0))
            .map(Optional::ofNullable)
            .via(Flow.flattenOptional())
            .via(Flow.flattenOptional())
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    Assertions.assertEquals(List.of(2, 4, 6, 8, 10), resultList);
  }

  @Test
  public void useFlatMapPrefix() {
    final List<Integer> resultList =
        Source.range(1, 2)
            .flatMapPrefix(1, prefix -> Flow.of(Integer.class).prepend(Source.from(prefix)))
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .join();
    Assertions.assertEquals(List.of(1, 2), resultList);
  }

  @Test
  public void useFlatMapPrefixSubSource() {
    final Set<Integer> resultSet =
        Source.range(1, 2)
            .groupBy(2, i -> i % 2)
            .flatMapPrefix(1, prefix -> Flow.of(Integer.class).prepend(Source.from(prefix)))
            .mergeSubstreams()
            .runWith(Sink.collect(Collectors.toSet()), system)
            .toCompletableFuture()
            .join();
    Assertions.assertEquals(Sets.newHashSet(1, 2), resultSet);
  }

  @Test
  public void zipWithIndex() {
    final List<Pair<Integer, Long>> resultList =
        Source.range(1, 3).zipWithIndex().runWith(Sink.seq(), system).toCompletableFuture().join();
    assertEquals(List.of(Pair.create(1, 0L), Pair.create(2, 1L), Pair.create(3, 2L)), resultList);
  }

  @Test
  public void zipWithIndexOnSubSource() {
    final Set<Pair<Integer, Long>> resultSet =
        Source.range(1, 5)
            .groupBy(2, i -> i % 2)
            .zipWithIndex()
            .mergeSubstreams()
            .runWith(Sink.collect(Collectors.toSet()), system)
            .toCompletableFuture()
            .join();
    Assertions.assertEquals(
        new HashSet<>(
            List.of(
                Pair.create(1, 0L),
                Pair.create(3, 1L),
                Pair.create(5, 2L),
                Pair.create(2, 0L),
                Pair.create(4, 1L))),
        resultSet);
  }

  @Test
  public void createSourceWithCreateMethod() throws Exception {
    Source.<String>create(
            100,
            queue -> {
              queue.offer("Message1");
              queue.offer("Message2");
              queue.complete();
            })
        .runWith(TestSink.create(system), system)
        .ensureSubscription()
        .request(2)
        .expectNext("Message1", "Message2")
        .expectComplete();
  }

  @Test
  public void mustBeAbleToOnErrorComplete() {
    Source.from(List.of(1, 2))
        .map(
            elem -> {
              if (elem == 2) {
                throw new RuntimeException("ex");
              } else {
                return elem;
              }
            })
        .onErrorComplete()
        .runWith(TestSink.create(system), system)
        .request(2)
        .expectNext(1)
        .expectComplete();
  }

  @Test
  public void mustBeAbleToOnErrorContinue() {
    Source.from(List.of(1, 2))
        .map(
            elem -> {
              if (elem == 2) {
                throw new RuntimeException("ex");
              } else {
                return elem;
              }
            })
        .onErrorContinue(e -> logger().error(e, "Error encountered"))
        .runWith(TestSink.create(system), system)
        .request(2)
        .expectNext(1)
        .expectComplete();
  }

  @Test
  public void mustBeAbleToOnErrorResume() {
    Source.from(List.of(1, 2))
        .map(
            elem -> {
              if (elem == 2) {
                throw new RuntimeException("ex");
              } else {
                return elem;
              }
            })
        .onErrorResume(e -> Source.single(0))
        .runWith(TestSink.create(system), system)
        .request(2)
        .expectNext(1)
        .expectNext(0)
        .expectComplete();
  }

  @Test
  public void mustBeAbleToOnErrorCompleteWithDedicatedException() {
    Source.from(List.of(1, 2))
        .map(
            elem -> {
              if (elem == 2) {
                throw new IllegalArgumentException("ex");
              } else {
                return elem;
              }
            })
        .onErrorComplete(IllegalArgumentException.class)
        .runWith(TestSink.create(system), system)
        .request(2)
        .expectNext(1)
        .expectComplete();
  }

  @Test
  public void mustBeAbleToOnErrorContinueWithDedicatedException() {
    Source.from(List.of(1, 2))
        .map(
            elem -> {
              if (elem == 2) {
                throw new IllegalArgumentException("ex");
              } else {
                return elem;
              }
            })
        .onErrorContinue(
            IllegalArgumentException.class, e -> logger().error(e, "Error encountered"))
        .runWith(TestSink.create(system), system)
        .request(2)
        .expectNext(1)
        .expectComplete();
  }

  @Test
  public void mustBeAbleToOnErrorResumeWithDedicatedException() {
    Source.from(List.of(1, 2))
        .map(
            elem -> {
              if (elem == 2) {
                throw new IllegalArgumentException("ex");
              } else {
                return elem;
              }
            })
        .onErrorResume(IllegalArgumentException.class, e -> Source.single(0))
        .runWith(TestSink.create(system), system)
        .request(2)
        .expectNext(1)
        .expectNext(0)
        .expectComplete();
  }

  @Test
  public void mustBeAbleToFailWhenExceptionTypeNotMatch() {
    final IllegalArgumentException ex = new IllegalArgumentException("ex");
    Source.from(List.of(1, 2))
        .map(
            elem -> {
              if (elem == 2) {
                throw ex;
              } else {
                return elem;
              }
            })
        .onErrorComplete(TimeoutException.class)
        .runWith(TestSink.create(system), system)
        .request(2)
        .expectNext(1)
        .expectError(ex);
  }

  @Test
  public void mustBeAbleToFailWhenOnErrorContinueExceptionTypeNotMatch() {
    final IllegalArgumentException ex = new IllegalArgumentException("ex");
    Source.from(List.of(1, 2))
        .map(
            elem -> {
              if (elem == 2) {
                throw ex;
              } else {
                return elem;
              }
            })
        .onErrorContinue(TimeoutException.class, e -> logger().error(e, "Error encountered"))
        .runWith(TestSink.create(system), system)
        .request(2)
        .expectNext(1)
        .expectError(ex);
  }

  @Test
  public void onErrorResumeMustBeAbleToFailWhenExceptionTypeNotMatch() {
    final IllegalArgumentException ex = new IllegalArgumentException("ex");
    Source.from(List.of(1, 2))
        .map(
            elem -> {
              if (elem == 2) {
                throw ex;
              } else {
                return elem;
              }
            })
        .onErrorResume(TimeoutException.class, e -> Source.single(0))
        .runWith(TestSink.create(system), system)
        .request(2)
        .expectNext(1)
        .expectError(ex);
  }

  @Test
  public void mustBeAbleToOnErrorCompleteWithPredicate() {
    Source.from(List.of(1, 2))
        .map(
            elem -> {
              if (elem == 2) {
                throw new IllegalArgumentException("Boom");
              } else {
                return elem;
              }
            })
        .onErrorComplete(ex -> ex.getMessage().contains("Boom"))
        .runWith(TestSink.create(system), system)
        .request(2)
        .expectNext(1)
        .expectComplete();
  }

  @Test
  public void mustBeAbleToOnErrorContinueWithPredicate() {
    Source.from(List.of(1, 2))
        .map(
            elem -> {
              if (elem == 2) {
                throw new IllegalArgumentException("Boom");
              } else {
                return elem;
              }
            })
        .onErrorContinue(
            ex -> ex.getMessage().contains("Boom"), e -> logger().error(e, "Error encountered"))
        .runWith(TestSink.create(system), system)
        .request(2)
        .expectNext(1)
        .expectComplete();
  }

  @Test
  public void mustBeAbleToOnErrorResumeWithPredicate() {
    Source.from(List.of(1, 2))
        .map(
            elem -> {
              if (elem == 2) {
                throw new IllegalArgumentException("Boom");
              } else {
                return elem;
              }
            })
        .onErrorResume(ex -> ex.getMessage().contains("Boom"), e -> Source.single(0))
        .runWith(TestSink.create(system), system)
        .request(2)
        .expectNext(1)
        .expectNext(0)
        .expectComplete();
  }

  @Test
  public void mustBeAbleToCreateFromOption() throws Exception {
    final Integer value =
        Source.fromOption(Optional.of(42))
            .runWith(Sink.head(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertEquals((Integer) 42, value);
    //
    final Optional<Integer> empty =
        Source.fromOption(Optional.<Integer>empty())
            .runWith(Sink.headOption(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertEquals(Optional.empty(), empty);
  }

  @Test
  public void mustBeAbleToMapOption() throws Exception {
    final List<Integer> values =
        Source.from(List.of(1, 2, 3, 4, 5))
            .mapOption(i -> i % 2 == 0 ? Optional.of(i * 10) : Optional.empty())
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertEquals(List.of(20, 40), values);
  }

  @Test
  public void mustAcceptFunctionsOverWiderAndNarrowerTypes() throws Exception {
    // functions may accept a supertype of the element and return a subtype of the result
    final Predicate<Number> positive = n -> n.intValue() > 0;
    final Function<Object, String> describe = Object::toString;
    final Function<Object, Integer> length = o -> o.toString().length();
    final Function2<Number, Number, Integer> sum = (acc, n) -> acc.intValue() + n.intValue();

    final Integer result =
        Source.from(List.of(-1, 1, 22, 333))
            .filter(positive)
            .map(describe)
            .map(length)
            .fold(0, sum)
            .runWith(Sink.head(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertEquals(6, result);

    final String mat =
        Source.single(1).mapMaterializedValue(describe).to(Sink.ignore()).run(system);
    assertEquals(NotUsed.getInstance().toString(), mat);
  }

  @Test
  public void mustAcceptConcreteSourceCreatorsInRestartSource() throws Exception {
    // a creator typed with a concrete materialized value must be accepted as is
    final Creator<Source<Integer, NotUsed>> sourceFactory = () -> Source.single(7);
    final RestartSettings settings =
        RestartSettings.create(Duration.ofMillis(10), Duration.ofMillis(100), 0.2);

    assertEquals(
        7,
        RestartSource.withBackoff(settings, sourceFactory)
            .take(1)
            .runWith(Sink.head(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
  }

  @Test
  public void mustAcceptAsyncFunctionsReturningCompletionStagesOfSubtypes() throws Exception {
    // async functions may complete with a subtype of the element type of the resulting stream
    final Function<Integer, CompletableFuture<Integer>> twice =
        i -> CompletableFuture.completedFuture(i * 2);
    final Function2<Number, Number, CompletableFuture<Integer>> sum =
        (acc, n) -> CompletableFuture.completedFuture(acc.intValue() + n.intValue());

    final Number result =
        Source.from(List.of(1, 2, 3))
            .<Number>mapAsync(2, twice)
            .<Number>foldAsync(0, sum)
            .runWith(Sink.head(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertEquals(12, result.intValue());
  }

  @Test
  public void mustAcceptGraphsOfNarrowerAndWiderElementTypes() throws Exception {
    // sources of a subtype can be combined in, and flows and sinks of a supertype can consume
    final Source<Integer, NotUsed> integers = Source.from(List.of(1, 2));
    final Source<Double, NotUsed> doubles = Source.single(3.0);
    final Flow<Object, String, NotUsed> describe = Flow.fromFunction(Object::toString);
    final Sink<Object, CompletionStage<List<Object>>> collect = Sink.seq();

    final Source<Number, NotUsed> numbers = Source.<Number>empty().concat(integers).merge(doubles);

    assertEquals(
        List.of("1", "2", "3.0"),
        numbers
            .via(describe)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS)
            .stream()
            .sorted()
            .collect(Collectors.toList()));
    assertEquals(
        3, numbers.runWith(collect, system).toCompletableFuture().get(3, TimeUnit.SECONDS).size());
  }

  @Test
  public void mustAcceptFlowsEmittingASubtypeOfTheResultingElementType() throws Exception {
    // a flow emitting a subtype can be used where a wider output element type is expected
    final Flow<Integer, Integer, NotUsed> doubled = Flow.fromFunction(i -> i * 2);
    final Source<Number, NotUsed> numbers =
        Source.from(List.of(1, 2)).<Number, NotUsed>via(doubled);
    final Flow<Integer, Number, NotUsed> asNumbers = Flow.fromGraph(doubled);

    assertEquals(
        List.of(2, 4),
        numbers.runWith(Sink.seq(), system).toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(
        List.of(6),
        Source.single(3)
            .via(asNumbers)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
  }

  @Test
  public void mustAcceptFunctionsReturningOptionalsAndIterablesOfSubtypes() throws Exception {
    // functions may return an Optional or Iterable of a subtype of the resulting element type
    final Function<Integer, Optional<Integer>> evenOnly =
        i -> i % 2 == 0 ? Optional.of(i) : Optional.empty();
    final Function<Number, List<Integer>> twice = n -> List.of(n.intValue(), n.intValue());

    assertEquals(
        List.of(2, 2, 4, 4),
        Source.from(List.of(1, 2, 3, 4))
            .<Number>mapOption(evenOnly)
            .<Number>mapConcat(twice)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
  }
}
