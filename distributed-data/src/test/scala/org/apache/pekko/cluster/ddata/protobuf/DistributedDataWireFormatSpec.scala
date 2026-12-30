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

package org.apache.pekko.cluster.ddata.protobuf

import java.util.HexFormat

import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.ExtendedActorSystem
import pekko.cluster.UniqueAddress
import pekko.cluster.ddata._
import pekko.cluster.ddata.DurableStore.DurableDataEnvelope
import pekko.cluster.ddata.LWWMap.LWWMapTag
import pekko.cluster.ddata.ORMap.VanillaORMapTag
import pekko.cluster.ddata.ORMultiMap.{ ORMultiMapTag, ORMultiMapWithValueDeltasTag }
import pekko.cluster.ddata.PNCounterMap.PNCounterMapTag
import pekko.cluster.ddata.PruningState.{ PruningInitialized, PruningPerformed }
import pekko.cluster.ddata.Replicator._
import pekko.cluster.ddata.Replicator.Internal._
import pekko.serialization.{ SerializationExtension, Serializers }
import pekko.testkit.PekkoSpec
import pekko.util.ByteString

/**
 * Pins the bytes that the replicators of a mixed-version cluster exchange and store, because a
 * round trip through the current serializer doesn't notice a change that affects both directions.
 * Replicators also compare digests of these bytes to find out which data to gossip, so the bytes
 * have to stay the same and not just readable.
 *
 * All bytes were captured from the released Pekko 2.0.0 on Scala 2.13 and 3.
 */
