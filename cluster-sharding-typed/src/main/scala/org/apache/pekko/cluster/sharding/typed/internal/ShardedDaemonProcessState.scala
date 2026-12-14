/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.cluster.sharding.typed.internal

import java.time.Instant

import scala.util.{ Success, Try }

import org.apache.pekko
import pekko.actor.typed.ActorRef
import pekko.actor.typed.Behavior
import pekko.actor.typed.scaladsl.Behaviors
import pekko.actor.typed.scaladsl.LoggerOps
import pekko.annotation.InternalApi
import pekko.cluster.ddata.Key
import pekko.cluster.ddata.ReplicatedData
import pekko.cluster.ddata.typed.scaladsl.DistributedData
import pekko.cluster.ddata.typed.scaladsl.Replicator
import pekko.cluster.sharding.typed.ShardedDaemonProcessContext
import pekko.util.Timeout

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] final case class ShardedDaemonProcessState(
    revision: Long,
    numberOfProcesses: Int,
    completed: Boolean,
    started: Instant)
    extends ReplicatedData
    with ClusterShardingTypedSerializable {
  type T = ShardedDaemonProcessState

  override def merge(that: ShardedDaemonProcessState): ShardedDaemonProcessState =
    if (this.revision == that.revision) {
      if (this.completed) this
      else that
    } else if (this.revision > that.revision)
      this
    else that

  def startScalingTo(newNumberOfProcesses: Int): ShardedDaemonProcessState =
    copy(revision = revision + 1L, completed = false, numberOfProcesses = newNumberOfProcesses, started = Instant.now())
  def completeScaling(): ShardedDaemonProcessState = copy(completed = true)

}

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] final case class ShardedDaemonProcessStateKey(_id: String)
    extends Key[ShardedDaemonProcessState](_id)
    with ClusterShardingTypedSerializable {
  override def withId(newId: Key.KeyId): ShardedDaemonProcessStateKey =
    ShardedDaemonProcessStateKey(newId)
}

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] object ShardedDaemonProcessState {

  val startRevision = 0L

  def initialState(initialNumberOfProcesses: Int) =
    ShardedDaemonProcessState(
      revision = ShardedDaemonProcessState.startRevision,
      numberOfProcesses = initialNumberOfProcesses,
      completed = true,
      // not quite correct but also not important, only informational
      started = Instant.now())

  private final case class RevisionRead(result: Try[Replicator.GetResponse[ShardedDaemonProcessState]])

  def verifyRevisionBeforeStarting[T](
      behaviorFactory: ShardedDaemonProcessContext => Behavior[T],
      readConsistency: Replicator.ReadConsistency,
      replicator: ActorRef[Replicator.Command],
      stopMessage: Option[T]): ShardedDaemonProcessContext => Behavior[T] = {
    sdpContext =>
      Behaviors.setup[Any] { context =>
        val revision = sdpContext.revision

        if (revision == -1) {
          context.log.debug2(
            "{}: Ping from old non-rescaling node during rolling upgrade, not starting worker [{}]",
            sdpContext.name,
            sdpContext.processNumber)
          Behaviors.stopped
        } else {
          val key = ShardedDaemonProcessStateKey(sdpContext.name)
          context.log.debug2(
            "{}: Deferred start of worker to verify its revision [{}] is the latest",
            sdpContext.name,
            revision)

          // Bound the interaction separately from the read, as in ReplicatorMessageAdapter.
          implicit val timeout: Timeout = Timeout(DistributedData(context.system).unexpectedAskTimeout)
          context.ask[Replicator.Get[ShardedDaemonProcessState], Replicator.GetResponse[ShardedDaemonProcessState]](
            replicator,
            Replicator.Get(key, readConsistency))(RevisionRead.apply)
          Behaviors.receiveMessagePartial[Any] {
            case RevisionRead(Success(reply @ Replicator.GetSuccess(`key`))) =>
              val state = reply.get(key)
              if (state.completed && state.revision == revision &&
                state.numberOfProcesses == sdpContext.totalProcesses) {
                context.log.infoN(
                  "{}: Starting Sharded Daemon Process [{}] out of a total [{}] (revision [{}])",
                  sdpContext.name,
                  sdpContext.processNumber,
                  sdpContext.totalProcesses,
                  revision)
                behaviorFactory(sdpContext).unsafeCast
              } else {
                context.log.warnN(
                  "{}: Worker start for revision [{}] and size [{}] not confirmed by scale state [{}]",
                  sdpContext.name,
                  revision,
                  sdpContext.totalProcesses,
                  state)
                Behaviors.stopped
              }
            case RevisionRead(Success(Replicator.NotFound(`key`))) =>
              if (revision == startRevision) {
                // No state yet but initial revision, safe
                context.log.infoN(
                  "{}: Starting Sharded Daemon Process [{}] out of a total [{}] (revision [{}] and no state found)",
                  sdpContext.name,
                  sdpContext.processNumber,
                  sdpContext.totalProcesses,
                  revision)
                behaviorFactory(sdpContext).unsafeCast
              } else {
                context.log.error2(
                  "{}: Tried to start revision [{}] of worker but no ddata state found",
                  sdpContext.name,
                  sdpContext.revision)
                Behaviors.stopped
              }
            case RevisionRead(outcome) =>
              // An inconclusive read is not an empty key. Let a later keep-alive retry.
              context.log.warnN(
                "{}: Could not confirm scale state for worker [{}] ({})",
                sdpContext.name,
                sdpContext.processNumber,
                outcome)
              Behaviors.stopped
            case message if stopMessage.contains(message) =>
              // Sharding may request a graceful stop before the user behavior exists.
              Behaviors.stopped
          }
        }
      }.narrow[T]
  }

}
