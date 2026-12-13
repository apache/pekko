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

package org.apache.pekko.stream

import java.util.concurrent.atomic.AtomicReference

import scala.collection.concurrent.TrieMap
import scala.concurrent.{ Future, Promise }
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.stream.stage._
import pekko.{ Done, NotUsed }

/**
 * Creates switches for controlling stream termination from outside the stream.
 *  - `single` and `singleBidi` create graphs that materialize to a new [[UniqueKillSwitch]] on each run.
 *    The switch controls one flow (`single`) or both directions of a bidirectional stage (`singleBidi`).
 *  - `shared` creates a [[SharedKillSwitch]] that can control multiple materialized flows.
 */
object KillSwitches {

  /**
   * Creates a new [[SharedKillSwitch]] with the given name that can be used to control the completion of multiple
   * streams from the outside simultaneously.
   *
   * @see SharedKillSwitch
   */
  def shared(name: String): SharedKillSwitch = new SharedKillSwitch(name)

  /**
   * Creates a new [[Graph]] of [[FlowShape]] that materializes to an external switch that allows external completion
   * of that unique materialization. Different materializations result in different, independent switches.
   *
   * For a Bidi version see [[KillSwitches#singleBidi]]
   */
  def single[T]: Graph[FlowShape[T, T], UniqueKillSwitch] =
    UniqueKillSwitchStage.asInstanceOf[Graph[FlowShape[T, T], UniqueKillSwitch]]

  /**
   * Creates a [[Graph]] of [[BidiShape]] that materializes to a [[UniqueKillSwitch]] controlling both directions.
   * Each materialization has its own independent switch.
   *
   * For a Flow version see [[KillSwitches#single]]
   */
  def singleBidi[T1, T2]: Graph[BidiShape[T1, T1, T2, T2], UniqueKillSwitch] =
    UniqueBidiKillSwitchStage.asInstanceOf[Graph[BidiShape[T1, T1, T2, T2], UniqueKillSwitch]]

  abstract class KillableGraphStageLogic(val terminationSignal: Future[Done], _shape: Shape)
      extends GraphStageLogic(_shape) {
    override def preStart(): Unit = {
      terminationSignal.value match {
        case Some(status) => onSwitch(status)
        case _            =>
          // callback.invoke is a simple actor send, so it is fine to run on the invoking thread
          terminationSignal.onComplete(getAsyncCallback[Try[Done]](onSwitch).invoke)(
            scala.concurrent.ExecutionContext.parasitic)
      }
    }

    private def onSwitch(mode: Try[Done]): Unit = mode match {
      case Success(_)  => completeStage()
      case Failure(ex) => failStage(ex)
    }
  }

  private[stream] object UniqueKillSwitchStage
      extends GraphStageWithMaterializedValue[FlowShape[Any, Any], UniqueKillSwitch] {
    override val initialAttributes = Attributes.name("breaker")
    override val shape = FlowShape(Inlet[Any]("KillSwitch.in"), Outlet[Any]("KillSwitch.out"))
    override def toString: String = "UniqueKillSwitchFlow"

    override def createLogicAndMaterializedValue(attr: Attributes) = {
      val promise = Promise[Done]()
      val switch = new UniqueKillSwitch(promise)

      val logic = new KillableGraphStageLogic(promise.future, shape) with InHandler with OutHandler {
        override def onPush(): Unit = push(shape.out, grab(shape.in))
        override def onPull(): Unit = pull(shape.in)
        setHandler(shape.in, this)
        setHandler(shape.out, this)
      }

      (logic, switch)
    }
  }

