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

package org.apache.pekko.persistence.state.javadsl

import java.util.concurrent.CompletionStage

import org.apache.pekko
import pekko.Done
import pekko.annotation.ApiMayChange

/**
 * API May Change: API for updating durable state objects and storing additional change event.
 *
 * For Scala API see [[pekko.persistence.state.scaladsl.DurableStateUpdateWithChangeEventStore]].
 *
 * @since 2.1.0
 */
@ApiMayChange
trait DurableStateUpdateWithChangeEventStore[A] extends DurableStateUpdateStore[A] {

  /**
   * The `changeEvent` is written to the event journal.
   * Same `persistenceId` is used in the journal and the `revision` is used as `sequenceNr`.
   *
   * @param revision sequence number for optimistic locking. starts at 1.
   */
  def upsertObject(
      persistenceId: String,
      revision: Long,
      value: A,
      tag: String,
      changeEvent: Any): CompletionStage[Done]

  def deleteObject(persistenceId: String, revision: Long, changeEvent: Any): CompletionStage[Done]
}
