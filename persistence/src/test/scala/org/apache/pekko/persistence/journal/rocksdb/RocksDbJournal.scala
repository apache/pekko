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

import scala.collection.immutable
import scala.concurrent.Future
import scala.util.Try

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.persistence.{ AtomicWrite, PersistentRepr }
import pekko.persistence.journal.AsyncWriteJournal
import pekko.serialization.SerializationExtension

import com.typesafe.config.Config

/**
 * INTERNAL API
 *
 * Journal backed by a local RocksDB store, for use in Pekko's own tests and benchmarks only.
 *
 * This is not a supported Pekko feature. It lives in test sources, is not part of any published
 * artifact and may change or be removed at any time. It exists so that Pekko's tests have a durable
 * journal that does not depend on the deprecated LevelDB journal.
 *
 * See [[RocksDbStorage]] for how the events are stored.
 */
@InternalApi
private[pekko] final class RocksDbJournal(config: Config) extends AsyncWriteJournal {

  // Replays are not run by the actor itself, the storage keeps postStop from closing the store under them.
  private val storage = new RocksDbStorage(config, SerializationExtension(context.system))

  override def preStart(): Unit = {
    storage.open()
    super.preStart()
  }

  override def postStop(): Unit = {
    storage.close()
    super.postStop()
  }

  override def asyncWriteMessages(messages: immutable.Seq[AtomicWrite]): Future[immutable.Seq[Try[Unit]]] =
    Future.fromTry(Try(storage.writeMessages(messages)))

  override def asyncDeleteMessagesTo(persistenceId: String, toSequenceNr: Long): Future[Unit] =
    Future.fromTry(Try(storage.deleteMessagesTo(persistenceId, toSequenceNr)))

  override def asyncReadHighestSequenceNr(persistenceId: String, fromSequenceNr: Long): Future[Long] =
    Future.fromTry(Try(storage.readHighestSequenceNr(persistenceId)))

  override def asyncReplayMessages(persistenceId: String, fromSequenceNr: Long, toSequenceNr: Long, max: Long)(
      recoveryCallback: PersistentRepr => Unit): Future[Unit] =
    Future.fromTry(Try(storage.replayMessages(persistenceId, fromSequenceNr, toSequenceNr, max)(recoveryCallback)))
}
