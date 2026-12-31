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

package org.apache.pekko.stream.impl.fusing

import java.util.{ Spliterator, Spliterators }

import scala.annotation.tailrec
import scala.collection.immutable
import scala.util.control.NonFatal
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.stream.{ ActorAttributes, Attributes, Graph, SourceShape, Supervision }
import pekko.stream.impl.{ AtomicTraversalBuilder, LinearTraversalBuilder, ReactiveStreamsCompliance }
import pekko.util.OptionVal

/**
 * INTERNAL API
 *
 * Lightweight in-memory representations of value-presented `Source`s that can
 * be consumed without paying for substream materialization. Shared between
 * [[FlattenConcat]] and [[FlattenMerge]].
 */
@InternalApi
private[fusing] object InflightSources {

  @tailrec
  private def findDecider(attributes: List[Attributes.Attribute]): Supervision.Decider =
    attributes match {
      case (strategy: ActorAttributes.SupervisionStrategy) :: _ => strategy.decider
      case _ :: tail                                            => findDecider(tail)
      case Nil                                                  => null
    }

  /** The decider of the stage that wants to run a value-presented source without materializing it. */
  private[fusing] def enclosingDecider(attributes: Attributes): Supervision.Decider = {
    val decider = findDecider(attributes.attributeList)
    if (decider eq null) Supervision.stoppingDecider else decider
  }

  /**
   * The decider that a value-presented `source` would use if it was materialized: the attributes closest to
   * the source win, as they do when a traversal is materialized.
   */
  private def effectiveDecider(
      source: Graph[SourceShape[?], ?],
      enclosing: Supervision.Decider): Supervision.Decider = {
    val builder = source.traversalBuilder
    val inner = builder match {
      case linear: LinearTraversalBuilder =>
        linear.pendingBuilder match {
          case OptionVal.Some(atomic: AtomicTraversalBuilder) => findDecider(atomic.attributes.attributeList)
          case _                                              => null
        }
      case _ => null
    }
    val decider = if (inner eq null) findDecider(builder.attributes.attributeList) else inner
    if (decider eq null) enclosing else decider
  }

  /**
   * Runs the iterator of an `IterableSource` or `IteratorSource` with the supervision that `source` would use
   * if it was materialized.
   */
  private[fusing] def iteratorSource[T](
      source: Graph[SourceShape[?], ?],
      createIterator: () => Iterator[T],
      enclosing: Supervision.Decider): InflightSource[T] = {
    val decider = effectiveDecider(source, enclosing)
    if (decider eq Supervision.stoppingDecider) new InflightIteratorSource[T](createIterator())
    else new InflightSupervisedIteratorSource[T](createIterator, decider)
  }

  /**
   * Common base. The optimized value-presented variants below have no
   * upstream to pull from or cancel, so `tryPull` / `cancel` / `materialize`
   * default to no-ops. Stages that wrap a real `SubSinkInlet` (for sources
   * that still require materialization) override these as needed.
   */
  private[fusing] abstract class InflightSource[T] {
    def hasNext: Boolean
    def next(): T
    def isClosed: Boolean
    def tryPull(): Unit = ()
    def cancel(cause: Throwable): Unit = ()
    def materialize(): Unit = ()
    def hasFailed: Boolean = failure.isDefined
    def failure: Option[Throwable] = None
  }

  private[fusing] final class InflightIteratorSource[T](iterator: Iterator[T]) extends InflightSource[T] {
    override def hasNext: Boolean = iterator.hasNext
    override def next(): T = iterator.next()
    override def isClosed: Boolean = !hasNext
  }

  /**
   * Applies a supervision decider in the same way as the `IteratorSource` stage. `isClosed` only looks for a
   * next element, while `hasNext` also takes it from the iterator, because a decider that skips a failing
   * element can find that there is nothing left. Call `hasNext` only when there is demand.
   */
  private[fusing] final class InflightSupervisedIteratorSource[T](
      createIterator: () => Iterator[T],
      decider: Supervision.Decider) extends InflightSource[T] {
    private var iterator: Iterator[T] = _
    private var taken: T = _
    private var exhausted = false

    override def hasNext: Boolean = isTaken || advance(take = true)
    override def next(): T =
      if (hasNext) {
        val elem = taken
        taken = null.asInstanceOf[T]
        elem
      } else throw new NoSuchElementException("next called after completion")
    override def isClosed: Boolean = !isTaken && !advance(take = false)

    private def isTaken: Boolean = taken != null

    private def advance(take: Boolean): Boolean =
      !exhausted && {
        val found =
          try tryAdvance(take)
          catch {
            case NonFatal(ex) =>
              decider(ex) match {
                case Supervision.Stop => throw ex
                // Without an iterator there is nothing to resume.
                case Supervision.Resume  => (iterator ne null) && tryAdvance(take)
                case Supervision.Restart =>
                  iterator = createIterator()
                  tryAdvance(take)
              }
          }
        exhausted = !found
        found
      }

    private def tryAdvance(take: Boolean): Boolean = {
      if (iterator eq null) iterator = createIterator()
      iterator.hasNext && {
        if (take) {
          val elem = iterator.next()
          ReactiveStreamsCompliance.requireNonNullElement(elem)
          taken = elem
        }
        true
      }
    }
  }

  /**
   * Wraps a [[java.util.stream.BaseStream]] so it can be consumed without
   * substream materialization while still honoring the close contract: the
   * underlying stream is closed on exhaustion, on `cancel`, and eagerly when
   * it is known to be empty. An exact initial size lets us detect exhaustion
   * without evaluating the next value. Unknown sizes retain iterator lookahead,
   * so exhausting these still frees a slot without waiting for another pull.
   *
   * The recursive `S <: BaseStream[T, S]` bound that [[JavaStreamSource]]
   * carries is intentionally dropped here: only `spliterator()` and `close()`
   * are invoked internally, and both are available on `BaseStream[T, _]`.
   * Keeping the bound would force callers to skolemize the existential
   * captured by pattern matching `JavaStreamSource[T, _]`, which Scala 3
   * does not do implicitly.
   */
  private[fusing] final class InflightJavaStreamSource[T](
      open: () => java.util.stream.BaseStream[T, ?]) extends InflightSource[T] {
    private val stream: java.util.stream.BaseStream[T, ?] = open()
    // Negative means unknown size; zero means the stream has been closed.
    private var remaining = -1L
    private val iterator: java.util.Iterator[T] = try {
      // Use one terminal cursor, just as JavaStreamSource does. An exact
      // spliterator size is only guaranteed before traversal.
      val spliterator = stream.spliterator()
      val size = spliterator.getExactSizeIfKnown
      // The primitive cases fix T to their boxed element type, but keep
      // iteration through the primitive JDK adapter until next() returns T.
      val cursor: java.util.Iterator[T] = (spliterator: Spliterator[?]) match {
        case ints: Spliterator.OfInt       => Spliterators.iterator(ints).asInstanceOf[java.util.Iterator[T]]
        case longs: Spliterator.OfLong     => Spliterators.iterator(longs).asInstanceOf[java.util.Iterator[T]]
        case doubles: Spliterator.OfDouble => Spliterators.iterator(doubles).asInstanceOf[java.util.Iterator[T]]
        case _                             => Spliterators.iterator(spliterator)
      }
      if (size == 0L || (size < 0L && !cursor.hasNext)) closeStream()
      else remaining = size
      cursor
    } catch {
      case NonFatal(ex) =>
        // The flattener cannot cancel an inflight source whose constructor did not return.
        closeStream()
        throw ex
    }

    private def closeStream(): Unit =
      if (remaining != 0L) {
        remaining = 0L
        try stream.close()
        catch { case NonFatal(_) => () }
      }

    override def hasNext: Boolean = !isClosed
    override def next(): T =
      if (isClosed) throw new NoSuchElementException("next called after completion")
      else {
        try {
          val elem = iterator.next()
          if (remaining > 1L) remaining -= 1L
          else if (remaining == 1L || !iterator.hasNext) closeStream()
          elem
        } catch {
          case NonFatal(ex) =>
            // If user code in iterator.next() throws, ensure the BaseStream is
            // closed before propagating the failure: postStop on the enclosing
            // FlattenMerge/FlattenConcat may not have a chance to cancel us.
            closeStream()
            throw ex
        }
      }
    override def isClosed: Boolean = remaining == 0L
    override def cancel(cause: Throwable): Unit = closeStream()
  }

  private[fusing] final class InflightRangeSource[T](range: immutable.Range) extends InflightSource[T] {
    private val isEmptyRange = range.isEmpty
    private val rangeLast = if (isEmptyRange) 0 else range.last
    private val rangeStep = range.step
    private var nextElement = range.start
    private var closed = isEmptyRange

    override def hasNext: Boolean = !closed
    override def next(): T =
      if (closed) throw new NoSuchElementException("next called after completion")
      else {
        val current = nextElement
        if (current == rangeLast) closed = true
        else nextElement = current + rangeStep
        current.asInstanceOf[T]
      }
    override def isClosed: Boolean = closed
  }

  private[fusing] final class InflightRepeatSource[T](elem: T) extends InflightSource[T] {
    override def hasNext: Boolean = true
    override def next(): T = elem
    override def isClosed: Boolean = false
  }

  // DO NOT CHANGE
  // WHY: GraphStages.FutureSource treats Success(null) as completion-without-element
  // (see FutureSource.handle: `case Success(null) => completeStage()`). The inflight
  // wrappers below MUST stay consistent with that behaviour, otherwise the optimized
  // value-presented fast path would emit null — violating Reactive Streams' no-null
  // rule and diverging from the materialized FutureSource. If FutureSource semantics
  // are ever changed, these wrappers must be updated in lock-step.
  private def hasFutureElement[T](result: Try[T]): Boolean = result match {
    case Success(v) => v != null
    case _          => false
  }

  // Not `result.failed.toOption`: for a Success, `failed` creates an exception that `toOption` then drops.
  private def futureFailure[T](result: Try[T]): Option[Throwable] = result match {
    case Failure(ex) => Some(ex)
    case _           => None
  }

  private[fusing] final class InflightCompletedFutureSource[T](result: Try[T]) extends InflightSource[T] {
    private var _hasNext = hasFutureElement(result)
    override def hasNext: Boolean = _hasNext
    override def next(): T =
      if (_hasNext) {
        _hasNext = false
        result.get
      } else throw new NoSuchElementException("next called after completion")
    override def hasFailed: Boolean = result.isFailure
    override def failure: Option[Throwable] = futureFailure(result)
    // The future has already produced its value (or failure); the source is
    // fundamentally one-shot and reports as closed even before consumption.
    override def isClosed: Boolean = true
  }

  private[fusing] final class InflightPendingFutureSource[T](cb: InflightSource[T] => Unit)
      extends InflightSource[T]
      with (Try[T] => Unit) {
    // FlattenConcat can inspect the queued source before handling the completion callback.
    @volatile private var result: Try[T] = MapAsync.NotYetThere
    private var consumed = false // Only accessed on the interpreter thread.

    override def apply(result: Try[T]): Unit = {
      this.result = result
      cb(this)
    }
    override def hasNext: Boolean = !consumed && hasFutureElement(result)
    override def next(): T =
      if (!consumed) {
        consumed = true
        result.get
      } else throw new NoSuchElementException("next called after completion")
    override def hasFailed: Boolean = {
      val current = result
      (current ne MapAsync.NotYetThere) && current.isFailure
    }
    override def failure: Option[Throwable] = {
      val current = result
      if (current eq MapAsync.NotYetThere) None else futureFailure(current)
    }
    override def isClosed: Boolean =
      if (consumed) true
      else {
        val current = result
        (current ne MapAsync.NotYetThere) && !hasFutureElement(current)
      }
  }
}
