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

import java.util.concurrent.{ ThreadLocalRandom, TimeUnit }

import scala.concurrent.Promise
import scala.util.control.NonFatal

import com.typesafe.config.ConfigException

import org.apache.pekko
import pekko.Done
import pekko.actor.{ ActorRef, ExtendedActorSystem, Extension, ExtensionId }
import pekko.annotation.{ InternalApi, InternalStableApi }
import pekko.event.Logging
import pekko.event.LoggingAdapter
import pekko.stream.Attributes.LogLevels
import pekko.stream._
import pekko.stream.snapshot._
import pekko.stream.stage._
import pekko.util.{ Clock, NanoClock }

/**
 * INTERNAL API
 *
 * (See the class for the documentation of the internals)
 */
@InternalApi private[pekko] object GraphInterpreter {

  private val ErrorThrottleConfigPath = "pekko.stream.materializer.stage-errors-log-throttle-period"

  private final class ErrorThrottleSettings(val nanos: Long) extends Extension

  private object ErrorThrottleSettings extends ExtensionId[ErrorThrottleSettings] {
    override def createExtension(system: ExtendedActorSystem): ErrorThrottleSettings = {
      val config = system.settings.config
      val nanos =
        try {
          val value = config.getString(ErrorThrottleConfigPath)
          if (pekko.util.Helpers.toRootLowerCase(value) == "off") 0L
          else {
            val duration = config.getDuration(ErrorThrottleConfigPath, TimeUnit.NANOSECONDS)
            if (duration <= 0L)
              throw new ConfigException.BadValue(ErrorThrottleConfigPath, "Expected a positive duration or 'off'")
            duration
          }
        } catch {
          case e: ConfigException =>
            // A logging option must not replace the exception the stage is already reporting.
            system.log.warning("Ignoring invalid stream error log throttle [{}]: {}", ErrorThrottleConfigPath,
              e.getMessage)
            0L
        }
      new ErrorThrottleSettings(nanos)
    }
  }

  // Keep the opt-in window on the monotonic nanosecond clock, not the coarser scheduled clock.
  private lazy val ErrorLogClock: Clock = new NanoClock

  private[fusing] final class StageErrorLogThrottle(
      periodNanos: Long,
      log: LoggingAdapter,
      clock: Clock) {
    def this(periodNanos: Long, log: LoggingAdapter) = this(periodNanos, log, ErrorLogClock)

    require(periodNanos > 0L, "Expected a positive stage error log throttle period")
    private[this] var lastErrorLogTime: Long = 0L
    private[this] var initialized: Boolean = false
    private[this] var suppressed: Long = 0L

    def shouldLog(): Boolean = shouldLog(clock.currentTime())

    def shouldLog(nowNanos: Long): Boolean =
      if (!initialized || nowNanos - lastErrorLogTime >= periodNanos) {
        flush()
        initialized = true
        lastErrorLogTime = nowNanos
        true
      } else {
        if (suppressed < Long.MaxValue) suppressed += 1L
        false
      }

    def flush(): Unit = {
      val count = suppressed
      suppressed = 0L
      if (count > 0L) {
        val message = "{} additional stage error(s) were suppressed during throttle period"
        if (log.isWarningEnabled) log.warning(message, count)
        else if (log.isErrorEnabled) log.error(message, count)
      }
    }
  }

  /**
   * Compile time constant, enable it for debug logging to the console.
   */
  final val Debug = false

  final val NoEvent = null

  final val InReady = 1
  final val Pulling = 2
  final val Pushing = 4
  final val OutReady = 8

  final val InClosed = 16
  final val OutClosed = 32
  final val InFailed = 64

  final val PullStartFlip = 3 // 0011
  final val PullEndFlip = 10 // 1010
  final val PushStartFlip = 12 // 1100
  final val PushEndFlip = 5 // 0101

  final val KeepGoingFlag = 0x4000000
  final val KeepGoingMask = 0x3FFFFFF

  /**
   * INTERNAL API
   *
   * An async input handler that shares the interpreter event budget of the enclosing shell. The handler returns the
   * unused part of `eventLimit`. If it has to stop while interpreter events are still pending, the shell invokes
   * `onInterpreterIdle` after those events have been processed.
   */
  @InternalApi private[stream] trait EventLimitHandler extends (Any => Unit) {
    def apply(event: Any, eventLimit: Int): Int
    def isWaitingForInterpreter: Boolean
    def onInterpreterIdle(): Unit
  }

  /**
   * Marker object that indicates that a port holds no element since it was already grabbed. The port is still pullable,
   * but there is no more element to grab.
   */
  case object Empty

  /** Marker class that indicates that a port was failed with a given cause and a potential outstanding element */
  final case class Failed(ex: Throwable, previousElem: Any)

  /** Marker class that indicates that a port was cancelled with a given cause */
  final case class Cancelled(cause: Throwable)

  abstract class UpstreamBoundaryStageLogic[T] extends GraphStageLogic(inCount = 0, outCount = 1) {
    def out: Outlet[T]
  }

  abstract class DownstreamBoundaryStageLogic[T] extends GraphStageLogic(inCount = 1, outCount = 0) {
    def in: Inlet[T]
  }

  val singleNoAttribute: Array[Attributes] = Array(Attributes.none)

  /**
   * INTERNAL API
   *
   * Contains all the necessary information for the GraphInterpreter to be able to implement a connection
   * between an output and input ports.
   *
   * @param id Identifier of the connection.
   * @param inOwner The operator logic that corresponds to the input side of the connection.
   * @param outOwner The operator logic that corresponds to the output side of the connection.
   * @param inHandler The handler that contains the callback for input events.
   * @param outHandler The handler that contains the callback for output events.
   */
  @InternalStableApi
  final class Connection(
      var id: Int,
      var inOwner: GraphStageLogic,
      var outOwner: GraphStageLogic,
      var inHandler: InHandler,
      var outHandler: OutHandler) {

    /** See [[GraphInterpreter]] about possible states */
    var portState: Int = InReady

    /**
     * Can either be
     *  * an in-flight element
     *  * a failure (with an optional in-flight element), if elem.isInstanceOf[Failed]
     *  * a cancellation cause, if elem.isInstanceOf[Cancelled]
     */
    var slot: Any = Empty
  }

  private val _currentInterpreter = new ThreadLocal[Array[AnyRef]] {
    /*
     * Using an Object-array avoids holding on to the GraphInterpreter class
     * when this accidentally leaks onto threads that are not stopped when this
     * class should be unloaded.
     */
    override def initialValue: Array[AnyRef] = new Array(1)
  }

  /**
   * INTERNAL API
   */
  private[pekko] def currentInterpreter: GraphInterpreter =
    _currentInterpreter.get()(0).asInstanceOf[GraphInterpreter].nonNull
  // nonNull is just a debug helper to find nulls more timely

  /**
   * INTERNAL API
   */
  private[pekko] def currentInterpreterOrNull: GraphInterpreter =
    _currentInterpreter.get()(0).asInstanceOf[GraphInterpreter]

}

