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

package org.apache.pekko.persistence.typed.state.scaladsl

import java.util.Objects

import org.apache.pekko
import pekko.annotation.ApiMayChange

/**
 * API May Change
 *
 * @since 2.1.0
 */
@ApiMayChange
object ChangeEventHandler {

  /**
   * Define these handlers in the [[DurableStateBehavior#withChangeEventHandler]] to store additional change event when
   * the state is updated. The event can be used in Projections.
   *
   * The `updateHandler` and `deleteHandler` are invoked after the ordinary command handler. Be aware of that
   * if the state is mutable and modified by the command handler the previous state parameter of the `updateHandler`
   * will also include the modification, since it's the same instance. If that is a problem you need to use
   * immutable state and create a new state instance when modifying it in the command handler.
   *
   * @param updateHandler Function that given the previous and new state creates the change event to be stored
   *                      when the DurableState is updated.
   * @param deleteHandler Function that given the previous state creates the change event to be stored
   *                      when the DurableState is deleted.
   */
  def apply[Command, State, ChangeEvent](
      updateHandler: (State, State, Command) => ChangeEvent,
      deleteHandler: (State, Command) => ChangeEvent): ChangeEventHandler[Command, State, ChangeEvent] =
    new ChangeEventHandler(
      Objects.requireNonNull(updateHandler, "updateHandler must not be null"),
      Objects.requireNonNull(deleteHandler, "deleteHandler must not be null"))
}

/**
 * API May Change: Define these handlers in the [[DurableStateBehavior#withChangeEventHandler]] to store
 * additional change event when the state is updated. The event can be used in Projections.
 *
 * @since 2.1.0
 */
@ApiMayChange
final class ChangeEventHandler[Command, State, ChangeEvent] private (
    val updateHandler: (State, State, Command) => ChangeEvent,
    val deleteHandler: (State, Command) => ChangeEvent)
