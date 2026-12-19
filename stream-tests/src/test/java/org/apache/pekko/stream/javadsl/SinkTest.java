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

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.apache.pekko.Done;
import org.apache.pekko.NotUsed;
import org.apache.pekko.japi.Pair;
import org.apache.pekko.japi.function.Function;
import org.apache.pekko.japi.function.Function2;
import org.apache.pekko.stream.Attributes;
import org.apache.pekko.stream.Graph;
import org.apache.pekko.stream.Materializer;
import org.apache.pekko.stream.NeverMaterializedException;
import org.apache.pekko.stream.SinkShape;
import org.apache.pekko.stream.StreamTestJupiter;
import org.apache.pekko.stream.UniformFanOutShape;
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
import org.reactivestreams.Subscription;

public class SinkTest extends StreamTestJupiter {
  public SinkTest() {
    super(actorSystemResource);
  }

  @RegisterExtension
  static PekkoJUnitJupiterActorSystemResource actorSystemResource =
      new PekkoJUnitJupiterActorSystemResource("SinkTest", PekkoSpec.testConf());

  @Test
  public void mustBeAbleToUseFanoutPublisher() throws Exception {
    final Sink<Object, Publisher<Object>> pubSink = Sink.asPublisher(AsPublisher.WITH_FANOUT);
    @SuppressWarnings("unused")
    final Publisher<Object> publisher = Source.from(new ArrayList<>()).runWith(pubSink, system);
  }

  @Test
  public void mustBeAbleToUseFuture() throws Exception {
    final Sink<Integer, CompletionStage<Integer>> futSink = Sink.head();
    final List<Integer> list = List.of(1);
    final CompletionStage<Integer> future = Source.from(list).runWith(futSink, system);
    assertEquals(1, future.toCompletableFuture().get(1, TimeUnit.SECONDS).intValue());
  }

