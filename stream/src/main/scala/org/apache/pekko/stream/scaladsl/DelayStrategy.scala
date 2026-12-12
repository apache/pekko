/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2018-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.scaladsl

import scala.concurrent.duration.{ Duration, FiniteDuration }

/**
 * Allows to manage delay. Can be stateful to compute delay for any sequence
 * of elements, as instances are not shared among running streams and all
 * elements go through nextDelay(), updating state and returning delay for that
 * element.
 */
trait DelayStrategy[-T] {

  /**
   * Returns delay for ongoing element, `Duration.Zero` means passing without delay
   */
  def nextDelay(elem: T): FiniteDuration

}

object DelayStrategy {

  /**
   * Fixed delay strategy, always returns constant delay for any element.
   * @param delay value of the delay
   */
  def fixedDelay(delay: FiniteDuration): DelayStrategy[Any] = (_: Any) => delay

  /**
   * Strategy with linear increasing delay.
   * It starts with `initialDelay` for each element,
   * increases by `increaseStep` every time when `needsIncrease` returns `true` up to `maxDelay`,
   * when `needsIncrease` returns `false` it resets to `initialDelay`.
   * @param increaseStep step by which delay is increased
   * @param needsIncrease if `true` delay increases, if `false` delay resets to `initialDelay`
   * @param initialDelay initial delay for each of elements
   * @param maxDelay inclusive upper bound; may equal `initialDelay`
   */
  def linearIncreasingDelay[T](
      increaseStep: FiniteDuration,
      needsIncrease: T => Boolean,
      initialDelay: FiniteDuration = Duration.Zero,
      maxDelay: Duration = Duration.Inf): DelayStrategy[T] = {
    require(increaseStep > Duration.Zero, "Increase step must be positive")
    require(maxDelay >= initialDelay, "Initial delay may not exceed max delay")

    if (initialDelay == maxDelay) { elem =>
      // The delay is fixed, but the user predicate may still have effects or fail.
      val _ = needsIncrease(elem)
      initialDelay
    } else new DelayStrategy[T] {

      // Compare before adding: even a capped increase may overflow FiniteDuration.
      // With a negative cap, subtracting the step itself could underflow. When
      // even the first sum exceeds that cap, no finite delay can be incremented.
      private val lastUncapped =
        if (maxDelay < Duration.Zero && increaseStep > maxDelay - initialDelay) Duration.MinusInf
        else maxDelay - increaseStep

      private var delay: FiniteDuration = initialDelay

      override def nextDelay(elem: T): FiniteDuration = {
        delay =
          if (!needsIncrease(elem)) initialDelay
          else
            maxDelay match {
              // On an exact hit keep the sum's time unit, as the old minimum did.
              case cap: FiniteDuration if delay > lastUncapped => cap
              case _                                           => delay + increaseStep
            }
        delay
      }

    }

  }

}
