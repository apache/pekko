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

package org.apache.pekko.stream.javadsl

import java.util.Objects

import org.apache.pekko.annotation.{ DoNotInherit, InternalApi }
import org.apache.pekko.japi.function
import org.apache.pekko.stream.scaladsl

/**
 * Collector passed to [[Gatherer]] for emitting output elements.
 *
 * The collector is only valid while the current [[Gatherer]] callback is running.
 * Emitted elements MUST NOT be `null`.
 *
 * @since 2.1.0
 */
@DoNotInherit
trait GatherCollector[-Out] extends function.Procedure[Out] {
  def push(elem: Out): Unit

  final override def apply(param: Out): Unit = push(param)
}

/**
 * A stateful gatherer for the `gather` operator.
 *
 * A new gatherer instance is created for each materialization and on each supervision restart.
 * It can keep mutable state in fields or via captured variables.
 *
 * @since 2.1.0
 */
@FunctionalInterface
trait Gatherer[-In, Out] extends function.Procedure2[In, GatherCollector[Out]] {

  /**
   * Called once whenever the stage terminates or restarts: on upstream completion, upstream failure,
   * supervision stop or restart, downstream cancellation, or abrupt stage termination.
   *
   * Elements pushed to the collector are drained before failure, completion, or restart.
   * They are ignored on downstream cancellation and abrupt termination.
   */
  @throws[Exception]
  def onComplete(collector: GatherCollector[Out]): Unit = ()
}

/**
 * Factory methods for [[Gatherer]].
 *
 * @since 2.1.0
 */
object Gatherers {

  /**
   * Creates a specialized `Gatherer` for one-to-one transformations (exactly one output per input).
   *
   * This variant maps inputs without invoking the collector while still supporting mutable state and
   * the `onComplete` callback.
   *
   * @param f the one-to-one transformation function
   * @since 2.1.0
   */
  def oneToOne[In, Out](f: function.Function[? >: In, ? <: Out]): Gatherer[In, Out] = {
    Objects.requireNonNull(f, "f should not be null")
    new OneToOneGathererImpl[In, Out](f)
  }

  /**
   * Creates a specialized `Gatherer` for one-to-one transformations with an `onComplete` callback.
   *
   * @param f the one-to-one transformation function
   * @param onComplete callback invoked when the stage terminates or restarts
   * @since 2.1.0
   */
  def oneToOne[In, Out](
      f: function.Function[? >: In, ? <: Out],
      onComplete: function.Effect): Gatherer[In, Out] = {
    Objects.requireNonNull(f, "f should not be null")
    Objects.requireNonNull(onComplete, "onComplete should not be null")
    new OneToOneGathererImpl[In, Out](f, onComplete)
  }

  /**
   * INTERNAL API
   */
  @InternalApi
  private[pekko] def toScala[In, Out](
      create: function.Creator[? <: Gatherer[In, Out]]): () => scaladsl.Gatherer[In, Out] = {
    Objects.requireNonNull(create, "create should not be null")
    () =>
      create.create() match {
        case null                                          => null
        case one: OneToOneGathererImpl[In, Out] @unchecked =>
          new scaladsl.OneToOneGatherer[In, Out] {
            override def applyOne(in: In): Out = one.applyOne(in)
            override def onComplete(collector: scaladsl.GatherCollector[Out]): Unit = one.complete()
          }
        case gatherer => new ScalaGathererAdapter(gatherer)
      }
  }

  private final class ScalaGathererAdapter[In, Out](gatherer: Gatherer[In, Out])
      extends scaladsl.Gatherer[In, Out] {
    private var currentCollector: scaladsl.GatherCollector[Out] = _
    private val javaCollector = new GatherCollector[Out] {
      override def push(elem: Out): Unit = {
        if (currentCollector eq null)
          throw new IllegalStateException("GatherCollector is only valid while the Gatherer callback is running")
        currentCollector.push(elem)
      }
    }

    override def apply(in: In, collector: scaladsl.GatherCollector[Out]): Unit = {
      currentCollector = collector
      try gatherer.apply(in, javaCollector)
      finally currentCollector = null
    }

    override def onComplete(collector: scaladsl.GatherCollector[Out]): Unit = {
      currentCollector = collector
      try gatherer.onComplete(javaCollector)
      finally currentCollector = null
    }
  }

  private final class OneToOneGathererImpl[In, Out](
      f: function.Function[? >: In, ? <: Out],
      onCompleteCallback: function.Effect = null)
      extends Gatherer[In, Out] {
    def applyOne(in: In): Out = f.apply(in)

    override def apply(in: In, collector: GatherCollector[Out]): Unit = collector.push(applyOne(in))

    def complete(): Unit =
      if (onCompleteCallback ne null) onCompleteCallback.apply()

    override def onComplete(collector: GatherCollector[Out]): Unit = complete()
  }
}
