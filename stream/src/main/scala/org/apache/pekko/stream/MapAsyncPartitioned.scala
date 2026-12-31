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

package org.apache.pekko.stream

import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.util.control.{ NoStackTrace, NonFatal }
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.event.Logging
import pekko.event.Logging.LogLevel
import pekko.stream.ActorAttributes.SupervisionStrategy
import pekko.stream.Attributes.LogLevels
import pekko.stream.stage._
import pekko.util.OptionVal

/**
 * Internal API
 */
@InternalApi
private[stream] object MapAsyncPartitioned {
  private val NotYetThere = Failure(new Exception with NoStackTrace)

  // The stage can read this result while draining a different completion, before processing this holder's callback.
  private final class Holder[In, Out](val in: In, @volatile var out: Try[Out], val cb: AsyncCallback[Holder[In, Out]])
      extends (
          Try[Out] => Unit) {
    private var cachedSupervisionDirective: OptionVal[Supervision.Directive] = OptionVal.None

    def supervisionDirectiveFor(decider: Supervision.Decider, ex: Throwable): Supervision.Directive = {
      cachedSupervisionDirective match {
        case OptionVal.Some(d) => d
        case _                 =>
          val d = decider(ex)
          cachedSupervisionDirective = OptionVal.Some(d)
          d
      }
    }

    def setOut(t: Try[Out]): Unit =
      out = t

    override def apply(t: Try[Out]): Unit = {
      setOut(t)
      cb.invoke(this)
    }

    override def toString = s"Holder($in, $out)"
  }

  abstract class PartitionLogic(stageShape: Shape, inheritedAttributes: Attributes)
      extends GraphStageLogic(stageShape) with InHandler with OutHandler with StageLogging {
    protected val contextPropagation = pekko.stream.impl.ContextPropagation()
    protected lazy val decider = inheritedAttributes.mandatoryAttribute[SupervisionStrategy].decider

    override protected def logSource: Class[?] = classOf[MapAsyncPartitioned[?, ?, ?]]

    protected final def logSupervisionFailure(ex: Throwable): Unit = {
      val logAt: LogLevel = inheritedAttributes.get[LogLevels] match {
        case Some(levels) => levels.onFailure
        case None         => LogLevels.defaultErrorLevel(materializer.system)
      }
      logAt match {
        case Logging.ErrorLevel =>
          log.error(ex, "Supervision strategy resumed after exception in MapAsyncPartitioned: {}", ex.getMessage)
        case Logging.WarningLevel =>
          log.warning(ex, "Supervision strategy resumed after exception in MapAsyncPartitioned: {}", ex.getMessage)
        case Logging.InfoLevel =>
          log.info(
            "Supervision strategy resumed after exception in MapAsyncPartitioned: {}: {}",
            Logging.simpleName(ex.getClass),
            ex.getMessage)
        case Logging.DebugLevel =>
          log.debug(
            "Supervision strategy resumed after exception in MapAsyncPartitioned: {}: {}",
            Logging.simpleName(ex.getClass),
            ex.getMessage)
        case _ => // Off, nop
      }
    }
  }
}

/**
 * Internal API
 */
