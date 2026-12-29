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

package org.apache.pekko.persistence

import scala.concurrent.{ Future, Promise }
import scala.util.Try

import org.apache.pekko.persistence.journal.inmem.InmemJournal
import org.apache.pekko.persistence.snapshot.local.LocalSnapshotStore

import com.typesafe.config.Config

// These test plugins live in this package to extend the built-in persistence test stores.
private[pekko] object RememberEntitiesTestPlugins {
  final case class Written(writes: Seq[AtomicWrite], release: Promise[Unit])

  final class Journal(config: Config) extends InmemJournal(config) {
    override def asyncWriteMessages(messages: Seq[AtomicWrite]): Future[Seq[Try[Unit]]] = {
      val result = super.asyncWriteMessages(messages)
      val release = Promise[Unit]()
      context.system.eventStream.publish(Written(messages, release))
      release.future.flatMap(_ => result)(context.dispatcher)
    }
  }

  final class Snapshots(config: Config) extends LocalSnapshotStore(config) {
    override def receivePluginInternal: Receive = {
      val reportSaved: Receive = {
        case saved: SaveSnapshotSuccess =>
          super.receivePluginInternal(saved)
          context.system.eventStream.publish(saved)
      }
      reportSaved.orElse(super.receivePluginInternal)
    }

    override def loadAsync(
        persistenceId: String,
        criteria: SnapshotSelectionCriteria): Future[Option[SelectedSnapshot]] = {
      val events = context.system.eventStream
      super.loadAsync(persistenceId, criteria).map { loaded =>
        loaded.foreach(snapshot => events.publish(snapshot))
        loaded
      }(context.dispatcher)
    }
  }
}
