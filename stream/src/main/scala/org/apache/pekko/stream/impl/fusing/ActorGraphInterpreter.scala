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

package org.apache.pekko.stream.impl.fusing

import java.util
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec
import scala.concurrent.Promise
import scala.util.control.NonFatal

import org.apache.pekko
import pekko.Done
import pekko.actor._
import pekko.annotation.InternalApi
import pekko.annotation.InternalStableApi
import pekko.event.Logging
import pekko.stream._
import pekko.stream.impl.ReactiveStreamsCompliance._
import pekko.stream.impl.SubFusingActorMaterializerImpl
import pekko.stream.impl._
import pekko.stream.impl.fusing.GraphInterpreter.Connection
import pekko.stream.impl.fusing.GraphInterpreter.DownstreamBoundaryStageLogic
import pekko.stream.impl.fusing.GraphInterpreter.UpstreamBoundaryStageLogic
import pekko.stream.snapshot._
import pekko.stream.stage.GraphStageLogic
import pekko.stream.stage.InHandler
import pekko.stream.stage.OutHandler
import pekko.util.OptionVal

import org.reactivestreams.Publisher
import org.reactivestreams.Subscriber
import org.reactivestreams.Subscription

/**
 * INTERNAL API
 */
@InternalApi private[pekko] object ActorGraphInterpreter {

  object Resume extends DeadLetterSuppression with NoSerializationVerificationNeeded
  object Snapshot extends NoSerializationVerificationNeeded

  private[stream] trait BoundarySubscriber extends Subscriber[Any] {
    def next(elem: AnyRef): Unit
    def batch(elements: Array[AnyRef]): Unit
  }

  // Opt out of sender-side batching when ordering with signals on another port matters (TLS).
  private[stream] case object UnbatchedInput extends Attributes.Attribute

  sealed abstract class BoundaryEvent extends DeadLetterSuppression with NoSerializationVerificationNeeded {
    def shell: GraphInterpreterShell

    @InternalStableApi
    def execute(eventLimit: Int): Int

    @InternalStableApi
    def cancel(): Unit
  }

  sealed abstract class SimpleBoundaryEvent extends BoundaryEvent {
    final override def execute(eventLimit: Int): Int = {
      val wasNotShutdown = !shell.interpreter.isStageCompleted(logic)
      execute()
      if (wasNotShutdown) shell.interpreter.afterStageHasRun(logic)
      shell.runBatch(eventLimit)
    }

    def logic: GraphStageLogic

    def execute(): Unit
  }

  def props(shell: GraphInterpreterShell): Props =
    Props(new ActorGraphInterpreter(shell)).withDeploy(Deploy.local)

  final class OnError(boundary: BatchingActorInputBoundary, cause: Throwable) extends SimpleBoundaryEvent {
    override def execute(): Unit = {
      if (GraphInterpreter.Debug)
        println(s"${boundary.shell.interpreter.Name}  onError port=${boundary.internalPortName}")
      boundary.receiveError(cause)
    }

    override def shell: GraphInterpreterShell = boundary.shell
    override def logic: GraphStageLogic = boundary
    override def cancel(): Unit = ()
  }

  final class OnComplete(boundary: BatchingActorInputBoundary) extends SimpleBoundaryEvent {
    override def execute(): Unit = {
      if (GraphInterpreter.Debug)
        println(s"${boundary.shell.interpreter.Name}  onComplete port=${boundary.internalPortName}")
      boundary.receiveComplete()
    }

    override def shell: GraphInterpreterShell = boundary.shell
    override def logic: GraphStageLogic = boundary
    override def cancel(): Unit = ()
  }

  final class OnNext(boundary: BatchingActorInputBoundary, e: Any) extends SimpleBoundaryEvent {
    override def execute(): Unit = {
      if (GraphInterpreter.Debug)
        println(s"${boundary.shell.interpreter.Name} onNext $e port=${boundary.internalPortName}")
      boundary.receiveNext(e)
    }

    override def shell: GraphInterpreterShell = boundary.shell
    override def logic: GraphStageLogic = boundary
    override def cancel(): Unit = ()
  }

  final class OnNextBatch(boundary: BatchingActorInputBoundary, elements: Array[AnyRef]) extends SimpleBoundaryEvent {
    override def execute(): Unit = {
      if (GraphInterpreter.Debug)
        println(
          s"${boundary.shell.interpreter.Name} onNextBatch size=${elements.length} port=${boundary.internalPortName}")
      boundary.receiveNextBatch(elements)
    }

    override def shell: GraphInterpreterShell = boundary.shell
    override def logic: GraphStageLogic = boundary
    override def cancel(): Unit = ()
  }

  final class OnSubscribe(boundary: BatchingActorInputBoundary, subscription: Subscription)
      extends SimpleBoundaryEvent {
    override def execute(): Unit = {
      if (GraphInterpreter.Debug)
        println(s"${boundary.shell.interpreter.Name}  onSubscribe port=${boundary.internalPortName}")
      boundary.shell.subscribeArrived()
      boundary.receiveSubscribe(subscription)
    }

    override def shell: GraphInterpreterShell = boundary.shell
    override def logic: GraphStageLogic = boundary
    override def cancel(): Unit = ()
  }

  @InternalStableApi
  class BatchingActorInputBoundary(
      size: Int,
      val shell: GraphInterpreterShell,
      publisher: Publisher[Any],
      val internalPortName: String)
      extends UpstreamBoundaryStageLogic[Any]
      with OutHandler
      with BoundarySubscriber {

    if (size <= 0) throw new IllegalArgumentException("buffer size cannot be zero")
    if ((size & (size - 1)) != 0) throw new IllegalArgumentException("buffer size must be a power of two")

    private var actor: ActorRef = ActorRef.noSender
    private var upstream: Subscription = _
    private val inputBuffer = new Array[AnyRef](size)
    private var inputBufferElements = 0
    private var nextInputElementCursor = 0
    private var upstreamCompleted = false
    private var downstreamCanceled: Option[Throwable] = None
    private val IndexMask = size - 1

    private def requestBatchSize = math.max(1, inputBuffer.length / 2)
    private var batchRemaining = requestBatchSize

    val out: Outlet[Any] = Outlet[Any]("UpstreamBoundary:" + internalPortName)
    out.id = 0

    def setActor(actor: ActorRef): Unit = this.actor = actor

    override def preStart(): Unit = publisher.subscribe(this)

    final override def onError(t: Throwable): Unit = {
      ReactiveStreamsCompliance.requireNonNullException(t)
      actor ! new OnError(this, t)
    }

    final override def onSubscribe(s: Subscription): Unit = {
      ReactiveStreamsCompliance.requireNonNullSubscription(s)
      actor ! new OnSubscribe(this, s)
    }

    final override def onComplete(): Unit =
      actor ! new OnComplete(this)

    final override def onNext(t: Any): Unit = {
      ReactiveStreamsCompliance.requireNonNullElement(t)
      next(t.asInstanceOf[AnyRef])
    }

    final override def next(elem: AnyRef): Unit =
      actor ! new OnNext(this, elem)

    final override def batch(elements: Array[AnyRef]): Unit =
      actor ! new OnNextBatch(this, elements)

    @InternalStableApi
    private def dequeue(): Any = {
      val elem = inputBuffer(nextInputElementCursor)
      if (elem eq null) throw new IllegalArgumentException("Internal queue must never contain a null")
      inputBuffer(nextInputElementCursor) = null

      batchRemaining -= 1
      if (batchRemaining == 0 && !upstreamCompleted) {
        tryRequest(upstream, requestBatchSize)
        batchRemaining = requestBatchSize
      }

      inputBufferElements -= 1
      nextInputElementCursor = (nextInputElementCursor + 1) & IndexMask
      elem
    }

    @InternalStableApi
    private def clear(): Unit = {
      java.util.Arrays.fill(inputBuffer, 0, inputBuffer.length, null)
      inputBufferElements = 0
    }

    def cancel(cause: Throwable): Unit = {
      downstreamCanceled = Some(cause)
      if (!upstreamCompleted) {
        upstreamCompleted = true
        if (upstream ne null) tryCancel(upstream, cause)
        clear()
      }
    }

    @InternalStableApi
    def receiveNext(elem: Any): Unit = {
      if (!upstreamCompleted) {
        if (inputBufferElements == size) throw new IllegalStateException("Input buffer overrun")
        inputBuffer((nextInputElementCursor + inputBufferElements) & IndexMask) = elem.asInstanceOf[AnyRef]
        inputBufferElements += 1
        if (isAvailable(out)) push(out, dequeue())
      }
    }

    @InternalStableApi
    def receiveNextBatch(elements: Array[AnyRef]): Unit = {
      var i = 0
      while (i < elements.length) {
        receiveNext(elements(i))
        i += 1
      }
    }

    @InternalStableApi
    def onNextBatch(elements: Array[AnyRef]): Unit =
      receiveNextBatch(elements)

    def receiveError(e: Throwable): Unit =
      if (!upstreamCompleted || downstreamCanceled.isEmpty) {
        upstreamCompleted = true
        clear()
        fail(out, e)
      }

    // Call this when an error happens that does not come from the usual onError channel
    // (exceptions while calling RS interfaces, abrupt termination etc)
    def onInternalError(e: Throwable): Unit = {
      if (!(upstreamCompleted || downstreamCanceled.isDefined) && (upstream ne null)) {
        upstream.cancel()
      }
      if (!isClosed(out)) receiveError(e)
    }

    def receiveComplete(): Unit =
      if (!upstreamCompleted) {
        upstreamCompleted = true
        if (inputBufferElements == 0) complete(out)
      }

    def receiveSubscribe(subscription: Subscription): Unit = {
      ReactiveStreamsCompliance.requireNonNullSubscription(subscription)
      if (downstreamCanceled.isDefined) {
        upstreamCompleted = true
        tryCancel(subscription, downstreamCanceled.get)
      } else if (upstreamCompleted) {
        // onComplete or onError has been called before OnSubscribe
        tryCancel(subscription, SubscriptionWithCancelException.NoMoreElementsNeeded)
      } else if (upstream ne null) { // reactive streams spec 2.5
        tryCancel(subscription, new IllegalStateException("Publisher can only be subscribed once."))
      } else {
        upstream = subscription
        // Prefetch
        tryRequest(upstream, inputBuffer.length)
      }
    }

    setHandler(out, this)

    override def onPull(): Unit = {
      try {
        if (inputBufferElements > 1) push(out, dequeue())
        else if (inputBufferElements == 1) {
          if (upstreamCompleted) {
            push(out, dequeue())
            complete(out)
          } else push(out, dequeue())
        } else if (upstreamCompleted) {
          complete(out)
        }
      } catch {
        case s: SpecViolation => shell.tryAbort(s)
      }
    }

    override def onDownstreamFinish(cause: Throwable): Unit =
      try cancel(cause)
      catch {
        case s: SpecViolation => shell.tryAbort(s)
      }

    override def toString: String =
      s"BatchingActorInputBoundary(forPort=$internalPortName, fill=$inputBufferElements/$size, completed=$upstreamCompleted, canceled=$downstreamCanceled)"
  }

  final class SubscribePending(boundary: ActorOutputBoundary) extends SimpleBoundaryEvent {
    override def execute(): Unit = boundary.subscribePending()

    override def shell: GraphInterpreterShell = boundary.shell

    override def logic: GraphStageLogic = boundary

    override def cancel(): Unit = ()
  }

  final class RequestMore(boundary: ActorOutputBoundary, demand: Long) extends SimpleBoundaryEvent {
    override def execute(): Unit = {
      if (GraphInterpreter.Debug)
        println(s"${boundary.shell.interpreter.Name}  request  $demand port=${boundary.internalPortName}")
      boundary.requestMore(demand)
    }
    override def shell: GraphInterpreterShell = boundary.shell
    override def logic: GraphStageLogic = boundary
    override def cancel(): Unit = ()
  }
  final class Cancel(boundary: ActorOutputBoundary, cause: Throwable) extends SimpleBoundaryEvent {
    override def execute(): Unit = {
      if (GraphInterpreter.Debug)
        println(
          s"${boundary.shell.interpreter.Name}  cancel port=${boundary.internalPortName} cause=${cause.getMessage}")
      boundary.cancel(cause)
    }

    override def shell: GraphInterpreterShell = boundary.shell
    override def logic: GraphStageLogic = boundary
    override def cancel(): Unit = ()
  }

  private[stream] class OutputBoundaryPublisher(boundary: ActorOutputBoundary, internalPortName: String)
      extends Publisher[Any] {
    import ReactiveStreamsCompliance._

    // The subscriber of an subscription attempt is first placed in this list of pending subscribers.
    // The actor will call takePendingSubscribers to remove it from the list when it has received the
    // SubscribePending message. The AtomicReference is set to null by the shutdown method, which is
    // called by the actor from postStop. Pending (unregistered) subscription attempts are denied by
    // the shutdown method. Subscription attempts after shutdown can be denied immediately.
    private val pendingSubscribers = new AtomicReference[Seq[Subscriber[Any]]](Nil)

    protected val wakeUpMsg: Any = new SubscribePending(boundary)

    override def subscribe(subscriber: Subscriber[? >: Any]): Unit = {
      requireNonNullSubscriber(subscriber)
      @tailrec def doSubscribe(): Unit = {
        val current = pendingSubscribers.get
        if (current eq null)
          reportSubscribeFailure(subscriber)
        else {
          if (pendingSubscribers.compareAndSet(current, subscriber +: current)) {
            if (boundary.getActor ne null) boundary.getActor ! wakeUpMsg
          } else {
            doSubscribe() // CAS retry
          }
        }
      }

      doSubscribe()
    }

    def takePendingSubscribers(): Seq[Subscriber[Any]] = {
      val pending = pendingSubscribers.getAndSet(Nil)
      if (pending eq null) Nil else pending.reverse
    }

    def shutdown(reason: Option[Throwable]): Unit = {
      shutdownReason = OptionVal(reason.orNull)
      pendingSubscribers.getAndSet(null) match {
        case null    => // already called earlier
        case pending => pending.foreach(reportSubscribeFailure)
      }
    }

    @volatile private var shutdownReason: OptionVal[Throwable] = OptionVal.None

    private def reportSubscribeFailure(subscriber: Subscriber[Any]): Unit =
      try shutdownReason match {
          case OptionVal.Some(_: SpecViolation) => // ok, not allowed to call onError
          case OptionVal.Some(e)                =>
            tryOnSubscribe(subscriber, CancelledSubscription)
            tryOnError(subscriber, e)
          case _ =>
            tryOnSubscribe(subscriber, CancelledSubscription)
            tryOnComplete(subscriber)
        }
      catch {
        case _: SpecViolation => // nothing to do
      }

    override def toString: String = s"Publisher[$internalPortName]"
  }

  private[stream] class ActorOutputBoundary(val shell: GraphInterpreterShell, val internalPortName: String)
      extends DownstreamBoundaryStageLogic[Any]
      with InHandler {

    val in: Inlet[Any] = Inlet[Any]("UpstreamBoundary:" + internalPortName)
    in.id = 0

    val publisher = new OutputBoundaryPublisher(this, internalPortName)

    @volatile private var actor: ActorRef = null
    def setActor(actor: ActorRef): Unit = this.actor = actor
    def getActor: ActorRef = this.actor

    private var subscriber: Subscriber[Any] = _
    private var boundarySubscriber: BoundarySubscriber = _
    private var downstreamDemand: Long = 0L
    // This flag is only used if complete/fail is called externally since this op turns into a Finished one inside the
    // interpreter (i.e. inside this op this flag has no effects since if it is completed the op will not be invoked)
    private var downstreamCompletionCause: Option[Throwable] = None
    def downstreamCompleted: Boolean = downstreamCompletionCause.isDefined

    // when upstream failed before we got the exposed publisher
    private var upstreamCompleted: Boolean = false

    private var firstBatchedElement: AnyRef = _
    private var batchedElements: Array[AnyRef] = _
    private var batchedElementIndex = 0

    private final val InitialBatchSize = 16
    private final val MaxBatchSize = 1024

    private def onNext(elem: Any): Unit = {
      downstreamDemand -= 1
      if (boundarySubscriber eq null) tryOnNext(subscriber, elem)
      else enqueueBatchElement(elem)
    }

    private def enqueueBatchElement(elem: Any): Unit = {
      ReactiveStreamsCompliance.requireNonNullElement(elem)
      val element = elem.asInstanceOf[AnyRef]
      if (batchedElementIndex == MaxBatchSize) flushBatch()
      val index = batchedElementIndex
      if (index == 0) {
        firstBatchedElement = element
      } else {
        var elements = batchedElements
        if (elements eq null) {
          elements = new Array[AnyRef](InitialBatchSize)
          batchedElements = elements
        } else if (index == elements.length) {
          val newElements = new Array[AnyRef](index << 1)
          System.arraycopy(elements, 0, newElements, 0, index)
          elements = newElements
          batchedElements = elements
        }
        if (index == 1) elements(0) = firstBatchedElement
        elements(index) = element
      }
      batchedElementIndex = index + 1
    }

    def flushBatch(): Unit = {
      val count = batchedElementIndex
      if (count == 0) return

      val boundary = boundarySubscriber
      if (boundary eq null) {
        clearBatch()
        return
      }

      if (count == 1) boundary.next(firstBatchedElement)
      else {
        val elements = new Array[AnyRef](count)
        System.arraycopy(batchedElements, 0, elements, 0, count)
        boundary.batch(elements)
      }

      clearBatch()
    }

    private def clearBatch(): Unit = {
      val count = batchedElementIndex
      if (count != 0) {
        firstBatchedElement = null
        if (batchedElements ne null)
          java.util.Arrays.fill(batchedElements, 0, count, null)
        batchedElementIndex = 0
      }
    }

    private def complete(): Unit = {
      // No need to complete if had already been cancelled, or we closed earlier
      if (!(upstreamCompleted || downstreamCompleted)) {
        upstreamCompleted = true
        flushBatch()
        publisher.shutdown(None)
        if (subscriber ne null) tryOnComplete(subscriber)
      }
    }

    def fail(e: Throwable): Unit = {
      // No need to fail if had already been cancelled, or we closed earlier
      if (!(downstreamCompleted || upstreamCompleted)) {
        flushBatch()
        upstreamCompleted = true
        publisher.shutdown(Some(e))
        if ((subscriber ne null) && !e.isInstanceOf[SpecViolation]) tryOnError(subscriber, e)
      } else clearBatch()
    }

    setHandler(in, this)

    override def onPush(): Unit = {
      try {
        onNext(grab(in))
        if (downstreamCompleted) cancel(in, downstreamCompletionCause.get)
        else if (downstreamDemand > 0) pull(in)
      } catch {
        case s: SpecViolation => shell.tryAbort(s)
      }
    }

    override def onUpstreamFinish(): Unit =
      try complete()
      catch {
        case s: SpecViolation => shell.tryAbort(s)
      }

    override def onUpstreamFailure(cause: Throwable): Unit =
      try fail(cause)
      catch {
        case s: SpecViolation => shell.tryAbort(s)
      }

    def subscribePending(): Unit =
      publisher.takePendingSubscribers().foreach { sub =>
        if (subscriber eq null) {
          subscriber = sub
          boundarySubscriber = sub match {
            case boundary: BatchingActorInputBoundary if boundary.attributes.contains(UnbatchedInput) => null
            case boundary: BoundarySubscriber                                                         => boundary
            case _                                                                                    => null
          }
          val subscription = new Subscription with SubscriptionWithCancelException {
            override def request(elements: Long): Unit = actor ! new RequestMore(ActorOutputBoundary.this, elements)
            override def cancel(cause: Throwable): Unit = actor ! new Cancel(ActorOutputBoundary.this, cause)

            override def toString = s"BoundarySubscription[$actor, $internalPortName]"
          }

          tryOnSubscribe(subscriber, subscription)
          // TODO: add interpreter name back
          if (GraphInterpreter.Debug) println(s" subscribe subscriber=$sub")
        } else
          rejectAdditionalSubscriber(sub, s"${Logging.simpleName(this)}")
      }

    def requestMore(elements: Long): Unit = {
      if (elements < 1) {
        cancel(in, ReactiveStreamsCompliance.numberOfElementsInRequestMustBePositiveException)
        fail(ReactiveStreamsCompliance.numberOfElementsInRequestMustBePositiveException)
      } else {
        downstreamDemand += elements
        if (downstreamDemand < 0)
          downstreamDemand = Long.MaxValue // Long overflow, Reactive Streams Spec 3:17: effectively unbounded
        if (!hasBeenPulled(in) && !isClosed(in)) pull(in)
      }
    }

    def cancel(cause: Throwable): Unit = {
      clearBatch()
      downstreamCompletionCause = Some(cause)
      subscriber = null
      boundarySubscriber = null
      publisher.shutdown(Some(new ActorPublisher.NormalShutdownException))
      cancel(in, cause)
    }

    override def toString: String =
      s"ActorOutputBoundary(port=$internalPortName, demand=$downstreamDemand, finished=$downstreamCompleted)"
  }

}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] object GraphInterpreterShell {
  import ActorGraphInterpreter.{ ActorOutputBoundary, BatchingActorInputBoundary, BoundaryEvent }

  private val EmptyOutputBoundaries = new Array[ActorOutputBoundary](0)
  private val EmptyInputBoundaries = new Array[BatchingActorInputBoundary](0)

  /**
   * @param promise Will be completed upon processing the event, or failed if processing the event throws
   *                if the event isn't ever processed the promise (the operator stops) is failed elsewhere
   */
  final class AsyncInput(
      override val shell: GraphInterpreterShell,
      logic: GraphStageLogic,
      evt: Any,
      promise: Promise[Done],
      handler: (Any) => Unit)
      extends BoundaryEvent {

    @InternalStableApi
    override def execute(eventLimit: Int): Int = {
      if (!shell.waitingForShutdown) {
        handler match {
          case eventLimitHandler: GraphInterpreter.EventLimitHandler =>
            shell.runEventLimitHandler(logic, evt, promise, eventLimitHandler, eventLimit)
          case _ =>
            shell.interpreter.runAsyncInput(logic, evt, promise, handler)
            if (eventLimit == 1 && shell.interpreter.isSuspended) {
              shell.flushOutputs()
              shell.sendResume(true)
              0
            } else shell.runBatch(eventLimit - 1)
        }
      } else {
        eventLimit
      }
    }

    override def cancel(): Unit = ()
  }

  final class ResumeShell(override val shell: GraphInterpreterShell) extends BoundaryEvent {
    override def execute(eventLimit: Int): Int =
      if (!shell.waitingForShutdown) {
        if (GraphInterpreter.Debug) println(s"${shell.interpreter.Name}  resume")
        if (shell.interpreter.isSuspended) shell.runBatch(eventLimit) else eventLimit
      } else eventLimit

    override def cancel(): Unit = ()
  }

  final class Abort(override val shell: GraphInterpreterShell) extends BoundaryEvent {
    override def execute(eventLimit: Int): Int = {
      if (shell.waitingForShutdown) {
        shell.subscribesPending = 0
        val subscriptionTimeout = shell.attributes.mandatoryAttribute[ActorAttributes.StreamSubscriptionTimeout].timeout
        shell.tryAbort(
          new TimeoutException(
            "Streaming actor has been already stopped processing (normally), but not all of its " +
            s"inputs or outputs have been subscribed in [$subscriptionTimeout]. Aborting actor now."))
      }
      0
    }

    override def cancel(): Unit = ()
  }
}

