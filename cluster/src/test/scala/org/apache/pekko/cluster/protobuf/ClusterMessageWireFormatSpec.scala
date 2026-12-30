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

package org.apache.pekko.cluster.protobuf

import java.util.HexFormat

import scala.collection.immutable.SortedSet

import org.apache.pekko
import pekko.actor.{ Address, ExtendedActorSystem }
import pekko.cluster._
import pekko.cluster.ClusterHeartbeatSender.{ Heartbeat, HeartbeatRsp }
import pekko.cluster.ClusterUserAction.{ Down, Leave }
import pekko.cluster.InternalClusterAction._
import pekko.cluster.protobuf.msg.{ ClusterMessages => cm }
import pekko.cluster.routing.{ ClusterRouterPool, ClusterRouterPoolSettings }
import pekko.remote.ByteStringUtils
import pekko.routing.RoundRobinPool
import pekko.serialization.{ SerializationExtension, Serializers }
import pekko.testkit.PekkoSpec
import pekko.util.Version

import com.typesafe.config.ConfigFactory

/**
 * Pins the bytes that the nodes of a mixed-version cluster exchange, because a round trip through
 * the current serializer doesn't notice a change that affects both directions.
 *
 * All bytes were captured from the released Pekko 2.0.0 on Scala 2.13 and 3.
 */