@InternalApi
private[stream] final class MapAsyncPartitioned[In, Out, Partition](
    parallelism: Int,
    orderedOutput: Boolean,
    partitioner: In => Partition,
    f: (In, Partition) => Future[Out]) extends GraphStage[FlowShape[In, Out]] {
  require(parallelism >= 1, "parallelism must be at least 1")
  require(partitioner != null, "partitioner function should not be null")
  require(f != null, "f function should not be null.")
  import MapAsyncPartitioned._

  private val in = Inlet[In]("MapAsyncPartitioned.in")
  private val out = Outlet[Out]("MapAsyncPartitioned.out")

  override val shape: FlowShape[In, Out] = FlowShape(in, out)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new PartitionLogic(shape, inheritedAttributes) {
      private final class Contextual[T](context: AnyRef, val element: T) {
        private var suspended = false

        def suspend(): Unit =
          if (!suspended) {
            suspended = true
            contextPropagation.suspendContext()
          }

        def resume(): Unit =
          if (suspended) {
            suspended = false
            contextPropagation.resumeContext(context)
          }

      }

      private var partitionsInProgress: mutable.Set[Partition] = _
      private var buffer: mutable.Queue[(Partition, Contextual[Holder[In, Out]])] = _
      private var drainingQueue = false

      private def handleCompleted(holder: Holder[In, Out]): Unit =
        holder.out match {
          case Failure(ex) if holder.supervisionDirectiveFor(decider, ex) == Supervision.Stop => failStage(ex)
          case _                                                                              => pushNextIfPossible()
        }

      private val futureCB = getAsyncCallback[Holder[In, Out]](handleCompleted)

      override def preStart(): Unit = {
        partitionsInProgress = mutable.Set()
        buffer = mutable.Queue()
      }

      override def onPull(): Unit = pushNextIfPossible()

      override def onPush(): Unit = {
        val element = grab(in)
        val partition =
          try partitioner(element)
          catch {
            case NonFatal(ex) =>
              if (decider(ex) == Supervision.Stop) failStage(ex)
              else {
                logSupervisionFailure(ex)
                pullIfNeeded()
              }
              return
          }

        val wrappedInput = new Contextual(
          contextPropagation.currentContext(),
          new Holder[In, Out](element, NotYetThere, futureCB))

        buffer.enqueue(partition -> wrappedInput)

        if (canStartNextElement(partition)) processElement(partition, wrappedInput)
        else wrappedInput.suspend()

        pullIfNeeded()
      }

      override def onUpstreamFinish(): Unit = if (idle()) completeStage()

      private def processElement(partition: Partition, wrappedInput: Contextual[Holder[In, Out]]): Unit = {
        import wrappedInput.{ element => holder }
        partitionsInProgress += partition

        val result =
          try {
            val future = f(holder.in, partition)
            future.value match {
              case Some(value) => value
              case None        =>
                future.onComplete(holder)(ExecutionContext.parasitic)
                return
            }
          } catch {
            // Treat a synchronous throw just like a failed Future, including for elements started from drainQueue.
            case NonFatal(ex) => Failure(ex)
          }
        holder.setOut(result)
        handleCompleted(holder)
      }

      private val pushNextIfPossible: () => Unit =
        if (orderedOutput) pushNextIfPossibleOrdered _
        else pushNextIfPossibleUnordered _

      private def pushNextIfPossibleOrdered(): Unit = {
        while (buffer.nonEmpty && !(buffer.front._2.element.out eq NotYetThere) && isAvailable(out)) {
          val (partition, wrappedInput) = buffer.dequeue()
          import wrappedInput.{ element => holder }
          partitionsInProgress -= partition

          holder.out match {
            case Success(elem) =>
              if (elem != null) {
                push(out, elem)
                pullIfNeeded()
              } else {
                // elem is null
                pullIfNeeded()
              }

            case Failure(NonFatal(ex)) =>
              holder.supervisionDirectiveFor(decider, ex) match {
                // this could happen if we are looping in pushNextIfPossible and end up on a failed future before the
                // onComplete callback has run
                case Supervision.Stop =>
                  failStage(ex)
                case _ =>
                  // try next element
                  logSupervisionFailure(ex)
              }
            case Failure(ex) =>
              // fatal exception in buffer, not sure that it can actually happen, but for good measure
              throw ex
          }
        }
        drainQueue()
        // The while-loop's Failure (resume) branch dequeues elements without calling pullIfNeeded(),
        // so when the final buffered elements are resumed failures the buffer empties here without any
        // completion check. pullIfNeeded() is the only path that runs completeStage() once upstream has
        // finished, so it must run after draining or the stage hangs forever (mirrors the unordered branch).
        pullIfNeeded()
      }

      private def pushNextIfPossibleUnordered(): Unit = {
        buffer = buffer.filter { case (partition, wrappedInput) =>
          import wrappedInput.{ element => holder }

          if ((holder.out eq NotYetThere) || !isAvailable(out)) {
            true
          } else {
            partitionsInProgress -= partition

            holder.out match {
              case Success(elem) =>
                if (elem != null) {
                  push(out, elem)
                }

              case Failure(NonFatal(ex)) =>
                holder.supervisionDirectiveFor(decider, ex) match {
                  // this could happen if we are looping in pushNextIfPossible and end up on a failed future before the
                  // onComplete callback has run
                  case Supervision.Stop =>
                    failStage(ex)
                  case _ =>
                    // try next element
                    logSupervisionFailure(ex)
                }
              case Failure(ex) =>
                // fatal exception in buffer, not sure that it can actually happen, but for good measure
                throw ex
            }
            false
          }
        }
        pullIfNeeded()
        drainQueue()
      }

      private def drainQueue(): Unit = {
        if (!drainingQueue && buffer.nonEmpty && !isClosed(out)) {
          // Completed results can change the buffer during this pass. Walk a snapshot and do not start a
          // nested drain: a long run of failed Futures can otherwise recurse without consuming demand.
          drainingQueue = true
          try {
            val pending = buffer.toList.iterator
            while (pending.hasNext && !isClosed(out)) {
              val (partition, wrappedInput) = pending.next()
              if ((wrappedInput.element.out eq NotYetThere) && canStartNextElement(partition)) {
                wrappedInput.resume()
                processElement(partition, wrappedInput)
              }
            }
          } finally drainingQueue = false
        }
      }

      private def pullIfNeeded(): Unit = {
        if (!isClosed(out)) {
          if (isClosed(in) && idle()) completeStage()
          else if (buffer.size < parallelism && !hasBeenPulled(in)) tryPull(in)
          // else already pulled and waiting for next element
        }
      }

      private def idle(): Boolean = buffer.isEmpty

      private def canStartNextElement(partition: Partition): Boolean =
        !partitionsInProgress.contains(partition) && partitionsInProgress.size < parallelism

      setHandlers(in, out, this)
    }
}

