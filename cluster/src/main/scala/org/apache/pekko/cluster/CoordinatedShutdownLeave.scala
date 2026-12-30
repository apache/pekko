/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2016-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.cluster

import org.apache.pekko
import pekko.Done
import pekko.actor.Actor
import pekko.actor.ActorRef
import pekko.actor.Props
import pekko.cluster.ClusterEvent._
import pekko.cluster.MemberStatus._

/**
 * INTERNAL API
 */
private[pekko] object CoordinatedShutdownLeave {
  def props(): Props = Props[CoordinatedShutdownLeave]()

  case object LeaveReq
}

/**
 * INTERNAL API
 */
private[pekko] class CoordinatedShutdownLeave extends Actor {
  import CoordinatedShutdownLeave.LeaveReq

  val cluster = Cluster(context.system)
  private var pendingReplyTo: Option[ActorRef] = None

  override def postStop(): Unit = {
    cluster.unsubscribe(self)
    // When this node is downed, the cluster daemons, and this actor with them, can be stopped before
    // MemberDowned or MemberRemoved reaches this actor. Don't leave the requester waiting for its timeout.
    if (cluster.isTerminated)
      pendingReplyTo.foreach(_ ! Done)
  }

  def receive = {
    case LeaveReq =>
      // MemberDowned and MemberRemoved are needed in case it was downed or removed instead
      cluster.leave(cluster.selfAddress)
      cluster.subscribe(
        self,
        classOf[MemberLeft],
        classOf[MemberDowned],
        classOf[MemberRemoved],
        classOf[ClusterShuttingDown.type])
      val replyTo = sender()
      pendingReplyTo = Some(replyTo)
      context.become(waitingLeaveCompleted(replyTo))
  }

  def waitingLeaveCompleted(replyTo: ActorRef): Receive = {
    case s: CurrentClusterState =>
      s.members.find(_.uniqueAddress == cluster.selfUniqueAddress) match {
        case None =>
          // Wait if a remote Join is already in flight so Welcome can transition this node to Leaving
          // instead of stopping early and stranding this incarnation as Joining on the seed node.
          if (!cluster.hasInFlightJoin)
            done(replyTo)
        case Some(m) =>
          if (m.status == Leaving || m.status == Exiting || m.status == Down)
            done(replyTo)
          else
            // The Leave was sent before the subscription, so the member would be Leaving by now if the
            // ClusterCoreDaemon had handled it. It was dropped because the node had not joined yet, and
            // the Welcome arrived before this snapshot was taken. Try again.
            cluster.leave(cluster.selfAddress)
      }
    case MemberLeft(m) =>
      if (m.uniqueAddress == cluster.selfUniqueAddress)
        done(replyTo)
    case MemberDowned(m) =>
      // in case it was downed instead
      if (m.uniqueAddress == cluster.selfUniqueAddress)
        done(replyTo)
    case MemberRemoved(m, _) =>
      // final safety fallback
      if (m.uniqueAddress == cluster.selfUniqueAddress)
        done(replyTo)
    case ClusterShuttingDown =>
      done(replyTo)
  }

  private def done(replyTo: ActorRef): Unit = {
    pendingReplyTo = None
    replyTo ! Done
    context.stop(self)
  }

}
