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

package org.apache.pekko.remote.artery

import java.lang.invoke.VarHandle
import java.util.Queue

import scala.annotation.tailrec
import scala.concurrent.Promise
import scala.util.Failure
import scala.util.Success
import scala.util.Try

import org.apache.pekko
import pekko.stream.Attributes
import pekko.stream.Outlet
import pekko.stream.SourceShape
import pekko.stream.stage.GraphStageLogic
import pekko.stream.stage.GraphStageWithMaterializedValue
import pekko.stream.stage.OutHandler

/**
 * INTERNAL API
 */
private[remote] object SendQueue {
  trait ProducerApi[T] {

    /**
     * Returns false if the queue is full. A message that was added to the queue is either emitted by the
     * consuming stage or, when the stage has stopped, passed to the `postStopAction` of the stage. That also
     * holds when the stage stops while the message is offered.
     */
    def offer(message: T): Boolean

    def isEnabled: Boolean
  }

  trait QueueValue[T] extends ProducerApi[T] {
    def inject(queue: Queue[T]): Unit

    /**
     * Make the stage poll the queue, for messages that were offered directly to the injected queue
     * instead of via `offer`. If the stage has stopped those messages are passed to its `postStopAction`.
     */
    def wakeup(): Unit
  }

  private trait WakeupSignal {
    def wakeup(): Unit
  }
}

/**
 * INTERNAL API
 */
private[remote] final class SendQueue[T](postStopAction: Vector[T] => Unit)
    extends GraphStageWithMaterializedValue[SourceShape[T], SendQueue.QueueValue[T]] {
  import SendQueue._

  val out: Outlet[T] = Outlet("SendQueue.out")
  override val shape: SourceShape[T] = SourceShape(out)

  override def createLogicAndMaterializedValue(inheritedAttributes: Attributes): (GraphStageLogic, QueueValue[T]) = {
    @volatile var needWakeup = false
    val queuePromise = Promise[Queue[T]]()

    // Retirement of the queue. Set by `postStop`, before its final drain. From then on the stage doesn't
    // poll the queue any more and the queue is only polled by `drainRetired`.
    @volatile var retired = false
    // the queue that was injected, also read by `drainRetired`
    @volatile var producerQueue: Queue[T] = null
    val retiredDrainLock = new Object

    // The final drain of the retired queue, it passes the drained messages to the `postStopAction`.
    // Called by `postStop`, and also by a producer that finds that the stage has been retired after it
    // has added a message to the queue, because the drain of `postStop` may have missed that message.
    // A message that was added to the queue is thereby always drained: when `retired` is not yet set
    // after the message was added the drain of `postStop` is still to come, otherwise the producer
    // drains. The queue may be single consumer, so it is only polled while holding the lock.
    def drainRetired(alwaysRunAction: Boolean): Unit = {
      val q = producerQueue
      val pending = Vector.newBuilder[T]
      if (q ne null)
        retiredDrainLock.synchronized {
          var msg = q.poll()
          while (msg != null) {
            pending += msg
            msg = q.poll()
          }
        }
      val drained = pending.result()
      if (alwaysRunAction || drained.nonEmpty)
        postStopAction(drained)
    }

    val logic = new GraphStageLogic(shape) with OutHandler with WakeupSignal {

      // using a local field for the consumer side of queue to avoid volatile access
      private var consumerQueue: Queue[T] = null

      private val wakeupCallback = getAsyncCallback[Unit] { _ =>
        // consumerQueue is null until the injected queue has been received, which also polls it
        if ((consumerQueue ne null) && isAvailable(out))
          tryPush()
      }

      override def preStart(): Unit = {
        implicit val ec = materializer.executionContext
        queuePromise.future.onComplete(getAsyncCallback[Try[Queue[T]]] {
          case Success(q) =>
            consumerQueue = q
            needWakeup = true
            if (isAvailable(out))
              tryPush()
          case Failure(e) =>
            failStage(e)
        }.invoke)
      }

      override def onPull(): Unit = {
        if (consumerQueue ne null)
          tryPush()
      }

      @tailrec private def tryPush(firstAttempt: Boolean = true): Unit = {
        consumerQueue.poll() match {
          case null =>
            needWakeup = true
            // additional poll() to grab any elements that might missed the needWakeup
            // and have been enqueued just after it
            if (firstAttempt)
              tryPush(firstAttempt = false)
          case elem =>
            needWakeup = false // there will be another onPull
            push(out, elem)
        }
      }

      // external call
      override def wakeup(): Unit = {
        wakeupCallback.invoke(())
      }

      override def postStop(): Unit = {
        // The queue is not cleared after the drain, a message that is added to it from now on is drained
        // by its producer.
        retired = true
        drainRetired(alwaysRunAction = true)

        super.postStop()
      }

      setHandler(out, this)
    }

    val queueValue = new QueueValue[T] {
      override def inject(q: Queue[T]): Unit = {
        producerQueue = q
        queuePromise.success(q)
        // the stage may have stopped before the queue was injected, without draining it
        if (retired) drainRetired(alwaysRunAction = false)
      }

      override def offer(message: T): Boolean = {
        val q = producerQueue
        if (q eq null) throw new IllegalStateException("offer not allowed before injecting the queue")
        val result = q.offer(message)
        if (result) {
          // The stage sets `needWakeup`, and `postStop` sets `retired`, before polling the queue, and here the
          // message is added to the queue before those are read, so that at least one side sees what the other
          // did. That requires that the store of the message is not reordered with the reads that follow. The
          // queue doesn't guarantee that: ManyToOneConcurrentArrayQueue stores the element with release
          // semantics, which is not a barrier for a subsequent volatile read. Without the fence the read can
          // overtake the store, the stage finds the queue empty and the producer finds that no wakeup is
          // needed, and the message is stranded in the queue until the next message is offered.
          VarHandle.fullFence()
          // Checked after the message was added to the queue. A stopped stage doesn't consume the message,
          // so it is passed to the postStopAction like the messages that were pending when the stage
          // stopped, instead of being accepted and left in the queue.
          if (retired) drainRetired(alwaysRunAction = false)
          else if (needWakeup) {
            needWakeup = false
            logic.wakeup()
          }
        }
        result
      }

      override def wakeup(): Unit = {
        // a stopped stage can't be woken up, see offer
        if (retired) drainRetired(alwaysRunAction = false)
        else {
          needWakeup = false
          logic.wakeup()
        }
      }

      override def isEnabled: Boolean = true
    }

    (logic, queueValue)

  }
}