/**
 * Internal API. The input window and the per-key permits have different lifetimes:
 * a completion releases a permit immediately, even when an earlier result prevents emission.
 */
@InternalApi
private[stream] final class ConcurrentMapAsyncPartitioned[In, Out, Partition](
    parallelism: Int,
    perPartitionConcurrency: Int,
    partitioner: In => Partition,
    f: (In, Partition) => Future[Out]) extends GraphStage[FlowShape[In, Out]] {
  require(parallelism >= 1, "parallelism must be at least 1")
  require(perPartitionConcurrency >= 1 && perPartitionConcurrency <= parallelism,
    "perPartitionConcurrency must be positive and must not exceed parallelism")
  require(partitioner != null, "partitioner function should not be null")
  require(f != null, "f function should not be null")

  private val in = Inlet[In]("ConcurrentMapAsyncPartitioned.in")
  private val out = Outlet[Out]("ConcurrentMapAsyncPartitioned.out")
  override val shape: FlowShape[In, Out] = FlowShape(in, out)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new MapAsyncPartitioned.PartitionLogic(shape, inheritedAttributes) {
      private final class Slot {
        var result: Try[Out] = _ // Only the stage thread writes this, never a Future callback.
      }
      private final class Waiting(val input: In, val key: Partition, val slot: Slot, val context: AnyRef)
      private final class Lane {
        var active = 0
        // Allocate a FIFO only for keys that have to queue work.
        var waiting: mutable.ArrayDeque[Waiting] = _
        def hasWaiting: Boolean = (waiting ne null) && waiting.nonEmpty
      }

      private val ordered = mutable.Queue.empty[Slot]
      private val lanes = mutable.Map.empty[Partition, Lane]
      // Only the inbox crosses threads. Neither user code nor invoke runs under its monitor.
      // Each pending slot can post once, so the inbox is bounded by the existing global window.
      private type Completion = (Partition, Slot, Try[Out])
      private val inbox = new java.util.ArrayDeque[Completion](1)
      private var stopped = false // guarded by inbox
      private val completed = getAsyncCallback[Unit](_ => drain())

      private def post(event: Completion): Unit = {
        val wake = inbox.synchronized {
          if (stopped) false
          else {
            val first = inbox.isEmpty
            inbox.addLast(event)
            first
          }
        }
        if (wake) completed.invoke(())
      }

      private def drain(): Unit = {
        var remaining = 8
        var more = true
        while (more && remaining > 0 && !isClosed(out)) {
          // When we empty the queue, a concurrent poster owns the next wake. Do not poll
          // again in that case, even if it posts before the current completion settles.
          val event = inbox.synchronized {
            val next = inbox.removeFirst()
            more = !inbox.isEmpty
            next
          }
          val (key, slot, result) = event
          val lane = lanes(key)
          lane.active -= 1
          settle(slot, result)
          // A queued invocation can finish synchronously. Reuse that permit without recursion.
          while (!isClosed(out) && lane.active < perPartitionConcurrency && lane.hasWaiting) {
            val next = lane.waiting.removeHead(resizeInternalRepr = true)
            contextPropagation.resumeContext(next.context)
            start(lane, next.input, next.key, next.slot)
          }
          if (lane.active == 0) lanes.remove(key)
          advance()
          // Yield without outlet demand or with an outstanding pull. Batching needs a full
          // window or a finished upstream, since advance pulls whenever there is room.
          if (!isAvailable(out) || hasBeenPulled(in)) remaining = 0
          else remaining -= 1
        }
        if (more && !isClosed(out)) completed.invoke(())
      }

      override def onPush(): Unit = {
        val input = grab(in)
        val key =
          try partitioner(input)
          catch {
            case NonFatal(ex) =>
              supervise(ex)
              advance()
              return
          }
        val slot = new Slot
        ordered.enqueue(slot)
        val lane = lanes.getOrElseUpdate(key, new Lane)
        if (lane.active < perPartitionConcurrency) {
          start(lane, input, key, slot)
          if (lane.active == 0) lanes.remove(key)
        } else {
          if (lane.waiting eq null) lane.waiting = mutable.ArrayDeque.empty[Waiting]
          lane.waiting.append(new Waiting(input, key, slot, contextPropagation.currentContext()))
          contextPropagation.suspendContext()
        }
        advance()
      }

      private def start(lane: Lane, input: In, key: Partition, slot: Slot): Unit = {
        val result =
          try {
            val future = f(input, key)
            future.value match {
              case Some(value) => value
              case None        =>
                future.onComplete(value => post((key, slot, value)))(ExecutionContext.parasitic)
                lane.active += 1
                return
            }
          } catch {
            case NonFatal(ex) => Failure(ex)
          }
        settle(slot, result)
      }

      private def supervise(ex: Throwable): Unit =
        if (decider(ex) == Supervision.Stop) failStage(ex)
        else logSupervisionFailure(ex)

      private def settle(slot: Slot, result: Try[Out]): Unit = {
        slot.result = result
        result match {
          case Failure(ex) => supervise(ex)
          case _           =>
        }
      }

      private def advance(): Unit = {
        // Null results and supervised failures consume no demand, including at the end of the stream.
        var draining = true
        while (draining && !isClosed(out) && ordered.nonEmpty) {
          ordered.front.result match {
            case null                            => draining = false
            case Success(value) if value != null =>
              if (isAvailable(out)) {
                ordered.dequeue()
                push(out, value)
              } else draining = false
            case _ => ordered.dequeue()
          }
        }
        if (!isClosed(out)) {
          if (isClosed(in)) {
            if (ordered.isEmpty) completeStage()
          } else if (ordered.size < parallelism && !hasBeenPulled(in)) pull(in)
        }
      }

      override def onPull(): Unit = advance()
      override def onUpstreamFinish(): Unit = advance()

      override def postStop(): Unit = {
        inbox.synchronized {
          stopped = true
          inbox.clear()
        }
        lanes.clear()
        ordered.clear()
      }

      setHandlers(in, out, this)
    }
}
