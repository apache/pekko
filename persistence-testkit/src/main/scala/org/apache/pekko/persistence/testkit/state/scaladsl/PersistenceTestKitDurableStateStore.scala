/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2021-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.testkit.state.scaladsl

import java.util.concurrent.atomic.AtomicLong

import scala.concurrent.Future

import org.apache.pekko
import pekko.actor.ExtendedActorSystem
import pekko.persistence.Persistence
import pekko.persistence.query.scaladsl.{ DurableStateStorePagedPersistenceIdsQuery, DurableStateStoreQuery }
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.query.typed.scaladsl.CurrentEventsBySliceQuery
import pekko.persistence.query.typed.scaladsl.DurableStateStoreBySliceQuery
import pekko.persistence.query.typed.scaladsl.EventsBySliceQuery
import pekko.persistence.query.{
  DeletedDurableState,
  DurableStateChange,
  NoOffset,
  Offset,
  Sequence,
  UpdatedDurableState
}
import pekko.persistence.state.scaladsl.{ DurableStateUpdateWithChangeEventStore, GetObjectResult }
import pekko.persistence.typed.PersistenceId
import pekko.stream.OverflowStrategy
import pekko.stream.scaladsl.BroadcastHub
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.Source
import pekko.stream.typed.scaladsl.ActorSource
import pekko.{ Done, NotUsed }

object PersistenceTestKitDurableStateStore {
  val Identifier = "pekko.persistence.testkit.state"
}

/**
 * In-memory durable state store for tests. Each materialization of `currentChanges` or
 * `currentChangesBySlices` reads the latest matching change per persistence id and completes,
 * even if no changes match. Use `changes` or `changesBySlices` to follow later writes.
 *
 * Change events stored with the `changeEvent` overloads of `upsertObject` and `deleteObject`
 * can be read with `currentEventsBySlices` and `eventsBySlices`.
 */
