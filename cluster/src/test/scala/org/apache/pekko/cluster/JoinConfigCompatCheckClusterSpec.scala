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

package org.apache.pekko.cluster

import org.apache.pekko
import pekko.actor.ExtendedActorSystem
import pekko.testkit.PekkoSpec

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory

class JoinConfigCompatCheckClusterSpec extends PekkoSpec {

  private val extSystem = system.asInstanceOf[ExtendedActorSystem]
  private val clusterSettings = new ClusterSettings(system.settings.config, system.name)
  private val joinConfigCompatChecker: JoinConfigCompatChecker =
    JoinConfigCompatChecker.load(extSystem, clusterSettings)

  // Corresponding to the check of InitJoin
  def checkInitJoin(oldConfig: Config, newConfig: Config): ConfigValidation = {
    // joiningNodeConfig only contains the keys that are required according to JoinConfigCompatChecker on this node
    val joiningNodeConfig = {
      val requiredNonSensitiveKeys =
        JoinConfigCompatChecker.removeSensitiveKeys(joinConfigCompatChecker.requiredKeys, clusterSettings)
      JoinConfigCompatChecker.filterWithKeys(requiredNonSensitiveKeys, newConfig)
    }

    val configWithoutSensitiveKeys = {
      val allowedConfigPaths =
        JoinConfigCompatChecker.removeSensitiveKeys(oldConfig, clusterSettings)
      // build a stripped down config instead where sensitive config paths are removed
      // we don't want any check to happen on those keys
      JoinConfigCompatChecker.filterWithKeys(allowedConfigPaths, oldConfig)
    }

    joinConfigCompatChecker.check(joiningNodeConfig, configWithoutSensitiveKeys)
  }

  // Corresponding to the check of InitJoinAck in SeedNodeProcess
  def checkInitJoinAck(oldConfig: Config, newConfig: Config): ConfigValidation = {
    // validates config coming from cluster against this node config
    val configCheckReply = {
      val nonSensitiveKeys = JoinConfigCompatChecker.removeSensitiveKeys(newConfig, clusterSettings)
      // Send back to joining node a subset of current configuration
      // containing the keys initially sent by the joining node minus
      // any sensitive keys as defined by this node configuration
      JoinConfigCompatChecker.filterWithKeys(nonSensitiveKeys, oldConfig)
    }
    joinConfigCompatChecker.check(configCheckReply, newConfig)
  }

