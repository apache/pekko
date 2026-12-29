/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2019-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.typed.javadsl

import org.apache.pekko
import pekko.annotation.DoNotInherit
import pekko.persistence.typed.internal.DisabledRetentionCriteria
import pekko.persistence.typed.internal.SnapshotCountRetentionCriteriaImpl

/**
 * Criteria for retention/deletion of snapshots and events.
 */
abstract class RetentionCriteria {
  def asScala: pekko.persistence.typed.scaladsl.RetentionCriteria
}

/**
 * Criteria for retention/deletion of snapshots and events.
 */
object RetentionCriteria {

  /**
   * Snapshots are not saved and deleted automatically, events are not deleted.
   */
  val disabled: RetentionCriteria = DisabledRetentionCriteria

  /**
   * Save snapshots automatically every `numberOfEvents`. For a store that keeps multiple snapshots,
   * the cutoff is the saved snapshot's sequence number minus `keepNSnapshots * numberOfEvents`.
   * By default, Pekko keeps all events. If the cutoff is positive, Pekko requests deletion of
   * snapshots up to and including the cutoff.
   *
   * See [[SnapshotCountRetentionCriteria.withDeleteEventsOnSnapshot]] for how deleting events changes
   * the snapshot deletion boundary. Stores configured with `only-one-snapshot = true` ignore `keepNSnapshots`.
   *
   * If multiple events are persisted with a single Effect, the snapshot will happen after
   * all of the events are persisted rather than precisely every `numberOfEvents`.
   */
  def snapshotEvery(numberOfEvents: Int, keepNSnapshots: Int): SnapshotCountRetentionCriteria =
    SnapshotCountRetentionCriteriaImpl(numberOfEvents, keepNSnapshots, deleteEventsOnSnapshot = false)

  /**
   * Save snapshots automatically every `numberOfEvents`.
   *
   * Use [[SnapshotCountRetentionCriteria.withDeleteEventsOnSnapshot]] to
   * delete old events. Events are not deleted by default.
   *
   * If multiple events are persisted with a single Effect, the snapshot will happen after
   * all of the events are persisted rather than precisely every `numberOfEvents`.
   */
  def snapshotEvery(numberOfEvents: Int): SnapshotCountRetentionCriteria =
    snapshotEvery(numberOfEvents, keepNSnapshots = 1)

}

@DoNotInherit abstract class SnapshotCountRetentionCriteria extends RetentionCriteria {

  /**
   * For a store that keeps multiple snapshots, the cutoff is the saved snapshot's sequence number
   * minus `keepNSnapshots * numberOfEvents`. After a successful retention snapshot, if the cutoff
   * is positive, Pekko requests deletion of events up to and including it. After the journal confirms
   * deletion, Pekko requests snapshot deletion through `cutoff - 1` only if that limit is positive.
   * A snapshot at the cutoff, if present, can still be used for recovery.
   *
   * With `only-one-snapshot = true`, Pekko requests event deletion through the saved snapshot's
   * sequence number and does not request snapshot deletion.
   */
  def withDeleteEventsOnSnapshot: SnapshotCountRetentionCriteria

}
