/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.typed.state.javadsl

import org.apache.pekko
import pekko.annotation.ApiMayChange
import pekko.annotation.InternalApi

/**
 * API May Change: Implement this interface and use it in [[DurableStateBehavior#changeEventHandler]]
 * to store additional change event when the state is updated. The event can be used in Projections.
 *
 * The `updateHandler` and `deleteHandler` are invoked after the ordinary command handler. Be aware of that
 * if the state is mutable and modified by the command handler the previous state parameter of the `updateHandler`
 * will also include the modification, since it's the same instance. If that is a problem you need to use
 * immutable state and create a new state instance when modifying it in the command handler.
 *
 * @since 2.1.0
 */
@ApiMayChange
trait ChangeEventHandler[Command, State, ChangeEvent] {

  /**
   * Store additional change event when the state is updated. The event can be used in Projections.
   *
   * @param previousState Previous state before the update.
   * @param newState      New state after the update.
   * @return The change event to be stored.
   */
  def updateHandler(previousState: State, newState: State, command: Command): ChangeEvent

  /**
   * Store additional change event when the state is deleted. The event can be used in Projections.
   *
   * @param previousState Previous state before the delete.
   * @return The change event to be stored.
   */
  def deleteHandler(previousState: State, command: Command): ChangeEvent

}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] object ChangeEventHandler {
  val Undefined: ChangeEventHandler[Any, Any, Any] = new ChangeEventHandler[Any, Any, Any] {
    override def updateHandler(previousState: Any, newState: Any, command: Any): Any = null
    override def deleteHandler(previousState: Any, command: Any): Any = null
  }

  def undefined[Command, State, ChangeEvent]: ChangeEventHandler[Command, State, ChangeEvent] =
    Undefined.asInstanceOf[ChangeEventHandler[Command, State, ChangeEvent]]

}
