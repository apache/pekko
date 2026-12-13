/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2015-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.javadsl

import java.util.Optional
import java.util.concurrent.CompletionStage

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.jdk.FutureConverters._
import scala.jdk.OptionConverters._

import org.apache.pekko
import pekko.Done
import pekko.stream.QueueOfferResult

/**
 * This trait allows to have a queue as a data source for some stream.
 */
trait SourceQueue[T] {

  /**
   * Offers an element to the queue and returns a [[CompletionStage]] that can complete normally with:
   *
   *  - `Enqueued`: the queue accepted the element. With a positive `bufferSize`, adding the element to the
   *    buffer is enough, even without downstream demand. With `bufferSize = 0`, the queue first pushes
   *    the element at its outlet. Neither case confirms downstream processing.
   *  - `Dropped`: the queue dropped this offer instead of accepting it.
   *  - `QueueClosed`: downstream cancelled while this offer was waiting in the queue.
   *  - `QueueOfferResult.Failure`: the queue failed explicitly or because of its overflow strategy.
   *
   * With `bufferSize = 0`, offers can wait for downstream demand under any overflow strategy.
   * With a positive `bufferSize`, only `OverflowStrategy.backpressure` lets offers wait for space.
   * `Source.queue(bufferSize, overflowStrategy)` allows one pending offer. The three-argument
   * overload allows up to `maxConcurrentOffers`, independently of `bufferSize`.
   *
   * If another offer would have to wait when all pending slots are taken, the overflow strategy applies.
   * With `OverflowStrategy.backpressure`, the new offer's `CompletionStage` completes exceptionally
   * instead of completing with a `QueueOfferResult.Failure` value.
   *
   * An offer made after the queue has stopped also completes exceptionally.
   *
   * @param elem element to send to a stream
   */
  def offer(elem: T): CompletionStage[QueueOfferResult]

  /**
   * Returns a [[CompletionStage]] that will be completed if this
   * operator completes, or will be failed when the stream is failed.
   */
  def watchCompletion(): CompletionStage[Done]
}

/**
 * This trait adds completion support to [[SourceQueue]].
 */
trait SourceQueueWithComplete[T] extends SourceQueue[T] {

  /**
   * Completes the stream normally. Use `watchCompletion` to be notified of this
   * operation’s success.
   *
   * Note that this only means the elements have been passed downstream, not
   * that downstream has successfully processed them.
   */
  def complete(): Unit

  /**
   * Completes the stream with a failure. Use `watchCompletion` to be notified of this
   * operation’s success.
   *
   * Note that this only means the elements have been passed downstream, not
   * that downstream has successfully processed them.
   */
  def fail(ex: Throwable): Unit

  /**
   * Method returns a [[CompletionStage]] that will be completed if this
   * operator completes, or will be failed when the stream fails,
   * for example when [[SourceQueueWithComplete.fail]] is invoked.
   */
  override def watchCompletion(): CompletionStage[Done]
}

object SourceQueueWithComplete {

  /**
   * Converts the queue into a `scaladsl.SourceQueueWithComplete`
   */
  def asScala[T](queue: SourceQueueWithComplete[T]): pekko.stream.scaladsl.SourceQueueWithComplete[T] = {
    // would have been better to add `asScala` in SourceQueueWithComplete trait, but not doing
    // that for backwards compatibility reasons
    new pekko.stream.scaladsl.SourceQueueWithComplete[T] {
      def offer(elem: T): Future[QueueOfferResult] = queue.offer(elem).asScala

      def watchCompletion(): Future[Done] = queue.watchCompletion().asScala

      def complete(): Unit = queue.complete()

      def fail(ex: Throwable): Unit = queue.fail(ex)
    }
  }
}

/**
 * This trait allows to have a queue as a sink for a stream.
 * A [[SinkQueue]] pulls data from stream with a backpressure mechanism.
 */
trait SinkQueue[T] {

  /**
   * Returns a `CompletionStage` that completes with an `Optional` containing the next element.
   * After any buffered elements, a pull yields `Optional.empty()` on normal completion
   * or completes exceptionally on upstream failure. Stop pulling after receiving `Optional.empty()`.
   * The sink stays active until a pull receives the completion marker or the upstream failure.
   * If you stop pulling early, call `cancel()` on the materialized `SinkQueueWithCancel`.
   *
   * If the maximum number of pulls is already pending, another pull completes exceptionally with
   * `IllegalStateException` without failing the stream.
   */
  def pull(): CompletionStage[Optional[T]]
}

/**
 * This trait adds cancel support to [[SinkQueue]].
 */
trait SinkQueueWithCancel[T] extends SinkQueue[T] {

  /**
   * Cancels the stream. This method returns right away without waiting for actual finalizing the stream.
   */
  def cancel(): Unit
}

object SinkQueueWithCancel {

  /**
   * Converts the queue into a `scaladsl.SinkQueueWithCancel`
   */
  def asScala[T](queue: SinkQueueWithCancel[T]): pekko.stream.scaladsl.SinkQueueWithCancel[T] = {
    // would have been better to add `asScala` in SinkQueueWithCancel trait, but not doing
    // that for backwards compatibility reasons
    new pekko.stream.scaladsl.SinkQueueWithCancel[T] {

      override def pull(): Future[Option[T]] =
        queue.pull().asScala.map(_.toScala)(ExecutionContext.parasitic)

      override def cancel(): Unit = queue.cancel()
    }
  }
}
