/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2019-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.impl

import scala.concurrent.duration._

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.pattern.RetrySupport
import pekko.stream.SubscriptionWithCancelException.NonFailureCancellation
import pekko.stream.stage._
import pekko.stream.{ Attributes, BidiShape, Inlet, Outlet }
import pekko.util.OptionVal

/**
 * INTERNAL API.
 *
 * ```
 *        externalIn
 *            |
 *            |
 *   +-> internalOut -->+
 *   |                  |
 *   |                 flow
 *   |                  |
 *   |     internalIn --+
 *   +<-yes- retry?
 *            |
 *            no
 *            |
 *       externalOut
 * ```
 */
@InternalApi private[pekko] final class RetryFlowCoordinator[In, Out](
    minBackoff: FiniteDuration,
    maxBackoff: FiniteDuration,
    randomFactor: Double,
    maxRetries: Int,
    decideRetry: (In, Out) => Option[In])
    extends GraphStage[BidiShape[In, In, Out, Out]] {

  private val externalIn = Inlet[In]("RetryFlow.externalIn")
  private val externalOut = Outlet[Out]("RetryFlow.externalOut")

  private val internalOut = Outlet[In]("RetryFlow.internalOut")
  private val internalIn = Inlet[Out]("RetryFlow.internalIn")

  override val shape: BidiShape[In, In, Out, Out] =
    BidiShape(externalIn, internalOut, internalIn, externalOut)

  override def createLogic(attributes: Attributes): GraphStageLogic = new TimerGraphStageLogic(shape) {

    import RetryFlowCoordinator.RetryCurrentElement

    private var elementInProgress: OptionVal[In] = OptionVal.none
    // Keep the latest result until the retry is sent; closing the wrapped flow can make the retry impossible.
    private var pendingRetryResult: OptionVal[Out] = OptionVal.none
    private var retryReady = false
    private var retryNo = 0

    setHandler(
      externalIn,
      new InHandler {
        override def onPush(): Unit = {
          val element = grab(externalIn)
          if (!wrappedInputClosed) {
            elementInProgress = OptionVal.Some(element)
            retryNo = 0
            push(internalOut, element)
          }
          // An already-queued cancellation will finish the stage; no attempt was sent.
        }

        override def onUpstreamFinish(): Unit =
          if (elementInProgress.isEmpty) {
            completeStage()
          }
      })

    setHandler(
      internalOut,
      new OutHandler {

        override def onPull(): Unit = {
          if (retryReady) {
            trySendRetry()
          } else if (elementInProgress.isEmpty && !hasBeenPulled(externalIn) && !isClosed(externalIn)) {
            pull(externalIn)
          }
        }

        override def onDownstreamFinish(cause: Throwable): Unit = {
          if (elementInProgress.isEmpty || !cause.isInstanceOf[NonFailureCancellation]) {
            if (pendingRetryResult.isDefined) cancelTimer(RetryCurrentElement)
            super.onDownstreamFinish(cause)
          } else if (pendingRetryResult.isDefined) {
            finishWrappedFlow()
          }
          // Otherwise, an element already sent to the flow can still produce its final result.
        }
      })

    setHandler(
      internalIn,
      new InHandler {
        override def onPush(): Unit = {
          val result = grab(internalIn)
          if (elementInProgress.isEmpty || pendingRetryResult.isDefined) {
            failStage(
              new IllegalStateException(
                s"inner flow emitted unexpected element $result; the flow must be one-in one-out"))
          } else if (retryNo == maxRetries || isClosed(internalOut)) {
            pushExternal(result)
          } else {
            decideRetry(elementInProgress.get, result) match {
              case None          => pushExternal(result)
              case Some(element) => planRetry(element, result)
            }
          }
        }

        override def onUpstreamFinish(): Unit = finishWrappedFlow()
      })

    setHandler(externalOut,
      new OutHandler {
        override def onPull(): Unit =
          // external demand
          if (!hasBeenPulled(internalIn)) pull(internalIn)
      })

    private def pushExternal(result: Out): Unit = {
      elementInProgress = OptionVal.none
      push(externalOut, result)
      if (isClosed(internalOut)) {
        completeStage()
      } else if (isClosed(externalIn)) {
        // Even with no more input, a queued wrapped-input cancellation may still carry a failure.
        if (!wrappedInputClosed) completeStage()
      } else if (isAvailable(internalOut) && !wrappedInputClosed) {
        pull(externalIn)
      }
    }

    private def planRetry(element: In, result: Out): Unit = {
      val delay = RetrySupport.calculateDelay(retryNo, minBackoff, maxBackoff, randomFactor)
      elementInProgress = OptionVal.Some(element)
      pendingRetryResult = OptionVal.Some(result)
      // An unlimited retry count must not wrap into a negative limit or reset the backoff.
      if (retryNo < Int.MaxValue) retryNo += 1
      pull(internalIn)
      scheduleOnce(RetryCurrentElement, delay)
    }

    // With fused ports, the wrapped inlet can be closed before our cancellation notification arrives.
    // GraphStageLogic.push would discard an element sent in that interval.
    private def wrappedInputClosed: Boolean = isDownstreamInletClosed(internalOut)

    private def trySendRetry(): Unit = {
      if (isAvailable(internalOut) && !wrappedInputClosed) {
        pendingRetryResult = OptionVal.none
        retryReady = false
        push(internalOut, elementInProgress.get)
      } else retryReady = true
    }

    private def finishWrappedFlow(): Unit = {
      if (pendingRetryResult.isDefined) {
        cancelTimer(RetryCurrentElement)
        val result = pendingRetryResult.get
        pendingRetryResult = OptionVal.none
        retryReady = false
        elementInProgress = OptionVal.none
        push(externalOut, result)
      }
      completeStage()
    }

    override def onTimer(timerKey: Any): Unit = trySendRetry()

  }
}

private object RetryFlowCoordinator {
  case object RetryCurrentElement
}
