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

package org.apache.pekko.stream.scaladsl

import org.apache.pekko
import pekko.NotUsed
import pekko.stream.stage.{ GraphStage, GraphStageLogic }
import pekko.stream.{ Attributes, Inlet, RestartSettings, SinkShape }

/**
 * A RestartSink wraps a [[Sink]] that can be restarted when it cancels its input.
 *
 * They are useful for graphs that need to run for longer than the [[Sink]] can necessarily guarantee it will, for
 * example, for [[Sink]] streams that depend on a remote server that may crash or become partitioned. The
 * RestartSink ensures that the graph can continue running while the [[Sink]] restarts.
 */
object RestartSink {

  /**
   * Wrap a [[Sink]] so that it can restart after it cancels its input, using exponential backoff.
   *
   * By default, cancellation by the wrapped sink triggers a restart whether or not it carries a failure cause.
   * Set a predicate with `RestartSettings.withRestartOn` to limit which causes trigger a restart. If that predicate
   * rejects the cause or the restart limit has been reached, the wrapper cancels upstream with the same cause.
   * The wrapper does not check the wrapped sink's materialized value.
   *
   * If upstream completes or fails, the wrapped sink, if running, receives that signal and is not restarted.
   * You can send either signal by placing a [[KillSwitch]] immediately upstream.
   *
   * The restart process is inherently lossy, since there is no coordination between cancelling and the sending of
   * messages. When the wrapped [[Sink]] does cancel, this [[Sink]] will backpressure, however any elements already
   * sent may have been lost.
   *
   * This uses the same exponential backoff algorithm as [[pekko.pattern.BackoffOpts]].
   *
   * @param settings [[RestartSettings]] defining restart configuration
   * @param sinkFactory A factory for producing the [[Sink]] to wrap.
   */
  def withBackoff[T](settings: RestartSettings)(sinkFactory: () => Sink[T, ?]): Sink[T, NotUsed] =
    Sink.fromGraph(new RestartWithBackoffSink(sinkFactory, settings))
}

private final class RestartWithBackoffSink[T](sinkFactory: () => Sink[T, ?], restartSettings: RestartSettings)
    extends GraphStage[SinkShape[T]] { self =>

  val in = Inlet[T]("RestartWithBackoffSink.in")

  override def shape = SinkShape(in)
  override def createLogic(inheritedAttributes: Attributes) =
    new RestartWithBackoffLogic("Sink", shape, inheritedAttributes, restartSettings, onlyOnFailures = false) {
      override protected def logSource = self.getClass

      override protected def startGraph() = {
        val sourceOut = createSubOutlet(in)
        subFusingMaterializer.materialize(Source.fromGraph(sourceOut.source).to(sinkFactory()), inheritedAttributes)
      }

      override protected def backoff() = {
        setHandler(in, GraphStageLogic.EagerTerminateInput)
      }

      backoff()
    }
}
