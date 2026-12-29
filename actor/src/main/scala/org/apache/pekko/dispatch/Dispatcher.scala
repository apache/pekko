/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.dispatch

import java.util.concurrent.atomic.AtomicReferenceFieldUpdater
import java.util.concurrent.{ ExecutorService, RejectedExecutionException }

import scala.annotation.nowarn
import scala.concurrent.ExecutionContext
import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.ActorCell
import pekko.dispatch.sysmsg.SystemMessage
import pekko.event.Logging
import pekko.event.Logging.Error

/**
 * The event-based ``Dispatcher`` binds a set of Actors to a thread pool backed up by a
 * `BlockingQueue`.
 *
 * The preferred way of creating dispatchers is to define configuration of it and use the
 * the `lookup` method in [[pekko.dispatch.Dispatchers]].
 *
 * @param throughput positive integer indicates the dispatcher will only process so much messages at a time from the
 *                   mailbox, without checking the mailboxes of other actors. Zero or negative means the dispatcher
 *                   always continues until the mailbox is empty.
 *                   Larger values (or zero or negative) increase throughput, smaller values increase fairness
 */
class Dispatcher(
    _configurator: MessageDispatcherConfigurator,
    val id: String,
    val throughput: Int,
    val throughputDeadlineTime: Duration,
    executorServiceFactoryProvider: ExecutorServiceFactoryProvider,
    val shutdownTimeout: FiniteDuration)
    extends MessageDispatcher(_configurator) {

  import configurator.prerequisites._

  private class LazyExecutorServiceDelegate(factory: ExecutorServiceFactory) extends ExecutorServiceDelegate {
    lazy val executor: ExecutorService = factory.createExecutorService
    def copy(): LazyExecutorServiceDelegate = new LazyExecutorServiceDelegate(factory)
  }

  /**
   * At first glance this var does not seem to be updated anywhere, but in
   * fact it is, via the esUpdater [[AtomicReferenceFieldUpdater]] below.
   */
  @nowarn("msg=never updated")
  @volatile private var executorServiceDelegate: LazyExecutorServiceDelegate =
    new LazyExecutorServiceDelegate(executorServiceFactoryProvider.createExecutorServiceFactory(id, threadFactory))

  protected final def executorService: ExecutorServiceDelegate = executorServiceDelegate
  private val isVirtualized = executorServiceFactoryProvider.isVirtualized

  /**
   * INTERNAL API
   *
   * <p>
   *   Opentelemetry Java Instrumentation relies on this method so avoid changing it. The agent attaches the
   *   context that is current at send time to the [[Envelope]] here, and
   *   `ActorCell.invoke` makes it current again while the message is handled.
   *   See https://github.com/apache/pekko/issues/3472
   * </p>
   */
  // see https://github.com/open-telemetry/opentelemetry-java-instrumentation/blob/6f9ca5672ce84edbbe36ce0e14386c31d68f479f/instrumentation/pekko/pekko-actor-1.0/javaagent/src/main/java/io/opentelemetry/javaagent/instrumentation/pekkoactor/v1_0/PekkoDispatcherInstrumentation.java
  @noinline // Not inlined so that the agent can match the method in the bytecode
  protected[pekko] def dispatch(receiver: ActorCell, invocation: Envelope): Unit = {
    val mbox = receiver.mailbox
    mbox.enqueue(receiver.self, invocation)
    registerForExecution(mbox, hasMessageHint = true, hasSystemMessageHint = false)
  }

  final override def batchable(runnable: Runnable): Boolean = {
    // If this is a virtualized, we don't batch, otherwise, too much threadLocals.
    if (isVirtualized) false else super.batchable(runnable)
  }

  /**
   * INTERNAL API
   */
  protected[pekko] def systemDispatch(receiver: ActorCell, invocation: SystemMessage): Unit = {
    val mbox = receiver.mailbox
    mbox.systemEnqueue(receiver.self, invocation)
    registerForExecution(mbox, hasMessageHint = false, hasSystemMessageHint = true)
  }

  /**
   * INTERNAL API
   */
  protected[pekko] def executeTask(invocation: TaskInvocation): Unit = {
    try {
      executorService.execute(invocation)
    } catch {
      case e: RejectedExecutionException =>
        try {
          executorService.execute(invocation)
        } catch {
          case e2: RejectedExecutionException =>
            DispatchFailureReporting.report(
              eventStream,
              Error(e, getClass.getName, getClass, "executeTask was rejected twice!"))
            throw e2
        }
    }
  }

  /**
   * INTERNAL API
   */
  protected[pekko] def createMailbox(actor: pekko.actor.Cell, mailboxType: MailboxType): Mailbox = {
    new Mailbox(mailboxType.create(Some(actor.self), Some(actor.system))) with DefaultSystemMessageQueue
  }

  private val esUpdater = AtomicReferenceFieldUpdater.newUpdater(
    classOf[Dispatcher],
    classOf[LazyExecutorServiceDelegate],
    "executorServiceDelegate")

  /**
   * INTERNAL API
   */
  protected[pekko] def shutdown(): Unit = {
    val newDelegate = executorServiceDelegate.copy() // Doesn't matter which one we copy
    val es = esUpdater.getAndSet(this, newDelegate)
    es.shutdown()
  }

  /**
   * Returns if it was registered
   *
   * INTERNAL API
   */
  protected[pekko] override def registerForExecution(
      mbox: Mailbox,
      hasMessageHint: Boolean,
      hasSystemMessageHint: Boolean): Boolean = {
    if (mbox.canBeScheduledForExecution(hasMessageHint, hasSystemMessageHint)) { // This needs to be here to ensure thread safety and no races
      if (mbox.setAsScheduled()) {
        try {
          executorService.execute(mbox)
          true
        } catch {
          case _: RejectedExecutionException =>
            try {
              executorService.execute(mbox)
              true
            } catch { // Retry once
              case e: RejectedExecutionException =>
                // Arrange the retry before reporting, since a subscriber to the report may throw
                val willRetry = scheduleMailboxRetry(mbox, attempt = 1)
                if (!willRetry) mbox.setAsIdle()
                DispatchFailureReporting.report(
                  eventStream,
                  Error(e, getClass.getName, getClass, "registerForExecution was rejected twice!"))
                if (willRetry) true else throw e
            }
        }
      } else false
    } else false
  }

  /**
   * Resubmits a mailbox that the executor rejected. Its messages are already enqueued, and nothing else
   * would run the mailbox until another message happens to be sent to the same actor.
   *
   * The mailbox must stay `Scheduled` until the executor accepts it. That makes this retry its only pending
   * submission: concurrent sends enqueue and return, instead of each starting a retry of their own.
   *
   * The retry runs on the timer thread, so it does not depend on the executor that is rejecting.
   *
   * @return false if the scheduler has been shut down, in which case the caller still owns the `Scheduled` status
   */
  private def scheduleMailboxRetry(mbox: Mailbox, attempt: Int): Boolean =
    try {
      // 10, 20, 40, 80, 160 and then every 200 milliseconds
      val delay = math.min(10L << math.min(attempt - 1, 5), 200L).millis
      scheduler.scheduleOnce(delay, new MailboxRetry(mbox, attempt))(timerThreadExecutionContext)
      true
    } catch {
      case _: IllegalStateException => false // the scheduler has been shut down
    }

  /** Runs a scheduled mailbox retry on the timer thread itself, rather than on the executor that rejected it. */
  private val timerThreadExecutionContext: ExecutionContext = new ExecutionContext {
    override def execute(runnable: Runnable): Unit = runnable.run()
    override def reportFailure(t: Throwable): Unit = Dispatcher.this.reportFailure(t)
  }

  /** The scheduled resubmission of a mailbox that the executor rejected. */
  private final class MailboxRetry(mbox: Mailbox, attempt: Int) extends Runnable {
    override def run(): Unit = retryMailbox(mbox, attempt)
  }

  private def retryMailbox(mbox: Mailbox, attempt: Int): Unit =
    if (!mbox.isClosed) {
      try executorService.execute(mbox)
      catch {
        case e: RejectedExecutionException =>
          val willRetry = scheduleMailboxRetry(mbox, attempt + 1)
          if (!willRetry) mbox.setAsIdle()
          // Report ever more rarely (8, 16, 32, ... attempts), as this can go on for as long as the system runs
          if (!willRetry || (attempt >= 8 && Integer.bitCount(attempt) == 1))
            DispatchFailureReporting.report(
              eventStream,
              Error(e, getClass.getName, getClass,
                s"mailbox of [${mbox.actor.self}] was rejected by the executor, " +
                s"${if (willRetry) "still retrying" else "giving up"} after $attempt retries"))
      }
    }

  override val toString: String = Logging.simpleName(this) + "[" + id + "]"
}

object PriorityGenerator {

  /**
   * Creates a PriorityGenerator that uses the supplied function as priority generator
   */
  def apply(priorityFunction: Any => Int): PriorityGenerator = new PriorityGenerator {
    def gen(message: Any): Int = priorityFunction(message)
  }
}

/**
 * A PriorityGenerator is a convenience API to create a Comparator that orders the messages of a
 * PriorityDispatcher
 */
abstract class PriorityGenerator extends java.util.Comparator[Envelope] {
  def gen(message: Any): Int

  final def compare(thisMessage: Envelope, thatMessage: Envelope): Int =
    gen(thisMessage.message) - gen(thatMessage.message)
}
