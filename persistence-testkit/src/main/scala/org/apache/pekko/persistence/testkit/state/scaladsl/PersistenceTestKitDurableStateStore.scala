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

import scala.collection.immutable.TreeMap
import scala.concurrent.Future

import org.apache.pekko
import pekko.actor.ExtendedActorSystem
import pekko.annotation.InternalApi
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
import pekko.stream.scaladsl.Source
import pekko.stream.stage.{ AsyncCallback, GraphStage, GraphStageLogic, OutHandler }
import pekko.stream.{ Attributes, Outlet, SourceShape }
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

  private val persistence = Persistence(system)
  private var store = Map.empty[String, Record[A]]
  private var recordsByOffset = TreeMap.empty[Long, Record[A]]
  private var deletedRevisionByPid = Map.empty[String, Long]

  private[pekko] def clearAll(): Unit = this.synchronized {
    store = Map.empty
    recordsByOffset = TreeMap.empty
    deletedRevisionByPid = Map.empty
    changeEvents = Vector.empty
  }

  private[pekko] def clearByPersistenceId(persistenceId: String): Unit = this.synchronized {
    store.get(persistenceId).foreach(prev => recordsByOffset = recordsByOffset - prev.globalOffset)
    store = store - persistenceId
    deletedRevisionByPid = deletedRevisionByPid - persistenceId
    changeEvents = changeEvents.filterNot(_.persistenceId == persistenceId)
  }

  private var changeListeners = Set.empty[AsyncCallback[Unit]]
  private var changeEvents = Vector.empty[EventEnvelope[Any]]
  private var changeEventListeners = Set.empty[AsyncCallback[Unit]]

  private val EarliestOffset = 0L
  private val lastGlobalOffset = new AtomicLong(EarliestOffset)

  override def getObject(persistenceId: String): Future[GetObjectResult[A]] = this.synchronized {
    Future.successful(store.get(persistenceId) match {
      case Some(Record(_, _, revision, Some(value), _, _)) => GetObjectResult(Some(value), revision)
      case Some(Record(_, _, revision, None, _, _))        => GetObjectResult(None, revision)
      case None                                            =>
        GetObjectResult(None, deletedRevisionByPid.getOrElse(persistenceId, 0L))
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
      changeEvent: Option[Any]): Future[Done] = {
    val (listenersToNotify, changeEventListenersToNotify) = this.synchronized {
      val globalOffset = lastGlobalOffset.incrementAndGet()
      val record = Record(globalOffset, persistenceId, revision, Some(value), tag)
      store.get(persistenceId).foreach(prev => recordsByOffset = recordsByOffset - prev.globalOffset)
      store = store + (persistenceId -> record)
      recordsByOffset = recordsByOffset + (globalOffset -> record)
      deletedRevisionByPid = deletedRevisionByPid - persistenceId

      val evtListeners = storeChangeEvent(persistenceId, revision, changeEvent, globalOffset)
      (changeListeners, evtListeners)
    }
    notifyListeners(listenersToNotify)
    notifyListeners(changeEventListenersToNotify)
    Future.successful(Done)
  }

  private def storeChangeEvent(
      persistenceId: String,
      revision: Long,
      changeEvent: Option[Any],
      globalOffset: Long): Set[AsyncCallback[Unit]] =
    changeEvent match {
      case Some(evt) =>
        val env = EventEnvelope[Any](
          offset = Offset.sequence(globalOffset),
          persistenceId,
          sequenceNr = revision,
          event = evt,
          timestamp = System.currentTimeMillis(),
          entityType = PersistenceId.extractEntityType(persistenceId),
          persistence.sliceForPersistenceId(persistenceId))
        changeEvents = changeEvents :+ env
        changeEventListeners
      case None =>
        Set.empty
    }

  private def notifyListeners(listeners: Set[AsyncCallback[Unit]]): Unit =
    listeners.foreach(_.invoke(()))

  override def deleteObject(persistenceId: String): Future[Done] = Future.successful(Done)

  override def deleteObject(persistenceId: String, revision: Long): Future[Done] =
    internalDeleteObject(persistenceId, revision, changeEvent = None)

  override def deleteObject(persistenceId: String, revision: Long, changeEvent: Any): Future[Done] =
    internalDeleteObject(persistenceId, revision, changeEvent = Some(changeEvent))

  private def internalDeleteObject(persistenceId: String, revision: Long, changeEvent: Option[Any]): Future[Done] = {
    val (listenersToNotify, changeEventListenersToNotify) = this.synchronized {
      store.get(persistenceId) match {
        case Some(record) =>
          val globalOffset = lastGlobalOffset.incrementAndGet()
          val updatedRecord = Record[A](globalOffset, persistenceId, revision, None, record.tag)
          store = store + (persistenceId -> updatedRecord)
          recordsByOffset = recordsByOffset - record.globalOffset + (globalOffset -> updatedRecord)
          deletedRevisionByPid = deletedRevisionByPid - persistenceId
          val evtListeners = storeChangeEvent(persistenceId, revision, changeEvent, globalOffset)
          (changeListeners, evtListeners)
        case None =>
          if (revision > 0L) {
            val previousRevision = deletedRevisionByPid.getOrElse(persistenceId, 0L)
            if (revision > previousRevision) {
              deletedRevisionByPid = deletedRevisionByPid.updated(persistenceId, revision)
            }
          }
          val evtListeners =
            if (changeEvent.isDefined) {
              val globalOffset = lastGlobalOffset.incrementAndGet()
              storeChangeEvent(persistenceId, revision, changeEvent, globalOffset)
            } else {
              Set.empty[AsyncCallback[Unit]]
            }
          (Set.empty[AsyncCallback[Unit]], evtListeners)
      }
    }
    notifyListeners(listenersToNotify)
    notifyListeners(changeEventListenersToNotify)
    Future.successful(Done)
  }

  private def registerChangeListener(callback: AsyncCallback[Unit]): Unit = this.synchronized {
    changeListeners = changeListeners + callback
  }

  private def unregisterChangeListener(callback: AsyncCallback[Unit]): Unit = this.synchronized {
    changeListeners = changeListeners - callback
  }

  private def nextChange(
      afterOffset: Long,
      matches: Record[A] => Boolean): (Long, Option[DurableStateChange[A]]) = this.synchronized {
    if (afterOffset == Long.MaxValue) {
      (afterOffset, None)
    } else {
      val it = recordsByOffset.rangeFrom(afterOffset + 1L).valuesIterator
      var scannedOffset = afterOffset
      var found: Option[DurableStateChange[A]] = None
      while (it.hasNext && found.isEmpty) {
        val record = it.next()
        scannedOffset = record.globalOffset
        if (matches(record)) {
          found = Some(record.toDurableStateChange)
        }
      }
      (scannedOffset, found)
    }
  }

  private def liveChanges(
      outletName: String,
      offset: Offset)(matches: Record[A] => Boolean): Source[DurableStateChange[A], NotUsed] = {
    val fromOffset = extractFromOffset(offset)
    Source.fromGraph(
      new LiveOffsetStage[DurableStateChange[A]](
        outletName,
        fromOffset,
        registerChangeListener,
        unregisterChangeListener,
        afterOffset => nextChange(afterOffset, matches)))
  }

  private def matchesSlice(entityType: String, minSlice: Int, maxSlice: Int)(record: Record[A]): Boolean = {
    val slice = persistence.sliceForPersistenceId(record.persistenceId)
    PersistenceId.extractEntityType(record.persistenceId) == entityType && slice >= minSlice && slice <= maxSlice
  }

  override def changes(tag: String, offset: Offset): Source[DurableStateChange[A], pekko.NotUsed] =
    liveChanges("DurableStateChangesSource", offset)(_.tag == tag)

  // A live query may never see the store's highest offset: that record can be outside the filter.
  // Capture the immutable map at materialization, not when the source is built or first pulled.
  private def currentSnapshot(offset: Offset)(matches: Record[A] => Boolean): Source[DurableStateChange[A], NotUsed] = {
    val fromOffset = extractFromOffset(offset)
    Source.single(()).statefulMapConcat { () =>
      val snapshot = this.synchronized(recordsByOffset)
      _ =>
        if (fromOffset == Long.MaxValue) Iterator.empty
        else snapshot.rangeFrom(fromOffset + 1L).valuesIterator.filter(matches).map(_.toDurableStateChange)
    }
  }

  override def currentChanges(tag: String, offset: Offset): Source[DurableStateChange[A], pekko.NotUsed] =
    currentSnapshot(offset)(_.tag == tag)

  override def currentChangesBySlices(
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset): Source[DurableStateChange[A], NotUsed] =
    currentSnapshot(offset)(matchesSlice(entityType, minSlice, maxSlice))

  override def changesBySlices(
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset): Source[DurableStateChange[A], NotUsed] =
    liveChanges("DurableStateChangesBySliceSource", offset)(matchesSlice(entityType, minSlice, maxSlice))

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

  private def extractFromOffset(offset: Offset): Long = offset match {
    case NoOffset             => EarliestOffset
    case Sequence(fromOffset) => fromOffset
    case other                =>
      throw new UnsupportedOperationException(s"$other not supported in PersistenceTestKitDurableStateStore.")
  }

  private def changeEventFilter(
      entityType: String,
      minSlice: Int,
      maxSlice: Int): EventEnvelope[?] => Boolean = { env =>
    env.entityType == entityType && env.slice >= minSlice && env.slice <= maxSlice
  }

  private def firstChangeEventIndexAfter(events: Vector[EventEnvelope[Any]], afterOffset: Long): Int = {
    var low = 0
    var high = events.length
    while (low < high) {
      val mid = (low + high) >>> 1
      if (changeEventOffset(events(mid)) <= afterOffset) {
        low = mid + 1
      } else {
        high = mid
      }
    }
    low
  }

  private def registerChangeEventListener(callback: AsyncCallback[Unit]): Unit = this.synchronized {
    changeEventListeners = changeEventListeners + callback
  }

  private def unregisterChangeEventListener(callback: AsyncCallback[Unit]): Unit = this.synchronized {
    changeEventListeners = changeEventListeners - callback
  }

  private def nextChangeEvent[Event](
      afterOffset: Long,
      matches: EventEnvelope[?] => Boolean): (Long, Option[EventEnvelope[Event]]) = this.synchronized {
    var i = firstChangeEventIndexAfter(changeEvents, afterOffset)
    val len = changeEvents.length
    var scannedOffset = afterOffset
    var found: Option[EventEnvelope[Event]] = None
    while (i < len && found.isEmpty) {
      val env = changeEvents(i)
      scannedOffset = changeEventOffset(env)
      if (matches(env)) {
        found = Some(env.asInstanceOf[EventEnvelope[Event]])
      }
      i += 1
    }
    (scannedOffset, found)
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
    val fromOffset = extractFromOffset(offset)
    val matches = changeEventFilter(entityType, minSlice, maxSlice)
    Source.single(()).statefulMapConcat { () =>
      val snapshot = this.synchronized(changeEvents)
      val startIdx = firstChangeEventIndexAfter(snapshot, fromOffset)
      _ => snapshot.drop(startIdx).iterator.filter(matches).map(_.asInstanceOf[EventEnvelope[Event]])
    }
  }

  /**
   * For change events.
   */
  override def eventsBySlices[Event](
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset): Source[EventEnvelope[Event], NotUsed] = {
    val fromOffset = extractFromOffset(offset)
    val matches = changeEventFilter(entityType, minSlice, maxSlice)
    Source.fromGraph(
      new LiveOffsetStage[EventEnvelope[Event]](
        "ChangeEventsBySliceSource",
        fromOffset,
        registerChangeEventListener,
        unregisterChangeEventListener,
        afterOffset => nextChangeEvent[Event](afterOffset, matches)))
  }

}

/**
 * INTERNAL API
 */
@InternalApi
private final class LiveOffsetStage[T](
    outletName: String,
    fromOffset: Long,
    registerListener: AsyncCallback[Unit] => Unit,
    unregisterListener: AsyncCallback[Unit] => Unit,
    readNext: Long => (Long, Option[T]))
    extends GraphStage[SourceShape[T]] {

  val out: Outlet[T] = Outlet(outletName)
  override val shape: SourceShape[T] = SourceShape(out)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with OutHandler {
      private var lastOffsetSeen: Long = fromOffset
      private var listener: AsyncCallback[Unit] = null

      override def preStart(): Unit = {
        listener = getAsyncCallback[Unit](_ => tryPush())
        registerListener(listener)
      }

      override def postStop(): Unit = {
        if (listener ne null) {
          unregisterListener(listener)
        }
      }

      override def onPull(): Unit =
        tryPush()

      private def tryPush(): Unit = {
        if (isAvailable(out)) {
          val (scannedOffset, maybeElem) = readNext(lastOffsetSeen)
          lastOffsetSeen = scannedOffset
          maybeElem.foreach(push(out, _))
        }
      }

      setHandler(out, this)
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
