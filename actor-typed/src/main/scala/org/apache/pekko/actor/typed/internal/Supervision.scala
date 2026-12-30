/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2016-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.actor.typed
package internal

import java.util.concurrent.ThreadLocalRandom

import scala.annotation.nowarn
import scala.concurrent.duration.Deadline
import scala.concurrent.duration.FiniteDuration
import scala.reflect.ClassTag
import scala.util.Try
import scala.util.control.Exception.Catcher
import scala.util.control.NonFatal

import org.apache.pekko
import pekko.actor.DeadLetterSuppression
import pekko.actor.Dropped
import pekko.actor.typed.BehaviorInterceptor.PreStartTarget
import pekko.actor.typed.BehaviorInterceptor.ReceiveTarget
import pekko.actor.typed.BehaviorInterceptor.SignalTarget
import pekko.actor.typed.SupervisorStrategy._
import pekko.actor.typed.scaladsl.Behaviors
import pekko.actor.typed.scaladsl.StashBuffer
import pekko.annotation.InternalApi
import pekko.event.Logging
import pekko.util.OptionVal

import org.slf4j.event.Level

/**
 * INTERNAL API
 */
@InternalApi private[pekko] object Supervisor {
  def apply[T, Thr <: Throwable](initialBehavior: Behavior[T], strategy: SupervisorStrategy)(
      implicit ev: ClassTag[Thr]): Behavior[T] =
    applyWithExternalStash(initialBehavior, strategy, RestartSupervisor.NoExternalStash)

  private[pekko] def applyWithExternalStash[T, Thr <: Throwable](
      initialBehavior: Behavior[T],
      strategy: SupervisorStrategy,
      hasExternalStash: () => Boolean)(implicit ev: ClassTag[Thr]): Behavior[T] = {
    if (initialBehavior.isInstanceOf[scaladsl.AbstractBehavior[?]] ||
      initialBehavior
        .isInstanceOf[javadsl.AbstractBehavior[?]]) {
      throw new IllegalArgumentException(
        "The supervised Behavior must not be a AbstractBehavior instance directly," +
        "because a different instance should be created when it is restarted. Wrap in Behaviors.setup.")
    }

    strategy match {
      case r: RestartOrBackoff =>
        Behaviors.intercept[Any, T](() => new RestartSupervisor(initialBehavior, r, hasExternalStash))(
          initialBehavior).narrow
      case r: Resume =>
        // stateless so safe to share
        Behaviors.intercept[Any, T](() => new ResumeSupervisor(r))(initialBehavior).narrow
      case r: Stop =>
        // stateless so safe to share
        Behaviors.intercept[Any, T](() => new StopSupervisor(initialBehavior, r))(initialBehavior).narrow
    }
  }
}

/**
 * INTERNAL API
 */
