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

import static org.apache.pekko.Done.done;
import static org.apache.pekko.stream.testkit.StreamTestKit.PublisherProbeSubscription;
import static org.junit.jupiter.api.Assertions.*;

import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import java.time.Duration;
import java.util.Collections;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.pekko.Done;
import org.apache.pekko.NotUsed;
import org.apache.pekko.actor.ActorRef;
import org.apache.pekko.japi.JavaPartialFunction;
import org.apache.pekko.japi.Pair;
import org.apache.pekko.japi.function.*;
import org.apache.pekko.japi.pf.PFBuilder;
import org.apache.pekko.stream.*;
import org.apache.pekko.stream.javadsl.GraphDSL.Builder;
import org.apache.pekko.stream.scaladsl.FlowSpec;
import org.apache.pekko.stream.stage.*;
import org.apache.pekko.stream.testkit.TestPublisher;
import org.apache.pekko.stream.testkit.TestSubscriber;
import org.apache.pekko.stream.testkit.javadsl.TestSink;
import org.apache.pekko.stream.testkit.javadsl.TestSource;
import org.apache.pekko.testkit.PekkoJUnitJupiterActorSystemResource;
import org.apache.pekko.testkit.PekkoSpec;
import org.apache.pekko.testkit.javadsl.TestKit;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.reactivestreams.Publisher;

@SuppressWarnings({"serial", "unchecked"})
public class FlowTest extends StreamTestJupiter {
  public FlowTest() {
    super(actorSystemResource);
  }

  @RegisterExtension
  static PekkoJUnitJupiterActorSystemResource actorSystemResource =
      new PekkoJUnitJupiterActorSystemResource("FlowTest", PekkoSpec.testConf());

  interface Fruit {}

  static class Apple implements Fruit {}
  ;

  static class Orange implements Fruit {}
  ;

  public void compileOnlyUpcast() {
    Flow<Apple, Apple, NotUsed> appleFlow = null;
    Flow<Apple, Fruit, NotUsed> appleFruitFlow = Flow.upcast(appleFlow);

    Flow<Apple, Fruit, NotUsed> fruitFlow = appleFruitFlow.intersperse(new Orange());
  }

