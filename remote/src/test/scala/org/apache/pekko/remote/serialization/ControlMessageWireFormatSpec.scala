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

package org.apache.pekko.remote.serialization

import java.util.HexFormat

import org.apache.pekko
import pekko.actor.{ Address, InternalActorRef }
import pekko.dispatch.sysmsg._
import pekko.remote.{ RARP, UniqueAddress }
import pekko.remote.RemoteWatcher.{ ArteryHeartbeat, ArteryHeartbeatRsp }
import pekko.remote.artery._
import pekko.remote.artery.OutboundHandshake.{ HandshakeReq, HandshakeRsp }
import pekko.remote.artery.SystemMessageDelivery.SystemMessageEnvelope
import pekko.remote.artery.compress.CompressionProtocol._
import pekko.remote.artery.compress.CompressionTable
import pekko.serialization.{ SerializationExtension, Serializers }
import pekko.testkit.PekkoSpec

/**
 * Pins the bytes that the nodes of a mixed-version cluster exchange, because a round trip through
 * the current serializer doesn't notice a change that affects both directions.
 *
 * All bytes were captured from the released Pekko 2.0.0 on Scala 2.13 and 3.
 */
class ControlMessageWireFormatSpec extends PekkoSpec("""
    pekko.actor.provider = remote
    pekko.remote.artery.canonical.hostname = localhost
    pekko.remote.artery.canonical.port = 0
    """) {

  private val serialization = SerializationExtension(system)

  private val nodeA = UniqueAddress(Address("pekko", "orders", "a.example.org", 25520), 1234567890123456789L)
  private val nodeB = UniqueAddress(Address("pekko", "orders", "b.example.org", 25521), -2L)

  private val watchee = remoteRef("pekko://orders@a.example.org:25520/user/cart#1001")
  private val watcher = remoteRef("pekko://orders@b.example.org:25521/user/checkout#-7")
  private val cause = new ThrowableNotSerializableException("no stock", "com.example.OutOfStock")

  private def remoteRef(path: String): InternalActorRef =
    RARP(system).provider.resolveActorRef(path).asInstanceOf[InternalActorRef]

  "The serializer of Artery control messages" must {
    behave.like(
      compatibleWithPekko200(
        serializerId = 17,
        (
          Quarantined(nodeA, nodeB),
          "a",
          """0a 2e 0a 22 0a 05 70 65 6b 6b 6f 12 06 6f 72 64 65 72 73 1a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f
            72 67 20 b0 c7 01 10 95 82 a6 ef c7 9e 84 91 11 12 2f 0a 22 0a 05 70 65 6b 6b 6f 12 06 6f 72 64
            65 72 73 1a 0d 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 20 b1 c7 01 10 fe ff ff ff ff ff ff ff ff
            01"""),
        (
          ActorSystemTerminating(nodeA),
          "b",
          """0a 2e 0a 22 0a 05 70 65 6b 6b 6f 12 06 6f 72 64 65 72 73 1a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f
            72 67 20 b0 c7 01 10 95 82 a6 ef c7 9e 84 91 11"""),
        (
          ActorSystemTerminatingAck(nodeA),
          "c",
          """0a 2e 0a 22 0a 05 70 65 6b 6b 6f 12 06 6f 72 64 65 72 73 1a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f
            72 67 20 b0 c7 01 10 95 82 a6 ef c7 9e 84 91 11"""),
        (
          HandshakeReq(nodeA, nodeB.address),
          "d",
          """0a 2e 0a 22 0a 05 70 65 6b 6b 6f 12 06 6f 72 64 65 72 73 1a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f
            72 67 20 b0 c7 01 10 95 82 a6 ef c7 9e 84 91 11 12 22 0a 05 70 65 6b 6b 6f 12 06 6f 72 64 65 72
            73 1a 0d 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 20 b1 c7 01"""),
        (
          HandshakeRsp(nodeA),
          "e",
          """0a 2e 0a 22 0a 05 70 65 6b 6b 6f 12 06 6f 72 64 65 72 73 1a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f
            72 67 20 b0 c7 01 10 95 82 a6 ef c7 9e 84 91 11"""),
        (
          ActorRefCompressionAdvertisement(nodeA, CompressionTable(nodeB.uid, 1, Map(watchee -> 0))),
          "f",
          """0a 2e 0a 22 0a 05 70 65 6b 6b 6f 12 06 6f 72 64 65 72 73 1a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f
            72 67 20 b0 c7 01 10 95 82 a6 ef c7 9e 84 91 11 10 fe ff ff ff ff ff ff ff ff 01 18 01 22 31 70
            65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 3a 32 35 35 32
            30 2f 75 73 65 72 2f 63 61 72 74 23 31 30 30 31 28 00"""),
        (
          ActorRefCompressionAdvertisementAck(nodeA, 1),
          "g",
          """0a 2e 0a 22 0a 05 70 65 6b 6b 6f 12 06 6f 72 64 65 72 73 1a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f
            72 67 20 b0 c7 01 10 95 82 a6 ef c7 9e 84 91 11 10 01"""),
        (
          ClassManifestCompressionAdvertisement(nodeA, CompressionTable(nodeB.uid, 2, Map("CE" -> 0))),
          "h",
          """0a 2e 0a 22 0a 05 70 65 6b 6b 6f 12 06 6f 72 64 65 72 73 1a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f
            72 67 20 b0 c7 01 10 95 82 a6 ef c7 9e 84 91 11 10 fe ff ff ff ff ff ff ff ff 01 18 02 22 02 43
            45 28 00"""),
        (
          ClassManifestCompressionAdvertisementAck(nodeA, 2),
          "i",
          """0a 2e 0a 22 0a 05 70 65 6b 6b 6f 12 06 6f 72 64 65 72 73 1a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f
            72 67 20 b0 c7 01 10 95 82 a6 ef c7 9e 84 91 11 10 02"""),
        (
          SystemMessageEnvelope(Watch(watchee, watcher), 7L, nodeA),
          "j",
          """0a 70 08 06 12 6c 0a 33 0a 31 70 65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 61 2e 65 78 61 6d 70
            6c 65 2e 6f 72 67 3a 32 35 35 32 30 2f 75 73 65 72 2f 63 61 72 74 23 31 30 30 31 12 35 0a 33 70
            65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 3a 32 35 35 32
            31 2f 75 73 65 72 2f 63 68 65 63 6b 6f 75 74 23 2d 37 10 16 20 07 2a 2e 0a 22 0a 05 70 65 6b 6b
            6f 12 06 6f 72 64 65 72 73 1a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 20 b0 c7 01 10 95 82 a6
            ef c7 9e 84 91 11"""),
        (
          SystemMessageDelivery.Ack(7L, nodeA),
          "k",
          """08 07 12 2e 0a 22 0a 05 70 65 6b 6b 6f 12 06 6f 72 64 65 72 73 1a 0d 61 2e 65 78 61 6d 70 6c 65
            2e 6f 72 67 20 b0 c7 01 10 95 82 a6 ef c7 9e 84 91 11"""),
        (
          SystemMessageDelivery.Nack(7L, nodeA),
          "l",
          """08 07 12 2e 0a 22 0a 05 70 65 6b 6b 6f 12 06 6f 72 64 65 72 73 1a 0d 61 2e 65 78 61 6d 70 6c 65
            2e 6f 72 67 20 b0 c7 01 10 95 82 a6 ef c7 9e 84 91 11"""),
        (ArteryHeartbeat, "m", ""),
        (ArteryHeartbeatRsp(nodeA.uid), "n", "08 95 82 a6 ef c7 9e 84 91 11"),
        (Flush, "o", ""),
        (FlushAck(3), "p", "08 03")))
  }

  "The serializer of system messages" must {
    // The type field of the payload tells the messages apart, there is no manifest.
    behave.like(
      compatibleWithPekko200(
        serializerId = 22,
        (Create(None), "", "08 00"),
        (
          Recreate(cause),
          "",
          """08 01 1a 69 0a 5e 0a 3a 53 65 72 69 61 6c 69 7a 61 74 69 6f 6e 20 6f 66 20 5b 63 6f 6d 2e 65 78
            61 6d 70 6c 65 2e 4f 75 74 4f 66 53 74 6f 63 6b 5d 20 66 61 69 6c 65 64 2e 20 6e 6f 20 73 74 6f
            63 6b 12 08 6e 6f 20 73 74 6f 63 6b 1a 16 63 6f 6d 2e 65 78 61 6d 70 6c 65 2e 4f 75 74 4f 66 53
            74 6f 63 6b 10 10 22 05 54 4e 53 45 58"""),
        (Suspend(), "", "08 02"),
        (
          Resume(cause),
          "",
          """08 03 1a 69 0a 5e 0a 3a 53 65 72 69 61 6c 69 7a 61 74 69 6f 6e 20 6f 66 20 5b 63 6f 6d 2e 65 78
            61 6d 70 6c 65 2e 4f 75 74 4f 66 53 74 6f 63 6b 5d 20 66 61 69 6c 65 64 2e 20 6e 6f 20 73 74 6f
            63 6b 12 08 6e 6f 20 73 74 6f 63 6b 1a 16 63 6f 6d 2e 65 78 61 6d 70 6c 65 2e 4f 75 74 4f 66 53
            74 6f 63 6b 10 10 22 05 54 4e 53 45 58"""),
        (Terminate(), "", "08 04"),
        (
          Supervise(watchee, async = true),
          "",
          """08 05 2a 37 0a 33 0a 31 70 65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 61 2e 65 78 61 6d 70 6c 65
            2e 6f 72 67 3a 32 35 35 32 30 2f 75 73 65 72 2f 63 61 72 74 23 31 30 30 31 10 01"""),
        (
          Watch(watchee, watcher),
          "",
          """08 06 12 6c 0a 33 0a 31 70 65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 61 2e 65 78 61 6d 70 6c 65
            2e 6f 72 67 3a 32 35 35 32 30 2f 75 73 65 72 2f 63 61 72 74 23 31 30 30 31 12 35 0a 33 70 65 6b
            6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 3a 32 35 35 32 31 2f
            75 73 65 72 2f 63 68 65 63 6b 6f 75 74 23 2d 37"""),
        (
          Unwatch(watchee, watcher),
          "",
          """08 07 12 6c 0a 33 0a 31 70 65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 61 2e 65 78 61 6d 70 6c 65
            2e 6f 72 67 3a 32 35 35 32 30 2f 75 73 65 72 2f 63 61 72 74 23 31 30 30 31 12 35 0a 33 70 65 6b
            6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 3a 32 35 35 32 31 2f
            75 73 65 72 2f 63 68 65 63 6b 6f 75 74 23 2d 37"""),
        (
          Failed(watchee, cause, 1001),
          "",
          """08 08 1a 69 0a 5e 0a 3a 53 65 72 69 61 6c 69 7a 61 74 69 6f 6e 20 6f 66 20 5b 63 6f 6d 2e 65 78
            61 6d 70 6c 65 2e 4f 75 74 4f 66 53 74 6f 63 6b 5d 20 66 61 69 6c 65 64 2e 20 6e 6f 20 73 74 6f
            63 6b 12 08 6e 6f 20 73 74 6f 63 6b 1a 16 63 6f 6d 2e 65 78 61 6d 70 6c 65 2e 4f 75 74 4f 66 53
            74 6f 63 6b 10 10 22 05 54 4e 53 45 58 32 38 0a 33 0a 31 70 65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72
            73 40 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 3a 32 35 35 32 30 2f 75 73 65 72 2f 63 61 72 74 23
            31 30 30 31 10 e9 07"""),
        (
          DeathWatchNotification(watchee, existenceConfirmed = true, addressTerminated = false),
          "",
          """08 09 3a 39 0a 33 0a 31 70 65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 61 2e 65 78 61 6d 70 6c 65
            2e 6f 72 67 3a 32 35 35 32 30 2f 75 73 65 72 2f 63 61 72 74 23 31 30 30 31 10 01 18 00""")))
  }

  private def compatibleWithPekko200(serializerId: Int, fixtures: (AnyRef, String, String)*): Unit =
    fixtures.foreach { case (message, manifest, hex) =>
      val bytes = HexFormat.of.parseHex(hex.filterNot(_.isWhitespace))

      s"encode $message as in Pekko 2.0.0" in {
        val serializer = serialization.findSerializerFor(message)
        serializer.identifier shouldBe serializerId
        Serializers.manifestFor(serializer, message) shouldBe manifest
        serialization.serialize(message).get shouldBe bytes
      }

      s"decode $message from the Pekko 2.0.0 fixture" in {
        comparable(serialization.deserialize(bytes, serializerId, manifest).get) shouldBe comparable(message)
      }
    }

  // exceptions have no equality
  private def comparable(message: AnyRef): Any = message match {
    case Recreate(cause)                      => ("Recreate", comparable(cause))
    case Resume(cause)                        => ("Resume", comparable(cause))
    case Failed(child, cause, uid)            => ("Failed", child, comparable(cause), uid)
    case e: ThrowableNotSerializableException => (e.originalMessage, e.originalClassName)
    case other                                => other
  }
}
