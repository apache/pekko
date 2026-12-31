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

package org.apache.pekko.stream.stage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import org.apache.pekko.NotUsed;
import org.apache.pekko.stream.Attributes;
import org.apache.pekko.stream.Outlet;
import org.apache.pekko.stream.SourceShape;
import org.apache.pekko.stream.StreamTestJupiter;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;
import org.apache.pekko.stream.testkit.javadsl.StreamTestKit;
import org.apache.pekko.testkit.PekkoJUnitJupiterActorSystemResource;
import org.apache.pekko.testkit.PekkoSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

public class StageTest extends StreamTestJupiter {
  public StageTest() {
    super(actorSystemResource);
  }

  @RegisterExtension
  static PekkoJUnitJupiterActorSystemResource actorSystemResource =
      new PekkoJUnitJupiterActorSystemResource("StageTest", PekkoSpec.testConf());

  @Test
  public void javaStageUsage() throws Exception {
    final java.lang.Iterable<Integer> input = List.of(0, 1, 2, 3, 4, 5);
    final Source<Integer, NotUsed> ints = Source.from(input);
    final JavaIdentityStage<Integer> identity = new JavaIdentityStage<Integer>();

    final CompletionStage<List<Integer>> result =
        ints.via(identity).via(identity).grouped(1000).runWith(Sink.<List<Integer>>head(), system);

    assertEquals(List.of(0, 1, 2, 3, 4, 5), result.toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void dynamicPortHandlers() throws Exception {
    final Outlet<Integer> out = Outlet.create("out");
    final GraphStage<SourceShape<Integer>> stage =
        new GraphStage<>() {
          @Override
          public SourceShape<Integer> shape() {
            return SourceShape.of(out);
          }

          @Override
          public GraphStageLogic createLogic(Attributes attributes) {
            return new GraphStageLogic(shape()) {
              private final SubSinkInlet<Integer> input = new SubSinkInlet<>("input");
              private final SubSourceOutlet<Integer> output = new SubSourceOutlet<>("output");

              {
                final InHandler receiver =
                    new AbstractInHandler() {
                      @Override
                      public void onPush() {
                        push(out, input.grab());
                        completeStage();
                      }
                    };
                final OutHandler sender =
                    new AbstractOutHandler() {
                      @Override
                      public void onPull() {
                        output.push(42);
                        output.complete();
                      }
                    };

                assertNull(input.currentHandler());
                assertNull(output.currentHandler());
                input.setHandler(receiver);
                output.setHandler(sender);
                assertSame(receiver, input.currentHandler());
                assertSame(sender, output.currentHandler());
                setHandler(
                    out,
                    new AbstractOutHandler() {
                      @Override
                      public void onPull() {
                        input.pullIfOpen();
                      }
                    });
              }

              @Override
              public void preStart() {
                Source.fromGraph(output.source())
                    .runWith(Sink.fromGraph(input.sink()), subFusingMaterializer());
              }
            };
          }
        };

    final CompletionStage<List<Integer>> result =
        Source.fromGraph(stage).runWith(Sink.seq(), system);
    assertEquals(List.of(42), result.toCompletableFuture().get(3, TimeUnit.SECONDS));
    StreamTestKit.assertAllStagesStopped(system);
  }

  @Test
  public void installSubHandlersOnDynamicAndRegularOutputs() throws Exception {
    final Outlet<Integer> out = Outlet.create("out");
    final GraphStage<SourceShape<Integer>> stage =
        new GraphStage<>() {
          @Override
          public SourceShape<Integer> shape() {
            return SourceShape.of(out);
          }

          @Override
          public GraphStageLogic createLogic(Attributes attributes) {
            return new GraphStageLogic(shape()) {
              private final SubSinkInlet<Integer> first = new SubSinkInlet<>("first");
              private final SubSourceOutlet<Integer> middle = new SubSourceOutlet<>("middle");
              private final SubSinkInlet<Integer> last = new SubSinkInlet<>("last");

              {
                setSubHandlers(
                    first,
                    middle,
                    new AbstractInOutHandler() {
                      @Override
                      public void onPull() {
                        first.pullIfOpen();
                      }

                      @Override
                      public void onPush() {
                        middle.push(first.grab());
                      }

                      @Override
                      public void onUpstreamFinish() {
                        middle.complete();
                      }
                    });
                setSubHandlers(
                    last,
                    out,
                    new AbstractInOutHandler() {
                      @Override
                      public void onPull() {
                        last.pullIfOpen();
                      }

                      @Override
                      public void onPush() {
                        push(out, last.grab());
                      }
                    });
              }

              @Override
              public void preStart() {
                Source.from(List.of(3, 5))
                    .runWith(Sink.fromGraph(first.sink()), subFusingMaterializer());
                Source.fromGraph(middle.source())
                    .map(i -> i + 1)
                    .runWith(Sink.fromGraph(last.sink()), subFusingMaterializer());
              }
            };
          }
        };

    assertEquals(
        List.of(4, 6),
        Source.fromGraph(stage)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(3, TimeUnit.SECONDS));
    StreamTestKit.assertAllStagesStopped(system);
  }
}