  @Test
  public void javaFlowProcessorShouldBeCreatedForEachMaterialization() throws Exception {
    final var calls = new AtomicInteger();
    final var flow =
        JavaFlowSupport.Flow.<Integer, Integer>fromProcessor(
            () -> {
              final int id = calls.incrementAndGet();
              return JavaFlowSupport.Flow.toProcessor(Flow.of(Integer.class).map(n -> n + id))
                  .run(system);
            });
    final var graph = Source.single(10).via(flow).toMat(Sink.head(), Keep.right());
    assertEquals(0, calls.get());
    assertEquals(11, graph.run(system).toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(12, graph.run(system).toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(2, calls.get());
  }

  @Test
  public void javaFlowProcessorMatShouldKeepEachProcessorsMaterializedValue() throws Exception {
    final var calls = new AtomicInteger();
    final var flow =
        JavaFlowSupport.Flow.<List<Object>, List<Object>, Object>fromProcessorMat(
            () -> {
              calls.incrementAndGet();
              final var marker = new Object();
              final var append =
                  Flow.<List<Object>>create()
                      .map(input -> Stream.concat(input.stream(), Stream.of(marker)).toList());
              return Pair.create(JavaFlowSupport.Flow.toProcessor(append).run(system), marker);
            });
    final var twice = flow.viaMat(flow, Keep.both());
    final var graph =
        Source.single(List.<Object>of())
            .viaMat(twice, Keep.right())
            .toMat(Sink.head(), Keep.both());
    final var seen = new HashSet<Object>();
    assertEquals(0, calls.get());
    for (int run = 1; run <= 2; run++) {
      final var result = graph.run(system);
      final var markers = result.first();
      final var output = result.second().toCompletableFuture().get(3, TimeUnit.SECONDS);
      assertEquals(2 * run, calls.get());
      assertEquals(2, output.size());
      assertSame(markers.first(), output.get(0));
      assertSame(markers.second(), output.get(1));
      assertTrue(seen.add(markers.first()));
      assertTrue(seen.add(markers.second()));
    }
  }

  @Test
  public void javaFlowProcessorFactoryFailureShouldOccurAtMaterialization() throws Exception {
    final Exception failure = new Exception("processor creation failed");
    final var flow =
        JavaFlowSupport.Flow.<Integer, Integer>fromProcessor(
            () -> {
              throw failure;
            });
    final var graph = Source.single(10).via(flow).to(Sink.ignore());
    assertSame(failure, assertThrows(Exception.class, () -> graph.run(system)));
  }

  @Test
  public void mustBeAbleToUseSimpleOperators() {
    final TestKit probe = new TestKit(system);
    final String[] lookup = {"a", "b", "c", "d", "e", "f"};
    final java.lang.Iterable<Integer> input = List.of(0, 1, 2, 3, 4, 5);
    final Source<Integer, NotUsed> ints = Source.from(input);
    final Flow<Integer, String, NotUsed> flow1 =
        Flow.of(Integer.class)
            .drop(2)
            .take(3)
            .takeWithin(Duration.ofSeconds(10))
            .map(
                new Function<Integer, String>() {
                  public String apply(Integer elem) {
                    return lookup[elem];
                  }
                })
            .filter(
                new Predicate<String>() {
                  public boolean test(String elem) {
                    return !elem.equals("c");
                  }
                });
    final Flow<String, String, NotUsed> flow2 =
        Flow.of(String.class)
            .grouped(2)
            .mapConcat(
                new Function<java.util.List<String>, java.lang.Iterable<String>>() {
                  public java.util.List<String> apply(java.util.List<String> elem) {
                    return elem;
                  }
                })
            .groupedWithin(100, Duration.ofMillis(50))
            .mapConcat(
                new Function<java.util.List<String>, java.lang.Iterable<String>>() {
                  public java.util.List<String> apply(java.util.List<String> elem) {
                    return elem;
                  }
                });

    ints.via(flow1.via(flow2))
        .runFold("", (acc, elem) -> acc + elem, system)
        .thenAccept(elem -> probe.getRef().tell(elem, ActorRef.noSender()));

    probe.expectMsgEquals("de");
  }

  @Test
  public void mustBeAbleToUseDoOnFirst() throws Exception {
    final var invoked = new AtomicInteger(0);
    final var future =
        Source.range(1, 10)
            .via(Flow.of(Integer.class).doOnFirst(invoked::addAndGet))
            .runWith(Sink.ignore(), system);
    future.toCompletableFuture().get(3, TimeUnit.SECONDS);
    Assertions.assertEquals(1, invoked.get());
  }

  @Test
  public void mustBeAbleToUseDoOnCancel() throws Exception {
    final var invoked = new AtomicInteger(0);
    final var promise = new CompletableFuture<Done>();
    final var future =
        Source.range(1, 10)
            .via(
                Flow.of(Integer.class)
                    .doOnCancel(
                        (ex, wasCancelledNormally) -> {
                          if (wasCancelledNormally) {
                            invoked.incrementAndGet();
                          }
                          promise.complete(done());
                        }))
            .take(5)
            .runWith(Sink.ignore(), system);
    promise.get(3, TimeUnit.SECONDS);
    future.toCompletableFuture().get(3, TimeUnit.SECONDS);
    Assertions.assertEquals(1, invoked.get());
  }

  @Test
  public void mustBeAbleToUseDoOnFirstOnEmptySource() throws Exception {
    final var invoked = new AtomicInteger(0);
    final var future =
        Source.<Integer>empty()
            .via(Flow.of(Integer.class).doOnFirst(invoked::addAndGet))
            .runWith(Sink.ignore(), system);
    future.toCompletableFuture().get(3, TimeUnit.SECONDS);
    Assertions.assertEquals(0, invoked.get());
  }

  @Test
  public void mustBeAbleToUseGroupedAdjacentBy() {
    Source.from(List.of("Hello", "Hi", "Greetings", "Hey"))
        .groupedAdjacentBy(str -> str.charAt(0))
        .runWith(TestSink.create(system), system)
        .request(4)
        .expectNext(Lists.newArrayList("Hello", "Hi"))
        .expectNext(Lists.newArrayList("Greetings"))
        .expectNext(Lists.newArrayList("Hey"))
        .expectComplete();
  }

  @Test
  public void mustBeAbleToUseGroupedAdjacentByWeighted() {
    Source.from(List.of("Hello", "HiHi", "Hi", "Hi", "Greetings", "Hey"))
        .groupedAdjacentByWeighted(str -> str.charAt(0), 4, str -> (long) str.length())
        .runWith(TestSink.create(system), system)
        .request(6)
        .expectNext(Lists.newArrayList("Hello"))
        .expectNext(Lists.newArrayList("HiHi"))
        .expectNext(Lists.newArrayList("Hi", "Hi"))
        .expectNext(Lists.newArrayList("Greetings"))
        .expectNext(Lists.newArrayList("Hey"))
        .expectComplete();
  }

  @Test
  public void mustBeAbleToUseContraMap() {
    final Source<String, NotUsed> source = Source.from(List.of("1", "2", "3"));
    final Flow<Integer, String, NotUsed> flow = Flow.fromFunction(String::valueOf);
    source
        .via(flow.contramap(Integer::valueOf))
        .runWith(TestSink.create(system), system)
        .request(3)
        .expectNext("1")
        .expectNext("2")
        .expectNext("3")
        .expectComplete();
  }

  @Test
  public void mustBeAbleToUseDiMap() {
    final Source<String, NotUsed> source = Source.from(List.of("1", "2", "3"));
    final Flow<Integer, Integer, NotUsed> flow = Flow.<Integer>create().map(elem -> elem * 2);
    source
        .via(flow.dimap(Integer::valueOf, String::valueOf))
        .runWith(TestSink.create(system), system)
        .request(3)
        .expectNext("2")
        .expectNext("4")
        .expectNext("6")
        .expectComplete();
  }

  @Test
  public void mustBeAbleToUseDropWhile() throws Exception {
    final TestKit probe = new TestKit(system);
    final Source<Integer, NotUsed> source = Source.from(List.of(0, 1, 2, 3));
    final Flow<Integer, Integer, NotUsed> flow = Flow.of(Integer.class).dropWhile(elem -> elem < 2);

    final CompletionStage<Done> future =
        source
            .via(flow)
            .runWith(Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), system);

    probe.expectMsgEquals(2);
    probe.expectMsgEquals(3);
    future.toCompletableFuture().get(3, TimeUnit.SECONDS);
  }

  @Test
  public void mustBeAbleToUseStatefulMaponcat() throws Exception {
    final TestKit probe = new TestKit(system);
    final java.lang.Iterable<Integer> input = List.of(1, 2, 3, 4, 5);
    final Source<Integer, NotUsed> ints = Source.from(input);
    final Flow<Integer, Integer, NotUsed> flow =
        Flow.of(Integer.class)
            .statefulMapConcat(
                () -> {
                  int[] state = new int[] {0};
                  return (elem) -> {
                    List<Integer> list = new ArrayList<>(Collections.nCopies(state[0], elem));
                    state[0] = elem;
                    return list;
                  };
                });

    ints.via(flow)
        .runFold("", (acc, elem) -> acc + elem, system)
        .thenAccept(elem -> probe.getRef().tell(elem, ActorRef.noSender()));

    probe.expectMsgEquals("2334445555");
  }

  @Test
  public void mustBeAbleToUseStatefulMap() throws Exception {
    final java.lang.Iterable<Integer> input = List.of(1, 2, 3, 4, 5);
    final Source<Integer, NotUsed> source = Source.from(input);
    final Flow<Integer, String, NotUsed> flow =
        Flow.of(Integer.class)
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
            .map(String::valueOf);

    final CompletionStage<String> grouped =
        source.via(flow).runFold("", (acc, elem) -> acc + elem, system);
    Assertions.assertEquals(
        "[1, 2][3, 4][5]", grouped.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void mustBeAbleToUseMapWithResource() {
    final AtomicBoolean gate = new AtomicBoolean(true);
    Source.from(List.of("1", "2", "3"))
        .via(
            Flow.of(String.class)
                .mapWithResource(
                    () -> "resource",
                    (resource, elem) -> elem,
                    (resource) -> {
                      gate.set(false);
                      return Optional.of("end");
                    }))
        .runWith(TestSink.create(system), system)
        .request(4)
        .expectNext("1", "2", "3", "end")
        .expectComplete();
    Assertions.assertFalse(gate.get());
  }

  @Test
  public void mustBeAbleToUseMapWithAutoCloseableResource() throws Exception {
    final TestKit probe = new TestKit(system);
    final AtomicInteger closed = new AtomicInteger();
    Source.from(List.of("1", "2", "3"))
        .via(
            Flow.of(String.class)
                .mapWithResource(
                    () -> (AutoCloseable) closed::incrementAndGet, (resource, elem) -> elem))
        .runWith(Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), system)
        .toCompletableFuture()
        .get(3, TimeUnit.SECONDS);

    probe.expectMsgAllOf("1", "2", "3");
    Assertions.assertEquals(1, closed.get());
  }

  @Test
  public void mustBeAbleToUseGather() throws Exception {
    final java.lang.Iterable<Integer> input = Arrays.asList(1, 2, 3, 4, 5);
    final CompletionStage<String> grouped =
        Source.from(input)
            .via(
                Flow.of(Integer.class)
                    .gather(
                        () ->
                            new Gatherer<Integer, String>() {
                              private final ArrayList<Integer> buffer = new ArrayList<>(2);

                              @Override
                              public void apply(Integer elem, GatherCollector<String> collector) {
                                buffer.add(elem);
                                if (buffer.size() == 2) {
                                  collector.push(buffer.toString());
                                  buffer.clear();
                                }
                              }

                              @Override
                              public void onComplete(GatherCollector<String> collector) {
                                if (!buffer.isEmpty()) {
                                  collector.push(buffer.toString());
                                }
                              }
                            }))
            .runFold("", (acc, elem) -> acc + elem, system);

    Assertions.assertEquals(
        "[1, 2][3, 4][5]", grouped.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void mustBeAbleToUseGatherAsDistinctUntilChanged() throws Exception {
    final CompletionStage<String> result =
        Source.from(Arrays.asList("A", "B", "B", "C", "C", "D"))
            .via(
                Flow.of(String.class)
                    .gather(
                        () ->
                            new Gatherer<String, String>() {
                              private String lastSeen = null;

                              @Override
                              public void apply(String elem, GatherCollector<String> collector) {
                                if (!elem.equals(lastSeen)) {
                                  collector.push(elem);
                                  lastSeen = elem;
                                }
                              }
                            }))
            .runFold("", (acc, elem) -> acc + elem, system);

    Assertions.assertEquals("ABCD", result.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  private static final class SubtypeGatherer implements Gatherer<Integer, Integer> {
    private int sum = 0;

    @Override
    public void apply(Integer elem, GatherCollector<Integer> collector) {
      sum += elem;
      collector.push(sum);
    }
  }

  @Test
  public void mustAcceptSubtypeCreatorInGatherAndValidateOneToOneArgs() throws Exception {
    final org.apache.pekko.japi.function.Creator<SubtypeGatherer> creator = SubtypeGatherer::new;
    final List<Integer> result =
        Source.from(Arrays.asList(1, 2, 3))
            .via(Flow.of(Integer.class).gather(creator))
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertEquals(Arrays.asList(1, 3, 6), result);

    assertThrows(NullPointerException.class, () -> Gatherers.oneToOne(null));
    assertThrows(NullPointerException.class, () -> Gatherers.oneToOne(null, () -> {}));
    assertThrows(NullPointerException.class, () -> Gatherers.oneToOne(x -> x, null));
  }

  @Test
  public void mustBeAbleToUseOneToOneGatherOnSubFlow() throws Exception {
    final AtomicInteger closed = new AtomicInteger();
    final Flow<Integer, Integer, NotUsed> flow =
        Flow.of(Integer.class)
            .groupBy(1, ignored -> 0)
            .gather(() -> Gatherers.oneToOne(elem -> elem + 10, closed::incrementAndGet))
            .mergeSubstreams();
    final CompletionStage<List<Integer>> result =
        Source.from(List.of(1, 2, 3)).via(flow).runWith(Sink.seq(), system);

    Assertions.assertEquals(
        List.of(11, 12, 13), result.toCompletableFuture().get(3, TimeUnit.SECONDS));
    Assertions.assertEquals(1, closed.get());
  }

  @Test
  public void mustBeAbleToUseFoldWhile() throws Exception {
    final int result =
        Source.range(1, 10)
            .via(Flow.of(Integer.class).foldWhile(0, acc -> acc < 10, Integer::sum))
            .toMat(Sink.head(), Keep.right())
            .run(system)
            .toCompletableFuture()
            .get(1, TimeUnit.SECONDS);
    Assertions.assertEquals(10, result);
  }

  @Test
  public void mustBeAbleToUseIntersperse() throws Exception {
    final TestKit probe = new TestKit(system);
    final Source<String, NotUsed> source = Source.from(List.of("0", "1", "2", "3"));
    final Flow<String, String, NotUsed> flow = Flow.of(String.class).intersperse("[", ",", "]");

    final CompletionStage<Done> future =
        source
            .via(flow)
            .runWith(Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), system);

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
    final Source<String, NotUsed> source = Source.from(List.of("0", "1", "2", "3"));
    final Flow<String, String, NotUsed> flow = Flow.of(String.class).intersperse(",");

    final CompletionStage<Done> future =
        Source.single(">> ")
            .concat(source.via(flow))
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
  public void mustBeAbleToUseTakeWhile() throws Exception {
    final TestKit probe = new TestKit(system);
    final Source<Integer, NotUsed> source = Source.from(List.of(0, 1, 2, 3));
    final Flow<Integer, Integer, NotUsed> flow =
        Flow.of(Integer.class)
            .takeWhile(
                new Predicate<Integer>() {
                  public boolean test(Integer elem) {
                    return elem < 2;
                  }
                });

    final CompletionStage<Done> future =
        source
            .via(flow)
            .runWith(Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), system);

    probe.expectMsgEquals(0);
    probe.expectMsgEquals(1);
    probe.expectNoMessage(Duration.ofMillis(200));
    future.toCompletableFuture().get(3, TimeUnit.SECONDS);
  }

  @Test
  public void subFlowShouldStopBeforeOrAtTheMarker() throws Exception {
    var grouped = Flow.of(String.class).groupBy(1, ignored -> 0);
    Predicate<String> notDone = text -> !text.equals("DONE");
    var exclusive = grouped.takeWhile(notDone);
    var inclusive = grouped.takeWhile(notDone, true);
    var until = grouped.takeUntil("DONE"::equals);

    var first = List.of("DONE", "after");
    assertEquals(List.of(), collectSubFlow(first, exclusive));
    assertEquals(List.of("DONE"), collectSubFlow(first, inclusive));
    assertEquals(List.of("DONE"), collectSubFlow(first, until));

    var later = List.of("data", "DONE", "after");
    assertEquals(List.of("data"), collectSubFlow(later, exclusive));
    assertEquals(List.of("data", "DONE"), collectSubFlow(later, inclusive));
    assertEquals(List.of("data", "DONE"), collectSubFlow(later, until));

    var noMarker = List.of("data");
    assertEquals(List.of("data"), collectSubFlow(noMarker, exclusive));
    assertEquals(List.of("data"), collectSubFlow(noMarker, inclusive));
    assertEquals(List.of("data"), collectSubFlow(noMarker, until));
  }

  private List<String> collectSubFlow(List<String> input, SubFlow<String, String, NotUsed> subFlow)
      throws Exception {
    return Source.from(input)
        .via(subFlow.mergeSubstreams())
        .runWith(Sink.seq(), system)
        .toCompletableFuture()
        .get(3, TimeUnit.SECONDS);
  }

  @Test
  public void mustBeAbleToUseVia() {
    final TestKit probe = new TestKit(system);
    final Iterable<Integer> input = List.of(0, 1, 2, 3, 4, 5, 6, 7);
    // duplicate each element, stop after 4 elements, and emit sum to the end
    final Flow<Integer, Integer, NotUsed> flow =
        Flow.of(Integer.class)
            .via(
                new GraphStage<FlowShape<Integer, Integer>>() {

                  public final Inlet<Integer> in = Inlet.create("in");
                  public final Outlet<Integer> out = Outlet.create("out");

                  @Override
                  public GraphStageLogic createLogic(Attributes inheritedAttributes)
                      throws Exception {
                    return new GraphStageLogic(shape()) {
                      int sum = 0;
                      int count = 0;

                      {
                        setHandler(
                            in,
                            new AbstractInHandler() {
                              @Override
                              public void onPush() throws Exception {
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
                });
    Source.from(input)
        .via(flow)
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
    final Flow<String, List<String>, NotUsed> flow =
        Flow.of(String.class)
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
        Source.from(input).via(flow).limit(10).runWith(Sink.seq(), system);
    final List<List<String>> result =
        future.toCompletableFuture().get(1, TimeUnit.SECONDS).stream()
            .sorted(Comparator.comparingInt(list -> list.get(0).charAt(0)))
            .toList();

    assertEquals(List.of(List.of("Aaa", "Abb"), List.of("Bcc"), List.of("Cdd", "Cee")), result);
  }

  @Test
  public void mustBeAbleToUseSplitWhen() throws Exception {
    final Iterable<String> input = List.of("A", "B", "C", ".", "D", ".", "E", "F");
    final Flow<String, List<String>, NotUsed> flow =
        Flow.of(String.class)
            .splitWhen(
                new Predicate<String>() {
                  public boolean test(String elem) {
                    return elem.equals(".");
                  }
                })
            .grouped(10)
            .concatSubstreams();

    final CompletionStage<List<List<String>>> future =
        Source.from(input).via(flow).limit(10).runWith(Sink.seq(), system);
    final List<List<String>> result = future.toCompletableFuture().get(1, TimeUnit.SECONDS);

    assertEquals(
        List.of(List.of("A", "B", "C"), List.of(".", "D"), List.of(".", "E", "F")), result);
  }

  @Test
  public void mustBeAbleToUseSplitAfter() throws Exception {
    final Iterable<String> input = List.of("A", "B", "C", ".", "D", ".", "E", "F");
    final Flow<String, List<String>, NotUsed> flow =
        Flow.of(String.class)
            .splitAfter(
                new Predicate<String>() {
                  public boolean test(String elem) {
                    return elem.equals(".");
                  }
                })
            .grouped(10)
            .concatSubstreams();

    final CompletionStage<List<List<String>>> future =
        Source.from(input).via(flow).limit(10).runWith(Sink.seq(), system);
    final List<List<String>> result = future.toCompletableFuture().get(1, TimeUnit.SECONDS);

    assertEquals(
        List.of(List.of("A", "B", "C", "."), List.of("D", "."), List.of("E", "F")), result);
  }

  public <T> GraphStage<FlowShape<T, T>> op() {
    return new GraphStage<FlowShape<T, T>>() {
      public final Inlet<T> in = Inlet.create("in");
      public final Outlet<T> out = Outlet.create("out");

      @Override
      public GraphStageLogic createLogic(Attributes inheritedAttributes) throws Exception {
        return new GraphStageLogic(shape()) {
          {
            setHandler(
                in,
                new AbstractInHandler() {
                  @Override
                  public void onPush() throws Exception {
                    push(out, grab(in));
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
      public FlowShape<T, T> shape() {
        return FlowShape.of(in, out);
      }
    };
  }

  @Test
  public void mustBeAbleToUseMerge() throws Exception {
    final Flow<String, String, NotUsed> f1 =
        Flow.of(String.class).via(FlowTest.this.op()).named("f1");
    final Flow<String, String, NotUsed> f2 =
        Flow.of(String.class).via(FlowTest.this.op()).named("f2");
    @SuppressWarnings("unused")
    final Flow<String, String, NotUsed> f3 =
        Flow.of(String.class).via(FlowTest.this.op()).named("f3");

    final Source<String, NotUsed> in1 = Source.from(List.of("a", "b", "c"));
    final Source<String, NotUsed> in2 = Source.from(List.of("d", "e", "f"));

    final Sink<String, Publisher<String>> publisher = Sink.asPublisher(AsPublisher.WITHOUT_FANOUT);

    final Source<String, NotUsed> source =
        Source.fromGraph(
            GraphDSL.create(
                new Function<GraphDSL.Builder<NotUsed>, SourceShape<String>>() {
                  @Override
                  public SourceShape<String> apply(Builder<NotUsed> b) throws Exception {
                    final UniformFanInShape<String, String> merge = b.add(Merge.create(2));
                    b.from(b.add(in1)).via(b.add(f1)).toInlet(merge.in(0));
                    b.from(b.add(in2)).via(b.add(f2)).toInlet(merge.in(1));
                    return new SourceShape<>(merge.out());
                  }
                }));

    // collecting
    final Publisher<String> pub = source.runWith(publisher, system);
    final CompletionStage<List<String>> all =
        Source.fromPublisher(pub).limit(100).runWith(Sink.seq(), system);

    final List<String> result = all.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals(new HashSet<Object>(List.of("a", "b", "c", "d", "e", "f")), new HashSet<>(result));
  }

  @Test
  public void mustBeAbleToUsefromSourceCompletionStage() throws Exception {
    final Flow<String, String, NotUsed> f1 =
        Flow.of(String.class).via(FlowTest.this.op()).named("f1");

    final Flow<String, String, NotUsed> f2 =
        Flow.of(String.class).via(FlowTest.this.op()).named("f2");

    @SuppressWarnings("unused")
    final Flow<String, String, NotUsed> f3 =
        Flow.of(String.class).via(FlowTest.this.op()).named("f3");

    final Source<String, NotUsed> in1 = Source.from(List.of("a", "b", "c"));
    final Source<String, NotUsed> in2 = Source.from(List.of("d", "e", "f"));

    final Sink<String, Publisher<String>> publisher = Sink.asPublisher(AsPublisher.WITHOUT_FANOUT);

    final Graph<SourceShape<String>, NotUsed> graph =
        Source.fromGraph(
            GraphDSL.create(
                new Function<GraphDSL.Builder<NotUsed>, SourceShape<String>>() {
                  @Override
                  public SourceShape<String> apply(Builder<NotUsed> b) throws Exception {
                    final UniformFanInShape<String, String> merge = b.add(Merge.create(2));
                    b.from(b.add(in1)).via(b.add(f1)).toInlet(merge.in(0));
                    b.from(b.add(in2)).via(b.add(f2)).toInlet(merge.in(1));
                    return new SourceShape<>(merge.out());
                  }
                }));

    final Supplier<Graph<SourceShape<String>, NotUsed>> fn =
        new Supplier<Graph<SourceShape<String>, NotUsed>>() {
          public Graph<SourceShape<String>, NotUsed> get() {
            return graph;
          }
        };

    final CompletionStage<Graph<SourceShape<String>, NotUsed>> stage =
        CompletableFuture.supplyAsync(fn);

    final Source<String, CompletionStage<NotUsed>> source =
        Source.completionStageSource(stage.thenApply(Source::fromGraph));

    // collecting
    final Publisher<String> pub = source.runWith(publisher, system);
    final CompletionStage<List<String>> all =
        Source.fromPublisher(pub).limit(100).runWith(Sink.seq(), system);

    final List<String> result = all.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals(new HashSet<Object>(List.of("a", "b", "c", "d", "e", "f")), new HashSet<>(result));
  }

  @Test
  public void mustBeAbleToUseZip() {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input1 = List.of("A", "B", "C");
    final Iterable<Integer> input2 = List.of(1, 2, 3);

    RunnableGraph.fromGraph(
            GraphDSL.create(
                new Function<Builder<NotUsed>, ClosedShape>() {
                  public ClosedShape apply(Builder<NotUsed> b) {
                    final Outlet<String> in1 = b.add(Source.from(input1)).out();
                    final Outlet<Integer> in2 = b.add(Source.from(input2)).out();
                    final FanInShape2<String, Integer, Pair<String, Integer>> zip =
                        b.add(Zip.create());
                    final SinkShape<Pair<String, Integer>> out =
                        b.add(
                            Sink.foreach(
                                new Procedure<Pair<String, Integer>>() {
                                  @Override
                                  public void apply(Pair<String, Integer> param) throws Exception {
                                    probe.getRef().tell(param, ActorRef.noSender());
                                  }
                                }));

                    b.from(in1).toInlet(zip.in0());
                    b.from(in2).toInlet(zip.in1());
                    b.from(zip.out()).to(out);
                    return ClosedShape.getInstance();
                  }
                }))
        .run(system);

    List<Object> output = probe.receiveN(3);
    List<Pair<String, Integer>> expected =
        List.of(new Pair<>("A", 1), new Pair<>("B", 2), new Pair<>("C", 3));
    assertEquals(expected, output);
  }

  @Test
  public void mustBeAbleToUseZipAll() {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input1 = List.of("A", "B", "C");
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
    Flow<String, Pair<String, Integer>, NotUsed> fl =
        Flow.<String>create().zipAll(src2, "MISSING", -1);
    src1.via(fl).runWith(sink, system);

    List<Object> output = probe.receiveN(4);
    List<Pair<String, Integer>> expected =
        List.of(
            new Pair<>("A", 1), new Pair<>("B", 2), new Pair<>("C", 3), new Pair<>("MISSING", 4));
    assertEquals(expected, output);
  }

  @Test
  public void mustBeAbleToUseConcat() {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input1 = List.of("A", "B", "C");
    final Iterable<String> input2 = List.of("D", "E", "F");

    final Source<String, NotUsed> in1 = Source.from(input1);
    final Source<String, NotUsed> in2 = Source.from(input2);
    final Flow<String, String, NotUsed> flow = Flow.of(String.class);
    in1.via(flow.concat(in2))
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
  public void mustBeAbleToUsePrepend() {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input1 = List.of("A", "B", "C");
    final Iterable<String> input2 = List.of("D", "E", "F");

    final Source<String, NotUsed> in1 = Source.from(input1);
    final Source<String, NotUsed> in2 = Source.from(input2);
    final Flow<String, String, NotUsed> flow = Flow.of(String.class);
    in2.via(flow.prepend(in1))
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
  public void concatLazyMatMustNotMaterializeTheLazyTailWhenCancelledBeforeHandover() {
    final var tail = Source.lazySource(() -> Source.single(2));
    final var flow = Flow.of(Integer.class).mapMaterializedValue(ignored -> "flow");
    final var run =
        Source.repeat(1)
            .viaMat(flow.concatLazyMat(tail, Keep.both()), Keep.right())
            .toMat(TestSink.<Integer>create(system), Keep.both())
            .run(system);

    assertEquals("flow", run.first().first());
    run.second().requestNext(1).cancel();
    assertNeverMaterialized(run.first().second());
  }

  @Test
  public void prependLazyMustNotMaterializeTheOriginalLazySourceWhenCancelledDuringThePrefix() {
    final var tail = Source.lazySource(() -> Source.single(2));
    final var run =
        tail.via(Flow.of(Integer.class).prependLazy(Source.repeat(1)))
            .toMat(TestSink.<Integer>create(system), Keep.both())
            .run(system);

    run.second().requestNext(1).cancel();
    assertNeverMaterialized(run.first());
  }

  @Test
  public void flowPrependLazyMatMustNotPullTheOriginalInputBeforeHandover() {
    final var tail = Source.lazySource(() -> Source.single(2));
    final var prefix = Source.repeat(1).mapMaterializedValue(ignored -> "prefix");
    final var flow =
        Flow.of(Integer.class)
            .mapMaterializedValue(ignored -> "flow")
            .prependLazyMat(prefix, Keep.both());
    final var run =
        tail.viaMat(flow, Keep.both())
            .toMat(TestSink.<Integer>create(system), Keep.both())
            .run(system);

    assertEquals(Pair.create("flow", "prefix"), run.first().second());
    run.second().requestNext(1).cancel();
    assertNeverMaterialized(run.first().first());
  }

  @Test
  public void sourcePrependLazyMatMustNotPullTheOriginalInputBeforeHandover() {
    final var tail = Source.lazySource(() -> Source.single(2));
    final var prefix = Source.repeat(1).mapMaterializedValue(ignored -> "prefix");
    final var run =
        tail.prependLazyMat(prefix, Keep.both())
            .toMat(TestSink.<Integer>create(system), Keep.both())
            .run(system);

    assertEquals("prefix", run.first().second());
    run.second().requestNext(1).cancel();
    assertNeverMaterialized(run.first().first());
  }

  @Test
  public void subFlowPrependLazyMustNotMaterializeTheLazyTailDuringThePrefix() {
    // SubFlow does not expose the materialized values of individual substreams.
    final var tailMat = new CompletableFuture<CompletionStage<NotUsed>>();
    final var tail =
        Source.lazySource(() -> Source.single(2)).mapMaterializedValue(tailMat::complete);
    final var flow =
        Flow.of(Integer.class)
            .groupBy(1, value -> 0)
            .via(Flow.fromSinkAndSource(Sink.ignore(), tail))
            .prependLazy(Source.repeat(1))
            .mergeSubstreams();

    final var out = Source.single(0).via(flow).runWith(TestSink.create(system), system);
    out.requestNext(1).cancel();
    assertNeverMaterialized(tailMat.thenCompose(mat -> mat));
  }

  private static void assertNeverMaterialized(CompletionStage<?> mat) {
    final var failure =
        assertThrows(
            ExecutionException.class, () -> mat.toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertInstanceOf(NeverMaterializedException.class, failure.getCause());
  }

  @Test
  public void mustBeAbleToUsePrefixAndTail() throws Exception {
    final TestKit probe = new TestKit(system);
    final Iterable<Integer> input = List.of(1, 2, 3, 4, 5, 6);
    final Flow<Integer, Pair<List<Integer>, Source<Integer, NotUsed>>, NotUsed> flow =
        Flow.of(Integer.class).prefixAndTail(3);
    CompletionStage<Pair<List<Integer>, Source<Integer, NotUsed>>> future =
        Source.from(input).via(flow).runWith(Sink.head(), system);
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

    final Flow<Source<Integer, NotUsed>, List<Integer>, NotUsed> flow =
        Flow.<Source<Integer, NotUsed>>create().flatMapConcat(Function.identity()).grouped(6);
    CompletionStage<List<Integer>> future =
        Source.from(mainInputs).via(flow).runWith(Sink.head(), system);

    List<Integer> result = future.toCompletableFuture().get(3, TimeUnit.SECONDS);

    assertEquals(List.of(1, 2, 3, 4, 5), result);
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

    final Flow<Source<Integer, NotUsed>, List<Integer>, NotUsed> flow =
        Flow.<Source<Integer, NotUsed>>create().flatMapMerge(3, Function.identity()).grouped(60);
    CompletionStage<List<Integer>> future =
        Source.from(mainInputs).via(flow).runWith(Sink.head(), system);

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

    final Flow<Integer, Integer, NotUsed> flow =
        Flow.<Integer>create()
            .switchMap(
                new Function<Integer, Source<Integer, NotUsed>>() {
                  @Override
                  public Source<Integer, NotUsed> apply(Integer param) throws Exception {
                    return param > 0
                        ? Source.fromIterator(substreamInputs::iterator)
                        : Source.never();
                  }
                });

    CompletionStage<List<Integer>> future =
        Source.from(mainInputs).via(flow).runWith(Sink.seq(), system);

    List<Integer> result = future.toCompletableFuture().get(3, TimeUnit.SECONDS);

    assertEquals(substreamInputs, result);
  }

  @Test
  public void mustBeAbleToUseBuffer() throws Exception {
    final TestKit probe = new TestKit(system);
    final List<String> input = List.of("A", "B", "C");
    final Flow<String, List<String>, NotUsed> flow =
        Flow.of(String.class).buffer(2, OverflowStrategy.backpressure()).grouped(4);
    final CompletionStage<List<String>> future =
        Source.from(input).via(flow).runWith(Sink.head(), system);

    List<String> result = future.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals(input, result);
  }

  @Test
  public void mustBeAbleToUseWatchTermination() throws Exception {
    final List<String> input = List.of("A", "B", "C");
    CompletionStage<Done> future =
        Source.from(input).watchTermination(Keep.right()).to(Sink.ignore()).run(system);

    assertEquals(done(), future.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  private record WatchedFlow(
      TestPublisher.Probe<Integer> upstream,
      CompletableFuture<Done> termination,
      TestSubscriber.Probe<Integer> downstream) {}

  private WatchedFlow watchOpenFlow() {
    final var probes =
        TestSource.<Integer>create(system)
            .viaMat(Flow.of(Integer.class).watchTermination(Keep.right()), Keep.both())
            .toMat(TestSink.<Integer>create(system), Keep.both())
            .run(system);
    final var upstream = probes.first().first();
    final var downstream = probes.second();
    downstream.request(1);
    upstream.sendNext(1);
    downstream.expectNext(1);
    return new WatchedFlow(upstream, probes.first().second().toCompletableFuture(), downstream);
  }

  @Test
  public void watchTerminationShouldSucceedOnOrdinaryCancellation() throws Exception {
    final var flow = watchOpenFlow();
    flow.downstream().cancel();
    flow.upstream().expectCancellation();
    assertEquals(done(), flow.termination().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void watchTerminationShouldReportDownstreamCancellationCause() {
    final var flow = watchOpenFlow();
    final var cause = new RuntimeException("downstream");
    flow.downstream().cancel(cause);
    flow.upstream().expectCancellationWithCause(cause);
    final var failure =
        assertThrows(ExecutionException.class, () -> flow.termination().get(3, TimeUnit.SECONDS));
    assertSame(cause, failure.getCause());
  }

  @Test
  public void watchTerminationShouldReportUpstreamFailure() {
    final var flow = watchOpenFlow();
    final var cause = new RuntimeException("upstream");
    flow.upstream().sendError(cause);
    assertSame(cause, flow.downstream().expectError());
    final var failure =
        assertThrows(ExecutionException.class, () -> flow.termination().get(3, TimeUnit.SECONDS));
    assertSame(cause, failure.getCause());
  }

  @Test
  public void mustBeAbleToUseConflate() throws Exception {
    final TestKit probe = new TestKit(system);
    final List<String> input = List.of("A", "B", "C");
    final Flow<String, String, NotUsed> flow =
        Flow.of(String.class)
            .conflateWithSeed(
                new Function<String, String>() {
                  @Override
                  public String apply(String s) throws Exception {
                    return s;
                  }
                },
                new Function2<String, String, String>() {
                  @Override
                  public String apply(String aggr, String in) throws Exception {
                    return aggr + in;
                  }
                });
    CompletionStage<String> future =
        Source.from(input).via(flow).runFold("", (aggr, in) -> aggr + in, system);
    String result = future.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals("ABC", result);

    final Flow<String, String, NotUsed> flow2 = Flow.of(String.class).conflate((a, b) -> a + b);

    CompletionStage<String> future2 =
        Source.from(input).via(flow2).runFold("", (a, b) -> a + b, system);
    String result2 = future2.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals("ABC", result2);
  }

  @Test
  public void mustBeAbleToUseBatch() throws Exception {
    final TestKit probe = new TestKit(system);
    final List<String> input = List.of("A", "B", "C");
    final Flow<String, String, NotUsed> flow =
        Flow.of(String.class)
            .batch(
                3L,
                new Function<String, String>() {
                  @Override
                  public String apply(String s) throws Exception {
                    return s;
                  }
                },
                new Function2<String, String, String>() {
                  @Override
                  public String apply(String aggr, String in) throws Exception {
                    return aggr + in;
                  }
                });
    CompletionStage<String> future =
        Source.from(input).via(flow).runFold("", (aggr, in) -> aggr + in, system);
    String result = future.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals("ABC", result);
  }

  @Test
  public void mustBeAbleToUseBatchWeighted() throws Exception {
    final TestKit probe = new TestKit(system);
    final List<String> input = List.of("A", "B", "C");
    final Flow<String, String, NotUsed> flow =
        Flow.of(String.class)
            .batchWeighted(
                3L,
                new Function<String, java.lang.Long>() {
                  @Override
                  public java.lang.Long apply(String s) throws Exception {
                    return 1L;
                  }
                },
                new Function<String, String>() {
                  @Override
                  public String apply(String s) throws Exception {
                    return s;
                  }
                },
                new Function2<String, String, String>() {
                  @Override
                  public String apply(String aggr, String in) throws Exception {
                    return aggr + in;
                  }
                });
    CompletionStage<String> future =
        Source.from(input).via(flow).runFold("", (aggr, in) -> aggr + in, system);
    String result = future.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals("ABC", result);
  }

  @Test
  public void mustBeAbleToUseExpand() throws Exception {
    final TestKit probe = new TestKit(system);
    final List<String> input = List.of("A", "B", "C");
    final Flow<String, String, NotUsed> flow =
        Flow.of(String.class).expand(in -> Stream.iterate(in, i -> i).iterator());
    final Sink<String, CompletionStage<String>> sink = Sink.head();
    CompletionStage<String> future = Source.from(input).via(flow).runWith(sink, system);
    String result = future.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals("A", result);
  }

  @Test
  public void mustBeAbleToUseMapAsync() throws Exception {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input = List.of("a", "b", "c");
    final Flow<String, String, NotUsed> flow =
        Flow.of(String.class)
            .mapAsync(4, elem -> CompletableFuture.completedFuture(elem.toUpperCase()));
    Source.from(input)
        .via(flow)
        .runForeach(
            new Procedure<String>() {
              public void apply(String elem) {
                probe.getRef().tell(elem, ActorRef.noSender());
              }
            },
            system);
    probe.expectMsgEquals("A");
    probe.expectMsgEquals("B");
    probe.expectMsgEquals("C");
  }

  @Test
  public void mustBeAbleToUseMapAsyncForFutureWithNullResult() throws Exception {
    final Iterable<Integer> input = List.of(1, 2, 3);
    Flow<Integer, Void, NotUsed> flow =
        Flow.of(Integer.class).mapAsync(1, x -> CompletableFuture.completedFuture(null));
    List<Void> result =
        Source.from(input)
            .via(flow)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals(0, result.size());
  }

  @Test
  public void mustBeAbleToUseMapAsyncPartitioned() throws Exception {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input = List.of("2c", "1a", "1b");
    final Flow<String, String, NotUsed> flow =
        Flow.of(String.class)
            .mapAsyncPartitioned(
                4,
                elem -> elem.substring(0, 1),
                (elem, p) -> CompletableFuture.completedFuture(elem.toUpperCase()));
    Source.from(input)
        .via(flow)
        .runForeach(
            new Procedure<String>() {
              public void apply(String elem) {
                probe.getRef().tell(elem, ActorRef.noSender());
              }
            },
            system);
    probe.expectMsgEquals("2C");
    probe.expectMsgEquals("1A");
    probe.expectMsgEquals("1B");
  }

  @Test
  public void mustBeAbleToUseMapAsyncPartitionedUnordered() throws Exception {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input = List.of("1a", "1b", "2c");
    final Flow<String, String, NotUsed> flow =
        Flow.of(String.class)
            .mapAsyncPartitionedUnordered(
                4,
                elem -> elem.substring(0, 1),
                (elem, p) -> CompletableFuture.completedFuture(elem.toUpperCase()));
    Source.from(input)
        .via(flow)
        .runForeach(
            new Procedure<String>() {
              public void apply(String elem) {
                probe.getRef().tell(elem, ActorRef.noSender());
              }
            },
            system);
    probe.expectMsgEquals("1A");
    probe.expectMsgEquals("1B");
    probe.expectMsgEquals("2C");
  }

  @Test
  public void mustBeAbleToUseCollect() {
    Source.from(List.of(1, 2, 3, 4, 5))
        .collect(
            PFBuilder.<Integer, Integer>create()
                .match(Integer.class, elem -> elem % 2 != 0, elem -> elem)
                .build())
        .runWith(TestSink.create(system), system)
        .ensureSubscription()
        .request(5)
        .expectNext(1, 3, 5)
        .expectComplete();
  }

  @Test
  public void mustBeAbleToUseCollectWhile() {
    Source.from(List.of(1, 3, 5, 6, 7, 8, 9))
        .collectWhile(
            PFBuilder.<Integer, Integer>create()
                .match(Integer.class, elem -> elem % 2 != 0, elem -> elem)
                .build())
        .runWith(TestSink.create(system), system)
        .ensureSubscription()
        .request(5)
        .expectNextN(List.of(1, 3, 5))
        .expectComplete();
  }

  @Test
  public void mustBeAbleToUseCollectFirst() {
    Source.from(List.of(Optional.of(1), Optional.<Integer>empty(), Optional.of(2), Optional.of(3)))
        .collectFirst(
            PFBuilder.<Optional<Integer>, Integer>create()
                .match(
                    Optional.class,
                    elem -> elem.isPresent() && (Integer) elem.get() % 2 == 0,
                    elem -> (Integer) elem.get())
                .build())
        .runWith(TestSink.create(system), system)
        .ensureSubscription()
        .request(4)
        .expectNext(2)
        .expectComplete();
  }

  @Test
  public void mustBeAbleToUseCollectType() throws Exception {
    final TestKit probe = new TestKit(system);
    final Iterable<FlowSpec.Fruit> input = List.of(new FlowSpec.Apple(), new FlowSpec.Orange());

    Source.from(input)
        .via(Flow.of(FlowSpec.Fruit.class).collectType(FlowSpec.Apple.class))
        .runForeach((apple) -> probe.getRef().tell(apple, ActorRef.noSender()), system);
    probe.<Apple>expectMsgAnyClassOf(FlowSpec.Apple.class);
  }

  @Test
  public void mustBeAbleToRecover() throws Exception {
    final TestPublisher.ManualProbe<Integer> publisherProbe =
        TestPublisher.manualProbe(true, system);
    final TestKit probe = new TestKit(system);

    final Source<Integer, NotUsed> source = Source.fromPublisher(publisherProbe);
    final Flow<Integer, Integer, NotUsed> flow =
        Flow.of(Integer.class)
            .map(
                elem -> {
                  if (elem == 2) throw new RuntimeException("ex");
                  else return elem;
                })
            .recoverWithRetries(
                1,
                new JavaPartialFunction<Throwable, Graph<SourceShape<Integer>, NotUsed>>() {
                  public Graph<SourceShape<Integer>, NotUsed> apply(
                      Throwable elem, boolean isCheck) {
                    if (isCheck) return Source.empty();
                    return Source.single(0);
                  }
                });

    final CompletionStage<Done> future =
        source
            .via(flow)
            .runWith(Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), system);

    final PublisherProbeSubscription<Integer> s = publisherProbe.expectSubscription();

    s.sendNext(0);
    probe.expectMsgEquals(0);
    s.sendNext(1);
    probe.expectMsgEquals(1);
    s.sendNext(2);
    probe.expectMsgEquals(0);
    future.toCompletableFuture().get(3, TimeUnit.SECONDS);
  }

  @Test
  public void mustBeAbleToRecoverClass() throws Exception {
    final TestPublisher.ManualProbe<Integer> publisherProbe =
        TestPublisher.manualProbe(true, system);
    final TestKit probe = new TestKit(system);

    final Source<Integer, NotUsed> source = Source.fromPublisher(publisherProbe);
    final Flow<Integer, Integer, NotUsed> flow =
        Flow.of(Integer.class)
            .map(
                elem -> {
                  if (elem == 2) throw new RuntimeException("ex");
                  else return elem;
                })
            .recoverWithRetries(1, RuntimeException.class, () -> Source.single(0));

    final CompletionStage<Done> future =
        source
            .via(flow)
            .runWith(Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), system);

    final PublisherProbeSubscription<Integer> s = publisherProbe.expectSubscription();

    s.sendNext(0);
    probe.expectMsgEquals(0);
    s.sendNext(1);
    probe.expectMsgEquals(1);
    s.sendNext(2);
    probe.expectMsgEquals(0);
    future.toCompletableFuture().get(3, TimeUnit.SECONDS);
  }

  @Test
  public void mustBeAbleToRecoverWithSource() throws Exception {
    final TestPublisher.ManualProbe<Integer> publisherProbe =
        TestPublisher.manualProbe(true, system);
    final TestKit probe = new TestKit(system);
    final Iterable<Integer> recover = List.of(55, 0);

    final Source<Integer, NotUsed> source = Source.fromPublisher(publisherProbe);
    final Flow<Integer, Integer, NotUsed> flow =
        Flow.of(Integer.class)
            .map(
                elem -> {
                  if (elem == 2) throw new RuntimeException("ex");
                  else return elem;
                })
            .recoverWith(
                new JavaPartialFunction<Throwable, Source<Integer, NotUsed>>() {
                  public Source<Integer, NotUsed> apply(Throwable elem, boolean isCheck) {
                    if (isCheck) return null;
                    return Source.from(recover);
                  }
                });

    final CompletionStage<Done> future =
        source
            .via(flow)
            .runWith(Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), system);

    final PublisherProbeSubscription<Integer> s = publisherProbe.expectSubscription();

    s.sendNext(0);
    probe.expectMsgEquals(0);
    s.sendNext(1);
    probe.expectMsgEquals(1);
    s.sendNext(2);
    probe.expectMsgEquals(55);
    probe.expectMsgEquals(0);
    future.toCompletableFuture().get(3, TimeUnit.SECONDS);
  }

  @Test
  public void mustBeAbleToRecoverWithClass() throws Exception {
    final TestPublisher.ManualProbe<Integer> publisherProbe =
        TestPublisher.manualProbe(true, system);
    final TestKit probe = new TestKit(system);
    final Iterable<Integer> recover = List.of(55, 0);
    final int maxRetries = 10;

    final Source<Integer, NotUsed> source = Source.fromPublisher(publisherProbe);
    final Flow<Integer, Integer, NotUsed> flow =
        Flow.of(Integer.class)
            .map(
                elem -> {
                  if (elem == 2) throw new RuntimeException("ex");
                  else return elem;
                })
            .recoverWithRetries(maxRetries, RuntimeException.class, () -> Source.from(recover));

    final CompletionStage<Done> future =
        source
            .via(flow)
            .runWith(Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), system);

    final PublisherProbeSubscription<Integer> s = publisherProbe.expectSubscription();

    s.sendNext(0);
    probe.expectMsgEquals(0);
    s.sendNext(1);
    probe.expectMsgEquals(1);
    s.sendNext(2);
    probe.expectMsgEquals(55);
    probe.expectMsgEquals(0);
    future.toCompletableFuture().get(3, TimeUnit.SECONDS);
  }

  @Test
  public void mustBeAbleToRecoverWithRetries() throws Exception {
    final TestPublisher.ManualProbe<Integer> publisherProbe =
        TestPublisher.manualProbe(true, system);
    final TestKit probe = new TestKit(system);
    final Iterable<Integer> recover = List.of(55, 0);

    final Source<Integer, NotUsed> source = Source.fromPublisher(publisherProbe);
    final Flow<Integer, Integer, NotUsed> flow =
        Flow.of(Integer.class)
            .map(
                elem -> {
                  if (elem == 2) throw new RuntimeException("ex");
                  else return elem;
                })
            .recoverWithRetries(
                3,
                PFBuilder.<Throwable, Graph<SourceShape<Integer>, NotUsed>>create()
                    .match(RuntimeException.class, ex -> Source.from(recover))
                    .build());

    final CompletionStage<Done> future =
        source
            .via(flow)
            .runWith(Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), system);

    final PublisherProbeSubscription<Integer> s = publisherProbe.expectSubscription();

    s.sendNext(0);
    probe.expectMsgEquals(0);
    s.sendNext(1);
    probe.expectMsgEquals(1);
    s.sendNext(2);
    probe.expectMsgEquals(55);
    probe.expectMsgEquals(0);
    future.toCompletableFuture().get(3, TimeUnit.SECONDS);
  }

  @Test
  public void mustBeAbleToRecoverWithRetriesClass() throws Exception {
    final TestPublisher.ManualProbe<Integer> publisherProbe =
        TestPublisher.manualProbe(true, system);
    final TestKit probe = new TestKit(system);
    final Iterable<Integer> recover = List.of(55, 0);

    final Source<Integer, NotUsed> source = Source.fromPublisher(publisherProbe);
    final Flow<Integer, Integer, NotUsed> flow =
        Flow.of(Integer.class)
            .map(
                elem -> {
                  if (elem == 2) throw new RuntimeException("ex");
                  else return elem;
                })
            .recoverWithRetries(3, RuntimeException.class, () -> Source.from(recover));

    final CompletionStage<Done> future =
        source
            .via(flow)
            .runWith(Sink.foreach(elem -> probe.getRef().tell(elem, ActorRef.noSender())), system);

    final PublisherProbeSubscription<Integer> s = publisherProbe.expectSubscription();

    s.sendNext(0);
    probe.expectMsgEquals(0);
    s.sendNext(1);
    probe.expectMsgEquals(1);
    s.sendNext(2);
    probe.expectMsgEquals(55);
    probe.expectMsgEquals(0);
    future.toCompletableFuture().get(3, TimeUnit.SECONDS);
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
        .via(Flow.of(Integer.class).onErrorComplete())
        .runWith(TestSink.create(system), system)
        .request(2)
        .expectNext(1)
        .expectComplete();
  }

  @Test
  public void mustBeAbleToOnErrorContinue() {
    Source.from(List.of(1, 2))
        .via(
            Flow.of(Integer.class)
                .map(
                    elem -> {
                      if (elem == 2) {
                        throw new RuntimeException("ex");
                      } else {
                        return elem;
                      }
                    })
                .onErrorContinue(error -> logger().error(error, "Error occurred")))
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
        .via(Flow.of(Integer.class).onErrorResume(e -> Source.single(0)))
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
        .via(Flow.of(Integer.class).onErrorComplete(IllegalArgumentException.class))
        .runWith(TestSink.create(system), system)
        .request(2)
        .expectNext(1)
        .expectComplete();
  }

  @Test
  public void mustBeAbleToOnErrorContinueWithDedicatedException() {
    Source.from(List.of(1, 2))
        .via(
            Flow.of(Integer.class)
                .map(
                    elem -> {
                      if (elem == 2) {
                        throw new IllegalArgumentException("ex");
                      } else {
                        return elem;
                      }
                    })
                .onErrorContinue(
                    IllegalArgumentException.class,
                    error -> logger().error(error, "Error occurred")))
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
        .via(
            Flow.of(Integer.class)
                .onErrorResume(IllegalArgumentException.class, e -> Source.single(0)))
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
        .via(Flow.of(Integer.class).onErrorComplete(TimeoutException.class))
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
        .via(
            Flow.of(Integer.class)
                .onErrorContinue(
                    TimeoutException.class, error -> logger().error(error, "Error occurred")))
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
        .via(Flow.of(Integer.class).onErrorResume(TimeoutException.class, e -> Source.single(0)))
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
        .via(Flow.of(Integer.class).onErrorComplete(ex -> ex.getMessage().contains("Boom")))
        .runWith(TestSink.create(system), system)
        .request(2)
        .expectNext(1)
        .expectComplete();
  }

  @Test
  public void mustBeAbleToOnErrorContinueWithPredicate() {
    Source.from(List.of(1, 2))
        .via(
            Flow.of(Integer.class)
                .map(
                    elem -> {
                      if (elem == 2) {
                        throw new IllegalArgumentException("Boom");
                      } else {
                        return elem;
                      }
                    })
                .onErrorContinue(
                    ex -> ex.getMessage().contains("Boom"),
                    error -> logger().error(error, "Error occurred")))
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
        .via(
            Flow.of(Integer.class)
                .onErrorResume(ex -> ex.getMessage().contains("Boom"), e -> Source.single(0)))
        .runWith(TestSink.create(system), system)
        .request(2)
        .expectNext(1)
        .expectNext(0)
        .expectComplete();
  }

  @Test
  public void mustBeAbleToMapErrorClass() {
    final String head = "foo";
    final Source<Optional<String>, NotUsed> source =
        Source.from(List.of(Optional.of(head), Optional.empty()));
    final IllegalArgumentException boom = new IllegalArgumentException("boom");
    final Flow<Optional<String>, String, NotUsed> flow =
        Flow.<Optional<String>, String>fromFunction(Optional::get)
            .mapError(NoSuchElementException.class, (NoSuchElementException e) -> boom);

    source
        .via(flow)
        .runWith(TestSink.create(system), system)
        .request(2)
        .expectNext(head)
        .expectError(boom);
  }

  @Test
  public void mustBeAbleToMapErrorClassExactly() {
    final Source<String, NotUsed> source = Source.single("foo");
    final Flow<String, Character, NotUsed> flow =
        Flow.<String, Character>fromFunction(str -> str.charAt(-1))
            .mapError(NoSuchElementException.class, IllegalArgumentException::new);

    final Throwable actual =
        source.via(flow).runWith(TestSink.create(system), system).request(1).expectError();
    assertInstanceOf(IndexOutOfBoundsException.class, actual);
  }

  @Test
  public void mustBeAbleToMapErrorSuperClass() {
    final String head = "foo";
    final Source<Optional<String>, NotUsed> source =
        Source.from(List.of(Optional.of(head), Optional.empty()));
    final IllegalArgumentException boom = new IllegalArgumentException("boom");
    final Flow<Optional<String>, String, NotUsed> flow =
        Flow.<Optional<String>, String>fromFunction(Optional::get)
            .mapError(RuntimeException.class, (RuntimeException e) -> boom);

    source
        .via(flow)
        .runWith(TestSink.create(system), system)
        .request(2)
        .expectNext(head)
        .expectError(boom);
  }

  @Test
  public void mustBeAbleToMaterializeIdentityWithJavaFlow() throws Exception {
    final TestKit probe = new TestKit(system);
    final List<String> input = List.of("A", "B", "C");

    Flow<String, String, NotUsed> otherFlow = Flow.of(String.class);

    Flow<String, String, NotUsed> myFlow = Flow.of(String.class).via(otherFlow);
    Source.from(input)
        .via(myFlow)
        .runWith(
            Sink.foreach(
                new Procedure<String>() { // Scala Future
                  public void apply(String elem) {
                    probe.getRef().tell(elem, ActorRef.noSender());
                  }
                }),
            system);

    probe.expectMsgAllOf("A", "B", "C");
  }

  @Test
  public void mustBeAbleToMaterializeIdentityToJavaSink() throws Exception {
    final TestKit probe = new TestKit(system);
    final List<String> input = List.of("A", "B", "C");
    Flow<String, String, NotUsed> otherFlow = Flow.of(String.class);

    Sink<String, NotUsed> sink =
        Flow.of(String.class)
            .to(
                otherFlow.to(
                    Sink.foreach(
                        new Procedure<String>() { // Scala Future
                          public void apply(String elem) {
                            probe.getRef().tell(elem, ActorRef.noSender());
                          }
                        })));

    Source.from(input).to(sink).run(system);
    probe.expectMsgAllOf("A", "B", "C");
  }

  @Test
  public void mustBeAbleToBroadcastEagerCancel() throws Exception {
    final Sink<String, NotUsed> sink =
        Sink.fromGraph(
            GraphDSL.create(
                new Function<GraphDSL.Builder<NotUsed>, SinkShape<String>>() {
                  @Override
                  public SinkShape<String> apply(Builder<NotUsed> b) throws Exception {
                    final UniformFanOutShape<String, String> broadcast =
                        b.add(Broadcast.create(2, true));
                    final SinkShape<String> out1 = b.add(Sink.cancelled());
                    final SinkShape<String> out2 = b.add(Sink.ignore());
                    b.from(broadcast.out(0)).to(out1);
                    b.from(broadcast.out(1)).to(out2);
                    return new SinkShape<>(broadcast.in());
                  }
                }));

    final TestKit probe = new TestKit(system);
    @SuppressWarnings("deprecation")
    Source<String, ActorRef> source =
        Source.actorRef(
            msg -> Optional.empty(), msg -> Optional.empty(), 1, OverflowStrategy.dropHead());
    final ActorRef actor = source.toMat(sink, Keep.left()).run(system);
    probe.watch(actor);
    probe.expectTerminated(actor);
  }

  @Test
  public void mustBeAbleToUseZipWith() throws Exception {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input1 = List.of("A", "B", "C");
    final Iterable<String> input2 = List.of("D", "E", "F");

    Source.from(input1)
        .via(
            Flow.of(String.class)
                .zipWith(
                    Source.from(input2),
                    new Function2<String, String, String>() {
                      public String apply(String s1, String s2) {
                        return s1 + "-" + s2;
                      }
                    }))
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
  public void mustBeAbleToUseZip2() throws Exception {
    final TestKit probe = new TestKit(system);
    final Iterable<String> input1 = List.of("A", "B", "C");
    final Iterable<String> input2 = List.of("D", "E", "F");

    Source.from(input1)
        .via(Flow.of(String.class).zip(Source.from(input2)))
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
        .via(Flow.of(String.class).merge(Source.from(input2)))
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
  public void mustBeAbleToUseInitialTimeout() {
    ExecutionException executionException =
        Assertions.assertThrows(
            ExecutionException.class,
            () ->
                Source.<Integer>maybe()
                    .via(Flow.of(Integer.class).initialTimeout(Duration.ofSeconds(1)))
                    .runWith(Sink.head(), system)
                    .toCompletableFuture()
                    .get(3, TimeUnit.SECONDS));
    assertTrue(
        TimeoutException.class.isAssignableFrom(executionException.getCause().getClass()),
        "A TimeoutException was expected");
  }

  @Test
  public void mustBeAbleToUseCompletionTimeout() {
    ExecutionException executionException =
        Assertions.assertThrows(
            ExecutionException.class,
            () ->
                Source.<Integer>maybe()
                    .via(Flow.of(Integer.class).completionTimeout(Duration.ofSeconds(1)))
                    .runWith(Sink.head(), system)
                    .toCompletableFuture()
                    .get(3, TimeUnit.SECONDS));
    assertTrue(
        TimeoutException.class.isAssignableFrom(executionException.getCause().getClass()),
        "A TimeoutException was expected");
  }

  @Test
  public void mustBeAbleToUseIdleTimeout() {
    ExecutionException executionException =
        Assertions.assertThrows(
            ExecutionException.class,
            () ->
                Source.<Integer>maybe()
                    .via(Flow.of(Integer.class).idleTimeout(Duration.ofSeconds(1)))
                    .runWith(Sink.head(), system)
                    .toCompletableFuture()
                    .get(3, TimeUnit.SECONDS));
    assertTrue(
        TimeoutException.class.isAssignableFrom(executionException.getCause().getClass()),
        "A TimeoutException was expected");
  }

  @Test
  public void mustBeAbleToUseKeepAlive() throws Exception {
    Integer result =
        Source.<Integer>maybe()
            .via(
                Flow.of(Integer.class).keepAlive(Duration.ofSeconds(1), (Creator<Integer>) () -> 0))
            .takeWithin(Duration.ofMillis(1500))
            .runWith(Sink.head(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals((Object) 0, result);
  }

  @Test
  public void shouldBePossibleToCreateFromFunction() throws Exception {
    List<Integer> out =
        Source.range(0, 2)
            .via(Flow.fromFunction((Integer x) -> x + 1))
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals(List.of(1, 2, 3), out);
  }

  @Test
  public void mustSuitablyOverrideAttributeHandlingMethods() {
    @SuppressWarnings("unused")
    final Flow<Integer, Integer, NotUsed> f =
        Flow.of(Integer.class)
            .withAttributes(Attributes.name(""))
            .addAttributes(Attributes.asyncBoundary())
            .named("");
  }

  @Test
  public void mustBeAbleToUseAlsoTo() {
    final Flow<Integer, Integer, NotUsed> f = Flow.of(Integer.class).alsoTo(Sink.ignore());
    final Flow<Integer, Integer, String> f2 =
        Flow.of(Integer.class).alsoToMat(Sink.ignore(), (i, n) -> "foo");
  }

  @Test
  public void mustBeAbleToUseAlsoToWithPropagateCancellation() {
    final Flow<Integer, Integer, NotUsed> f = Flow.of(Integer.class).alsoTo(Sink.ignore(), false);
    final Flow<Integer, Integer, NotUsed> f2 = Flow.of(Integer.class).alsoTo(Sink.ignore(), true);
    final Flow<Integer, Integer, String> f3 =
        Flow.of(Integer.class).alsoToMat(Sink.ignore(), false, (i, n) -> "foo");
    final Flow<Integer, Integer, String> f4 =
        Flow.of(Integer.class).alsoToMat(Sink.ignore(), true, (i, n) -> "foo");
  }

  @Test
  public void mustBeAbleToUseAlsoToAll() {
    final Flow<Integer, Integer, NotUsed> f =
        Flow.of(Integer.class).alsoToAll(Sink.ignore(), Sink.ignore());
  }

  @Test
  public void mustBeAbleToUseDivertTo() {
    final Flow<Integer, Integer, NotUsed> f =
        Flow.of(Integer.class).divertTo(Sink.ignore(), e -> true);
    final Flow<Integer, Integer, String> f2 =
        Flow.of(Integer.class).divertToMat(Sink.ignore(), e -> true, (i, n) -> "foo");
  }

  @Test
  public void mustBeAbleToUseMaterializeIntoSource() throws Exception {
    final Flow<Integer, Integer, NotUsed> flow = Flow.create();

    final Source<List<Integer>, CompletionStage<NotUsed>> source =
        flow.map(i -> i * 2).materializeIntoSource(Source.from(List.of(1, 2, 3)), Sink.seq());

    final CompletionStage<List<Integer>> resultList = source.runWith(Sink.head(), system);

    assertEquals(List.of(2, 4, 6), resultList.toCompletableFuture().get(1, TimeUnit.SECONDS));
  }

  @Test
  public void mustBeAbleToUseLazyInit() throws Exception {
    final CompletionStage<Flow<Integer, Integer, NotUsed>> future = new CompletableFuture<>();
    future.toCompletableFuture().complete(Flow.fromFunction((id) -> id));
    Integer result =
        Source.range(1, 10)
            .via(Flow.lazyCompletionStageFlow(() -> future))
            .runWith(Sink.head(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals((Object) 1, result);
  }

  @Test
  public void mustBeAbleToConvertToJavaInJava() {
    final org.apache.pekko.stream.scaladsl.Flow<Integer, Integer, NotUsed> scalaFlow =
        org.apache.pekko.stream.scaladsl.Flow.apply();
    Flow<Integer, Integer, NotUsed> javaFlow = scalaFlow.asJava();
  }

  @Test
  public void useFlatMapPrefix() {
    final List<Integer> resultList =
        Source.range(1, 2)
            .via(
                Flow.of(Integer.class)
                    .flatMapPrefix(
                        1, prefix -> Flow.of(Integer.class).prepend(Source.from(prefix))))
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .join();
    Assertions.assertEquals(List.of(1, 2), resultList);
  }

  @Test
  public void useFlatMapPrefixSubSource() {
    final Set<Integer> resultSet =
        Source.range(1, 2)
            .via(
                Flow.of(Integer.class)
                    .groupBy(2, i -> i % 2)
                    .flatMapPrefix(1, prefix -> Flow.of(Integer.class).prepend(Source.from(prefix)))
                    .mergeSubstreams())
            .runWith(Sink.collect(Collectors.toSet()), system)
            .toCompletableFuture()
            .join();
    Assertions.assertEquals(Sets.newHashSet(1, 2), resultSet);
  }

  @Test
  public void mustAcceptConcreteIterableFunctionsInMapConcatAndStatefulMapConcat()
      throws Exception {
    // functions typed with a concrete Iterable subtype must be accepted as is
    final Function<Integer, List<Integer>> duplicate = elem -> List.of(elem, elem);
    final Creator<Function<Integer, List<Integer>>> duplicateCreator = () -> duplicate;

    final List<Integer> flowResult =
        Source.from(List.of(1, 2))
            .via(Flow.of(Integer.class).mapConcat(duplicate).statefulMapConcat(duplicateCreator))
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertEquals(List.of(1, 1, 1, 1, 2, 2, 2, 2), flowResult);

    final List<Integer> subFlowResult =
        Source.from(List.of(1, 2))
            .via(
                Flow.of(Integer.class)
                    .groupBy(1, elem -> 0)
                    .mapConcat(duplicate)
                    .statefulMapConcat(duplicateCreator)
                    .mergeSubstreams())
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertEquals(List.of(1, 1, 1, 1, 2, 2, 2, 2), subFlowResult);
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
  public void flowRecoverWithRetriesMustAcceptConcreteSourcePartialFunction() throws Exception {
    final List<Integer> result =
        Source.from(List.of(1, 2, 3))
            .via(
                Flow.of(Integer.class)
                    .map(FlowTest::failOnTwo)
                    .recoverWithRetries(1, recoverWithZero()))
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertEquals(List.of(1, 0), result);
  }

  @Test
  public void subFlowRecoverWithMustAcceptConcreteSourcePartialFunction() throws Exception {
    final List<Integer> result =
        Source.from(List.of(1, 2, 3))
            .via(
                Flow.of(Integer.class)
                    .groupBy(1, elem -> 0)
                    .map(FlowTest::failOnTwo)
                    .recoverWith(recoverWithZero())
                    .mergeSubstreams())
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertEquals(List.of(1, 0), result);
  }

  @Test
  public void subFlowRecoverWithRetriesMustAcceptConcreteSourcePartialFunction() throws Exception {
    final List<Integer> result =
        Source.from(List.of(1, 2, 3))
            .via(
                Flow.of(Integer.class)
                    .groupBy(1, elem -> 0)
                    .map(FlowTest::failOnTwo)
                    .recoverWithRetries(1, recoverWithZero())
                    .mergeSubstreams())
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertEquals(List.of(1, 0), result);
  }

  @Test
  public void mustAcceptNonListIterablesOfSourcesInFlowAndSubFlow() throws Exception {
    // any Iterable of Source subtypes must be accepted, not only a List
    final Deque<Source<Integer, NotUsed>> sources =
        new ArrayDeque<>(List.of(Source.from(List.of(0, 1)), Source.from(List.of(2, 3))));

    assertEquals(
        Set.of(0, 1, 2, 3, 4),
        Source.single(4)
            .via(Flow.of(Integer.class).mergeAll(sources, false))
            .runWith(Sink.collect(Collectors.toSet()), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(
        Set.of(0, 1, 2, 3, 4),
        Source.single(4)
            .via(Flow.of(Integer.class).interleaveAll(sources, 1, false))
            .runWith(Sink.collect(Collectors.toSet()), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(
        Set.of(0, 1, 2, 3, 4),
        Source.single(4)
            .via(
                Flow.of(Integer.class)
                    .groupBy(1, elem -> 0)
                    .mergeAll(sources, false)
                    .mergeSubstreams())
            .runWith(Sink.collect(Collectors.toSet()), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(
        Set.of(0, 1, 2, 3, 4),
        Source.single(4)
            .via(
                Flow.of(Integer.class)
                    .groupBy(1, elem -> 0)
                    .interleaveAll(sources, 1, false)
                    .mergeSubstreams())
            .runWith(Sink.collect(Collectors.toSet()), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
  }

  @Test
  public void mustAcceptAnyFlowGraphInFlowFactories() throws Exception {
    // any Graph can be supplied, not only a javadsl.Flow
    final Graph<FlowShape<Integer, Integer>, NotUsed> doubler =
        Flow.of(Integer.class).map(elem -> elem * 2);
    final CompletionStage<Graph<FlowShape<Integer, Integer>, NotUsed>> futureGraph =
        CompletableFuture.completedFuture(doubler);
    final Function2<Materializer, Attributes, Graph<FlowShape<Integer, Integer>, NotUsed>> factory =
        (mat, attr) -> doubler;

    final List<Integer> result =
        Source.from(List.of(1, 2))
            .via(Flow.completionStageFlow(futureGraph))
            .via(Flow.fromMaterializer(factory))
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals(List.of(4, 8), result);
  }

  @Test
  public void flowRecoverWithMustAcceptConcreteSourceCreator() throws Exception {
    // a creator typed with a concrete Source result must be accepted as is
    final Creator<Source<Integer, NotUsed>> recover = () -> Source.single(0);

    assertEquals(
        List.of(1, 0),
        Source.from(List.of(1, 2, 3))
            .via(
                Flow.of(Integer.class)
                    .map(FlowTest::failOnTwo)
                    .recoverWith(RuntimeException.class, recover))
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(
        List.of(1, 0),
        Source.from(List.of(1, 2, 3))
            .via(
                Flow.of(Integer.class)
                    .map(FlowTest::failOnTwo)
                    .recoverWithRetries(1, RuntimeException.class, recover))
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
  }

  @Test
  public void zipWithIndex() {
    final List<Integer> input = List.of(1, 2, 3);
    final List<Pair<Integer, Long>> expected =
        List.of(new Pair<>(1, 0L), new Pair<>(2, 1L), new Pair<>(3, 2L));

    final List<Pair<Integer, Long>> result =
        Source.from(input)
            .via(Flow.of(Integer.class).zipWithIndex())
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .join();

    assertEquals(expected, result);
  }

  @Test
  public void zipWithIndexInSubFlow() {

    final Set<Pair<Integer, Long>> resultSet =
        Source.range(1, 5)
            .via(Flow.of(Integer.class).groupBy(2, i -> i % 2).zipWithIndex().mergeSubstreams())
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
  public void mustAcceptFunctionsOverWiderAndNarrowerTypes() throws Exception {
    // functions may accept a supertype of the element and return a subtype of the result
    final Predicate<CharSequence> nonEmpty = s -> s.length() > 0;
    final Function<Object, Integer> length = o -> o.toString().length();
    final Function<Object, Boolean> isEven = o -> o.toString().length() % 2 == 0;
    final Function2<Number, Number, Integer> sum = (acc, n) -> acc.intValue() + n.intValue();

    final Flow<String, Number, NotUsed> lengths = Flow.fromFunction(length);
    final Flow<String, Integer, NotUsed> flow =
        Flow.of(String.class)
            .filter(nonEmpty)
            .groupBy(2, isEven)
            .filter(nonEmpty)
            .mergeSubstreams()
            .via(lengths)
            .fold(0, sum);

    assertEquals(
        6,
        Source.from(List.of("a", "", "bb", "ccc"))
            .via(flow)
            .runWith(Sink.head(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
  }

  @Test
  public void mustAcceptFlowsEmittingASubtypeOfTheResultingElementType() throws Exception {
    // flows emitting a subtype can be used where a wider output element type is expected
    final Flow<Integer, Integer, NotUsed> doubled = Flow.of(Integer.class).map(i -> i * 2);
    final Flow<String, String, NotUsed> shout = Flow.of(String.class).map(s -> s + "!");

    final Flow<Integer, Number, NotUsed> numbers =
        Flow.of(Integer.class).<Number, NotUsed>via(doubled);
    final BidiFlow<Integer, Number, String, CharSequence, NotUsed> bidi =
        BidiFlow.fromFlows(doubled, shout);
    final Flow<Integer, Number, NotUsed> viaBuilder =
        Flow.fromGraph(
            GraphDSL.create(
                builder -> {
                  final FlowShape<Integer, Integer> in = builder.add(Flow.of(Integer.class));
                  final Outlet<Number> out =
                      builder.from(in).<Number>via(builder.add(doubled)).out();
                  return new FlowShape<>(in.in(), out);
                }));

    assertEquals(
        List.of(2, 4),
        Source.from(List.of(1, 2))
            .via(numbers)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(
        List.of(6),
        Source.single(3)
            .via(viaBuilder)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    final Flow<Integer, CharSequence, NotUsed> roundTrip =
        bidi.atop(BidiFlow.fromFlows(Flow.of(Number.class), Flow.of(String.class)))
            .join(Flow.<Number, String>fromFunction(Object::toString));
    assertEquals(
        List.of("8!"),
        Source.single(4)
            .via(roundTrip)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
  }
}
