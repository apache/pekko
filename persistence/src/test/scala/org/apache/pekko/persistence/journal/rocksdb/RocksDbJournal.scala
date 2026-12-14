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

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.util.concurrent.locks.ReentrantReadWriteLock

import scala.collection.immutable
import scala.concurrent.Future
import scala.util.{ Failure, Success, Try }

import org.rocksdb.{ Options, RocksDB, WriteBatch, WriteOptions }

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.persistence.journal.{ AsyncWriteJournal, Tagged }
import pekko.persistence.{ AtomicWrite, PersistentRepr }
import pekko.serialization.SerializationExtension

import com.typesafe.config.Config

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] object RocksDbJournal {
  private val EventKeyType: Byte = 1
  private val HighestSequenceNrKeyType: Byte = 2

  /**
   * The persistence id is length prefixed so that the events of one persistence id are never
   * interleaved with those of another id that it is a prefix of.
   */
  private def eventKeyPrefix(persistenceId: String): Array[Byte] = {
    val id = persistenceId.getBytes(UTF_8)
    ByteBuffer.allocate(1 + 4 + id.length).put(EventKeyType).putInt(id.length).put(id).array
  }

  /**
   * Sequence numbers are not negative, so the big-endian encoding sorts them in numeric order.
   */
  private def eventKey(prefix: Array[Byte], sequenceNr: Long): Array[Byte] =
    ByteBuffer.allocate(prefix.length + 8).put(prefix).putLong(sequenceNr).array

  private def isEventKey(prefix: Array[Byte], key: Array[Byte]): Boolean =
    key.length == prefix.length + 8 && java.util.Arrays.equals(key, 0, prefix.length, prefix, 0, prefix.length)

  private def sequenceNrOf(prefix: Array[Byte], key: Array[Byte]): Long =
    ByteBuffer.wrap(key, prefix.length, 8).getLong

  private def highestSequenceNrKey(persistenceId: String): Array[Byte] = {
    val id = persistenceId.getBytes(UTF_8)
    ByteBuffer.allocate(1 + id.length).put(HighestSequenceNrKeyType).put(id).array
  }
}

/**
 * INTERNAL API
 *
 * Journal backed by a local RocksDB store, for use in Pekko's own tests and benchmarks only.
 *
 * This is not a supported Pekko feature. It lives in test sources, is not part of any published
 * artifact and may change or be removed at any time. It exists so that Pekko's tests have a durable
 * journal that does not depend on the deprecated LevelDB journal.
 *
 * Events are stored under their persistence id and sequence number. The highest sequence number of
 * a persistence id is stored separately so that it survives the deletion of events. Tags are dropped,
 * there is no read journal for this plugin.
 */
