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

package org.apache.pekko.pattern.internal

import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.SupervisorStrategy._
import pekko.actor.{ OneForOneStrategy, _ }
import pekko.annotation.InternalApi
import pekko.pattern.{
  BackoffReset,
  BackoffSupervisor,
  ForwardDeathLetters,
  ForwardTo,
  HandleBackoff,
  HandlingWhileStopped,
  ReplyWith,
  RetrySupport
}

/**
 * INTERNAL API
 *
 * Back-off supervisor that stops and starts a child actor when the child actor restarts.
 * This back-off supervisor is created by using ``org.apache.pekko.pattern.BackoffSupervisor.props``
 * with ``org.apache.pekko.pattern.BackoffOpts.onFailure``.
 */
@InternalApi private[pattern] class BackoffOnRestartSupervisor(
    val childProps: Props,
    val childName: String,
    minBackoff: FiniteDuration,
    maxBackoff: FiniteDuration,
    val reset: BackoffReset,
    randomFactor: Double,
    strategy: OneForOneStrategy,
    handlingWhileStopped: HandlingWhileStopped)
    extends Actor
    with HandleBackoff
    with ActorLogging {

  import BackoffSupervisor._
  import context._

  private val withinTimeRangeNanos: Long =
    if (strategy.withinTimeRange.isFinite && strategy.withinTimeRange >= Duration.Zero)
      strategy.withinTimeRange.toNanos
    else -1L

  private var restartWindowStartNanos: Long = 0L

  private def isWithinTimeRangeElapsed: Boolean =
    withinTimeRangeNanos >= 0L && restartCount > 0 &&
    (System.nanoTime() - restartWindowStartNanos) > withinTimeRangeNanos

  override val supervisorStrategy: OneForOneStrategy = {
    val decider = super.supervisorStrategy.decider
    OneForOneStrategy(strategy.maxNrOfRetries, strategy.withinTimeRange, strategy.loggingEnabled) {
      case ex =>
        val defaultDirective: Directive =
          decider.applyOrElse(ex, (_: Any) => Escalate)

        strategy.decider.applyOrElse(ex, (_: Any) => defaultDirective) match {
          // Whatever the final Directive is, we will translate all Restarts
          // to our own Restarts, which involves stopping the child.
          case Restart =>
            if (withinTimeRangeNanos >= 0L) {
              val now = System.nanoTime()
              if (restartCount == 0) {
                restartWindowStartNanos = now
              } else if ((now - restartWindowStartNanos) > withinTimeRangeNanos) {
                restartCount = 0
                restartWindowStartNanos = now
              }
            }
            val nextRestartCount = restartCount + 1
            val childRef = sender()
            if (strategy.maxNrOfRetries >= 0 && nextRestartCount > strategy.maxNrOfRetries) {
              // If we've exceeded the maximum # of retries allowed by the Strategy, die.
              log.debug(
                s"Terminating on restart #{} which exceeds max allowed restarts ({})",
                nextRestartCount,
                strategy.maxNrOfRetries)
              become(receive)
              stop(self)
            } else {
              become(waitChildTerminatedBeforeBackoff(childRef).orElse(handleWithinTimeRange).orElse(handleBackoff))
            }
            Stop

          case other => other
        }
    }
  }

  def waitChildTerminatedBeforeBackoff(childRef: ActorRef): Receive = {
    case Terminated(`childRef`) =>
      become(receive)
      child = None
      val restartDelay = RetrySupport.calculateDelay(restartCount, minBackoff, maxBackoff, randomFactor)
      context.system.scheduler.scheduleOnce(restartDelay, self, BackoffSupervisor.StartChild)
      restartCount += 1

    case StartChild               => // Ignore it, we will schedule a new one once current child terminated.
    case _: AutoResetRestartCount => // Ignore it, current child is already terminating.
  }

  def onTerminated: Receive = {
    case Terminated(c) =>
      log.debug("Terminating, because child [{}] terminated itself", c)
      stop(self)
  }

  private def handleWithinTimeRange: Receive = {
    case StartChild =>
      if (isWithinTimeRangeElapsed) restartCount = 0
      handleBackoff(StartChild)
    case GetRestartCount =>
      sender() ! RestartCount(if (isWithinTimeRangeElapsed) 0 else restartCount)
  }

  def receive: Receive = onTerminated.orElse(handleWithinTimeRange).orElse(handleBackoff)

  protected def handleMessageToChild(msg: Any): Unit = child match {
    case Some(c) =>
      c.forward(msg)
    case None =>
      handlingWhileStopped match {
        case ForwardDeathLetters => context.system.deadLetters.forward(msg)
        case ForwardTo(h)        => h.forward(msg)
        case ReplyWith(r)        => sender() ! r
      }
  }
}