@InternalApi private[pekko] final class GraphInterpreterShell(
    var connections: Array[Connection],
    var logics: Array[GraphStageLogic],
    val attributes: Attributes,
    val mat: ExtendedActorMaterializer) {

  import ActorGraphInterpreter._
  import GraphInterpreterShell._

  private var self: ActorRef = _
  lazy val log = Logging(mat.system.eventStream, self)

  private var enqueueToShortCircuit: (Any) => Unit = _

  lazy val interpreter: GraphInterpreter =
    new GraphInterpreter(mat, log, logics, connections,
      (logic, event, promise, handler) => {
        val asyncInput = new AsyncInput(this, logic, event, promise, handler)
        val currentInterpreter = GraphInterpreter.currentInterpreterOrNull
        if ((currentInterpreter eq null) || (currentInterpreter.context ne self))
          self ! asyncInput
        else enqueueToShortCircuit(asyncInput)
      }, attributes.mandatoryAttribute[ActorAttributes.FuzzingMode].enabled, self)

  // TODO: really needed?
  private var subscribesPending = 0

  private var inputs: Array[BatchingActorInputBoundary] = EmptyInputBoundaries
  private var outputs: Array[ActorOutputBoundary] = EmptyOutputBoundaries

  /*
   * Limits the number of events processed by the interpreter before scheduling
   * a self-message for fairness with other actors. The basic assumption here is
   * to give each input buffer slot a chance to run through the whole pipeline
   * and back (for the demand).
   *
   * Considered use case:
   *  - assume a composite Sink of one expand and one fold
   *  - assume an infinitely fast source of data
   *  - assume maxInputBufferSize == 1
   *  - if the event limit is greater than maxInputBufferSize * (ins + outs) than there will always be expand activity
   *  because no data can enter “fast enough” from the outside
   */
  // TODO: Fix event limit heuristic
  val shellEventLimit = attributes.mandatoryAttribute[Attributes.InputBuffer].max * 16
  // Limits the number of events processed by the interpreter on an abort event.
  // TODO: Better heuristic here
  private val abortLimit = shellEventLimit * 2
  private var resumeScheduled = false
  private var waitingEventLimitHandlers: util.ArrayDeque[GraphInterpreter.EventLimitHandler] = _

  def isInitialized: Boolean = self != null
  def init(
      self: ActorRef,
      subMat: SubFusingActorMaterializerImpl,
      enqueueToShortCircuit: (Any) => Unit,
      eventLimit: Int): Int = {
    this.self = self
    this.enqueueToShortCircuit = enqueueToShortCircuit
    val logicCount = logics.length
    var i = 0
    var inputBoundaryCount = 0
    var outputBoundaryCount = 0
    while (i < logicCount) {
      val logic = logics(i)
      logic match {
        case _: BatchingActorInputBoundary => inputBoundaryCount += 1
        case _: ActorOutputBoundary        => outputBoundaryCount += 1
        case _                             =>
      }
      i += 1
    }

    val initializedInputs =
      if (inputBoundaryCount == 0) EmptyInputBoundaries else new Array[BatchingActorInputBoundary](inputBoundaryCount)
    val initializedOutputs =
      if (outputBoundaryCount == 0) EmptyOutputBoundaries else new Array[ActorOutputBoundary](outputBoundaryCount)

    i = 0
    var inputIndex = 0
    var outputIndex = 0
    while (i < logicCount) {
      val logic = logics(i)
      logic match {
        case in: BatchingActorInputBoundary =>
          in.setActor(self)
          subscribesPending += 1
          initializedInputs(inputIndex) = in
          inputIndex += 1
        case out: ActorOutputBoundary =>
          out.setActor(self)
          out.subscribePending()
          initializedOutputs(outputIndex) = out
          outputIndex += 1
        case _ =>
      }
      i += 1
    }
    inputs = initializedInputs
    outputs = initializedOutputs

    interpreter.init(subMat)
    runBatch(eventLimit)
  }

  def processEvent(event: BoundaryEvent, eventLimit: Int): Int = {
    resumeScheduled = false
    event.execute(eventLimit)
  }

  private var interpreterCompleted = false
  def isTerminated: Boolean = interpreterCompleted && canShutDown

  private def canShutDown: Boolean = subscribesPending == 0

  def subscribeArrived(): Unit = {
    subscribesPending -= 1
  }

  private var waitingForShutdown: Boolean = false

  val resume = new ResumeShell(this)

  def sendResume(sendResume: Boolean): Unit = {
    resumeScheduled = true
    if (sendResume) self ! resume
    else enqueueToShortCircuit(resume)
  }

  def runEventLimitHandler(
      logic: GraphStageLogic,
      evt: Any,
      promise: Promise[Done],
      handler: GraphInterpreter.EventLimitHandler,
      actorEventLimit: Int): Int = {
    try {
      val actorLimitAfterAsyncInput = actorEventLimit - 1
      val interpreterLimit = Math.min(actorLimitAfterAsyncInput, shellEventLimit)
      val handlerRemaining = interpreter.runAsyncInput(logic, evt, promise, handler, interpreterLimit)
      val remaining = interpreter.execute(handlerRemaining)

      if (handler.isWaitingForInterpreter) {
        if (interpreter.isSuspended) {
          if (waitingEventLimitHandlers eq null)
            waitingEventLimitHandlers = new util.ArrayDeque[GraphInterpreter.EventLimitHandler]()
          waitingEventLimitHandlers.addLast(handler)
        } else handler.onInterpreterIdle()
      }

      finishBatch(actorLimitAfterAsyncInput - interpreterLimit + remaining)
    } catch {
      case NonFatal(e) =>
        tryAbort(e)
        actorEventLimit - 1
    }
  }

  def runBatch(actorEventLimit: Int): Int = {
    try {
      val interpreterLimit = Math.min(actorEventLimit, shellEventLimit)
      val remaining = interpreter.execute(interpreterLimit)
      finishBatch(actorEventLimit - interpreterLimit + remaining)
    } catch {
      case NonFatal(e) =>
        tryAbort(e)
        actorEventLimit - 1
    }
  }

  private def finishBatch(remainingQuota: Int): Int = {
    flushOutputs()
    if (interpreter.isCompleted) {
      // Cannot stop right away if not completely subscribed
      if (canShutDown) interpreterCompleted = true
      else {
        waitingForShutdown = true
        val subscriptionTimeout = attributes.mandatoryAttribute[ActorAttributes.StreamSubscriptionTimeout].timeout
        mat.scheduleOnce(subscriptionTimeout, () => self ! new Abort(GraphInterpreterShell.this))
      }
    } else if (interpreter.isSuspended && !resumeScheduled) sendResume(remainingQuota == 0)

    if (!interpreter.isSuspended && (waitingEventLimitHandlers ne null)) {
      val handlers = waitingEventLimitHandlers
      waitingEventLimitHandlers = null
      while (!handlers.isEmpty) handlers.removeFirst().onInterpreterIdle()
    }

    remainingQuota
  }

  private def flushOutputs(): Unit = {
    val outputBoundaries = outputs
    val count = outputBoundaries.length
    var i = 0
    while (i < count) {
      outputBoundaries(i).flushBatch()
      i += 1
    }
  }

  /**
   * Attempts to abort execution, by first propagating the reason given until either
   *  - the interpreter successfully finishes
   *  - the event limit is reached
   *  - a new error is encountered
   */
  def tryAbort(ex: Throwable): Unit = {
    val reason = ex match {
      case s: SpecViolation =>
        new IllegalStateException("Shutting down because of violation of the Reactive Streams specification.", s)
      case _ => ex
    }

    // This should handle termination while interpreter is running. If the upstream have been closed already this
    // call has no effect and therefore does the right thing: nothing.
    try {
      val inputBoundaries = inputs
      val inputsCount = inputBoundaries.length
      var inputIndex = 0
      while (inputIndex < inputsCount) {
        inputBoundaries(inputIndex).onInternalError(reason)
        inputIndex += 1
      }
      interpreter.execute(abortLimit)
      interpreter.finish()
    } catch {
      case NonFatal(_) =>
      // We are already handling an abort caused by an error, there is nothing we can do with new errors caused
      // by the abort itself. We just give up here.
    } finally {
      interpreterCompleted = true
      // Will only have an effect if the above call to the interpreter failed to emit a proper failure to the downstream
      // otherwise this will have no effect
      val outputBoundaries = outputs
      val count = outputBoundaries.length
      var i = 0
      while (i < count) {
        outputBoundaries(i).fail(reason)
        i += 1
      }
      val inputBoundaries = inputs
      val inputsCount = inputBoundaries.length
      var inputIndex = 0
      while (inputIndex < inputsCount) {
        inputBoundaries(inputIndex).cancel(reason)
        inputIndex += 1
      }
    }
  }

  def toSnapshot: InterpreterSnapshot = {
    if (!isInitialized)
      UninitializedInterpreterImpl(logics.zipWithIndex.map {
        case (logic, idx) =>
          LogicSnapshotImpl(idx, logic.toString, logic.attributes)
      }.toVector)
    else interpreter.toSnapshot
  }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final class ActorGraphInterpreter(private var _initial: GraphInterpreterShell)
    extends Actor
    with ActorLogging {
  import ActorGraphInterpreter._

  var activeInterpreters = Set.empty[GraphInterpreterShell]
  var newShells: List[GraphInterpreterShell] = Nil
  val subFusingMaterializerImpl = new SubFusingActorMaterializerImpl(_initial.mat, registerShell)

  def tryInit(shell: GraphInterpreterShell): Boolean =
    try {
      currentLimit = shell.init(self, subFusingMaterializerImpl, enqueueToShortCircuit, currentLimit)
      if (GraphInterpreter.Debug)
        println(s"registering new shell in ${shell}\n  ${shell.toString.replace("\n", "\n  ")}")
      if (shell.isTerminated) false
      else {
        activeInterpreters += shell
        true
      }
    } catch {
      case NonFatal(e) =>
        log.error(e, "initialization of GraphInterpreterShell failed for {}", shell)
        false
    }

  // this limits number of messages that can be processed synchronously during one actor receive.
  private val eventLimit: Int = _initial.attributes.mandatoryAttribute[ActorAttributes.SyncProcessingLimit].limit
  private var currentLimit: Int = eventLimit
  // this is a var in order to save the allocation when no short-circuiting actually happens
  private var shortCircuitBuffer: util.ArrayDeque[Any] = null

  def enqueueToShortCircuit(input: Any): Unit = {
    if (shortCircuitBuffer eq null) shortCircuitBuffer = new util.ArrayDeque[Any]()
    shortCircuitBuffer.addLast(input)
  }

  def registerShell(shell: GraphInterpreterShell): ActorRef = {
    newShells ::= shell
    enqueueToShortCircuit(Resume)
    self
  }

  /*
   * Avoid performing the initialization (which start the first runBatch())
   * within registerShell in order to avoid unbounded recursion.
   */
  @tailrec private def finishShellRegistration(): Unit =
    newShells match {
      case Nil           => if (activeInterpreters.isEmpty) context.stop(self)
      case shell :: tail =>
        newShells = tail
        if (shell.isInitialized) {
          // yes, this steals another shell’s Resume, but that’s okay because extra ones will just not do anything
          finishShellRegistration()
        } else if (!tryInit(shell)) {
          if (activeInterpreters.isEmpty) finishShellRegistration()
        }
    }

  private def hasConnection(connections: Array[Connection]): Boolean = {
    var i = 0
    while (i < connections.length && (connections(i) eq null)) i += 1
    i < connections.length
  }

  override def preStart(): Unit = {
    // An empty initial shell may still have a null connection slot, but has no stream work.
    if (_initial.logics.length != 0 || hasConnection(_initial.connections)) tryInit(_initial)
    // Release reference to initial shell to avoid keeping it alive after it is shut down
    // when the actor is still alive hosting other subfused interpreters
    _initial = null
    if (activeInterpreters.isEmpty && newShells.isEmpty) context.stop(self)
    else if (shortCircuitBuffer ne null) shortCircuitBatch()
  }

  @tailrec private def shortCircuitBatch(): Unit = {
    if (shortCircuitBuffer.isEmpty) ()
    else if (currentLimit == 0) {
      self ! Resume
    } else {
      shortCircuitBuffer.pollFirst() match {
        case b: BoundaryEvent => processEvent(b)
        case Resume           => finishShellRegistration()
        case unexpected       =>
          throw new IllegalStateException(s"Unexpected element in short circuit buffer: '${unexpected.getClass}'")
      }
      shortCircuitBatch()
    }
  }

  private def processEvent(b: BoundaryEvent): Unit = {
    val shell = b.shell

    if (!shell.isTerminated && (shell.isInitialized || tryInit(shell))) {
      try currentLimit = shell.processEvent(b, currentLimit)
      catch {
        case NonFatal(e) => shell.tryAbort(e)
      }

      if (shell.isTerminated) {
        activeInterpreters -= shell
        if (activeInterpreters.isEmpty && newShells.isEmpty) context.stop(self)
      }
    } else {
      // signal to telemetry that this event won't be processed
      b.cancel()
    }
  }

  override def receive: Receive = {
    case b: BoundaryEvent =>
      currentLimit = eventLimit
      processEvent(b)
      if (shortCircuitBuffer ne null) shortCircuitBatch()

    case Resume =>
      currentLimit = eventLimit
      if (shortCircuitBuffer ne null) shortCircuitBatch()

    case Snapshot =>
      sender() ! StreamSnapshotImpl(
        self.path,
        activeInterpreters.map(shell => shell.toSnapshot.asInstanceOf[RunningInterpreter]).toSeq,
        newShells.map(shell => shell.toSnapshot.asInstanceOf[UninitializedInterpreter]))
  }

  override def postStop(): Unit = {
    if (shortCircuitBuffer ne null) {
      while (!shortCircuitBuffer.isEmpty) {
        shortCircuitBuffer.pollFirst() match {
          case b: BoundaryEvent =>
            // signal to telemetry that this event won't be processed
            b.cancel()
          case _ => // ignore
        }
      }
    }
    // avoid creating exception in happy case since it uses self.toString which is somewhat slow
    if (activeInterpreters.nonEmpty || newShells.nonEmpty) {
      val ex = AbruptTerminationException(self)
      activeInterpreters.foreach(_.tryAbort(ex))
      activeInterpreters = Set.empty[GraphInterpreterShell]
      newShells.foreach(s => if (tryInit(s)) s.tryAbort(ex))
    }
  }
}
