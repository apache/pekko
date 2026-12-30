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

package org.apache.pekko.cluster.sharding.protobuf

import java.util.HexFormat

import org.apache.pekko
import pekko.actor.{ ActorRef, ExtendedActorSystem }
import pekko.cluster.sharding.ShardCoordinator.Internal._
import pekko.serialization.{ SerializationExtension, Serializers }
import pekko.testkit.PekkoSpec

/**
 * Pins the bytes that shard regions and the shard coordinator exchange in a mixed-version cluster,
 * because a round trip through the current serializer doesn't notice a change that affects both
 * directions.
 *
 * All bytes were captured from the released Pekko 2.0.0 on Scala 2.13 and 3.
 */
class ShardCoordinatorWireFormatSpec extends PekkoSpec("""
    pekko.actor.provider = cluster
    pekko.remote.artery.canonical.hostname = localhost
    pekko.remote.artery.canonical.port = 0
    pekko.remote.classic.netty.tcp.port = 0
    """) {

  private val serialization = SerializationExtension(system)
  private val serializerId = 13

  private val region = remoteRef("pekko://orders@a.example.org:25520/system/sharding/cart#1001")
  private val coordinator =
    remoteRef("pekko://orders@b.example.org:25521/system/sharding/cartCoordinator/singleton/coordinator#-7")

  private def remoteRef(path: String): ActorRef =
    system.asInstanceOf[ExtendedActorSystem].provider.resolveActorRef(path)

  // Many of these messages have the same bytes, only the manifest tells them apart.
  // A single shard avoids depending on the order of sets and maps.
  private val fixtures = List[(AnyRef, String, String)](
    (
      Register(region),
      "BA",
      """0a 3c 70 65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 3a 32
        35 35 32 30 2f 73 79 73 74 65 6d 2f 73 68 61 72 64 69 6e 67 2f 63 61 72 74 23 31 30 30 31"""),
    (
      RegisterProxy(region),
      "BB",
      """0a 3c 70 65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 3a 32
        35 35 32 30 2f 73 79 73 74 65 6d 2f 73 68 61 72 64 69 6e 67 2f 63 61 72 74 23 31 30 30 31"""),
    (
      RegisterAck(coordinator),
      "BC",
      """0a 5b 70 65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 62 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 3a 32
        35 35 32 31 2f 73 79 73 74 65 6d 2f 73 68 61 72 64 69 6e 67 2f 63 61 72 74 43 6f 6f 72 64 69 6e
        61 74 6f 72 2f 73 69 6e 67 6c 65 74 6f 6e 2f 63 6f 6f 72 64 69 6e 61 74 6f 72 23 2d 37"""),
    (GetShardHome("订单-7"), "BD", "0a 08 e8 ae a2 e5 8d 95 2d 37"),
    (
      ShardHome("订单-7", region),
      "BE",
      """0a 08 e8 ae a2 e5 8d 95 2d 37 12 3c 70 65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 61 2e 65 78 61
        6d 70 6c 65 2e 6f 72 67 3a 32 35 35 32 30 2f 73 79 73 74 65 6d 2f 73 68 61 72 64 69 6e 67 2f 63
        61 72 74 23 31 30 30 31"""),
    (
      ShardHomes(Map(region -> List("订单-7"))),
      "BN",
      """0a 48 0a 3c 70 65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67
        3a 32 35 35 32 30 2f 73 79 73 74 65 6d 2f 73 68 61 72 64 69 6e 67 2f 63 61 72 74 23 31 30 30 31
        12 08 e8 ae a2 e5 8d 95 2d 37"""),
    (HostShard("订单-7"), "BF", "0a 08 e8 ae a2 e5 8d 95 2d 37"),
    (ShardStarted("订单-7"), "BG", "0a 08 e8 ae a2 e5 8d 95 2d 37"),
    (BeginHandOff("订单-7"), "BH", "0a 08 e8 ae a2 e5 8d 95 2d 37"),
    (BeginHandOffAck("订单-7"), "BI", "0a 08 e8 ae a2 e5 8d 95 2d 37"),
    (HandOff("订单-7"), "BJ", "0a 08 e8 ae a2 e5 8d 95 2d 37"),
    (ShardStopped("订单-7"), "BK", "0a 08 e8 ae a2 e5 8d 95 2d 37"),
    (
      GracefulShutdownReq(region),
      "BL",
      """0a 3c 70 65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 3a 32
        35 35 32 30 2f 73 79 73 74 65 6d 2f 73 68 61 72 64 69 6e 67 2f 63 61 72 74 23 31 30 30 31"""),
    (
      RegionStopped(region),
      "BM",
      """0a 3c 70 65 6b 6b 6f 3a 2f 2f 6f 72 64 65 72 73 40 61 2e 65 78 61 6d 70 6c 65 2e 6f 72 67 3a 32
        35 35 32 30 2f 73 79 73 74 65 6d 2f 73 68 61 72 64 69 6e 67 2f 63 61 72 74 23 31 30 30 31"""),
    (StopShards(Set("订单-7")), "ST", "0a 08 e8 ae a2 e5 8d 95 2d 37"))

  "The serializer of shard coordinator messages" must {
    fixtures.foreach { case (message, manifest, hex) =>
      val bytes = HexFormat.of.parseHex(hex.filterNot(_.isWhitespace))

      s"encode $message as in Pekko 2.0.0" in {
        val serializer = serialization.findSerializerFor(message)
        serializer.identifier shouldBe serializerId
        Serializers.manifestFor(serializer, message) shouldBe manifest
        serialization.serialize(message).get shouldBe bytes
      }

      s"decode $message from the Pekko 2.0.0 fixture" in {
        serialization.deserialize(bytes, serializerId, manifest).get shouldBe message
      }
    }
  }
}
