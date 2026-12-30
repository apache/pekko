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

package org.apache.pekko.cluster.sharding.typed

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.typesafe.config.ConfigFactory

class ClusterShardingSettingsSpec extends AnyWordSpec with Matchers {

  "The typed ClusterShardingSettings" must {

    "reject a buffer-size that is not positive" in {
      val tuningParameters =
        ClusterShardingSettings.fromConfig(ConfigFactory.load().getConfig("pekko.cluster.sharding")).tuningParameters

      tuningParameters.withBufferSize(1).bufferSize shouldBe 1
      Seq(0, -1).foreach { size =>
        intercept[IllegalArgumentException] {
          tuningParameters.withBufferSize(size)
        }.getMessage should include("buffer-size")
      }
    }

    "reject a snapshot-after that is not positive" in {
      val baseConfig = ConfigFactory.load().getConfig("pekko.cluster.sharding")
      val tuningParameters = ClusterShardingSettings.fromConfig(baseConfig).tuningParameters

      tuningParameters.withSnapshotAfter(1).snapshotAfter shouldBe 1
      Seq(0, -1).foreach { value =>
        intercept[IllegalArgumentException] {
          tuningParameters.withSnapshotAfter(value)
        }.getMessage should include("snapshot-after")

        intercept[IllegalArgumentException] {
          ClusterShardingSettings.fromConfig(
            ConfigFactory.parseString(s"snapshot-after = $value").withFallback(baseConfig))
        }.getMessage should include("snapshot-after")
      }
    }
  }
}
