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

package org.apache.pekko.stream.javadsl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.concurrent.TimeUnit;
import org.apache.pekko.NotUsed;
import org.apache.pekko.stream.StreamTestJupiter;
import org.apache.pekko.testkit.PekkoJUnitJupiterActorSystemResource;
import org.apache.pekko.testkit.PekkoSpec;
import org.apache.pekko.util.ByteString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

public class FramingTest extends StreamTestJupiter {
  public FramingTest() {
    super(actorSystemResource);
  }

  @RegisterExtension
  static PekkoJUnitJupiterActorSystemResource actorSystemResource =
      new PekkoJUnitJupiterActorSystemResource("FramingTest", PekkoSpec.testConf());

  @Test
  public void mustBeAbleToUseFraming() throws Exception {
    final Source<ByteString, NotUsed> in = Source.single(ByteString.fromString("1,3,4,5"));
    in.via(
            Framing.delimiter(
                ByteString.fromString(","), Integer.MAX_VALUE, FramingTruncation.ALLOW))
        .runWith(Sink.ignore(), system);
  }

  @Test
  public void encodeAndDecodeLengthPrefixedMessagesSeparately() throws Exception {
    // #one-way-framing
    int maximumMessageLength = 256;
    Flow<ByteString, ByteString, NotUsed> encoder =
        org.apache.pekko.stream.scaladsl.Framing.simpleFramingProtocolEncoder(maximumMessageLength)
            .asJava();
    Flow<ByteString, ByteString, NotUsed> decoder =
        org.apache.pekko.stream.scaladsl.Framing.simpleFramingProtocolDecoder(maximumMessageLength)
            .asJava();
    // #one-way-framing

    ByteString secondMessage = ByteString.fromString("B".repeat(256));
    List<ByteString> messages = List.of(ByteString.fromString("A"), secondMessage);
    ByteString firstFrame = ByteString.fromArray(new byte[] {0, 0, 0, 1, 'A'});
    ByteString secondFrame = ByteString.fromArray(new byte[] {0, 0, 1, 0}).concat(secondMessage);
    assertEquals(
        List.of(firstFrame, secondFrame),
        Source.from(messages)
            .via(encoder)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(5, TimeUnit.SECONDS));
    assertEquals(
        messages,
        Source.from(List.of(firstFrame.take(2), firstFrame.drop(2).concat(secondFrame)))
            .via(decoder)
            .runWith(Sink.seq(), system)
            .toCompletableFuture()
            .get(5, TimeUnit.SECONDS));
  }
}