/**
 * INTERNAL API
 *
 * From an external viewpoint, the GraphInterpreter takes an assembly of graph processing stages and provides facilities
 * to execute and interact with this assembly.
 *
 * The lifecycle of the Interpreter is roughly the following:
 *  - [[init]] is called
 *  - [[execute]] is called whenever there is need for execution, providing an upper limit on the processed events
 *  - [[finish]] is called before the interpreter is disposed, preferably after [[isCompleted]] returned true, although
 *    in abort cases this is not strictly necessary
 *
 * The [[execute]] method of the interpreter accepts an upper bound on the events it will process. After this limit
 * is reached or there are no more pending events to be processed, the call returns. It is possible to inspect
 * if there are unprocessed events left via the [[isSuspended]] method. [[isCompleted]] returns true once all operators
 * reported completion inside the interpreter.
 *
 * The internal architecture of the interpreter is based on the usage of arrays and optimized for reducing allocations
 * on the hot paths.
 *
 * One of the basic abstractions inside the interpreter is the [[pekko.stream.impl.fusing.GraphInterpreter.Connection]].
 * A connection represents an output-input port pair (an analogue for a connected RS Publisher-Subscriber pair).
 * The Connection object contains all the necessary data for the interpreter to pass elements, demand, completion
 * or errors across the Connection.
 * In particular
 *  - portStates contains a bitfield that tracks the states of the ports (output-input) corresponding to this
 *    connection. This bitfield is used to decode the event that is in-flight.
 *  - connectionSlot contains a potential element or exception that accompanies the
 *    event encoded in the portStates bitfield
 *  - inHandler contains the [[InHandler]] instance that handles the events corresponding
 *    to the input port of the connection
 *  - outHandler contains the [[OutHandler]] instance that handles the events corresponding
 *    to the output port of the connection
 *
 * On top of the Connection table there is an eventQueue, represented as a circular buffer of Connections. The queue
 * contains the Connections that have pending events to be processed. The pending event itself is encoded
 * in the portState bitfield of the Connection. This implies that there can be only one event in flight for a given
 * Connection, which is true in almost all cases, except a complete-after-push or fail-after-push which has to
 * be decoded accordingly.
 *
 * The layout of the portState bitfield is the following:
 *
 *             |- state machn.-| Only one bit is hot among these bits
 *  64  32  16 | 8   4   2   1 |
 * +---+---+---|---+---+---+---|
 *   |   |   |   |   |   |   |
 *   |   |   |   |   |   |   |  From the following flags only one is active in any given time. These bits encode
 *   |   |   |   |   |   |   |  state machine states, and they are "moved" around using XOR masks to keep other bits
 *   |   |   |   |   |   |   |  intact.
 *   |   |   |   |   |   |   |
 *   |   |   |   |   |   |   +- InReady:  The input port is ready to be pulled
 *   |   |   |   |   |   +----- Pulling:  A pull is active, but have not arrived yet (queued)
 *   |   |   |   |   +--------- Pushing:  A push is active, but have not arrived yet (queued)
 *   |   |   |   +------------- OutReady: The output port is ready to be pushed
 *   |   |   |
 *   |   |   +----------------- InClosed:  The input port is closed and will not receive any events.
 *   |   |                                 A push might be still in flight which will be then processed first.
 *   |   +--------------------- OutClosed: The output port is closed and will not receive any events.
 *   +------------------------- InFailed:  Always set in conjunction with InClosed. Indicates that the close event
 *                                         is a failure
 *
 * Sending an event is usually the following sequence:
 *  - An action is requested by an operator logic (push, pull, complete, etc.)
 *  - the state machine in portStates is transitioned from a ready state to a pending event
 *  - the affected Connection is enqueued
 *
 * Receiving an event is usually the following sequence:
 *  - the Connection to be processed is dequeued
 *  - the type of the event is determined from the bits set on portStates
 *  - the state machine in portStates is transitioned to a ready state
 *  - using the inHandlers/outHandlers table the corresponding callback is called on the operator logic.
 *
 * Because of the FIFO construction of the queue the interpreter is fair, i.e. a pending event is always executed
 * after a bounded number of other events. This property, together with suspendability means that even infinite cycles can
 * be modeled, or even dissolved (if preempted and a "stealing" external event is injected; for example the non-cycle
 * edge of a balance is pulled, dissolving the original cycle).
 */
