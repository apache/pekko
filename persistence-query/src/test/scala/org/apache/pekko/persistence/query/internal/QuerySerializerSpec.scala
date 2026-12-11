/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2020-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.query.internal

import java.time.Instant
import java.util.UUID

import org.apache.pekko
import pekko.persistence.query.NoOffset
import pekko.persistence.query.Sequence
import pekko.persistence.query.TimeBasedUUID
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.typed.EventEnvelope
import pekko.serialization.SerializationExtension
import pekko.serialization.SerializerWithStringManifest
import pekko.testkit.PekkoSpec

class QuerySerializerSpec extends PekkoSpec {

  private val serialization = SerializationExtension(system)

  private def roundTrip(obj: AnyRef): AnyRef = {
    val serializer = serialization.findSerializerFor(obj).asInstanceOf[SerializerWithStringManifest]
    val manifest = serializer.manifest(obj)
    val bytes = serialization.serialize(obj).get
    serialization.deserialize(bytes, serializer.identifier, manifest).get
  }

  def verifySerialization(obj: AnyRef): Unit = {
    roundTrip(obj) shouldBe obj
  }

  "Query serializer" should {
    "serialize EventEnvelope with Sequence Offset" in {
      verifySerialization(
        EventEnvelope(Sequence(1L), "TestEntity|id1", 3L, "event1", System.currentTimeMillis(), "TestEntity", 5))
    }

    "serialize EventEnvelope with Meta" in {
      verifySerialization(
        new EventEnvelope(
          Sequence(1L),
          "TestEntity|id1",
          3L,
          Some("event1"),
          System.currentTimeMillis(),
          Some("some-meta"),
          "TestEntity",
          5))
    }

    "serialize EventEnvelope with Timestamp Offset" in {
      verifySerialization(
        EventEnvelope(
          TimestampOffset(Instant.now(), Instant.now(), Map("pid1" -> 3)),
          "TestEntity|id1",
          3L,
          "event1",
          System.currentTimeMillis(),
          "TestEntity",
          5))
    }

    "preserve the offset read timestamp and envelope source across serialization" in {
      val timestamp = Instant.parse("2023-10-23T00:00:00.123456Z")
      val readTimestamp = Instant.parse("2023-10-23T00:00:00.123789Z")
      val offset = TimestampOffset(timestamp, readTimestamp, Map("Cart|1" -> 7L))
      val envelope = EventEnvelope(
        offset,
        "Cart|1",
        7L,
        "cart-state",
        timestamp.toEpochMilli,
        "Cart",
        17,
        filtered = false,
        source = "SN")

      val restoredOffset = roundTrip(offset).asInstanceOf[TimestampOffset]
      restoredOffset.timestamp shouldBe timestamp
      restoredOffset.readTimestamp shouldBe readTimestamp

      val restoredEnvelope = roundTrip(envelope).asInstanceOf[EventEnvelope[String]]
      restoredEnvelope.source shouldBe "SN"
      val envelopeOffset = restoredEnvelope.offset.asInstanceOf[TimestampOffset]
      envelopeOffset.timestamp shouldBe timestamp
      envelopeOffset.readTimestamp shouldBe readTimestamp
    }

    "serialize EventEnvelope with TimeBasedUUID Offset" in {
      // 2019-12-16T15:32:36.148Z[UTC]
      val uuidString = "49225740-2019-11ea-a752-ffae2393b6e4"
      val timeUuidOffset = TimeBasedUUID(UUID.fromString(uuidString))
      verifySerialization(
        EventEnvelope(timeUuidOffset, "TestEntity|id1", 3L, "event1", System.currentTimeMillis(), "TestEntity", 5))
    }

    "serialize EventEnvelope with filtered and source" in {
      verifySerialization(
        EventEnvelope(
          Sequence(1L),
          "TestEntity|id1",
          3L,
          "event1",
          System.currentTimeMillis(),
          "TestEntity",
          5,
          filtered = true,
          source = "backtracking"))
    }

    "serialize EventEnvelope with source and tags" in {
      verifySerialization(
        new EventEnvelope(
          Sequence(1L),
          "TestEntity|id1",
          3L,
          Some("event1"),
          System.currentTimeMillis(),
          None,
          "TestEntity",
          5,
          filtered = false,
          source = "query",
          tags = Set("tag1", "tag2")))
    }

    "serialize Sequence Offset" in {
      verifySerialization(Sequence(0))
    }

    "serialize Timestamp Offset" in {
      verifySerialization(TimestampOffset(Instant.now(), Instant.now(), Map("pid1" -> 3)))
      verifySerialization(TimestampOffset(Instant.now(), Instant.now(), Map("pid1" -> 3, "pid2" -> 4)))
      verifySerialization(TimestampOffset(Instant.now(), Instant.now(), Map.empty))
      verifySerialization(TimestampOffset(Instant.now(), Map.empty))
    }

    "serialize TimeBasedUUID Offset" in {
      // 2019-12-16T15:32:36.148Z[UTC]
      val uuidString = "49225740-2019-11ea-a752-ffae2393b6e4"
      val timeUuidOffset = TimeBasedUUID(UUID.fromString(uuidString))
      verifySerialization(timeUuidOffset)
    }

    "serialize NoOffset" in {
      verifySerialization(NoOffset)
    }
  }

}
