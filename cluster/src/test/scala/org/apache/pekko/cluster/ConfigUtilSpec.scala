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

package org.apache.pekko.cluster

import org.apache.pekko
import pekko.testkit.PekkoSpec

import com.typesafe.config.ConfigFactory

class ConfigUtilSpec extends PekkoSpec {

  val pekkoSbrClass = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
  val akkaSbrClass = "akka.cluster.sbr.SplitBrainResolverProvider"

  "ConfigUtil" must {
    "support adaptAkkaToPekkoConfig" in {
      val akkaConfig = ConfigFactory.parseString(s"""
        akka.cluster.downing-provider-class = "$akkaSbrClass"
        akka.cluster.split-brain-resolver.active-strategy = keep-majority
        akka.version = "2.6.21"
        """)
      val pekkoConfig = ConfigUtil.adaptAkkaToPekkoConfig(akkaConfig)
      pekkoConfig.getString("pekko.cluster.downing-provider-class") should ===(pekkoSbrClass)
      pekkoConfig.getString("pekko.cluster.split-brain-resolver.active-strategy") should ===("keep-majority")
      pekkoConfig.getString("pekko.version") should ===("2.6.21")
    }
    "support adaptPekkoToAkkaConfig" in {
      val akkaConfig = ConfigFactory.parseString(s"""
        pekko.cluster.downing-provider-class = "$pekkoSbrClass"
        pekko.cluster.split-brain-resolver.active-strategy = keep-majority
        pekko.version = "1.2.3"
        """)
      val pekkoConfig = ConfigUtil.adaptPekkoToAkkaConfig(akkaConfig)
      pekkoConfig.getString("akka.cluster.downing-provider-class") should ===(akkaSbrClass)
      pekkoConfig.getString("akka.cluster.split-brain-resolver.active-strategy") should ===("keep-majority")
      pekkoConfig.getString("akka.version") should ===("1.2.3")
    }
    "support addAkkaConfig" in {
      val akkaConfig = ConfigFactory.parseString(s"""
        pekko.cluster.downing-provider-class = "$pekkoSbrClass"
        pekko.cluster.split-brain-resolver.active-strategy = keep-majority
        pekko.version = "1.2.3"
        """)
      val pekkoConfig = ConfigUtil.addAkkaConfig(akkaConfig, "2.6.21")
      pekkoConfig.getString("akka.cluster.downing-provider-class") should ===(akkaSbrClass)
      pekkoConfig.getString("akka.cluster.split-brain-resolver.active-strategy") should ===("keep-majority")
      pekkoConfig.getString("akka.version") should ===("2.6.21")
    }
    "replace only the leading segment in keys and preserve round-trip" in {
      val cfg = ConfigFactory.parseString("""
        pekko.my.pekkosetting = 1
        pekko.my.akkafoo = 2
        """)
      val toAkka = ConfigUtil.adaptPekkoToAkkaConfig(cfg)
      toAkka.hasPath("akka.my.pekkosetting") should ===(true)
      toAkka.hasPath("akka.my.akkasetting") should ===(false)
      toAkka.getInt("akka.my.pekkosetting") should ===(1)
      toAkka.getInt("akka.my.akkafoo") should ===(2)

      val roundTripped = ConfigUtil.adaptAkkaToPekkoConfig(toAkka.withoutPath("pekko"))
      roundTripped.hasPath("pekko.my.pekkosetting") should ===(true)
      roundTripped.hasPath("pekko.my.akkafoo") should ===(true)
      roundTripped.hasPath("pekko.my.pekkofoo") should ===(false)
      roundTripped.getInt("pekko.my.pekkosetting") should ===(1)
      roundTripped.getInt("pekko.my.akkafoo") should ===(2)
    }
    "replace only the leading package prefix in string values" in {
      val pekkoCfg = ConfigFactory.parseString("""
        pekko.custom.nested = "org.apache.pekko.my.org.apache.pekko.Provider"
        pekko.custom.other-pkg = "org.apache.pekkoutils.Provider"
        pekko.remote.protocol-name = "akka"
        """)
      val toAkka = ConfigUtil.adaptPekkoToAkkaConfig(pekkoCfg)
      toAkka.getString("akka.custom.nested") should ===("akka.my.org.apache.pekko.Provider")
      toAkka.getString("akka.custom.other-pkg") should ===("org.apache.pekkoutils.Provider")
      toAkka.getString("akka.remote.protocol-name") should ===("akka")

      val akkaCfg = ConfigFactory.parseString("""
        akka.custom.nested = "akka.my.akka.Provider"
        akka.custom.other-pkg = "akkalike.Provider"
        akka.remote.protocol-name = "akka"
        """)
      val toPekko = ConfigUtil.adaptAkkaToPekkoConfig(akkaCfg)
      toPekko.getString("pekko.custom.nested") should ===("org.apache.pekko.my.akka.Provider")
      toPekko.getString("pekko.custom.other-pkg") should ===("akkalike.Provider")
      toPekko.getString("pekko.remote.protocol-name") should ===("akka")
    }
  }
}
