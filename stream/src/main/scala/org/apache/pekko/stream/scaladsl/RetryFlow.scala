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

package org.apache.pekko.stream.scaladsl

import scala.concurrent.duration._

import org.apache.pekko
import pekko.stream.impl.RetryFlowCoordinator

object RetryFlow {

  /**
   * API may change!
   *
   * Allows retrying individual elements in the stream with an exponential backoff.
   *
   * `decideRetry` receives the input to the current attempt and the response emitted by `flow`
   * for that attempt. It can supply a new input for the next attempt.
   *
   * The implementation of the `RetryFlow` requires that `flow` follows strict first-in-first-out and
   * one-in-one-out semantics, i.e., the [[pekko.stream.scaladsl.Flow Flow]] may neither filter elements,
   * nor emit more than one element per incoming element. The `RetryFlow` will fail if two elements
   * are emitted for one incoming element, and waits if the wrapped flow stays open without a response.
   *
   * Just one element will be emitted into the `flow` at any time.
   * Let's say the flow is handling an element, either first-time executing some calculation, or retrying.
   * The next element won't be emitted into the flow until the current element has been finished processing.
   * The last result is emitted when `decideRetry` declines a retry or after using up `maxRetries` retries.
   *
   * A retry is sent only after the backoff and when the wrapped flow can accept input. If the
   * wrapped flow stops accepting input normally, a final response, if present, is delivered without retrying.
   *
   * @param minBackoff minimum duration to backoff between issuing retries
   * @param maxBackoff maximum duration to backoff between issuing retries
   * @param randomFactor adds jitter to the retry delay. Use 0 for no jitter
   * @param maxRetries maximum number of retries per element after the initial attempt. Use 0 for no retries.
   *                   Any negative value lets `decideRetry` request retries without a count limit.
   * @param flow a flow to retry elements from
   * @param decideRetry retry condition decision function
   */
  def withBackoff[In, Out, Mat](
      minBackoff: FiniteDuration,
      maxBackoff: FiniteDuration,
      randomFactor: Double,
      maxRetries: Int,
      flow: Flow[In, Out, Mat])(decideRetry: (In, Out) => Option[In]): Flow[In, Out, Mat] =
    Flow.fromGraph {
      val retryCoordination = BidiFlow.fromGraph(
        new RetryFlowCoordinator[In, Out](minBackoff, maxBackoff, randomFactor, maxRetries, decideRetry))
      retryCoordination.joinMat(flow)(Keep.right)
    }

  /**
   * API may change!
   *
   * Allows retrying individual elements in the stream with an exponential backoff.
   *
   * `decideRetry` receives the input and context of the current attempt, and the response and
   * context emitted by `flow`. It can supply a new input and context for the next attempt.
   *
   * The implementation of the `RetryFlow` requires that `flow` follows one-in-one-out semantics,
   * the [[pekko.stream.scaladsl.FlowWithContext FlowWithContext]] may not filter elements,
   * nor emit more than one element per incoming element. The `RetryFlow` will fail if two elements
   * are emitted for one incoming element, and waits if the wrapped flow stays open without a response.
   *
   * Just one element will be emitted into the `flow` at any time.
   * The `flow` needs to emit an element before the next will be emitted to it.
   *
   * The wrapped `flow` and `decideRetry` take the additional context parameters which can be a context,
   * or used to control retrying with other information.
   *
   * A retry is sent only after the backoff and when the wrapped flow can accept input. If the
   * wrapped flow stops accepting input normally, a final response, if present, is delivered without retrying.
   *
   * @param minBackoff minimum duration to backoff between issuing retries
   * @param maxBackoff maximum duration to backoff between issuing retries
   * @param randomFactor adds jitter to the retry delay. Use 0 for no jitter
   * @param maxRetries maximum number of retries per element after the initial attempt. Use 0 for no retries.
   *                   Any negative value lets `decideRetry` request retries without a count limit.
   * @param flow a flow with context to retry elements from
   * @param decideRetry retry condition decision function
   */
  def withBackoffAndContext[In, CtxIn, Out, CtxOut, Mat](
      minBackoff: FiniteDuration,
      maxBackoff: FiniteDuration,
      randomFactor: Double,
      maxRetries: Int,
      flow: FlowWithContext[In, CtxIn, Out, CtxOut, Mat])(
      decideRetry: ((In, CtxIn), (Out, CtxOut)) => Option[(In, CtxIn)]): FlowWithContext[In, CtxIn, Out, CtxOut, Mat] =
    FlowWithContext.fromTuples {
      val retryCoordination = BidiFlow.fromGraph(
        new RetryFlowCoordinator[(In, CtxIn), (Out, CtxOut)](
          minBackoff,
          maxBackoff,
          randomFactor,
          maxRetries,
          decideRetry))

      retryCoordination.joinMat(flow)(Keep.right)
    }

}