@InternalApi
private abstract class AbstractSupervisor[I, Thr <: Throwable](strategy: SupervisorStrategy)(implicit ev: ClassTag[Thr])
    extends BehaviorInterceptor[Any, I] {

  private val throwableClass = implicitly[ClassTag[Thr]].runtimeClass

  protected def isInstanceOfTheThrowableClass(t: Throwable): Boolean =
    throwableClass.isAssignableFrom(UnstashException.unwrap(t).getClass)

  override def isSame(other: BehaviorInterceptor[Any, Any]): Boolean = {
    other match {
      case as: AbstractSupervisor[?, ?] if throwableClass == as.throwableClass => true
      case _                                                                   => false
    }
  }

  override def aroundStart(ctx: TypedActorContext[Any], target: PreStartTarget[I]): Behavior[I] = {
    try {
      target.start(ctx)
    } catch handleExceptionOnStart(ctx, target)
  }

  override def aroundSignal(ctx: TypedActorContext[Any], signal: Signal, target: SignalTarget[I]): Behavior[I] = {
    try {
      target(ctx, signal)
    } catch handleSignalException(ctx, target)
  }

  def log(ctx: TypedActorContext[?], t: Throwable): Unit =
    log(ctx, t, errorCount = -1)

  def log(ctx: TypedActorContext[?], t: Throwable, errorCount: Int): Unit = {
    if (strategy.loggingEnabled) {
      val unwrapped = UnstashException.unwrap(t)
      val errorCountStr = if (errorCount >= 0) s" [$errorCount]" else ""
      val logMessage = s"Supervisor $this saw failure$errorCountStr: ${unwrapped.getMessage}"
      val logger = ctx.asScala.log
      val logLevel = strategy match {
        case b: Backoff => if (errorCount > b.criticalLogLevelAfter) b.criticalLogLevel else strategy.logLevel
        case _          => strategy.logLevel
      }
      logLevel match {
        case Level.ERROR => logger.error(logMessage, unwrapped)
        case Level.WARN  => logger.warn(logMessage, unwrapped)
        case Level.INFO  => logger.info(logMessage, unwrapped)
        case Level.DEBUG => logger.debug(logMessage, unwrapped)
        case Level.TRACE => logger.trace(logMessage, unwrapped)
      }
    }
  }

  def dropped(ctx: TypedActorContext[?], signalOrMessage: Any): Unit = {
    import pekko.actor.typed.scaladsl.adapter._
    ctx.asScala.system.toClassic.eventStream
      .publish(Dropped(signalOrMessage, s"Stash is full in [${getClass.getSimpleName}]", ctx.asScala.self.toClassic))
  }

  protected def handleExceptionOnStart(ctx: TypedActorContext[Any], target: PreStartTarget[I]): Catcher[Behavior[I]]
  protected def handleSignalException(ctx: TypedActorContext[Any], target: SignalTarget[I]): Catcher[Behavior[I]]
  protected def handleReceiveException(ctx: TypedActorContext[Any], target: ReceiveTarget[I]): Catcher[Behavior[I]]

  override def toString: String = Logging.simpleName(getClass)
}

/**
 * For cases where O == I for BehaviorInterceptor.
 */
private abstract class SimpleSupervisor[T, Thr <: Throwable: ClassTag](ss: SupervisorStrategy)
    extends AbstractSupervisor[T, Thr](ss) {

  override def aroundReceive(ctx: TypedActorContext[Any], msg: Any, target: ReceiveTarget[T]): Behavior[T] = {
    try {
      target(ctx, msg.asInstanceOf[T])
    } catch handleReceiveException(ctx, target)
  }

  protected def handleException(@nowarn("msg=never used") ctx: TypedActorContext[Any]): Catcher[Behavior[T]] = {
    case NonFatal(t) if isInstanceOfTheThrowableClass(t) =>
      BehaviorImpl.failed(t)
  }

  // convenience if target not required to handle exception
  protected def handleExceptionOnStart(ctx: TypedActorContext[Any], target: PreStartTarget[T]): Catcher[Behavior[T]] =
    handleException(ctx)
  protected def handleSignalException(ctx: TypedActorContext[Any], target: SignalTarget[T]): Catcher[Behavior[T]] =
    handleException(ctx)
  protected def handleReceiveException(ctx: TypedActorContext[Any], target: ReceiveTarget[T]): Catcher[Behavior[T]] =
    handleException(ctx)
}

private class StopSupervisor[T, Thr <: Throwable: ClassTag](@nowarn("msg=never used") initial: Behavior[T],
    strategy: Stop)
    extends SimpleSupervisor[T, Thr](strategy) {

  override def handleException(ctx: TypedActorContext[Any]): Catcher[Behavior[T]] = {
    case NonFatal(t) if isInstanceOfTheThrowableClass(t) =>
      log(ctx, t)
      BehaviorImpl.failed(t)
  }
}

private class ResumeSupervisor[T, Thr <: Throwable: ClassTag](ss: Resume) extends SimpleSupervisor[T, Thr](ss) {
  override protected def handleException(ctx: TypedActorContext[Any]): Catcher[Behavior[T]] = {
    case NonFatal(t) if isInstanceOfTheThrowableClass(t) =>
      log(ctx, t)
      t match {
        case e: UnstashException[T] @unchecked => e.behavior
        case _                                 => Behaviors.same
      }
  }
}

private object RestartSupervisor {

  val NoExternalStash: () => Boolean = () => false

