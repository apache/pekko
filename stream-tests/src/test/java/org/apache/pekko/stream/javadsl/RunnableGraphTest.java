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

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import org.apache.pekko.NotUsed;
import org.apache.pekko.stream.ActorAttributes;
import org.apache.pekko.stream.Attributes;
import org.apache.pekko.stream.StreamTestJupiter;
import org.apache.pekko.stream.Supervision;
import org.apache.pekko.stream.SystemMaterializer;
import org.apache.pekko.testkit.PekkoJUnitJupiterActorSystemResource;
import org.apache.pekko.testkit.PekkoSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

public class RunnableGraphTest extends StreamTestJupiter {
  public RunnableGraphTest() {
    super(actorSystemResource);
  }

  @RegisterExtension
  static PekkoJUnitJupiterActorSystemResource actorSystemResource =
      new PekkoJUnitJupiterActorSystemResource("RunnableGraphTest", PekkoSpec.testConf());

  @Test
  public void namedShouldPreserveExistingSupervision() throws Exception {
    final RunnableGraph<CompletionStage<List<Integer>>> graph =
        Source.from(List.of(1, 2, 3))
            .map(
                n -> {
                  if (n == 2) throw new IllegalArgumentException("skip");
                  return n;
                })
            .toMat(Sink.seq(), Keep.right())
            .addAttributes(ActorAttributes.withSupervisionStrategy(error -> Supervision.resume()))
            .named("resuming");

    assertEquals(
        Optional.of(new Attributes.Name("resuming")),
        graph.getAttributes().getAttribute(Attributes.Name.class));
    assertEquals(List.of(1, 3), graph.run(system).toCompletableFuture().get(3, TimeUnit.SECONDS));
  }

  @Test
  public void repeatedNamesShouldPreserveTheInputBufferAtMaterialization() throws Exception {
    final Source<Attributes, CompletionStage<NotUsed>> source =
        Source.fromMaterializer((mat, attributes) -> Source.single(attributes));
    final RunnableGraph<CompletionStage<Attributes>> graph =
        source
            .toMat(Sink.head(), Keep.right())
            .addAttributes(Attributes.inputBuffer(2, 8))
            .named("first")
            .named("second");

    final Attributes observed = graph.run(system).toCompletableFuture().get(3, TimeUnit.SECONDS);

    assertEquals(
        Optional.of(new Attributes.InputBuffer(2, 8)),
        observed.getAttribute(Attributes.InputBuffer.class));
    assertEquals(
        List.of(new Attributes.Name("second"), new Attributes.Name("first")),
        graph.getAttributes().getAttributeList(Attributes.Name.class));
  }

  @Test
  public void emptyOrNullNameShouldLeaveAttributesUnchanged() {
    final RunnableGraph<NotUsed> graph =
        Source.empty()
            .to(Sink.ignore())
            .withAttributes(Attributes.name("existing").and(Attributes.inputBuffer(2, 8)));

    assertEquals(
        graph.getAttributes().getAttributeList(),
        graph.named("").getAttributes().getAttributeList());
    assertEquals(
        graph.getAttributes().getAttributeList(),
        graph.named(null).getAttributes().getAttributeList());
  }

  @Test
  public void beAbleToConvertFromJavaToScala() {
    final RunnableGraph<NotUsed> javaRunnable = Source.empty().to(Sink.ignore());
    final org.apache.pekko.stream.scaladsl.RunnableGraph<NotUsed> scalaRunnable =
        javaRunnable.asScala();
    assertEquals(
        NotUsed.getInstance(), scalaRunnable.run(SystemMaterializer.get(system).materializer()));
  }

  @Test
  public void beAbleToConvertFromScalaToJava() {
    final org.apache.pekko.stream.scaladsl.RunnableGraph<NotUsed> scalaRunnable =
        org.apache.pekko.stream.scaladsl.Source.empty()
            .to(org.apache.pekko.stream.scaladsl.Sink.ignore());
    final RunnableGraph<NotUsed> javaRunnable = scalaRunnable.asJava();
    assertEquals(NotUsed.getInstance(), javaRunnable.run(system));
  }
}
