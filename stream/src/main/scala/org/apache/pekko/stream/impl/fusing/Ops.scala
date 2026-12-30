/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.impl.fusing

import java.util.concurrent.TimeUnit.NANOSECONDS

import scala.annotation.nowarn
import scala.annotation.tailrec
import scala.collection.immutable.VectorBuilder
import scala.concurrent.Future
import scala.concurrent.duration.{ FiniteDuration, _ }
import scala.util.control.Exception.Catcher
import scala.util.control.{ NoStackTrace, NonFatal }
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.actor.{ ActorRef, Terminated }
import pekko.annotation.InternalApi
import pekko.event.Logging.LogLevel
import pekko.event._
import pekko.stream.ActorAttributes.SupervisionStrategy
import pekko.stream.Attributes.SourceLocation
import pekko.stream.Attributes.{ InputBuffer, LogLevels }
import pekko.stream.OverflowStrategies._
import pekko.stream.Supervision.Decider
import pekko.stream.impl.Stages.DefaultAttributes
import pekko.stream.impl.fusing.GraphStages.{ FutureSource, RepeatSource, SimpleLinearGraphStage, SingleSource }
import pekko.stream.impl.{
  Buffer => BufferImpl,
  ContextPropagation,
  FailedSource,
  JavaStreamSource,
  ReactiveStreamsCompliance,
  TraversalBuilder
}
import pekko.stream.scaladsl.{
  DelayStrategy,
  FlowOps,
  GatherCollector,
  Gatherer,
  OneToOneGatherer,
  Source,
  StatefulMapConcatAccumulator,
  StatefulMapConcatAccumulatorFactory
}
import pekko.stream.stage._
import pekko.stream.{ Supervision, _ }
import pekko.util.{ ConstantFun, OptionVal }

/**
 * INTERNAL API
 */