  @Test
  public void queueShouldReturnAnEmptyOptionalAfterTheLastElement() throws Exception {
    final SinkQueueWithCancel<String> queue = Source.single("A").runWith(Sink.queue(), system);

    assertEquals(Optional.of("A"), queue.pull().toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(Optional.empty(), queue.pull().toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void lazySinkShouldWaitForTheFirstElement() throws Exception {
    checkLazyHead(calls -> Sink.lazySink(() -> countedHead(calls)));
  }

  @Test
  public void lazyCompletionStageSinkShouldWaitForTheFirstElement() throws Exception {
    checkLazyHead(
        calls ->
            Sink.lazyCompletionStageSink(
                () -> CompletableFuture.completedFuture(countedHead(calls))));
  }

  private static Sink<Integer, CompletionStage<Integer>> countedHead(AtomicInteger calls) {
    calls.incrementAndGet();
    return Sink.head();
  }

  private void checkLazyHead(
      Function<AtomicInteger, Sink<Integer, CompletionStage<CompletionStage<Integer>>>> create)
      throws Exception {
    final var emptyCalls = new AtomicInteger();
    final var empty = Source.<Integer>empty().runWith(create.apply(emptyCalls), system);
    assertInstanceOf(NeverMaterializedException.class, failureOf(empty));
    assertEquals(0, emptyCalls.get());

    final var readError = new IllegalStateException("read failed");
    final var failedCalls = new AtomicInteger();
    final var failed = Source.<Integer>failed(readError).runWith(create.apply(failedCalls), system);
    assertSame(readError, failureOf(failed));
    assertEquals(0, failedCalls.get());

    final var calls = new AtomicInteger();
    final var outer = Source.single(42).runWith(create.apply(calls), system);
    final var head = outer.toCompletableFuture().get(3, TimeUnit.SECONDS);
    assertEquals(1, calls.get());
    assertEquals(42, head.toCompletableFuture().get(3, TimeUnit.SECONDS).intValue());
  }

  private static Throwable failureOf(CompletionStage<?> stage) {
    Throwable failure =
        assertThrows(
            ExecutionException.class, () -> stage.toCompletableFuture().get(3, TimeUnit.SECONDS));
    while ((failure instanceof ExecutionException || failure instanceof CompletionException)
        && failure.getCause() != null) {
      failure = failure.getCause();
    }
    return failure;
  }

  @Test
  public void lazySinkShouldReportAFactoryException() {
    final var calls = new AtomicInteger();
    final var openError = new IllegalStateException("open failed");
    final var sink =
        Sink.<Integer, Done>lazySink(
            () -> {
              calls.incrementAndGet();
              throw openError;
            });
    assertSame(openError, failureOf(Source.single(42).runWith(sink, system)));
    assertEquals(1, calls.get());
  }

  @Test
  public void lazyCompletionStageSinkShouldReportAFailedStage() {
    final var calls = new AtomicInteger();
    final var openError = new IllegalStateException("open failed");
    final var sink =
        Sink.<Integer, Done>lazyCompletionStageSink(
            () -> {
              calls.incrementAndGet();
              return CompletableFuture.failedFuture(openError);
            });
    assertSame(openError, failureOf(Source.single(42).runWith(sink, system)));
    assertEquals(1, calls.get());
  }

  @Test
  public void mustBeAbleToUseFold() throws Exception {
    Sink<Integer, CompletionStage<Integer>> foldSink = Sink.fold(0, (arg1, arg2) -> arg1 + arg2);
    @SuppressWarnings("unused")
    CompletionStage<Integer> integerFuture =
        Source.from(new ArrayList<Integer>()).runWith(foldSink, system);
  }

  @Test
  public void mustBeAbleToUseFoldWhile() throws Exception {
    final int result =
        Source.range(1, 10)
            .runWith(Sink.foldWhile(0, acc -> acc < 10, Integer::sum), system)
            .toCompletableFuture()
            .get(1, TimeUnit.SECONDS);
    assertEquals(10, result);
  }

  @Test
  public void mustBeAbleToUseActorRefSink() throws Exception {
    final TestKit probe = new TestKit(system);
    final Sink<Integer, ?> actorRefSink = Sink.actorRef(probe.getRef(), "done");
    Source.from(List.of(1, 2, 3)).runWith(actorRefSink, system);
    probe.expectMsgEquals(1);
    probe.expectMsgEquals(2);
    probe.expectMsgEquals(3);
    probe.expectMsgEquals("done");
  }

  @Test
  public void mustBeAbleToUseCollector() throws Exception {
    final List<Integer> list = List.of(1, 2, 3);
    final Sink<Integer, CompletionStage<List<Integer>>> collectorSink =
        StreamConverters.javaCollector(Collectors::toList);
    CompletionStage<List<Integer>> result = Source.from(list).runWith(collectorSink, system);
    assertEquals(list, result.toCompletableFuture().get(1, TimeUnit.SECONDS));
  }

  @Test
  public void mustBeAbleToUseCollectorOnSink() throws Exception {
    // #collect-to-list
    final List<Integer> list = List.of(1, 2, 3);
    CompletionStage<List<Integer>> result =
        Source.from(list).runWith(Sink.collect(Collectors.toList()), system);
    // #collect-to-list
    assertEquals(list, result.toCompletableFuture().get(1, TimeUnit.SECONDS));
  }

  @Test
  public void mustAcceptConcreteFanOutStrategyInCombine() throws Exception {
    final TestKit probe1 = new TestKit(system);
    final TestKit probe2 = new TestKit(system);
    // a fan-out strategy typed with a concrete Graph subtype must be accepted as is
    final Function<Integer, org.apache.pekko.stream.scaladsl.Broadcast<Integer>> broadcast =
        width -> new org.apache.pekko.stream.scaladsl.Broadcast<>(width, false);

    final Sink<Integer, NotUsed> sink1 = Sink.actorRef(probe1.getRef(), "done1");
    final Sink<Integer, NotUsed> sink2 = Sink.actorRef(probe2.getRef(), "done2");

    Source.single(0).runWith(Sink.combine(sink1, sink2, List.of(), broadcast), system);
    Source.single(1).runWith(Sink.combineMat(sink1, sink2, broadcast, Keep.left()), system);
    final List<CompletionStage<Integer>> heads =
        Source.single(2)
            .runWith(Sink.combine(List.of(Sink.<Integer>head(), Sink.head()), broadcast), system);

    probe1.expectMsgAllOf(0, "done1", 1, "done1");
    probe2.expectMsgAllOf(0, "done2", 1, "done2");
    for (CompletionStage<Integer> head : heads) {
      assertEquals(2, head.toCompletableFuture().get(3, TimeUnit.SECONDS));
    }
  }

  @Test
  public void mustAcceptNonListIterablesOfSinks() throws Exception {
    final TestKit probe1 = new TestKit(system);
    final TestKit probe2 = new TestKit(system);
    final TestKit probe3 = new TestKit(system);
    // any Iterable of Sink subtypes must be accepted, not only a List
    final Deque<Sink<Integer, NotUsed>> rest =
        new ArrayDeque<>(List.of(Sink.actorRef(probe3.getRef(), "done3")));
    final Deque<Sink<Integer, CompletionStage<Integer>>> heads =
        new ArrayDeque<>(List.of(Sink.head(), Sink.head()));

    Source.single(0)
        .runWith(
            Sink.combine(
                Sink.actorRef(probe1.getRef(), "done1"),
                Sink.actorRef(probe2.getRef(), "done2"),
                rest,
                Broadcast::create),
            system);
    final List<CompletionStage<Integer>> results =
        Source.single(1).runWith(Sink.combine(heads, Broadcast::create), system);

    probe1.expectMsgAllOf(0, "done1");
    probe2.expectMsgAllOf(0, "done2");
    probe3.expectMsgAllOf(0, "done3");
    for (CompletionStage<Integer> result : results) {
      assertEquals(1, result.toCompletableFuture().get(3, TimeUnit.SECONDS));
    }
  }

  @Test
  public void mustAcceptAnySinkGraphInSinkFactories() throws Exception {
    // any Graph can be supplied, not only a javadsl.Sink
    final Graph<SinkShape<Integer>, CompletionStage<Integer>> head = Sink.head();
    final Function2<Materializer, Attributes, Graph<SinkShape<Integer>, CompletionStage<Integer>>>
        factory = (mat, attr) -> head;

    assertEquals(
        1,
        Source.single(1)
            .runWith(Sink.fromMaterializer(factory), system)
            .thenCompose(m -> m)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(
        2,
        Source.single(2)
            .runWith(Sink.completionStageSink(CompletableFuture.completedFuture(head)), system)
            .thenCompose(m -> m)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(
        3,
        Source.single(3)
            .runWith(Sink.eagerCompletionStageSink(CompletableFuture.completedFuture(head)), system)
            .thenCompose(m -> m)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
  }

  @Test
  public void eagerCompletionStageSinkCanCancelWithoutEvaluatingItsSource() throws Exception {
    final CompletableFuture<Graph<SinkShape<Integer>, NotUsed>> selected =
        new CompletableFuture<>();
    final CompletableFuture<Integer> evaluated = new CompletableFuture<>();
    final Source<Integer, CompletionStage<Done>> source =
        Source.lazySingle(
                () -> {
                  evaluated.complete(1);
                  return 1;
                })
            .watchTermination(Keep.right());
    final Pair<CompletionStage<Done>, CompletionStage<NotUsed>> result =
        source.toMat(Sink.eagerCompletionStageSink(selected, 0), Keep.both()).run(system);

    selected.complete(Sink.cancelled());
    assertEquals(
        NotUsed.getInstance(), result.second().toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(Done.getInstance(), result.first().toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertFalse(evaluated.isDone());
  }

  @Test
  public void eagerCompletionStageSinkRejectsInvalidPrefetchBeforeObservingTheStage() {
    for (int invalid : new int[] {-1, 2}) {
      final CompletableFuture<Sink<Integer, NotUsed>> selected = new CompletableFuture<>();
      assertThrows(
          IllegalArgumentException.class, () -> Sink.eagerCompletionStageSink(selected, invalid));
      // No other thread completes or observes this future.
      assertEquals(0, selected.getNumberOfDependents());
    }
  }

  @Test
  public void actorRefWithBackpressureMustAcceptWiderFailureFunction() {
    final TestKit probe = new TestKit(system);
    // a failure function over a supertype of Throwable must be accepted as is
    final Function<Object, String> onFailure = Object::toString;

    Source.single(1)
        .runWith(
            Sink.actorRefWithBackpressure(probe.getRef(), "init", "ack", "done", onFailure),
            system);

    probe.expectMsgEquals("init");
    probe.reply("ack");
    probe.expectMsgEquals(1);
    probe.reply("ack");
    probe.expectMsgEquals("done");
  }

  @Test
  public void mustBeAbleToCombineRestWithConcreteSinkList() throws Exception {
    final TestKit probe1 = new TestKit(system);
    final TestKit probe2 = new TestKit(system);
    final TestKit probe3 = new TestKit(system);

    final Sink<Integer, NotUsed> sink1 = Sink.actorRef(probe1.getRef(), "done1");
    final Sink<Integer, NotUsed> sink2 = Sink.actorRef(probe2.getRef(), "done2");
    // a list typed with the concrete materialized value must be accepted as is
    final List<Sink<Integer, NotUsed>> rest = List.of(Sink.actorRef(probe3.getRef(), "done3"));

    final Sink<Integer, NotUsed> sink = Sink.combine(sink1, sink2, rest, Broadcast::create);

    Source.single(0).runWith(sink, system);

    probe1.expectMsgEquals(0);
    probe2.expectMsgEquals(0);
    probe3.expectMsgEquals(0);
    probe1.expectMsgEquals("done1");
    probe2.expectMsgEquals("done2");
    probe3.expectMsgEquals("done3");
  }

  @Test
  public void mustBeAbleToCombine() throws Exception {
    final TestKit probe1 = new TestKit(system);
    final TestKit probe2 = new TestKit(system);

    final Sink<Integer, ?> sink1 = Sink.actorRef(probe1.getRef(), "done1");
    final Sink<Integer, ?> sink2 = Sink.actorRef(probe2.getRef(), "done2");

    final Sink<Integer, ?> sink =
        Sink.combine(
            sink1,
            sink2,
            new ArrayList<Sink<Integer, ?>>(),
            new Function<Integer, Graph<UniformFanOutShape<Integer, Integer>, NotUsed>>() {
              public Graph<UniformFanOutShape<Integer, Integer>, NotUsed> apply(Integer elem) {
                return Broadcast.create(elem);
              }
            });

    Source.from(List.of(0, 1)).runWith(sink, system);

    probe1.expectMsgEquals(0);
    probe2.expectMsgEquals(0);
    probe1.expectMsgEquals(1);
    probe2.expectMsgEquals(1);

    probe1.expectMsgEquals("done1");
    probe2.expectMsgEquals("done2");
  }

  @Test
  public void mustBeAbleToUseCombineMat() {
    final Sink<Integer, TestSubscriber.Probe<Integer>> sink1 = TestSink.create(system);
    final Sink<Integer, TestSubscriber.Probe<Integer>> sink2 = TestSink.create(system);
    final Sink<Integer, Pair<TestSubscriber.Probe<Integer>, TestSubscriber.Probe<Integer>>> sink =
        Sink.combineMat(sink1, sink2, Broadcast::create, Keep.both());

    final Pair<TestSubscriber.Probe<Integer>, TestSubscriber.Probe<Integer>> subscribers =
        Source.from(List.of(0, 1)).runWith(sink, system);
    final TestSubscriber.Probe<Integer> subscriber1 = subscribers.first();
    final TestSubscriber.Probe<Integer> subscriber2 = subscribers.second();
    final Subscription sub1 = subscriber1.expectSubscription();
    final Subscription sub2 = subscriber2.expectSubscription();
    sub1.request(2);
    sub2.request(2);
    subscriber1.expectNext(0, 1).expectComplete();
    subscriber2.expectNext(0, 1).expectComplete();
  }

  @Test
  public void mustBeAbleToUseCombineMany() throws Exception {
    final Sink<Long, CompletionStage<Long>> firstSink = Sink.head();
    final Sink<Long, CompletionStage<Long>> secondSink = Sink.head();
    final Sink<Long, CompletionStage<Long>> thirdSink = Sink.head();

    final Sink<Long, List<CompletionStage<Long>>> combineSink =
        Sink.combine(List.of(firstSink, secondSink, thirdSink), Broadcast::create);
    final List<CompletionStage<Long>> results =
        Source.single(1L).toMat(combineSink, Keep.right()).run(system);
    for (CompletionStage<Long> result : results) {
      final long value = result.toCompletableFuture().get(3, TimeUnit.SECONDS);
      assertEquals(1L, value);
    }
  }

  @Test
  public void mustBeAbleToUseContramap() throws Exception {
    List<Integer> out =
        Source.range(0, 2)
            .toMat(Sink.<Integer>seq().contramap(x -> x + 1), Keep.right())
            .run(system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals(List.of(1, 2, 3), out);
  }

  @Test
  public void mustBeAbleToUsePreMaterialize() throws Exception {
    Pair<CompletionStage<String>, Sink<String, NotUsed>> pair =
        Sink.<String>head().preMaterialize(system);

    CompletableFuture<String> future = pair.first().toCompletableFuture();
    assertFalse(future.isDone()); // not yet, only once actually source attached

    String element = "element";
    Source.single(element).runWith(pair.second(), system);

    String got = future.get(3, TimeUnit.SECONDS); // should complete nicely
    assertEquals(element, got);
    assertTrue(future.isDone());
  }

  public void mustSuitablyOverrideAttributeHandlingMethods() {
    @SuppressWarnings("unused")
    final Sink<Integer, CompletionStage<Integer>> s =
        Sink.<Integer>head()
            .withAttributes(Attributes.name(""))
            .addAttributes(Attributes.asyncBoundary())
            .named("");
  }

  @Test
  public void mustBeAbleToConvertToJavaInJava() {
    final org.apache.pekko.stream.scaladsl.Sink<Integer, NotUsed> scalaSink =
        org.apache.pekko.stream.scaladsl.Sink.cancelled();
    Sink<Integer, NotUsed> javaSink = scalaSink.asJava();
  }

  @Test
  public void sinkForeachMustBeDocumented()
      throws InterruptedException, ExecutionException, TimeoutException {
    // #foreach
    Sink<Integer, CompletionStage<Done>> printlnSink = Sink.foreach(System.out::println);
    CompletionStage<Done> cs = Source.from(List.of(1, 2, 3, 4)).runWith(printlnSink, system);
    Done done = cs.toCompletableFuture().get(100, TimeUnit.MILLISECONDS);
    // will print
    // 1
    // 2
    // 3
    // 4
    // #foreach
    assertEquals(Done.done(), done);
  }

  @Test
  public void sinkMustBeAbleToUseForall()
      throws InterruptedException, ExecutionException, TimeoutException {
    CompletionStage<Boolean> cs =
        Source.from(List.of(1, 2, 3, 4)).runWith(Sink.forall(param -> param > 0), system);
    boolean allMatch = cs.toCompletableFuture().get(100, TimeUnit.MILLISECONDS);
    assertTrue(allMatch);
  }

  @Test
  public void sinkMustBeAbleToUseNoneMatch()
      throws InterruptedException, ExecutionException, TimeoutException {
    CompletionStage<Boolean> cs =
        Source.from(List.of(1, 2, 3, 4)).runWith(Sink.none(param -> param < 0), system);
    boolean noneMatch = cs.toCompletableFuture().get(100, TimeUnit.MILLISECONDS);
    assertTrue(noneMatch);
  }

  @Test
  public void sinkMustBeAbleToUseForExists()
      throws InterruptedException, ExecutionException, TimeoutException {
    CompletionStage<Boolean> cs =
        Source.from(List.of(1, 2, 3, 4)).runWith(Sink.exists(param -> param > 3), system);
    boolean anyMatch = cs.toCompletableFuture().get(100, TimeUnit.MILLISECONDS);
    assertTrue(anyMatch);
  }

  @Test
  public void sinkMustBeAbleToUseCount() {
    CompletionStage<Long> cs = Source.range(1, 10).runWith(Sink.count(), system);
    Assertions.assertEquals(10, cs.toCompletableFuture().join().longValue());
  }

  @Test
  public void mustBeAbleToUseSinkAsSource() throws Exception {
    final List<Integer> r =
        Source.range(1, 10)
            .runWith(Sink.source(), system)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(1, TimeUnit.SECONDS);
    assertEquals(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10), r);
  }

  @Test
  public void mustAcceptFunctionsOverWiderAndNarrowerTypes() throws Exception {
    // functions may accept a supertype of the element and return a subtype of the result
    final Function2<Number, Number, Integer> sum = (acc, n) -> acc.intValue() + n.intValue();
    final Function<Object, Integer> length = o -> o.toString().length();
    final Sink<String, CompletionStage<Integer>> totalLength =
        Sink.<Integer, Integer>fold(0, sum).contramap(length);

    assertEquals(
        6,
        Source.from(List.of("a", "bb", "ccc"))
            .runWith(totalLength, system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
  }

  @Test
  public void mustBeAbleToUseWatchTermination() throws Exception {
    final Pair<CompletionStage<Integer>, CompletionStage<Done>> result =
        Source.range(1, 4).runWith(Sink.<Integer>head().watchTermination(Keep.both()), system);
    assertEquals(1, result.first().toCompletableFuture().get(3, TimeUnit.SECONDS).intValue());
    assertEquals(Done.done(), result.second().toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void watchTerminationAcceptsACombinerWithWiderInputTypes() throws Exception {
    final Function2<Object, Object, CompletableFuture<Done>> observe =
        (mat, done) -> {
          assertTrue(mat instanceof CompletionStage<?>);
          assertTrue(done instanceof CompletionStage<?>);
          return ((CompletionStage<?>) done).thenApply(Done.class::cast).toCompletableFuture();
        };
    final Sink<Integer, CompletionStage<Done>> watched =
        Sink.<Integer>head().watchTermination(observe);
    assertEquals(
        Done.done(),
        Source.single(1).runWith(watched, system).toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void watchTerminationMustWorkWithCompositeSinks() throws Exception {
    final CompletionStage<Done> done =
        Source.range(1, 4)
            .runWith(Sink.<Integer>foreach(x -> {}).watchTermination(Keep.right()), system);
    assertEquals(Done.done(), done.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void watchTerminationMustWatchCancelled() throws Exception {
    final Sink<Integer, CompletionStage<Done>> watched =
        Sink.<Integer>cancelled().watchTermination(Keep.right());
    final Pair<CompletionStage<Done>, CompletionStage<Done>> result =
        Source.<Integer>maybe()
            .watchTermination(Keep.right())
            .toMat(watched, Keep.both())
            .run(system);
    assertEquals(Done.done(), result.second().toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(Done.done(), result.first().toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(
        Done.done(),
        Source.<Integer>empty()
            .runWith(watched, system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(
        Done.done(),
        Source.<Integer>failed(new RuntimeException("upstream"))
            .runWith(watched, system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
  }

  @Test
  public void watchTerminationMustPreserveEmptyCombineResult() throws Exception {
    final Sink<Integer, List<NotUsed>> empty =
        Sink.<Integer, Integer, NotUsed>combine(List.of(), Broadcast::create);
    final Pair<TestPublisher.Probe<Integer>, Pair<List<NotUsed>, CompletionStage<Done>>> result =
        TestSource.<Integer>create(system)
            .toMat(empty.watchTermination(Keep.both()), Keep.both())
            .run(system);
    assertEquals(List.of(), result.second().first());
    assertEquals(
        Done.done(), result.second().second().toCompletableFuture().get(3, TimeUnit.SECONDS));
    result.first().expectCancellation();
  }

  @Test
  public void watchTerminationMustObserveSiblingOfCancelled() throws Exception {
    final List<Integer> seen = new ArrayList<>();
    final Sink<Integer, NotUsed> sink =
        Sink.combine(
            Sink.<Integer>foreach(seen::add), Sink.cancelled(), List.of(), Broadcast::create);
    final CompletionStage<Done> done =
        Source.range(1, 3).runWith(sink.watchTermination(Keep.right()), system);
    assertEquals(Done.done(), done.toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(List.of(1, 2, 3), seen);
  }

  @Test
  public void watchTerminationMustRejectUnsupportedSinkModules() {
    assertThrows(
        IllegalArgumentException.class,
        () -> Sink.asPublisher(AsPublisher.WITHOUT_FANOUT).watchTermination(Keep.right()));
  }

  @Test
  public void watchTerminationMustObserveBothCombinedSinks() throws Exception {
    final List<Integer> left = new ArrayList<>();
    final List<Integer> right = new ArrayList<>();
    final Sink<Integer, NotUsed> combined =
        Sink.combine(
            Sink.<Integer>foreach(left::add),
            Sink.<Integer>foreach(right::add),
            List.of(),
            Broadcast::create);

    final Pair<NotUsed, CompletionStage<Done>> result =
        Source.range(1, 3).runWith(combined.watchTermination(Keep.both()), system);

    assertSame(NotUsed.getInstance(), result.first());
    assertEquals(Done.done(), result.second().toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(List.of(1, 2, 3), left);
    assertEquals(List.of(1, 2, 3), right);
  }

  @Test
  public void watchTerminationMustReportFailure() {
    final RuntimeException failure = new RuntimeException("sink failed");
    final CompletionStage<Done> done =
        Source.<Integer>failed(failure)
            .runWith(Sink.<Integer>ignore().watchTermination(Keep.right()), system);
    final ExecutionException result =
        assertThrows(
            ExecutionException.class, () -> done.toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertSame(failure, result.getCause());
  }

  @Test
  public void watchTerminationMustSucceedWhenWrappedSinkRecovers() throws Exception {
    final Sink<Integer, CompletionStage<List<Integer>>> sink =
        Flow.of(Integer.class)
            .recover(IllegalStateException.class, 42)
            .toMat(Sink.seq(), Keep.right());
    final Pair<CompletionStage<List<Integer>>, CompletionStage<Done>> result =
        Source.<Integer>failed(new IllegalStateException("recovered upstream failure"))
            .runWith(sink.watchTermination(Keep.both()), system);
    assertEquals(List.of(42), result.first().toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(Done.done(), result.second().toCompletableFuture().get(3, TimeUnit.SECONDS));
  }
}
