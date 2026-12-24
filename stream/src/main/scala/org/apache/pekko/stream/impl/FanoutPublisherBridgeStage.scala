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

import java.util.concurrent.atomic.{ AtomicBoolean, AtomicLong, AtomicReference }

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

  // Positive signals are demand, zero is cancellation and -1 is invalid demand.
  final val NoSignal = -2L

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
      // A finished upstream may still have lagging readers. Stop only once they have left or drained.
      private var upstreamFinished = false
      private var terminated = false

      private val signalCallback = getAsyncCallback[S] { reader =>
        if (reader.active) {
          val n = reader.takeSignal()
          if (n > 0) {
            val total = reader.totalDemand + n
            reader.totalDemand = if (total < 0) Long.MaxValue else total
            while (reader.active && reader.totalDemand > 0 && buffer.count(reader) > 0)
              dispatchNext(reader)
            if (reader.active && upstreamFinished && buffer.count(reader) == 0) {
              reader.stopSignals()
              try signalTerminal(reader.subscriber, None, subscribe = false, materializer.logger)
              finally remove(reader)
            }
            tryPullIfNeeded()
          } else if (n != NoSignal) {
            if (n == 0) remove(reader)
            else {
              try rejectDueToNonPositiveDemand(reader.subscriber)
              catch { case ex: SpecViolation => reportViolation(ex, materializer.logger) }
              finally remove(reader)
            }
            tryPullIfNeeded()
          }
        }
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
            existing.stopSignals()
            try rejectDuplicateSubscriber(existing.subscriber)
            catch { case ex: SpecViolation => reportViolation(ex, materializer.logger) }
            finally remove(existing, checkEmpty = false)
          case None =>
            if (!everSubscribed) {
              everSubscribed = true
              if (timeoutMode != NoopTermination) cancelTimer(SubscriptionTimerKey)
            }
            val reader = new FanoutPublisherBridgeSubscription[T](subscriber, signalCallback)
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
          reader.deactivate()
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

      private def canPull: Boolean =
        !terminated && !upstreamFinished && !hasBeenPulled(in) && !isClosed(in) && buffer.maxAvailable > 0

      private def tryPullIfNeeded(): Unit =
        if (canPull && readers.exists(_.totalDemand > 0)) pull(in)

      override def onPush(): Unit = {
        // A pull issued before a cancellation can still arrive. Keep it for lagging readers.
        if (!buffer.write(grab(in))) throw new IllegalStateException("Output buffer overflow")
        // Iterate the original list: a failed callback can remove its own reader.
        var remaining = readers
        var more = false
        while (remaining.nonEmpty) {
          val reader = remaining.head
          if (reader.totalDemand > 0) {
            dispatchNext(reader)
            if (reader.active && reader.totalDemand > 0) more = true
          }
          remaining = remaining.tail
        }
        if (more && canPull) pull(in)
      }

      private def completeDrainedReaders(): Unit = {
        val (drained, remaining) = readers.partition(buffer.count(_) == 0)
        if (drained.nonEmpty) {
          readers = remaining
          drained.foreach { reader =>
            reader.deactivate()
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
            reader.deactivate()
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

  // Keep the 2.0 constructor and its per-call callback contract. The stage supplies
  // one callback for every kind of signal, without allocating a tuple or boxing demand.
  private[impl] def this(
      subscriber: Subscriber[? >: T],
      signalCallback: AsyncCallback[FanoutPublisherBridgeSubscription[T]]) =
    this(subscriber, null, signalCallback)

  // The sign bit seals the subscription to new calls. Low bits are undelivered demand.
  private val pending = new AtomicLong
  @volatile private var invalidDemand = false

  private def wakeUp(): Unit = cancelCallback.invoke(this)

  override def request(elements: Long): Unit =
    if (requestCallback ne null) requestCallback.invoke((this, elements))
    else if (elements > 0) addDemand(elements)
    else close(invalid = true)

  @tailrec private def addDemand(elements: Long): Unit = {
    val current = pending.get()
    if (current >= 0 && current != Long.MaxValue) {
      val sum = current + elements
      if (!pending.compareAndSet(current, if (sum < 0) Long.MaxValue else sum)) addDemand(elements)
      else if (current == 0) wakeUp()
    }
  }

  override def cancel(): Unit =
    if (requestCallback ne null) cancelCallback.invoke(this)
    else close(invalid = false)

  @tailrec private def close(invalid: Boolean): Unit = {
    val current = pending.get()
    if (current >= 0) {
      if (!pending.compareAndSet(current, current | Long.MinValue)) close(invalid)
      else {
        // First close wins. Always send a separate wakeup, even with demand pending.
        if (invalid) invalidDemand = true
        wakeUp()
      }
    }
  }

  // While active, there is one wakeup per nonempty batch plus one for closure.
  // Drain positive demand first. A new request joins the batch or sees zero and
  // schedules the next one. Never clear the sign bit or revive a closed subscription.
  @tailrec private[impl] final def takeSignal(): Long = {
    val current = pending.get()
    val demand = current & Long.MaxValue
    if (demand == 0) {
      // An empty wakeup on an open subscription is not a cancellation.
      if (current == 0) FanoutPublisherBridgeStage.NoSignal
      else if (invalidDemand) -1L else 0L
    } else if (pending.compareAndSet(current, current & Long.MinValue)) demand
    else takeSignal()
  }

  private[impl] def stopSignals(): Unit = pending.set(Long.MinValue)

  private[impl] def deactivate(): Unit = {
    stopSignals()
    active = false
  }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final class FanoutPublisherBridgePublisher[T](
    registerPendingSubscribers: AsyncCallback[Unit])
    extends Publisher[T] {
  import ReactiveStreamsCompliance._

  private val pendingSubscribers = new AtomicReference[List[Subscriber[? >: T]]](Nil)
  private val shutdownStarted = new AtomicBoolean(false)

  @volatile private var callback = registerPendingSubscribers
  @volatile private var shutdownReason: Option[Throwable] = None

  override def subscribe(subscriber: Subscriber[? >: T]): Unit = {
    requireNonNullSubscriber(subscriber)

    @tailrec def doSubscribe(): Unit = {
      val current = pendingSubscribers.get()
      if (current eq null) reportSubscribeFailure(subscriber)
      else if (pendingSubscribers.compareAndSet(current, subscriber :: current)) {
        // The first subscriber owns the wakeup until the stage takes this whole batch.
        if (current.isEmpty) {
          val cb = callback // A concurrent shutdown may already have taken the batch.
          if (cb ne null) cb.invoke(())
        }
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