  /**
   * Calculates an exponential back off delay.
   */
  def calculateDelay(
      restartCount: Int,
      minBackoff: FiniteDuration,
      maxBackoff: FiniteDuration,
      randomFactor: Double): FiniteDuration = {
    val rnd = 1.0 + ThreadLocalRandom.current().nextDouble() * randomFactor
    val calculatedDuration = Try(maxBackoff.min(minBackoff * math.pow(2, restartCount)) * rnd).getOrElse(maxBackoff)
    calculatedDuration match {
      case f: FiniteDuration => f
      case _                 => maxBackoff
    }
  }

  final case class ScheduledRestart(owner: RestartSupervisor[?, ? <: Throwable])
      extends Signal
      with DeadLetterSuppression
  final case class ResetRestartCount(current: Int, owner: RestartSupervisor[?, ? <: Throwable])
      extends Signal
      with DeadLetterSuppression
}

private class RestartSupervisor[T, Thr <: Throwable](
    initial: Behavior[T],
    strategy: RestartOrBackoff,
    hasExternalStash: () => Boolean)(implicit ev: ClassTag[Thr])
    extends AbstractSupervisor[T, Thr](strategy) {
  import RestartSupervisor._

  def this(initial: Behavior[T], strategy: RestartOrBackoff)(implicit ev: ClassTag[Thr]) =
    this(initial, strategy, RestartSupervisor.NoExternalStash)(ev)

  private var restartingInProgress: OptionVal[(StashBuffer[Any], Set[ActorRef[Nothing]])] = OptionVal.None
  private var restartCount: Int = 0
  private var gotScheduledRestart = true
  private var deadline: OptionVal[Deadline] = OptionVal.None
  private var receivedPoisonPill = false
  // Single-shot flag set only when returning a terminal StoppedBehavior from restartCompleted
  // or after PreRestart in prepareRestart, so ComposedStoppingBehavior does not forward PostStop
  // to the stale previous target (Behaviors.empty or an already PreRestart-ed generation).
  private var suppressTargetPostStop = false

  private def deadlineHasTimeLeft: Boolean = deadline match {
    case OptionVal.Some(d) => d.hasTimeLeft()
    case _                 => true
  }

  private def shouldStopOnPoisonPill: Boolean = {
    if (!receivedPoisonPill || hasExternalStash()) false
    else
      restartingInProgress match {
        case OptionVal.Some((stashBuffer, _)) => stashBuffer.isEmpty
        case _                                => true
      }
  }

  private def stopOnPoisonPill(
      ctx: TypedActorContext[Any],
      activeToStop: OptionVal[Behavior[Any]] = OptionVal.None,
      suppressTargetOnStop: Boolean = false): Behavior[T] = {
    restartingInProgress match {
      case OptionVal.Some((stashBuffer, _)) => stashBuffer.clear()
      case _                                =>
    }
    restartingInProgress = OptionVal.None
    if (suppressTargetOnStop)
      suppressTargetPostStop = true
    activeToStop match {
      case OptionVal.Some(active) if Behavior.isAlive(active) =>
        BehaviorImpl.stopped[T] { () =>
          Behavior.interpretSignal(active, ctx, PostStop)
          ()
        }
      case _ =>
        BehaviorImpl.stopped
    }
  }

  override def aroundSignal(ctx: TypedActorContext[Any], signal: Signal, target: SignalTarget[T]): Behavior[T] = {
    signal match {
      case ScheduledRestart(owner) =>
        if (owner eq this) {
          restartingInProgress match {
            case OptionVal.Some((_, children)) =>
              if (strategy.stopChildren && children.nonEmpty) {
                // still waiting for children to stop
                gotScheduledRestart = true
                Behaviors.same
              } else
                restartCompleted(ctx)

            case _ =>
              throw new IllegalStateException("Unexpected ScheduledRestart when restart not in progress")
          }
        } else {
          // ScheduledRestart from nested Backoff strategy
          super.aroundSignal(ctx, signal, target)
        }

      case ResetRestartCount(current, owner) =>
        if (owner eq this) {
          if (current == restartCount) {
            restartCount = 0
          }
          BehaviorImpl.same
        } else {
          // ResetRestartCount from nested Backoff strategy
          super.aroundSignal(ctx, signal, target)
        }

      case PostStop =>
        restartingInProgress match {
          case OptionVal.Some((stashBuffer, _)) =>
            stashBuffer.clear()
            restartingInProgress = OptionVal.None
          case _ =>
        }
        if (suppressTargetPostStop) {
          suppressTargetPostStop = false
          Behaviors.stopped
        } else {
          super.aroundSignal(ctx, signal, target)
        }

      case p: PoisonPill =>
        restartingInProgress match {
          case OptionVal.Some((stashBuffer, _)) =>
            receivedPoisonPill = true
            if (stashBuffer.isEmpty && !hasExternalStash()) {
              stopOnPoisonPill(ctx)
            } else {
              // Keep pre-PoisonPill stashed work so it can be processed on restart, then stop.
              // PoisonPill is tracked separately instead of being stashed so it is never dropped on stash overflow
              // and never bypassed by StashBufferImpl.unstashAll.
              Behaviors.same
            }
          case _ =>
            val previousRestartCount = restartCount
            // Record before invoking target so a synchronous restart triggered while handling PoisonPill
            // still observes receivedPoisonPill = true.
            receivedPoisonPill = true
            val next = super.aroundSignal(ctx, p, target)
            if (Behavior.isUnhandled(next) && restartCount == previousRestartCount) {
              receivedPoisonPill = false
            }
            next
        }

      case _ =>
        restartingInProgress match {
          case OptionVal.Some((stashBuffer, children)) =>
            signal match {
              case Terminated(ref) if strategy.stopChildren && children(ref) =>
                val remainingChildren = children - ref
                if (remainingChildren.isEmpty && gotScheduledRestart) {
                  restartCompleted(ctx)
                } else {
                  restartingInProgress = OptionVal.Some((stashBuffer, remainingChildren))
                  Behaviors.same
                }

              case _ =>
                if (receivedPoisonPill) {
                  // Return Behaviors.same (not unhandled) so non-child Terminated signals do not trigger
                  // DeathPactException while waiting to drain pre-PoisonPill stashed work.
                  Behaviors.same
                } else {
                  if (stashBuffer.isFull)
                    dropped(ctx, signal)
                  else
                    stashBuffer.stash(signal)
                  Behaviors.same
                }
            }
          case _ =>
            super.aroundSignal(ctx, signal, target)
        }
    }
  }

  override def aroundReceive(ctx: TypedActorContext[Any], msg: Any, target: ReceiveTarget[T]): Behavior[T] = {
    val m = msg.asInstanceOf[T]
    restartingInProgress match {
      case OptionVal.Some((stashBuffer, _)) =>
        if (receivedPoisonPill) {
          Behaviors.unhandled
        } else {
          if (stashBuffer.isFull)
            dropped(ctx, m)
          else
            stashBuffer.stash(m)
          Behaviors.same
        }
      case _ =>
        try {
          target(ctx, m)
        } catch handleReceiveException(ctx, target)
    }
  }

  override protected def handleExceptionOnStart(
      ctx: TypedActorContext[Any],
      @nowarn("msg=never used") target: PreStartTarget[T]): Catcher[Behavior[T]] = {
    case NonFatal(t) if isInstanceOfTheThrowableClass(t) =>
      ctx.asScala.cancelAllTimers()
      strategy match {
        case _: Restart =>
          // if unlimited restarts then don't restart if starting fails as it would likely be an infinite restart loop
          if (strategy.unlimitedRestarts() || (restartCount >= strategy.maxRestarts && deadlineHasTimeLeft)) {
            // don't log here as it'll be logged as ActorInitializationException
            throw t
          } else {
            prepareRestart(ctx, t)
          }
        case _: Backoff =>
          prepareRestart(ctx, t)
      }
  }

  override protected def handleSignalException(
      ctx: TypedActorContext[Any],
      target: SignalTarget[T]): Catcher[Behavior[T]] = {
    handleException(
      ctx,
      signalRestart = {
        case e: UnstashException[Any] @unchecked => Behavior.interpretSignal(e.behavior, ctx, PreRestart)
        case _                                   => target(ctx, PreRestart)
      },
      activeBehaviorOnStop = {
        case e: UnstashException[Any] @unchecked => OptionVal.Some(e.behavior)
        case _                                   => OptionVal.None
      })
  }
  override protected def handleReceiveException(
      ctx: TypedActorContext[Any],
      target: ReceiveTarget[T]): Catcher[Behavior[T]] = {
    handleException(
      ctx,
      signalRestart = {
        case e: UnstashException[Any] @unchecked => Behavior.interpretSignal(e.behavior, ctx, PreRestart)
        case _                                   => target.signalRestart(ctx)
      },
      activeBehaviorOnStop = {
        case e: UnstashException[Any] @unchecked => OptionVal.Some(e.behavior)
        case _                                   => OptionVal.None
      })
  }

  private def handleException(
      ctx: TypedActorContext[Any],
      signalRestart: Throwable => Unit,
      activeBehaviorOnStop: Throwable => OptionVal[Behavior[Any]],
      suppressTargetOnStop: Boolean = false): Catcher[Behavior[T]] = {
    case NonFatal(t) if isInstanceOfTheThrowableClass(t) =>
      ctx.asScala.cancelAllTimers()
      val limited = strategy match {
        case _: Restart => !strategy.unlimitedRestarts()
        case _: Backoff => strategy.maxRestarts > 0
      }
      if (limited && restartCount >= strategy.maxRestarts && deadlineHasTimeLeft) {
        strategy match {
          case _: Restart => throw t
          case _: Backoff =>
            log(ctx, t, restartCount + 1)
            BehaviorImpl.failed(t)
        }

      } else if (shouldStopOnPoisonPill) {
        strategy match {
          case _: Backoff => log(ctx, t, restartCount + 1)
          case _: Restart => log(ctx, t)
        }
        val activeToStop = activeBehaviorOnStop(t)
        stopOnPoisonPill(ctx, activeToStop, suppressTargetOnStop || activeToStop.isDefined)
      } else {
        try signalRestart(t)
        catch {
          case NonFatal(ex) => ctx.asScala.log.error("failure during PreRestart", ex)
        }

        prepareRestart(ctx, t)
      }
  }

  private def prepareRestart(ctx: TypedActorContext[Any], reason: Throwable): Behavior[T] = {
    strategy match {
      case _: Backoff => log(ctx, reason, restartCount + 1)
      case _: Restart => log(ctx, reason)
    }

    if (shouldStopOnPoisonPill) {
      // PreRestart has already been delivered to the previous generation in handleException
      // (handleExceptionOnStart runs before PoisonPill can arrive, so shouldStopOnPoisonPill is false there).
      stopOnPoisonPill(ctx, suppressTargetOnStop = true)
    } else {
      val currentRestartCount = restartCount
      updateRestartCount()

      val childrenToStop = if (strategy.stopChildren) ctx.asScala.children.toSet else Set.empty[ActorRef[Nothing]]
      stopChildren(ctx, childrenToStop)

      val stashCapacity =
        if (strategy.stashCapacity >= 0) strategy.stashCapacity
        else ctx.asScala.system.settings.RestartStashCapacity
      // new generate only if first time or there has been reset to None
      restartingInProgress = restartingInProgress match {
        case OptionVal.Some((stashBuffer, _)) =>
          // keep stashBuffer when exception throw again
          OptionVal.Some((stashBuffer, childrenToStop))
        case _ =>
          OptionVal.Some(
            (StashBuffer[Any](ctx.asScala.asInstanceOf[scaladsl.ActorContext[Any]], stashCapacity), childrenToStop))
      }
      strategy match {
        case backoff: Backoff =>
          val restartDelay =
            calculateDelay(currentRestartCount, backoff.minBackoff, backoff.maxBackoff, backoff.randomFactor)
          gotScheduledRestart = false
          ctx.asScala.scheduleOnce(restartDelay, ctx.asScala.self, ScheduledRestart(this))
          Behaviors.empty
        case _: Restart =>
          if (childrenToStop.isEmpty)
            restartCompleted(ctx)
          else
            Behaviors.empty // wait for termination of children
      }
    }
  }

  private def restartCompleted(ctx: TypedActorContext[Any]): Behavior[T] = {
    // probably already done, but doesn't hurt to make sure they are canceled
    ctx.asScala.cancelAllTimers()

    strategy match {
      case backoff: Backoff =>
        gotScheduledRestart = false
        ctx.asScala.scheduleOnce(backoff.resetBackoffAfter, ctx.asScala.self, ResetRestartCount(restartCount, this))
      case _: Restart =>
    }

    var activeBehavior: OptionVal[Behavior[Any]] = OptionVal.None

    try {
      val newBehavior = Behavior.validateAsInitial(Behavior.start(initial, ctx.asInstanceOf[TypedActorContext[T]]))
      activeBehavior = OptionVal.Some(newBehavior.unsafeCast)
      val unstashedBehavior: Behavior[Any] = restartingInProgress match {
        case OptionVal.Some((stashBuffer, _)) =>
          val behavior = stashBuffer.unstashAll(newBehavior.unsafeCast)
          // reset stash state if not more exception throw
          restartingInProgress = OptionVal.None
          behavior
        case _ => newBehavior.unsafeCast
      }
      val nextBehavior: Behavior[Any] =
        if (receivedPoisonPill && Behavior.isAlive(unstashedBehavior)) {
          activeBehavior = OptionVal.None
          val started = Behavior.start(unstashedBehavior, ctx)
          activeBehavior = OptionVal.Some(started)
          if (Behavior.isAlive(started)) {
            val poisoned =
              try Behavior.interpretSignal(started, ctx, PoisonPill)
              catch {
                case e: UnstashException[?] => throw e
                case NonFatal(e)            => throw UnstashException(e, started)
              }
            if (Behavior.isUnhandled(poisoned)) {
              BehaviorImpl.stopped[Any] { () =>
                Behavior.interpretSignal(started, ctx, PostStop)
                ()
              }
            } else if (poisoned._tag == BehaviorTags.StoppedBehavior) {
              val stopped = poisoned.asInstanceOf[BehaviorImpl.StoppedBehavior[Any]]
              BehaviorImpl.stopped[Any] { () =>
                Behavior.interpretSignal(started, ctx, PostStop)
                stopped.onPostStop(ctx)
              }
            } else if (poisoned._tag == BehaviorTags.FailedBehavior) {
              val failed = poisoned.asInstanceOf[BehaviorImpl.FailedBehavior]
              failed.cause match {
                case _: UnstashException[?] => poisoned
                case cause                  => BehaviorImpl.failed(UnstashException(cause, started)).unsafeCast[Any]
              }
            } else if (poisoned == BehaviorImpl.same) started
            else poisoned
          } else started
        } else unstashedBehavior
      if (nextBehavior._tag == BehaviorTags.StoppedBehavior) {
        suppressTargetPostStop = true
      }
      nextBehavior.narrow
    } catch handleException(
        ctx,
        signalRestart = {
          case e: UnstashException[Any] @unchecked => Behavior.interpretSignal(e.behavior, ctx, PreRestart)
          case _                                   =>
            activeBehavior match {
              case OptionVal.Some(active) if Behavior.isAlive(active) =>
                Behavior.interpretSignal(active, ctx, PreRestart)
                ()
              case _ => ()
            }
        },
        activeBehaviorOnStop = {
          case e: UnstashException[Any] @unchecked => OptionVal.Some(e.behavior)
          case _                                   => activeBehavior
        },
        suppressTargetOnStop = true)
  }

  private def stopChildren(ctx: TypedActorContext[?], children: Set[ActorRef[Nothing]]): Unit = {
    children.foreach { child =>
      // Unwatch in case the actor being restarted used watchWith to watch the child.
      ctx.asScala.unwatch(child)
      ctx.asScala.watch(child)
      ctx.asScala.stop(child)
    }
  }

  private def updateRestartCount(): Unit = {
    strategy match {
      case restart: Restart =>
        val timeLeft = deadlineHasTimeLeft
        val newDeadline =
          if (deadline.isDefined && timeLeft) deadline else OptionVal.Some(Deadline.now + restart.withinTimeRange)
        restartCount = if (timeLeft) restartCount + 1 else 1
        deadline = newDeadline
      case _: Backoff =>
        restartCount += 1
    }
  }

}
