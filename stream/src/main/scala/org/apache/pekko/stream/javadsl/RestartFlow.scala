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

import org.apache.pekko
import pekko.NotUsed
import pekko.japi.function.Creator
import pekko.stream.RestartSettings

/**
 * A RestartFlow wraps a [[Flow]] that gets restarted when it completes or fails.
 *
 * They are useful for graphs that need to run for longer than the [[Flow]] can necessarily guarantee it will, for
 * example, for [[Flow]] streams that depend on a remote server that may crash or become partitioned. The
 * RestartFlow ensures that the graph can continue running while the [[Flow]] restarts.
 */
object RestartFlow {

  /**
   * Wrap the given [[Flow]] with a [[Flow]] that will restart it when it fails or complete using an exponential
   * backoff.
   *
   * The wrapped [[Flow]] restarts when the restart settings allow it. Once termination of either end is
   * propagated without a restart, the other end can still finish, but will not trigger a restart.
   * Termination signals sent to this [[Flow]] are passed to the wrapped [[Flow]], if it is running,
   * without restarting it.
   *
   * When a restart is scheduled, both ends of the old wrapped [[Flow]] are terminated. In-flight elements may be
   * lost because cancellation and element delivery are not coordinated. During backoff, this [[Flow]] backpressures.
   *
   * This uses the same exponential backoff algorithm as [[pekko.pattern.BackoffOpts]].
   *
   * @param settings [[RestartSettings]] defining restart configuration
   * @param flowFactory A factory for producing the [[Flow]] to wrap.
   */
  def withBackoff[In, Out](settings: RestartSettings, flowFactory: Creator[? <: Flow[In, Out, ?]])
      : Flow[In, Out, NotUsed] =
    pekko.stream.scaladsl.RestartFlow
      .withBackoff(settings) { () =>
        flowFactory.create().asScala
      }
      .asJava

  /**
   * Wrap the given [[Flow]] with a [[Flow]] that will restart only when it fails that restarts
   * using an exponential backoff.
   *
   * The wrapped [[Flow]] restarts on an eligible failure while the restart budget remains.
   * Once termination of either end is propagated without a restart, the other end can still finish,
   * but will not trigger a restart. Termination signals sent to this [[Flow]] are passed to the wrapped
   * [[Flow]], if it is running, without restarting it.
   *
   * When a restart is scheduled, both ends of the old wrapped [[Flow]] are terminated. In-flight elements may be
   * lost because cancellation and element delivery are not coordinated. During backoff, this [[Flow]] backpressures.
   *
   * This uses the same exponential backoff algorithm as [[pekko.pattern.BackoffOpts]].
   *
   * @param settings [[RestartSettings]] defining restart configuration
   * @param flowFactory A factory for producing the [[Flow]] to wrap.
   */
  def onFailuresWithBackoff[In, Out](
      settings: RestartSettings,
      flowFactory: Creator[? <: Flow[In, Out, ?]]): Flow[In, Out, NotUsed] =
    pekko.stream.scaladsl.RestartFlow
      .onFailuresWithBackoff(settings) { () =>
        flowFactory.create().asScala
      }
      .asJava
}