class ClusterMessageWireFormatSpec extends PekkoSpec("""
    pekko.actor.provider = cluster
    pekko.remote.artery.canonical.hostname = localhost
    pekko.remote.artery.canonical.port = 0
    pekko.remote.classic.netty.tcp.port = 0
    """) {

  private val serialization = SerializationExtension(system)
  private val serializerId = 5
  private val clusterSerializer = new ClusterMessageSerializer(system.asInstanceOf[ExtendedActorSystem])

  private val nodeA = UniqueAddress(Address("pekko", "orders", "a.example.org", 25520), 1234567890123456789L)
  private val nodeB = UniqueAddress(Address("pekko", "orders", "b.example.org", 25521), -2L)
  private val nodeC = UniqueAddress(Address("pekko", "orders", "c.example.org", 25522), 3L)
  private val config = ConfigFactory.parseString("""pekko.cluster.downing-provider-class = "" """)

  // nodeA sees nodeB as unreachable, and nodeC was removed. The serializer writes more than four members
  // in no fixed order.
  private val gossip = Gossip(
    members = SortedSet(
      new Member(nodeA, 1, MemberStatus.Up, Set("dc-east"), Version("1.2.3")),
      new Member(nodeB, 2, MemberStatus.Leaving, Set("dc-east"), Version("1.2.3"))),
    overview = GossipOverview(seen = Set(nodeA), reachability = Reachability.empty.unreachable(nodeA, nodeB)),
    version = VectorClock() :+ VectorClock.Node("node-a"),
    tombstones = Map(nodeC -> 1700000000000L))

  private val fixtures = List[(AnyRef, String, String)](
    (
      InitJoin(config),
      "IJ",
      """0a 33 7b 22 70 65 6b 6b 6f 22 3a 7b 22 63 6c 75 73 74 65 72 22 3a 7b 22 64 6f 77 6e 69 6e 67 2d
        70 72 6f 76 69 64 65 72 2d 63 6c 61 73 73 22 3a 22 22 7d 7d 7d"""),
    (
      InitJoinAck(nodeA.address, UncheckedConfig),
      "IJA",
      """0a 22 0a 06 6f 72 64 65 72 73 12 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 18 b0 c7 01 22 05 70
        65 6b 6b 6f 12 02 08 01"""),
    (
      InitJoinAck(nodeA.address, IncompatibleConfig),
      "IJA",
      """0a 22 0a 06 6f 72 64 65 72 73 12 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 18 b0 c7 01 22 05 70
        65 6b 6b 6f 12 02 08 02"""),
    (
      InitJoinAck(nodeA.address, CompatibleConfig(config)),
      "IJA",
      """0a 22 0a 06 6f 72 64 65 72 73 12 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 18 b0 c7 01 22 05 70
        65 6b 6b 6f 12 37 08 03 12 33 7b 22 70 65 6b 6b 6f 22 3a 7b 22 63 6c 75 73 74 65 72 22 3a 7b 22
        64 6f 77 6e 69 6e 67 2d 70 72 6f 76 69 64 65 72 2d 63 6c 61 73 73 22 3a 22 22 7d 7d 7d"""),
    (
      InitJoinNack(nodeA.address),
      "IJN",
      """0a 06 6f 72 64 65 72 73 12 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 18 b0 c7 01 22 05 70 65 6b
        6b 6f"""),
    (
      Join(nodeA, Set("dc-east"), Version("1.2.3")),
      "J",
      """0a 30 0a 22 0a 06 6f 72 64 65 72 73 12 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 18 b0 c7 01 22
        05 70 65 6b 6b 6f 10 95 82 a6 ef 07 18 f4 a1 88 89 01 12 07 64 63 2d 65 61 73 74 1a 05 31 2e 32
        2e 33"""),
    (
      Leave(nodeA.address),
      "L",
      """0a 06 6f 72 64 65 72 73 12 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 18 b0 c7 01 22 05 70 65 6b
        6b 6f"""),
    (
      Down(nodeA.address),
      "D",
      """0a 06 6f 72 64 65 72 73 12 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 18 b0 c7 01 22 05 70 65 6b
        6b 6f"""),
    (
      ExitingConfirmed(nodeA),
      "EC",
      """0a 22 0a 06 6f 72 64 65 72 73 12 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 18 b0 c7 01 22 05 70
        65 6b 6b 6f 10 95 82 a6 ef 07 18 f4 a1 88 89 01"""),
    (
      Heartbeat(nodeA.address, 7L, 1234567890123L),
      "HB",
      """0a 22 0a 06 6f 72 64 65 72 73 12 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 18 b0 c7 01 22 05 70
        65 6b 6b 6f 10 07 18 96 93 d8 9f ee 47"""),
    (
      HeartbeatRsp(nodeA, 7L, 1234567890123L),
      "HBR",
      """0a 30 0a 22 0a 06 6f 72 64 65 72 73 12 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 18 b0 c7 01 22
        05 70 65 6b 6b 6f 10 95 82 a6 ef 07 18 f4 a1 88 89 01 10 07 18 cb 89 ec 8f f7 23"""),
    (
      ClusterRouterPool(RoundRobinPool(4), ClusterRouterPoolSettings(8, 2, allowLocalRoutees = true, Set("worker"))),
      "CRP",
      """0a 0f 08 10 12 05 52 4f 52 52 50 1a 04 08 04 18 00 12 0e 08 08 10 02 18 01 2a 06 77 6f 72 6b 65
        72"""),
    (
      GossipStatus(nodeA, gossip.version, gossip.seenDigest),
      "GS",
      """0a 30 0a 22 0a 06 6f 72 64 65 72 73 12 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 18 b0 c7 01 22
        05 70 65 6b 6b 6f 10 95 82 a6 ef 07 18 f4 a1 88 89 01 12 20 36 63 65 63 38 61 35 62 62 33 33 61
        65 38 35 63 65 66 64 65 30 39 61 37 36 65 62 65 63 61 34 63 1a 08 08 00 12 04 08 00 10 01 22 14
        0d 8c 0e 7b da 2d c0 0c 6f b0 0b 26 ba 47 af d0 00 5f 33 94"""),
    (
      Welcome(nodeA, gossip),
      "W",
      """1f 8b 08 00 00 00 00 00 00 ff e3 32 e0 52 e2 62 cb 2f 4a 49 2d 2a 16 e2 4d d4 4b ad 48 cc 2d c8
        49 d5 cb 2f 4a 97 d8 70 9c 51 89 b5 20 35 3b 3b 5f 60 6a d3 b2 f7 ec 12 5f 16 76 74 32 0a 75 30
        71 91 ac 09 55 47 12 8a 8e 8d 08 1d ff fe ff ff cf 2f f1 1f 44 72 69 20 eb 48 46 d1 b1 09 a1 83
        59 82 41 88 3d 25 59 37 35 b1 b8 44 4a c1 2c 39 35 d9 22 d1 34 29 c9 d8 38 31 d5 c2 34 39 35 2d
        25 d5 c0 32 d1 dc 2c 35 29 35 39 d1 24 59 89 9b 83 41 80 51 82 51 89 91 41 83 11 c8 61 14 60 92
        60 02 73 b4 04 38 18 84 78 80 98 8d 03 28 af 00 84 46 1c 40 1e 0b 48 bd 15 27 07 93 40 c3 85 a9
        ff f7 18 3a b1 1a ea 19 e9 19 43 29 00 14 55 7c e7 3d 01 00 00"""),
    (
      GossipEnvelope(nodeA, nodeB, gossip),
      "GE",
      """0a 30 0a 22 0a 06 6f 72 64 65 72 73 12 0d 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 18 b0 c7 01 22
        05 70 65 6b 6b 6f 10 95 82 a6 ef 07 18 f4 a1 88 89 01 12 30 0a 22 0a 06 6f 72 64 65 72 73 12 0d
        62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 18 b1 c7 01 22 05 70 65 6b 6b 6f 10 fe ff ff ff 0f 18 ff
        ff ff ff 0f 1a d0 01 1f 8b 08 00 00 00 00 00 00 ff e3 32 e0 52 e2 62 cb 2f 4a 49 2d 2a 16 e2 4d
        d4 4b ad 48 cc 2d c8 49 d5 cb 2f 4a 97 d8 70 9c 51 89 b5 20 35 3b 3b 5f 60 6a d3 b2 f7 ec 12 5f
        16 76 74 32 72 a1 e8 48 42 d1 b1 11 a1 e3 df ff ff ff f9 25 fe 83 48 2e 0d 64 1d c9 28 3a 36 21
        74 30 4b 30 08 b1 a7 24 eb a6 26 16 97 48 29 98 25 a7 26 5b 24 9a 26 25 19 1b 27 a6 5a 98 26 a7
        a6 a5 a4 1a 58 26 9a 9b a5 26 a5 26 27 9a 24 2b 71 73 30 08 30 4a 30 2a 31 32 68 30 02 39 8c 02
        4c 12 4c 60 8e 96 00 07 83 10 0f 10 b3 71 00 e5 15 80 d0 88 03 c8 63 01 a9 b7 e2 e4 60 12 68 b8
        30 f5 ff 1e 43 27 56 43 3d 23 3d 63 28 05 00 c6 50 c3 96 08 01 00 00"""))

  "The serializer of cluster messages" must {
    fixtures.foreach { case (message, manifest, hex) =>
      val bytes = HexFormat.of.parseHex(hex.filterNot(_.isWhitespace))

      s"encode ${name(message)} as in Pekko 2.0.0" in {
        val serializer = serialization.findSerializerFor(message)
        serializer.identifier shouldBe serializerId
        Serializers.manifestFor(serializer, message) shouldBe manifest
        uncompressed(serialization.serialize(message).get, manifest) shouldBe uncompressed(bytes, manifest)
      }

      s"decode ${name(message)} from the Pekko 2.0.0 fixture" in {
        comparable(serialization.deserialize(bytes, serializerId, manifest).get) shouldBe comparable(message)
      }
    }
  }

  private def name(message: AnyRef): String = message match {
    case _: Welcome        => "Welcome"
    case _: GossipEnvelope => "GossipEnvelope"
    case other             => other.toString
  }

  // The compressed bytes depend on the JDK, so compare what is inside.
  private def uncompressed(bytes: Array[Byte], manifest: String): Array[Byte] = manifest match {
    case "W"  => clusterSerializer.decompress(bytes)
    case "GE" =>
      val envelope = cm.GossipEnvelope.parseFrom(bytes)
      val gossip = clusterSerializer.decompress(envelope.getSerializedGossip.toByteArray)
      envelope.toBuilder.setSerializedGossip(ByteStringUtils.toProtoByteStringUnsafe(gossip)).build().toByteArray
    case _ => bytes
  }

  // Members are equal when their addresses are, and an envelope has no equality.
  private def comparable(message: Any): Any = message match {
    case Welcome(from, gossip)    => ("Welcome", from, comparable(gossip))
    case envelope: GossipEnvelope => (envelope.from, envelope.to, comparable(envelope.gossip))
    case gossip: Gossip           =>
      val members = gossip.members.toList.map(m => (m.uniqueAddress, m.upNumber, m.status, m.roles, m.appVersion))
      (members, gossip.overview, gossip.version, gossip.tombstones)
    case other => other
  }
}
