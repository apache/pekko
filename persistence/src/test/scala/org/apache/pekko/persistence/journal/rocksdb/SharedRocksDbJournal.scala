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

package org.apache.pekko.persistence.journal.rocksdb

import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.actor.{ Actor, ActorRef, ActorSystem, Status }
import pekko.annotation.InternalApi
import pekko.persistence.Persistence
import pekko.persistence.journal.{ AsyncWriteProxy, AsyncWriteTarget }
import pekko.serialization.SerializationExtension
import pekko.util.Helpers.ConfigOps
import pekko.util.Timeout

import com.typesafe.config.{ Config, ConfigFactory }

/**
 * INTERNAL API
 *
 * A RocksDB store that the [[SharedRocksDbJournal]] of several actor systems can share, for use in
 * Pekko's own multi-node tests only. It replaces the deprecated `SharedLeveldbStore` in those tests.
 *
 * This is not a supported Pekko feature. Start it on one node, and point the journal of every node
 * to it with [[SharedRocksDbJournal.setStore]].
 */
@InternalApi
private[pekko] final class SharedRocksDbStore(config: Config) extends Actor {
  import AsyncWriteTarget._

  def this() =
    this(ConfigFactory.empty)

  private val storage = new RocksDbStorage(
    if (config.hasPath("dir")) config
    else context.system.settings.config.getConfig(s"${SharedRocksDbJournal.PluginId}.store"),
    SerializationExtension(context.system))

  override def preStart(): Unit = storage.open()

  override def postStop(): Unit = storage.close()

  // The event adapters are applied by the journal of each node, the store keeps the events as they come.
  def receive: Receive = {
    case WriteMessages(messages) =>
      sender() !
      (Try(storage.writeMessages(messages.toVector)) match {
        case Success(results) => results
        case Failure(e)       => Status.Failure(e)
      })

    case DeleteMessagesTo(persistenceId, toSequenceNr) =>
      sender() !
      (Try(storage.deleteMessagesTo(persistenceId, toSequenceNr)) match {
        case Success(_) => ()
        case Failure(e) => Status.Failure(e)
      })

    case ReplayMessages(persistenceId, fromSequenceNr, toSequenceNr, max) =>
      val replyTo = sender()
      val result = Try {
        val highestSequenceNr = storage.readHighestSequenceNr(persistenceId)
        if (highestSequenceNr > 0L && max > 0L)
          storage.replayMessages(persistenceId, fromSequenceNr, math.min(toSequenceNr, highestSequenceNr), max)(
            replyTo ! _)
        highestSequenceNr
      }
      replyTo !
      (result match {
        case Success(highestSequenceNr) => ReplaySuccess(highestSequenceNr)
        case Failure(e)                 => ReplayFailure(e)
      })
  }
}

/**
 * INTERNAL API
 *
 * Journal backed by a [[SharedRocksDbStore]] on another node, for use in Pekko's own multi-node
 * tests only. It replaces the deprecated `SharedLeveldbJournal` in those tests, and like it, every
 * journal operation fails when the store does not reply within `timeout`.
 */
@InternalApi
private[persistence] final class SharedRocksDbJournal extends AsyncWriteProxy {
  override val timeout: Timeout =
    context.system.settings.config.getMillisDuration(s"${SharedRocksDbJournal.PluginId}.timeout")
}

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] object SharedRocksDbJournal {

  val PluginId = "pekko.persistence.journal.rocksdb-test-shared"

  /**
   * Sets the shared RocksDB `store` for the default journal of the given actor `system`.
   */
  def setStore(store: ActorRef, system: ActorSystem): Unit =
    Persistence(system).journalFor(null) ! AsyncWriteProxy.SetStore(store)

  /**
   * Binds the messages that are sent between the journals and the store to the `java-test`
   * serializer of `pekko-testkit`.
   */
  def configToEnableJavaSerializationForTest: Config =
    ConfigFactory.parseString(s"""
    pekko.actor.serialization-bindings {
      "org.apache.pekko.persistence.journal.AsyncWriteTarget$$WriteMessages" = java-test
      "org.apache.pekko.persistence.journal.AsyncWriteTarget$$DeleteMessagesTo" = java-test
      "org.apache.pekko.persistence.journal.AsyncWriteTarget$$ReplayMessages" = java-test
      "org.apache.pekko.persistence.journal.AsyncWriteTarget$$ReplaySuccess" = java-test
      "org.apache.pekko.persistence.journal.AsyncWriteTarget$$ReplayFailure" = java-test
      "org.apache.pekko.persistence.JournalProtocol$$Message" = java-test
      "org.apache.pekko.persistence.SnapshotProtocol$$Message" = java-test
      "scala.collection.immutable.Vector" = java-test
    }
    """)
}
