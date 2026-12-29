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

package org.apache.pekko.stream.impl

import java.util.concurrent.atomic.{ AtomicBoolean, AtomicReference }

import scala.annotation.tailrec
import scala.util.control.{ NoStackTrace, NonFatal }

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import pekko.stream.ActorAttributes.StreamSubscriptionTimeout
import pekko.stream.Attributes.InputBuffer
import pekko.stream.StreamSubscriptionTimeoutTerminationMode
import pekko.stream._
import pekko.stream.impl.Stages.DefaultAttributes
import pekko.stream.stage.{
  AsyncCallback,
  GraphStageLogic,
  GraphStageWithMaterializedValue,
  InHandler,
  TimerGraphStageLogic
}

import org.reactivestreams.{ Publisher, Subscriber }

/** INTERNAL API */
@InternalApi private[pekko] object FanoutPublisherBridgeStage {
  import ReactiveStreamsCompliance._

  // Active stage callbacks pass materializer.logger so Pekko log-level settings apply.
  // After stage shutdown, the retained Publisher clears its stage reference and passes null,
  // falling back to System.Logger (JUL unless a System.LoggerFinder bridge is configured)
  // so it cannot pin the Materializer or ActorSystem.
  def reportViolation(ex: SpecViolation, logger: LoggingAdapter = null): Unit =
    try {
      if (logger ne null)
        logger.warning(ex, "Subscriber callback failed (Reactive Streams rule 2.13)")
      else
        System.getLogger("org.apache.pekko.stream.impl.FanoutPublisherBridgeStage")
          .log(System.Logger.Level.WARNING, "Subscriber callback failed (Reactive Streams rule 2.13)", ex)
    } catch {
      case NonFatal(_) => // A failed logging provider must not interrupt delivery to other readers.
    }

  def signalTerminal[T](
      subscriber: Subscriber[T],
      reason: Option[Throwable],
      subscribe: Boolean,
      logger: LoggingAdapter = null): Unit =
    try {
      if (subscribe) tryOnSubscribe(subscriber, CancelledSubscription)
      reason match {
        case None                   => tryOnComplete(subscriber)
        case Some(_: SpecViolation) => // never propagate a raw protocol violation
        case Some(ex)               => tryOnError(subscriber, ex)
      }
    } catch {
      case ex: SpecViolation => reportViolation(ex, logger)
    }

  private[impl] def sameSubscriber(existing: Subscriber[?], incoming: Subscriber[?]): Boolean =
    unwrapSubscriber(existing) == unwrapSubscriber(incoming)

  private def unwrapSubscriber(subscriber: Subscriber[?]): Any =
    subscriber match {
      case adapter: JavaFlowSubscriberToRsAdapter[?] => adapter.delegate
      case other                                     => other
    }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final class FanoutPublisherBridgeStage[T]
    extends GraphStageWithMaterializedValue[SinkShape[T], Publisher[T]] {
  import StreamSubscriptionTimeoutTerminationMode.{ CancelTermination, NoopTermination, WarnTermination }

  private val SubscriptionTimerKey = "FanoutPublisherBridgeStage.subscription-timeout"

  val in: Inlet[T] = Inlet("FanoutPublisherBridgeStage.in")
  override val shape: SinkShape[T] = SinkShape(in)
  override protected def initialAttributes: Attributes = DefaultAttributes.fanoutPublisherSink

  override def toString: String = "FanoutPublisherBridgeStage"

  override def createLogicAndMaterializedValue(
      inheritedAttributes: Attributes): (GraphStageLogic, Publisher[T]) = {
    object logic extends TimerGraphStageLogic(shape) with InHandler with ResizableMultiReaderRingBuffer.Cursors {
      import FanoutPublisherBridgeStage._
      import ReactiveStreamsCompliance._

      type S = FanoutPublisherBridgeSubscription[T]

      private val StreamSubscriptionTimeout(timeout, timeoutMode) =
        inheritedAttributes.mandatoryAttribute[StreamSubscriptionTimeout]
      private val buffer = {
        val limits = inheritedAttributes.mandatoryAttribute[InputBuffer]
        new ResizableMultiReaderRingBuffer[T](limits.initial, limits.max, this)
      }

      private var readers = List.empty[S]
      override def cursors: List[S] = readers

      private var everSubscribed = false
      private var outstanding = 0L
      // A finished upstream may still have lagging readers. Stop only once they have left or drained.
      private var upstreamFinished = false
      private var terminated = false

      private val requestCallback = getAsyncCallback[(S, Long)] {
        case (reader, n) if reader.active =>
          if (n <= 0) {
            try rejectDueToNonPositiveDemand(reader.subscriber)
            catch { case ex: SpecViolation => reportViolation(ex, materializer.logger) }
            finally remove(reader)
          } else {
            val total = reader.totalDemand + n
            reader.totalDemand = if (total < 0) Long.MaxValue else total
            while (reader.active && reader.totalDemand > 0 && buffer.count(reader) > 0)
              dispatchNext(reader)
            if (reader.active && upstreamFinished && buffer.count(reader) == 0) {
              try signalTerminal(reader.subscriber, None, subscribe = false, materializer.logger)
              finally remove(reader)
            }
          }
          tryPullIfNeeded()
        case _ => // stale demand after cancellation or a terminal signal
      }

      private val cancelCallback = getAsyncCallback[S] { reader =>
        remove(reader)
        tryPullIfNeeded()
      }

      private val registerPendingSubscribers = getAsyncCallback[Unit] { _ =>
        materializedPublisher.takePendingSubscribers().foreach(registerSubscriber)
        if (upstreamFinished && !terminated && readers.nonEmpty) completeDrainedReaders()
        if (everSubscribed && readers.isEmpty && !terminated) shutdownEmpty()
        else tryPullIfNeeded()
      }

      val materializedPublisher: FanoutPublisherBridgePublisher[T] =
        new FanoutPublisherBridgePublisher[T](registerPendingSubscribers)

      override def preStart(): Unit = {
        setKeepGoing(true)
        if (timeoutMode != NoopTermination) scheduleOnce(SubscriptionTimerKey, timeout)
      }

      override protected def onTimer(timerKey: Any): Unit =
        if (timerKey == SubscriptionTimerKey && !everSubscribed) {
          timeoutMode match {
            case CancelTermination =>
              val ex = new SubscriptionTimeoutException(
                s"Subscription timeout expired, no subscriber attached to [$materializedPublisher]") with NoStackTrace
              materializer.logger.warning(
                "Subscription timeout expired for [{}], no subscriber attached in time",
                materializedPublisher)
              shutdown(Some(ex))
              failStage(ex)
            case WarnTermination =>
              materializer.logger.warning("Subscription timeout for {}", this)
            case NoopTermination => // won't happen
          }
        }

      private def registerSubscriber(subscriber: Subscriber[? >: T]): Unit =
        if (terminated) {
          materializedPublisher.reportSubscribeFailure(subscriber)
        } else readers.find(r => sameSubscriber(r.subscriber, subscriber)) match {
          case Some(existing) =>
            // Rule 2.12 uses object equality (unwrapping Java Flow adapters). Terminate the subscribed reader.
            try rejectDuplicateSubscriber(existing.subscriber)
            catch { case ex: SpecViolation => reportViolation(ex, materializer.logger) }
            finally remove(existing, checkEmpty = false)
          case None =>
            everSubscribed = true
            cancelTimer(SubscriptionTimerKey)
            val reader = new FanoutPublisherBridgeSubscription[T](subscriber, requestCallback, cancelCallback)
            readers ::= reader
            buffer.initCursor(reader)
            try tryOnSubscribe(subscriber, reader)
            catch {
              case ex: SpecViolation =>
                try reportViolation(ex, materializer.logger)
                finally remove(reader, checkEmpty = false)
            }
        }

      private def shutdownEmpty(): Unit = {
        if (!isClosed(in)) cancel(in)
        // Preserve the late-subscriber result after the last buffered reader drains.
        shutdown(ActorPublisher.SomeNormalShutdownReason)
        completeStage()
      }

      private def remove(reader: S, checkEmpty: Boolean = true): Unit =
        if (reader.active) {
          reader.active = false
          readers = readers.filterNot(_ eq reader)
          buffer.onCursorRemoved(reader)
          if (checkEmpty && readers.isEmpty) shutdownEmpty()
        }

      private def dispatchNext(reader: S): Unit = {
        val element = buffer.read(reader)
        reader.totalDemand -= 1
        try reader.dispatch(element)
        catch {
          case ex: SpecViolation =>
            try reportViolation(ex, materializer.logger)
            finally remove(reader)
        }
      }

      private def tryPullIfNeeded(): Unit =
        if (!terminated && !upstreamFinished) {
          // A batch already requested from upstream remains in flight even if the fastest reader leaves.
          @tailrec def maxDemand(rest: List[S], maximum: Long): Long = rest match {
            case head :: tail => maxDemand(tail, math.max(maximum, head.totalDemand))
            case Nil          => maximum
          }
          outstanding = math.max(outstanding, math.min(buffer.maxAvailable.toLong, maxDemand(readers, 0L)))
          if (outstanding > 0 && !hasBeenPulled(in) && !isClosed(in)) pull(in)
        }

      override def onPush(): Unit = {
        if (outstanding <= 0) throw new IllegalStateException("onPush without outstanding upstream demand")
        outstanding -= 1
        if (!buffer.write(grab(in))) throw new IllegalStateException("Output buffer overflow")
        // Iterate the original list: a failed callback can remove its own reader.
        var remaining = readers
        while (remaining.nonEmpty) {
          val reader = remaining.head
          if (reader.totalDemand > 0) dispatchNext(reader)
          remaining = remaining.tail
        }
        tryPullIfNeeded()
      }

      private def completeDrainedReaders(): Unit = {
        val (drained, remaining) = readers.partition(buffer.count(_) == 0)
        if (drained.nonEmpty) {
          readers = remaining
          drained.foreach { reader =>
            reader.active = false
            buffer.onCursorRemoved(reader)
          }
          drained.foreach { reader =>
            signalTerminal(reader.subscriber, None, subscribe = false, materializer.logger)
          }
          if (readers.isEmpty && !terminated) {
            shutdown(None)
            completeStage()
          }
        }
      }

      override def onUpstreamFinish(): Unit = {
        upstreamFinished = true
        if (readers.isEmpty) {
          shutdown(None)
          completeStage()
        } else completeDrainedReaders()
      }

      override def onUpstreamFailure(ex: Throwable): Unit = {
        // Like GraphInterpreterShell.tryAbort, preserve the cause without forwarding a raw protocol violation.
        val cause = ex match {
          case v: SpecViolation =>
            new IllegalStateException("Shutting down because of violation of the Reactive Streams specification.", v)
          case _ => ex
        }
        abort(cause)
        failStage(cause)
      }

      private def abort(cause: Throwable): Unit = {
        val reason = Some(cause)
        try {
          val remaining = readers
          readers = Nil
          buffer.clear()
          remaining.foreach { reader =>
            reader.active = false
            signalTerminal(reader.subscriber, reason, subscribe = false, materializer.logger)
          }
        } finally shutdown(reason)
      }

      private def shutdown(reason: Option[Throwable]): Unit = {
        terminated = true
        materializedPublisher.shutdown(reason)
      }

      override def postStop(): Unit =
        if (!terminated) abort(new AbruptStageTerminationException(this))

      setHandler(in, this)
    }

    (logic, logic.materializedPublisher)
  }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final class FanoutPublisherBridgeSubscription[T](
    override val subscriber: Subscriber[? >: T],
    requestCallback: AsyncCallback[(FanoutPublisherBridgeSubscription[T], Long)],
    cancelCallback: AsyncCallback[FanoutPublisherBridgeSubscription[T]])
    extends SubscriptionWithCursor[T] {

  override def request(elements: Long): Unit =
    requestCallback.invoke((this, elements))

  override def cancel(): Unit =
    cancelCallback.invoke(this)
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final class FanoutPublisherBridgePublisher[T](
    registerPendingSubscribers: AsyncCallback[Unit])
    extends Publisher[T] {
  import ReactiveStreamsCompliance._

  private val pendingSubscribers = new AtomicReference[Seq[Subscriber[? >: T]]](Nil)
  private val shutdownStarted = new AtomicBoolean(false)

  @volatile private var callback = registerPendingSubscribers
  @volatile private var shutdownReason: Option[Throwable] = None

  override def subscribe(subscriber: Subscriber[? >: T]): Unit = {
    requireNonNullSubscriber(subscriber)

    @tailrec def doSubscribe(): Unit = {
      val current = pendingSubscribers.get()
      if (current eq null) reportSubscribeFailure(subscriber)
      else if (pendingSubscribers.compareAndSet(current, subscriber +: current)) {
        // A concurrent shutdown may already have taken this registration.
        val cb = callback
        if (cb ne null) cb.invoke(())
      } else doSubscribe()
    }

    doSubscribe()
  }

  def takePendingSubscribers(): Seq[Subscriber[? >: T]] = {
    @tailrec def swapPendingSubscribers(): Seq[Subscriber[? >: T]] = {
      val current = pendingSubscribers.get()
      if (current eq null) Nil
      else if (pendingSubscribers.compareAndSet(current, Nil)) current.reverse
      else swapPendingSubscribers()
    }

    swapPendingSubscribers()
  }

  def shutdown(reason: Option[Throwable]): Unit =
    if (shutdownStarted.compareAndSet(false, true)) {
      shutdownReason = reason
      val pending = pendingSubscribers.getAndSet(null)
      // Close admission before releasing the only link back to the stage.
      callback = null
      pending.reverse.foreach(reportSubscribeFailure)
    }

  private[impl] def reportSubscribeFailure(subscriber: Subscriber[? >: T]): Unit =
    FanoutPublisherBridgeStage.signalTerminal(subscriber, shutdownReason, subscribe = true)
}