@InternalApi private[pekko] object WireTapFunction {
  def apply[T](f: T => Unit): WireTapFunction[T] = new ScalaTap(f)

  def apply[T](f: pekko.japi.function.Procedure[T]): WireTapFunction[T] = new JavaTap(f)

  private final class ScalaTap[T](f: T => Unit) extends WireTapFunction[T](f) {
    override protected def invoke(elem: T): Unit = f(elem)
  }

  private final class JavaTap[T](f: pekko.japi.function.Procedure[T]) extends WireTapFunction[T](f) {
    override protected def invoke(elem: T): Unit = f(elem)
  }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] sealed abstract class WireTapFunction[T](locationHint: AnyRef)
    extends GraphStage[FlowShape[T, T]] {
  val in = Inlet[T]("WireTapFunction.in")
  val out = Outlet[T]("WireTapFunction.out")
  override val shape = FlowShape(in, out)

  protected def invoke(elem: T): Unit

  override def initialAttributes: Attributes =
    DefaultAttributes.wireTap and SourceLocation.forLambda(locationHint)

  override def toString: String = "WireTapFunction"

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      private lazy val decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

      override def onPull(): Unit = pull(in)
      override def onPush(): Unit = push(out, grab(in))

      private def supervise(ex: Throwable): Unit = {
        val directive = try decider(ex)
        catch {
          case NonFatal(_) => Supervision.Stop
        }
        if (directive == Supervision.Stop) setHandler(in, this)
      }

      setHandler(out, this)
      setHandler(in,
        new InHandler {
          override def onPush(): Unit = {
            val elem = grab(in)
            try invoke(elem)
            catch {
              case NonFatal(ex) => supervise(ex)
            }
            push(out, elem)
          }
        })
    }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class Map[In, Out](f: In => Out) extends GraphStage[FlowShape[In, Out]] {
  val in = Inlet[In]("Map.in")
  val out = Outlet[Out]("Map.out")
  override val shape = FlowShape(in, out)

  override def initialAttributes: Attributes = DefaultAttributes.map and SourceLocation.forLambda(f)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      private def decider =
        inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

      override def onPush(): Unit = {
        try {
          push(out, f(grab(in)))
        } catch {
          case NonFatal(ex) =>
            decider(ex) match {
              case Supervision.Stop => failStage(ex)
              case _                => pull(in)
            }
        }
      }

      override def onPull(): Unit = pull(in)

      setHandlers(in, out, this)
    }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class Filter[T](p: T => Boolean) extends SimpleLinearGraphStage[T] {
  override def initialAttributes: Attributes = DefaultAttributes.filter and SourceLocation.forLambda(p)

  override def toString: String = "Filter"

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with OutHandler with InHandler {
      def decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

      private var buffer: OptionVal[T] = OptionVal.none
      private val contextPropagation = ContextPropagation()

      override def preStart(): Unit = pull(in)
      override def onPush(): Unit =
        try {
          val elem = grab(in)
          if (p(elem))
            if (isAvailable(out)) {
              push(out, elem)
              pull(in)
            } else {
              buffer = OptionVal.Some(elem)
              contextPropagation.suspendContext()
            }
          else pull(in)
        } catch {
          case NonFatal(ex) =>
            decider(ex) match {
              case Supervision.Stop => failStage(ex)
              case _                => pull(in)
            }
        }

      override def onPull(): Unit =
        buffer match {
          case OptionVal.Some(value) =>
            contextPropagation.resumeContext()
            push(out, value)
            buffer = OptionVal.none
            if (!isClosed(in)) pull(in)
            else completeStage()
          case _ => // already pulled
        }

      override def onUpstreamFinish(): Unit =
        if (buffer.isEmpty) super.onUpstreamFinish()
      // else onPull will complete

      setHandlers(in, out, this)
    }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class TakeWhile[T](p: T => Boolean, inclusive: Boolean = false)
    extends SimpleLinearGraphStage[T] {
  override def initialAttributes: Attributes = DefaultAttributes.takeWhile and SourceLocation.forLambda(p)

  override def toString: String = "TakeWhile"

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with OutHandler with InHandler {
      override def toString = "TakeWhileLogic"

      def decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

      override def onPush(): Unit = {
        try {
          val elem = grab(in)
          if (p(elem)) {
            push(out, elem)
          } else {
            if (inclusive) push(out, elem)
            completeStage()
          }
        } catch {
          case NonFatal(ex) =>
            decider(ex) match {
              case Supervision.Stop => failStage(ex)
              case _                => pull(in)
            }
        }
      }

      override def onPull(): Unit = pull(in)

      setHandlers(in, out, this)
    }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class DropWhile[T](p: T => Boolean) extends SimpleLinearGraphStage[T] {
  override def initialAttributes: Attributes = DefaultAttributes.dropWhile and SourceLocation.forLambda(p)

  def createLogic(inheritedAttributes: Attributes) =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      private lazy val decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

      override def onPush(): Unit =
        try {
          val elem = grab(in)
          if (p(elem)) {
            pull(in)
          } else {
            push(out, elem)
            setHandler(in, () => push(out, grab(in)))
          }
        } catch {
          case NonFatal(ex) =>
            decider(ex) match {
              case Supervision.Stop => failStage(ex)
              case _                => pull(in)
            }
        }

      override def onPull(): Unit = pull(in)

      setHandlers(in, out, this)
    }

  override def toString = "DropWhile"
}

private[stream] object Collect {
  // Cached function that can be used with PartialFunction.applyOrElse to ensure that A) the guard is only applied once,
  // and the caller can check the returned value with Collect.notApplied to query whether the PF was applied or not.
  // Prior art: https://github.com/scala/scala/blob/v2.11.4/src/library/scala/collection/immutable/List.scala#L458
  object NotApplied extends (Any => Any) {
    final override def apply(v1: Any): Any = this
  }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class Collect[In, Out](pf: PartialFunction[In, Out])
    extends GraphStage[FlowShape[In, Out]] {
  val in = Inlet[In]("Collect.in")
  val out = Outlet[Out]("Collect.out")
  override val shape = FlowShape(in, out)

  override def initialAttributes: Attributes = DefaultAttributes.collect and SourceLocation.forLambda(pf)

  def createLogic(inheritedAttributes: Attributes) =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      private lazy val decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider
      import Collect.NotApplied

      @nowarn("msg=Any")
      override def onPush(): Unit =
        try {
          // 1. `applyOrElse` is faster than (`pf.isDefinedAt` and then `pf.apply`)
          // 2. using reference comparing here instead of pattern matching can generate less and quicker bytecode,
          //   eg: just a simple `IF_ACMPNE`, and you can find the same trick in `CollectWhile` operator.
          //   If you interest, you can check the associated PR for this change and the
          //   current implementation of `scala.collection.IterableOnceOps.collectFirst`.
          pf.applyOrElse(grab(in), NotApplied) match {
            case _: NotApplied.type   => pull(in)
            case elem: Out @unchecked => push(out, elem)
          }
        } catch {
          case NonFatal(ex) =>
            decider(ex) match {
              case Supervision.Stop => failStage(ex)
              case _                =>
                // The !hasBeenPulled(in) check is not required here since it
                // isn't possible to do an additional pull(in) due to the nature
                // of how collect works
                pull(in)
            }
        }

      override def onPull(): Unit = pull(in)

      setHandlers(in, out, this)
    }

  override def toString = "Collect"
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class Recover[T](pf: PartialFunction[Throwable, T])
    extends SimpleLinearGraphStage[T] {
  override protected def initialAttributes: Attributes = DefaultAttributes.recover and SourceLocation.forLambda(pf)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      import Collect.NotApplied

      var recovered: OptionVal[T] = OptionVal.none

      override def onPush(): Unit = push(out, grab(in))

      override def onPull(): Unit = recovered match {
        case OptionVal.Some(elem) =>
          push(out, elem)
          completeStage()
        case _ => pull(in)
      }

      @nowarn("msg=Any")
      override def onUpstreamFailure(ex: Throwable): Unit =
        try pf.applyOrElse(ex, NotApplied) match {
            case _: NotApplied.type   => failStage(ex)
            case result: T @unchecked => {
              if (isAvailable(out)) {
                push(out, result)
                completeStage()
              } else {
                recovered = OptionVal.Some(result)
              }
            }
            case null => failStage(ReactiveStreamsCompliance.elementMustNotBeNullException)
          }
        catch {
          case NonFatal(ex) => failStage(ex)
        }

      setHandlers(in, out, this)
    }
}

/**
 * Maps error with the provided function if it is defined for an error or, otherwise, passes it on unchanged.
 *
 * While similar to [[Recover]] this operator can be used to transform an error signal to a different one *without* logging
 * it as an error in the process. So in that sense it is NOT exactly equivalent to `recover(t => throw t2)` since recover
 * would log the `t2` error.
 */
@InternalApi private[pekko] final case class MapError[T](f: PartialFunction[Throwable, Throwable])
    extends SimpleLinearGraphStage[T] {

  override protected def initialAttributes: Attributes = DefaultAttributes.mapError

  override def createLogic(attr: Attributes) =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      override def onPush(): Unit = push(out, grab(in))
      import Collect.NotApplied

      @nowarn("msg=Any")
      override def onUpstreamFailure(ex: Throwable): Unit = f.applyOrElse(ex, NotApplied) match {
        case _: NotApplied.type => super.onUpstreamFailure(ex)
        case t: Throwable       => super.onUpstreamFailure(t)
        case _                  => throw new IllegalStateException() // won't happen, compiler exhaustiveness check pleaser
      }

      override def onPull(): Unit = pull(in)

      setHandlers(in, out, this)
    }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class Take[T](count: Long) extends SimpleLinearGraphStage[T] {
  override def initialAttributes: Attributes = DefaultAttributes.take

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      private var left: Long = count

      override def onPush(): Unit = {
        if (left > 0) {
          push(out, grab(in))
          left -= 1
        }
        if (left <= 0) completeStage()
      }

      override def onPull(): Unit = {
        if (left > 0) pull(in)
        else completeStage()
      }

      setHandlers(in, out, this)
    }

  override def toString: String = "Take"
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class Drop[T](count: Long) extends SimpleLinearGraphStage[T] {
  override def initialAttributes: Attributes = DefaultAttributes.drop

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      private var left: Long = count

      override def onPush(): Unit = {
        if (left > 0) {
          left -= 1
          pull(in)
        } else push(out, grab(in))
      }

      override def onPull(): Unit = pull(in)

      setHandlers(in, out, this)
    }

  override def toString: String = "Drop"
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class Scan[In, Out](zero: Out, f: (Out, In) => Out)
    extends GraphStage[FlowShape[In, Out]] {
  override val shape = FlowShape[In, Out](Inlet("Scan.in"), Outlet("Scan.out"))

  override def initialAttributes: Attributes = DefaultAttributes.scan and SourceLocation.forLambda(f)

  override def toString: String = "Scan"

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler { self =>
      private var aggregator = zero
      private lazy val decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

      import Supervision.{ Restart, Resume, Stop }
      import shape.{ in, out }

      // Initial behavior makes sure that the zero gets flushed if upstream is empty
      setHandlers(
        in,
        out,
        new InHandler with OutHandler {
          override def onPush(): Unit = ()

          override def onUpstreamFinish(): Unit =
            setHandler(out,
              new OutHandler {
                override def onPull(): Unit = {
                  push(out, aggregator)
                  completeStage()
                }
              })

          override def onPull(): Unit = {
            push(out, aggregator)
            setHandlers(in, out, self)
          }
        })

      override def onPull(): Unit = pull(in)

      override def onPush(): Unit = {
        try {
          val next = f(aggregator, grab(in))
          push(out, next)
          aggregator = next
        } catch {
          case NonFatal(ex) =>
            decider(ex) match {
              case Resume  => if (!hasBeenPulled(in)) pull(in)
              case Stop    => failStage(ex)
              case Restart =>
                aggregator = zero
                push(out, aggregator)
            }
        }
      }
    }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class ScanAsync[In, Out](zero: Out, f: (Out, In) => Future[Out])
    extends GraphStage[FlowShape[In, Out]] {

  import scala.concurrent.ExecutionContext

  val in = Inlet[In]("ScanAsync.in")
  val out = Outlet[Out]("ScanAsync.out")
  override val shape: FlowShape[In, Out] = FlowShape[In, Out](in, out)

  override val initialAttributes: Attributes = Attributes.name("scanAsync") and SourceLocation.forLambda(f)

  override val toString: String = "ScanAsync"

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler { self =>
      private var current: Out = zero
      private var elementHandled: Boolean = false

      private lazy val decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

      private val ZeroHandler: OutHandler with InHandler = new OutHandler with InHandler {
        override def onPush(): Unit =
          throw new IllegalStateException("No push should happen before zero value has been consumed")

        override def onPull(): Unit = {
          elementHandled = true
          push(out, current)
          setHandlers(in, out, self)
        }

        override def onUpstreamFinish(): Unit =
          setHandler(out,
            new OutHandler {
              override def onPull(): Unit = {
                push(out, current)
                completeStage()
              }
            })
      }

      private def onRestart(): Unit = {
        current = zero
        elementHandled = false
      }

      private def safePull(): Unit = {
        if (isClosed(in)) {
          completeStage()
        } else if (isAvailable(out)) {
          if (!hasBeenPulled(in)) {
            tryPull(in)
          }
        }
      }

      private def pushAndPullOrFinish(update: Out): Unit = {
        push(out, update)
        safePull()
      }

      private def doSupervision(t: Throwable): Unit = {
        decider(t) match {
          case Supervision.Stop    => failStage(t)
          case Supervision.Resume  => safePull()
          case Supervision.Restart =>
            onRestart()
            safePull()
        }
        elementHandled = true
      }

      private val futureCB = getAsyncCallback[Try[Out]] {
        case Success(next) =>
          if (next != null) {
            current = next
            pushAndPullOrFinish(next)
            elementHandled = true
          } else {
            doSupervision(ReactiveStreamsCompliance.elementMustNotBeNullException)
          }
        case Failure(t) => doSupervision(t)
      }.invoke _

      setHandlers(in, out, ZeroHandler)

      def onPull(): Unit = safePull()

      def onPush(): Unit = {
        try {
          elementHandled = false

          val eventualCurrent = f(current, grab(in))

          eventualCurrent.value match {
            case Some(result) => futureCB(result)
            case _            => eventualCurrent.onComplete(futureCB)(ExecutionContext.parasitic)
          }
        } catch {
          case NonFatal(ex) =>
            decider(ex) match {
              case Supervision.Stop    => failStage(ex)
              case Supervision.Restart => onRestart()
              case Supervision.Resume  => ()
            }
            tryPull(in)
            elementHandled = true
        }
      }

      override def onUpstreamFinish(): Unit = {
        if (elementHandled) {
          completeStage()
        }
      }

      override val toString: String = s"ScanAsync.Logic(completed=$elementHandled)"
    }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] object Fold {
  def apply[In, Out](zero: Out, f: (Out, In) => Out): Fold[In, Out] = new Fold(zero, ConstantFun.anyToTrue, f)
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class Fold[In, Out](zero: Out,
    predicate: Out => Boolean,
    f: (Out, In) => Out)
    extends GraphStage[FlowShape[In, Out]] {

  val in = Inlet[In]("Fold.in")
  val out = Outlet[Out]("Fold.out")
  override val shape: FlowShape[In, Out] = FlowShape(in, out)

  override val initialAttributes = DefaultAttributes.fold and SourceLocation.forLambda(f)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      private var aggregator: Out = zero

      private def decider =
        inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

      override def onPush(): Unit = {
        val elem = grab(in)
        try {
          aggregator = f(aggregator, elem)
          if (!predicate(aggregator)) {
            push(out, aggregator)
            completeStage()
          }
        } catch {
          case NonFatal(ex) =>
            decider(ex) match {
              case Supervision.Stop    => failStage(ex)
              case Supervision.Restart => aggregator = zero
              case _                   => ()
            }
        } finally {
          if (!isClosed(in)) pull(in)
        }
      }

      override def onPull(): Unit = {
        if (isClosed(in)) {
          push(out, aggregator)
          completeStage()
        } else {
          pull(in)
        }
      }

      override def onUpstreamFinish(): Unit = {
        if (isAvailable(out)) {
          push(out, aggregator)
          completeStage()
        }
      }

      setHandlers(in, out, this)
    }

  override def toString: String = "Fold"
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final class FoldAsync[In, Out](zero: Out, f: (Out, In) => Future[Out])
    extends GraphStage[FlowShape[In, Out]] {

  import scala.concurrent.ExecutionContext

  val in = Inlet[In]("FoldAsync.in")
  val out = Outlet[Out]("FoldAsync.out")
  val shape = FlowShape.of(in, out)

  override def toString: String = "FoldAsync"

  override val initialAttributes = DefaultAttributes.foldAsync and SourceLocation.forLambda(f)

  def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      lazy val decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

      private final val Empty = 0
      private final val Folding = 1
      private final val Ready = 2
      private var state = Empty
      private var aggregator: Out = zero

      private def advance(): Unit = {
        if (state != Folding) {
          if (isClosed(in)) {
            if (aggregator == null) {
              val ex = ReactiveStreamsCompliance.elementMustNotBeNullException
              // A null seed can be used by the first fold step, but can never be emitted from an empty stream.
              // Notify supervision just as for a null fold result; no directive can produce a non-null final value.
              if (state == Empty) { val _ = decider(ex) }
              failStage(ex)
            } else if (isAvailable(out)) {
              push(out, aggregator)
              completeStage()
            }
          } else if (isAvailable(out) && !hasBeenPulled(in)) pull(in)
        }
      }

      private def onFailure(ex: Throwable): Unit = decider(ex) match {
        case Supervision.Stop    => failStage(ex)
        case Supervision.Resume  => advance()
        case Supervision.Restart =>
          aggregator = zero
          advance()
      }

      private def onResult(result: Try[Out]): Unit = {
        state = Ready
        result match {
          case Success(update) if update != null =>
            aggregator = update
            advance()
          case Success(_)  => onFailure(ReactiveStreamsCompliance.elementMustNotBeNullException)
          case Failure(ex) => onFailure(ex)
        }
      }

      private val futureCB = getAsyncCallback[Try[Out]](onResult).invoke _

      def onPush(): Unit = {
        state = Folding
        try {
          val next = f(aggregator, grab(in))
          next.value match {
            case Some(result) => futureCB(result)
            case None         => next.onComplete(futureCB)(ExecutionContext.parasitic)
          }
        } catch {
          case NonFatal(ex) => onResult(Failure(ex))
        }
      }

      override def onUpstreamFinish(): Unit = advance()

      def onPull(): Unit = advance()

      setHandlers(in, out, this)

      override def toString = s"FoldAsync.Logic(inFlight=${state == Folding})"
    }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class Intersperse[T](start: Option[T], inject: T, end: Option[T])
    extends SimpleLinearGraphStage[T] {
  ReactiveStreamsCompliance.requireNonNullElement(inject)
  if (start.isDefined) ReactiveStreamsCompliance.requireNonNullElement(start.get)
  if (end.isDefined) ReactiveStreamsCompliance.requireNonNullElement(end.get)

  override def createLogic(attr: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler { self =>
      // Cold path - only used once for the first element
      val startInHandler = new InHandler {
        override def onPush(): Unit = {
          // if else (to avoid using Iterator[T].flatten in hot code)
          if (start.isDefined) emitMultiple(out, Iterator(start.get, grab(in)))
          else emit(out, grab(in))
          setHandler(in, self) // only switch in handler, don't touch out handler
        }

        override def onUpstreamFinish(): Unit = {
          emitMultiple(out, Iterator(start, end).flatten)
          completeStage()
        }
      }

      // Hot path - fused into GraphStageLogic, no separate object allocation
      override def onPush(): Unit = emitMultiple(out, Iterator(inject, grab(in)))

      override def onUpstreamFinish(): Unit = {
        if (end.isDefined) emit(out, end.get)
        completeStage()
      }

      override def onPull(): Unit = pull(in)

      setHandler(in, startInHandler)
      setHandler(out, this)
    }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class GroupedWeighted[T](minWeight: Long, costFn: T => Long)
    extends GraphStage[FlowShape[T, Seq[T]]] {
  require(minWeight > 0, "minWeight must be greater than 0")

  val in = Inlet[T]("GroupedWeighted.in")
  val out = Outlet[Seq[T]]("GroupedWeighted.out")
  override val shape: FlowShape[T, Seq[T]] = FlowShape(in, out)

  override def initialAttributes: Attributes = DefaultAttributes.groupedWeighted

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      private var builder = Vector.newBuilder[T]
      private var left: Long = minWeight

      override def onPush(): Unit = {
        val elem = grab(in)
        val cost = costFn(elem)
        if (cost < 0L)
          failStage(new IllegalArgumentException(s"Negative weight [$cost] for element [$elem] is not allowed"))
        else {
          builder += elem
          left -= cost
          if (left <= 0) {
            val elements = builder.result()
            builder.clear()
            left = minWeight
            push(out, elements)
          } else {
            pull(in)
          }
        }
      }

      override def onPull(): Unit = {
        pull(in)
      }

      override def onUpstreamFinish(): Unit = {
        // Since the upstream has finished we have to push any buffered elements downstream.
        val elements = builder.result()
        if (elements.nonEmpty) {
          left = minWeight
          push(out, elements)
        }
        builder = null // free for GC
        completeStage()
      }

      setHandlers(in, out, this)
    }

}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class LimitWeighted[T](val n: Long, val costFn: T => Long)
    extends SimpleLinearGraphStage[T] {
  override def initialAttributes: Attributes = DefaultAttributes.limitWeighted and SourceLocation.forLambda(costFn)

  def createLogic(inheritedAttributes: Attributes) =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      private lazy val decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

      private var left = n

      override def onPush(): Unit =
        try {
          val elem = grab(in)
          left -= costFn(elem)
          if (left >= 0) push(out, elem) else failStage(new StreamLimitReachedException(n))
        } catch {
          case NonFatal(ex) => decider(ex) match {
              case Supervision.Stop    => failStage(ex)
              case Supervision.Resume  => if (!hasBeenPulled(in)) pull(in)
              case Supervision.Restart =>
                left = n
                if (!hasBeenPulled(in)) pull(in)
            }
        }

      override def onPull(): Unit = pull(in)

      setHandlers(in, out, this)
    }

  override def toString = "LimitWeighted"
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class Sliding[T](val n: Int, val step: Int)
    extends GraphStage[FlowShape[T, Seq[T]]] {
  require(n > 0, "n must be greater than 0")
  require(step > 0, "step must be greater than 0")

  val in = Inlet[T]("Sliding.in")
  val out = Outlet[Seq[T]]("Sliding.out")
  override val shape: FlowShape[T, Seq[T]] = FlowShape(in, out)

  override protected val initialAttributes: Attributes = DefaultAttributes.sliding

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      private var buf = Vector.empty[T]

      override def onPush(): Unit = {
        buf :+= grab(in)
        if (buf.size < n) {
          pull(in)
        } else if (buf.size == n) {
          push(out, buf)
        } else if (step <= n) {
          buf = buf.drop(step)
          if (buf.size == n) {
            push(out, buf)
          } else pull(in)
        } else {
          if (buf.size == step) {
            buf = buf.drop(step)
          }
          pull(in)
        }
      }

      override def onPull(): Unit = {
        pull(in)
      }

      override def onUpstreamFinish(): Unit = {

        // We can finish current stage directly if:
        //  1. the buf is empty or
        //  2. when the step size is greater than the sliding size (step > n) and current stage is in between
        //     two sliding (ie. buf.size >= n && buf.size < step).
        //
        // Otherwise it means there is still a not finished sliding so we have to push them before finish current stage.
        if (buf.size < n && buf.size > 0) {
          push(out, buf)
        }
        completeStage()
      }

      this.setHandlers(in, out, this)
    }

}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class Buffer[T](size: Int, overflowStrategy: OverflowStrategy)
    extends SimpleLinearGraphStage[T] {

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler with StageLogging {
      override protected def logSource: Class[?] = classOf[Buffer[?]]

      private val buffer: BufferImpl[T] = BufferImpl(size, inheritedAttributes)

      private val name = inheritedAttributes.nameOrDefault(getClass.toString)
      val enqueueAction: T => Unit =
        overflowStrategy match {
          case s: DropHead =>
            elem =>
              if (buffer.isFull) {
                log.log(
                  s.logLevel,
                  "Dropping the head element because buffer is full and overflowStrategy is: [DropHead] in stream [{}]",
                  name)
                buffer.dropHead()
              }
              buffer.enqueue(elem)
              pull(in)
          case s: DropTail =>
            elem =>
              if (buffer.isFull) {
                log.log(
                  s.logLevel,
                  "Dropping the tail element because buffer is full and overflowStrategy is: [DropTail] in stream [{}]",
                  name)
                buffer.dropTail()
              }
              buffer.enqueue(elem)
              pull(in)
          case s: DropBuffer =>
            elem =>
              if (buffer.isFull) {
                log.log(
                  s.logLevel,
                  "Dropping all the buffered elements because buffer is full and overflowStrategy is: [DropBuffer] in stream [{}]",
                  name)
                buffer.clear()
              }
              buffer.enqueue(elem)
              pull(in)
          case s: Backpressure =>
            elem =>
              buffer.enqueue(elem)
              if (!buffer.isFull) pull(in)
              else
                log.log(
                  s.logLevel,
                  "Backpressuring because buffer is full and overflowStrategy is: [Backpressure] in stream [{}]",
                  name)
          case s: Fail =>
            elem =>
              if (buffer.isFull) {
                log.log(
                  s.logLevel,
                  "Failing because buffer is full and overflowStrategy is: [Fail] in stream [{}]",
                  name)
                failStage(BufferOverflowException(s"Buffer overflow (max capacity was: $size)!"))
              } else {
                buffer.enqueue(elem)
                pull(in)
              }
        }

      override def preStart(): Unit = {
        pull(in)
      }

      override def onPush(): Unit = {
        val elem = grab(in)
        // If out is available, then it has been pulled but no dequeued element has been delivered.
        // It means the buffer at this moment is definitely empty,
        // so we just push the current element to out, then pull.
        if (isAvailable(out)) {
          push(out, elem)
          pull(in)
        } else {
          enqueueAction(elem)
        }
      }

      override def onPull(): Unit = {
        if (buffer.nonEmpty) push(out, buffer.dequeue())
        if (isClosed(in)) {
          if (buffer.isEmpty) completeStage()
        } else if (!hasBeenPulled(in)) {
          pull(in)
        }
      }

      override def onUpstreamFinish(): Unit = {
        if (buffer.isEmpty) completeStage()
      }

      setHandlers(in, out, this)
    }

}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class Batch[In, Out](
    val max: Long,
    val costFn: In => Long,
    val seed: In => Out,
    val aggregate: (Out, In) => Out)
    extends GraphStage[FlowShape[In, Out]] {

  val in = Inlet[In]("Batch.in")
  val out = Outlet[Out]("Batch.out")

  override val shape: FlowShape[In, Out] = FlowShape.of(in, out)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler {

      lazy val decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

      private var agg: Out = null.asInstanceOf[Out]
      private var left: Long = max
      private var pending: In = null.asInstanceOf[In]
      private val contextPropagation = ContextPropagation()

      private def flush(): Unit = {
        if (agg != null) {
          push(out, agg)
          left = max
          agg = null.asInstanceOf[Out]
        }
        if (pending != null) {
          try {
            val cost = costFn(pending)
            agg = seed(pending)
            left -= cost
            pending = null.asInstanceOf[In]
          } catch {
            case NonFatal(ex) =>
              decider(ex) match {
                case Supervision.Stop =>
                  failStage(ex)
                  return
                case Supervision.Restart => restartState()
                case Supervision.Resume  =>
                  pending = null.asInstanceOf[In]
              }
          }
        } else {
          agg = null.asInstanceOf[Out]
        }
      }

      override def preStart() = pull(in)

      def onPush(): Unit = {
        val elem = grab(in)
        val cost =
          try costFn(elem)
          catch {
            case NonFatal(ex) =>
              decider(ex) match {
                case Supervision.Stop =>
                  failStage(ex)
                  return
                case Supervision.Resume =>
                  pull(in)
                  return
                case Supervision.Restart =>
                  restartState()
                  pull(in)
                  return
              }
          }
        contextPropagation.suspendContext()

        if (agg == null) {
          try {
            agg = seed(elem)
            left -= cost
          } catch {
            case NonFatal(ex) =>
              decider(ex) match {
                case Supervision.Stop =>
                  failStage(ex)
                  return
                case Supervision.Restart =>
                  restartState()
                case Supervision.Resume =>
              }
          }
        } else if (left < cost) {
          pending = elem
        } else {
          try {
            agg = aggregate(agg, elem)
            left -= cost
          } catch {
            case NonFatal(ex) =>
              decider(ex) match {
                case Supervision.Stop =>
                  failStage(ex)
                  return
                case Supervision.Restart =>
                  restartState()
                case Supervision.Resume =>
              }
          }
        }

        if (isAvailable(out)) flush()
        if (pending == null && !isClosed(in)) pull(in)
      }

      override def onUpstreamFinish(): Unit = {
        if (agg == null) completeStage()
      }

      def onPull(): Unit = {
        if (agg == null) {
          if (isClosed(in)) completeStage()
          else if (!hasBeenPulled(in)) pull(in)
        } else if (isClosed(in)) {
          contextPropagation.resumeContext()
          push(out, agg)
          agg = null.asInstanceOf[Out]
          if (pending == null) completeStage()
          else {
            try {
              agg = seed(pending)
            } catch {
              case NonFatal(ex) =>
                decider(ex) match {
                  case Supervision.Stop =>
                    failStage(ex)
                    return
                  case Supervision.Resume  =>
                  case Supervision.Restart =>
                    restartState()
                }
            }
            pending = null.asInstanceOf[In]
            if (agg == null) completeStage()
          }
        } else {
          contextPropagation.resumeContext()
          flush()
          if (!isClosed(in) && !hasBeenPulled(in)) pull(in)
        }

      }

      private def restartState(): Unit = {
        agg = null.asInstanceOf[Out]
        left = max
        pending = null.asInstanceOf[In]
      }

      setHandlers(in, out, this)
    }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final class Expand[In, Out](val extrapolate: In => Iterator[Out])
    extends GraphStage[FlowShape[In, Out]] {
  private val in = Inlet[In]("expand.in")
  private val out = Outlet[Out]("expand.out")

  override def initialAttributes = DefaultAttributes.expand and SourceLocation.forLambda(extrapolate)

  override val shape = FlowShape(in, out)

  override def createLogic(inheritedAttributes: Attributes) =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      private lazy val decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider
      private var iterator: Iterator[Out] = Iterator.empty
      private var expanded = false
      private val contextPropagation = ContextPropagation()

      override def preStart(): Unit = pull(in)

      def onPush(): Unit = {
        val elem = grab(in)
        try iterator = extrapolate(elem)
        catch {
          case NonFatal(ex) =>
            decider(ex) match {
              case Supervision.Stop =>
                failStage(ex)
              case Supervision.Resume =>
                if (!isClosed(in) && !hasBeenPulled(in)) pull(in)
              case Supervision.Restart =>
                restartState()
                if (!isClosed(in) && !hasBeenPulled(in)) pull(in)
            }
            return
        }
        try {
          if (iterator.hasNext) {
            contextPropagation.suspendContext()
            if (isAvailable(out)) {
              expanded = true
              pull(in)
              push(out, iterator.next())
            } else expanded = false
          } else pull(in)
        } catch {
          case NonFatal(ex) => handleIteratorFailure(ex)
        }
      }

      override def onUpstreamFinish(): Unit = {
        try {
          if (iterator.hasNext && !expanded) () // need to wait
          else completeStage()
        } catch {
          case NonFatal(ex) => handleIteratorFailure(ex)
        }
      }

      def onPull(): Unit = {
        try {
          if (iterator.hasNext) {
            contextPropagation.resumeContext()
            if (!expanded) {
              expanded = true
              if (isClosed(in)) {
                push(out, iterator.next())
                completeStage()
              } else {
                // expand needs to pull first to be “fair” when upstream is not actually slow
                pull(in)
                push(out, iterator.next())
              }
            } else push(out, iterator.next())
          }
        } catch {
          case NonFatal(ex) => handleIteratorFailure(ex)
        }
      }

      private def restartState(): Unit = {
        iterator = Iterator.empty
        expanded = false
      }

      private def handleIteratorFailure(ex: Throwable): Unit =
        decider(ex) match {
          case Supervision.Stop =>
            failStage(ex)
          case Supervision.Resume | Supervision.Restart =>
            // iterator is corrupt after any hasNext/next failure; must reset for both Resume and Restart
            restartState()
            if (isClosed(in)) completeStage()
            else if (!hasBeenPulled(in)) pull(in)
        }

      setHandler(in, this)
      setHandler(out, this)
    }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] object MapAsync {

  // The stage can read this result while draining a different completion, before processing this holder's callback.
  final class Holder[T](@volatile var elem: Try[T], val cb: AsyncCallback[Holder[T]]) extends (Try[T] => Unit) {

    // To support both fail-fast when the supervision directive is Stop
    // and not calling the decider multiple times (#23888) we need to cache the decider result and reuse that
    private var cachedSupervisionDirective: OptionVal[Supervision.Directive] = OptionVal.None

    def supervisionDirectiveFor(decider: Supervision.Decider, ex: Throwable): Supervision.Directive = {
      cachedSupervisionDirective match {
        case OptionVal.Some(d) => d
        case _                 =>
          val d = decider(ex)
          cachedSupervisionDirective = OptionVal.Some(d)
          d
      }
    }

    def setElem(t: Try[T]): Unit = {
      elem = t
    }

    override def apply(t: Try[T]): Unit = {
      setElem(t)
      cb.invoke(this)
    }
  }

  val NotYetThere = Failure(new Exception with NoStackTrace)
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class MapAsync[In, Out](parallelism: Int, f: In => Future[Out])
    extends GraphStage[FlowShape[In, Out]] {
  require(parallelism >= 1, "parallelism must be at least 1")

  import MapAsync._

  private val in = Inlet[In]("MapAsync.in")
  private val out = Outlet[Out]("MapAsync.out")

  override def initialAttributes = DefaultAttributes.mapAsync and SourceLocation.forLambda(f)

  override val shape = FlowShape(in, out)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler with StageLogging {

      override protected def logSource: Class[?] = classOf[MapAsync[?, ?]]

      lazy val decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider
      var buffer: BufferImpl[Holder[Out]] = _

      private def logSupervisionFailure(ex: Throwable): Unit = {
        val logAt: LogLevel = inheritedAttributes.get[LogLevels] match {
          case Some(levels) => levels.onFailure
          case None         => LogLevels.defaultErrorLevel(materializer.system)
        }
        logAt match {
          case Logging.ErrorLevel =>
            log.error(ex, "Supervision strategy resumed after exception in MapAsync: {}", ex.getMessage)
          case Logging.WarningLevel =>
            log.warning(ex, "Supervision strategy resumed after exception in MapAsync: {}", ex.getMessage)
          case Logging.InfoLevel =>
            log.info(
              "Supervision strategy resumed after exception in MapAsync: {}: {}",
              Logging.simpleName(ex.getClass),
              ex.getMessage)
          case Logging.DebugLevel =>
            log.debug(
              "Supervision strategy resumed after exception in MapAsync: {}: {}",
              Logging.simpleName(ex.getClass),
              ex.getMessage)
          case _ => // Off, nop
        }
      }

      private val futureCB = getAsyncCallback[Holder[Out]](holder =>
        holder.elem match {
          case Success(_)  => pushNextIfPossible()
          case Failure(ex) =>
            holder.supervisionDirectiveFor(decider, ex) match {
              // fail fast as if supervision says so
              case Supervision.Stop => failStage(ex)
              case _                => pushNextIfPossible()
            }
        })

      override def preStart(): Unit = buffer = BufferImpl(parallelism, inheritedAttributes)

      override def onPull(): Unit = pushNextIfPossible()

      override def onPush(): Unit = {
        try {
          val future = f(grab(in))
          future.value match {
            // Not-yet-completed future: reserve this element's ordered slot with a Holder. Listed first so
            // the pending path costs only a single type check and never evaluates the fast-path guard below
            // (behaviourally and cost-wise identical to before this fast path was introduced).
            case None =>
              val holder = new Holder[Out](NotYetThere, futureCB)
              buffer.enqueue(holder)
              future.onComplete(holder)(scala.concurrent.ExecutionContext.parasitic)
            // Zero-allocation fast path: the future is already completed with a non-null element and
            // nothing is buffered ahead of it, so ordering is already satisfied and downstream demand is
            // present. Push straight through, skipping the Holder allocation and the buffer round-trip.
            case Some(Success(elem)) if (elem != null) && buffer.isEmpty && isAvailable(out) =>
              push(out, elem)
            case Some(v) =>
              val holder = new Holder[Out](NotYetThere, futureCB)
              buffer.enqueue(holder)
              // #20217 the future is already here, optimization: avoid scheduling it on the dispatcher and
              // run the logic directly on this thread
              holder.setElem(v)
              v match {
                // this optimization also requires us to stop the stage to fail fast if the decider says so:
                case Failure(ex) if holder.supervisionDirectiveFor(decider, ex) == Supervision.Stop =>
                  failStage(ex)
                case _ => pushNextIfPossible()
              }
          }

        } catch {
          // this logic must only be executed if f throws, not if the future is failed
          case NonFatal(ex) =>
            if (decider(ex) == Supervision.Stop) failStage(ex)
            else logSupervisionFailure(ex)
        }

        pullIfNeeded()
      }

      override def onUpstreamFinish(): Unit = if (buffer.isEmpty) completeStage()

      @tailrec
      private def pushNextIfPossible(): Unit =
        if (buffer.isEmpty) pullIfNeeded()
        else if (buffer.peek().elem eq NotYetThere) pullIfNeeded() // ahead of line blocking to keep order
        else if (isAvailable(out)) {
          val holder = buffer.dequeue()
          holder.elem match {
            case Success(elem) =>
              if (elem != null) {
                push(out, elem)
                pullIfNeeded()
              } else {
                // elem is null
                pullIfNeeded()
                pushNextIfPossible()
              }

            case Failure(NonFatal(ex)) =>
              holder.supervisionDirectiveFor(decider, ex) match {
                // this could happen if we are looping in pushNextIfPossible and end up on a failed future before the
                // onComplete callback has run
                case Supervision.Stop => failStage(ex)
                case _                =>
                  // try next element
                  logSupervisionFailure(ex)
                  pushNextIfPossible()
              }
            case Failure(ex) =>
              // fatal exception in buffer, not sure that it can actually happen, but for good measure
              throw ex
          }
        }

      private def pullIfNeeded(): Unit = {
        if (isClosed(in) && buffer.isEmpty) completeStage()
        else if (buffer.used < parallelism && !hasBeenPulled(in)) tryPull(in)
        // else already pulled and waiting for next element
      }

      setHandlers(in, out, this)
    }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class MapAsyncUnordered[In, Out](parallelism: Int, f: In => Future[Out])
    extends GraphStage[FlowShape[In, Out]] {
  require(parallelism >= 1, "parallelism must be at least 1")

  private val in = Inlet[In]("MapAsyncUnordered.in")
  private val out = Outlet[Out]("MapAsyncUnordered.out")

  override def initialAttributes = DefaultAttributes.mapAsyncUnordered and SourceLocation.forLambda(f)

  override val shape = FlowShape(in, out)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler with StageLogging {
      override def toString = s"MapAsyncUnordered.Logic(inFlight=$inFlight, buffer=$buffer)"

      override protected def logSource: Class[?] = classOf[MapAsyncUnordered[?, ?]]

      private lazy val decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

      private var inFlight = 0
      private var buffer: BufferImpl[Out] = _
      private val invokeFutureCB: Try[Out] => Unit = getAsyncCallback(futureCompleted).invoke

      private def todo: Int = inFlight + buffer.used

      private def logSupervisionFailure(ex: Throwable): Unit = {
        val logAt: LogLevel = inheritedAttributes.get[LogLevels] match {
          case Some(levels) => levels.onFailure
          case None         => LogLevels.defaultErrorLevel(materializer.system)
        }
        logAt match {
          case Logging.ErrorLevel =>
            log.error(ex, "Supervision strategy resumed after exception in MapAsyncUnordered: {}", ex.getMessage)
          case Logging.WarningLevel =>
            log.warning(ex, "Supervision strategy resumed after exception in MapAsyncUnordered: {}", ex.getMessage)
          case Logging.InfoLevel =>
            log.info(
              "Supervision strategy resumed after exception in MapAsyncUnordered: {}: {}",
              Logging.simpleName(ex.getClass),
              ex.getMessage)
          case Logging.DebugLevel =>
            log.debug(
              "Supervision strategy resumed after exception in MapAsyncUnordered: {}: {}",
              Logging.simpleName(ex.getClass),
              ex.getMessage)
          case _ => // Off, nop
        }
      }

      override def preStart(): Unit = buffer = BufferImpl(parallelism, inheritedAttributes)

      def futureCompleted(result: Try[Out]): Unit = {
        def isCompleted = isClosed(in) && todo == 0
        inFlight -= 1
        result match {
          case Success(elem) if elem != null =>
            if (isAvailable(out)) {
              if (!hasBeenPulled(in)) tryPull(in)
              push(out, elem)
              if (isCompleted) completeStage()
            } else buffer.enqueue(elem)
          case Success(_) =>
            if (isCompleted) completeStage()
            else if (!hasBeenPulled(in)) tryPull(in)
          case Failure(ex) =>
            if (decider(ex) == Supervision.Stop) failStage(ex)
            else {
              logSupervisionFailure(ex)
              if (isCompleted) completeStage()
              else if (!hasBeenPulled(in)) tryPull(in)
            }
        }
      }

      override def onPush(): Unit = {
        try {
          val future = f(grab(in))
          future.value match {
            case None =>
              // The async callback is processed after onPush returns, even if onComplete invokes it inline.
              future.onComplete(invokeFutureCB)(scala.concurrent.ExecutionContext.parasitic)
              inFlight += 1
            case Some(v) =>
              inFlight += 1
              futureCompleted(v)
          }
        } catch {
          case NonFatal(ex) =>
            if (decider(ex) == Supervision.Stop) failStage(ex)
            else logSupervisionFailure(ex)
        }
        if (todo < parallelism && !hasBeenPulled(in)) tryPull(in)
      }

      override def onUpstreamFinish(): Unit = {
        if (todo == 0) completeStage()
      }

      override def onPull(): Unit = {
        if (!buffer.isEmpty) push(out, buffer.dequeue())

        val leftTodo = todo
        if (isClosed(in) && leftTodo == 0) completeStage()
        else if (leftTodo < parallelism && !hasBeenPulled(in)) tryPull(in)
      }

      setHandlers(in, out, this)
    }
}

@InternalApi private[pekko] final case class Watch[T](targetRef: ActorRef) extends SimpleLinearGraphStage[T] {

  override def initialAttributes = DefaultAttributes.watch

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    createWatchLogic(forAsk = false)

  private def createWatchLogic(forAsk: Boolean): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler with StageLogging {
      override protected def logSource: Class[?] = classOf[Watch[?]]

      override def preStart(): Unit = {
        val self = getStageActor {
          case (_, Terminated(`targetRef`)) =>
            val failure = new WatchedActorTerminatedException("Watch", targetRef)
            if (forAsk) {
              // Only the ask's own downstream diagnostic changes. Keep the upstream cancellation cause.
              cancel(in, failure)
              fail(out, new WatchedActorTerminatedException("ask()", targetRef))
            } else failStage(failure)
          case (_, _) => // keep the compiler happy (stage actor receive is total)
        }
        self.watch(targetRef)
      }

      override def onPull(): Unit =
        pull(in)

      override def onPush(): Unit =
        push(out, grab(in))

      setHandlers(in, out, this)
    }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] object Watch {
  def forAsk[T](targetRef: ActorRef): GraphStage[FlowShape[T, T]] =
    new AskWatch(Watch[T](targetRef))

  private final class AskWatch[T](watch: Watch[T]) extends GraphStage[FlowShape[T, T]] {
    override val shape: FlowShape[T, T] = watch.shape

    override protected def initialAttributes: Attributes = watch.initialAttributes

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      watch.createWatchLogic(forAsk = true)

    override def toString: String = watch.toString
  }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class Log[T](name: String, extract: T => Any, logAdapter: Option[LoggingAdapter])
    extends SimpleLinearGraphStage[T] {

  override def toString = "Log"

  // TODO more optimisations can be done here - prepare logOnPush function etc
  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with OutHandler with InHandler {

      import Log._

      private var logLevels: LogLevels = _
      private var log: LoggingAdapter = _

      def decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

      override def preStart(): Unit = {
        logLevels = inheritedAttributes.get[LogLevels](DefaultLogLevels)
        log = logAdapter match {
          case Some(l) => l
          case _       =>
            implicit val logSource: LogSource[Materializer] = Log.fromMaterializer
            Logging(materializer.system, materializer)
        }
      }

      override def onPush(): Unit = {
        try {
          val elem = grab(in)
          if (isEnabled(logLevels.onElement))
            log.log(logLevels.onElement, "[{}] Element: {}", name, extract(elem))

          push(out, elem)
        } catch {
          case NonFatal(ex) =>
            decider(ex) match {
              case Supervision.Stop => failStage(ex)
              case _                => pull(in)
            }
        }
      }

      override def onPull(): Unit = pull(in)

      override def onUpstreamFailure(cause: Throwable): Unit = {
        if (isEnabled(logLevels.onFailure))
          logLevels.onFailure match {
            case Logging.ErrorLevel => log.error(cause, "[{}] Upstream failed.", name)
            case level              =>
              log.log(
                level,
                "[{}] Upstream failed, cause: {}: {}",
                name,
                Logging.simpleName(cause.getClass),
                cause.getMessage)
          }

        super.onUpstreamFailure(cause)
      }

      override def onUpstreamFinish(): Unit = {
        if (isEnabled(logLevels.onFinish))
          log.log(logLevels.onFinish, "[{}] Upstream finished.", name)

        super.onUpstreamFinish()
      }

      override def onDownstreamFinish(cause: Throwable): Unit = {
        if (isEnabled(logLevels.onFinish))
          log.log(
            logLevels.onFinish,
            "[{}] Downstream finished, cause: {}: {}",
            name,
            Logging.simpleName(cause.getClass),
            cause.getMessage)

        super.onDownstreamFinish(cause: Throwable)
      }

      private def isEnabled(l: LogLevel): Boolean = l.asInt != OffInt

      setHandlers(in, out, this)
    }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] object Log {

  /**
   * Must be located here to be visible for implicit resolution, when [[Materializer]] is passed to [[Logging]]
   * More specific LogSource than `fromString`, which would add the ActorSystem name in addition to the supervision to the log source.
   */
  final val fromMaterializer = new LogSource[Materializer] {

    // do not expose private context classes (of OneBoundedInterpreter)
    override def getClazz(t: Materializer): Class[?] = classOf[Materializer]

    override def genString(t: Materializer): String = {
      try s"$DefaultLoggerName(${t.supervisor.path})"
      catch {
        case _: Exception => LogSource.fromString.genString(DefaultLoggerName)
      }
    }

  }

  private final val DefaultLoggerName = "org.apache.pekko.stream.Log"
  private final val OffInt = LogLevels.Off.asInt
  private final val DefaultLogLevels =
    LogLevels(onElement = Logging.DebugLevel, onFinish = Logging.DebugLevel, onFailure = Logging.ErrorLevel)
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final case class LogWithMarker[T](
    name: String,
    marker: T => LogMarker,
    extract: T => Any,
    logAdapter: Option[MarkerLoggingAdapter])
    extends SimpleLinearGraphStage[T] {

  override def toString = "LogWithMarker"

  // TODO more optimisations can be done here - prepare logOnPush function etc
  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with OutHandler with InHandler {

      import LogWithMarker._

      private var logLevels: LogLevels = _
      private var log: MarkerLoggingAdapter = _

      def decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

      override def preStart(): Unit = {
        logLevels = inheritedAttributes.get[LogLevels](DefaultLogLevels)
        log = logAdapter match {
          case Some(l) => l
          case _       =>
            implicit val logSource: LogSource[Materializer] = LogWithMarker.fromMaterializer
            Logging.withMarker(materializer.system, materializer)
        }
      }

      override def onPush(): Unit = {
        try {
          val elem = grab(in)
          if (isEnabled(logLevels.onElement))
            log.log(marker(elem), logLevels.onElement, log.format("[{}] Element: {}", name, extract(elem)))

          push(out, elem)
        } catch {
          case NonFatal(ex) =>
            decider(ex) match {
              case Supervision.Stop => failStage(ex)
              case _                => pull(in)
            }
        }
      }

      override def onPull(): Unit = pull(in)

      override def onUpstreamFailure(cause: Throwable): Unit = {
        if (isEnabled(logLevels.onFailure))
          logLevels.onFailure match {
            case Logging.ErrorLevel => log.error(cause, "[{}] Upstream failed.", name)
            case level              =>
              log.log(
                level,
                "[{}] Upstream failed, cause: {}: {}",
                name,
                Logging.simpleName(cause.getClass),
                cause.getMessage)
          }

        super.onUpstreamFailure(cause)
      }

      override def onUpstreamFinish(): Unit = {
        if (isEnabled(logLevels.onFinish))
          log.log(logLevels.onFinish, "[{}] Upstream finished.", name)

        super.onUpstreamFinish()
      }

      override def onDownstreamFinish(cause: Throwable): Unit = {
        if (isEnabled(logLevels.onFinish))
          log.log(
            logLevels.onFinish,
            "[{}] Downstream finished, cause: {}: {}",
            name,
            Logging.simpleName(cause.getClass),
            cause.getMessage)

        super.onDownstreamFinish(cause: Throwable)
      }

      private def isEnabled(l: LogLevel): Boolean = l.asInt != OffInt

      setHandlers(in, out, this)
    }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] object LogWithMarker {

  /**
   * Must be located here to be visible for implicit resolution, when [[Materializer]] is passed to [[Logging]]
   * More specific LogSource than `fromString`, which would add the ActorSystem name in addition to the supervision to the log source.
   */
  final val fromMaterializer = new LogSource[Materializer] {

    // do not expose private context classes (of OneBoundedInterpreter)
    override def getClazz(t: Materializer): Class[?] = classOf[Materializer]

    override def genString(t: Materializer): String = {
      try s"$DefaultLoggerName(${t.supervisor.path})"
      catch {
        case _: Exception => LogSource.fromString.genString(DefaultLoggerName)
      }
    }

  }

  private final val DefaultLoggerName = "org.apache.pekko.stream.LogWithMarker"
  private final val OffInt = LogLevels.Off.asInt
  private final val DefaultLogLevels =
    LogLevels(onElement = Logging.DebugLevel, onFinish = Logging.DebugLevel, onFailure = Logging.ErrorLevel)
}

@InternalApi private[pekko] object GroupedWeightedWithin {
  val groupedWeightedWithinTimer = "GroupedWeightedWithinTimer"
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final class GroupedWeightedWithin[T](
    val maxWeight: Long,
    val maxNumber: Int,
    val costFn: T => Long,
    val interval: FiniteDuration)
    extends GraphStage[FlowShape[T, Seq[T]]] {
  require(maxWeight > 0, "maxWeight must be greater than 0")
  require(maxNumber > 0, "maxNumber must be greater than 0")
  require(interval > Duration.Zero)

  val in = Inlet[T]("in")
  val out = Outlet[Seq[T]]("out")

  override def initialAttributes = DefaultAttributes.groupedWeightedWithin and SourceLocation.forLambda(costFn)

  val shape = FlowShape(in, out)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new TimerGraphStageLogic(shape) with InHandler with OutHandler {

      private var builder: VectorBuilder[T] = new VectorBuilder
      private var pending: T = null.asInstanceOf[T]
      private var pendingWeight: Long = 0L
      // A non-empty group is ready on the next pull if the timer fired, either limit was reached,
      // the next element did not fit, or upstream completed.
      private var pushEagerly = false
      private var groupEmitted = true
      private var finished = false
      private var totalWeight = 0L
      private var totalNumber = 0
      private var hasElements = false
      private lazy val decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider
      private val contextPropagation = ContextPropagation()

      override def preStart() = {
        scheduleWithFixedDelay(GroupedWeightedWithin.groupedWeightedWithinTimer, interval, interval)
        pull(in)
      }

      private def nextElement(elem: T): Unit = {
        // costFn is user code and may throw; honor supervision strategy.
        val cost =
          try costFn(elem)
          catch {
            case NonFatal(ex) =>
              decider(ex) match {
                case Supervision.Stop =>
                  failStage(ex)
                  return
                case Supervision.Resume =>
                  // skip the offending element and keep the current group
                  if (!hasBeenPulled(in)) pull(in)
                  return
                case Supervision.Restart =>
                  // drop the current group and reset the time window, then continue from a fresh accumulator
                  resetGroupState()
                  scheduleWithFixedDelay(GroupedWeightedWithin.groupedWeightedWithinTimer, interval, interval)
                  if (!hasBeenPulled(in)) pull(in)
                  return
              }
          }
        groupEmitted = false
        if (cost < 0L)
          failStage(new IllegalArgumentException(s"Negative weight [$cost] for element [$elem] is not allowed"))
        else {
          hasElements = true
          // if there is place (both weight and number) for `elem` in the current group
          // weights are not negative, so compare by subtraction: totalWeight + cost can overflow
          if (cost <= maxWeight - totalWeight && totalNumber + 1 <= maxNumber) {
            builder += elem
            totalWeight += cost
            totalNumber += 1;

            // if potentially there is a place (both weight and number) for one more element in the current group
            if (totalWeight < maxWeight && totalNumber < maxNumber) pull(in)
            else {
              if (!isAvailable(out)) {
                // we should emit group when downstream becomes available
                pushEagerly = true
                // we want to pull anyway, since we allow for zero weight elements
                // but since `emitGroup()` will pull internally (by calling `startNewGroup()`)
                // we also have to pull if downstream hasn't yet requested an element.
                pull(in)
              } else {
                scheduleWithFixedDelay(GroupedWeightedWithin.groupedWeightedWithinTimer, interval, interval)
                emitGroup()
              }
            }
          } else {
            // if there is a single heavy element that weighs more than the limit
            if (totalWeight == 0L && totalNumber == 0) {
              builder += elem
              totalWeight += cost
              totalNumber += 1;
              pushEagerly = true
            } else {
              pending = elem
              pendingWeight = cost
            }
            scheduleWithFixedDelay(GroupedWeightedWithin.groupedWeightedWithinTimer, interval, interval)
            tryCloseGroup()
          }
        }
      }

      private def resetGroupState(): Unit = {
        builder.clear()
        pending = null.asInstanceOf[T]
        pendingWeight = 0L
        pushEagerly = false
        groupEmitted = true
        totalWeight = 0L
        totalNumber = 0
        hasElements = false
      }

      private def tryCloseGroup(): Unit = {
        if (isAvailable(out)) emitGroup()
        else if (pending != null || finished) pushEagerly = true
      }

      private def emitGroup(): Unit = {
        groupEmitted = true
        contextPropagation.resumeContext()
        push(out, builder.result())
        if (finished) {
          builder = null // free for GC
          if (pending != null) emit(out, Vector(pending), () => completeStage())
          else completeStage()
        } else {
          builder.clear()
          startNewGroup()
        }
      }

      private def startNewGroup(): Unit = {
        if (pending != null) {
          totalWeight = pendingWeight
          totalNumber = 1
          pendingWeight = 0L
          builder += pending
          pending = null.asInstanceOf[T]
          groupEmitted = false
          pushEagerly = totalWeight >= maxWeight || totalNumber >= maxNumber
        } else {
          totalWeight = 0L
          totalNumber = 0
          hasElements = false
          pushEagerly = false
        }
        if (isAvailable(in)) nextElement(grab(in))
        else if (!hasBeenPulled(in)) pull(in)
      }

      override def onPush(): Unit = {
        contextPropagation.suspendContext()
        if (pending == null) nextElement(grab(in)) // otherwise keep the element for next round
      }

      override def onPull(): Unit = if (pushEagerly) emitGroup()

      override def onUpstreamFinish(): Unit = {
        finished = true
        if (groupEmitted) {
          builder = null // free for GC
          completeStage()
        } else tryCloseGroup()
      }

      override protected def onTimer(timerKey: Any) = if (hasElements) {
        if (isAvailable(out)) emitGroup()
        else pushEagerly = true
      }

      setHandlers(in, out, this)
    }
}

/**
 * INTERNAL API
 */
@InternalApi object Delay {
  private val TimerName = "DelayedTimer"
  private val DelayPrecisionMS = 10
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final class Delay[T](
    delayStrategySupplier: () => DelayStrategy[T],
    overflowStrategy: DelayOverflowStrategy)
    extends SimpleLinearGraphStage[T] {

  override def initialAttributes: Attributes = DefaultAttributes.delay

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new TimerGraphStageLogic(shape) with InHandler with OutHandler {
      import Delay._

      private val size = inheritedAttributes.mandatoryAttribute[InputBuffer].max

      private var delayStrategy = delayStrategySupplier()
      private lazy val decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

      // buffer has pairs of timestamp of expected push and element
      private val buffer = BufferImpl[(Long, T)](size, inheritedAttributes)

      private val onPushWhenBufferFull: () => Unit = overflowStrategy match {
        case EmitEarly =>
          () => {
            if (isAvailable(out)) {
              if (isTimerActive(TimerName)) {
                cancelTimer(TimerName)
              }

              push(out, buffer.dequeue()._2)
              grabAndPull()
              completeIfReady()
            } else {
              throw new IllegalStateException(
                "Was configured to emitEarly and got element when out is not ready and buffer is full, should not be possible.")
            }
          }
        case _: DropHead =>
          () => {
            buffer.dropHead()
            grabAfterHeadDrop()
          }
        case _: DropTail =>
          () => {
            buffer.dropTail()
            if (size == 1) grabAfterHeadDrop()
            else grabAndPull()
          }
        case _: DropBuffer =>
          () => {
            buffer.clear()
            grabAfterHeadDrop()
          }
        case _: Fail =>
          () => {
            failStage(new BufferOverflowException(s"Buffer overflow for delay operator (max capacity was: $size)!"))
          }
        case _: Backpressure =>
          () => {
            throw new IllegalStateException("Delay buffer must never overflow in Backpressure mode")
          }
      }

      def onPush(): Unit = {
        if (buffer.isFull)
          onPushWhenBufferFull()
        else {
          grabAndPull()
          // Resume/Restart may drop the current element, leaving the buffer empty.
          // Restart also recreates the stateful strategy for subsequent elements.
          if (!buffer.isEmpty && !isTimerActive(TimerName)) {
            val waitTime = nextElementWaitTime()
            if (waitTime <= DelayPrecisionMS && isAvailable(out)) {
              push(out, buffer.dequeue()._2)
              completeIfReady()
            } else
              scheduleOnce(TimerName, waitTime.millis)
          }
        }
      }

      private def shouldPull: Boolean =
        buffer.used < size || !overflowStrategy.isBackpressure ||
        // we can only emit early if output is ready
        (overflowStrategy == EmitEarly && isAvailable(out))

      private def grabAndPull(): Unit = {
        val element = grab(in)
        val delay =
          try delayStrategy.nextDelay(element)
          catch {
            case NonFatal(ex) =>
              decider(ex) match {
                case Supervision.Stop =>
                  failStage(ex)
                  return
                case Supervision.Resume =>
                  // Skip only the offending element, keep buffered elements and current strategy state.
                  if (shouldPull) pull(in)
                  return
                case Supervision.Restart =>
                  // Skip offending element and recreate the potentially stateful strategy.
                  delayStrategy = delayStrategySupplier()
                  if (shouldPull) pull(in)
                  return
              }
          }
        buffer.enqueue((System.nanoTime() + delay.toNanos, element))
        if (shouldPull) pull(in)
      }

      override def onUpstreamFinish(): Unit =
        completeIfReady()

      private def grabAfterHeadDrop(): Unit = {
        // The next head may already be buffered. Use its stored deadline, not the dropped element's timer.
        cancelTimer(TimerName)
        grabAndPull()
        if (isAvailable(out) && !buffer.isEmpty) {
          pushOrScheduleHead()
          completeIfReady()
        }
      }

      private def pushOrScheduleHead(): Unit = {
        val waitTime = nextElementWaitTime()
        if (waitTime <= DelayPrecisionMS)
          push(out, buffer.dequeue()._2)
        else
          scheduleOnce(TimerName, waitTime.millis)
      }

      def onPull(): Unit = {
        if (!isTimerActive(TimerName) && !buffer.isEmpty)
          pushOrScheduleHead()

        if (!isClosed(in) && !hasBeenPulled(in) && shouldPull)
          pull(in)

        completeIfReady()
      }

      setHandler(in, this)
      setHandler(out, this)

      def completeIfReady(): Unit = if (isClosed(in) && buffer.isEmpty) completeStage()

      private def nextElementWaitTime(): Long = {
        NANOSECONDS.toMillis(buffer.peek()._1 - System.nanoTime())
      }

      final override protected def onTimer(key: Any): Unit = {
        // A Resume/Restart skip (possibly via an overflow handler that already mutated the buffer) can
        // leave the buffer empty while this timer is still armed; guard against dequeuing an empty buffer.
        if (isAvailable(out) && !buffer.isEmpty)
          push(out, buffer.dequeue()._2)

        completeIfReady()
      }
    }

  override def toString = "Delay"
}

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] object TakeWithin {
  val takeWithinTimer = "TakeWithinTimer"
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final class TakeWithin[T](val timeout: FiniteDuration) extends SimpleLinearGraphStage[T] {

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new TimerGraphStageLogic(shape) with InHandler with OutHandler {
      def onPush(): Unit = push(out, grab(in))

      def onPull(): Unit = pull(in)

      setHandlers(in, out, this)

      final override protected def onTimer(key: Any): Unit = completeStage()

      override def preStart(): Unit = scheduleOnce(TakeWithin.takeWithinTimer, timeout)
    }

  override def toString = "TakeWithin"
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final class DropWithin[T](val timeout: FiniteDuration) extends SimpleLinearGraphStage[T] {
  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler {

      private val startNanoTime = System.nanoTime()
      private val timeoutInNano = timeout.toNanos

      def onPush(): Unit = {
        if (System.nanoTime() - startNanoTime <= timeoutInNano) {
          pull(in)
        } else {
          push(out, grab(in))
          // change the in handler to avoid System.nanoTime call after timeout
          setHandler(in,
            new InHandler {
              def onPush() = push(out, grab(in))
            })
        }
      }

      def onPull(): Unit = pull(in)

      setHandlers(in, out, this)

    }

  override def toString = "DropWithin"
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final class Reduce[T](val f: (T, T) => T) extends SimpleLinearGraphStage[T] {
  override def initialAttributes: Attributes = DefaultAttributes.reduce and SourceLocation.forLambda(f)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler { self =>
      override def toString = s"Reduce.Logic(aggregator=$aggregator)"

      private var aggregator: T = _
      private val empty: T = aggregator

      private def decider =
        inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

      def setInitialInHandler(): Unit = {
        // Initial input handler
        setHandler(in,
          new InHandler {
            override def onPush(): Unit = {
              aggregator = grab(in)
              pull(in)
              setHandler(in, self)
            }

            override def onUpstreamFinish(): Unit =
              failStage(new NoSuchElementException("reduce over empty stream"))
          })
      }

      @nowarn // compiler complaining about aggregator = _: T
      override def onPush(): Unit = {
        val elem = grab(in)
        try {
          aggregator = f(aggregator, elem)
        } catch {
          case NonFatal(ex) =>
            decider(ex) match {
              case Supervision.Stop    => failStage(ex)
              case Supervision.Restart =>
                aggregator = empty
                setInitialInHandler()
              case _ => ()

            }
        } finally {
          if (!isClosed(in)) pull(in)
        }
      }

      override def onPull(): Unit = pull(in)

      override def onUpstreamFinish(): Unit = {
        push(out, aggregator)
        completeStage()
      }

      setInitialInHandler()
      setHandler(out, self)
    }

  override def toString = "Reduce"
}

/**
 * INTERNAL API
 */
@InternalApi private[stream] object RecoverWith

@InternalApi private[pekko] final class RecoverWith[T, M](
    val maximumRetries: Int,
    val pf: PartialFunction[Throwable, Graph[SourceShape[T], M]])
    extends SimpleLinearGraphStage[T] {

  override def initialAttributes: Attributes = DefaultAttributes.recoverWith

  override def createLogic(attr: Attributes) =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      var attempt = 0
      private var javaRecoveryStream: java.util.stream.BaseStream[T, ?] = _

      override def postStop(): Unit = {
        val stream = javaRecoveryStream
        if (stream ne null) {
          javaRecoveryStream = null
          stream.close()
        }
      }

      override def onPush(): Unit = push(out, grab(in))
      override def onUpstreamFailure(ex: Throwable): Unit = onFailure(ex)

      override def onPull(): Unit = pull(in)

      @nowarn("msg=Any")
      @tailrec
      def onFailure(ex: Throwable): Unit = {
        import Collect.NotApplied
        if (maximumRetries < 0 || attempt < maximumRetries) {
          pf.applyOrElse(ex, NotApplied) match {
            case _: NotApplied.type                                                                               => failStage(ex)
            case source: Graph[SourceShape[T] @unchecked, M @unchecked] if TraversalBuilder.isEmptySource(source) =>
              completeStage()
            case source: Graph[SourceShape[T] @unchecked, M @unchecked] =>
              TraversalBuilder.getValuePresentedSource(source) match {
                case OptionVal.Some(graph) => graph match {
                    case singleSource: SingleSource[T @unchecked] => emit(out, singleSource.elem, () => completeStage())
                    case failed: FailedSource[T @unchecked]       =>
                      attempt += 1
                      onFailure(failed.failure)
                    case futureSource: FutureSource[T @unchecked] => futureSource.future.value match {
                        case Some(Success(elem)) => emit(out, elem, () => completeStage())
                        case Some(Failure(ex))   =>
                          attempt += 1
                          onFailure(ex)
                        case None =>
                          attempt += 1
                          switchTo(source)
                      }
                    case iterableSource: IterableSource[T @unchecked] =>
                      emitMultiple(out, iterableSource.elements, () => completeStage())
                    case iteratorSource: IteratorSource[T @unchecked] =>
                      emitMultiple(out, iteratorSource.createIterator(), () => completeStage())
                    case rangeSource: RangeSource[T @unchecked] =>
                      emitMultiple(out, rangeSource.range.iterator.asInstanceOf[Iterator[T]], () => completeStage())
                    case repeatSource: RepeatSource[T @unchecked] =>
                      emitMultiple(out, Iterator.continually(repeatSource.elem), () => completeStage())
                    case javaStreamSource: JavaStreamSource[T @unchecked, ?] =>
                      // Without materializing JavaStreamSource, this stage owns its Java stream.
                      javaRecoveryStream = javaStreamSource.open()
                      emitMultiple(out, javaRecoveryStream.spliterator(), () => completeStage())
                    case _ =>
                      attempt += 1
                      switchTo(source)
                  }
                case _ =>
                  attempt += 1
                  switchTo(source)
              }
            case _ => throw new IllegalStateException() // won't happen, compiler exhaustiveness check pleaser
          }
        } else
          failStage(ex)
      }

      def switchTo(source: Graph[SourceShape[T], M]): Unit = {
        val sinkIn = new SubSinkInlet[T]("RecoverWithSink") with InHandler with OutHandler { self =>
          override def onPush(): Unit = push(out, self.grab())
          override def onUpstreamFinish(): Unit = completeStage()
          override def onUpstreamFailure(ex: Throwable): Unit = onFailure(ex)

          override def onPull(): Unit = self.pull()
          override def onDownstreamFinish(cause: Throwable): Unit = self.cancel(cause)

          setHandler(self)
        }

        Source.fromGraph(source).runWith(sinkIn.sink)(interpreter.subFusingMaterializer)
        setHandler(out, sinkIn)
        if (isAvailable(out)) sinkIn.pull()
      }

      setHandlers(in, out, this)
    }

  override def toString: String = "RecoverWith"
}

/**
 * INTERNAL API
 */
@InternalApi private[stream] object ResourceMapper {
  def apply[In, Mat, R, T](flow: FlowOps[In, Mat])(
      create: () => R,
      f: (R, In) => T,
      close: R => Option[T],
      locationHint: AnyRef): flow.Repr[T] =
    flow
      .via(new StatefulMap[R, In, T](
        create,
        (resource, in) => (resource, f(resource, in)),
        resource => close(resource),
        locationHint))
      .withAttributes(DefaultAttributes.mapWithResource)
}

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] final class StatefulMap[S, In, Out](
    create: () => S,
    f: (S, In) => (S, Out),
    onComplete: S => Option[Out],
    locationHint: AnyRef)
    extends GraphStage[FlowShape[In, Out]] {
  def this(create: () => S, f: (S, In) => (S, Out), onComplete: S => Option[Out]) =
    this(create, f, onComplete, f)

  require(create != null, "create function should not be null")
  require(f != null, "f function should not be null")
  require(onComplete != null, "onComplete function should not be null")

  private val in = Inlet[In]("StatefulMap.in")
  private val out = Outlet[Out]("StatefulMap.out")
  override val shape: FlowShape[In, Out] = FlowShape(in, out)

  override protected def initialAttributes: Attributes = Attributes(SourceLocation.forLambda(locationHint))

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      lazy val decider: Decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

      private var state: S = _
      private var needInvokeOnCompleteCallback: Boolean = false

      override def preStart(): Unit = {
        state = create()
        needInvokeOnCompleteCallback = true
      }

      override def onPush(): Unit =
        try {
          val elem = grab(in)
          val (newState, newElem) = f(state, elem)
          state = newState
          push(out, newElem)
        } catch {
          case NonFatal(ex) =>
            decider(ex) match {
              case Supervision.Stop    => closeStateAndFail(ex)
              case Supervision.Resume  => pull(in)
              case Supervision.Restart => resetStateAndPull()
            }
        }

      override def onUpstreamFinish(): Unit = closeStateAndComplete()

      override def onUpstreamFailure(ex: Throwable): Unit = closeStateAndFail(ex)

      override def onDownstreamFinish(cause: Throwable): Unit = {
        closeState()
        super.onDownstreamFinish(cause)
      }

      private def resetStateAndPull(): Unit = {
        closeState() match {
          case Some(elem) => push(out, elem)
          case None       => pull(in)
        }
        state = create()
        needInvokeOnCompleteCallback = true
      }

      private def closeStateAndComplete(): Unit = {
        closeState() match {
          case Some(elem) => emit(out, elem, () => completeStage())
          case None       => completeStage()
        }
      }

      private def closeStateAndFail(ex: Throwable): Unit = {
        closeState() match {
          case Some(elem) => emit(out, elem, () => failStage(ex))
          case None       => failStage(ex)
        }
      }

      override def onPull(): Unit = pull(in)

      private def closeState(): Option[Out] =
        if (needInvokeOnCompleteCallback) {
          needInvokeOnCompleteCallback = false
          onComplete(state)
        } else None

      override def postStop(): Unit = { val _ = closeState() }

      setHandlers(in, out, this)
    }

  override def toString = "StatefulMap"
}

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] final class Gather[In, Out](factory: () => Gatherer[In, Out]) extends GraphStage[FlowShape[In, Out]] {
  require(factory != null, "factory should not be null")

  private val in = Inlet[In]("Gather.in")
  private val out = Outlet[Out]("Gather.out")
  override val shape: FlowShape[In, Out] = FlowShape(in, out)

  override def initialAttributes: Attributes = DefaultAttributes.gather and SourceLocation.forLambda(factory)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) with InHandler with OutHandler {
      private object FinalAction {
        final val None = 0
        final val Complete = 1
        final val Restart = 2
        final val Fail = 3
      }

      private lazy val decider: Decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider
      private val contextPropagation = ContextPropagation()
      private var inCallback = false
      private def requireActiveCallback(): Unit =
        if (!inCallback)
          throw new IllegalStateException("GatherCollector is only valid while the Gatherer callback is running")
      private val noopCollector = new GatherCollector[Out] {
        override def push(elem: Out): Unit = requireActiveCallback()
      }
      // Hot-path collector: buffers the first push to callbackFirst for exception-rollback safety.
      // Uses `callbackFirst eq null` as a sentinel instead of a separate boolean flag.
      // On a second push (multi-output): moves callbackFirst -> pendingFirst and enters multi-mode.
      private val singleCollector = new GatherCollector[Out] {
        override def push(elem: Out): Unit = {
          requireActiveCallback()
          ReactiveStreamsCompliance.requireNonNullElement(elem)
          if (hasPendingFirst) {
            // Already in multi mode: all pushes go directly to overflow queue.
            if (pendingOverflow eq null)
              pendingOverflow = new java.util.ArrayDeque[Out]()
            pendingOverflow.addLast(elem)
          } else {
            val cb = callbackFirst
            if (cb.asInstanceOf[AnyRef] eq null) {
              callbackFirst = elem
            } else {
              // Second output from this gather call: transition to multi mode.
              pendingFirst = cb
              hasPendingFirst = true
              callbackFirst = null.asInstanceOf[Out]
              multiMode = true
              if (pendingOverflow eq null)
                pendingOverflow = new java.util.ArrayDeque[Out]()
              pendingOverflow.addLast(elem)
            }
          }
        }
      }
      // Used only by invokeOnCompleteAndThen (always queues, never direct).
      private val pendingCollector = new GatherCollector[Out] {
        override def push(elem: Out): Unit = {
          requireActiveCallback()
          enqueuePendingOutput(elem)
        }
      }
      // callbackFirst serves as a sentinel: null = "no output buffered this gather call";
      // non-null = "one output is buffered, not yet pushed to downstream".
      // This eliminates the separate hasCallbackFirst boolean and its per-element writes.
      private var callbackFirst: Out = _
      private var pendingFirst: Out = _
      private var pendingOverflow: java.util.ArrayDeque[Out] = _
      private var hasPendingFirst = false
      private var multiMode = false
      private var gatherer: Gatherer[In, Out] = _
      private var oneToOneGatherer: OneToOneGatherer[In, Out] = _
      private var finalAction = FinalAction.None
      private var finalFailure: Throwable = null
      private var needInvokeOnCompleteCallback = false
      private var downstreamFinished = false

      override def preStart(): Unit = restartGatherer()

      override def onPush(): Unit =
        try {
          if (oneToOneGatherer ne null) onPushOneToOne()
          else onPushSingle()
        } catch {
          case NonFatal(ex) =>
            clearPending()
            if (!downstreamFinished)
              decider(ex) match {
                case Supervision.Stop    => invokeOnCompleteAndThen(FinalAction.Fail, ex)
                case Supervision.Resume  => maybePull()
                case Supervision.Restart => invokeOnCompleteAndThen(FinalAction.Restart)
              }
        }

      override def onPull(): Unit =
        if (hasPendingFirst) {
          if (multiMode)
            pushPendingMulti(shouldResumeContext = needInvokeOnCompleteCallback)
          else
            pushPendingSingle(shouldResumeContext = needInvokeOnCompleteCallback)
        } else maybePull()

      override def onUpstreamFinish(): Unit =
        if (hasPendingFirst) {
          if (finalAction != FinalAction.Fail)
            finalAction = FinalAction.Complete
        } else invokeOnCompleteAndThen(FinalAction.Complete)

      override def onUpstreamFailure(ex: Throwable): Unit =
        if (hasPendingFirst) {
          if (finalAction != FinalAction.Fail) {
            finalFailure = ex
            finalAction = FinalAction.Fail
          }
        } else invokeOnCompleteAndThen(FinalAction.Fail, ex)

      override def onDownstreamFinish(cause: Throwable): Unit = {
        downstreamFinished = true
        clearPending()
        finalAction = FinalAction.None
        finalFailure = null
        if (needInvokeOnCompleteCallback) {
          needInvokeOnCompleteCallback = false
          inCallback = true
          try gatherer.onComplete(noopCollector)
          finally inCallback = false
        }
        super.onDownstreamFinish(cause)
      }

      override def postStop(): Unit =
        try {
          if (needInvokeOnCompleteCallback) {
            needInvokeOnCompleteCallback = false
            inCallback = true
            try gatherer.onComplete(noopCollector)
            finally inCallback = false
          }
        } finally {
          clearPending()
          pendingOverflow = null
          finalFailure = null
          gatherer = null
          oneToOneGatherer = null
        }

      private def enqueuePendingOutput(elem: Out): Unit = {
        ReactiveStreamsCompliance.requireNonNullElement(elem)
        if (hasPendingFirst) {
          multiMode = true
          if (pendingOverflow eq null)
            pendingOverflow = new java.util.ArrayDeque[Out]()
          pendingOverflow.addLast(elem)
        } else {
          pendingFirst = elem
          hasPendingFirst = true
        }
      }

      private def onPushOneToOne(): Unit = {
        val elem = oneToOneGatherer.applyOne(grab(in))
        ReactiveStreamsCompliance.requireNonNullElement(elem)
        if (isAvailable(out))
          push(out, elem)
        else {
          pendingFirst = elem
          hasPendingFirst = true
          contextPropagation.suspendContext()
        }
      }

      // Optimised hot path for the common case (<=1 output per gather call, output available).
      // The callbackFirst sentinel eliminates the hasCallbackFirst boolean field and its writes.
      // Once an output satisfies the pull, wait for the next downstream demand.
      private def onPushSingle(): Unit = {
        val elem = grab(in)
        inCallback = true
        try gatherer(elem, singleCollector)
        finally inCallback = false
        val cb = callbackFirst
        if (cb.asInstanceOf[AnyRef] ne null) {
          // Exactly 1 output buffered: clear sentinel, then push.
          callbackFirst = null.asInstanceOf[Out]
          if (isAvailable(out)) {
            push(out, cb)
            if (finalAction != FinalAction.None) maybeRunFinalAction()
          } else {
            pendingFirst = cb
            hasPendingFirst = true
            contextPropagation.suspendContext()
          }
        } else if (hasPendingFirst && isAvailable(out)) {
          // 2+ outputs from this gather call (multi-output case).
          if (multiMode)
            pushPendingMulti(shouldResumeContext = false)
          else
            pushPendingSingle(shouldResumeContext = false)
        } else if (hasPendingFirst)
          contextPropagation.suspendContext()
        else
          maybePull() // 0 outputs: pull immediately for the next element
      }

      private def maybePull(): Unit =
        if (isAvailable(out) && !isClosed(in) && !hasBeenPulled(in))
          pull(in)

      private def restartGatherer(): Unit = {
        val newGatherer = factory()
        if (newGatherer eq null)
          throw new IllegalStateException("Gatherer factory must not return null")
        gatherer = newGatherer
        oneToOneGatherer = gatherer match {
          case one: OneToOneGatherer[In, Out] @unchecked => one
          case _                                         => null
        }
        multiMode = false
        pendingOverflow = null
        needInvokeOnCompleteCallback = true
      }

      private def clearPending(): Unit = {
        callbackFirst = null.asInstanceOf[Out]
        pendingFirst = null.asInstanceOf[Out]
        hasPendingFirst = false
        multiMode = false
        if (pendingOverflow ne null)
          pendingOverflow.clear()
      }

      private def pushPendingSingle(shouldResumeContext: Boolean): Unit = {
        if (shouldResumeContext && needInvokeOnCompleteCallback)
          contextPropagation.resumeContext()
        val elem = pendingFirst
        pendingFirst = null.asInstanceOf[Out]
        hasPendingFirst = false
        push(out, elem)
        maybeRunFinalAction()
      }

      private def pushPendingMulti(shouldResumeContext: Boolean): Unit = {
        if (shouldResumeContext && needInvokeOnCompleteCallback)
          contextPropagation.resumeContext()
        push(out, pendingFirst)
        if ((pendingOverflow ne null) && !pendingOverflow.isEmpty) {
          pendingFirst = pendingOverflow.removeFirst()
          if (needInvokeOnCompleteCallback)
            contextPropagation.suspendContext()
        } else {
          pendingFirst = null.asInstanceOf[Out]
          hasPendingFirst = false
          multiMode = false // reset to single-output fast path after draining overflow queue
          maybeRunFinalAction()
        }
      }

      private def maybeRunFinalAction(): Unit = {
        if (downstreamFinished || isClosed(out)) {
          finalAction = FinalAction.None
          finalFailure = null
        } else if (finalAction != FinalAction.None) {
          val action = finalAction
          val failure = finalFailure
          finalAction = FinalAction.None
          finalFailure = null
          if (needInvokeOnCompleteCallback) invokeOnCompleteAndThen(action, failure)
          else execute(action, failure)
        }
      }

      private def invokeOnCompleteAndThen(action: Int, failure: Throwable = null): Unit = {
        needInvokeOnCompleteCallback = false
        inCallback = true
        try gatherer.onComplete(pendingCollector)
        catch {
          case NonFatal(ex) =>
            clearPending()
            throw ex
        } finally inCallback = false
        if (hasPendingFirst) {
          finalAction = action
          finalFailure = failure
          if (isAvailable(out))
            if (multiMode)
              pushPendingMulti(shouldResumeContext = false)
            else
              pushPendingSingle(shouldResumeContext = false)
        } else
          execute(action, failure)
      }

      private def execute(action: Int, failure: Throwable): Unit =
        action match {
          case FinalAction.None     => maybePull()
          case FinalAction.Complete => completeStage()
          case FinalAction.Fail     => failStage(failure)
          case FinalAction.Restart  =>
            restartGatherer()
            maybePull()
        }

      setHandlers(in, out, this)
    }

  override def toString = "Gather"
}

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] final class StatefulMapConcat[In, Out](val factory: StatefulMapConcatAccumulatorFactory[In, Out])
    extends GraphStage[FlowShape[In, Out]] {
  val in = Inlet[In]("StatefulMapConcat.in")
  val out = Outlet[Out]("StatefulMapConcat.out")
  override val shape = FlowShape(in, out)

  def this(f: () => In => IterableOnce[Out]) = this {
    import StatefulMapConcatAccumulatorFactory._
    f match {
      case factory: StatefulMapConcatAccumulatorFactory[In, Out] @unchecked => factory
      case _                                                                => f.asFactory
    }
  }

  override def initialAttributes: Attributes = DefaultAttributes.statefulMapConcat and SourceLocation.forLambda(factory)

  def createLogic(inheritedAttributes: Attributes) = new GraphStageLogic(shape) with InHandler with OutHandler {
    private lazy val decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider
    private var currentIterator: Iterator[Out] = _
    private var accumulator: StatefulMapConcatAccumulator[In, Out] = factory.accumulator()
    private val contextPropagation = ContextPropagation()

    private def hasNext = if (currentIterator ne null) currentIterator.hasNext else false

    setHandlers(in, out, this)

    def pushPull(shouldResumeContext: Boolean): Unit =
      if (hasNext) {
        if (shouldResumeContext) contextPropagation.resumeContext()
        push(out, currentIterator.next())
        if (hasNext) {
          // suspend context for the next element
          contextPropagation.suspendContext()
        } else if (isClosed(in)) emitMaybeLastElementsAndComplete()
      } else if (!isClosed(in))
        pull(in)
      else emitMaybeLastElementsAndComplete()

    private def emitMaybeLastElementsAndComplete(): Unit = {
      val maybeElements = accumulator.onComplete()
      val maybeElementsItr = maybeElements.iterator
      if (maybeElementsItr.hasNext) {
        emitMultiple(out, maybeElementsItr, () => completeStage())
      } else {
        completeStage()
      }
    }

    override def onPush(): Unit =
      try {
        currentIterator = accumulator(grab(in)).iterator
        pushPull(shouldResumeContext = false)
      } catch handleException

    override def onUpstreamFinish(): Unit = if (!hasNext) emitMaybeLastElementsAndComplete()

    override def onPull(): Unit =
      try pushPull(shouldResumeContext = true)
      catch handleException

    private def handleException: Catcher[Unit] = {
      case NonFatal(ex) =>
        decider(ex) match {
          case Supervision.Stop   => failStage(ex)
          case Supervision.Resume =>
            if (isClosed(in)) emitMaybeLastElementsAndComplete()
            else if (!hasBeenPulled(in)) pull(in)
          case Supervision.Restart =>
            if (isClosed(in)) emitMaybeLastElementsAndComplete()
            else {
              restartState()
              if (!hasBeenPulled(in)) pull(in)
            }
        }
    }

    private def restartState(): Unit = {
      accumulator = factory.accumulator()
      currentIterator = null
    }
  }

  override def toString = "StatefulMapConcat"

}
