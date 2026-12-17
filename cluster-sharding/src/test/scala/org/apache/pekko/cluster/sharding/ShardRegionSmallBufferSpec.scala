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

package org.apache.pekko.cluster.sharding

import org.apache.pekko
import pekko.actor.{ Actor, Props }
import pekko.cluster.Cluster
import pekko.testkit.{ ImplicitSender, PekkoSpec, WithLogCapturing }

import com.typesafe.config.ConfigFactory

object ShardRegionSmallBufferSpec {
  val config = ConfigFactory.parseString("""
      pekko.loglevel = DEBUG
      pekko.loggers = ["org.apache.pekko.testkit.SilenceAllTestEventListener"]
      pekko.actor.provider = cluster
      pekko.remote.artery.canonical.port = 0
      pekko.remote.classic.netty.tcp.port = 0
      pekko.test.single-expect-default = 10 s
      pekko.cluster.sharding.state-store-mode = ddata
      pekko.cluster.sharding.distributed-data.durable.keys = []
      pekko.cluster.sharding.buffer-size = 5
    """)

  class EchoEntity extends Actor {
    override def receive: Receive = {
      case msg => sender() ! msg
    }
  }

  val extractEntityId: ShardRegion.ExtractEntityId = {
    case msg: Int => (msg.toString, msg)
  }

  val extractShardId: ShardRegion.ExtractShardId = {
    case _ => "1" // single shard, so that message order is kept in the buffer
  }
}

class ShardRegionSmallBufferSpec
    extends PekkoSpec(ShardRegionSmallBufferSpec.config)
    with ImplicitSender
    with WithLogCapturing {
  import ShardRegionSmallBufferSpec._

  "A ShardRegion with a buffer-size of less than 10" must {

    "buffer messages until the shard home is known" in {
      val region = ClusterSharding(system).start(
        "small-buffer",
        Props(new EchoEntity),
        ClusterShardingSettings(system),
        extractEntityId,
        extractShardId)

      // the node has not joined a cluster yet, so there is no coordinator and these must be buffered
      (1 to 5).foreach(region ! _)
      // the reply shows that the messages above were processed before the node joins
      region ! ShardRegion.GetShardRegionState
      expectMsgType[ShardRegion.CurrentShardRegionState]

      Cluster(system).join(Cluster(system).selfAddress)

      receiveN(5).toSet shouldEqual (1 to 5).toSet
    }
  }
}
