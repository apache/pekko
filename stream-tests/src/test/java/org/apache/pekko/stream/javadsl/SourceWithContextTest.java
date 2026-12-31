/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.stream.javadsl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.pekko.NotUsed;
import org.apache.pekko.japi.Pair;
import org.apache.pekko.japi.function.Creator;
import org.apache.pekko.japi.pf.PFBuilder;
import org.apache.pekko.stream.ActorAttributes;
import org.apache.pekko.stream.Attributes;
import org.apache.pekko.stream.ClosedShape;
import org.apache.pekko.stream.RestartSettings;
import org.apache.pekko.stream.StreamTestJupiter;
import org.apache.pekko.testkit.PekkoJUnitJupiterActorSystemResource;
import org.apache.pekko.testkit.PekkoSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

public class SourceWithContextTest extends StreamTestJupiter {

  public SourceWithContextTest() {
    super(actorSystemResource);
  }

  @RegisterExtension
  static PekkoJUnitJupiterActorSystemResource actorSystemResource =
      new PekkoJUnitJupiterActorSystemResource("SourceWithContextTest", PekkoSpec.testConf());

  @Test
  public void mustKeepTheContextDslWhenConfiguringSourceAndFlowAttributes() throws Exception {
    final String dispatcher = "pekko.actor.default-dispatcher";
    final var source =
        SourceWithContext.fromPairs(
                Source.<Pair<Integer, String>, NotUsed>fromMaterializer(
                        (mat, attrs) -> {
                          assertEquals(
                              new Attributes.InputBuffer(8, 8),
                              attrs.getMandatoryAttribute(Attributes.InputBuffer.class));
                          return Source.single(Pair.create(1, "ctx"));
                        })
                    .withAttributes(Attributes.inputBuffer(8, 8)))
            .withAttributes(Attributes.inputBuffer(4, 4))
            .addAttributes(Attributes.name("source"))
            .named("pair-source")
            .async()
            .async(dispatcher)
            .async(dispatcher, 4);
    final var flow =
        FlowWithContext.fromPairs(
                Flow.<Pair<Integer, String>, Pair<Integer, String>, NotUsed>fromMaterializer(
                        (mat, attrs) -> {
                          assertEquals(
                              new Attributes.InputBuffer(4, 4),
                              attrs.getMandatoryAttribute(Attributes.InputBuffer.class));
                          return Flow.create();
                        })
                    .withAttributes(Attributes.inputBuffer(2, 2)))
            .withAttributes(Attributes.inputBuffer(4, 4))
            .addAttributes(Attributes.name("flow"))
            .named("pair-flow")
            .async()
            .async(dispatcher)
            .async(dispatcher, 4);

    Pair<Integer, String> result =
        source
            .mapContext(ctx -> ctx + "-source")
            .via(flow.map(n -> n + 1).mapContext(ctx -> ctx + "-flow"))
            .runWith(Sink.head(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);
    assertEquals(Pair.create(2, "ctx-source-flow"), result);
  }

  @Test
  public void mustAccumulateAttributesAtTheContextGraphLevel() throws Exception {
    final String dispatcher = "pekko.actor.default-dispatcher";
    final String blockingDispatcher = "pekko.actor.default-blocking-io-dispatcher";
    final var source =
        SourceWithContext.fromPairs(
                Source.<Pair<Integer, String>, NotUsed>fromMaterializer(
                    (mat, attrs) -> {
                      assertEffectiveAttributes(attrs, "pair-source", dispatcher);
                      return Source.single(Pair.create(1, "ctx"));
                    }))
            .withAttributes(Attributes.name("discarded"))
            .withAttributes(Attributes.inputBuffer(16, 16))
            .mapMaterializedValue(ignored -> "source-mat")
            .via(Flow.<Pair<Integer, String>>create())
            .addAttributes(Attributes.name("first"))
            .async(blockingDispatcher, 8)
            .named("pair-source")
            .async()
            .async(dispatcher, 4);
    final var flow =
        FlowWithContext.fromPairs(
                Flow.<Pair<Integer, String>, Pair<Integer, String>, NotUsed>fromMaterializer(
                    (mat, attrs) -> {
                      assertEffectiveAttributes(attrs, "pair-flow", dispatcher);
                      return Flow.create();
                    }))
            .withAttributes(Attributes.name("discarded"))
            .withAttributes(Attributes.inputBuffer(16, 16))
            .mapMaterializedValue(ignored -> "flow-mat")
            .via(Flow.<Pair<Integer, String>>create())
            .addAttributes(Attributes.name("first"))
            .async(blockingDispatcher, 8)
            .named("pair-flow")
            .async()
            .async(dispatcher, 4);

    assertEffectiveAttributes(source.getAttributes(), "pair-source", dispatcher);
    assertEffectiveAttributes(flow.getAttributes(), "pair-flow", dispatcher);
    for (Attributes attrs : List.of(source.getAttributes(), flow.getAttributes())) {
      assertEquals(
          List.of(
              new ActorAttributes.Dispatcher(dispatcher),
              new ActorAttributes.Dispatcher(blockingDispatcher)),
          attrs.getAttributeList(ActorAttributes.Dispatcher.class));
      assertEquals(
          3,
          Collections.frequency(
              attrs.getAttributeList(), Attributes.asyncBoundary().getAttributeList().get(0)));
    }
    final var materialized =
        source
            .asSource()
            .viaMat(flow.asFlow(), Keep.both())
            .toMat(Sink.head(), Keep.both())
            .run(system);
    assertEquals(Pair.create("source-mat", "flow-mat"), materialized.first());
    assertEquals(
        Pair.create(1, "ctx"),
        materialized.second().toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  private static void assertEffectiveAttributes(Attributes attrs, String name, String dispatcher) {
    assertEquals(
        new Attributes.InputBuffer(4, 4),
        attrs.getMandatoryAttribute(Attributes.InputBuffer.class));
    assertEquals(
        new ActorAttributes.Dispatcher(dispatcher),
        attrs.getMandatoryAttribute(ActorAttributes.Dispatcher.class));
    assertFalse(
        attrs.getAttributeList(Attributes.Name.class).contains(new Attributes.Name("discarded")));
    assertEquals(
        List.of(new Attributes.Name(name), new Attributes.Name("first")),
        attrs.getAttributeList(Attributes.Name.class).stream()
            .filter(n -> n.n().equals(name) || n.n().equals("first"))
            .collect(java.util.stream.Collectors.toList()));
  }

  @Test
  public void mustConfigureThePairFlowWithoutAddingAnAttributeScope() throws Exception {
    final var pairFlow =
        Flow.<Pair<Integer, String>, Pair<Integer, String>, NotUsed>fromMaterializer(
                (mat, attrs) -> {
                  final int size = attrs.getMandatoryAttribute(Attributes.InputBuffer.class).max();
                  return Flow.<Pair<Integer, String>>create()
                      .map(p -> Pair.create(size, p.second()));
                })
            .withAttributes(Attributes.inputBuffer(2, 2));
    final var flow = FlowWithContext.fromPairs(pairFlow);
    final var buffer = Attributes.inputBuffer(4, 4);
    final var replaced = flow.withAttributes(buffer);
    final var added = flow.addAttributes(buffer);
    assertEquals(
        List.of(new Attributes.InputBuffer(4, 4)),
        replaced.getAttributes().getAttributeList(Attributes.InputBuffer.class));
    assertEquals(
        List.of(new Attributes.InputBuffer(4, 4), new Attributes.InputBuffer(2, 2)),
        added.getAttributes().getAttributeList(Attributes.InputBuffer.class));
    assertEquals(List.of(Pair.create(4, "ctx")), runWithOnePair(replaced));
    assertEquals(List.of(Pair.create(4, "ctx")), runWithOnePair(added));

    final var next =
        Flow.<Pair<Integer, String>, Pair<Integer, String>, NotUsed>fromMaterializer(
            (mat, attrs) -> {
              final int size = attrs.getMandatoryAttribute(Attributes.InputBuffer.class).max();
              return Flow.<Pair<Integer, String>>create()
                  .map(p -> Pair.create(p.first(), p.second() + "-" + size));
            });
    assertEquals(
        List.of(Pair.create(2, "ctx-4")), runWithOnePair(flow.via(next).withAttributes(buffer)));
  }

  private List<Pair<Integer, String>> runWithOnePair(
      FlowWithContext<Integer, String, Integer, String, ?> flow) throws Exception {
    return Source.single(Pair.create(1, "ctx"))
        .via(flow.asFlow())
        .runWith(Sink.seq(), system)
        .toCompletableFuture()
        .get(3, TimeUnit.SECONDS);
  }

  @Test
  public void mustComposeRealPairStagesAndKeepTheirOwnAttributes() throws Exception {
    final var source =
        SourceWithContext.fromPairs(
                Source.<Pair<Integer, String>, NotUsed>fromMaterializer(
                    (mat, attrs) -> {
                      assertEquals(
                          new Attributes.InputBuffer(4, 4),
                          attrs.getMandatoryAttribute(Attributes.InputBuffer.class));
                      return Source.single(Pair.create(1, "ctx"));
                    }))
            .withAttributes(Attributes.inputBuffer(4, 4));
    final var matCount = new AtomicInteger();
    final var pairFlow =
        Flow.<Pair<Integer, String>>create()
            .withAttributes(Attributes.name("not-the-canonical-identity"))
            .mapMaterializedValue(ignored -> matCount.incrementAndGet())
            .via(
                Flow.<Pair<Integer, String>, Pair<Integer, String>, NotUsed>fromMaterializer(
                        (mat, attrs) -> {
                          assertEquals(
                              new Attributes.InputBuffer(2, 2),
                              attrs.getMandatoryAttribute(Attributes.InputBuffer.class));
                          return Flow.<Pair<Integer, String>>create()
                              .map(pair -> Pair.create(pair.first() + 1, pair.second() + "-inner"));
                        })
                    .withAttributes(Attributes.inputBuffer(2, 2)));
    final var composed = source.via(pairFlow).addAttributes(Attributes.inputBuffer(8, 8));
    assertEquals(
        new Attributes.InputBuffer(8, 8),
        composed.getAttributes().getMandatoryAttribute(Attributes.InputBuffer.class));
    assertEquals(
        Pair.create(2, "ctx-inner"),
        composed.runWith(Sink.head(), system).toCompletableFuture().get(3, TimeUnit.SECONDS));
    assertEquals(1, matCount.get());
  }

  @Test
  public void mustIgnoreEmptyNamesAndAddedAttributesWithoutChangingAnExistingScope() {
    final var flow =
        FlowWithContext.fromPairs(
            Flow.<Pair<Integer, String>>create()
                .map(pair -> pair)
                .withAttributes(Attributes.inputBuffer(2, 2)));
    final var expected = new Attributes.InputBuffer(2, 2);
    assertEquals(
        expected, flow.getAttributes().getMandatoryAttribute(Attributes.InputBuffer.class));
    assertEquals(
        expected,
        flow.addAttributes(Attributes.none())
            .getAttributes()
            .getMandatoryAttribute(Attributes.InputBuffer.class));
    assertEquals(
        expected,
        flow.named("").getAttributes().getMandatoryAttribute(Attributes.InputBuffer.class));
    assertEquals(
        expected,
        flow.named(null).getAttributes().getMandatoryAttribute(Attributes.InputBuffer.class));

    assertEquals(
        List.of(),
        flow.addAttributes(Attributes.inputBuffer(4, 4))
            .withAttributes(Attributes.none())
            .getAttributes()
            .getAttributeList());
  }

  @Test
  public void mustEvaluateFilterNotPredicateOncePerElement() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    List<Pair<Integer, String>> result =
        Source.from(List.of(1, 2, 3))
            .asSourceWithContext(Object::toString)
            .filterNot(value -> calls.incrementAndGet() == 2)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals(List.of(Pair.create(1, "1"), Pair.create(3, "3")), result);
    assertEquals(3, calls.get());
  }

  @Test
  public void mustPassContextThroughAdditionalFilteringOperators() throws Exception {
    List<Pair<Object, String>> collectInput =
        List.of(
            new Pair<Object, String>(1, "one"),
            new Pair<Object, String>(2, "two"),
            new Pair<Object, String>("three", "three-string"),
            new Pair<Object, String>(3, "three"));

    List<Pair<Integer, String>> collectResult =
        SourceWithContext.fromPairs(Source.from(collectInput))
            .collectType(Integer.class)
            .collectWhile(
                PFBuilder.<Integer, Integer>create()
                    .match(Integer.class, value -> value < 3, value -> value * 10)
                    .build())
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals(List.of(new Pair<>(10, "one"), new Pair<>(20, "two")), collectResult);

    List<Pair<Integer, String>> collectFirstResult =
        SourceWithContext.fromPairs(Source.from(collectInput))
            .collectFirst(
                PFBuilder.<Object, Integer>create()
                    .match(Integer.class, value -> value > 1, value -> value * 10)
                    .build())
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals(List.of(new Pair<>(20, "two")), collectFirstResult);

    List<Pair<Integer, String>> mapOptionInput =
        List.of(
            new Pair<>(0, "zero"),
            new Pair<>(1, "one"),
            new Pair<>(2, "two"),
            new Pair<>(3, "three"));

    List<Pair<Integer, String>> mapOptionResult =
        SourceWithContext.fromPairs(Source.from(mapOptionInput))
            .mapOption(value -> value == 0 ? Optional.empty() : Optional.of(value * 10))
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals(
        List.of(new Pair<>(10, "one"), new Pair<>(20, "two"), new Pair<>(30, "three")),
        mapOptionResult);
  }

  @Test
  public void mustPassContextThroughTruncatingOperators() throws Exception {
    List<Pair<Integer, String>> input =
        List.of(
            new Pair<>(0, "zero"),
            new Pair<>(1, "one"),
            new Pair<>(1, "one-duplicate"),
            new Pair<>(2, "two"),
            new Pair<>(3, "three"),
            new Pair<>(4, "four"));

    List<Pair<Integer, String>> result =
        SourceWithContext.fromPairs(Source.from(input))
            .drop(1)
            .dropRepeated()
            .dropWhile(value -> value < 2)
            .takeUntil(value -> value == 3)
            .takeWithin(Duration.ofDays(1))
            .take(2)
            .limit(2)
            .limitWeighted(2, value -> 1L)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals(List.of(new Pair<>(2, "two"), new Pair<>(3, "three")), result);

    List<Pair<Integer, String>> inclusiveResult =
        SourceWithContext.fromPairs(
                Source.from(
                    List.of(new Pair<>(1, "one"), new Pair<>(2, "two"), new Pair<>(3, "three"))))
            .takeWhile(value -> value < 2, true)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals(List.of(new Pair<>(1, "one"), new Pair<>(2, "two")), inclusiveResult);

    List<Pair<Integer, String>> customPredicateResult =
        SourceWithContext.fromPairs(
                Source.from(
                    List.of(new Pair<>(1, "one"), new Pair<>(3, "three"), new Pair<>(4, "four"))))
            .dropRepeated((left, right) -> left % 2 == right % 2)
            .takeWhile(value -> value < 3)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals(List.of(new Pair<>(1, "one")), customPredicateResult);

    List<Pair<Integer, String>> timedResult =
        SourceWithContext.fromPairs(
                Source.single(new Pair<>(1, "one")).initialDelay(Duration.ofMillis(50)))
            .dropWithin(Duration.ofMillis(10))
            .takeWithin(Duration.ofDays(1))
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS);

    assertEquals(List.of(new Pair<>(1, "one")), timedResult);
  }

  @Test
  public void mustConnectPairTypedOutletToJavaSinkInGraphDsl() throws Exception {
    SourceWithContext<Integer, String, String> contextSource =
        Source.from(List.of(3, 5))
            .mapMaterializedValue(ignored -> "upstream-control")
            .asSourceWithContext(value -> "request-" + value)
            .map(value -> value * 10);
    Sink<Pair<Integer, String>, CompletionStage<List<Pair<Integer, String>>>> pairSink = Sink.seq();

    RunnableGraph<Pair<String, CompletionStage<List<Pair<Integer, String>>>>> graph =
        RunnableGraph.fromGraph(
            GraphDSL.create(
                contextSource,
                pairSink,
                Keep.both(),
                (builder, sourceShape, sinkShape) -> {
                  builder.from(sourceShape).to(sinkShape);
                  return ClosedShape.getInstance();
                }));

    Pair<String, CompletionStage<List<Pair<Integer, String>>>> materialized = graph.run(system);

    assertEquals("upstream-control", materialized.first());
    assertEquals(
        List.of(new Pair<>(30, "request-3"), new Pair<>(50, "request-5")),
        materialized.second().toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void mustAcceptConcreteSourceCreatorsInRestartSourceWithContext() throws Exception {
    // a creator typed with a concrete materialized value must be accepted as is
    final Creator<SourceWithContext<String, Integer, NotUsed>> sourceFactory =
        () -> SourceWithContext.fromPairs(Source.single(Pair.create("a", 1)));
    final RestartSettings settings =
        RestartSettings.create(Duration.ofMillis(10), Duration.ofMillis(100), 0.2);

    // the wrapped source is restarted when it completes
    assertEquals(
        List.of(Pair.create("a", 1), Pair.create("a", 1)),
        RestartSourceWithContext.withBackoff(settings, sourceFactory)
            .asSource()
            .take(2)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
  }

  @Test
  public void mustRestartSourceWithContextOnFailuresOnly() throws Exception {
    final AtomicInteger attempts = new AtomicInteger();
    final Creator<SourceWithContext<String, Integer, NotUsed>> sourceFactory =
        () -> {
          final int attempt = attempts.incrementAndGet();
          return SourceWithContext.fromPairs(
                  Source.from(List.of(Pair.create("a", 1), Pair.create("b", 2))))
              .map(
                  elem -> {
                    if (attempt == 1 && elem.equals("b")) throw new RuntimeException("failed");
                    return elem;
                  });
        };
    final RestartSettings settings =
        RestartSettings.create(Duration.ofMillis(10), Duration.ofMillis(100), 0.2);

    // the first attempt fails at "b" and is restarted, the second attempt completes the stream
    assertEquals(
        List.of(Pair.create("a", 1), Pair.create("a", 1), Pair.create("b", 2)),
        RestartSourceWithContext.onFailuresWithBackoff(settings, sourceFactory)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    assertEquals(2, attempts.get());
  }
}
