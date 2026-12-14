/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2019-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.cluster.sharding

import java.lang.StackWalker.StackFrame
import java.lang.reflect.Modifier
import java.util.stream.{ Stream => JStream }

import org.apache.pekko
import pekko.cluster.MultiNodeClusterSpec
import pekko.persistence.journal.leveldb.SharedLeveldbJournal
import pekko.remote.testkit.MultiNodeConfig

import com.typesafe.config.{ Config, ConfigFactory }

object MultiNodeClusterShardingConfig {

  private val stackWalker: java.util.function.Function[JStream[StackFrame], Array[Class[?]]] =
    (frames: JStream[StackFrame]) =>
      frames.map(_.getDeclaringClass).toArray[Class[?]]((size: Int) => new Array[Class[?]](size))

  private[sharding] def testNameFromCallStack(classToStartFrom: Class[?]): String = {

    def isAbstractClass(clazz: Class[?]): Boolean = {
      try {
        Modifier.isAbstract(clazz.getModifiers)
      } catch {
        case _: Throwable => false // yes catch everything, best effort check
      }
    }

    val startFrom = classToStartFrom.getName
    val classes = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
      .walk(stackWalker)
    val filteredStack = classes.iterator
      // drop until we find the first occurrence of classToStartFrom
      .dropWhile(!_.getName.startsWith(startFrom))
      // then continue to the next entry after classToStartFrom that makes sense
      .dropWhile {
        case c if c.getName == startFrom                => true
        case c if c.getName.startsWith(startFrom + "$") => true // lambdas inside startFrom etc
        case c if isAbstractClass(c)                    => true
        case _                                          => false
      }

    if (filteredStack.isEmpty)
      throw new IllegalArgumentException(s"Couldn't find [$startFrom] in call stack")

    // sanitize for actor system name
    scrubActorSystemName(filteredStack.next().getName)
  }

  /**
   * Sanitize the `name` to be used as valid actor system name by
   * replacing invalid characters. `name` may for example be a fully qualified
   * class name and then the short class name will be used.
   */
  def scrubActorSystemName(name: String): String = {
    name
      .replaceFirst("""^.*\.""", "") // drop package name
      .replaceAll("""\$\$?\w+""", "") // drop scala anonymous functions/classes
      .replaceAll("[^a-zA-Z_0-9]", "_")
  }

  /**
   * The journal plugin that the nodes share through the `PersistencePluginProxy`. It is the RocksDB journal
   * from the persistence test sources, which is not a supported Pekko feature.
   */
  val SharedJournalPluginId = "pekko.persistence.journal.rocksdb-test"

  /**
   * All nodes use the `PersistencePluginProxy`, which forwards to the journal that is started on one of the nodes.
   */
  def persistenceConfig(targetDir: String): Config =
    ConfigFactory.parseString(s"""
      pekko.persistence.journal.plugin = "pekko.persistence.journal.proxy"
      pekko.persistence.journal.proxy.target-journal-plugin = "$SharedJournalPluginId"
      $SharedJournalPluginId.dir = "$targetDir/journal"
      pekko.persistence.snapshot-store.plugin = "pekko.persistence.snapshot-store.local"
      pekko.persistence.snapshot-store.local.dir = "$targetDir/snapshots"
      """)

  /**
   * The deprecated shared LevelDB journal. It is still supported, so a few specs keep using it.
   */
  def sharedLeveldbPersistenceConfig(targetDir: String): Config =
    ConfigFactory
      .parseString(s"""
      pekko.persistence.journal.plugin = "pekko.persistence.journal.leveldb-shared"
      pekko.persistence.journal.leveldb-shared {
        timeout = 5s
        store {
          native = off
          dir = "$targetDir/journal"
        }
      }
      pekko.persistence.snapshot-store.plugin = "pekko.persistence.snapshot-store.local"
      pekko.persistence.snapshot-store.local.dir = "$targetDir/snapshots"
      """)
      .withFallback(SharedLeveldbJournal.configToEnableJavaSerializationForTest)

}

/**
 * A MultiNodeConfig for ClusterSharding. Implement the roles, etc. and create with the following:
 *
 * Note that this class is not used anywhere yet, but could be a good starting point
 * for new or refactored multi-node sharding specs
 *
 * @param mode the state store mode
 * @param rememberEntities defaults to off
 * @param additionalConfig additional config
 * @param loglevel defaults to INFO
 * @param sharedLeveldbJournal use the deprecated shared LevelDB journal instead of the RocksDB test journal
 */
abstract class MultiNodeClusterShardingConfig(
    val mode: String = ClusterShardingSettings.StateStoreModeDData,
    val rememberEntities: Boolean = false,
    val rememberEntitiesStore: String = ClusterShardingSettings.RememberEntitiesStoreDData,
    additionalConfig: String = "",
    loglevel: String = "INFO",
    val sharedLeveldbJournal: Boolean = false)
    extends MultiNodeConfig {

  import MultiNodeClusterShardingConfig._

  val targetDir =
    s"target/ClusterSharding${testNameFromCallStack(classOf[MultiNodeClusterShardingConfig]).replace("Config",
        "").replace("_", "")}"

  val persistenceConfig: Config =
    if (mode == ClusterShardingSettings.StateStoreModeDData &&
      rememberEntitiesStore != ClusterShardingSettings.RememberEntitiesStoreEventsourced)
      ConfigFactory.empty
    else if (sharedLeveldbJournal) MultiNodeClusterShardingConfig.sharedLeveldbPersistenceConfig(targetDir)
    else MultiNodeClusterShardingConfig.persistenceConfig(targetDir)

  val common: Config =
    ConfigFactory
      .parseString(s"""
        pekko.actor.provider = "cluster"
        pekko.cluster.downing-provider-class = org.apache.pekko.cluster.testkit.AutoDowning
        pekko.cluster.testkit.auto-down-unreachable-after = 0s
        pekko.cluster.sharding.state-store-mode = "$mode"
        pekko.cluster.sharding.remember-entities = $rememberEntities
        pekko.cluster.sharding.remember-entities-store = "$rememberEntitiesStore"
        pekko.cluster.sharding.distributed-data.durable.lmdb {
          dir = $targetDir/sharding-ddata
          map-size = 10 MiB
        }
        pekko.cluster.sharding.fail-on-invalid-entity-state-transition = on
        pekko.loglevel = $loglevel
        pekko.remote.log-remote-lifecycle-events = off
        # the journal requests and replies are sent between the nodes
        pekko.actor.serialization-bindings {
          "org.apache.pekko.persistence.JournalProtocol$$Message" = java-test
          "scala.collection.immutable.Vector" = java-test
        }
        """)
      .withFallback(MultiNodeClusterSpec.clusterConfig)

  commonConfig(ConfigFactory.parseString(additionalConfig).withFallback(persistenceConfig).withFallback(common))

}
