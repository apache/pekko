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

package org.apache.pekko.stream.impl.fusing

import java.util.Collections
import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec
import scala.collection.immutable
import scala.concurrent.Future
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.stream.ActorAttributes.StreamSubscriptionTimeout
import pekko.stream.ActorAttributes.SupervisionStrategy
import pekko.stream.Attributes.SourceLocation
import pekko.stream._
import pekko.stream.impl.ActorSubscriberMessage
import pekko.stream.impl.ActorSubscriberMessage.OnError
import pekko.stream.impl.Stages.DefaultAttributes
import pekko.stream.impl.SubscriptionTimeoutException
import pekko.stream.impl.TraversalBuilder
import pekko.stream.impl.fusing.GraphStages.{ FutureSource, RepeatSource, SingleSource }
import pekko.stream.impl.fusing.InflightSources._
import pekko.stream.impl.{ Buffer => BufferImpl, FailedSource, JavaStreamSource }
import pekko.stream.scaladsl._
import pekko.stream.stage._
import pekko.util.OptionVal

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final class FlattenMerge[T, M](val breadth: Int)
    extends GraphStage[FlowShape[Graph[SourceShape[T], M], T]] {
  require(breadth >= 1, "breadth should >= 1")
  private val in = Inlet[Graph[SourceShape[T], M]]("flatten.in")
  private val out = Outlet[T]("flatten.out")

  override def initialAttributes = DefaultAttributes.flattenMerge
  override val shape = FlowShape(in, out)

  override def createLogic(enclosingAttributes: Attributes) =
    new GraphStageLogic(shape) with OutHandler with InHandler {
      private val enclosingDecider = InflightSources.enclosingDecider(enclosingAttributes)
      var sources = Set.empty[SubSinkInlet[T]]
      var pendingSingleSources = 0
      var pendingInflightSources = 0
      def activeSources = sources.size + pendingSingleSources + pendingInflightSources

      // To be able to optimize for value-presented sources without materializing them, the queue may hold
      // SubSinkInlet[T], SingleSource, or InflightSource[T]
      var queue: BufferImpl[AnyRef] = _

      override def preStart(): Unit = queue = BufferImpl(breadth, enclosingAttributes)

      private val invokeCb: InflightSource[T] => Unit =
        getAsyncCallback[InflightSource[T]](inflightFutureCompleted).invoke

      private def inflightFutureCompleted(source: InflightSource[T]): Unit = {
        if (source.hasFailed) {
          failStage(source.failure.get)
        } else if (source.hasNext) {
          if (isAvailable(out) && queue.isEmpty) {
            push(out, source.next())
            removeSource(source)
          } else {
            queue.enqueue(source)
          }
        } else {
          removeSource(source)
        }
      }

      def pushOut(): Unit = {
        queue.dequeue() match {
          case src: SubSinkInlet[T] @unchecked =>
            push(out, src.grab())
            if (!src.isClosed) src.pull()
            else removeSource(src)
          case single: SingleSource[T] @unchecked =>
            push(out, single.elem)
            removeSource(single)
          case supervised: InflightSupervisedIteratorSource[T] @unchecked if !supervised.hasNext =>
            // Supervision skipped all the elements that were left, so serve the demand from the next source.
            removeSource(supervised)
            if (queue.nonEmpty && isAvailable(out)) pushOut()
          case inflight: InflightSource[T] @unchecked =>
            push(out, inflight.next())
            if (inflight.isClosed) removeSource(inflight)
            else queue.enqueue(inflight)
          case other =>
            throw new IllegalStateException(s"Unexpected source type in queue: '${other.getClass}'")
        }
      }

      override def onPush(): Unit = {
        val source = grab(in)
        addSource(source)
        if (activeSources < breadth) tryPull(in)
      }

      override def onUpstreamFinish(): Unit = if (activeSources == 0) completeStage()
      override def onPull(): Unit = {
        pull(in)
        setHandler(out,
          new OutHandler {
            override def onPull(): Unit = {
              // could be unavailable due to async input having been executed before this notification
              if (queue.nonEmpty && isAvailable(out)) pushOut()
            }
          })
      }

      setHandlers(in, out, this)

      def addSource(source: Graph[SourceShape[T], M]): Unit = {
        // If it's a value-presented source (or wrapped such) we can avoid substream materialization.
        TraversalBuilder.getValuePresentedSource(source) match {
          case OptionVal.Some(graph) =>
            graph match {
              case single: SingleSource[T] @unchecked       => addSingleSource(single)
              case futureSource: FutureSource[T] @unchecked =>
                val future = futureSource.future
                future.value match {
                  case Some(elem) => addCompletedFutureElem(elem)
                  case None       => addPendingFutureElem(future)
                }
              case iterable: IterableSource[T] @unchecked =>
                addInflightIteratorSource(
                  InflightSources.iteratorSource(source, () => iterable.elements.iterator, enclosingDecider))
              case iterator: IteratorSource[T] @unchecked =>
                addInflightIteratorSource(
                  InflightSources.iteratorSource(source, iterator.createIterator, enclosingDecider))
              case range: RangeSource[T] @unchecked                         => addInflightRangeSource(range.range)
              case repeat: RepeatSource[T] @unchecked                       => addInflightRepeatSource(repeat.elem)
              case javaStream: JavaStreamSource[T, ?] @unchecked            => addInflightJavaStreamSource(javaStream)
              case failed: FailedSource[T] @unchecked                       => addCompletedFutureElem(Failure(failed.failure))
              case maybeEmpty if TraversalBuilder.isEmptySource(maybeEmpty) => // Empty source is discarded
              case _                                                        => attachAndMaterializeSource(source)
            }
          case _ => attachAndMaterializeSource(source)
        }
      }

      private def addSingleSource(single: SingleSource[T]): Unit = {
        if (isAvailable(out) && queue.isEmpty) {
          push(out, single.elem)
        } else {
          queue.enqueue(single)
          pendingSingleSources += 1
        }
      }

      private def addInflightSource(inflight: InflightSource[T]): Unit = {
        if (isAvailable(out) && queue.isEmpty) {
          push(out, inflight.next())
          if (!inflight.isClosed) {
            queue.enqueue(inflight)
            pendingInflightSources += 1
          }
        } else {
          queue.enqueue(inflight)
          pendingInflightSources += 1
        }
      }

      private def addInflightIteratorSource(inflight: InflightSource[T]): Unit =
        // Before an immediate push, also check that supervision does not skip everything that is left.
        if (!inflight.isClosed && (!isAvailable(out) || queue.nonEmpty || inflight.hasNext)) addInflightSource(inflight)

      private def addInflightRangeSource(range: immutable.Range): Unit =
        if (range.nonEmpty) addInflightSource(new InflightRangeSource[T](range))

      private def addInflightRepeatSource(elem: T): Unit =
        addInflightSource(new InflightRepeatSource[T](elem))

      private def addInflightJavaStreamSource(javaStream: JavaStreamSource[T, ?]): Unit = {
        val inflight = new InflightJavaStreamSource[T](javaStream.open)
        if (inflight.hasNext) addInflightSource(inflight)
      }

      private def addCompletedFutureElem(elem: Try[T]): Unit = elem match {
        // DO NOT CHANGE
        // WHY: GraphStages.FutureSource treats Success(null) as completion-without-element
        // (see FutureSource.handle: `case Success(null) => completeStage()`). The fast path
        // here MUST mirror that — pushing null would violate Reactive Streams' no-null rule
        // and diverge from the materialized FutureSource behaviour.
        // How to apply: keep this branch in sync with FutureSource semantics; if FutureSource
        // ever changes how it treats Success(null), update here too.
        case Success(null)  => // empty inner source: discard, slot is freed by caller
        case Success(value) =>
          if (isAvailable(out) && queue.isEmpty) {
            push(out, value)
          } else {
            queue.enqueue(new InflightCompletedFutureSource[T](elem))
            pendingInflightSources += 1
          }
        case Failure(ex) => failStage(ex)
      }

      private def addPendingFutureElem(future: Future[T]): Unit = {
        val inflightSource = new InflightPendingFutureSource[T](invokeCb)
        future.onComplete(inflightSource)(scala.concurrent.ExecutionContext.parasitic)
        // Future is not yet ready; occupy a breadth slot until completion
        pendingInflightSources += 1
      }

      private def attachAndMaterializeSource(source: Graph[SourceShape[T], M]): Unit = {
        val sinkIn = new SubSinkInlet[T]("FlattenMergeSink")
        sinkIn.setHandler(new InHandler {
          override def onPush(): Unit = {
            if (isAvailable(out)) {
              push(out, sinkIn.grab())
              sinkIn.pull()
            } else {
              queue.enqueue(sinkIn)
            }
          }
          override def onUpstreamFinish(): Unit = if (!sinkIn.isAvailable) removeSource(sinkIn)
        })
        sinkIn.pull()
        sources += sinkIn
        val graph = Source.fromGraph(source).to(sinkIn.sink)
        interpreter.subFusingMaterializer.materialize(graph, defaultAttributes = enclosingAttributes)
      }

      def removeSource(src: AnyRef): Unit = {
        val pullSuppressed = activeSources == breadth
        src match {
          case sub: SubSinkInlet[T] @unchecked =>
            sources -= sub
          case _: SingleSource[?] =>
            pendingSingleSources -= 1
          case _: InflightSource[?] =>
            pendingInflightSources -= 1
          case other => throw new IllegalArgumentException(s"Unexpected source type: '${other.getClass}'")
        }
        if (pullSuppressed) tryPull(in)
        if (activeSources == 0 && isClosed(in)) completeStage()
      }

      override def postStop(): Unit = {
        sources.foreach(_.cancel())
        // Cancel any queued inflight sources so close-sensitive resources (e.g. JavaStream
        // backed by IO) are released even if downstream cancels mid-flight.
        while (queue.nonEmpty) {
          queue.dequeue() match {
            case inflight: InflightSource[T] @unchecked =>
              inflight.cancel(SubscriptionWithCancelException.NoMoreElementsNeeded)
            case _ => // SubSinkInlet already cancelled above; SingleSource needs no cleanup
          }
        }
      }

    }

  override def toString: String = s"FlattenMerge($breadth)"
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final class PrefixAndTail[T](val n: Int)
    extends GraphStage[FlowShape[T, (Seq[T], Source[T, NotUsed])]] {
  val in: Inlet[T] = Inlet("PrefixAndTail.in")
  val out: Outlet[(Seq[T], Source[T, NotUsed])] = Outlet("PrefixAndTail.out")
  override val shape: FlowShape[T, (Seq[T], Source[T, NotUsed])] = FlowShape(in, out)

  override def initialAttributes = DefaultAttributes.prefixAndTail

  private final class PrefixAndTailLogic(_shape: Shape, inheritedAttributes: Attributes)
      extends TimerGraphStageLogic(_shape)
      with OutHandler
      with InHandler {

    private var left = if (n < 0) 0 else n
    private var builder = Vector.newBuilder[T]
    builder.sizeHint(left)

    private var tailSource: SubSourceOutlet[T] = null

    private val SubscriptionTimer = "SubstreamSubscriptionTimer"

    override protected def onTimer(timerKey: Any): Unit = {
      val materializer = interpreter.materializer
      val StreamSubscriptionTimeout(timeout, mode) =
        inheritedAttributes.mandatoryAttribute[ActorAttributes.StreamSubscriptionTimeout]

      mode match {
        case StreamSubscriptionTimeoutTerminationMode.CancelTermination =>
          tailSource.timeout(timeout)
          if (tailSource.isClosed) completeStage()
        case StreamSubscriptionTimeoutTerminationMode.NoopTermination =>
        // do nothing
        case StreamSubscriptionTimeoutTerminationMode.WarnTermination =>
          materializer.logger.warning(
            "Substream subscription timeout triggered after {} in prefixAndTail({}).",
            timeout,
            n)
      }
    }

    private def prefixComplete = builder eq null

    private def subHandler = new OutHandler {
      override def onPull(): Unit = {
        setKeepGoing(false)
        cancelTimer(SubscriptionTimer)
        pull(in)
        tailSource.setHandler(() => pull(in))
      }
    }

    private def openSubstream(): Source[T, NotUsed] = {
      val timeout = inheritedAttributes.mandatoryAttribute[ActorAttributes.StreamSubscriptionTimeout].timeout
      tailSource = new SubSourceOutlet[T]("TailSource")
      tailSource.setHandler(subHandler)
      setKeepGoing(true)
      scheduleOnce(SubscriptionTimer, timeout)
      builder = null
      Source.fromGraph(tailSource.source)
    }

    override def onPush(): Unit = {
      if (prefixComplete) {
        tailSource.push(grab(in))
      } else {
        builder += grab(in)
        left -= 1
        if (left == 0) {
          push(out, (builder.result(), openSubstream()))
          complete(out)
        } else pull(in)
      }
    }
    override def onPull(): Unit = {
      if (left == 0) {
        push(out, (Nil, openSubstream()))
        complete(out)
      } else pull(in)
    }

    override def onUpstreamFinish(): Unit = {
      if (!prefixComplete) {
        // This handles the unpulled out case as well
        val prefix = builder.result();
        builder = null // free for GC
        emit(out, (prefix, Source.empty), () => completeStage())
      } else {
        if (!tailSource.isClosed) tailSource.complete()
        completeStage()
      }
    }

    override def onUpstreamFailure(ex: Throwable): Unit = {
      if (prefixComplete) {
        if (!tailSource.isClosed) tailSource.fail(ex)
        completeStage()
      } else failStage(ex)
    }

    override def onDownstreamFinish(cause: Throwable): Unit = {
      if (!prefixComplete) cancelStage(cause)
      // Otherwise substream is open, ignore
    }

    setHandlers(in, out, this)
  }

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new PrefixAndTailLogic(shape, inheritedAttributes)

  override def toString: String = s"PrefixAndTail($n)"
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final class GroupBy[T, K](
    val maxSubstreams: Int,
    val keyFor: T => K,
    val allowClosedSubstreamRecreation: Boolean = false)
    extends GraphStage[FlowShape[T, Source[T, NotUsed]]] {
  val in: Inlet[T] = Inlet("GroupBy.in")
  val out: Outlet[Source[T, NotUsed]] = Outlet("GroupBy.out")
  override val shape: FlowShape[T, Source[T, NotUsed]] = FlowShape(in, out)
  override def initialAttributes = DefaultAttributes.groupBy

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new TimerGraphStageLogic(shape) with OutHandler with InHandler {
      parent =>
      lazy val decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider
      private val activeSubstreamsMap = new java.util.HashMap[Any, SubstreamSource]()
      private val closedSubstreams =
        if (allowClosedSubstreamRecreation) Collections.emptySet[Any]
        else new java.util.HashSet[Any]()
      private val timeout: FiniteDuration =
        inheritedAttributes.mandatoryAttribute[ActorAttributes.StreamSubscriptionTimeout].timeout
      private var substreamWaitingToBePushed: Option[SubstreamSource] = None
      private var nextElementOwner: SubstreamSource = _
      private var nextElementValue: T = null.asInstanceOf[T]
      private var _nextId = 0
      // Only a group that is still accepting upstream elements holds the parent open.
      private var firstPushCounter: Int = 0
      private var lastCancellation: Throwable = SubscriptionWithCancelException.NoMoreElementsNeeded
      // More than one substream can have demand while there is a single upstream pull in flight.
      private var waitingSubstreamPulls = 0

      private val tooManySubstreamsOpenException = new TooManySubstreamsOpenException

      private def nextId(): Long = { _nextId += 1; _nextId }

      private def hasNextElement = nextElementOwner ne null

      private def clearNextElement(): Unit = {
        nextElementOwner = null
        nextElementValue = null.asInstanceOf[T]
      }

      private def tryCompleteAll(): Boolean =
        if (activeSubstreamsMap.isEmpty || (!hasNextElement && firstPushCounter == 0)) {
          for (value <- activeSubstreamsMap.values().asScala if !value.isClosed) value.complete()
          completeStage()
          true
        } else false

      private def tryCancel(cause: Throwable): Boolean =
        if (activeSubstreamsMap.isEmpty) {
          cancelStage(cause)
          true
        } else false

      private def fail(ex: Throwable): Unit = {
        for (value <- activeSubstreamsMap.values().asScala) value.fail(ex)
        failStage(ex)
      }

      private def needToPull: Boolean =
        !(hasBeenPulled(in) || isClosed(in) || hasNextElement || substreamWaitingToBePushed.nonEmpty)

      private def pullIfNeeded(): Unit =
        if ((isAvailable(out) || waitingSubstreamPulls > 0) && needToPull) pull(in)

      private def publishSubstream(substream: SubstreamSource): Unit = {
        push(out, Source.fromGraph(substream.source))
        scheduleOnce(substream.key, timeout)
        substreamWaitingToBePushed = None
        pullIfNeeded()
      }

      override def onPull(): Unit = {
        substreamWaitingToBePushed match {
          case Some(substreamSource) => publishSubstream(substreamSource)
          case None                  =>
            if (hasNextElement) {
              if (nextElementOwner.isAvailable) {
                nextElementOwner.pushAwaited(nextElementValue)
                clearNextElement()
                pullIfNeeded()
              }
            } else pullIfNeeded()
        }
      }

      override def onUpstreamFailure(ex: Throwable): Unit = fail(ex)

      override def onUpstreamFinish(): Unit =
        if (!tryCompleteAll()) {
          val groups = activeSubstreamsMap.values().iterator()
          while (groups.hasNext) {
            if (groups.next().completeIfDrained()) groups.remove()
          }
          if (!tryCompleteAll()) setKeepGoing(true)
        }

      override def onDownstreamFinish(cause: Throwable): Unit = {
        lastCancellation = cause
        // A group that was never emitted can no longer be consumed.
        val hadWaitingSubstream = substreamWaitingToBePushed.isDefined
        substreamWaitingToBePushed.foreach { waiting =>
          waiting.complete()
          activeSubstreamsMap.remove(waiting.key)
          firstPushCounter -= 1
        }
        substreamWaitingToBePushed = None

        if (isClosed(in)) {
          if (!tryCompleteAll()) setKeepGoing(true)
        } else if (!tryCancel(cause)) {
          // Keep the emitted groups alive until they drain or cancel.
          setKeepGoing(true)
          // The waiting group may have blocked an already outstanding substream demand.
          if (hadWaitingSubstream) pullIfNeeded()
        }
      }

      override def onPush(): Unit =
        try {
          val elem = grab(in)
          val key = keyFor(elem)
          require(key != null, "Key cannot be null")
          val substreamSource = activeSubstreamsMap.get(key)
          if (substreamSource ne null) {
            if (substreamSource.isAvailable) {
              substreamSource.pushAwaited(elem)
              pullIfNeeded()
            } else {
              nextElementOwner = substreamSource
              nextElementValue = elem
            }
          } else if (isClosed(out)) {
            // Only existing substreams can still request data.
            pullIfNeeded()
          } else if (closedSubstreams.contains(key)) {
            // Skip an element for a substream that cannot be reopened.
            pull(in)
          } else if (activeSubstreamsMap.size + closedSubstreams.size == maxSubstreams) {
            throw tooManySubstreamsOpenException
          } else runSubstream(key, elem)
        } catch {
          case NonFatal(ex) =>
            decider(ex) match {
              case Supervision.Stop                         => fail(ex)
              case Supervision.Resume | Supervision.Restart =>
                if (isClosed(out)) pullIfNeeded()
                else if (!hasBeenPulled(in)) pull(in)
            }
        }

      private def runSubstream(key: K, value: T): Unit = {
        val substreamSource = new SubstreamSource("GroupBySource " + nextId(), key, value)
        activeSubstreamsMap.put(key, substreamSource)
        firstPushCounter += 1
        if (isAvailable(out)) publishSubstream(substreamSource)
        else substreamWaitingToBePushed = Some(substreamSource)
      }

      override protected def onTimer(timerKey: Any): Unit = {
        val substreamSource = activeSubstreamsMap.get(timerKey)
        if (substreamSource ne null) {
          val hadParked = substreamSource.hasNextForSubSource
          substreamSource.retireWithBuffered()
          if (!allowClosedSubstreamRecreation) {
            closedSubstreams.add(timerKey)
          }
          activeSubstreamsMap.remove(timerKey)
          if (isClosed(in)) tryCompleteAll()
          else if (isClosed(out)) {
            if (!tryCancel(lastCancellation) && hadParked) pullIfNeeded()
          } else if (hadParked) pullIfNeeded()
        }
      }

      setHandlers(in, out, this)

      private class SubstreamSource(name: String, val key: K, var firstElement: T)
          extends SubSourceOutlet[T](name)
          with OutHandler {
        private var awaitingElement = false
        private var tracksDemand = true

        def firstPush(): Boolean = firstElement != null
        def hasNextForSubSource = nextElementOwner eq this

        private def clearDemand(): Unit =
          if (awaitingElement) {
            awaitingElement = false
            waitingSubstreamPulls -= 1
          }

        def pushAwaited(elem: T): Unit = {
          clearDemand()
          push(elem)
        }

        def completeIfDrained(): Boolean =
          if (!firstPush() && !hasNextForSubSource) {
            stopTrackingDemand()
            cancelTimer(key)
            complete()
            true
          } else false

        // Hand any already-accepted elements directly to SubSource on retirement so late demand
        // drains them independently without keeping GroupBy alive or blocking peer substreams.
        def retireWithBuffered(): Unit = {
          if (firstPush()) firstPushCounter -= 1
          stopTrackingDemand()
          val parked =
            if (hasNextForSubSource) {
              val elem = nextElementValue
              clearNextElement()
              elem :: Nil
            } else Nil
          val remaining =
            if (firstPush()) {
              val first = firstElement
              firstElement = null.asInstanceOf[T]
              first :: parked
            } else parked
          if (remaining.nonEmpty) {
            source.asInstanceOf[SubSource[T]].completeWithBuffered(remaining)
          }
          complete()
        }

        def stopTrackingDemand(): Unit = {
          clearDemand()
          tracksDemand = false
        }

        private def completeSubStream(): Unit = {
          complete()
          if (tracksDemand) {
            stopTrackingDemand()
            cancelTimer(key)
            activeSubstreamsMap.remove(key)
            if (!allowClosedSubstreamRecreation) {
              closedSubstreams.add(key)
            }
          }
        }

        private def tryCompleteHandler(): Unit = {
          if (parent.isClosed(in) && !hasNextForSubSource) {
            completeSubStream()
            tryCompleteAll()
          }
        }

        override def onPull(): Unit = {
          if (tracksDemand) cancelTimer(key)
          if (firstPush()) {
            if (tracksDemand) firstPushCounter -= 1
            push(firstElement)
            firstElement = null.asInstanceOf[T]
          } else if (hasNextForSubSource) {
            push(nextElementValue)
            clearNextElement()
            pullIfNeeded()
          } else if (tracksDemand) {
            awaitingElement = true
            waitingSubstreamPulls += 1
            pullIfNeeded()
          } else completeSubStream()

          tryCompleteHandler()
        }

        override def onDownstreamFinish(cause: Throwable): Unit = {
          if (hasNextForSubSource) clearNextElement()
          if (tracksDemand) {
            lastCancellation = cause
            if (firstPush()) firstPushCounter -= 1
          }
          completeSubStream()
          val masterClosed = parent.isClosed(out)
          if (parent.isClosed(in)) tryCompleteAll()
          else if (!masterClosed || !tryCancel(cause)) pullIfNeeded()
        }

        setHandler(this)
      }
    }

  override def toString: String = "GroupBy"

}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] object Split {
  sealed abstract class SplitDecision

  /** Splits before the current element. The current element will be the first element in the new substream. */
  case object SplitBefore extends SplitDecision

  /** Splits after the current element. The current element will be the last element in the current substream. */
  case object SplitAfter extends SplitDecision

  def when[T](p: T => Boolean): Graph[FlowShape[T, Source[T, NotUsed]], NotUsed] = {
    new Split(Split.SplitBefore, p)
  }

  def after[T](p: T => Boolean): Graph[FlowShape[T, Source[T, NotUsed]], NotUsed] =
    new Split(Split.SplitAfter, p)
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final class Split[T](val decision: Split.SplitDecision, val p: T => Boolean)
    extends GraphStage[FlowShape[T, Source[T, NotUsed]]] {

  val in: Inlet[T] = Inlet("Split.in")
  val out: Outlet[Source[T, NotUsed]] = Outlet("Split.out")

  override val shape: FlowShape[T, Source[T, NotUsed]] = FlowShape(in, out)

  override def initialAttributes: Attributes = DefaultAttributes.split and SourceLocation.forLambda(p)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new TimerGraphStageLogic(shape) with InHandler with OutHandler { parent =>
      import Split._

      private val SubscriptionTimer = "SubstreamSubscriptionTimer"

      private lazy val decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

      private val timeout: FiniteDuration =
        inheritedAttributes.mandatoryAttribute[ActorAttributes.StreamSubscriptionTimeout].timeout
      private var substreamSource: SubSourceOutlet[T] = null
      private var substreamWaitingToBePushed = false
      private var substreamCancelled = false

      def propagateSubstreamCancel(ex: Throwable): Boolean =
        decider(ex) match {
          case Supervision.Stop    => true
          case Supervision.Resume  => false
          case Supervision.Restart => false
        }

      override def onPull(): Unit = {
        if (substreamSource eq null) {
          if (!hasBeenPulled(in)) pull(in)
        } else if (substreamWaitingToBePushed) pushSubstreamSource()
      }

      override def onDownstreamFinish(cause: Throwable): Unit = {
        // If the substream is already cancelled or it has not been handed out, we can go away
        if ((substreamSource eq null) || substreamWaitingToBePushed || substreamCancelled) cancelStage(cause)
      }

      override def onPush(): Unit = {
        val elem = grab(in)
        val splitHere =
          try decision == SplitAfter && p(elem)
          catch {
            case NonFatal(ex) if decider(ex) == Supervision.Resume =>
              // No substream has started for this element. Retry in the parent handler.
              pull(in)
              return
          }

        if (splitHere) push(out, Source.single(elem))
        else {
          val handler = new SubstreamHandler
          handler.firstElem = elem
          handOver(handler)
        }
      }

      override def onUpstreamFinish(): Unit = completeStage()

      // initial input handler
      setHandlers(in, out, this)

      private def handOver(handler: SubstreamHandler): Unit = {
        if (isClosed(out)) completeStage()
        else {
          substreamSource = new SubSourceOutlet[T]("SplitSource")
          substreamSource.setHandler(handler)
          substreamCancelled = false
          setHandler(in, handler)
          setKeepGoing(enabled = handler.hasInitialElement)

          if (isAvailable(out)) pushSubstreamSource()
          else substreamWaitingToBePushed = true
        }
      }

      private def pushSubstreamSource(): Unit = {
        push(out, Source.fromGraph(substreamSource.source))
        scheduleOnce(SubscriptionTimer, timeout)
        substreamWaitingToBePushed = false
      }

      override protected def onTimer(timerKey: Any): Unit = substreamSource.timeout(timeout)

      private class SubstreamHandler extends InHandler with OutHandler {

        var firstElem: T = null.asInstanceOf[T]

        def hasInitialElement: Boolean = firstElem.asInstanceOf[AnyRef] ne null
        private var willCompleteAfterInitialElement = false

        // Substreams are always assumed to be pushable position when we enter this method
        private def closeThis(handler: SubstreamHandler, currentElem: T): Unit = {
          decision match {
            case SplitAfter =>
              if (!substreamCancelled) {
                substreamSource.push(currentElem)
                substreamSource.complete()
              }
            case SplitBefore =>
              handler.firstElem = currentElem
              if (!substreamCancelled) substreamSource.complete()
          }
        }

        override def onPull(): Unit = {
          cancelTimer(SubscriptionTimer)
          if (hasInitialElement) {
            substreamSource.push(firstElem)
            firstElem = null.asInstanceOf[T]
            setKeepGoing(false)
            if (willCompleteAfterInitialElement) {
              substreamSource.complete()
              completeStage()
            }
          } else pull(in)
        }

        override def onDownstreamFinish(cause: Throwable): Unit = {
          // This child cannot request its first element once it has cancelled.
          cancelTimer(SubscriptionTimer)
          if (hasInitialElement) {
            firstElem = null.asInstanceOf[T]
            setKeepGoing(false)
          }
          substreamCancelled = true
          if (isClosed(in) || propagateSubstreamCancel(cause)) {
            cancelStage(cause)
          } else {
            // Start draining
            if (!hasBeenPulled(in)) pull(in)
          }
        }

        override def onPush(): Unit = {
          val elem = grab(in)
          try {
            if (p(elem)) {
              val handler = new SubstreamHandler
              closeThis(handler, elem)
              if (decision == SplitBefore) handOver(handler)
              else {
                substreamSource = null
                setHandler(in, parent)
                if (isClosed(out)) completeStage()
                else if (isAvailable(out)) pull(in)
              }
            } else {
              // Drain into the void
              if (substreamCancelled) pull(in)
              else substreamSource.push(elem)
            }
          } catch {
            case NonFatal(ex) =>
              decider(ex) match {
                case Supervision.Resume  => pull(in)
                case Supervision.Stop    => onUpstreamFailure(ex)
                case Supervision.Restart => onUpstreamFailure(ex) // TODO implement restart?
              }
          }
        }

        override def onUpstreamFinish(): Unit =
          if (hasInitialElement) willCompleteAfterInitialElement = true
          else {
            if (!substreamCancelled) substreamSource.complete()
            completeStage()
          }

        override def onUpstreamFailure(ex: Throwable): Unit = {
          substreamSource.fail(ex)
          failStage(ex)
        }

      }
    }
  override def toString: String = "Split"

}

/**
 * INTERNAL API
 */
@InternalApi private[stream] object SubSink {
  sealed trait State

  /** Not yet materialized and no command has been scheduled */
  case object Uninitialized extends State

  /** A command was scheduled before materialization */
  sealed abstract class CommandScheduledBeforeMaterialization(val command: Command) extends State

  // preallocated instances for both commands
  /** A RequestOne command was scheduled before materialization */
  case object RequestOneScheduledBeforeMaterialization extends CommandScheduledBeforeMaterialization(RequestOne)

  /** A Cancel command was scheduled before materialization */
  case class CancelScheduledBeforeMaterialization(cause: Throwable)
      extends CommandScheduledBeforeMaterialization(Cancel(cause))

  /** Steady state: sink has been materialized, commands can be delivered through the callback */
  // Represented in unwrapped form as AsyncCallback[Command] directly to prevent a level of indirection
  // case class Materialized(callback: AsyncCallback[Command]) extends State

  sealed trait Command
  case object RequestOne extends Command
  case class Cancel(cause: Throwable) extends Command
}

/**
 * INTERNAL API
 */
@InternalApi private[stream] final class SubSink[T](name: String, externalCallback: ActorSubscriberMessage => Unit)
    extends GraphStage[SinkShape[T]] {
  import SubSink._

  private val in = Inlet[T](s"SubSink($name).in")

  override def initialAttributes = Attributes.name(s"SubSink($name)")
  override val shape = SinkShape(in)

  private val status = new AtomicReference[/* State */ AnyRef](Uninitialized)

  def pullSubstream(): Unit = dispatchCommand(RequestOneScheduledBeforeMaterialization)
  def cancelSubstream(): Unit = cancelSubstream(SubscriptionWithCancelException.NoMoreElementsNeeded)
  def cancelSubstream(cause: Throwable): Unit = dispatchCommand(CancelScheduledBeforeMaterialization(cause))

  @tailrec
  private def dispatchCommand(newState: CommandScheduledBeforeMaterialization): Unit =
    status.get match {
      case /* Materialized */ callback: AsyncCallback[Command @unchecked] => callback.invoke(newState.command)
      case Uninitialized                                                  =>
        if (!status.compareAndSet(Uninitialized, newState))
          dispatchCommand(newState) // changed to materialized in the meantime

      case RequestOneScheduledBeforeMaterialization if newState.isInstanceOf[CancelScheduledBeforeMaterialization] =>
        // cancellation is allowed to replace pull
        if (!status.compareAndSet(RequestOneScheduledBeforeMaterialization, newState))
          dispatchCommand(newState)

      case _: CancelScheduledBeforeMaterialization if newState.isInstanceOf[CancelScheduledBeforeMaterialization] =>
      // already cancelled, just ignore the new cancel and keep the old cause

      case cmd: CommandScheduledBeforeMaterialization =>
        throw new IllegalStateException(
          s"${newState.command} on subsink($name) is illegal when ${cmd.command} is still pending")

      case _ => throw new RuntimeException() // won't happen, compiler exhaustiveness check pleaser
    }

  override def createLogic(attr: Attributes) = new GraphStageLogic(shape) with InHandler {
    // check for previous materialization eagerly so we fail with a more useful stacktrace
    private val materializationException: OptionVal[IllegalStateException] =
      if (status.get.isInstanceOf[AsyncCallback[?]])
        OptionVal.Some(createMaterializedTwiceException())
      else
        OptionVal.None

    setHandler(in, this)

    override def onPush(): Unit = externalCallback(ActorSubscriberMessage.OnNext(grab(in)))
    override def onUpstreamFinish(): Unit = externalCallback(ActorSubscriberMessage.OnComplete)
    override def onUpstreamFailure(ex: Throwable): Unit = externalCallback(ActorSubscriberMessage.OnError(ex))

    @tailrec
    private def setCallback(callback: Command => Unit): Unit =
      status.get match {
        case Uninitialized =>
          if (!status.compareAndSet(Uninitialized, /* Materialized */ getAsyncCallback[Command](callback)))
            setCallback(callback)

        case cmd: CommandScheduledBeforeMaterialization =>
          if (status.compareAndSet(cmd, /* Materialized */ getAsyncCallback[Command](callback)))
            // between those two lines a new command might have been scheduled, but that will go through the
            // async interface, so that the ordering is still kept
            callback(cmd.command)
          else
            setCallback(callback)

        case _: /* Materialized */ AsyncCallback[Command @unchecked] =>
          failStage(materializationException.getOrElse(createMaterializedTwiceException()))

        case _ => throw new RuntimeException() // won't happen, compiler exhaustiveness check pleaser
      }

    override def preStart(): Unit =
      setCallback {
        case RequestOne    => tryPull(in)
        case Cancel(cause) => cancelStage(cause)
      }

    def createMaterializedTwiceException(): IllegalStateException =
      new IllegalStateException(s"Substream Sink($name) cannot be materialized more than once")
  }

  override def toString: String = name
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] object SubSource {
  private[fusing] final case class BufferedCompletion(elements: List[Any])
  // Once claimed, the source must not retain the receiving callback or its emission iterator.
  private case object ClaimedBufferedCompletion
}

@InternalApi private[pekko] final class SubSource[T](
    name: String,
    private[fusing] val externalCallback: AsyncCallback[SubSink.Command])
    extends GraphStage[SourceShape[T]] {
  import SubSink._

  val out: Outlet[T] = Outlet(s"SubSource($name).out")
  override def initialAttributes = Attributes.name(s"SubSource($name)")
  override val shape: SourceShape[T] = SourceShape(out)

  private val status = new AtomicReference[AnyRef]

  // A retiring owner can leave a finite tail. Each value is emitted on demand by this Source.
  private[fusing] def completeWithBuffered(elements: List[T]): Unit = {
    val completion =
      if (elements.isEmpty) ActorSubscriberMessage.OnComplete
      else SubSource.BufferedCompletion(elements)
    @tailrec def seal(): Unit =
      status.get match {
        case null =>
          if (!status.compareAndSet(null, completion)) seal()
        case callback: AsyncCallback[Any] @unchecked =>
          if (status.compareAndSet(callback, SubSource.ClaimedBufferedCompletion)) callback.invoke(completion)
          else seal()
        case _ => // already terminated
      }
    seal()
  }

  def pushSubstream(elem: T): Unit = status.get match {
    case f: AsyncCallback[Any] @unchecked => f.invoke(ActorSubscriberMessage.OnNext(elem))
    case _                                => throw new IllegalStateException("cannot push to uninitialized substream")
  }

  @tailrec
  def completeSubstream(): Unit = status.get match {
    case f: AsyncCallback[Any] @unchecked => f.invoke(ActorSubscriberMessage.OnComplete)
    case null                             =>
      if (!status.compareAndSet(null, ActorSubscriberMessage.OnComplete)) completeSubstream()
    case _: SubSource.BufferedCompletion | SubSource.ClaimedBufferedCompletion => // completion already recorded
    case OnError(_)                                                            => // already failed out, keep the exception as that happened first
    case ActorSubscriberMessage.OnComplete                                     => // it was already completed
    case _                                                                     => throw new RuntimeException() // won't happen, compiler exhaustiveness check pleaser
  }

  @tailrec
  def failSubstream(ex: Throwable): Unit = status.get match {
    case f: AsyncCallback[Any] @unchecked => f.invoke(ActorSubscriberMessage.OnError(ex))
    case null                             =>
      val failure = ActorSubscriberMessage.OnError(ex)
      if (!status.compareAndSet(null, failure)) failSubstream(ex)
    case ActorSubscriberMessage.OnComplete                                     => // it was already completed, ignore failure as completion happened first
    case _: SubSource.BufferedCompletion | SubSource.ClaimedBufferedCompletion => // completion already recorded
    case OnError(_)                                                            => // already failed out, keep the exception as that happened first
    case _                                                                     => throw new RuntimeException() // won't happen, compiler exhaustiveness check pleaser
  }

  def timeout(d: FiniteDuration): Boolean =
    status.compareAndSet(
      null,
      ActorSubscriberMessage.OnError(
        new SubscriptionTimeoutException(s"Substream Source($name) has not been materialized in $d")))

  override def createLogic(inheritedAttributes: Attributes) = new GraphStageLogic(shape) with OutHandler {
    // check for previous materialization eagerly so we fail with a more useful stacktrace
    private val materializationException: OptionVal[IllegalStateException] =
      status.get match {
        case _: AsyncCallback[?] | SubSource.ClaimedBufferedCompletion =>
          OptionVal.Some(createMaterializedTwiceException())
        case _ => OptionVal.None
      }

    setHandler(out, this)

    private def emitBuffered(completion: SubSource.BufferedCompletion): Unit =
      emitMultiple(out, completion.elements.iterator.asInstanceOf[Iterator[T]], () => completeStage())

    @tailrec private def setCB(cb: AsyncCallback[AnyRef]): Unit = {
      status.get match {
        case null                                     => if (!status.compareAndSet(null, cb)) setCB(cb)
        case completion: SubSource.BufferedCompletion =>
          // Only one materialization may claim the tail.
          if (status.compareAndSet(completion, SubSource.ClaimedBufferedCompletion)) emitBuffered(completion)
          else setCB(cb)
        case ActorSubscriberMessage.OnComplete                         => completeStage()
        case ActorSubscriberMessage.OnError(ex)                        => failStage(ex)
        case _: AsyncCallback[?] | SubSource.ClaimedBufferedCompletion =>
          failStage(materializationException.getOrElse(createMaterializedTwiceException()))
        case _ => throw new RuntimeException() // won't happen, compiler exhaustiveness check pleaser
      }
    }

    override def preStart(): Unit = {
      val ourOwnCallback = getAsyncCallback[AnyRef] {
        case ActorSubscriberMessage.OnNext(elem)      => push(out, elem.asInstanceOf[T])
        case ActorSubscriberMessage.OnComplete        => completeStage()
        case ActorSubscriberMessage.OnError(ex)       => failStage(ex)
        case completion: SubSource.BufferedCompletion => emitBuffered(completion)
        case unexpected                               => throw new MatchError(unexpected)
      }
      setCB(ourOwnCallback)
    }

    override def onPull(): Unit = externalCallback.invoke(RequestOne)
    override def onDownstreamFinish(cause: Throwable): Unit = externalCallback.invoke(Cancel(cause))

    def createMaterializedTwiceException(): IllegalStateException =
      new IllegalStateException(s"Substream Source($name) cannot be materialized more than once")
  }

  override def toString: String = name
}
