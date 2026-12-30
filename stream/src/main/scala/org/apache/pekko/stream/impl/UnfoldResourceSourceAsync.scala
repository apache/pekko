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

package org.apache.pekko.stream.impl

import scala.annotation.tailrec
import scala.concurrent.ExecutionContext.parasitic
import scala.concurrent.{ ExecutionContext, Future }
import scala.util.control.NonFatal
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.Done
import pekko.annotation.InternalApi
import pekko.stream.ActorAttributes.SupervisionStrategy
import pekko.stream.Attributes.SourceLocation
import pekko.stream._
import pekko.stream.impl.Stages.DefaultAttributes
import pekko.stream.stage._
import pekko.util.OptionVal

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final class UnfoldResourceSourceAsync[R, T](
    create: () => Future[R],
    readData: (R) => Future[Option[T]],
    close: (R) => Future[Done])
    extends GraphStage[SourceShape[T]] {
  val out = Outlet[T]("UnfoldResourceSourceAsync.out")
  override val shape = SourceShape(out)
  override def initialAttributes: Attributes =
    DefaultAttributes.unfoldResourceSourceAsync and SourceLocation.forLambda(create)

  def createLogic(inheritedAttributes: Attributes) =
    new GraphStageLogic(shape) with OutHandler {
      private lazy val decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider
      private implicit def ec: ExecutionContext = materializer.executionContext
      private var maybeResource: OptionVal[R] = OptionVal.none
      private var inFlightRead: Future[Option[T]] = _

      private val createdCallback = getAsyncCallback[Try[R]] {
        case Success(resource) =>
          require(resource != null, "`create` method should not return a null resource.")
          maybeResource = OptionVal(resource)
          if (isAvailable(out)) onPull()
        case Failure(t) => failStage(t)
      }.invokeWithFeedback _

      /**
       * Applies the supervision strategy to a failed read. Returns `true` when the strategy is to resume,
       * in which case the caller has to read again.
       */
      private def resumeAfter(ex: Throwable): Boolean = decider(ex) match {
        case Supervision.Stop =>
          failStage(ex)
          false
        case Supervision.Restart =>
          try {
            restartResource()
          } catch {
            case NonFatal(ex) => failStage(ex)
          }
          false
        case Supervision.Resume => true
      }

      private val readCallback = getAsyncCallback[Try[Option[T]]] { result =>
        inFlightRead = null
        if (handle(result)) onPull()
      }.invoke _

      /**
       * Returns `true` when the read failed and the supervision strategy is to resume,
       * in which case the caller has to read again.
       */
      private def handle(result: Try[Option[T]]): Boolean = result match {
        case Success(data) =>
          data match {
            case Some(d) => push(out, d)
            case None    =>
              // end of resource reached, lets close it
              maybeResource match {
                case OptionVal.Some(resource) =>
                  // Cleared before closing, so that the resource is closed only once, and a close that throws
                  // fails the stage here: it is not a failed read for the supervision strategy to decide on.
                  maybeResource = OptionVal.none
                  try {
                    close(resource).onComplete(getAsyncCallback[Try[Done]] {
                      case Success(Done) => completeStage()
                      case Failure(ex)   => failStage(ex)
                    }.invoke)(parasitic)
                  } catch {
                    case NonFatal(ex) => failStage(ex)
                  }

                case _ =>
                  // cannot happen, but for good measure
                  throw new IllegalStateException("Reached end of data but there is no open resource")
              }
          }
          false
        case Failure(t) => resumeAfter(t)
      }

      override def preStart(): Unit = createResource()

      // A loop, not a call from the failure handling back into onPull: with a resuming supervision strategy
      // any number of reads in a row may throw or return an already failed future.
      @tailrec
      final override def onPull(): Unit = maybeResource match {
        case OptionVal.Some(resource) =>
          val readAgain =
            try {
              val future = readData(resource)
              inFlightRead = future
              future.value match {
                case Some(value) =>
                  inFlightRead = null
                  handle(value)
                case None =>
                  future.onComplete(readCallback)(parasitic)
                  false
              }
            } catch {
              case NonFatal(ex) => resumeAfter(ex)
            }
          if (readAgain) onPull()

        case OptionVal.None =>
        // we got a pull but there is no open resource, we are either
        // currently creating/restarting then the read will be triggered when creating the
        // resource completes, or shutting down and then the pull does not matter anyway
        case _ => // unreachable, OptionVal.Some and OptionVal.None cover all cases
      }

      override def postStop(): Unit = maybeResource match {
        case OptionVal.Some(resource) =>
          val pendingRead = inFlightRead
          inFlightRead = null
          if (pendingRead ne null) pendingRead.onComplete(_ => close(resource))(parasitic)
          else close(resource)
        case _ => // do nothing
      }

      private def restartResource(): Unit = maybeResource match {
        case OptionVal.Some(resource) =>
          // wait for the resource to close before restarting
          close(resource).onComplete(getAsyncCallback[Try[Done]] {
            case Success(Done) => createResource()
            case Failure(ex)   => failStage(ex)
          }.invoke)(parasitic)
          maybeResource = OptionVal.none

        case _ => createResource()
      }

      private def createResource(): Unit = {
        create().onComplete { resource =>
          createdCallback(resource).failed.foreach {
            case _: StreamDetachedException =>
              // stream stopped before created callback could be invoked, we need
              // to close the resource if it was opened, to not leak it
              resource match {
                case Success(r) =>
                  close(r)
                case Failure(ex) =>
                  throw ex // failed to open but stream is stopped already
              }
            case _ => // we don't care here
          }
        }(parasitic)
      }

      setHandler(out, this)
    }

  override def toString = "UnfoldResourceSourceAsync"
}