class DistributedDataWireFormatSpec extends PekkoSpec("""
    pekko.actor.provider = cluster
    pekko.remote.artery.canonical.hostname = localhost
    pekko.remote.artery.canonical.port = 0
    pekko.remote.classic.netty.tcp.port = 0
    """) {

  private val serialization = SerializationExtension(system)
  private val provider = system.asInstanceOf[ExtendedActorSystem].provider

  private val nodeA = node("a.example.org", 1234567890123456789L)
  private val nodeB = node("b.example.org", -2L)
  private val versions = VersionVector(List(nodeA -> 3L, nodeB -> 5L))
  private val cart = provider.resolveActorRef("pekko://orders@a.example.org:25520/user/cart#1001")
  private val checkout = provider.resolveActorRef("pekko://orders@b.example.org:25520/user/checkout#1002")

  // The wire format has a sorted list for each of these five kinds of elements.
  private val elements =
    List[Any]("e", 9, 10L, Flag.Enabled, checkout, "a", 7, 8L, FlagKey("b"), cart)
  private val zeroTags =
    List(VanillaORMapTag, PNCounterMapTag, ORMultiMapTag, ORMultiMapWithValueDeltasTag, LWWMapTag)

  private val dataKey = GSetKey[String]("orders")
  private val data = GSet.empty[String] + "a"
  private val envelope = DataEnvelope(
    data,
    pruning = Map(
      nodeA -> PruningInitialized(nodeB, Set(nodeB.address, nodeA.address)),
      nodeB -> PruningPerformed(1700000000000L)),
    deltaVersions = versions)
  private val digest = ByteString(1, 2, 3)

  "The serializer of replicated data" must {
    behave.like(
      compatibleWithPekko200(
        serializerId = 11,
        compressed = Set("C", "H", "I", "J", "K"),
        ("DeletedData", DeletedData, "A", ""),
        (
          "a GSet",
          elements.foldLeft(GSet.empty[Any])(_ + _),
          "B",
          """0a 01 61 0a 01 65 12 02 0e 12 1a 02 10 14 22 08 0a 01 62 10 0b 22 01 64 22 09 0a 02 08 01 10 0b
            22 01 44 2a 31 70 65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 61 2e 65 78 61 6d 70 6c 65 2e 6f 72
            67 3a 32 35 35 32 30 2f 75 73 65 72 2f 63 61 72 74 23 31 30 30 31 2a 35 70 65 6b 6b 6f 3a 2f 2f
            6f 72 64 65 72 73 40 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 3a 32 35 35 32 30 2f 75 73 65 72 2f
            63 68 65 63 6b 6f 75 74 23 31 30 30 32"""),
        ("a GSetKey", GSetKey("orders"), "b", "6f 72 64 65 72 73"),
        (
          "an ORSet",
          setOf(elements: _*),
          "C",
          """1f 8b 08 00 00 00 00 00 00 ff e3 52 e5 52 e6 92 e7 12 e6 e2 4d d4 4b ad 48 cc 2d c8 49 d5 cb 2f
            4a 17 d8 70 9c 51 54 b4 f1 65 ad ec 17 01 25 41 01 2e 21 a2 94 b1 11 a7 8c 91 38 65 ec c4 29 63
            22 4e 19 07 71 ca 98 89 53 c6 49 9c 32 16 e2 94 11 19 bc ac 52 8c 89 52 8c a9 4a 4c 7c 42 5a 4c
            02 22 46 1c 5c 8c 49 02 dc 4a 8c 29 46 9c 5c 4c 1c 8c 20 a6 8b 95 61 41 6a 76 76 be 95 be 7e 7e
            51 4a 6a 51 b1 03 8a 81 56 46 a6 a6 46 06 fa a5 c5 a9 45 fa c9 89 45 25 ca 86 06 06 86 56 a6 68
            5a 92 70 6a c9 48 4d ce ce 2f 05 6b 33 02 00 a0 a5 97 90 3a 02 00 00"""),
        (
          "an ORSet with an element that two nodes added",
          new ORSet(Map("a" -> versions), versions),
          "C",
          """1f 8b 08 00 00 00 00 00 00 ff e3 f2 e2 52 e6 92 e7 12 e6 e2 4d d4 4b ad 48 cc 2d c8 49 d5 cb 2f
            4a 17 d8 70 9c 51 54 b4 f1 65 ad ec 17 01 25 41 01 66 98 a2 24 0c 45 ff fe ff ff 2f 0b c4 ff 05
            58 85 a8 68 96 14 63 22 00 19 c6 ff 92 9b 00 00 00"""),
        ("an ORSetKey", ORSetKey("orders"), "c", "6f 72 64 65 72 73"),
        (
          "an ORSet.AddDeltaOp",
          ORSet.AddDeltaOp(setOf("a")),
          "Ca",
          """0a 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d
            1d f4 10 22 11 10 01 12 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0
            c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 1a 01 61"""),
        (
          "an ORSet.RemoveDeltaOp",
          ORSet.RemoveDeltaOp(setOf("a")),
          "Cr",
          """0a 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d
            1d f4 10 22 11 10 01 12 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0
            c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 1a 01 61"""),
        (
          "an ORSet.FullStateDeltaOp",
          ORSet.FullStateDeltaOp(setOf("a")),
          "Cf",
          """0a 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d
            1d f4 10 22 11 10 01 12 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0
            c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 1a 01 61"""),
        (
          "an ORSet.DeltaGroup",
          ORSet.DeltaGroup(Vector(
            ORSet.AddDeltaOp(setOf("a")),
            ORSet.RemoveDeltaOp(setOf("b")),
            ORSet.FullStateDeltaOp(setOf("c")))),
          "Cg",
          """0a 55 08 00 12 51 0a 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7
            01 15 15 81 e9 7d 1d f4 10 22 11 10 01 12 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65
            2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 1a 01 61 0a 55 08 01 12 51 0a 25 0a
            23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10
            22 11 10 01 12 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15
            15 81 e9 7d 1d f4 10 22 11 10 01 1a 01 62 0a 55 08 02 12 51 0a 25 0a 23 0a 1f 0a 13 0a 0d 61 2e
            65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 12 25 0a 23 0a
            1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11
            10 01 1a 01 63"""),
        ("an enabled Flag", Flag.Enabled, "D", "08 01"),
        ("a disabled Flag", Flag.Disabled, "D", "08 00"),
        ("a FlagKey", FlagKey("orders"), "d", "6f 72 64 65 72 73"),
        (
          "an LWWRegister",
          new LWWRegister(nodeB, "paid", 1700000000000L),
          "E",
          """08 80 a0 ab fe f9 62 12 1f 0a 13 0a 0d 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 fe
            ff ff ff 1d ff ff ff ff 1a 08 0a 04 70 61 69 64 10 14"""),
        (
          "an LWWRegister with a reverse clock",
          new LWWRegister(nodeB, "paid", -1700000000000L),
          "E",
          """08 ff 9f ab fe f9 62 12 1f 0a 13 0a 0d 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 fe
            ff ff ff 1d ff ff ff ff 1a 08 0a 04 70 61 69 64 10 14"""),
        ("an LWWRegisterKey", LWWRegisterKey("orders"), "e", "6f 72 64 65 72 73"),
        (
          "a GCounter",
          GCounter().increment(nodeB, BigInt(2).pow(64)).increment(nodeA, 3),
          "F",
          """0a 24 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4
            10 22 11 12 01 03 0a 2c 0a 1f 0a 13 0a 0d 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15
            fe ff ff ff 1d ff ff ff ff 12 09 01 00 00 00 00 00 00 00 00"""),
        ("a GCounterKey", GCounterKey("orders"), "f", "6f 72 64 65 72 73"),
        (
          "a PNCounter",
          PNCounter().increment(nodeA, 3).decrement(nodeB, 2),
          "G",
          """0a 26 0a 24 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d
            1d f4 10 22 11 12 01 03 12 26 0a 24 0a 1f 0a 13 0a 0d 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10
            b0 c7 01 15 fe ff ff ff 1d ff ff ff ff 12 01 02"""),
        ("a PNCounterKey", PNCounterKey("orders"), "g", "6f 72 64 65 72 73"),
        (
          "an ORMap",
          mapOf(Flag.Enabled, VanillaORMapTag),
          "H",
          """1f 8b 08 00 00 00 00 00 00 ff e3 da c5 c2 a5 ca a5 cc 25 cf 25 cc c5 9b a8 97 5a 91 98 5b 90 93
            aa 97 5f 94 2e b0 e1 38 a3 a8 68 e3 cb 5a d9 2f 02 4a 82 02 5c 42 44 29 63 23 4e 19 23 71 ca d8
            89 53 c6 44 9c 32 0e e2 94 31 13 a7 8c 93 38 65 2c c4 29 23 32 78 59 a5 18 13 a5 18 53 95 98 f8
            84 b4 98 04 44 8c 38 b8 18 93 04 b8 95 18 53 8c 38 b9 98 38 18 41 4c 17 2b c3 82 d4 ec ec 7c 2b
            7d fd fc a2 94 d4 a2 62 07 14 03 ad 8c 4c 4d 8d 0c f4 4b 8b 53 8b f4 93 13 8b 4a 94 0d 0d 0c 0c
            ad 4c d1 b4 24 e1 d4 92 91 9a 9c 9d 5f 0a d6 66 24 c4 c7 c5 98 28 84 b0 19 c4 4f 45 e6 f3 22 71
            24 f8 50 b9 42 28 5c 05 01 54 ae 88 90 28 12 57 0b ee 4f 21 31 64 61 24 ab dc 91 c5 ad b8 8c b9
            48 0f 05 01 01 25 46 77 21 6f 64 83 ec b8 cc b9 c8 0b 1b b0 61 00 03 4a 6b db 5e 03 00 00"""),
        ("an ORMapKey", ORMapKey("orders"), "h", "6f 72 64 65 72 73"),
        (
          "an ORMap.PutDeltaOp",
          ORMap.PutDeltaOp(ORSet.AddDeltaOp(setOf("a")), "a" -> Flag.Enabled, VanillaORMapTag),
          "Ha",
          """0a 67 08 00 12 51 0a 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7
            01 15 15 81 e9 7d 1d f4 10 22 11 10 01 12 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65
            2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 1a 01 61 18 00 22 0e 0a 01 61 12 09
            0a 02 08 01 10 0b 22 01 44"""),
        (
          "an ORMap.RemoveDeltaOp",
          ORMap.RemoveDeltaOp(ORSet.RemoveDeltaOp(setOf("a")), VanillaORMapTag),
          "Hr",
          """0a 57 08 01 12 51 0a 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7
            01 15 15 81 e9 7d 1d f4 10 22 11 10 01 12 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65
            2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 1a 01 61 18 00"""),
        (
          "an ORMap.RemoveKeyDeltaOp",
          ORMap.RemoveKeyDeltaOp(ORSet.RemoveDeltaOp(setOf("a")), "a", ORMultiMapWithValueDeltasTag),
          "Hk",
          """0a 5c 08 02 12 51 0a 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7
            01 15 15 81 e9 7d 1d f4 10 22 11 10 01 12 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65
            2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 1a 01 61 18 06 22 03 0a 01 61"""),
        (
          "an ORMap.UpdateDeltaOp",
          ORMap.UpdateDeltaOp(
            ORSet.AddDeltaOp(setOf("a")),
            Map("a" -> ORSet.AddDeltaOp(setOf("b")), "c" -> ORSet.RemoveDeltaOp(setOf("d"))),
            ORMultiMapWithValueDeltasTag),
          "Hu",
          """0a 97 02 08 03 12 51 0a 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0
            c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 12 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c
            65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 1a 01 61 18 06 22 5e 0a 01 61 12
            59 0a 51 0a 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15
            81 e9 7d 1d f4 10 22 11 10 01 12 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72
            67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 1a 01 62 10 0b 22 02 43 61 22 5e 0a 01 63 12
            59 0a 51 0a 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15
            81 e9 7d 1d f4 10 22 11 10 01 12 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72
            67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 1a 01 64 10 0b 22 02 43 72"""),
        (
          "an ORMap.DeltaGroup",
          ORMap.DeltaGroup(elements.zip(zeroTags).toVector.flatMap { case (key, zeroTag) =>
            Vector(
              ORMap.PutDeltaOp(ORSet.AddDeltaOp(setOf(key)), key -> Flag.Enabled, zeroTag),
              ORMap.RemoveKeyDeltaOp(ORSet.RemoveDeltaOp(setOf(key)), key, zeroTag))
          }),
          "Hg",
          """0a 67 08 00 12 51 0a 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7
            01 15 15 81 e9 7d 1d f4 10 22 11 10 01 12 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65
            2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 1a 01 65 18 00 22 0e 0a 01 65 12 09
            0a 02 08 01 10 0b 22 01 44 0a 5c 08 02 12 51 0a 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70
            6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 12 25 0a 23 0a 1f 0a 13 0a 0d
            61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 1a 01 65
            18 00 22 03 0a 01 65 0a 66 08 00 12 51 0a 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65
            2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 12 25 0a 23 0a 1f 0a 13 0a 0d 61 2e
            65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 22 01 12 18 02
            22 0d 12 09 0a 02 08 01 10 0b 22 01 44 18 12 0a 5b 08 02 12 51 0a 25 0a 23 0a 1f 0a 13 0a 0d 61
            2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 12 25 0a 23
            0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22
            11 10 01 22 01 12 18 02 22 02 18 12 0a 66 08 00 12 51 0a 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78
            61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 12 25 0a 23 0a 1f 0a
            13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01
            2a 01 14 18 04 22 0d 12 09 0a 02 08 01 10 0b 22 01 44 20 14 0a 5b 08 02 12 51 0a 25 0a 23 0a 1f
            0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10
            01 12 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9
            7d 1d f4 10 22 11 10 01 2a 01 14 18 04 22 02 20 14 0a 77 08 00 12 59 0a 25 0a 23 0a 1f 0a 13 0a
            0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 12 25
            0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4
            10 22 11 10 01 32 09 0a 02 08 01 10 0b 22 01 44 18 06 22 16 12 09 0a 02 08 01 10 0b 22 01 44 2a
            09 0a 02 08 01 10 0b 22 01 44 0a 6c 08 02 12 59 0a 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d
            70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 12 25 0a 23 0a 1f 0a 13 0a
            0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 32 09
            0a 02 08 01 10 0b 22 01 44 18 06 22 0b 2a 09 0a 02 08 01 10 0b 22 01 44 0a d9 01 08 00 12 85 01
            0a 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d
            1d f4 10 22 11 10 01 12 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0
            c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 01 3a 35 70 65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 62
            2e 65 78 61 6d 70 6c 65 2e 6f 72 67 3a 32 35 35 32 30 2f 75 73 65 72 2f 63 68 65 63 6b 6f 75 74
            23 31 30 30 32 18 08 22 4b 12 09 0a 02 08 01 10 0b 22 01 44 2a 3e 0a 37 0a 35 70 65 6b 6b 6f 3a
            2f 2f 6f 72 64 65 72 73 40 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 3a 32 35 35 32 30 2f 75 73 65
            72 2f 63 68 65 63 6b 6f 75 74 23 31 30 30 32 10 10 22 01 47 0a ce 01 08 02 12 85 01 0a 25 0a 23
            0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22
            11 10 01 12 25 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15
            81 e9 7d 1d f4 10 22 11 10 01 3a 35 70 65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 62 2e 65 78 61
            6d 70 6c 65 2e 6f 72 67 3a 32 35 35 32 30 2f 75 73 65 72 2f 63 68 65 63 6b 6f 75 74 23 31 30 30
            32 18 08 22 40 2a 3e 0a 37 0a 35 70 65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 62 2e 65 78 61 6d
            70 6c 65 2e 6f 72 67 3a 32 35 35 32 30 2f 75 73 65 72 2f 63 68 65 63 6b 6f 75 74 23 31 30 30 32
            10 10 22 01 47"""),
        (
          "an LWWMap",
          new LWWMap(mapOf(new LWWRegister(nodeB, "paid", 1700000000000L), LWWMapTag)),
          "I",
          """1f 8b 08 00 00 00 00 00 00 ff e3 da c5 c2 a5 ca a5 cc 25 cf 25 cc c5 9b a8 97 5a 91 98 5b 90 93
            aa 97 5f 94 2e b0 e1 38 a3 a8 68 e3 cb 5a d9 2f 02 4a 82 02 5c 42 44 29 63 23 4e 19 23 71 ca d8
            89 53 c6 44 9c 32 0e e2 94 31 13 a7 8c 93 38 65 2c c4 29 23 32 78 59 a5 18 13 a5 18 53 95 98 f8
            84 b4 98 04 44 8c 38 b8 18 93 04 b8 95 18 53 8c 38 b9 98 38 18 41 4c 17 2b c3 82 d4 ec ec 7c 2b
            7d fd fc a2 94 d4 a2 62 07 14 03 ad 8c 4c 4d 8d 0c f4 4b 8b 53 8b f4 93 13 8b 4a 94 0d 0d 0c 0c
            ad 4c d1 b4 24 e1 d4 92 91 9a 9c 9d 5f 0a d6 66 24 64 ce c5 98 28 64 c4 d1 b0 60 f5 bf 9f 49 42
            60 d7 27 61 b8 fe df ff ff ff 65 81 f8 bf 14 07 17 4b 41 62 66 8a 80 08 48 63 2a 59 1a cd c8 d1
            25 c1 47 a6 3e 21 f2 f4 29 08 90 a9 4f 44 c8 8e 1c 7d 5a f0 64 20 64 4f 96 7e 44 e2 11 2a 20 cb
            00 2b 2e 63 2e d2 93 9d 80 80 12 a3 bb 50 09 59 36 da 71 99 73 91 97 6a c1 b6 02 00 49 2c 46 a2
            f8 04 00 00"""),
        ("an LWWMapKey", LWWMapKey("orders"), "i", "6f 72 64 65 72 73"),
        (
          "a PNCounterMap",
          new PNCounterMap(mapOf(PNCounter().increment(nodeA, 3), PNCounterMapTag)),
          "J",
          """1f 8b 08 00 00 00 00 00 00 ff e3 da c5 c2 a5 ca a5 cc 25 cf 25 cc c5 9b a8 97 5a 91 98 5b 90 93
            aa 97 5f 94 2e b0 e1 38 a3 a8 68 e3 cb 5a d9 2f 02 4a 82 02 5c 42 44 29 63 23 4e 19 23 71 ca d8
            89 53 c6 44 9c 32 0e e2 94 31 13 a7 8c 93 38 65 2c c4 29 23 32 78 59 a5 18 13 a5 18 53 95 98 f8
            84 b4 98 04 44 8c 38 b8 18 93 04 b8 95 18 53 8c 38 b9 98 38 18 41 4c 17 2b c3 82 d4 ec ec 7c 2b
            7d fd fc a2 94 d4 a2 62 07 14 03 ad 8c 4c 4d 8d 0c f4 4b 8b 53 8b f4 93 13 8b 4a 94 0d 0d 0c 0c
            ad 4c d1 b4 24 e1 d4 92 91 9a 9c 9d 5f 0a d6 66 24 a4 cf c5 98 28 a4 c5 a5 c6 a5 42 d0 e9 42 8c
            cc 42 0c 20 0d a9 24 69 d0 23 45 b5 04 1f 89 ea 85 48 53 af 20 40 a2 7a 11 21 33 52 d4 6b c1 a3
            53 c8 9c 24 7d 88 c8 17 ca 20 49 a3 15 97 31 17 e9 c9 45 40 40 89 d1 5d 28 87 24 9b ec b8 cc b9
            c8 4b 65 60 db 00 a8 73 a8 22 a8 04 00 00"""),
        ("a PNCounterMapKey", PNCounterMapKey("orders"), "j", "6f 72 64 65 72 73"),
        (
          "an ORMultiMap",
          new ORMultiMap(mapOf(setOf("b"), ORMultiMapTag), withValueDeltas = false),
          "K",
          """1f 8b 08 00 00 00 00 00 00 ff e3 da c5 c2 a5 ca a5 cc 25 cf 25 cc c5 9b a8 97 5a 91 98 5b 90 93
            aa 97 5f 94 2e b0 e1 38 a3 a8 68 e3 cb 5a d9 2f 02 4a 82 02 5c 42 44 29 63 23 4e 19 23 71 ca d8
            89 53 c6 44 9c 32 0e e2 94 31 13 a7 8c 93 38 65 2c c4 29 23 32 78 59 a5 18 13 a5 18 53 95 98 f8
            84 b4 98 04 44 8c 38 b8 18 93 04 b8 95 18 53 8c 38 b9 98 38 18 41 4c 17 2b c3 82 d4 ec ec 7c 2b
            7d fd fc a2 94 d4 a2 62 07 14 03 ad 8c 4c 4d 8d 0c f4 4b 8b 53 8b f4 93 13 8b 4a 94 0d 0d 0c 0c
            ad 4c d1 b4 24 e1 d4 92 91 9a 9c 9d 5f 0a d6 66 24 14 c6 c5 98 28 14 48 5c 02 22 32 ca 19 a5 18
            93 40 e6 a6 d2 c2 dc 50 1a 18 2a c1 47 1b 63 85 68 62 ac 82 00 6d 8c 15 11 8a a5 81 b1 5a f0 f4
            2d 14 47 0b e3 11 99 46 a8 9f 91 16 16 58 71 19 73 91 9e 1d 05 04 94 18 dd 85 26 d3 c4 45 76 5c
            e6 5c e4 e5 76 b0 ab 00 08 53 55 4a 30 06 00 00"""),
        (
          "an ORMultiMap with value deltas",
          new ORMultiMap(mapOf(setOf("b"), ORMultiMapWithValueDeltasTag), withValueDeltas = true),
          "K",
          """1f 8b 08 00 00 00 00 00 00 ff e3 da c5 c2 a5 ca a5 cc 25 cf 25 cc c5 9b a8 97 5a 91 98 5b 90 93
            aa 97 5f 94 2e b0 e1 38 a3 a8 68 e3 cb 5a d9 2f 02 4a 82 02 5c 42 44 29 63 23 4e 19 23 71 ca d8
            89 53 c6 44 9c 32 0e e2 94 31 13 a7 8c 93 38 65 2c c4 29 23 32 78 59 a5 18 13 a5 18 53 95 98 f8
            84 b4 98 04 44 8c 38 b8 18 93 04 b8 95 18 53 8c 38 b9 98 38 18 41 4c 17 2b c3 82 d4 ec ec 7c 2b
            7d fd fc a2 94 d4 a2 62 07 14 03 ad 8c 4c 4d 8d 0c f4 4b 8b 53 8b f4 93 13 8b 4a 94 0d 0d 0c 0c
            ad 4c d1 b4 24 e1 d4 92 91 9a 9c 9d 5f 0a d6 66 24 14 c6 c5 98 28 14 48 5c 02 22 32 ca 19 a5 18
            93 40 e6 a6 d2 c2 dc 50 1a 18 2a c1 47 1b 63 85 68 62 ac 82 00 6d 8c 15 11 8a a5 81 b1 5a f0 f4
            2d 14 47 0b e3 11 99 46 a8 9f 91 16 16 58 71 19 73 91 9e 1d 05 04 94 18 dd 85 26 d3 c4 45 76 5c
            e6 5c e4 e5 76 b0 ab 24 18 01 23 7a 7e 8e 32 06 00 00"""),
        ("an ORMultiMapKey", ORMultiMapKey("orders"), "k", "6f 72 64 65 72 73"),
        (
          "a VersionVector",
          versions,
          "L",
          """0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4
            10 22 11 10 03 0a 23 0a 1f 0a 13 0a 0d 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 fe
            ff ff ff 1d ff ff ff ff 10 05"""),
        ("an UnspecificKey", Key.UnspecificKey("orders"), "m", "6f 72 64 65 72 73")))
  }

  "The serializer of replicator messages" must {
    behave.like(
      compatibleWithPekko200(
        serializerId = 12,
        compressed = Set("N"),
        (
          "Get with ReadLocal",
          Get(dataKey, ReadLocal),
          "A",
          "0a 0d 0a 06 6f 72 64 65 72 73 10 0b 22 01 62 10 02 18 00"),
        (
          "Get with ReadFrom",
          Get(dataKey, ReadFrom(2, 3.seconds), Some("request")),
          "A",
          """0a 0d 0a 06 6f 72 64 65 72 73 10 0b 22 01 62 10 04 18 b8 17 22 0b 0a 07 72 65 71 75 65 73 74 10
            14"""),
        (
          "Get with ReadMajority",
          Get(dataKey, ReadMajority(3.seconds)),
          "A",
          "0a 0d 0a 06 6f 72 64 65 72 73 10 0b 22 01 62 10 00 18 b8 17"),
        (
          "Get with ReadMajority and a minimum",
          Get(dataKey, ReadMajority(3.seconds, minCap = 5)),
          "A",
          "0a 0d 0a 06 6f 72 64 65 72 73 10 0b 22 01 62 10 00 18 b8 17 28 05"),
        (
          "Get with ReadMajorityPlus",
          Get(dataKey, ReadMajorityPlus(3.seconds, additional = 2, minCap = 5)),
          "A",
          "0a 0d 0a 06 6f 72 64 65 72 73 10 0b 22 01 62 10 00 18 b8 17 28 05 30 02"),
        (
          "Get with ReadAll and a timeout of more than Int.MaxValue ms",
          Get(dataKey, ReadAll(30.days)),
          "A",
          "0a 0d 0a 06 6f 72 64 65 72 73 10 0b 22 01 62 10 01 18 80 90 fb d3 09"),
        (
          "GetSuccess",
          GetSuccess(dataKey, Some("request"))(data),
          "B",
          """0a 0d 0a 06 6f 72 64 65 72 73 10 0b 22 01 62 12 0a 0a 03 0a 01 61 10 0b 22 01 42 22 0b 0a 07 72
            65 71 75 65 73 74 10 14"""),
        (
          "GetSuccess without a request",
          GetSuccess(dataKey, None)(data),
          "B",
          "0a 0d 0a 06 6f 72 64 65 72 73 10 0b 22 01 62 12 0a 0a 03 0a 01 61 10 0b 22 01 42"),
        (
          "NotFound",
          NotFound(dataKey, Some("request")),
          "C",
          "0a 0d 0a 06 6f 72 64 65 72 73 10 0b 22 01 62 12 0b 0a 07 72 65 71 75 65 73 74 10 14"),
        ("NotFound without a request", NotFound(dataKey, None), "C", "0a 0d 0a 06 6f 72 64 65 72 73 10 0b 22 01 62"),
        (
          "GetFailure",
          GetFailure(dataKey, Some("request")),
          "D",
          "0a 0d 0a 06 6f 72 64 65 72 73 10 0b 22 01 62 12 0b 0a 07 72 65 71 75 65 73 74 10 14"),
        (
          "GetFailure without a request",
          GetFailure(dataKey, None),
          "D",
          "0a 0d 0a 06 6f 72 64 65 72 73 10 0b 22 01 62"),
        (
          "Subscribe",
          Subscribe(dataKey, cart),
          "E",
          """0a 0d 0a 06 6f 72 64 65 72 73 10 0b 22 01 62 12 31 70 65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40
            61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 3a 32 35 35 32 30 2f 75 73 65 72 2f 63 61 72 74 23 31 30
            30 31"""),
        (
          "Unsubscribe",
          Unsubscribe(dataKey, cart),
          "F",
          """0a 0d 0a 06 6f 72 64 65 72 73 10 0b 22 01 62 12 31 70 65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40
            61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 3a 32 35 35 32 30 2f 75 73 65 72 2f 63 61 72 74 23 31 30
            30 31"""),
        (
          "Changed",
          Changed(dataKey)(data),
          "G",
          "0a 0d 0a 06 6f 72 64 65 72 73 10 0b 22 01 62 12 0a 0a 03 0a 01 61 10 0b 22 01 42"),
        ("DataEnvelope", DataEnvelope(data), "H", "0a 0a 0a 03 0a 01 61 10 0b 22 01 42"),
        (
          "DataEnvelope with pruning and delta versions",
          envelope,
          "H",
          """0a 0a 0a 03 0a 01 61 10 0b 22 01 42 12 6e 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72
            67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 12 1f 0a 13 0a 0d 62 2e 65 78 61 6d 70 6c 65 2e 6f
            72 67 10 b0 c7 01 15 fe ff ff ff 1d ff ff ff ff 18 00 22 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e
            6f 72 67 10 b0 c7 01 22 13 0a 0d 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 12 3e 0a 1f
            0a 13 0a 0d 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 fe ff ff ff 1d ff ff ff ff 12
            12 0a 06 0a 01 63 10 bb 39 15 01 00 00 00 1d 00 00 00 00 18 01 28 80 a0 ab fe f9 62 1a 4a 0a 23
            0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22
            11 10 03 0a 23 0a 1f 0a 13 0a 0d 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 fe ff ff
            ff 1d ff ff ff ff 10 05"""),
        (
          "Write",
          Write("orders", envelope, Some(nodeA)),
          "I",
          """0a 06 6f 72 64 65 72 73 12 88 02 0a 0a 0a 03 0a 01 61 10 0b 22 01 42 12 6e 0a 1f 0a 13 0a 0d 61
            2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 12 1f 0a 13 0a 0d
            62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 fe ff ff ff 1d ff ff ff ff 18 00 22 13 0a
            0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 22 13 0a 0d 62 2e 65 78 61 6d 70 6c 65 2e
            6f 72 67 10 b0 c7 01 12 3e 0a 1f 0a 13 0a 0d 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01
            15 fe ff ff ff 1d ff ff ff ff 12 12 0a 06 0a 01 63 10 bb 39 15 01 00 00 00 1d 00 00 00 00 18 01
            28 80 a0 ab fe f9 62 1a 4a 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0
            c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 03 0a 23 0a 1f 0a 13 0a 0d 62 2e 65 78 61 6d 70 6c 65 2e
            6f 72 67 10 b0 c7 01 15 fe ff ff ff 1d ff ff ff ff 10 05 1a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70
            6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11"""),
        ("WriteAck", WriteAck, "J", ""),
        (
          "Read",
          Read("orders", Some(nodeA)),
          "K",
          """0a 06 6f 72 64 65 72 73 12 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15
            15 81 e9 7d 1d f4 10 22 11"""),
        (
          "ReadResult",
          ReadResult(Some(envelope)),
          "L",
          """0a 88 02 0a 0a 0a 03 0a 01 61 10 0b 22 01 42 12 6e 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65
            2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 12 1f 0a 13 0a 0d 62 2e 65 78 61 6d 70 6c
            65 2e 6f 72 67 10 b0 c7 01 15 fe ff ff ff 1d ff ff ff ff 18 00 22 13 0a 0d 61 2e 65 78 61 6d 70
            6c 65 2e 6f 72 67 10 b0 c7 01 22 13 0a 0d 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 12
            3e 0a 1f 0a 13 0a 0d 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 fe ff ff ff 1d ff ff
            ff ff 12 12 0a 06 0a 01 63 10 bb 39 15 01 00 00 00 1d 00 00 00 00 18 01 28 80 a0 ab fe f9 62 1a
            4a 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d
            f4 10 22 11 10 03 0a 23 0a 1f 0a 13 0a 0d 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15
            fe ff ff ff 1d ff ff ff ff 10 05"""),
        ("ReadResult without data", ReadResult(None), "L", ""),
        (
          "Status",
          Status(
            Map("orders" -> (digest -> 1700000000000L)),
            chunk = 3,
            totChunks = 10,
            Some(nodeA.longUid),
            Some(nodeB.longUid)),
          "M",
          """08 03 10 0a 1a 14 0a 06 6f 72 64 65 72 73 12 03 01 02 03 18 80 a0 ab fe f9 62 21 15 81 e9 7d f4
            10 22 11 29 fe ff ff ff ff ff ff ff"""),
        (
          "Status without the optional fields",
          Status(Map("orders" -> (digest -> 0L)), chunk = 3, totChunks = 10, None, Some(nodeB.longUid)),
          "M",
          "08 03 10 0a 1a 0d 0a 06 6f 72 64 65 72 73 12 03 01 02 03 29 fe ff ff ff ff ff ff ff"),
        (
          "Gossip",
          Gossip(
            Map("orders" -> (envelope -> 1700000000000L)),
            sendBack = true,
            Some(nodeA.longUid),
            Some(nodeB.longUid)),
          "N",
          """1f 8b 08 00 00 00 00 00 00 ff e3 60 14 9a c5 c4 c5 96 5f 94 92 5a 54 2c d4 c1 c4 c5 c5 c5 cc c5
            98 28 c0 ad c4 e8 24 94 c7 25 cf 25 cc c5 9b a8 97 5a 91 98 5b 90 93 aa 97 5f 94 2e b0 e1 38 a3
            a8 68 e3 cb 5a d9 2f 02 4a 82 42 60 05 49 18 0a fe fd ff ff 5f 16 88 ff 4b 30 28 61 33 41 09 9b
            2e 21 3b 2e 42 c6 09 09 71 b1 71 31 26 0b ec b6 14 65 64 60 60 90 05 62 06 09 46 8d 86 05 ab ff
            fd 4c 92 f2 e2 52 26 e8 62 01 66 98 22 3c d6 08 b0 4a 40 8c 94 04 e9 03 69 53 04 c9 81 00 00 c8
            15 96 74 31 01 00 00"""),
        (
          "Gossip without the optional fields",
          Gossip(Map("orders" -> (DataEnvelope(data) -> 0L)), sendBack = false, None, Some(nodeB.longUid)),
          "N",
          """1f 8b 08 00 00 00 00 00 00 ff e3 60 10 12 e3 62 cb 2f 4a 49 2d 2a 16 e2 e1 e2 e2 62 e6 62 4c 14
            e0 56 62 74 52 fc f7 1f 02 00 75 20 69 e6 23 00 00 00"""),
        ("WriteNack", WriteNack, "O", ""),
        (
          "DurableDataEnvelope",
          new DurableDataEnvelope(DataEnvelope(data, pruning = Map(nodeB -> PruningPerformed(1700000000000L)))),
          "P",
          """0a 0a 0a 03 0a 01 61 10 0b 22 01 42 12 3e 0a 1f 0a 13 0a 0d 62 2e 65 78 61 6d 70 6c 65 2e 6f 72
            67 10 b0 c7 01 15 fe ff ff ff 1d ff ff ff ff 12 12 0a 06 0a 01 63 10 bb 39 15 01 00 00 00 1d 00
            00 00 00 18 01 28 80 a0 ab fe f9 62"""),
        (
          "DeltaPropagation",
          DeltaPropagation(nodeA, reply = true, Map("orders" -> Delta(envelope, 3L, 5L))),
          "Q",
          """0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22
            11 12 97 02 0a 06 6f 72 64 65 72 73 12 88 02 0a 0a 0a 03 0a 01 61 10 0b 22 01 42 12 6e 0a 1f 0a
            13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 12 1f
            0a 13 0a 0d 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 fe ff ff ff 1d ff ff ff ff 18
            00 22 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 22 13 0a 0d 62 2e 65 78 61 6d
            70 6c 65 2e 6f 72 67 10 b0 c7 01 12 3e 0a 1f 0a 13 0a 0d 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67
            10 b0 c7 01 15 fe ff ff ff 1d ff ff ff ff 12 12 0a 06 0a 01 63 10 bb 39 15 01 00 00 00 1d 00 00
            00 00 18 01 28 80 a0 ab fe f9 62 1a 4a 0a 23 0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f
            72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22 11 10 03 0a 23 0a 1f 0a 13 0a 0d 62 2e 65 78 61 6d
            70 6c 65 2e 6f 72 67 10 b0 c7 01 15 fe ff ff ff 1d ff ff ff ff 10 05 18 03 20 05 18 01"""),
        (
          "DeltaPropagation without the optional fields",
          DeltaPropagation(nodeA, reply = false, Map("orders" -> Delta(DataEnvelope(data), 3L, 3L))),
          "Q",
          """0a 1f 0a 13 0a 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 10 b0 c7 01 15 15 81 e9 7d 1d f4 10 22
            11 12 18 0a 06 6f 72 64 65 72 73 12 0c 0a 0a 0a 03 0a 01 61 10 0b 22 01 42 18 03"""),
        ("DeltaNack", DeltaNack, "R", "")))
  }

  private def compatibleWithPekko200(
      serializerId: Int,
      compressed: Set[String],
      fixtures: (String, AnyRef, String, String)*): Unit =
    fixtures.foreach { case (name, message, manifest, hex) =>
      val bytes = HexFormat.of.parseHex(hex.filterNot(_.isWhitespace))

      def verifyEncoded(message: AnyRef): Unit = {
        val serializer = serialization.findSerializerFor(message)
        serializer.identifier shouldBe serializerId
        Serializers.manifestFor(serializer, message) shouldBe manifest

        val encoded = serialization.serialize(message).get
        // The compressed bytes depend on the JDK, so compare what is inside.
        if (compressed(manifest)) decompress(encoded) shouldBe decompress(bytes)
        else encoded shouldBe bytes
      }

      s"encode $name as in Pekko 2.0.0" in {
        verifyEncoded(message)
      }

      s"decode $name from the Pekko 2.0.0 fixture" in {
        val decoded = serialization.deserialize(bytes, serializerId, manifest).get
        (decoded, zeroTag(decoded)) shouldBe ((message, zeroTag(message)))
        // Equality leaves out some of the content and doesn't tell an Int from a Long.
        verifyEncoded(decoded)
      }
    }

  private def decompress(bytes: Array[Byte]): Array[Byte] =
    new ReplicatedDataSerializer(system.asInstanceOf[ExtendedActorSystem]).decompress(bytes)

  // Only the host, the port and the uid of a node are on the wire.
  private def node(host: String, uid: Long): UniqueAddress =
    UniqueAddress(provider.getDefaultAddress.copy(host = Some(host), port = Some(25520)), uid)

  // ORSet.add takes the versions from a counter of the JVM, so they would depend on what ran before.
  private def setOf(elements: Any*): ORSet[Any] = {
    val dots = elements.zipWithIndex.map { case (element, i) => element -> VersionVector(nodeA, i + 1L) }
    new ORSet(dots.toMap, VersionVector(nodeA, elements.size.toLong))
  }

  private def mapOf[B <: ReplicatedData](value: B, zeroTag: ORMap.ZeroTag): ORMap[Any, B] =
    new ORMap(setOf(elements: _*), elements.map(_ -> value).toMap, zeroTag)

  // The zero tag of a map is neither on the wire nor part of its equality.
  private def zeroTag(message: AnyRef): Option[ORMap.ZeroTag] = message match {
    case map: ORMap[?, ?]      => Some(map.zeroTag)
    case map: LWWMap[?, ?]     => Some(map.underlying.zeroTag)
    case map: PNCounterMap[?]  => Some(map.underlying.zeroTag)
    case map: ORMultiMap[?, ?] => Some(map.underlying.zeroTag)
    case _                     => None
  }
}
