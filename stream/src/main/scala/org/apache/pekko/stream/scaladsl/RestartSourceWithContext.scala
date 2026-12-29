/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.scaladsl

import org.apache.pekko
import pekko.NotUsed
import pekko.stream.RestartSettings

/**
 * A RestartSourceWithContext wraps a [[SourceWithContext]] that gets restarted when it completes or fails.
 *
 * They are useful for graphs that need to run for longer than the [[SourceWithContext]] can necessarily guarantee it
 * will, for example, for [[SourceWithContext]] streams that depend on a remote service to which connectivity may be
 * lost (crash or partition). The RestartSourceWithContext ensures that the graph can continue running while the
 * [[SourceWithContext]] restarts.
 *
 * @since 2.1.0
 */
object RestartSourceWithContext {

  /**
   * Wrap the given [[SourceWithContext]] with a [[SourceWithContext]] that will restart it when it fails or completes
   * using an exponential backoff.
   *
   * The returned [[SourceWithContext]] will not emit a complete or failure as long as maxRestarts is not reached,
   * since the completion or failure of the wrapped [[SourceWithContext]] is handled by restarting it. The wrapped
   * [[SourceWithContext]] can however be cancelled by cancelling the returned [[SourceWithContext]]. When that
   * happens, the wrapped [[SourceWithContext]], if currently running, will be cancelled and will not be restarted.
   *
   * This uses the same exponential backoff algorithm as [[pekko.pattern.BackoffOpts]].
   *
   * @param settings [[RestartSettings]] defining restart configuration
   * @param sourceFactory A factory for producing the [[SourceWithContext]] to wrap
   * @since 2.1.0
   */
  def withBackoff[T, C](settings: RestartSettings)(
      sourceFactory: () => SourceWithContext[T, C, ?]): SourceWithContext[T, C, NotUsed] = {
    val underlyingFactory = () => sourceFactory().asSource
    SourceWithContext.fromTuples(
      Source.fromGraph(new RestartWithBackoffSource(underlyingFactory, settings, onlyOnFailures = false)))
  }

  /**
   * Wrap the given [[SourceWithContext]] with a [[SourceWithContext]] that will restart it when it fails using an
   * exponential backoff.
   *
   * The returned [[SourceWithContext]] will not emit a failure as long as maxRestarts is not reached, since the
   * failure of the wrapped [[SourceWithContext]] is handled by restarting it. The wrapped [[SourceWithContext]] can
   * however be cancelled by cancelling the returned [[SourceWithContext]]. When that happens, the wrapped
   * [[SourceWithContext]], if currently running, will be cancelled and will not be restarted.
   *
   * This uses the same exponential backoff algorithm as [[pekko.pattern.BackoffOpts]].
   *
   * @param settings [[RestartSettings]] defining restart configuration
   * @param sourceFactory A factory for producing the [[SourceWithContext]] to wrap
   * @since 2.1.0
   */
  def onFailuresWithBackoff[T, C](settings: RestartSettings)(
      sourceFactory: () => SourceWithContext[T, C, ?]): SourceWithContext[T, C, NotUsed] = {
    val underlyingFactory = () => sourceFactory().asSource
    SourceWithContext.fromTuples(
      Source.fromGraph(new RestartWithBackoffSource(underlyingFactory, settings, onlyOnFailures = true)))
  }
}