class PersistenceTestKitDurableStateStore[A](val system: ExtendedActorSystem)
    extends DurableStateUpdateWithChangeEventStore[A]
    with DurableStateStoreQuery[A]
    with DurableStateStoreBySliceQuery[A]
    with DurableStateStorePagedPersistenceIdsQuery[A]
    with CurrentEventsBySliceQuery
    with EventsBySliceQuery {

  private implicit val sys: ExtendedActorSystem = system
  private val persistence = Persistence(system)
  private var store = Map.empty[String, Record[A]]

  @volatile private var clearedGlobalOffset: Long = 0L
  @volatile private var clearedOffsetByPid: Map[String, Long] = Map.empty

  private[pekko] def clearAll(): Unit = this.synchronized {
    store = Map.empty
    changeEvents = Vector.empty
    clearedGlobalOffset = lastGlobalOffset.get()
    clearedOffsetByPid = Map.empty
  }

  private[pekko] def clearByPersistenceId(persistenceId: String): Unit = this.synchronized {
    store = store - persistenceId
    changeEvents = changeEvents.filterNot(_.persistenceId == persistenceId)
    clearedOffsetByPid = clearedOffsetByPid.updated(persistenceId, lastGlobalOffset.get())
  }

  private val (publisher, changesSource) =
    ActorSource
      .actorRef[Record[A]](PartialFunction.empty, PartialFunction.empty, 256, OverflowStrategy.dropHead)
      .toMat(BroadcastHub.sink)(Keep.both)
      .run()

  private var changeEvents = Vector.empty[EventEnvelope[Any]]
  private val (changeEventPublisher, changeEventSource) =
    ActorSource
      .actorRef[EventEnvelope[Any]](PartialFunction.empty, PartialFunction.empty, 256, OverflowStrategy.dropHead)
      .toMat(BroadcastHub.sink)(Keep.both)
      .run()

  private val EarliestOffset = 0L
  private val lastGlobalOffset = new AtomicLong(EarliestOffset)

  override def getObject(persistenceId: String): Future[GetObjectResult[A]] = this.synchronized {
    Future.successful(store.get(persistenceId) match {
      case Some(Record(_, _, revision, Some(value), _, _)) => GetObjectResult(Some(value), revision)
      case Some(Record(_, _, revision, None, _, _))        => GetObjectResult(None, revision)
      case None                                            => GetObjectResult(None, 0)
    })
  }

  override def upsertObject(persistenceId: String, revision: Long, value: A, tag: String): Future[Done] =
    internalUpsertObject(persistenceId, revision, value, tag, changeEvent = None)

  override def upsertObject(
      persistenceId: String,
      revision: Long,
      value: A,
      tag: String,
      changeEvent: Any): Future[Done] =
    internalUpsertObject(persistenceId, revision, value, tag, changeEvent = Some(changeEvent))

  private def internalUpsertObject(
      persistenceId: String,
      revision: Long,
      value: A,
      tag: String,
      changeEvent: Option[Any]): Future[Done] =
    this.synchronized {
      val globalOffset = lastGlobalOffset.incrementAndGet()
      val record = Record(globalOffset, persistenceId, revision, Some(value), tag)
      store = store + (persistenceId -> record)
      publisher ! record

      storeChangeEvent(persistenceId, revision, changeEvent, globalOffset)

      Future.successful(Done)
    }

  private def storeChangeEvent(
      persistenceId: String,
      revision: Long,
      changeEvent: Option[Any],
      globalOffset: Long): Unit = {
    changeEvent.foreach { evt =>
      val env = EventEnvelope[Any](
        offset = Offset.sequence(globalOffset),
        persistenceId,
        sequenceNr = revision,
        event = evt,
        timestamp = System.currentTimeMillis(),
        entityType = PersistenceId.extractEntityType(persistenceId),
        persistence.sliceForPersistenceId(persistenceId))
      changeEvents = changeEvents :+ env
      changeEventPublisher ! env
    }
  }

  override def deleteObject(persistenceId: String): Future[Done] = Future.successful(Done)

  override def deleteObject(persistenceId: String, revision: Long): Future[Done] =
    internalDeleteObject(persistenceId, revision, changeEvent = None)

  override def deleteObject(persistenceId: String, revision: Long, changeEvent: Any): Future[Done] =
    internalDeleteObject(persistenceId, revision, changeEvent = Some(changeEvent))

  private def internalDeleteObject(persistenceId: String, revision: Long, changeEvent: Option[Any]): Future[Done] =
    this.synchronized {
      store.get(persistenceId) match {
        case Some(record) =>
          val globalOffset = lastGlobalOffset.incrementAndGet()
          val updatedRecord = Record[A](globalOffset, persistenceId, revision, None, record.tag)
          store = store + (persistenceId -> updatedRecord)
          publisher ! updatedRecord
          storeChangeEvent(persistenceId, revision, changeEvent, globalOffset)
        case None if changeEvent.isDefined =>
          val globalOffset = lastGlobalOffset.incrementAndGet()
          val deletedRecord = Record[A](globalOffset, persistenceId, revision, None, "")
          store = store + (persistenceId -> deletedRecord)
          publisher ! deletedRecord
          storeChangeEvent(persistenceId, revision, changeEvent, globalOffset)
        case None => // ignore
      }

      Future.successful(Done)
    }

  private def storeContains(persistenceId: String): Boolean = this.synchronized {
    store.contains(persistenceId)
  }

  override def changes(tag: String, offset: Offset): Source[DurableStateChange[A], pekko.NotUsed] = this.synchronized {
    val fromOffset = offset match {
      case NoOffset             => EarliestOffset
      case Sequence(fromOffset) => fromOffset
      case offset               =>
        throw new UnsupportedOperationException(s"$offset not supported in PersistenceTestKitDurableStateStore.")
    }
    def byTagFromOffset(rec: Record[A]) = rec.tag == tag && rec.globalOffset > fromOffset
    def byTagFromOffsetNotDeleted(rec: Record[A]) = byTagFromOffset(rec) && storeContains(rec.persistenceId)

    Source(store.values.toVector.filter(byTagFromOffset).sortBy(_.globalOffset))
      .concat(changesSource)
      .filter(byTagFromOffsetNotDeleted)
      .statefulMap(() => EarliestOffset)((globalOffsetSeen, record) => {
          if (record.globalOffset > globalOffsetSeen) {
            (record.globalOffset, Some(record))
          } else {
            (globalOffsetSeen, None)
          }
        }, _ => None)
      .collect { case Some(record) => record }
      .map(_.toDurableStateChange)
  }

  // A live query may never see the store's highest offset: that record can be outside the filter.
  // Capture the immutable map at materialization, not when the source is built or first pulled.
  private def currentSnapshot(offset: Offset)(matches: Record[A] => Boolean): Source[DurableStateChange[A], NotUsed] = {
    val fromOffset = offset match {
      case NoOffset             => EarliestOffset
      case Sequence(fromOffset) => fromOffset
      case offset               =>
        throw new UnsupportedOperationException(s"$offset not supported in PersistenceTestKitDurableStateStore.")
    }
    Source.single(()).statefulMapConcat { () =>
      val snapshot = this.synchronized(store)
      val records = snapshot.valuesIterator
        .filter(record => record.globalOffset > fromOffset && matches(record))
        .toVector
        .sortBy(_.globalOffset)
      _ => records.iterator.map(_.toDurableStateChange)
    }
  }

  override def currentChanges(tag: String, offset: Offset): Source[DurableStateChange[A], pekko.NotUsed] =
    currentSnapshot(offset)(_.tag == tag)

  override def currentChangesBySlices(
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset): Source[DurableStateChange[A], NotUsed] =
    currentSnapshot(offset) { record =>
      val slice = persistence.sliceForPersistenceId(record.persistenceId)
      PersistenceId.extractEntityType(record.persistenceId) == entityType && slice >= minSlice && slice <= maxSlice
    }

  override def changesBySlices(
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset): Source[DurableStateChange[A], NotUsed] =
    this.synchronized {
      val fromOffset = offset match {
        case NoOffset             => EarliestOffset
        case Sequence(fromOffset) => fromOffset
        case offset               =>
          throw new UnsupportedOperationException(s"$offset not supported in PersistenceTestKitDurableStateStore.")
      }
      def bySliceFromOffset(rec: Record[A]) = {
        val slice = persistence.sliceForPersistenceId(rec.persistenceId)
        PersistenceId.extractEntityType(
          rec.persistenceId) == entityType && slice >= minSlice && slice <= maxSlice && rec.globalOffset > fromOffset
      }
      def bySliceFromOffsetNotDeleted(rec: Record[A]) =
        bySliceFromOffset(rec) && storeContains(rec.persistenceId)

      Source(store.values.toVector.filter(bySliceFromOffset).sortBy(_.globalOffset))
        .concat(changesSource)
        .filter(bySliceFromOffsetNotDeleted)
        .statefulMap(() => EarliestOffset)((globalOffsetSeen, record) => {
            if (record.globalOffset > globalOffsetSeen) {
              (record.globalOffset, Some(record))
            } else {
              (globalOffsetSeen, None)
            }
          }, _ => None)
        .collect { case Some(record) => record }
        .map(_.toDurableStateChange)
    }

  override def sliceForPersistenceId(persistenceId: String): Int =
    persistence.sliceForPersistenceId(persistenceId)

  override def sliceRanges(numberOfRanges: Int): Seq[Range] =
    persistence.sliceRanges(numberOfRanges)

  override def currentPersistenceIds(afterId: Option[String], limit: Long): Source[String, NotUsed] =
    this.synchronized {
      if (limit < 1) {
        throw new IllegalArgumentException("Limit must be greater than 0")
      }
      val allKeys = store.keys.toVector.sorted
      val keys = afterId match {
        case Some(id) => allKeys.dropWhile(_ <= id)
        case None     => allKeys
      }

      // Enforce limit in Pekko Streams so that we can pass long values to take as is.
      Source(keys).take(limit)
    }

  private def changeEventOffset(env: EventEnvelope[?]): Long =
    env.offset.asInstanceOf[Sequence].value

  private def changeEventFilter(
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset): EventEnvelope[?] => Boolean = {
    val fromOffset = offset match {
      case NoOffset             => EarliestOffset
      case Sequence(fromOffset) => fromOffset
      case offset               =>
        throw new UnsupportedOperationException(s"$offset not supported in PersistenceTestKitDurableStateStore.")
    }
    env => {
      val envOffset = changeEventOffset(env)
      env.entityType == entityType && env.slice >= minSlice && env.slice <= maxSlice &&
      envOffset > fromOffset &&
      envOffset > clearedGlobalOffset &&
      envOffset > clearedOffsetByPid.getOrElse(env.persistenceId, EarliestOffset)
    }
  }

  /**
   * For change events. Reads the change events stored when the source is materialized and completes,
   * even if no change events match.
   */
  override def currentEventsBySlices[Event](
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset): Source[EventEnvelope[Event], NotUsed] = {
    val matches = changeEventFilter(entityType, minSlice, maxSlice, offset)
    Source.single(()).statefulMapConcat { () =>
      val snapshot = this.synchronized(changeEvents)
      _ => snapshot.iterator.filter(matches).map(_.asInstanceOf[EventEnvelope[Event]])
    }
  }

  /**
   * For change events.
   */
  override def eventsBySlices[Event](
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset): Source[EventEnvelope[Event], NotUsed] =
    this.synchronized {
      val matches = changeEventFilter(entityType, minSlice, maxSlice, offset)

      Source(changeEvents.filter(matches))
        .concat(changeEventSource.filter(matches))
        .statefulMap(() => EarliestOffset)((globalOffsetSeen, env) => {
            val envOffset = changeEventOffset(env)
            if (envOffset > globalOffsetSeen) {
              (envOffset, Some(env.asInstanceOf[EventEnvelope[Event]]))
            } else {
              (globalOffsetSeen, None)
            }
          }, _ => None)
        .collect { case Some(env) => env }
    }

}

private final case class Record[A](
    globalOffset: Long,
    persistenceId: String,
    revision: Long,
    value: Option[A],
    tag: String,
    timestamp: Long = System.currentTimeMillis) {
  def toDurableStateChange: DurableStateChange[A] = {
    value match {
      case Some(v) =>
        new UpdatedDurableState(persistenceId, revision, v, Sequence(globalOffset), timestamp)
      case None =>
        new DeletedDurableState(persistenceId, revision, Sequence(globalOffset), timestamp)
    }
  }
}