  "JoinConfigCompatCheckCluster" must {
    "be valid when no downing-provider" in {
      val oldConfig = ConfigFactory.parseString("""
        pekko.cluster.downing-provider-class = ""
        """).withFallback(system.settings.config)
      val newConfig = ConfigFactory.parseString("""
        pekko.cluster.downing-provider-class = ""
        """).withFallback(system.settings.config)
      checkInitJoin(oldConfig, newConfig) should ===(Valid)
    }

    "be valid when same downing-provider" in {
      val oldConfig =
        ConfigFactory.parseString("""
        pekko.cluster.downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
        """).withFallback(system.settings.config)
      val newConfig =
        ConfigFactory.parseString("""
        pekko.cluster.downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
        """).withFallback(system.settings.config)
      checkInitJoin(oldConfig, newConfig) should ===(Valid)
    }

    "be invalid when different downing-provider" in {
      val oldConfig =
        ConfigFactory.parseString("""
        pekko.cluster.downing-provider-class = "org.apache.pekko.cluster.testkit.AutoDowning"
        """).withFallback(system.settings.config)
      val newConfig =
        ConfigFactory.parseString("""
        pekko.cluster.downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
        """).withFallback(system.settings.config)
      checkInitJoin(oldConfig, newConfig).getClass should ===(classOf[Invalid])
    }

    "be invalid when different sbr strategy" in {
      val oldConfig =
        ConfigFactory.parseString("""
        pekko.cluster.downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
        pekko.cluster.split-brain-resolver.active-strategy = keep-majority
        """).withFallback(system.settings.config)
      val newConfig =
        ConfigFactory.parseString("""
        pekko.cluster.downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
        pekko.cluster.split-brain-resolver.active-strategy = keep-oldest
        """).withFallback(system.settings.config)
      checkInitJoin(oldConfig, newConfig).getClass should ===(classOf[Invalid])
      checkInitJoinAck(oldConfig, newConfig).getClass should ===(classOf[Invalid])
    }

    "be valid when equivalent downing-provider (akka/pekko mixed cluster)" in {
      val oldConfig =
        ConfigFactory.parseString("""
        pekko.cluster.downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
        """).withFallback(system.settings.config)
      val newConfig =
        ConfigFactory.parseString("""
        akka.cluster.downing-provider-class = "akka.cluster.sbr.SplitBrainResolverProvider"
        akka.version = "2.6.21"
        """)
      checkInitJoin(oldConfig, ConfigUtil.adaptAkkaToPekkoConfig(newConfig)) should ===(Valid)
    }

    "be invalid when not equivalent downing-provider (akka/pekko mixed cluster)" in {
      val oldConfig =
        ConfigFactory.parseString("""
        pekko.cluster.downing-provider-class = "org.apache.pekko.cluster.testkit.AutoDowning"
        """).withFallback(system.settings.config)
      val newConfig =
        ConfigFactory.parseString("""
        akka.cluster.downing-provider-class = "akka.cluster.sbr.SplitBrainResolverProvider"
        akka.version = "2.6.21"
        """)
      checkInitJoin(oldConfig, ConfigUtil.adaptAkkaToPekkoConfig(newConfig)).getClass should ===(classOf[Invalid])
    }

    "be invalid without throwing when toCheck is empty" in {
      val actualConfig =
        ConfigFactory.parseString("""
        pekko.cluster.downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
        """).withFallback(system.settings.config)
      joinConfigCompatChecker.check(ConfigFactory.empty(), actualConfig) shouldBe a[Invalid]
    }

    "be invalid without throwing when downing-provider-class is missing from toCheck" in {
      val actualConfig =
        ConfigFactory.parseString("""
        pekko.cluster.downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
        """).withFallback(system.settings.config)
      val toCheck = ConfigFactory.parseString("""pekko.version = "1.1.0" """)
      joinConfigCompatChecker.check(toCheck, actualConfig) shouldBe a[Invalid]
    }

    "be invalid without throwing when downing-provider-class has wrong type or is null" in {
      val actualConfig =
        ConfigFactory.parseString("""
        pekko.cluster.downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
        """).withFallback(system.settings.config)
      val listVal = ConfigFactory.parseString("""pekko.cluster.downing-provider-class = [1, 2]""")
      val objVal = ConfigFactory.parseString("""pekko.cluster.downing-provider-class = { nested = "x" }""")
      val nullVal = ConfigFactory.parseString("""pekko.cluster.downing-provider-class = null""")
      val scalarPrefixVal = ConfigFactory.parseString("""pekko = 123""")
      val scalarClusterPrefixVal = ConfigFactory.parseString("""pekko.cluster = 123""")
      val sbrWrongTypeVal = ConfigFactory.parseString("""
        pekko.cluster.downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
        pekko.cluster.split-brain-resolver.active-strategy = [1, 2]
      """)

      joinConfigCompatChecker.check(listVal, actualConfig) shouldBe a[Invalid]
      joinConfigCompatChecker.check(objVal, actualConfig) shouldBe a[Invalid]
      joinConfigCompatChecker.check(nullVal, actualConfig) shouldBe a[Invalid]
      joinConfigCompatChecker.check(scalarPrefixVal, actualConfig) shouldBe a[Invalid]
      joinConfigCompatChecker.check(scalarClusterPrefixVal, actualConfig) shouldBe a[Invalid]
      joinConfigCompatChecker.check(sbrWrongTypeVal, actualConfig) shouldBe a[Invalid]
    }

    "be invalid without throwing when downing-provider-class is missing from actualConfig" in {
      val toCheck =
        ConfigFactory.parseString("""
        pekko.cluster.downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
        """)
      joinConfigCompatChecker.check(toCheck, ConfigFactory.empty()) shouldBe a[Invalid]
    }

    "not leak sensitive nested subtrees on scalar parent-prefix probes or crash on malformed keys" in {
      val seedConfig =
        ConfigFactory.parseString("""
        myapp.db.password = "top-secret"
        myapp.other.host = "db.internal"
        pekko.cluster.configuration-compatibility-check.sensitive-config-paths.myapp = ["myapp.db.password"]
        """).withFallback(system.settings.config)
      val seedSettings = new ClusterSettings(seedConfig, system.name)

      // Scalar probe at parent path `myapp.db` must not extract the `myapp.db` ConfigObject containing `password`
      val probeJoiningConfig = ConfigFactory.parseString("""
        myapp.db = "probe"
        myapp.other.host = "db.internal"
      """)
      val nonSensitiveKeys = JoinConfigCompatChecker.removeSensitiveKeys(probeJoiningConfig, seedSettings)
      nonSensitiveKeys should contain("myapp.db")
      val filteredReply = JoinConfigCompatChecker.filterWithKeys(nonSensitiveKeys, seedConfig)
      filteredReply.hasPath("myapp.db.password") should ===(false)
      filteredReply.hasPath("myapp.db") should ===(false)
      filteredReply.getString("myapp.other.host") should ===("db.internal")

      // Malformed path expressions in requiredKeys must be ignored without throwing ConfigException.BadPath
      val malformedFiltered =
        JoinConfigCompatChecker.filterWithKeys(
          scala.collection.immutable.Seq("$bad..path", "\"unclosed", "myapp.other.host"),
          seedConfig)
      malformedFiltered.getString("myapp.other.host") should ===("db.internal")
    }

    "preserve object-valued requiredKeys while stripping nested sensitive keys on the sending side" in {
      val localConfig =
        ConfigFactory.parseString("""
        myapp.weights.a = 1
        myapp.weights.b = 2
        myapp.weights.secret = "top-secret"
        pekko.cluster.configuration-compatibility-check.sensitive-config-paths.myapp = ["myapp.weights.secret"]
        """).withFallback(system.settings.config)
      val localSettings = new ClusterSettings(localConfig, system.name)

      val filtered =
        JoinConfigCompatChecker.filterRequiredKeys(
          scala.collection.immutable.Seq("myapp.weights"),
          localConfig,
          localSettings)
      filtered.getInt("myapp.weights.a") should ===(1)
      filtered.getInt("myapp.weights.b") should ===(2)
      filtered.hasPath("myapp.weights.secret") should ===(false)
    }

  }
}