@InternalApi private[pekko] final class GraphInterpreter(
    val materializer: Materializer,
    val log: LoggingAdapter,
    val logics: Array[GraphStageLogic], // Array of stage logics
    val connections: Array[GraphInterpreter.Connection],
    val onAsyncInput: (GraphStageLogic, Any, Promise[Done], (Any) => Unit) => Unit,
    val fuzzingMode: Boolean,
    val context: ActorRef) {
  import GraphInterpreter._

  private val ChaseLimit = if (fuzzingMode) 0 else 16

  /**
   * INTERNAL API
   */
  @InternalApi private[stream] var activeStage: GraphStageLogic = _

  // The number of currently running stages. Once this counter reaches zero, the interpreter is considered to be
  // completed
  private var runningStages = logics.length

  // Counts how many active connections a stage has. Once it reaches zero, the stage is automatically stopped.
  private val shutdownCounter = Array.tabulate(logics.length) { i =>
    logics(i).handlers.length
  }

  // Marks whether a stage has been finalized (finalizeStage been called) or not
  private val finalizedMark = Array.fill(logics.length)(false)

  // Number of stages whose preStart has been invoked. Zero-port stages are completed from construction, so
  // finalization scans during init must not include later stages that have not been started yet.
  private var initializedStages = 0

  // Connection owners are released when their stages complete, but snapshots still need stable endpoint identities.
  private val connectionInStageIds = connectionStageIds(isInput = true)
  private val connectionOutStageIds = connectionStageIds(isInput = false)

  private def connectionStageIds(isInput: Boolean): Array[Int] = {
    val stageIds = new Array[Int](connections.length)
    var i = 0
    while (i < connections.length) {
      val connection = connections(i)
      if (connection ne null) {
        val owner = if (isInput) connection.inOwner else connection.outOwner
        stageIds(i) = if (owner ne null) owner.stageId else -1
      } else stageIds(i) = -1
      i += 1
    }
    stageIds
  }

  private var _subFusingMaterializer: Materializer = _
  private lazy val defaultErrorReportingLogLevel = LogLevels.defaultErrorLevel(materializer.system)

  // Read the opt-in once, only when an ERROR could be logged. The disabled path allocates no window.
  private[this] lazy val throttlePeriodNanos: Long = {
    val system =
      try materializer.system
      catch {
        case _: UnsupportedOperationException => null // NoMaterializer in tests
      }
    if (system eq null) 0L else ErrorThrottleSettings(system).nanos
  }
  private[this] var errorLogThrottle: StageErrorLogThrottle = _

  def subFusingMaterializer: Materializer = _subFusingMaterializer

  // An event queue implemented as a circular buffer
  // FIXME: This calculates the maximum size ever needed, but most assemblies can run on a smaller queue
  private val eventQueue = new Array[Connection](1 << (32 - Integer.numberOfLeadingZeros(connections.length - 1)))
  private val mask = eventQueue.length - 1
  private var queueHead: Int = 0
  private var queueTail: Int = 0

  private var chaseCounter = 0 // the first events in preStart blocks should be not chased
  private var chasedPush: Connection = NoEvent
  private var chasedPull: Connection = NoEvent
  // Counts stages whose shutdownCounter just transitioned to 0 (completed, awaiting finalization).
  // Incremented by completeConnection/setKeepGoing; decremented by the O(1) fast path in
  // afterStageHasRun. When > 0 after the fast path, the scan loop finalizes remaining stages.
  // A counter (not Boolean) is required: multiple stages may complete during one event dispatch
  // (e.g. cascading completion), and the fast path must not erase signals for other pending stages.
  // PERFORMANCE: the scan loop is O(initializedStages) — with 1M+ stages this causes O(n^2) if it
  // runs on every dispatch. The counter ensures it only runs when stages are genuinely pending.
  private var pendingFinalizations: Int = 0

  private def queueStatus: String = {
    val contents = (queueHead until queueTail).map(idx => {
      val conn = eventQueue(idx & mask)
      conn
    })
    s"(${eventQueue.length}, $queueHead, $queueTail)(${contents.mkString(", ")})"
  }
  private var _Name: String = _
  def Name: String =
    if (_Name eq null) {
      _Name = f"${System.identityHashCode(this)}%08X"
      _Name
    } else _Name

  /**
   * INTERNAL API
   */
  @InternalApi private[stream] def nonNull: GraphInterpreter = this

  /**
   * Dynamic handler changes are communicated from a GraphStageLogic by this method.
   */
  def setHandler(connection: Connection, handler: InHandler): Unit = {
    if (Debug) println(s"$Name SETHANDLER ${inOwnerName(connection)} (in) $handler")
    connection.inHandler = handler
  }

  /**
   * Dynamic handler changes are communicated from a GraphStageLogic by this method.
   */
  def setHandler(connection: Connection, handler: OutHandler): Unit = {
    if (Debug) println(s"$Name SETHANDLER ${outOwnerName(connection)} (out) $handler")
    connection.outHandler = handler
  }

  /**
   * Returns true if there are pending unprocessed events in the event queue.
   */
  def isSuspended: Boolean = queueHead != queueTail

  /**
   * Returns true if there are no more running operators and pending events.
   */
  def isCompleted: Boolean = runningStages == 0 && !isSuspended

  /**
   * Initializes the states of all the operator logics by calling preStart().
   * The passed-in materializer is intended to be a SubFusingActorMaterializer
   * that avoids creating new Actors when operators materialize sub-flows. If no
   * such materializer is available, passing in `null` will reuse the normal
   * materializer for the GraphInterpreter—fusing is only an optimization.
   */
  def init(subMat: Materializer): Unit = {
    _subFusingMaterializer = if (subMat eq null) materializer else subMat
    var i = 0
    while (i < logics.length) {
      val logic = logics(i)
      logic.interpreter = this
      try {
        logic.beforePreStart()
        logic.preStart()
      } catch {
        case NonFatal(e) =>
          log.error(e, "Error during preStart in [{}]: {}", logic.toString, e.getMessage)
          logic.failStage(e)
      }
      initializedStages = i + 1
      afterStageHasRun(logic)
      i += 1
    }
  }

  /**
   * Finalizes the state of all operators by calling postStop() (if necessary).
   */
  def finish(): Unit = {
    flushSuppressedErrors()
    var i = 0
    while (i < logics.length) {
      val logic = logics(i)
      if (logic ne null) {
        if (!isStageFinalized(logic)) {
          markStageFinalized(logic)
          finalizeStage(logic)
        }
        releaseStage(logic)
      }
      i += 1
    }
    activeStage = null
    pendingFinalizations = 0

    // Release connection references and any in-flight payloads retained by the stopped interpreter
    var j = 0
    while (j < connections.length) {
      val conn = connections(j)
      if (conn ne null) {
        conn.inHandler = null
        conn.outHandler = null
        conn.inOwner = null
        conn.outOwner = null
        conn.slot = Empty
      }
      j += 1
    }
  }

  private[fusing] def flushSuppressedErrors(): Unit =
    if (errorLogThrottle ne null) errorLogThrottle.flush()

  // Select one clock for this interpreter; changing it midway would mix time origins.
  private[fusing] def initErrorLogThrottle(clock: Clock): Unit = {
    if (errorLogThrottle ne null) throw new IllegalStateException("Stage error log throttle already initialized")
    errorLogThrottle = new StageErrorLogThrottle(throttlePeriodNanos, log, clock)
  }

  private def shouldLogError(): Boolean = {
    if (throttlePeriodNanos == 0L) true
    else {
      if (errorLogThrottle eq null) initErrorLogThrottle(ErrorLogClock)
      errorLogThrottle.shouldLog()
    }
  }

  // Debug name for a connections input part
  private def inOwnerName(connection: Connection): String =
    if (connection.inOwner ne null) connection.inOwner.toString else "<completed>"

  // Debug name for a connections output part
  private def outOwnerName(connection: Connection): String =
    if (connection.outOwner ne null) connection.outOwner.toString else "<completed>"

  private def stageIdFor(stageIds: Array[Int], connection: Connection): Int = {
    val connectionId = connection.id
    if (connectionId >= 0 && connectionId < stageIds.length) stageIds(connectionId) else -1
  }

  private def connectionInStageId(connection: Connection): Int = stageIdFor(connectionInStageIds, connection)

  private def connectionOutStageId(connection: Connection): Int = stageIdFor(connectionOutStageIds, connection)

  private def logicName(stageId: Int): String =
    if (stageId >= 0 && stageId < logics.length) {
      val logic = logics(stageId)
      if (logic ne null) logic.toString else "<completed>"
    } else "<completed>"

  // Debug name for a connections input part
  private def inLogicName(connection: Connection): String = logicName(connectionInStageId(connection))

  // Debug name for a connections output part
  private def outLogicName(connection: Connection): String = logicName(connectionOutStageId(connection))

  private def shutdownCounters: String =
    shutdownCounter.map(x => if (x >= KeepGoingFlag) s"${x & KeepGoingMask}(KeepGoing)" else x.toString).mkString(",")

  /**
   * INTERNAL API
   *
   * Reports a stage error: logs it according to the configured level, fails the active stage, and aborts any
   * in-flight event chasing by re-enqueuing chased events. Lifted out of [[execute]] to shrink the hot loop's
   * bytecode and give the JIT a tighter compile target for inlining `processPush`/`processPull` — the nested
   * `def` that previously lived inside the loop was already compiled as a synthetic method on this class (Scala
   * 2.13 does not allocate a fresh closure per iteration when the body only references class fields), so the
   * gain here is purely in method-body size, not in allocation reduction.
   */
  private def reportStageError(e: Throwable): Unit = {
    if (activeStage eq null) throw e
    else {
      val logAt: Logging.LogLevel = activeStage.attributes.get[LogLevels] match {
        case Some(levels) => levels.onFailure
        case None         => defaultErrorReportingLogLevel
      }
      logAt match {
        case Logging.ErrorLevel =>
          if (log.isErrorEnabled && shouldLogError())
            log.error(e, "Error in stage [{}]: {}", activeStage.toString, e.getMessage)
        case Logging.WarningLevel =>
          log.warning(e, "Error in stage [{}]: {}", activeStage.toString, e.getMessage)
        case Logging.InfoLevel =>
          log.info("Error in stage [{}]: {}", activeStage.toString, e.getMessage)
        case Logging.DebugLevel =>
          log.debug("Error in stage [{}]: {}", activeStage.toString, e.getMessage)
        case _ => // Off, nop
      }
      activeStage.failStage(e)

      // Abort chasing
      chaseCounter = 0
      if (chasedPush ne NoEvent) {
        enqueue(chasedPush)
        chasedPush = NoEvent
      }
      if (chasedPull ne NoEvent) {
        enqueue(chasedPull)
        chasedPull = NoEvent
      }
    }
  }

  /**
   * Executes pending events until the given limit is met. If there were remaining events, isSuspended will return
   * true.
   */
  def execute(eventLimit: Int): Int = {
    if (Debug)
      println(s"$Name ---------------- EXECUTE $queueStatus (running=$runningStages, shutdown=$shutdownCounters)")
    val currentInterpreterHolder = _currentInterpreter.get()
    val previousInterpreter = currentInterpreterHolder(0)
    currentInterpreterHolder(0) = this
    var eventsRemaining = eventLimit
    try {
      while (eventsRemaining > 0 && queueTail != queueHead) {
        val connection = dequeue()
        eventsRemaining -= 1
        chaseCounter = math.min(ChaseLimit, eventsRemaining)

        /*
         * This is the "normal" event processing code which dequeues directly from the internal event queue. Since
         * most execution paths tend to produce either a Push that will be propagated along a longer chain we take
         * extra steps below to make this more efficient.
         */
        try processEvent(connection)
        catch {
          case NonFatal(e) => reportStageError(e)
        }
        if (pendingFinalizations > 0) {
          afterStageHasRun(activeStage)
        }

        /*
         * "Event chasing" optimization follows from here. This optimization works under the assumption that a Push or
         * Pull is very likely immediately followed by another Push/Pull. The difference from the "normal" event
         * dispatch is that chased events are never touching the event queue, they use a "streamlined" execution path
         * instead. Looking at the scenario of a Push, the following events will happen.
         *  - "normal" dispatch executes an onPush event
         *  - stage eventually calls push()
         *  - code inside the push() method checks the validity of the call, and also if it can be safely ignored
         *    (because the target stage already completed we just have not been notified yet)
         *  - if the upper limit of ChaseLimit has not been reached, then the Connection is put into the chasedPush
         *    variable
         *  - the loop below immediately captures this push and dispatches it
         *
         * What is saved by this optimization is three steps:
         *  - no need to enqueue the Connection in the queue (array), it ends up in a simple variable, reducing
         *    pressure on array load-store
         *  - no need to dequeue the Connection from the queue, similar to above
         *  - no need to decode the event, we know it is a Push already
         *  - no need to check for validity of the event because we already checked at the push() call, and there
         *    can be no concurrent events interleaved unlike with the normal dispatch (think about a cancel() that is
         *    called in the target stage just before the onPush() arrives). This avoids unnecessary branching.
         */

        // Chasing PUSH events
        while (chasedPush != NoEvent) {
          val connection = chasedPush
          chasedPush = NoEvent
          try processPush(connection)
          catch {
            case NonFatal(e) => reportStageError(e)
          }
          if (pendingFinalizations > 0) {
            afterStageHasRun(activeStage)
          }
        }

        // Chasing PULL events
        while (chasedPull != NoEvent) {
          val connection = chasedPull
          chasedPull = NoEvent
          try processPull(connection)
          catch {
            case NonFatal(e) => reportStageError(e)
          }
          if (pendingFinalizations > 0) {
            afterStageHasRun(activeStage)
          }
        }

        if (chasedPush != NoEvent) {
          enqueue(chasedPush)
          chasedPush = NoEvent
        }

      }
      // Event *must* be enqueued while not in the execute loop (events enqueued from external, possibly async events)
      chaseCounter = 0
    } finally {
      currentInterpreterHolder(0) = previousInterpreter
    }
    if (Debug) println(s"$Name ---------------- $queueStatus (running=$runningStages, shutdown=$shutdownCounters)")
    // TODO: deadlock detection
    eventsRemaining
  }

  @InternalStableApi
  def runAsyncInput(logic: GraphStageLogic, evt: Any, promise: Promise[Done], handler: (Any) => Unit): Unit =
    if (!isStageCompleted(logic)) {
      if (GraphInterpreter.Debug) println(s"$Name ASYNC $evt ($handler) [$logic]")
      val currentInterpreterHolder = _currentInterpreter.get()
      val previousInterpreter = currentInterpreterHolder(0)
      currentInterpreterHolder(0) = this
      try {
        activeStage = logic
        try {
          handler(evt)
          if (promise ne GraphStageLogic.NoPromise) {
            promise.success(Done)
            logic.onFeedbackDispatched(promise)
          }
        } catch {
          case NonFatal(ex) =>
            if (promise ne GraphStageLogic.NoPromise) {
              promise.failure(ex)
              logic.onFeedbackDispatched(promise)
            }
            logic.failStage(ex)
        }
        afterStageHasRun(logic)
      } finally currentInterpreterHolder(0) = previousInterpreter
    }

  /** INTERNAL API */
  @InternalApi private[stream] def runAsyncInput(
      logic: GraphStageLogic,
      evt: Any,
      promise: Promise[Done],
      handler: EventLimitHandler,
      eventLimit: Int): Int = {
    var eventsRemaining = eventLimit
    if (!isStageCompleted(logic)) {
      if (GraphInterpreter.Debug) println(s"$Name ASYNC $evt ($handler) [$logic]")
      val currentInterpreterHolder = _currentInterpreter.get()
      val previousInterpreter = currentInterpreterHolder(0)
      currentInterpreterHolder(0) = this
      try {
        activeStage = logic
        try {
          eventsRemaining = handler(evt, eventLimit)
          if (promise ne GraphStageLogic.NoPromise) {
            promise.success(Done)
            logic.onFeedbackDispatched(promise)
          }
        } catch {
          case NonFatal(ex) =>
            if (promise ne GraphStageLogic.NoPromise) {
              promise.failure(ex)
              logic.onFeedbackDispatched(promise)
            }
            logic.failStage(ex)
        }
        afterStageHasRun(logic)
      } finally currentInterpreterHolder(0) = previousInterpreter
    }
    eventsRemaining
  }

  // Decodes and processes a single event for the given connection
  @InternalStableApi
  private def processEvent(connection: Connection): Unit = {

    // this must be the state after returning without delivering any signals, to avoid double-finalization of some unlucky stage
    // (this can happen if a stage completes voluntarily while connection close events are still queued)
    activeStage = null
    val code = connection.portState

    // Manual fast decoding, fast paths are PUSH and PULL
    //   PUSH
    if ((code & (Pushing | InClosed | OutClosed)) == Pushing) {
      processPush(connection)

      // PULL
    } else if ((code & (Pulling | OutClosed | InClosed)) == Pulling) {
      processPull(connection)

      // CANCEL
    } else if ((code & (OutClosed | InClosed)) == InClosed) {
      activeStage = connection.outOwner
      if (Debug)
        println(
          s"$Name CANCEL ${inOwnerName(connection)} -> ${outOwnerName(
              connection)} (${connection.outHandler}) [${outLogicName(connection)}]")
      connection.portState |= OutClosed
      completeConnection(connection.outOwner.stageId)
      val cause = connection.slot.asInstanceOf[Cancelled].cause
      connection.slot = Empty
      connection.outHandler.onDownstreamFinish(cause)
    } else if ((code & (OutClosed | InClosed)) == OutClosed) {
      // COMPLETIONS

      if ((code & Pushing) == 0) {
        // Normal completion (no push pending)
        if (Debug)
          println(
            s"$Name COMPLETE ${outOwnerName(connection)} -> ${inOwnerName(
                connection)} (${connection.inHandler}) [${inLogicName(connection)}]")
        connection.portState |= InClosed
        activeStage = connection.inOwner
        completeConnection(connection.inOwner.stageId)
        if ((connection.portState & InFailed) == 0) connection.inHandler.onUpstreamFinish()
        else connection.inHandler.onUpstreamFailure(connection.slot.asInstanceOf[Failed].ex)
      } else {
        // Push is pending, first process push, then re-enqueue closing event
        processPush(connection)
        enqueue(connection)
      }

    }
  }

  /**
   * <p>
   *   Opentelemetry Java Instrumentation relies on this method so avoid changing it. The agent makes the
   *   context of the in-flight element current here, which is how server context reaches user code running
   *   inside a stream stage. It is matched by name only, and the method is private, so a rename or an
   *   inlining silently disables context propagation.
   *   See https://github.com/apache/pekko/issues/3472
   * </p>
   */
  // see https://github.com/open-telemetry/opentelemetry-java-instrumentation/blob/6f9ca5672ce84edbbe36ce0e14386c31d68f479f/instrumentation/pekko/pekko-http-1.0/javaagent/src/main/java/io/opentelemetry/javaagent/instrumentation/pekkohttp/v1_0/server/GraphInterpreterInstrumentation.java
  @InternalStableApi
  @noinline // Not inlined so that the agent can match the method in the bytecode
  private def processPush(connection: Connection): Unit = {
    if (Debug)
      println(
        s"$Name PUSH ${outOwnerName(connection)} -> ${inOwnerName(
            connection)}, ${connection.slot} (${connection.inHandler}) [${inLogicName(connection)}]")
    activeStage = connection.inOwner
    connection.portState ^= PushEndFlip
    connection.inHandler.onPush()
  }

  @InternalStableApi
  private def processPull(connection: Connection): Unit = {
    if (Debug)
      println(
        s"$Name PULL ${inOwnerName(connection)} -> ${outOwnerName(
            connection)} (${connection.outHandler}) [${outLogicName(connection)}]")
    activeStage = connection.outOwner
    connection.portState ^= PullEndFlip
    connection.outHandler.onPull()
  }

  private def dequeue(): Connection = {
    val idx = queueHead & mask
    if (fuzzingMode) {
      val swapWith = (ThreadLocalRandom.current.nextInt(queueTail - queueHead) + queueHead) & mask
      val ev = eventQueue(swapWith)
      eventQueue(swapWith) = eventQueue(idx)
      eventQueue(idx) = ev
    }
    val elem = eventQueue(idx)
    eventQueue(idx) = NoEvent
    queueHead += 1
    elem
  }

  def enqueue(connection: Connection): Unit = {
    if (Debug)
      if (queueTail - queueHead > mask)
        new Exception(s"$Name internal queue full ($queueStatus) + $connection").printStackTrace()
    eventQueue(queueTail & mask) = connection
    queueTail += 1
  }

  def afterStageHasRun(logic: GraphStageLogic): Unit = {
    // O(1) fast path: finalize the stage that just ran if it completed.
    // Guard the decrement: zero-port stages are completed from construction (shutdownCounter == 0)
    // without a corresponding completeConnection increment — must not underflow the counter.
    if ((logic ne null) && isStageCompleted(logic) && !isStageFinalized(logic)) {
      markStageFinalized(logic)
      runningStages -= 1
      if (pendingFinalizations > 0) pendingFinalizations -= 1
      finalizeStage(logic)
      releaseStage(logic)
    }

    // O(n) scan: only entered when other stages also completed (cascading completion).
    // Uses while (not if) because finalizeStage → postStop → cancel can complete further stages
    // mid-scan, incrementing the counter again.
    while (pendingFinalizations > 0) {
      pendingFinalizations = 0
      var stageId = 0
      while (stageId < initializedStages) {
        val completedLogic = logics(stageId)
        if ((completedLogic ne null) && isStageCompleted(completedLogic) && !isStageFinalized(completedLogic)) {
          markStageFinalized(completedLogic)
          runningStages -= 1
          finalizeStage(completedLogic)
          releaseStage(completedLogic)
        }
        stageId += 1
      }
    }
  }

  private def hasAvailableElement(connection: Connection): Boolean = {
    val state = connection.portState
    val normalArrived = (state & (InReady | InFailed | InClosed)) == InReady

    if (normalArrived) connection.slot.asInstanceOf[AnyRef] ne Empty
    else if ((state & (InReady | InClosed | InFailed)) == (InReady | InClosed))
      connection.slot match {
        case Empty | _: Cancelled => false
        case _                    => true
      }
    else if ((state & (InReady | InFailed)) == (InReady | InFailed))
      connection.slot match {
        case Failed(_, elem) => elem.asInstanceOf[AnyRef] ne Empty
        case _               => false
      }
    else false
  }

  private def releaseStage(logic: GraphStageLogic): Unit = {
    var i = 0
    while (i < logic.portToConn.length) {
      val connection = logic.portToConn(i)
      if (connection ne null) {
        if (connection.inOwner eq logic) {
          connection.inOwner = null
          connection.inHandler = null
        }
        if (connection.outOwner eq logic) {
          connection.outOwner = null
          connection.outHandler = null
        }
        // Completion and failure may follow an onPush before the element is grabbed. Keep that element available
        // even after both stages have stopped, while still dropping payloads that can no longer be observed.
        if ((connection.inOwner eq null) && (connection.outOwner eq null) && !hasAvailableElement(connection))
          connection.slot = Empty
      }
      i += 1
    }
    if (activeStage eq logic) activeStage = null
    logics(logic.stageId) = null
  }

  // Returns true if the given stage is already completed
  def isStageCompleted(stage: GraphStageLogic): Boolean = (stage ne null) && shutdownCounter(stage.stageId) == 0

  // Returns true if the given stage is already finalized
  private def isStageFinalized(stage: GraphStageLogic): Boolean = finalizedMark(stage.stageId)

  // Mark the given stage as finalized
  private def markStageFinalized(stage: GraphStageLogic): Unit = finalizedMark(stage.stageId) = true

  // Register that a connection in which the given stage participated has been completed and therefore the stage
  // itself might stop, too.
  private def completeConnection(stageId: Int): Unit = {
    val activeConnections = shutdownCounter(stageId)
    if (activeConnections > 0) {
      val next = activeConnections - 1
      shutdownCounter(stageId) = next
      if (next == 0) pendingFinalizations += 1
    }
  }

  private[stream] def setKeepGoing(logic: GraphStageLogic, enabled: Boolean): Unit =
    if (enabled) shutdownCounter(logic.stageId) |= KeepGoingFlag
    else {
      val current = shutdownCounter(logic.stageId)
      // Only signal finalization if the KeepGoing flag was actually set. Without this guard,
      // internalCompleteStage's trailing setKeepGoing(false) would spuriously increment the
      // counter when shutdownCounter is already 0 (no KeepGoing was ever enabled).
      if ((current & KeepGoingFlag) != 0) {
        val next = current & KeepGoingMask
        shutdownCounter(logic.stageId) = next
        if (next == 0) pendingFinalizations += 1
      }
    }

  @InternalStableApi
  private[stream] def finalizeStage(logic: GraphStageLogic): Unit = {
    try logic.postStop()
    catch {
      case NonFatal(e) =>
        log.error(e, s"Error during postStop in [{}]: {}", logic.toString, e.getMessage)
    }

    // A non-fatal failure in the stage's postStop must not skip the internal cleanup.
    try logic.afterPostStop()
    catch {
      case NonFatal(e) =>
        log.error(e, "Error during cleanup after postStop in [{}]: {}", logic.toString, e.getMessage)
    }
  }

  private[stream] def chasePush(connection: Connection): Unit = {
    if (chaseCounter > 0 && chasedPush == NoEvent) {
      chaseCounter -= 1
      chasedPush = connection
    } else enqueue(connection)
  }

  private[stream] def chasePull(connection: Connection): Unit = {
    if (chaseCounter > 0 && chasedPull == NoEvent) {
      chaseCounter -= 1
      chasedPull = connection
    } else enqueue(connection)
  }

  private[stream] def complete(connection: Connection): Unit = {
    val currentState = connection.portState
    if (Debug) println(s"$Name   complete($connection) [$currentState]")
    connection.portState = currentState | OutClosed

    // Push-Close needs special treatment, cannot be chased, convert back to ordinary event
    if (chasedPush == connection) {
      chasedPush = NoEvent
      enqueue(connection)
    } else if ((currentState & (InClosed | Pushing | Pulling | OutClosed)) == 0) enqueue(connection)

    if ((currentState & OutClosed) == 0 && (connection.outOwner ne null))
      completeConnection(connection.outOwner.stageId)
  }

  @InternalStableApi
  private[stream] def fail(connection: Connection, ex: Throwable): Unit = {
    val currentState = connection.portState
    if (Debug) println(s"$Name   fail($connection, $ex) [$currentState]")
    connection.portState = currentState | OutClosed
    if ((currentState & (InClosed | OutClosed)) == 0) {
      connection.portState = currentState | (OutClosed | InFailed)
      connection.slot = Failed(ex, connection.slot)
      if ((currentState & (Pulling | Pushing)) == 0) enqueue(connection)
      else if (chasedPush eq connection) {
        // Abort chasing so Failure is not lost (chasing does NOT decode the event but assumes it to be a PUSH
        // but we just changed the event!)
        chasedPush = NoEvent
        enqueue(connection)
      }
    }
    if ((currentState & OutClosed) == 0 && (connection.outOwner ne null))
      completeConnection(connection.outOwner.stageId)
  }

  @InternalStableApi
  private[stream] def cancel(connection: Connection, cause: Throwable): Unit = {
    val currentState = connection.portState
    if (Debug) println(s"$Name   cancel($connection) [$currentState]")
    connection.portState = currentState | InClosed
    if ((currentState & (InClosed | OutClosed)) == 0) {
      connection.slot = Cancelled(cause)
      if ((currentState & (Pulling | Pushing)) == 0) enqueue(connection)
      else if (chasedPull eq connection) {
        // Abort chasing so Cancel is not lost (chasing does NOT decode the event but assumes it to be a PULL
        // but we just changed the event!)
        chasedPull = NoEvent
        enqueue(connection)
      }
    }
    if ((currentState & InClosed) == 0 && (connection.inOwner ne null)) completeConnection(connection.inOwner.stageId)
  }

  /**
   * Debug utility to dump the "waits-on" relationships in an AST format for rendering in some suitable format for
   * analysis of deadlocks.
   *
   * Only invoke this after the interpreter completely settled, otherwise the results might be off. This is a very
   * simplistic tool, make sure you are understanding what you are doing and then it will serve you well.
   */
  def toSnapshot: RunningInterpreter = {

    val logicSnapshots = logics.zipWithIndex.map {
      case (logic, idx) if logic ne null =>
        LogicSnapshotImpl(idx, logic.toString, logic.attributes)
      case (_, idx) =>
        LogicSnapshotImpl(idx, "<completed>", Attributes.none)
    }
    def safeLogicSnapshot(stageId: Int): LogicSnapshotImpl =
      if (stageId >= 0 && stageId < logicSnapshots.length) logicSnapshots(stageId)
      else LogicSnapshotImpl(stageId, "<completed>", Attributes.none)

    val connectionSnapshots = connections.filter(_ ne null).map { connection =>
      ConnectionSnapshotImpl(
        connection.id,
        safeLogicSnapshot(connectionInStageId(connection)),
        safeLogicSnapshot(connectionOutStageId(connection)),
        connection.portState match {
          case InReady | Pushing                      => ConnectionSnapshot.ShouldPull
          case OutReady | Pulling                     => ConnectionSnapshot.ShouldPush
          case x if (x & (InClosed | OutClosed)) != 0 =>
            // At least one side of the connection is closed: we show it as closed
            ConnectionSnapshot.Closed
          case _ =>
            // This should not be possible: connection alive and both push and pull enqueued but not received
            throw new IllegalStateException(s"Unexpected connection state for $connection: ${connection.portState}")

        })
    }

    val stoppedStages: List[LogicSnapshot] = shutdownCounter.zipWithIndex.collect {
      case (activeConnections, idx) if activeConnections < 1 => logicSnapshots(idx)
    }.toList

    RunningInterpreterImpl(
      logicSnapshots.toVector,
      connectionSnapshots.toVector,
      queueStatus,
      runningStages,
      stoppedStages)
  }
}