  private[stream] object UniqueBidiKillSwitchStage
      extends GraphStageWithMaterializedValue[BidiShape[Any, Any, Any, Any], UniqueKillSwitch] {

    override val initialAttributes = Attributes.name("breaker")
    override val shape = BidiShape(
      Inlet[Any]("KillSwitchBidi.in1"),
      Outlet[Any]("KillSwitchBidi.out1"),
      Inlet[Any]("KillSwitchBidi.in2"),
      Outlet[Any]("KillSwitchBidi.out2"))
    override def toString: String = "UniqueKillSwitchBidi"

    override def createLogicAndMaterializedValue(attr: Attributes) = {
      val promise = Promise[Done]()
      val switch = new UniqueKillSwitch(promise)

      val logic = new KillableGraphStageLogic(promise.future, shape) {

        setHandlers(shape.in1, shape.out1,
          new InHandler with OutHandler {
            override def onPush(): Unit = push(shape.out1, grab(shape.in1))
            override def onUpstreamFinish(): Unit = complete(shape.out1)
            override def onUpstreamFailure(ex: Throwable): Unit = fail(shape.out1, ex)
            override def onPull(): Unit = pull(shape.in1)
            override def onDownstreamFinish(cause: Throwable): Unit = cancel(shape.in1, cause)
          })

        setHandlers(shape.in2, shape.out2,
          new InHandler with OutHandler {
            override def onPush(): Unit = push(shape.out2, grab(shape.in2))
            override def onUpstreamFinish(): Unit = complete(shape.out2)
            override def onUpstreamFailure(ex: Throwable): Unit = fail(shape.out2, ex)
            override def onPull(): Unit = pull(shape.in2)
            override def onDownstreamFinish(cause: Throwable): Unit = cancel(shape.in2, cause)
          })
      }

      (logic, switch)
    }
  }

}

/**
 * Controls stream termination from outside the stream. A [[UniqueKillSwitch]] controls one materialized
 * stage of [[FlowShape]] or [[BidiShape]]. A [[SharedKillSwitch]] can control multiple materialized flows.
 *
 * Only the first termination request takes effect.
 */
//#kill-switch
trait KillSwitch {

  /**
   * Requests normal completion. Each linked stage cancels its open inputs and completes its open outputs.
   */
  def shutdown(): Unit

  /**
   * Requests failure. Each linked stage cancels its open inputs and fails its open outputs with `ex`.
   */
  def abort(ex: Throwable): Unit
}
//#kill-switch

private[stream] final class TerminationSignal {
  final class Listener private[TerminationSignal] {
    private[TerminationSignal] val promise = Promise[Done]()
    def future: Future[Done] = promise.future
    def unregister(): Unit = removeListener(this)
  }

  private val _listeners = TrieMap.empty[Listener, NotUsed]
  private val _completedWith: AtomicReference[Option[Try[Done]]] = new AtomicReference(None)

  def tryComplete(result: Try[Done]): Unit = {
    if (_completedWith.compareAndSet(None, Some(result))) {
      for ((listener, _) <- _listeners) listener.promise.tryComplete(result)
    }
  }

  def createListener(): Listener = {
    val listener = new Listener
    if (_completedWith.get.isEmpty) {
      _listeners += (listener -> NotUsed)
    }
    _completedWith.get match {
      case Some(result) => listener.promise.tryComplete(result)
      case None         => // Ignore.
    }
    listener
  }

  private def removeListener(listener: Listener): Unit = {
    _listeners -= listener
  }
}

/**
 * Controls only the stage that materialized this switch. Each materialization of `KillSwitches.single`
 * or `KillSwitches.singleBidi` creates an independent switch, unlike a [[SharedKillSwitch]].
 *
 * With `single`, the switch controls one flow. With `singleBidi`, a call to `shutdown()` or `abort(ex)`
 * applies to both directions. Neither command can target one direction alone.
 *
 * In contrast, the bidirectional stage forwards ordinary upstream completion or failure only to the
 * matching outlet. Downstream cancellation cancels only the matching inlet. The surrounding graph can
 * still couple the two directions.
 *
 * Only the first termination request takes effect. Requests after the stage has stopped have no effect.
 */
final class UniqueKillSwitch private[stream] (private val promise: Promise[Done]) extends KillSwitch {

  /**
   * Requests cancellation of all open inputs and normal completion of all open outputs of this stage.
   */
  def shutdown(): Unit = promise.trySuccess(Done)