@InternalApi
private[pekko] final class RocksDbJournal(config: Config) extends AsyncWriteJournal {
  import RocksDbJournal._

  private val serialization = SerializationExtension(context.system)
  private val dir = new File(config.getString("dir"))
  private val fsync = config.getBoolean("fsync")

  // Replays are not run by the actor itself, the lock stops postStop from closing the store under them.
  private val lock = new ReentrantReadWriteLock
  private var options: Options = _
  private var writeOptions: WriteOptions = _
  private var db: RocksDB = _

  override def preStart(): Unit = {
    RocksDB.loadLibrary()
    Files.createDirectories(dir.toPath)
    options = new Options().setCreateIfMissing(true)
    writeOptions = new WriteOptions().setSync(fsync)
    db = RocksDB.open(options, dir.getAbsolutePath)
    super.preStart()
  }

  override def postStop(): Unit = {
    val writeLock = lock.writeLock()
    writeLock.lock()
    try {
      if (db ne null) db.close()
      db = null
      if (writeOptions ne null) writeOptions.close()
      if (options ne null) options.close()
    } finally writeLock.unlock()
    super.postStop()
  }

  private def withDb[T](body: RocksDB => T): T = {
    val readLock = lock.readLock()
    readLock.lock()
    try {
      if (db eq null) throw new IllegalStateException(s"RocksDB journal [$dir] is not open")
      body(db)
    } finally readLock.unlock()
  }

  override def asyncWriteMessages(messages: immutable.Seq[AtomicWrite]): Future[immutable.Seq[Try[Unit]]] =
    Future.fromTry(Try {
      withDb { db =>
        val batch = new WriteBatch()
        // The highest sequence number must never decrease, also when an older write arrives late.
        var highestSequenceNrs = Map.empty[String, Long]
        try {
          val results = messages.map { atomicWrite =>
            // Serialize all the events first, so that an AtomicWrite is rejected as a whole.
            Try(atomicWrite.payload.map(toBytes)) match {
              case Success(events) =>
                val prefix = eventKeyPrefix(atomicWrite.persistenceId)
                events.foreach { case (sequenceNr, bytes) => batch.put(eventKey(prefix, sequenceNr), bytes) }
                val persistenceId = atomicWrite.persistenceId
                val highestSequenceNr =
                  highestSequenceNrs.getOrElse(persistenceId, readHighestSequenceNr(db, persistenceId))
                if (atomicWrite.highestSequenceNr > highestSequenceNr) {
                  highestSequenceNrs = highestSequenceNrs.updated(persistenceId, atomicWrite.highestSequenceNr)
                  batch.put(highestSequenceNrKey(persistenceId), longToBytes(atomicWrite.highestSequenceNr))
                }
                Success(())
              case Failure(e) => Failure(e)
            }
          }
          db.write(writeOptions, batch)
          results
        } finally batch.close()
      }
    })

  override def asyncDeleteMessagesTo(persistenceId: String, toSequenceNr: Long): Future[Unit] =
    Future.fromTry(Try {
      withDb { db =>
        val to = math.min(toSequenceNr, readHighestSequenceNr(db, persistenceId))
        if (to > 0) {
          val prefix = eventKeyPrefix(persistenceId)
          // the end of the range is exclusive
          db.deleteRange(writeOptions, eventKey(prefix, 0L), eventKey(prefix, to + 1))
        }
      }
    })

  override def asyncReadHighestSequenceNr(persistenceId: String, fromSequenceNr: Long): Future[Long] =
    Future.fromTry(Try(withDb(readHighestSequenceNr(_, persistenceId))))

  override def asyncReplayMessages(persistenceId: String, fromSequenceNr: Long, toSequenceNr: Long, max: Long)(
      recoveryCallback: PersistentRepr => Unit): Future[Unit] =
    Future.fromTry(Try {
      if (max > 0)
        withDb { db =>
          val prefix = eventKeyPrefix(persistenceId)
          val iterator = db.newIterator()
          try {
            iterator.seek(eventKey(prefix, math.max(fromSequenceNr, 1L)))
            var replayed = 0L
            var inRange = true
            while (inRange && replayed < max && iterator.isValid) {
              val key = iterator.key()
              if (isEventKey(prefix, key) && sequenceNrOf(prefix, key) <= toSequenceNr) {
                recoveryCallback(serialization.deserialize(iterator.value(), classOf[PersistentRepr]).get)
                replayed += 1
                iterator.next()
              } else inRange = false
            }
            // the iterator does not throw on a read error, it only becomes invalid
            iterator.status()
          } finally iterator.close()
        }
    })

  private def readHighestSequenceNr(db: RocksDB, persistenceId: String): Long =
    db.get(highestSequenceNrKey(persistenceId)) match {
      case null  => 0L
      case bytes => ByteBuffer.wrap(bytes).getLong
    }

  private def toBytes(persistent: PersistentRepr): (Long, Array[Byte]) = {
    val untagged = persistent.payload match {
      case Tagged(payload, _) => persistent.withPayload(payload)
      case _                  => persistent
    }
    persistent.sequenceNr -> serialization.serialize(untagged.withTimestamp(System.currentTimeMillis())).get
  }

  private def longToBytes(value: Long): Array[Byte] = ByteBuffer.allocate(8).putLong(value).array
}
