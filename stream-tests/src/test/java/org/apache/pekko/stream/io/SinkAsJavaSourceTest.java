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

package org.apache.pekko.stream.io;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.stream.Stream;
import org.apache.pekko.stream.StreamTestJupiter;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;
import org.apache.pekko.stream.javadsl.StreamConverters;
import org.apache.pekko.stream.testkit.Utils;
import org.apache.pekko.testkit.PekkoJUnitJupiterActorSystemResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

public class SinkAsJavaSourceTest extends StreamTestJupiter {
  public SinkAsJavaSourceTest() {
    super(actorSystemResource);
  }

  @RegisterExtension
  static PekkoJUnitJupiterActorSystemResource actorSystemResource =
      new PekkoJUnitJupiterActorSystemResource(
          "SinkAsJavaSourceTest", Utils.UnboundedMailboxConfig());

  @Test
  public void mustBeAbleToUseAsJavaStream() throws Exception {
    final List<Integer> list = List.of(1, 2, 3);
    final Sink<Integer, Stream<Integer>> streamSink = StreamConverters.asJavaStream();
    try (Stream<Integer> javaStream = Source.from(list).runWith(streamSink, system)) {
      assertEquals(list, javaStream.toList());
    }
  }

  @Test
  public void mustBeAbleToUseAsJavaStreamOnSink() {
    final List<Integer> list = List.of(1, 2, 3);
    try (Stream<Integer> javaStream = Source.from(list).runWith(Sink.asJavaStream(), system)) {
      assertEquals(list, javaStream.toList());
    }
  }

  @Test
  public void mustPropagateAnUpstreamFailureThroughAsJavaStreamOnSink() {
    final IllegalStateException failure = new IllegalStateException("upstream failure");
    try (Stream<Integer> javaStream =
        Source.<Integer>failed(failure).runWith(Sink.asJavaStream(), system)) {
      assertSame(failure, assertThrows(IllegalStateException.class, javaStream::findFirst));
    }
  }
}