  /**
   * Requests cancellation of all open inputs and failure of all open outputs of this stage with `ex`.
   */
  def abort(ex: Throwable): Unit = promise.tryFailure(ex)

  override def toString: String = s"SingleKillSwitch($hashCode)"
}

/**
 * A [[SharedKillSwitch]] is a provider for [[Graph]]s of [[FlowShape]] that can be completed or failed from the outside.
 * A [[Graph]] returned by the switch can be materialized any number of times: every newly materialized [[Graph]]
 * belongs to the switch from which it was acquired. Multiple [[SharedKillSwitch]] instances are isolated from each other,
 * shutting down or aborting one instance does not affect the [[Graph]]s provided by another instance.
 *
 * The switch retains the first termination signal it accepts from [[SharedKillSwitch#shutdown]] or
 * [[SharedKillSwitch#abort]]. Running and later materialized flows cancel their upstreams and either complete their
 * downstreams normally (shutdown) or fail them with the supplied exception (abort). Already terminated flows are unaffected.
 * Subsequent termination requests have no effect. Use a new [[SharedKillSwitch]] for a new lifecycle.
 *
 * The [[Graph]]s provided by the [[SharedKillSwitch]] do not modify the passed through elements in any way or affect
 * backpressure in the stream. All provided [[Graph]]s provide the parent [[SharedKillSwitch]] as materialized value.
 *
 * This class is thread-safe, the instance can be passed safely among threads and its methods may be invoked concurrently.
 */
final class SharedKillSwitch private[stream] (val name: String) extends KillSwitch {
  private val terminationSignal = new TerminationSignal
  private val _flow: Graph[FlowShape[Any, Any], SharedKillSwitch] = new SharedKillSwitchFlow

  /**
   * If this call sets the switch's termination signal, running and later materialized flows cancel their
   * upstreams and complete their downstreams normally. Otherwise this call has no effect.
   */
  def shutdown(): Unit = terminationSignal.tryComplete(Success(Done))

  /**
   * If this call sets the switch's termination signal, running and later materialized flows cancel their
   * upstreams and fail their downstreams with `reason`. Otherwise this call has no effect.
   *
   * @param reason The exception to be used for failing the linked [[Graph]]s
   */
  def abort(reason: Throwable): Unit = terminationSignal.tryComplete(Failure(reason))

  /**
   * Returns a typed flow linked to this switch. If materialized after the switch has accepted a termination signal,
   * it cancels upstream and completes or fails downstream according to that signal.
   * You can use the materialized switch instead of passing it around separately.
   *
   * @tparam T Type of the elements the flow will forward
   * @return   A reusable [[Graph]] that is linked with the switch. The materialized value provided is this switch itself.
   */
  def flow[T]: Graph[FlowShape[T, T], SharedKillSwitch] = _flow.asInstanceOf[Graph[FlowShape[T, T], SharedKillSwitch]]

  override def toString: String = s"KillSwitch($name)"

  private class SharedKillSwitchFlow extends GraphStageWithMaterializedValue[FlowShape[Any, Any], SharedKillSwitch] {
    override val shape: FlowShape[Any, Any] = FlowShape(Inlet[Any]("KillSwitch.in"), Outlet[Any]("KillSwitch.out"))

    override def toString: String = s"SharedKillSwitchFlow(switch: $name)"

    override def createLogicAndMaterializedValue(
        inheritedAttributes: Attributes): (GraphStageLogic, SharedKillSwitch) = {
      val shutdownListener = terminationSignal.createListener()
      val logic = new KillSwitches.KillableGraphStageLogic(shutdownListener.future, shape)
        with InHandler
        with OutHandler {
        setHandler(shape.in, this)
        setHandler(shape.out, this)

        override def onPush(): Unit = push(shape.out, grab(shape.in))
        override def onPull(): Unit = pull(shape.in)

        override def postStop(): Unit = {
          shutdownListener.unregister()
          super.postStop()
        }
      }

      (logic, SharedKillSwitch.this)
    }

  }
}
