/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.snapshot

import scala.concurrent.duration._
import scala.concurrent.{ ExecutionContext, Future }

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.actor.{ ActorPath, ActorRef }
import pekko.annotation.{ DoNotInherit, InternalApi }
import pekko.pattern.ask
import pekko.stream.SystemMaterializer
import pekko.stream.impl.fusing.ActorGraphInterpreter
import pekko.stream.impl.{ PhasedFusingActorMaterializer, StreamSupervisor, SubFusingActorMaterializerImpl }
import pekko.stream.{ Attributes, Materializer }
import pekko.util.Timeout

/**
 * Debug utility to dump the running streams of a materializers in a structure describing the graph layout
 * and "waits-on" relationships.
 *
 * Some of the data extracted may be off unless the stream has settled, for example in when deadlocked, but the
 * structure should be valid regardless. Extracting the information often will have an impact on the performance
 * of the running streams.
 */
object MaterializerState {

  /**
   * Dump stream snapshots of all streams of the default system materializer.
   *
   * With a typed actor system in Scala, pass its classic system:
   * {{{
   * import org.apache.pekko.stream.snapshot.MaterializerState
   *
   * val snapshots = MaterializerState.streamSnapshots(system.classicSystem)
   * }}}
   *
   * In Java, use the standard Scala converters to obtain a `CompletionStage` of a Java `List`:
   * {{{
   * import java.util.List;
   * import java.util.concurrent.CompletionStage;
   * import org.apache.pekko.stream.snapshot.MaterializerState;
   * import org.apache.pekko.stream.snapshot.StreamSnapshot;
   * import scala.jdk.javaapi.CollectionConverters;
   * import scala.jdk.javaapi.FutureConverters;
   *
   * CompletionStage<List<StreamSnapshot>> snapshots =
   *     FutureConverters.asJava(MaterializerState.streamSnapshots(system.classicSystem()))
   *         .thenApply(CollectionConverters::asJava);
   * }}}
   */
  def streamSnapshots(system: ActorSystem): Future[Seq[StreamSnapshot]] = {
    SystemMaterializer(system).materializer match {
      case impl: PhasedFusingActorMaterializer =>
        requestFromSupervisor(impl.supervisor)(impl.system.dispatchers.internalDispatcher)
      case other => throw new IllegalArgumentException(s"Unsupported Materializer type ${other.getClass}")
    }
  }

  /**
   * Dump stream snapshots of all streams of the given materializer.
   *
   * For a sub-fusing materializer, this includes all streams of its backing materializer,
   * not just substreams of the current graph stage.
   */
  def streamSnapshots(mat: Materializer): Future[Seq[StreamSnapshot]] = {
    mat match {
      case impl: PhasedFusingActorMaterializer =>
        requestFromSupervisor(impl.supervisor)(impl.system.dispatchers.internalDispatcher)
      case impl: SubFusingActorMaterializerImpl =>
        streamSnapshots(impl.delegate)
      case other => throw new IllegalArgumentException(s"Unsupported Materializer type ${other.getClass}")
    }
  }

  /** INTERNAL API */
  @InternalApi
  private[pekko] def requestFromSupervisor(supervisor: ActorRef)(
      implicit ec: ExecutionContext): Future[Seq[StreamSnapshot]] = {
    // Arbitrary timeout: operation should always be quick, when it times out it will be because the materializer stopped
    implicit val timeout: Timeout = 10.seconds
    supervisor
      .askWithStatus(StreamSupervisor.GetChildrenSnapshots(timeout.duration))
      .mapTo[StreamSupervisor.ChildrenSnapshots]
      .map(_.seq)
  }

  /** INTERNAL API */
  @InternalApi
  private[pekko] def requestFromChild(child: ActorRef): Future[StreamSnapshot] = {
    // FIXME arbitrary timeout
    implicit val timeout: Timeout = 10.seconds
    (child ? ActorGraphInterpreter.Snapshot).mapTo[StreamSnapshot]
  }

}

/**
 * A snapshot of one running stream
 *
 * Not for user extension
 */
@DoNotInherit
sealed trait StreamSnapshot {

  /**
   * Running interpreters
   */
  def activeInterpreters: Seq[RunningInterpreter]

  /**
   * Interpreters that has been created but not yet initialized - the stream is not yet running
   */
  def newShells: Seq[UninitializedInterpreter]
}

/**
 * A snapshot of one interpreter - contains a set of logics running in the same underlying actor. Note that
 * multiple interpreters may be running in the same actor (because of submaterialization)
 *
 * Not for user extension
 */
@DoNotInherit
sealed trait InterpreterSnapshot {
  def logics: Seq[LogicSnapshot]
}

/**
 * A stream interpreter that was not yet initialized when the snapshot was taken
 *
 * Not for user extension
 */
@DoNotInherit
sealed trait UninitializedInterpreter extends InterpreterSnapshot

/**
 * A stream interpreter that is running/has been started
 */
@DoNotInherit
sealed trait RunningInterpreter extends InterpreterSnapshot {

  /**
   * Each of the materialized graph stage logics running inside the interpreter
   */
  def logics: Seq[LogicSnapshot]

  /**
   * Each connection between logics in the interpreter
   */
  def connections: Seq[ConnectionSnapshot]

  /**
   * Total number of non-stopped logics in the interpreter
   */
  def runningLogicsCount: Int

  /**
   * All logics that has completed and is no longer executing
   */
  def stoppedLogics: Seq[LogicSnapshot]
}

/**
 * Not for user extension
 */
@DoNotInherit
sealed trait LogicSnapshot {
  def label: String
  def attributes: Attributes
}

object ConnectionSnapshot {

  /** Not for user extension */
  @DoNotInherit sealed trait ConnectionState
  case object ShouldPull extends ConnectionState
  case object ShouldPush extends ConnectionState

  /** At least one port has closed, even if the other port has not yet received the terminal signal. */
  case object Closed extends ConnectionState
}

/**
 * Not for user extension
 */
@DoNotInherit
sealed trait ConnectionSnapshot {
  def in: LogicSnapshot
  def out: LogicSnapshot
  def state: ConnectionSnapshot.ConnectionState
}

/**
 * INTERNAL API
 */
@InternalApi
final private[pekko] case class StreamSnapshotImpl(
    self: ActorPath,
    activeInterpreters: Seq[RunningInterpreter],
    newShells: Seq[UninitializedInterpreter])
    extends StreamSnapshot {
  override def toString: String = s"StreamSnapshot($self, $activeInterpreters, $newShells)"
}

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] final case class UninitializedInterpreterImpl(logics: Seq[LogicSnapshot])
    extends UninitializedInterpreter

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] final case class RunningInterpreterImpl(
    logics: Seq[LogicSnapshot],
    connections: Seq[ConnectionSnapshot],
    queueStatus: String,
    runningLogicsCount: Int,
    stoppedLogics: Seq[LogicSnapshot])
    extends RunningInterpreter
    with HideImpl

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] final case class LogicSnapshotImpl(index: Int, label: String, attributes: Attributes)
    extends LogicSnapshot
    with HideImpl {

  override def toString: String = s"Logic($label)"
}

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] final case class ConnectionSnapshotImpl(
    id: Int,
    in: LogicSnapshot,
    out: LogicSnapshot,
    state: ConnectionSnapshot.ConnectionState)
    extends ConnectionSnapshot
    with HideImpl

/**
 * INTERNAL API
 */
@InternalApi
trait HideImpl {
  override def toString: String = super.toString.replaceFirst("Impl", "")
}
