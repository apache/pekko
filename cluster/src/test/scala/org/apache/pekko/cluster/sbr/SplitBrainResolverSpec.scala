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

package org.apache.pekko.cluster.sbr

import scala.concurrent.Future
import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.ActorRef
import pekko.actor.Address
import pekko.actor.ExtendedActorSystem
import pekko.actor.Props
import pekko.cluster.ClusterEvent.LeaderChanged
import pekko.cluster.ClusterEvent.MemberDowned
import pekko.cluster.ClusterEvent.MemberExited
import pekko.cluster.ClusterEvent.MemberJoined
import pekko.cluster.ClusterEvent.MemberRemoved
import pekko.cluster.ClusterEvent.MemberUp
import pekko.cluster.ClusterEvent.MemberWeaklyUp
import pekko.cluster.ClusterEvent.ReachabilityChanged
import pekko.cluster.ClusterEvent.ReachableDataCenter
import pekko.cluster.ClusterEvent.ReachableMember
import pekko.cluster.ClusterEvent.SeenChanged
import pekko.cluster.ClusterEvent.UnreachableDataCenter
import pekko.cluster.ClusterEvent.UnreachableMember
import pekko.cluster.ClusterSettings.DataCenter
import pekko.cluster.MemberStatus._
import pekko.cluster._
import pekko.coordination.lease.LeaseSettings
import pekko.coordination.lease.TestLease
import pekko.coordination.lease.TimeoutSettings
import pekko.testkit.EventFilter
import pekko.testkit.PekkoSpec
import pekko.testkit.TestActorRef

import org.scalatest.concurrent.Eventually

import com.typesafe.config.ConfigFactory

object SplitBrainResolverSpec {

  final case class DownCalled(address: Address)

  object DowningTestActor {
    def props(
        stableAfter: FiniteDuration,
        strategy: DowningStrategy,
        probe: ActorRef,
        selfUniqueAddress: UniqueAddress,
        selfDc: DataCenter,
        downAllWhenUnstable: FiniteDuration,
        tickInterval: FiniteDuration): Props =
      Props(
        new DowningTestActor(
          stableAfter,
          strategy,
          probe,
          selfUniqueAddress,
          selfDc,
          downAllWhenUnstable,
          tickInterval))
  }

  class DowningTestActor(
      stableAfter: FiniteDuration,
      strategy: DowningStrategy,
      probe: ActorRef,
      override val selfUniqueAddress: UniqueAddress,
      override val selfDc: DataCenter,
      override val downAllWhenUnstable: FiniteDuration,
      val tick: FiniteDuration)
      extends SplitBrainResolverBase(stableAfter, strategy) {

    // manual ticks used in this test
    override def tickInterval: FiniteDuration =
      if (tick == Duration.Zero) super.tickInterval else tick

    // immediate overdue if Duration.Zero is used
    override def newStableDeadline(): Deadline = super.newStableDeadline() - 1.nanos

    var downed = Set.empty[Address]

    override def down(node: UniqueAddress, decision: DowningStrategy.Decision): Unit = {
      if (leader && !downed(node.address)) {
        downed += node.address
        probe ! DownCalled(node.address)
      } else if (!leader)
        probe ! "down must only be done by leader"
    }

    override def receive: Receive =
      ({
        case UnreachableMember(m) if strategy.unreachable(m.uniqueAddress) => // already unreachable
        case ReachableMember(m) if !strategy.unreachable(m.uniqueAddress)  => // already reachable
      }: Receive).orElse(super.receive)
  }
}

class SplitBrainResolverSpec
    extends PekkoSpec("""
  |pekko {
  |  actor.provider = cluster
  |  cluster.downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
  |  cluster.split-brain-resolver.active-strategy=keep-majority
  |  remote {
  |    netty.tcp {
  |      hostname = "127.0.0.1"
  |      port = 0
  |    }
  |  }
  |}
  """.stripMargin)
    with Eventually {

  import DowningStrategy._
  import SplitBrainResolverSpec._
  import TestAddresses._

  private val selfDc = TestAddresses.defaultDataCenter
  private lazy val selfUniqueAddress = Cluster(system).selfUniqueAddress

  private val testLeaseSettings =
    new LeaseSettings("pekko-sbr", "test", new TimeoutSettings(1.second, 2.minutes, 3.seconds), ConfigFactory.empty)

  def createReachability(unreachability: Seq[(Member, Member)]): Reachability = {
    Reachability(
      unreachability.map {
        case (from, to) => Reachability.Record(from.uniqueAddress, to.uniqueAddress, Reachability.Unreachable, 1)
      }.toIndexedSeq,
      unreachability.map {
        case (from, _) => from.uniqueAddress -> 1L
      }.toMap)
  }

  def extSystem: ExtendedActorSystem = system.asInstanceOf[ExtendedActorSystem]

  abstract class StrategySetup {
    def createStrategy(): DowningStrategy

    var side1: Set[Member] = Set.empty
    var side2: Set[Member] = Set.empty
    var side3: Set[Member] = Set.empty

    def side1Nodes: Set[UniqueAddress] = side1.map(_.uniqueAddress)
    def side2Nodes: Set[UniqueAddress] = side2.map(_.uniqueAddress)
    def side3Nodes: Set[UniqueAddress] = side3.map(_.uniqueAddress)

    var indirectlyConnected: Seq[(Member, Member)] = Nil

    private def initStrategy(): DowningStrategy = {
      val strategy = createStrategy()
      (side1 ++ side2 ++ side3).foreach(strategy.add)
      strategy
    }

    def assertDowning(members: Set[Member]): Unit = {
      assertDowningSide(side1, members)
      assertDowningSide(side2, members)
      assertDowningSide(side3, members)
    }

    def assertDowningSide(side: Set[Member], members: Set[Member]): Unit = {
      if (side.nonEmpty)
        strategy(side).nodesToDown() should be(members.map(_.uniqueAddress))
    }

    def strategy(side: Set[Member]): DowningStrategy = {
      val others = side1 ++ side2 ++ side3 -- side
      (side -- others) should be(side)

      if (side.nonEmpty) {
        val strategy = initStrategy()
        val unreachability = (indirectlyConnected ++ others.map(o => side.head -> o)).toSet.toList
        val r = createReachability(unreachability)
        strategy.setReachability(r)

        unreachability.foreach { case (_, to) => strategy.addUnreachable(to) }

        strategy.setSeenBy(side.map(_.address))

        strategy
      } else
        createStrategy()
    }

  }

  "StaticQuorum" must {
    class Setup2(size: Int, role: Option[String]) extends StrategySetup {
      override def createStrategy() =
        new StaticQuorum(selfDc, size, role, selfUniqueAddress)
    }

    "down unreachable when enough reachable nodes" in new Setup2(3, None) {
      side1 = Set(memberA, memberC, memberE)
      side2 = Set(memberB, memberD)
      assertDowning(side2)
    }

    "down reachable when not enough reachable nodes" in {
      val setup = new Setup2(size = 3, None) {
        side1 = Set(memberA, memberB)
        side2 = Set(memberC, memberD)
      }
      import setup._
      strategy(side1).decide() should ===(DownReachable)
      strategy(side2).decide() should ===(DownReachable)
    }

    "down unreachable when enough reachable nodes with role" in new Setup2(2, Some("role3")) {
      side1 = Set(memberA, memberB, memberC)
      side2 = Set(memberD, memberE)
      assertDowning(side2)
    }

    "down all if N > static-quorum.size * 2 - 1" in new Setup2(3, None) {
      side1 = Set(memberA, memberB, memberC)
      side2 = Set(memberD, memberE, memberF)
      assertDowning(side1.union(side2))
    }

    "handle joining" in {
      val setup = new Setup2(size = 3, None) {
        side1 = Set(memberA, memberB, joining(memberC))
        side2 = Set(memberD, memberE)
      }
      import setup._
      // Joining not counted toward quorum (5 total members <= 2*3 - 1)
      strategy(side1).decide() should ===(DownReachable)
      strategy(side2).decide() should ===(DownReachable)

      // if C becomes Up (5 total members <= 5)
      side1 = Set(memberA, memberB, memberC)
      strategy(side1).decide() should ===(DownUnreachable)
      strategy(side2).decide() should ===(DownReachable)

      // if a 6th member F is Joining, total including Joining exceeds quorumSize * 2 - 1 -> DownAll
      side2 = Set(memberD, memberE, joining(memberF))
      strategy(side1).decide() should ===(DownAll)
      strategy(side2).decide() should ===(DownAll)

      // if both C and F are Up, too many -> DownAll
      side2 = Set(memberD, memberE, memberF)
      strategy(side1).decide() should ===(DownAll)
      strategy(side2).decide() should ===(DownAll)
    }

    "handle leaving/exiting" in {
      val setup = new Setup2(size = 3, None) {
        side1 = Set(memberA, memberB, leaving(memberC))
        side2 = Set(memberD, memberE)
      }
      import setup._
      strategy(side1).decide() should ===(DownUnreachable)
      strategy(side2).decide() should ===(DownReachable)

      side1 = Set(memberA, memberB, exiting(memberC))
      strategy(side1).decide() should ===(DownReachable)
      strategy(side2).decide() should ===(DownReachable)
    }

    "detect rolling replacement split-brain when Joining pushes total members above quorumSize * 2 - 1" in {
      val setup = new Setup2(size = 2, role = None) {
        // 3-node cluster (quorumSize = 2, max = 3) doing rolling replacement: B Leaving, D Joining.
        // S2={C(Up, leader), D(Joining)} moves B -> Exiting and D -> Up atomically -> S2 sees 3 members, 2 reachable -> DownUnreachable.
        side1 = Set(memberA, exiting(memberB))
        side2 = Set(memberC, memberD)
      }
      import setup._
      strategy(side2).decide() should ===(DownUnreachable)

      // On S1={A(Up), B(Leaving)}, B is still Leaving and D is still Joining (4 total members > 2*2 - 1 = 3).
      // isTooManyMembers must count Joining D and return DownAll to prevent split-brain.
      side1 = Set(memberA, leaving(memberB))
      side2 = Set(memberC, joining(memberD))
      strategy(side1).decide() should ===(DownAll)
    }
  }

  "KeepMajority" must {
    class Setup2(role: Option[String]) extends StrategySetup {
      override def createStrategy() =
        new KeepMajority(selfDc, role, selfUniqueAddress)
    }

    "down minority partition: {A, C, E} | {B, D} => {A, C, E}" in new Setup2(role = None) {
      side1 = Set(memberA, memberC, memberE)
      side2 = Set(memberB, memberD)
      assertDowning(side2)
    }

    "down minority partition: {A, B} | {C, D, E} => {C, D, E}" in new Setup2(role = None) {
      side1 = Set(memberA, memberB)
      side2 = Set(memberC, memberD, memberE)
      assertDowning(side1)
    }

    "down self when alone: {B} | {A, C} => {A, C}" in new Setup2(role = None) {
      side1 = Set(memberB)
      side2 = Set(memberA, memberC)
      assertDowning(side1)
    }

    "keep half with lowest address when equal size partition: {A, B} | {C, D} => {A, B}" in new Setup2(role = None) {
      side1 = Set(memberA, memberB)
      side2 = Set(memberC, memberD)
      assertDowning(side2)
    }

    "keep node with lowest address in two node cluster: {A} | {B} => {A}" in new Setup2(role = None) {
      side1 = Set(memberA)
      side2 = Set(memberB)
      assertDowning(side2)
    }

    "down minority partition with role: {A*, B*} | {C, D*, E} => {A*, B*}" in new Setup2(role = Some("role3")) {
      side1 = Set(memberA, memberB)
      side2 = Set(memberC, memberD, memberE)
      assertDowning(side2)
    }

    "keep half with lowest address with role when equal size partition: {A, D*, E} | {B, C*} => {B, C*}" in
    new Setup2(role = Some("role2")) {
      side1 = Set(memberA, memberD, memberE)
      side2 = Set(memberB, memberC)
      // memberC is lowest with role2
      assertDowning(side1)
    }

    "down all when no node with role: {C} | {E} => {}" in new Setup2(role = Some("role3")) {
      side1 = Set(memberC)
      side2 = Set(memberE)
      assertDowning(side1 ++ side2)
    }

    "not count joining node, but down it: {B, D} | {C, Ej} => {B, D}" in new Setup2(role = None) {
      side1 = Set(memberB, memberD)
      side2 = Set(memberC, joining(memberE))
      assertDowning(side2)
    }

    "detect edge case when unreachable joining node has lowest address: {B, D} | {Aj, C}" in new Setup2(role = None) {
      side1 = Set(memberB, memberD)
      side2 = Set(joining(memberA), memberC)
      // If Aj became Up on side2 simultaneously with the partition, {A, C} would win the 2-2 tie via lowest address A,
      // so side1 must conservatively DownAll while side2 downs itself.
      strategy(side1).decide() should ===(DownAll)
      strategy(side2).decide() should ===(DownReachable)
    }

    "down minority partition and joining node: {A, Bj} | {C, D, E} => {C, D, E}" in new Setup2(role = None) {
      side1 = Set(memberA, joining(memberB))
      side2 = Set(memberC, memberD, memberE)
      assertDowning(side1)
    }

    "down each part when split in 3 too small parts: {A, B} | {C, D} | {E} => {}" in new Setup2(role = None) {
      side1 = Set(memberA, memberB)
      side2 = Set(memberC, memberD)
      side3 = Set(memberE)
      assertDowningSide(side1, side1)
      assertDowningSide(side2, side2)
      assertDowningSide(side3, side3)
    }

    "detect edge case of membership change: {A, B, F', G'} | {C, D, E} => {A, B, F, G}" in {
      val setup = new Setup2(role = None) {
        side1 = Set(memberA, memberB, memberF, memberG)
        side2 = Set(memberC, memberD, memberE)
      }
      import setup._
      val strategy1 = strategy(side1)
      val decision1 = strategy1.decide()
      decision1 should ===(DownUnreachable)
      strategy1.nodesToDown(decision1) should ===(side2Nodes)

      // F and G were moved to Up by side1 at the same time as the partition, and that has not been seen by
      // side2 so they are still joining
      side1 = Set(memberA, memberB, joining(memberF), joining(memberG))
      val strategy2 = strategy(side2)
      val decision2 = strategy2.decide()
      decision2 should ===(DownAll)
      strategy2.nodesToDown(decision2) should ===(side1Nodes.union(side2Nodes))
    }

    "detect edge case of membership change when equal size: {A, B, F'} | {C, D, E} => {A, B, F}" in {
      val setup = new Setup2(role = None) {
        side1 = Set(memberA, memberB, memberF)
        side2 = Set(memberC, memberD, memberE)
      }
      import setup._
      val strategy1 = strategy(side1)
      val decision1 = strategy1.decide()
      // memberA is lowest address
      decision1 should ===(DownUnreachable)
      strategy1.nodesToDown(decision1) should ===(side2Nodes)

      // F was moved to Up by side1 at the same time as the partition, and that has not been seen by
      // side2 so it is still joining
      side1 = Set(memberA, memberB, joining(memberF))
      val strategy2 = strategy(side2)
      val decision2 = strategy2.decide()
      // when counting the joining F it becomes equal size
      decision2 should ===(DownAll)
      strategy2.nodesToDown(decision2) should ===(side1Nodes.union(side2Nodes))
    }

    "detect safe edge case of membership change: {A, B} | {C, D, E, F'} => {C, D, E, F}" in {
      val setup = new Setup2(role = None) {
        side1 = Set(memberA, memberB)
        side2 = Set(memberC, memberD, memberE, joining(memberF))
      }
      import setup._
      val strategy1 = strategy(side1)
      val decision1 = strategy1.decide()
      decision1 should ===(DownReachable)
      strategy1.nodesToDown(decision1) should ===(side1Nodes)

      // F was moved to Up by side2 at the same time as the partition
      side2 = Set(memberC, memberD, memberE, memberF)
      val strategy2 = strategy(side2)
      val decision2 = strategy2.decide()
      decision2 should ===(DownUnreachable)
      strategy2.nodesToDown(decision2) should ===(side1Nodes)
    }

    "detect edge case of leaving/exiting membership change: {A', B} | {C, D} => {C, D}" in {
      val setup = new Setup2(role = None) {
        side1 = Set(leaving(memberA), memberB, joining(memberE))
        side2 = Set(memberC, memberD)
      }
      import setup._
      val strategy1 = strategy(side1)
      val decision1 = strategy1.decide()
      decision1 should ===(DownAll)
      strategy1.nodesToDown(decision1) should ===(side1Nodes.union(side2Nodes))

      // A was moved to Exiting by side2 at the same time as the partition, and that has not been seen by
      // side1 so it is still Leaving there
      side1 = Set(exiting(memberA), memberB)
      val strategy2 = strategy(side2)
      val decision2 = strategy2.decide()
      decision2 should ===(DownUnreachable)
      // A is already Exiting so not downed
      strategy2.nodesToDown(decision2) should ===(side1Nodes - memberA.uniqueAddress)
    }

    "detect edge case when remote lowest-address member is Leaving and another remote member is Joining" in {
      val setup = new Setup2(role = None) {
        // Pre-partition converged state: {A(Up, leader), B(Up), C(Up), D(Joining)}
        // Partition S1={A, D} | S2={B, C}. Leader A promotes D -> Up on S1.
        side1 = Set(memberA, memberD)
        side2 = Set(memberB, memberC)
      }
      import setup._
      // S1 sees equal sizes (2 == 2) with lowest address A reachable -> DownUnreachable
      strategy(side1).decide() should ===(DownUnreachable)

      // On S2, D is still Joining and local leave(A) marked A Leaving.
      // Edge-case check must include unreachable Leaving/Joining members in ms so tie-break sees lowest A unreachable.
      side1 = Set(leaving(memberA), joining(memberD))
      strategy(side2).decide() should ===(DownAll)
    }

    "detect edge case when remote lowest-address member with matching role is Joining" in {
      val setup = new Setup2(role = Some("role2")) {
        // C and D have role2; A has no role2 and is the lowest-address DC leader on S1 promoting C(Joining) -> Up.
        side1 = Set(memberA, memberC)
        side2 = Set(memberD)
      }
      import setup._
      strategy(side1).decide() should ===(DownUnreachable)

      // On S2, C is still Joining. Edge-case check must include unreachable Joining C in ms for tie-break.
      side1 = Set(memberA, joining(memberC))
      strategy(side2).decide() should ===(DownAll)
    }

    "down indirectly connected: {(A, B)} => {}" in new Setup2(role = None) {
      side1 = Set(memberA, memberB)
      indirectlyConnected = List(memberA -> memberB, memberB -> memberA)
      assertDowning(Set(memberA, memberB))
    }

    "down indirectly connected: {(A, B), C} => {C}" in new Setup2(role = None) {
      side1 = Set(memberA, memberB, memberC)
      indirectlyConnected = List(memberA -> memberB, memberB -> memberA)
      // keep fully connected memberC
      assertDowning(Set(memberA, memberB))
    }

    "down indirectly connected: {(A, B, C)} => {}" in new Setup2(role = None) {
      side1 = Set(memberA, memberB, memberC)
      indirectlyConnected = List(memberA -> memberB, memberB -> memberC, memberC -> memberA)
      assertDowning(Set(memberA, memberB, memberC))
    }

    "down indirectly connected: {(A, B, C, D)} => {}" in new Setup2(role = None) {
      side1 = Set(memberA, memberB, memberC, memberD)
      indirectlyConnected = List(memberA -> memberD, memberD -> memberA, memberB -> memberC, memberC -> memberB)
      assertDowning(Set(memberA, memberB, memberC, memberD))
    }

    "down indirectly connected: {(A, B, C), D, E} => {D, E}" in new Setup2(role = None) {
      side1 = Set(memberA, memberB, memberC, memberD, memberE)
      indirectlyConnected = List(memberA -> memberB, memberB -> memberC, memberC -> memberA)
      // keep fully connected memberD, memberE
      assertDowning(Set(memberA, memberB, memberC))
    }

    "down indirectly connected{A, (B, C), D, (E, F), G} => {A, D, G}" in new Setup2(role = None) {
      side1 = Set(memberA, memberB, memberC, memberD, memberE, memberF, memberG)
      // two groups of indirectly connected, 4 in total
      indirectlyConnected = List(memberB -> memberC, memberC -> memberB, memberE -> memberF, memberF -> memberE)
      // keep fully connected memberA, memberD, memberG
      assertDowning(Set(memberB, memberC, memberE, memberF))
    }

    "down indirectly connected, detected via seen: {(A, B, C)} => {}" in new Setup2(role = None) {
      side1 = Set(memberA, memberB, memberC)
      indirectlyConnected = List(memberA -> memberB, memberA -> memberC)
      assertDowning(Set(memberA, memberB, memberC))
    }

    "down indirectly connected, detected via seen: {(A, B, C, D), E} => {E}" in new Setup2(role = None) {
      side1 = Set(memberA, memberB, memberC, memberD, memberE)
      indirectlyConnected = List(memberB -> memberC, memberC -> memberB, memberA -> memberD)
      // keep fully connected memberE
      assertDowning(Set(memberA, memberB, memberC, memberD))
    }

    "down indirectly connected when combined with crashed: {(A, B), D, E} | {C} => {D, E}" in new Setup2(role = None) {
      side1 = Set(memberA, memberB, memberD, memberE)
      side2 = Set(memberC)
      indirectlyConnected = List(memberA -> memberB, memberB -> memberA)
      // keep fully connected memberD, memberE
      // note that crashed memberC is also downed
      assertDowningSide(side1, Set(memberA, memberB, memberC))
    }

    "down indirectly connected when combined with clean partition: {A, (B, C)} | {D, E} => {A}" in new Setup2(
      role = None) {
      side1 = Set(memberA, memberB, memberC)
      side2 = Set(memberD, memberE)
      indirectlyConnected = List(memberB -> memberC, memberC -> memberB)

      // from side1 of the partition
      // keep fully connected memberA
      // note that memberD and memberE on the other side of the partition are also downed because side1
      // is majority of clean partition
      assertDowningSide(side1, Set(memberB, memberC, memberD, memberE))

      // from side2 of the partition
      // indirectly connected not seen from this side, if clean partition happened first
      indirectlyConnected = Nil
      // Note that memberC is not downed, as on the other side, because those indirectly connected
      // not seen from this side. That outcome is OK.
      assertDowningSide(side2, Set(memberD, memberE))

      // alternative scenario from side2 of the partition
      // indirectly connected on side1 happens before the clean partition
      indirectlyConnected = List(memberB -> memberC, memberC -> memberB)
      assertDowningSide(side2, Set(memberB, memberC, memberD, memberE))
    }

    "down indirectly connected on minority side, when combined with clean partition: {A, (B, C)} | {D, E, F, G} => {D, E, F, G}" in
    new Setup2(
      role = None) {
      side1 = Set(memberA, memberB, memberC)
      side2 = Set(memberD, memberE, memberF, memberG)
      indirectlyConnected = List(memberB -> memberC, memberC -> memberB)

      // from side1 of the partition, minority
      assertDowningSide(side1, Set(memberA, memberB, memberC))

      // from side2 of the partition, majority
      // indirectly connected not seen from this side, if clean partition happened first
      indirectlyConnected = Nil
      assertDowningSide(side2, Set(memberA, memberB, memberC))

      // alternative scenario from side2 of the partition
      // indirectly connected on side1 happens before the clean partition
      indirectlyConnected = List(memberB -> memberC, memberC -> memberB)
      assertDowningSide(side2, Set(memberA, memberB, memberC))
    }

    "down indirectly connected on majority side, when combined with clean partition: {A, B, C} | {(D, E), F, G} => {F, G}" in
    new Setup2(
      role = None) {
      side1 = Set(memberA, memberB, memberC)
      side2 = Set(memberD, memberE, memberF, memberG)

      // from side1 of the partition, minority
      // indirectly connected not seen from this side, if clean partition happened first
      indirectlyConnected = Nil
      assertDowningSide(side1, Set(memberA, memberB, memberC))

      // alternative scenario from side1 of the partition
      // indirectly connected on side2 happens before the clean partition
      indirectlyConnected = List(memberD -> memberE, memberE -> memberD)
      // note that indirectly connected memberD and memberE are also downed
      assertDowningSide(side1, Set(memberA, memberB, memberC, memberD, memberE))

      // from side2 of the partition, majority
      indirectlyConnected = List(memberD -> memberE, memberE -> memberD)
      assertDowningSide(side2, Set(memberA, memberB, memberC, memberD, memberE))
    }

    "down indirectly connected spanning across a clean partition: {A, (B), C} | {D, (E, F), G} => {D, G}" in new Setup2(
      role = None) {
      side1 = Set(memberA, memberB, memberC)
      side2 = Set(memberD, memberE, memberF, memberG)
      indirectlyConnected = List(memberB -> memberE, memberE -> memberF, memberF -> memberB)

      // from side1 of the partition, minority
      assertDowningSide(side1, Set(memberA, memberB, memberC, memberE, memberF))

      // from side2 of the partition,  majority
      assertDowningSide(side2, Set(memberA, memberB, memberC, memberE, memberF))
    }

    "down indirectly connected, detected via seen, combined with clean partition: {A, B, C} | {(D, E), (F, G)} => {}" in
    new Setup2(
      role = None) {
      side1 = Set(memberA, memberB, memberC)
      side2 = Set(memberD, memberE, memberF, memberG)

      // from side1 of the partition, minority
      assertDowningSide(side1, Set(memberA, memberB, memberC))

      // from side2 of the partition,  majority
      indirectlyConnected = List(memberD -> memberE, memberG -> memberF)
      assertDowningSide(side2, Set(memberA, memberB, memberC, memberD, memberE, memberF, memberG))
    }

    "double DownIndirectlyConnected when indirectly connected happens before clean partition: {A, B, C} | {(D, E), (F, G)} => {}" in
    new Setup2(
      role = None) {
      side1 = Set(memberA, memberB, memberC)
      side2 = Set(memberD, memberE, memberF, memberG)
      // trouble when indirectly connected happens before clean partition
      indirectlyConnected = List(memberD -> memberE, memberG -> memberF)

      // from side1 of the partition, minority
      // D and G are observers and marked E and F as unreachable
      // A has marked D and G as unreachable
      // The records D->E, G->F are not removed in the second decision because they are not detected via seenB
      // due to clean partition. That means that the second decision will also be DownIndirectlyConnected. To bail
      // out from this situation the strategy will throw IllegalStateException, which is caught and translated to
      // DownAll.
      intercept[IllegalStateException] {
        assertDowningSide(side1, Set(memberA, memberB, memberC))
      }

      // from side2 of the partition, majority
      assertDowningSide(side2, Set(memberA, memberB, memberC, memberD, memberE, memberF, memberG))
    }

    "preserve cross-partition edges in >= 11-node clusters when indirect connectivity exists on both sides (KeepMajority)" in {
      // 11-node cluster: S1 = n1..n5 (minority, 5) | S2 = n6..n11 (majority, 6)
      // Under default monitored-by-nr-of-members = 9, n1 monitors n2..n5 (4) + n6..n10 (5) = 9 and skips n11;
      // only n3 monitors n11 (cross-partition edge n3 -> n11).
      val nodes = (1 to 11).map { i =>
        new Member(
          UniqueAddress(addressA.copy(host = Some(f"node-$i%02d")), 0L),
          upNumber = 12 - i, // n11 is oldest (upNumber = 1)
          MemberStatus.Up,
          Set(ClusterSettings.DcRolePrefix + selfDc),
          pekko.util.Version.Zero)
      }
      val s1 = nodes.take(5)
      val s2 = nodes.drop(5)
      val n1 = nodes(0)
      val n2 = nodes(1)
      val n3 = nodes(2)
      val n10 = nodes(9)
      val n11 = nodes(10)

      def buildStrategy(strategy: DowningStrategy, extraS2Edges: List[(Member, Member)]): DowningStrategy = {
        nodes.foreach(strategy.add)
        strategy.setSeenBy(s1.map(_.address).toSet)
        val edges =
          s2.take(5).map(target => n1 -> target).toList ++ // n1 -> n6..n10
          List(n2 -> n3, n3 -> n2, n3 -> n11) ++ // intra-S1 cycle + cross-partition n3 -> n11
          extraS2Edges
        val reachability = createReachability(edges)
        strategy.setReachability(reachability)
        reachability.allUnreachableOrTerminated.foreach { ua =>
          nodes.find(_.uniqueAddress == ua).foreach(strategy.addUnreachable)
        }
        strategy
      }

      // Case 1: cycles on both sides (n2 <-> n3 on S1, n10 <-> n11 on S2) + cross-partition n3 -> n11.
      // Flat-set filtering deletes n3 -> n11, misclassifying n11 as reachable (6 vs 5 -> DownUnreachable -> split-brain).
      // SCC filtering preserves n3 -> n11 so minority S1 (5 < 6) downs all of S1 (plus indirectly connected n10, n11).
      val kmCycles =
        buildStrategy(new KeepMajority(selfDc, role = None, n1.uniqueAddress), List(n10 -> n11, n11 -> n10))
      val downedCycles = kmCycles.nodesToDown()
      s1.map(_.uniqueAddress).toSet.subsetOf(downedCycles) should ===(true)

      // Case 2: cycle on S1 (n2 <-> n3) + acyclic stale edge on S2 (n11 -> n10) + cross-partition n3 -> n11.
      // Preserving n3 -> n11 keeps n11 as both observer and subject, triggering IllegalStateException -> DownAll fallback.
      val kmAcyclic = buildStrategy(new KeepMajority(selfDc, role = None, n1.uniqueAddress), List(n11 -> n10))
      intercept[IllegalStateException] {
        kmAcyclic.nodesToDown()
      }

      // Case 3: StaticQuorum(quorumSize = 6) must not miscount S1 as 6 reachable nodes.
      val sq = buildStrategy(new StaticQuorum(selfDc, quorumSize = 6, role = None, n1.uniqueAddress),
        List(n10 -> n11, n11 -> n10))
      val downedSq = sq.nodesToDown()
      s1.map(_.uniqueAddress).toSet.subsetOf(downedSq) should ===(true)

      // Case 4: KeepOldest where n11 (on S2) is oldest must not misclassify n11 as reachable on S1.
      val ko = buildStrategy(
        new KeepOldest(selfDc, downIfAlone = true, role = None, n1.uniqueAddress),
        List(n10 -> n11, n11 -> n10))
      val downedKo = ko.nodesToDown()
      s1.map(_.uniqueAddress).toSet.subsetOf(downedKo) should ===(true)
    }

  }

  "KeepOldest" must {
    class Setup2(downIfAlone: Boolean = true, role: Option[String] = None) extends StrategySetup {
      override def createStrategy() = new KeepOldest(selfDc, downIfAlone, role, selfUniqueAddress)
    }

    "keep partition with oldest" in new Setup2 {
      // E is the oldest
      side1 = Set(memberA, memberE)
      side2 = Set(memberB, memberC, memberD)
      assertDowning(side2)
    }

    "keep partition with oldest with role" in new Setup2(role = Some("role2")) {
      // C and D have role2, D is the oldest
      side1 = Set(memberA, memberE)
      side2 = Set(memberB, memberC, memberD)
      assertDowning(side1)
    }

    "keep partition with oldest unless alone" in new Setup2(downIfAlone = true) {
      side1 = Set(memberE)
      side2 = Set(memberA, memberB, memberC, memberD)
      assertDowning(side1)
    }

    "keep partition with oldest in two nodes cluster" in new Setup2 {
      side1 = Set(memberB)
      side2 = Set(memberA)
      assertDowning(side2)
    }

    "keep one single oldest" in new Setup2 {
      side1 = Set.empty
      side2 = Set(memberA)
      assertDowning(side1)
    }

    "keep oldest even when alone when downIfAlone = false" in new Setup2(downIfAlone = false) {
      side1 = Set(memberE)
      side2 = Set(memberA, memberB, memberC, memberD)
      assertDowning(side2)
    }

    "detect leaving/exiting edge case: keep partition with oldest, scenario 1" in {
      val setup = new Setup2(role = None) {
        side1 = Set(memberA, memberB, memberD)
        side2 = Set(memberC, exiting(memberE))
      }
      import setup._
      val strategy1 = strategy(side1)
      val decision1 = strategy1.decide()
      // E is Exiting so not counted as oldest, D is oldest
      decision1 should ===(DownUnreachable)
      // side2 is downed, but E is already exiting and therefore not downed
      strategy1.nodesToDown(decision1) should ===(side2Nodes - memberE.uniqueAddress)

      // E was changed to Exiting by side1 but that is not seen on side2 due to the partition, so still Leaving
      side2 = Set(memberC, leaving(memberE))
      val strategy2 = strategy(side2)
      val decision2 = strategy2.decide()

      decision2 should ===(DownAll)
      strategy2.nodesToDown(decision2) should ===(side1Nodes.union(side2Nodes))
    }

    "detect leaving/exiting edge case: keep partition with oldest, scenario 2" in {
      val setup = new Setup2(role = None) {
        side1 = Set(memberA, leaving(memberE))
        side2 = Set(memberB, memberC, memberD)
      }
      import setup._
      strategy(side1).decide() should ===(DownAll)
      strategy(side2).decide() should ===(DownReachable)
    }

    "detect leaving/exiting edge case: keep partition with oldest, scenario 3" in new Setup2 {
      // E is the oldest
      side1 = Set(memberA, memberE)
      side2 = Set(leaving(memberB), leaving(memberC), memberD)
      assertDowning(side2)
    }

    "detect leaving/exiting edge case: keep partition with oldest unless alone, scenario 1" in {
      val setup = new Setup2(role = None) {
        side1 = Set(leaving(memberD), memberE)
        side2 = Set(memberA, memberB, memberC)
      }
      import setup._
      strategy(side1).decide() should ===(DownAll)
      strategy(side2).decide() should ===(DownReachable)
    }

    "detect leaving/exiting edge case: keep partition with oldest unless alone, scenario 4" in {
      val setup = new Setup2(role = None) {
        side1 = Set(memberE)
        side2 = Set(memberA, memberB, leaving(memberC))
      }
      import setup._
      strategy(side1).decide() should ===(DownReachable)
      strategy(side2).decide() should ===(DownUnreachable)
    }

    "detect leaving/exiting edge case: keep partition with oldest unless alone, scenario 3" in {
      val setup = new Setup2(role = None) {
        side1 = Set(memberE)
        side2 = Set(memberA, leaving(memberB), leaving(memberC), leaving(memberD))
      }
      import setup._
      strategy(side1).decide() should ===(DownReachable)
      strategy(side2).decide() should ===(DownAll)
    }

    "detect leaving/exiting edge case: DownReachable on both sides when oldest leaving/exiting is alone" in {
      val setup = new Setup2(role = None) {
        side1 = Set(memberD, exiting(memberE))
        side2 = Set(memberA, memberB, memberC)
      }
      import setup._
      // E is Exiting so not counted as oldest, D is oldest, but it's alone so keep side2 anyway
      strategy(side1).decide() should ===(DownReachable)

      // E was changed to Exiting by side1 but that is not seen on side2 due to the partition, so still Leaving
      side1 = Set(memberD, leaving(memberE))
      strategy(side2).decide() should ===(DownReachable)
    }

    "detect leaving/exiting edge case: when one single oldest" in {
      val setup = new Setup2(role = None) {
        side1 = Set(memberA)
        side2 = Set(exiting(memberB))
      }
      import setup._
      // B is Exiting so not counted as oldest, A is oldest
      strategy(side1).decide() should ===(DownUnreachable)

      // B was changed to Exiting by side1 but that is not seen on side2 due to the partition, so still Leaving
      side2 = Set(leaving(memberB))
      strategy(side2).decide() should ===(DownAll)
    }

    "detect joining/up edge case: keep partition with oldest unless alone, scenario 1" in {
      val setup = new Setup2(role = None) {
        side1 = Set(joining(memberA), memberE)
        side2 = Set(memberB, memberC, memberD)
      }
      import setup._
      // E alone when not counting joining A
      strategy(side1).decide() should ===(DownReachable)
      // but A could have been up on other side1 and therefore side2 has to down all
      strategy(side2).decide() should ===(DownAll)
    }

    "detect joining/up edge case: keep oldest even when alone when downIfAlone = false" in {
      val setup = new Setup2(downIfAlone = false) {
        side1 = Set(joining(memberA), memberE)
        side2 = Set(memberB, memberC, memberD)
      }
      import setup._
      // joining A shouldn't matter when downIfAlone = false
      strategy(side1).decide() should ===(DownUnreachable)
      strategy(side2).decide() should ===(DownReachable)
    }

    "detect edge case when local Joining member would inflate own-side count under downIfAlone" in {
      val setup = new Setup2(role = None) {
        // Pre-partition: {E(Up, oldest, leader), B(Up), C(Leaving)}. S1={E} moves C -> Exiting.
        side1 = Set(memberE)
        side2 = Set(memberB, exiting(memberC))
      }
      import setup._
      // S1 sees 1 vs 1 -> keeps oldest E
      strategy(side1).decide() should ===(DownUnreachable)

      // On S2, C is still Leaving and newly joined D is Joining.
      // Edge-case check must NOT count local Joining D on S2's own side (otherwise S2 sees 2 vs 1 -> split-brain).
      side2 = Set(memberB, leaving(memberC), joining(memberD))
      strategy(side2).decide() should ===(DownAll)
    }

    "detect edge case when remote Leaving member is still Up on other side under downIfAlone" in {
      val setup = new Setup2(role = None) {
        // Pre-partition: {E(Up, oldest), D(Leaving), B(Up, leader), C(Up)}. S2={B, C} moves D -> Exiting.
        side1 = Set(memberE, exiting(memberD))
        side2 = Set(memberB, memberC)
      }
      import setup._
      // S2 sees oldest E alone (1 vs 2) -> DownUnreachable
      strategy(side2).decide() should ===(DownUnreachable)

      // On S1, D is still Leaving and local leave(C) marked remote C Leaving.
      // Edge-case check must still count unreachable Leaving C on S2 (so S1 sees 1 vs 2 -> DownAll, no split-brain).
      side1 = Set(memberE, leaving(memberD))
      side2 = Set(memberB, leaving(memberC))
      strategy(side1).decide() should ===(DownAll)
    }

    "down indirectly connected: {(A, B), C} => {C}" in new Setup2 {
      side1 = Set(memberA, memberB, memberC)
      indirectlyConnected = List(memberA -> memberB, memberB -> memberA)
      assertDowning(Set(memberA, memberB))
    }

    "down indirectly connected on younger side, when combined with clean partition: {A, (B, C)} | {D, E, F, G} => {D, E, F, G}" in
    new Setup2 {
      side1 = Set(memberA, memberB, memberC)
      side2 = Set(memberD, memberE, memberF, memberG)
      indirectlyConnected = List(memberB -> memberC, memberC -> memberB)

      // from side1 of the partition, younger
      assertDowningSide(side1, Set(memberA, memberB, memberC))

      // from side2 of the partition, oldest
      // indirectly connected not seen from this side, if clean partition happened first
      indirectlyConnected = Nil
      assertDowningSide(side2, Set(memberA, memberB, memberC))

      // alternative scenario from side2 of the partition
      // indirectly connected on side1 happens before the clean partition
      indirectlyConnected = List(memberB -> memberC, memberC -> memberB)
      assertDowningSide(side2, Set(memberA, memberB, memberC))
    }

    "down indirectly connected on oldest side, when combined with clean partition: {A, B, C} | {(D, E), F, G} => {F, G}" in
    new Setup2 {
      side1 = Set(memberA, memberB, memberC)
      side2 = Set(memberD, memberE, memberF, memberG)

      // from side1 of the partition, younger
      // indirectly connected not seen from this side, if clean partition happened first
      indirectlyConnected = Nil
      assertDowningSide(side1, Set(memberA, memberB, memberC))

      // alternative scenario from side1 of the partition
      // indirectly connected on side2 happens before the clean partition
      indirectlyConnected = List(memberD -> memberE, memberE -> memberD)
      // note that indirectly connected memberD and memberE are also downed
      assertDowningSide(side1, Set(memberA, memberB, memberC, memberD, memberE))

      // from side2 of the partition, oldest
      indirectlyConnected = List(memberD -> memberE, memberE -> memberD)
      assertDowningSide(side2, Set(memberA, memberB, memberC, memberD, memberE))
    }

  }

  "DownAllNodes" must {
    class Setup2 extends StrategySetup {
      override def createStrategy() = new DownAllNodes(selfDc, selfUniqueAddress)
    }

    "down all" in new Setup2 {
      side1 = Set(memberA, memberB, memberC)
      side2 = Set(memberD, memberE)
      assertDowning(side1.union(side2))
    }

    "down all when any indirectly connected: {(A, B), C} => {}" in new Setup2 {
      side1 = Set(memberA, memberB, memberC)
      indirectlyConnected = List(memberA -> memberB, memberB -> memberA)
      assertDowning(side1)
    }
  }

  "LeaseMajority" must {
    class Setup2(role: Option[String]) extends StrategySetup {
      val testLease: TestLease = new TestLease(testLeaseSettings, extSystem)

      val acquireLeaseDelayForMinority: FiniteDuration = 2.seconds

      override def createStrategy() =
        new LeaseMajority(
          selfDc,
          role,
          testLease,
          acquireLeaseDelayForMinority,
          releaseAfter = 10.seconds,
          selfUniqueAddress)
    }

    "decide AcquireLeaseAndDownUnreachable, and DownReachable as reverse decision" in {
      val setup = new Setup2(role = None) {
        side1 = Set(memberA, memberC, memberE)
        side2 = Set(memberB, memberD)
      }
      import setup._
      val strategy1 = strategy(side1)
      val decision1 = strategy1.decide()
      decision1 should ===(AcquireLeaseAndDownUnreachable(Duration.Zero))
      strategy1.nodesToDown(decision1) should ===(side2Nodes)
      val reverseDecision1 = strategy1.reverseDecision(decision1.asInstanceOf[AcquireLeaseDecision])
      reverseDecision1 should ===(DownReachable)
      strategy1.nodesToDown(reverseDecision1) should ===(side1Nodes)

      val strategy2 = strategy(side2)
      val decision2 = strategy2.decide()
      decision2 should ===(AcquireLeaseAndDownUnreachable(acquireLeaseDelayForMinority))
      strategy2.nodesToDown(decision2) should ===(side1Nodes)
      val reverseDecision2 = strategy2.reverseDecision(decision2.asInstanceOf[AcquireLeaseDecision])
      reverseDecision2 should ===(DownReachable)
      strategy2.nodesToDown(reverseDecision2) should ===(side2Nodes)
    }

    "try to keep half with lowest address when equal size partition" in {
      val setup = new Setup2(role = Some("role2")) {
        side1 = Set(memberA, memberD, memberE)
        side2 = Set(memberB, memberC)
        // memberC is lowest with role2
      }
      import setup._
      val strategy1 = strategy(side1)
      val decision1 = strategy1.decide()
      // delay on side1 because memberC is lowest address with role2
      decision1 should ===(AcquireLeaseAndDownUnreachable(acquireLeaseDelayForMinority))
      strategy1.nodesToDown(decision1) should ===(side2Nodes)

      val strategy2 = strategy(side2)
      val decision2 = strategy2.decide()
      decision2 should ===(AcquireLeaseAndDownUnreachable(Duration.Zero))
      strategy2.nodesToDown(decision2) should ===(side1Nodes)
    }

    "down indirectly connected: {(A, B), C} => {C}" in {
      val setup = new Setup2(role = None) {
        side1 = Set(memberA, memberB, memberC)
        indirectlyConnected = List(memberA -> memberB, memberB -> memberA)
      }
      import setup._
      val strategy1 = strategy(side1)
      val decision1 = strategy1.decide()
      decision1 should ===(AcquireLeaseAndDownIndirectlyConnected(Duration.Zero))
      strategy1.nodesToDown(decision1) should ===(Set(memberA.uniqueAddress, memberB.uniqueAddress))
      val reverseDecision1 = strategy1.reverseDecision(decision1.asInstanceOf[AcquireLeaseDecision])
      reverseDecision1 should ===(ReverseDownIndirectlyConnected)
      strategy1.nodesToDown(reverseDecision1) should ===(side1Nodes)
    }

    "down indirectly connected when combined with clean partition: {A, (B, C)} | {D, E} => {A}" in {
      val setup = new Setup2(role = None) {
        side1 = Set(memberA, memberB, memberC)
        side2 = Set(memberD, memberE)
        indirectlyConnected = List(memberB -> memberC, memberC -> memberB)
      }
      import setup._

      // from side1 of the partition
      // keep fully connected memberA
      // note that memberD and memberE on the other side of the partition are also downed
      val strategy1 = strategy(side1)
      val decision1 = strategy1.decide()
      decision1 should ===(AcquireLeaseAndDownIndirectlyConnected(Duration.Zero))
      strategy1.nodesToDown(decision1) should ===(Set(memberB, memberC, memberD, memberE).map(_.uniqueAddress))
      val reverseDecision1 = strategy1.reverseDecision(decision1.asInstanceOf[AcquireLeaseDecision])
      reverseDecision1 should ===(ReverseDownIndirectlyConnected)
      strategy1.nodesToDown(reverseDecision1) should ===(side1Nodes)

      // from side2 of the partition
      // indirectly connected not seen from this side, if clean partition happened first
      indirectlyConnected = Nil
      // Note that memberC is not downed, as on the other side, because those indirectly connected
      // not seen from this side. That outcome is OK.
      val strategy2 = strategy(side2)
      val decision2 = strategy2.decide()
      decision2 should ===(AcquireLeaseAndDownUnreachable(acquireLeaseDelayForMinority))
      strategy2.nodesToDown(decision2) should ===(side1Nodes)
      val reverseDecision2 = strategy2.reverseDecision(decision2.asInstanceOf[AcquireLeaseDecision])
      reverseDecision2 should ===(DownReachable)
      strategy2.nodesToDown(reverseDecision2) should ===(side2Nodes)

      // alternative scenario from side2 of the partition
      // indirectly connected on side1 happens before the clean partition
      indirectlyConnected = List(memberB -> memberC, memberC -> memberB)
      val strategy3 = strategy(side2)
      val decision3 = strategy3.decide()
      decision3 should ===(AcquireLeaseAndDownIndirectlyConnected(Duration.Zero))
      strategy3.nodesToDown(decision3) should ===(side1Nodes)
      val reverseDecision3 = strategy3.reverseDecision(decision3.asInstanceOf[AcquireLeaseDecision])
      reverseDecision3 should ===(ReverseDownIndirectlyConnected)
      strategy3.nodesToDown(reverseDecision3) should ===(Set(memberB, memberC, memberD, memberE).map(_.uniqueAddress))
    }

    "down indirectly connected to already downed node during partition: {A, B, C, D} | {(E, F)} => {A, B, C, D}" in
    new Setup2(
      role = None) {
      val memberELeaving = leaving(memberE)
      val memberFDown = downed(memberF)
      side1 = Set(memberA, memberB, memberC, memberD)
      side2 = Set(memberELeaving, memberFDown)
      // trouble when indirectly connected happens before clean partition
      indirectlyConnected = List(memberELeaving -> memberFDown)

      // from side1 of the partition, majority
      assertDowningSide(side1, Set(memberELeaving))

      // from side2 of the partition, minority
      assertDowningSide(side2, Set(memberA, memberB, memberC, memberD, memberELeaving))
    }
  }

  "Strategy" must {

    class MajoritySetup(role: Option[String] = None) extends StrategySetup {
      override def createStrategy() = new KeepMajority(selfDc, role, selfUniqueAddress)
    }

    class OldestSetup(role: Option[String] = None) extends StrategySetup {
      override def createStrategy() = new KeepOldest(selfDc, downIfAlone = true, role, selfUniqueAddress)
    }

    "add and remove members with default Member ordering" in {
      val setup = new MajoritySetup(role = None) {
        side1 = Set.empty
        side2 = Set.empty
      }
      import setup._
      val strategy1 = strategy(side1)
      testAddRemove(strategy1)
    }

    "add and remove members with oldest Member ordering" in {
      val setup = new OldestSetup(role = None) {
        side1 = Set.empty
        side2 = Set.empty
      }
      testAddRemove(setup.strategy(setup.side1))
    }

    def testAddRemove(strategy: DowningStrategy) = {
      strategy.add(joining(memberA))
      strategy.add(joining(memberB))
      strategy.allMembersInDC.size should ===(2)
      strategy.allMembersInDC.foreach {
        _.status should ===(MemberStatus.Joining)
      }
      strategy.add(memberA)
      strategy.add(memberB)
      strategy.allMembersInDC.size should ===(2)
      strategy.allMembersInDC.foreach {
        _.status should ===(MemberStatus.Up)
      }
      strategy.add(leaving(memberB))
      strategy.allMembersInDC.size should ===(2)
      strategy.allMembersInDC.toList.map(_.status).toSet should ===(Set(MemberStatus.Up, MemberStatus.Leaving))
      strategy.add(exiting(memberB))
      strategy.allMembersInDC.size should ===(2)
      strategy.allMembersInDC.toList.map(_.status).toSet should ===(Set(MemberStatus.Up, MemberStatus.Exiting))
      strategy.remove(memberA)
      strategy.allMembersInDC.size should ===(1)
      strategy.allMembersInDC.head.status should ===(MemberStatus.Exiting)
    }

    "collect and filter members with default Member ordering" in {
      val setup = new MajoritySetup(role = None) {
        side1 = Set.empty
        side2 = Set.empty
      }

      testCollectAndFilter(setup)
    }

    "collect and filter members with oldest Member ordering" in {
      val setup = new OldestSetup(role = None) {
        side1 = Set.empty
        side2 = Set.empty
      }

      testCollectAndFilter(setup)
    }

    def testCollectAndFilter(setup: StrategySetup): Unit = {
      import setup._

      side1 = Set(memberAWeaklyUp, memberB, joining(memberC))
      side2 = Set(memberD, leaving(memberE), downed(memberF), exiting(memberG))

      val strategy1 = strategy(side1)

      strategy1.membersWithRole should ===(Set(memberB, memberD, leaving(memberE)))
      strategy1.membersWithRole(includingPossiblyUp = true, excludingPossiblyExiting = false) should ===(
        Set(memberAWeaklyUp, memberB, joining(memberC), memberD, leaving(memberE)))
      strategy1.membersWithRole(includingPossiblyUp = false, excludingPossiblyExiting = true) should ===(
        Set(memberB, memberD))
      strategy1.membersWithRole(includingPossiblyUp = true, excludingPossiblyExiting = true) should ===(
        Set(memberAWeaklyUp, memberB, joining(memberC), memberD))

      strategy1.reachableMembersWithRole should ===(Set(memberB))
      strategy1.reachableMembersWithRole(includingPossiblyUp = true, excludingPossiblyExiting = false) should ===(
        Set(memberAWeaklyUp, memberB, joining(memberC)))
      strategy1.reachableMembersWithRole(includingPossiblyUp = false, excludingPossiblyExiting = true) should ===(
        Set(memberB))
      strategy1.reachableMembersWithRole(includingPossiblyUp = true, excludingPossiblyExiting = true) should ===(
        Set(memberAWeaklyUp, memberB, joining(memberC)))

      strategy1.unreachableMembersWithRole should ===(Set(memberD, leaving(memberE)))
      strategy1.unreachableMembers(includingPossiblyUp = true, excludingPossiblyExiting = false) should ===(
        Set(memberD, leaving(memberE)))
      strategy1.unreachableMembers(includingPossiblyUp = false, excludingPossiblyExiting = true) should ===(
        Set(memberD))
      strategy1.unreachableMembers(includingPossiblyUp = true, excludingPossiblyExiting = true) should ===(Set(memberD))

      strategy1.unreachable(memberAWeaklyUp) should ===(false)
      strategy1.unreachable(memberB) should ===(false)
      strategy1.unreachable(memberD) should ===(true)
      strategy1.unreachable(leaving(memberE)) should ===(true)
      strategy1.unreachable(downed(memberF)) should ===(true)
      strategy1.joining should ===(Set(memberAWeaklyUp, joining(memberC)))

      val strategy2 = strategy(side2)

      strategy2.membersWithRole should ===(Set(memberB, memberD, leaving(memberE)))
      strategy2.membersWithRole(includingPossiblyUp = true, excludingPossiblyExiting = false) should ===(
        Set(memberAWeaklyUp, memberB, joining(memberC), memberD, leaving(memberE)))
      strategy2.membersWithRole(includingPossiblyUp = false, excludingPossiblyExiting = true) should ===(
        Set(memberB, memberD))
      strategy2.membersWithRole(includingPossiblyUp = true, excludingPossiblyExiting = true) should ===(
        Set(memberAWeaklyUp, memberB, joining(memberC), memberD))

      strategy2.unreachableMembersWithRole should ===(Set(memberB))
      strategy2.unreachableMembersWithRole(includingPossiblyUp = true, excludingPossiblyExiting = false) should ===(
        Set(memberAWeaklyUp, memberB, joining(memberC)))
      strategy2.unreachableMembersWithRole(includingPossiblyUp = false, excludingPossiblyExiting = true) should ===(
        Set(memberB))
      strategy2.unreachableMembersWithRole(includingPossiblyUp = true, excludingPossiblyExiting = true) should ===(
        Set(memberAWeaklyUp, memberB, joining(memberC)))

      strategy2.reachableMembersWithRole should ===(Set(memberD, leaving(memberE)))
      strategy2.reachableMembers(includingPossiblyUp = true, excludingPossiblyExiting = false) should ===(
        Set(memberD, leaving(memberE)))
      strategy2.reachableMembers(includingPossiblyUp = false, excludingPossiblyExiting = true) should ===(Set(memberD))
      strategy2.reachableMembers(includingPossiblyUp = true, excludingPossiblyExiting = true) should ===(Set(memberD))

      strategy2.unreachable(memberAWeaklyUp) should ===(true)
      strategy2.unreachable(memberB) should ===(true)
      strategy2.unreachable(memberD) should ===(false)
      strategy2.unreachable(leaving(memberE)) should ===(false)
      strategy2.unreachable(downed(memberF)) should ===(false)
      strategy2.joining should ===(Set(memberAWeaklyUp, joining(memberC)))
    }

    "report isAllUnreachableDownOrExiting false when Joining or WeaklyUp members are unreachable" in {
      val s = new KeepMajority(selfDc, role = None, memberA.uniqueAddress)
      s.add(memberA)
      s.add(joining(memberB))
      s.addUnreachable(joining(memberB))
      s.isAllUnreachableDownOrExiting should ===(false)

      s.remove(joining(memberB))
      s.add(memberBWeaklyUp)
      s.addUnreachable(memberBWeaklyUp)
      s.isAllUnreachableDownOrExiting should ===(false)

      s.add(downed(memberB))
      s.isAllUnreachableDownOrExiting should ===(true)

      s.add(exiting(memberB))
      s.isAllUnreachableDownOrExiting should ===(true)
    }
  }

  "Split Brain Resolver" must {

    class SetupKeepMajority(
        stableAfter: FiniteDuration,
        selfUniqueAddress: UniqueAddress,
        role: Option[String],
        downAllWhenUnstable: FiniteDuration = Duration.Zero,
        tickInterval: FiniteDuration = Duration.Zero)
        extends Setup(
          stableAfter,
          new KeepMajority(selfDc, role, selfUniqueAddress),
          selfUniqueAddress,
          downAllWhenUnstable,
          tickInterval)

    class SetupKeepOldest(
        stableAfter: FiniteDuration,
        selfUniqueAddress: UniqueAddress,
        downIfAlone: Boolean,
        role: Option[String])
        extends Setup(stableAfter, new KeepOldest(selfDc, downIfAlone, role, selfUniqueAddress), selfUniqueAddress)

    class SetupStaticQuorum(
        stableAfter: FiniteDuration,
        selfUniqueAddress: UniqueAddress,
        size: Int,
        role: Option[String])
        extends Setup(stableAfter, new StaticQuorum(selfDc, size, role, selfUniqueAddress), selfUniqueAddress)

    class SetupDownAllNodes(stableAfter: FiniteDuration, selfUniqueAddress: UniqueAddress)
        extends Setup(stableAfter, new DownAllNodes(selfDc, selfUniqueAddress), selfUniqueAddress)

    class SetupLeaseMajority(
        stableAfter: FiniteDuration,
        selfUniqueAddress: UniqueAddress,
        role: Option[String],
        val testLease: TestLease,
        downAllWhenUnstable: FiniteDuration = Duration.Zero,
        tickInterval: FiniteDuration = Duration.Zero,
        releaseAfter: FiniteDuration = 10.seconds)
        extends Setup(
          stableAfter,
          new LeaseMajority(
            selfDc,
            role,
            testLease,
            acquireLeaseDelayForMinority = 20.millis,
            releaseAfter = releaseAfter,
            selfUniqueAddress),
          selfUniqueAddress,
          downAllWhenUnstable,
          tickInterval)

    abstract class Setup(
        stableAfter: FiniteDuration,
        strategy: DowningStrategy,
        selfUniqueAddress: UniqueAddress,
        downAllWhenUnstable: FiniteDuration = Duration.Zero,
        tickInterval: FiniteDuration = Duration.Zero) {

      val a = system.actorOf(
        DowningTestActor
          .props(stableAfter, strategy, testActor, selfUniqueAddress, selfDc, downAllWhenUnstable, tickInterval))

      def memberUp(members: Member*): Unit =
        members.foreach(m => a ! MemberUp(m))

      def memberWeaklyUp(members: Member*): Unit =
        members.foreach(m => a ! MemberWeaklyUp(m))

      def leader(member: Member): Unit =
        a ! LeaderChanged(Some(member.address))

      def unreachable(members: Member*): Unit =
        members.foreach(m => a ! UnreachableMember(m))

      def reachabilityChanged(unreachability: (Member, Member)*): Unit = {
        unreachable(unreachability.map { case (_, to) => to }: _*)

        val r = createReachability(unreachability)
        a ! ReachabilityChanged(r)
      }

      def remove(members: Member*): Unit =
        members.foreach(m => a ! MemberRemoved(m.copy(Removed), previousStatus = Exiting))

      def dcUnreachable(members: Member*): Unit =
        members.map(_.dataCenter).toSet[DataCenter].foreach(dc => a ! UnreachableDataCenter(dc))

      def dcReachable(members: Member*): Unit =
        members.map(_.dataCenter).toSet[DataCenter].foreach(dc => a ! ReachableDataCenter(dc))

      def reachable(members: Member*): Unit =
        members.foreach(m => a ! ReachableMember(m))

      def tick(): Unit = a ! SplitBrainResolver.Tick

      def expectDownCalled(members: Member*): Unit =
        receiveN(members.length).toSet should be(members.map(m => DownCalled(m.address)).toSet)

      def expectNoDecision(max: FiniteDuration): Unit =
        expectNoMessage(max)

      def stop(): Unit = {
        system.stop(a)
        expectNoMessage(100.millis)
      }
    }

    "have downRemovalMargin equal to stable-after" in {
      val cluster = Cluster(system)
      val sbrSettings = new SplitBrainResolverSettings(system.settings.config)
      cluster.downingProvider.downRemovalMargin should be(sbrSettings.DowningStableAfter)
    }

    "down unreachable when leader" in new SetupKeepMajority(Duration.Zero, memberA.uniqueAddress, role = None) {
      memberUp(memberA, memberB, memberC)
      leader(memberA)
      unreachable(memberB)
      tick()
      expectDownCalled(memberB)
      stop()
    }

    "not down unreachable when not leader" in new SetupKeepMajority(Duration.Zero, memberB.uniqueAddress, role = None) {
      memberUp(memberA, memberB, memberC)
      leader(memberA)
      unreachable(memberC)
      tick()
      expectNoMessage(500.millis)
      stop()
    }

    "down unreachable when becoming leader" in new SetupKeepMajority(
      stableAfter = Duration.Zero,
      memberA.uniqueAddress,
      role = None) {
      memberUp(memberA, memberB, memberC)
      leader(memberB)
      unreachable(memberC)
      leader(memberA)
      tick()
      expectDownCalled(memberC)
      stop()
    }

    "down unreachable after specified duration" in new SetupKeepMajority(
      stableAfter = 2.seconds,
      memberA.uniqueAddress,
      role = None) {
      memberUp(memberA, memberB, memberC)
      leader(memberA)
      unreachable(memberB)
      expectNoMessage(1.second)
      expectDownCalled(memberB)
      stop()
    }

    "down unreachable when becoming leader inbetween detection and specified duration" in new SetupKeepMajority(
      stableAfter = 2.seconds,
      memberA.uniqueAddress,
      role = None) {
      memberUp(memberA, memberB, memberC)
      leader(memberB)
      unreachable(memberC)
      leader(memberA)
      tick()
      expectNoMessage(1.second)
      expectDownCalled(memberC)
      stop()
    }

    "not down unreachable when loosing leadership inbetween detection and specified duration" in new SetupKeepMajority(
      stableAfter = 1.seconds,
      memberA.uniqueAddress,
      role = None) {
      memberUp(memberA, memberB, memberC)
      leader(memberA)
      unreachable(memberC)
      leader(memberB)
      tick()
      expectNoMessage(1500.millis)
      stop()
    }

    // reproducer of issue #436
    "down when becoming Weakly-Up leader" in new SetupKeepMajority(
      stableAfter = Duration.Zero,
      memberAWeaklyUp.uniqueAddress,
      role = None) {
      memberUp(memberC)
      memberWeaklyUp(memberAWeaklyUp, memberBWeaklyUp)
      unreachable(memberC)
      leader(memberAWeaklyUp)
      tick()
      expectDownCalled(memberAWeaklyUp, memberBWeaklyUp)
      stop()
    }

    "not down when unreachable become reachable inbetween detection and specified duration" in new SetupKeepMajority(
      stableAfter = 1.seconds,
      memberA.uniqueAddress,
      role = None) {
      memberUp(memberA, memberB, memberC)
      leader(memberA)
      unreachable(memberB)
      reachable(memberB)
      tick()
      expectNoMessage(1500.millis)
      stop()
    }

    "not down when unreachable is removed inbetween detection and specified duration" in new SetupKeepMajority(
      stableAfter = 1.seconds,
      memberA.uniqueAddress,
      role = None) {
      memberUp(memberA, memberB, memberC)
      leader(memberA)
      unreachable(memberB)
      a ! MemberRemoved(memberB.copy(Removed), previousStatus = Exiting)
      tick()
      expectNoMessage(1500.millis)
      stop()
    }

    "not down when unreachable is already Down" in new SetupKeepMajority(
      stableAfter = Duration.Zero,
      memberA.uniqueAddress,
      role = None) {
      memberUp(memberA, memberB, memberC)
      leader(memberA)
      unreachable(memberB.copy(Down))
      tick()
      expectNoMessage(1000.millis)
      stop()
    }

    "down minority partition" in new SetupKeepMajority(stableAfter = Duration.Zero, memberA.uniqueAddress,
      role = None) {
      memberUp(memberA, memberB, memberC, memberD, memberE)
      leader(memberA)
      reachabilityChanged(memberA -> memberB, memberC -> memberD)
      tick()
      expectDownCalled(memberB, memberD)
      stop()
    }

    "keep partition with oldest" in new SetupKeepOldest(
      stableAfter = Duration.Zero,
      memberA.uniqueAddress,
      downIfAlone = true,
      role = None) {
      memberUp(memberA, memberB, memberC, memberD, memberE)
      leader(memberA)
      reachabilityChanged(memberA -> memberB, memberA -> memberC, memberE -> memberD)
      tick()
      expectDownCalled(memberB, memberC, memberD)
      stop()
    }

    "log warning if N > static-quorum.size * 2 - 1" in new SetupStaticQuorum(
      stableAfter = Duration.Zero,
      memberA.uniqueAddress,
      size = 2,
      role = None) {
      EventFilter.warning(pattern = "cluster size is \\[4\\].*not add more than \\[3\\]", occurrences = 1).intercept {
        memberUp(memberA, memberB, memberC, memberD)
      }
      leader(memberA)
      unreachable(memberC, memberD)
      tick()
      // down all
      expectDownCalled(memberA, memberB, memberC, memberD)
      stop()
    }

    "not care about partition across data centers" in new SetupKeepMajority(
      stableAfter = Duration.Zero,
      memberA.uniqueAddress,
      role = None) {
      memberUp(dataCenter(selfDc, memberA, memberB, memberC).toList: _*)
      memberUp(dataCenter("other", memberD, memberE).toList: _*)
      leader(memberA)
      unreachable(memberB)
      dcUnreachable(dataCenter("other", memberD, memberE).toList: _*)
      tick()
      expectDownCalled(memberB)
      stop()
    }

    "not count members from other data centers" in new SetupKeepMajority(
      stableAfter = Duration.Zero,
      memberA.uniqueAddress,
      role = None) {
      memberUp(dataCenter(selfDc, memberA, memberB, memberC).toList: _*)
      memberUp(dataCenter("other", memberD, memberE).toList: _*)
      leader(memberA)
      unreachable(memberB, memberC)
      tick()
      // if memberD and memberE would be counted then memberA would be in majority side
      expectDownCalled(memberA)
      stop()
    }

    "keep oldest in self data centers" in new SetupKeepOldest(
      // note that this is now on B
      stableAfter = Duration.Zero,
      memberB.uniqueAddress,
      downIfAlone = true,
      role = None) {
      memberUp(dataCenter(selfDc, memberA, memberB, memberC).toList: _*)
      // D and E have lower upNumber (older), but not in self DC
      memberUp(dataCenter("other", memberD, memberE).toList: _*)
      leader(memberB)
      unreachable(memberA, memberC)
      tick()
      // if memberD and memberE would be counted then memberC would not oldest
      // C is oldest in selfDc, so keep C and B and down self
      expectDownCalled(memberB)
      stop()
    }

    "log warning for data center unreachability" in new SetupKeepMajority(
      stableAfter = Duration.Zero,
      memberA.uniqueAddress,
      role = None) {
      memberUp(dataCenter(selfDc, memberA, memberB, memberC).toList: _*)
      memberUp(dataCenter("other", memberD, memberE).toList: _*)
      leader(memberA)
      EventFilter.warning(start = "Data center [other] observed as unreachable", occurrences = 1).intercept {
        dcUnreachable(dataCenter("other", memberD, memberE).toList: _*)
      }
      stop()
    }

    "down indirectly connected: {(A, B), C} => {C}" in new SetupKeepMajority(
      stableAfter = Duration.Zero,
      memberA.uniqueAddress,
      role = None) {
      memberUp(memberA, memberB, memberC)
      leader(memberA)
      reachabilityChanged(memberA -> memberB, memberB -> memberA)
      tick()
      // keep fully connected memberC
      expectDownCalled(memberA, memberB)
      stop()
    }

    "down indirectly connected when combined with crashed: {(A, B), D, E} | {C} => {D, E}" in new SetupKeepMajority(
      stableAfter = Duration.Zero,
      memberA.uniqueAddress,
      role = None) {
      memberUp(memberA, memberB, memberC, memberD, memberE)
      leader(memberA)
      reachabilityChanged(memberA -> memberB, memberB -> memberA, memberB -> memberC)
      tick()
      // keep fully connected memberD, memberE
      // note that crashed memberC is also downed
      expectDownCalled(memberA, memberB, memberC)
      stop()
    }

    "down indirectly connected when combined with clean partition: {A, (B, C)} | {D, E} => {A}" in {
      // from left side of the partition, memberA, memberB, memberC
      new SetupKeepMajority(stableAfter = Duration.Zero, memberA.uniqueAddress, role = None) {
        memberUp(memberA, memberB, memberC, memberD, memberE)
        leader(memberA)
        // indirectly connected: memberB, memberC
        // clean partition: memberA, memberB, memberC | memeberD, memberE
        reachabilityChanged(
          memberB -> memberC,
          memberC -> memberB,
          memberA -> memberD,
          memberB -> memberD,
          memberB -> memberE,
          memberC -> memberE)
        tick()
        // keep fully connected memberA
        // note that memberD and memberE on the other side of the partition are also downed
        expectDownCalled(memberB, memberC, memberD, memberE)
        stop()
      }

      // from right side of the partition, memberD, memberE
      new SetupKeepMajority(stableAfter = Duration.Zero, memberD.uniqueAddress, role = None) {
        memberUp(memberA, memberB, memberC, memberD, memberE)
        leader(memberD)
        // indirectly connected not seen from this side
        // clean partition: memberA, memberB, memberC | memeberD, memberE
        reachabilityChanged(memberD -> memberA, memberD -> memberB, memberE -> memberB, memberE -> memberC)
        tick()
        // Note that memberC is not downed, as on the other side, because those indirectly connected
        // not seen from this side. That outcome is OK.
        expectDownCalled(memberD, memberE)
        stop()
      }

    }

    "down indirectly connected when combined with partition and exiting: {A, B, C, D} | {E, F-exiting} => {A, B, C, D}" in {
      new SetupKeepMajority(stableAfter = Duration.Zero, memberA.uniqueAddress, role = None) {
        memberUp(memberA, memberB, memberC, memberD, memberE, memberF)
        val memberFExiting = exiting(memberF)
        a ! MemberExited(memberFExiting)
        leader(memberA)
        // indirectly connected: memberF
        // partition: memberA, memberB, memberC, memberD | memberE, memberF
        reachabilityChanged(
          memberA -> memberE,
          memberA -> memberFExiting,
          memberB -> memberE,
          memberB -> memberFExiting,
          memberC -> memberE,
          memberC -> memberFExiting,
          memberD -> memberE,
          memberD -> memberFExiting,
          memberE -> memberFExiting)
        tick()
        // keep fully connected members
        expectDownCalled(memberE)
        stop()
      }
    }

    "down indirectly connected when combined with partition and exiting: {A, B, C, D} | {E-exiting, F} => {A, B, C, D}" in {
      new SetupKeepMajority(stableAfter = Duration.Zero, memberA.uniqueAddress, role = None) {
        memberUp(memberA, memberB, memberC, memberD, memberE, memberF)
        val memberEExiting = exiting(memberE)
        a ! MemberExited(memberEExiting)
        leader(memberA)
        // indirectly connected: memberF
        // partition: memberA, memberB, memberC, memberD | memberE, memberF
        reachabilityChanged(
          memberA -> memberEExiting,
          memberA -> memberF,
          memberB -> memberEExiting,
          memberB -> memberF,
          memberC -> memberEExiting,
          memberC -> memberF,
          memberD -> memberEExiting,
          memberD -> memberF,
          memberE -> memberF)
        tick()
        // keep fully connected members
        expectDownCalled(memberF)
        stop()
      }
    }

    "down all in self data centers" in new SetupDownAllNodes(stableAfter = Duration.Zero, memberA.uniqueAddress) {
      memberUp(dataCenter(selfDc, memberA, memberB, memberC).toList: _*)
      // D and E not in self DC
      memberUp(dataCenter("other", memberD, memberE).toList: _*)
      leader(memberA)
      unreachable(memberA, memberC)
      tick()
      expectDownCalled(memberA, memberB, memberC)
      stop()
    }

    "down all when unstable, scenario 1" in new SetupKeepMajority(
      stableAfter = 2.seconds,
      downAllWhenUnstable = 1.second,
      selfUniqueAddress = memberA.uniqueAddress,
      role = None,
      tickInterval = 100.seconds) {
      memberUp(memberA, memberB, memberC, memberD, memberE)
      leader(memberA)
      reachabilityChanged(memberB -> memberD, memberB -> memberE)
      tick()
      expectNoDecision(100.millis)

      Thread.sleep(1000)
      reachabilityChanged(memberB -> memberD)
      reachable(memberE)
      tick()
      expectNoDecision(100.millis)

      Thread.sleep(1000)
      reachabilityChanged(memberB -> memberD, memberB -> memberE)
      tick()
      expectNoDecision(100.millis)

      Thread.sleep(1000)
      reachabilityChanged(memberB -> memberD)
      reachable(memberE)
      tick()
      expectDownCalled(memberA, memberB, memberC, memberD, memberE)
    }

    "down all when unstable, scenario 2" in new SetupKeepMajority(
      stableAfter = 2.seconds,
      downAllWhenUnstable = 500.millis,
      selfUniqueAddress = memberA.uniqueAddress,
      role = None,
      tickInterval = 100.seconds) {
      memberUp(memberA, memberB, memberC, memberD, memberE)
      leader(memberA)
      // E and D are unreachable
      reachabilityChanged(memberA -> memberE, memberB -> memberD, memberC -> memberD)
      tick()
      expectNoDecision(100.millis)

      Thread.sleep(500)
      // E and D are still unreachable
      reachabilityChanged(memberA -> memberE, memberB -> memberD)
      tick()
      expectNoDecision(100.millis)
      // 600 ms has elapsed

      Thread.sleep(500)
      reachabilityChanged(memberA -> memberE)
      reachable(memberD) // reset stableDeadline
      tick()
      expectNoDecision(100.millis)
      // 1200 ms has elapsed

      Thread.sleep(500)
      // E and D are unreachable, reset stableDeadline
      reachabilityChanged(memberA -> memberE, memberB -> memberD, memberC -> memberD)
      tick()
      expectNoDecision(100.millis)
      // 1800 ms has elapsed

      Thread.sleep(1000)
      // E and D are still unreachable
      reachabilityChanged(memberA -> memberE, memberB -> memberD)
      tick()
      // 2800 ms has elapsed and still no stability so downing all
      expectDownCalled(memberA, memberB, memberC, memberD, memberE)
    }

    "not down all when becoming stable again" in new SetupKeepMajority(
      stableAfter = 2.seconds,
      downAllWhenUnstable = 1.second,
      selfUniqueAddress = memberA.uniqueAddress,
      role = None,
      tickInterval = 100.seconds) {
      memberUp(memberA, memberB, memberC, memberD, memberE)
      leader(memberA)
      reachabilityChanged(memberB -> memberD, memberB -> memberE)
      tick()
      expectNoDecision(100.millis)

      Thread.sleep(1000)
      reachabilityChanged(memberB -> memberD)
      reachable(memberE)
      tick()
      expectNoDecision(100.millis)

      // wait longer than stableAfter
      Thread.sleep(500)
      tick()
      expectNoDecision(100.millis)
      reachabilityChanged()
      reachable(memberD)
      Thread.sleep(500)
      tick()
      expectNoDecision(100.millis)

      Thread.sleep(3000)
      tick()
      expectNoDecision(100.millis)
    }

    "down other side when lease can be acquired" in new SetupLeaseMajority(
      Duration.Zero,
      memberA.uniqueAddress,
      role = None,
      new TestLease(testLeaseSettings, extSystem)) {
      memberUp(memberA, memberB, memberC)
      leader(memberA)
      unreachable(memberB)
      testLease.setNextAcquireResult(Future.successful(true))
      tick()
      expectDownCalled(memberB)
      stop()
    }

    "down own side when lease cannot be acquired" in new SetupLeaseMajority(
      Duration.Zero,
      memberA.uniqueAddress,
      role = None,
      new TestLease(testLeaseSettings, extSystem)) {
      memberUp(memberA, memberB, memberC)
      leader(memberA)
      unreachable(memberB)
      testLease.setNextAcquireResult(Future.successful(false))
      tick()
      expectDownCalled(memberA, memberC)
      stop()
    }

    "down indirectly connected when lease can be acquired: {(A, B), C} => {C}" in new SetupLeaseMajority(
      stableAfter = Duration.Zero,
      memberA.uniqueAddress,
      role = None,
      new TestLease(testLeaseSettings, extSystem)) {
      memberUp(memberA, memberB, memberC)
      leader(memberA)
      reachabilityChanged(memberA -> memberB, memberB -> memberA)
      testLease.setNextAcquireResult(Future.successful(true))
      tick()
      // keep fully connected memberC
      expectDownCalled(memberA, memberB)
      stop()
    }

    "down indirectly connected when lease cannot be acquired: {(A, B), C} => {C}" in new SetupLeaseMajority(
      stableAfter = Duration.Zero,
      memberA.uniqueAddress,
      role = None,
      new TestLease(testLeaseSettings, extSystem)) {
      memberUp(memberA, memberB, memberC)
      leader(memberA)
      reachabilityChanged(memberA -> memberB, memberB -> memberA)
      testLease.setNextAcquireResult(Future.successful(false))
      tick()
      // all reachable + all indirectly connected
      expectDownCalled(memberA, memberB, memberC)
      stop()
    }

    "update releaseLeaseCondition when acting via checkLease fast path so lease is not released in the same tick" in
    new SetupLeaseMajority(
      stableAfter = Duration.Zero,
      memberA.uniqueAddress,
      role = None,
      new TestLease(testLeaseSettings, extSystem),
      tickInterval = 100.seconds,
      releaseAfter = Duration.Zero) {
      memberUp(memberA, memberB, memberC, memberD)
      leader(memberA)
      unreachable(memberB)
      testLease.setNextAcquireResult(Future.successful(true))
      tick()
      testLease.probe.expectMsgType[TestLease.AcquireReq]
      expectDownCalled(memberB)

      // Lease is held; removing B transitions releaseLeaseCondition to WhenTimeElapsed(overdue)
      testLease.setNextCheckLeaseResult(true)
      remove(memberB)

      // Second incident occurs and takes checkLease() == true fast path
      unreachable(memberC)
      tick()
      expectDownCalled(memberC)

      // Must NOT release the lease while memberC has not been removed yet
      testLease.probe.expectNoMessage(200.millis)

      // Once memberC is removed and releaseAfter elapses, the next tick releases the lease
      remove(memberC)
      tick()
      testLease.probe.expectMsgType[TestLease.ReleaseReq]
      stop()
    }

    "not act via checkLease fast path or duplicate release calls while lease release is in flight" in
    new SetupLeaseMajority(
      stableAfter = Duration.Zero,
      memberA.uniqueAddress,
      role = None,
      new TestLease(testLeaseSettings, extSystem),
      tickInterval = 100.seconds,
      releaseAfter = Duration.Zero) {
      memberUp(memberA, memberB, memberC, memberD)
      leader(memberA)
      unreachable(memberB)
      testLease.setNextAcquireResult(Future.successful(true))
      tick()
      testLease.probe.expectMsgType[TestLease.AcquireReq]
      expectDownCalled(memberB)

      testLease.setNextCheckLeaseResult(true)
      remove(memberB)

      // Hold the async release in flight while checkLease() still reports true
      val releasePromise = scala.concurrent.Promise[Boolean]()
      testLease.setNextReleaseResult(releasePromise.future)
      tick()
      testLease.probe.expectMsgType[TestLease.ReleaseReq]

      // Another tick while release is in flight must not trigger duplicate release()
      tick()
      testLease.probe.expectNoMessage(150.millis)

      // Second incident arrives while release is still in flight; must wait instead of taking checkLease() fast path
      unreachable(memberC)
      tick()
      expectNoDecision(200.millis)

      // Once the in-flight release finishes, the next tick explicitly acquires the lease before downing memberC
      testLease.setNextCheckLeaseResult(false)
      testLease.setNextAcquireResult(Future.successful(true))
      releasePromise.success(true)
      // Allow ReleaseLeaseResult to be processed before ticking
      awaitAssert {
        tick()
        testLease.probe.expectMsgType[TestLease.AcquireReq](200.millis)
      }
      expectDownCalled(memberC)
      stop()
    }

    "not down healthy cluster on DownAllNodes or spam warnings on KeepMajority when a reachable member is manually downed" in {
      new SetupDownAllNodes(stableAfter = Duration.Zero, memberA.uniqueAddress) {
        memberUp(memberA, memberB, memberC)
        leader(memberA)
        a ! MemberDowned(downed(memberB))
        tick()
        expectNoDecision(200.millis)
        stop()
      }

      new SetupKeepMajority(
        stableAfter = Duration.Zero,
        memberA.uniqueAddress,
        role = None,
        tickInterval = 100.seconds) {
        memberUp(memberA, memberB, memberC)
        leader(memberA)
        EventFilter.warning(pattern = "SBR took decision", occurrences = 0).intercept {
          a ! MemberDowned(downed(memberB))
          tick()
          tick()
          expectNoDecision(200.millis)
        }
        stop()
      }
    }

    "reset stableDeadline when ReachabilityChanged reports self as unreachable by a peer" in {
      val actorRef = TestActorRef(
        new DowningTestActor(
          stableAfter = 10.seconds,
          new KeepMajority(selfDc, role = None, memberA.uniqueAddress),
          testActor,
          memberA.uniqueAddress,
          selfDc,
          downAllWhenUnstable = Duration.Zero,
          tick = 100.seconds))
      try {
        List(memberA, memberB, memberC, memberD).foreach(m => actorRef ! MemberUp(m))
        actorRef ! LeaderChanged(Some(memberA.address))
        actorRef ! UnreachableMember(memberC)
        actorRef ! ReachabilityChanged(createReachability(List(memberA -> memberC)))

        // Simulate stable-after just expiring for the existing A -> C observation
        actorRef.underlyingActor.stableDeadline = Deadline.now - 1.second

        // Now B reports self (A) unreachable via ReachabilityChanged (suppressed from UnreachableMember)
        actorRef ! ReachabilityChanged(createReachability(List(memberA -> memberC, memberB -> memberA)))

        // stableDeadline must have been reset; immediate tick must NOT bypass stable-after
        actorRef.underlyingActor.stableDeadline.hasTimeLeft() should ===(true)
        actorRef ! SplitBrainResolver.Tick
        expectNoMessage(200.millis)
      } finally {
        system.stop(actorRef)
      }
    }

    "not deadlock in 2-node {A(Up), B(Joining)} cluster on one-way B -> self unreachability" in new SetupKeepMajority(
      stableAfter = Duration.Zero,
      memberA.uniqueAddress,
      role = None,
      tickInterval = 100.seconds) {
      val bJoining = joining(memberB)
      memberUp(memberA)
      a ! MemberJoined(bJoining)
      leader(memberA)
      a ! SeenChanged(convergence = false, Set(memberA.address))
      a ! ReachabilityChanged(createReachability(List(bJoining -> memberA)))
      tick()
      expectDownCalled(memberA, bJoining)
      stop()
    }

    "not down healthy leader or peers due to stale reachability observed by an already Downed member" in {
      // Case 1: Downed observer B had reported B -> self(A)
      new SetupKeepMajority(
        stableAfter = Duration.Zero,
        memberA.uniqueAddress,
        role = None,
        tickInterval = 100.seconds) {
        memberUp(memberA, memberB, memberC)
        leader(memberA)
        a ! SeenChanged(convergence = false, Set(memberA.address))
        a ! ReachabilityChanged(createReachability(List(memberB -> memberA)))

        // Operator downs faulty memberB; its stale B -> A observation must be stripped
        a ! MemberDowned(downed(memberB))
        EventFilter.warning(pattern = "SBR took decision", occurrences = 0).intercept {
          tick()
          tick()
          expectNoDecision(200.millis)
        }
        stop()
      }

      // Case 2: Downed observer B had reported B -> C and B -> D before MemberDowned(B)
      new SetupKeepMajority(
        stableAfter = Duration.Zero,
        memberA.uniqueAddress,
        role = None,
        tickInterval = 100.seconds) {
        memberUp(memberA, memberB, memberC, memberD)
        leader(memberA)
        unreachable(memberC, memberD)
        a ! ReachabilityChanged(createReachability(List(memberB -> memberC, memberB -> memberD)))

        a ! MemberDowned(downed(memberB))
        EventFilter.warning(pattern = "SBR took decision", occurrences = 0).intercept {
          tick()
          tick()
          expectNoDecision(200.millis)
        }
        stop()
      }

      // Case 3: InitialStateAsEvents replay ordering (MemberDowned(B) -> UnreachableMember(C, D) -> ReachabilityChanged)
      new SetupKeepMajority(
        stableAfter = Duration.Zero,
        memberA.uniqueAddress,
        role = None,
        tickInterval = 100.seconds) {
        memberUp(memberA, memberC, memberD)
        a ! MemberDowned(downed(memberB))
        leader(memberA)
        unreachable(memberC, memberD)
        a ! ReachabilityChanged(createReachability(List(memberB -> memberC, memberB -> memberD)))

        EventFilter.warning(pattern = "SBR took decision", occurrences = 0).intercept {
          tick()
          tick()
          expectNoDecision(200.millis)
        }
        stop()
      }

      // Case 4: Multi-observer {A -> C, B -> C}: downing B must NOT clear C because live observer A still observes C
      new SetupKeepMajority(
        stableAfter = Duration.Zero,
        memberA.uniqueAddress,
        role = None,
        tickInterval = 100.seconds) {
        memberUp(memberA, memberB, memberC, memberD)
        leader(memberA)
        unreachable(memberC)
        a ! ReachabilityChanged(createReachability(List(memberA -> memberC, memberB -> memberC)))

        a ! MemberDowned(downed(memberB))
        tick()
        expectDownCalled(memberC)
        stop()
      }

      // Case 5: Downed observer B masks UnreachableMember(C) when A subsequently observes A -> C;
      // ReachabilityChanged({B -> C, A -> C}) must restore C into _unreachable and reset stableDeadline
      val maskedActor = TestActorRef(
        new DowningTestActor(
          stableAfter = 10.seconds,
          new KeepMajority(selfDc, role = None, memberA.uniqueAddress),
          testActor,
          memberA.uniqueAddress,
          selfDc,
          downAllWhenUnstable = Duration.Zero,
          tick = 100.seconds))
      try {
        List(memberA, memberB, memberC, memberD).foreach(m => maskedActor ! MemberUp(m))
        maskedActor ! LeaderChanged(Some(memberA.address))
        maskedActor ! UnreachableMember(memberC)
        maskedActor ! ReachabilityChanged(createReachability(List(memberB -> memberC)))
        maskedActor ! MemberDowned(downed(memberB))
        maskedActor.underlyingActor.strategy.unreachable should ===(Set.empty[UniqueAddress])

        // Simulate stableDeadline already expired during healthy period
        maskedActor.underlyingActor.stableDeadline = Deadline.now - 1.second

        // Now C actually fails and A marks A -> C; ClusterEvent suppresses UnreachableMember(C) due to B -> C
        maskedActor ! ReachabilityChanged(createReachability(List(memberB -> memberC, memberA -> memberC)))
        maskedActor.underlyingActor.strategy.unreachable should ===(Set(memberC.uniqueAddress))
        // stableDeadline must be reset (no immediate down bypassing stable-after)
        maskedActor.underlyingActor.stableDeadline.hasTimeLeft() should ===(true)
        maskedActor ! SplitBrainResolver.Tick
        expectNoMessage(200.millis)

        // Once stable-after expires, C is properly downed
        maskedActor.underlyingActor.stableDeadline = Deadline.now - 1.second
        maskedActor ! SplitBrainResolver.Tick
        expectMsg(DownCalled(memberC.address))
      } finally {
        system.stop(maskedActor)
      }

      // Case 6: Downed observer B masks ReachableMember(C) when A -> C heals while A -> D remains;
      // ReachabilityChanged({B -> C, A -> D}) must remove C from _unreachable and reset stableDeadline
      val healMaskedActor = TestActorRef(
        new DowningTestActor(
          stableAfter = 10.seconds,
          new KeepMajority(selfDc, role = None, memberA.uniqueAddress),
          testActor,
          memberA.uniqueAddress,
          selfDc,
          downAllWhenUnstable = Duration.Zero,
          tick = 100.seconds))
      try {
        List(memberA, memberB, memberC, memberD).foreach(m => healMaskedActor ! MemberUp(m))
        healMaskedActor ! LeaderChanged(Some(memberA.address))
        healMaskedActor ! UnreachableMember(memberC)
        healMaskedActor ! UnreachableMember(memberD)
        healMaskedActor ! ReachabilityChanged(
          createReachability(List(memberB -> memberC, memberA -> memberC, memberA -> memberD)))
        healMaskedActor ! MemberDowned(downed(memberB))
        healMaskedActor.underlyingActor.stableDeadline = Deadline.now - 1.second

        // A -> C heals, leaving only B(Down) -> C and A -> D (ClusterEvent suppresses ReachableMember(C))
        healMaskedActor ! ReachabilityChanged(createReachability(List(memberB -> memberC, memberA -> memberD)))
        healMaskedActor.underlyingActor.strategy.unreachable should ===(Set(memberD.uniqueAddress))
        healMaskedActor.underlyingActor.stableDeadline.hasTimeLeft() should ===(true)
        healMaskedActor ! SplitBrainResolver.Tick
        expectNoMessage(200.millis)

        healMaskedActor.underlyingActor.stableDeadline = Deadline.now - 1.second
        healMaskedActor ! SplitBrainResolver.Tick
        expectMsg(DownCalled(memberD.address))
      } finally {
        system.stop(healMaskedActor)
      }

      // Case 7: Removing an Exiting observer B that observed self(A) or peer(C) masked by Downed E
      // must reset stableDeadline instead of bypassing stable-after
      val removeObserverActor = TestActorRef(
        new DowningTestActor(
          stableAfter = 10.seconds,
          new KeepMajority(selfDc, role = None, memberA.uniqueAddress),
          testActor,
          memberA.uniqueAddress,
          selfDc,
          downAllWhenUnstable = Duration.Zero,
          tick = 100.seconds))
      try {
        val bExiting = exiting(memberB)
        val eDown = downed(memberE)
        List(memberA, memberB, memberC, memberD, memberE).foreach(m => removeObserverActor ! MemberUp(m))
        removeObserverActor ! MemberExited(bExiting)
        removeObserverActor ! MemberDowned(eDown)
        removeObserverActor ! LeaderChanged(Some(memberA.address))
        removeObserverActor ! UnreachableMember(memberC)
        removeObserverActor ! UnreachableMember(memberD)
        removeObserverActor ! ReachabilityChanged(
          createReachability(List(bExiting -> memberC, eDown -> memberC, memberA -> memberD)))
        removeObserverActor.underlyingActor.stableDeadline = Deadline.now - 1.second

        // Remove B: B -> C is cleared, E(Down) -> C masks ReachableMember(C), effective unreachable shrinks to {D}
        removeObserverActor ! MemberRemoved(bExiting.copy(status = MemberStatus.Removed), MemberStatus.Exiting)
        removeObserverActor ! ReachabilityChanged(createReachability(List(eDown -> memberC, memberA -> memberD)))
        removeObserverActor.underlyingActor.strategy.unreachable should ===(Set(memberD.uniqueAddress))
        removeObserverActor.underlyingActor.stableDeadline.hasTimeLeft() should ===(true)
        removeObserverActor ! SplitBrainResolver.Tick
        expectNoMessage(200.millis)
      } finally {
        system.stop(removeObserverActor)
      }
    }

    "not spam empty DownIndirectlyConnected decisions or trigger DownAll when only Down/Exiting nodes are indirectly connected" in {
      // Case 1: Exiting indirect pair (hasIndirectlyConnected == true, hasDownableIndirectlyConnected == false)
      val exitingActor = TestActorRef(
        new DowningTestActor(
          stableAfter = 10.millis,
          new KeepMajority(selfDc, role = None, memberA.uniqueAddress),
          testActor,
          memberA.uniqueAddress,
          selfDc,
          downAllWhenUnstable = 50.millis,
          tick = 100.seconds))
      try {
        List(memberA, memberB, memberC, memberD).foreach(m => exitingActor ! MemberUp(m))
        exitingActor ! LeaderChanged(Some(memberA.address))
        exitingActor ! UnreachableMember(memberB)
        exitingActor ! UnreachableMember(memberC)
        exitingActor ! ReachabilityChanged(createReachability(List(memberB -> memberC, memberC -> memberB)))

        exitingActor ! MemberExited(exiting(memberB))
        exitingActor ! MemberExited(exiting(memberC))

        exitingActor.underlyingActor.strategy.hasIndirectlyConnected should ===(true)
        exitingActor.underlyingActor.strategy.hasDownableIndirectlyConnected should ===(false)

        val instabilityDeadline = Deadline.now + 70.millis
        awaitAssert(
          {
            instabilityDeadline.isOverdue() should ===(true)
            exitingActor.underlyingActor.stableDeadline.isOverdue() should ===(true)
          },
          max = 2.seconds)

        EventFilter.warning(pattern = "SBR took decision|SBR detected instability", occurrences = 0).intercept {
          exitingActor ! SplitBrainResolver.Tick
          exitingActor ! SplitBrainResolver.Tick
          expectNoMessage(200.millis)
        }
      } finally {
        system.stop(exitingActor)
      }

      // Case 2: Downed indirect pair awaiting down-removal-margin
      val downedActor = TestActorRef(
        new DowningTestActor(
          stableAfter = 10.millis,
          new KeepMajority(selfDc, role = None, memberA.uniqueAddress),
          testActor,
          memberA.uniqueAddress,
          selfDc,
          downAllWhenUnstable = 50.millis,
          tick = 100.seconds))
      try {
        List(memberA, memberB, memberC, memberD).foreach(m => downedActor ! MemberUp(m))
        downedActor ! LeaderChanged(Some(memberA.address))
        downedActor ! UnreachableMember(memberB)
        downedActor ! UnreachableMember(memberC)
        downedActor ! ReachabilityChanged(createReachability(List(memberB -> memberC, memberC -> memberB)))

        downedActor ! MemberDowned(downed(memberB))
        downedActor ! MemberDowned(downed(memberC))

        val instabilityDeadline = Deadline.now + 70.millis
        awaitAssert(
          {
            instabilityDeadline.isOverdue() should ===(true)
            downedActor.underlyingActor.stableDeadline.isOverdue() should ===(true)
          },
          max = 2.seconds)

        EventFilter.warning(pattern = "SBR took decision|SBR detected instability", occurrences = 0).intercept {
          downedActor ! SplitBrainResolver.Tick
          downedActor ! SplitBrainResolver.Tick
          expectNoMessage(200.millis)
        }
      } finally {
        system.stop(downedActor)
      }
    }

    "not skip minority acquire delay or emit empty DownIndirectlyConnected when only Exiting nodes are indirectly connected" in {
      // Path A: LeaseMajority minority keeps acquireLeaseDelayForMinority when only Exiting nodes D <-> E are indirect
      val lm = new LeaseMajority(
        selfDc,
        role = None,
        new TestLease(testLeaseSettings, extSystem),
        acquireLeaseDelayForMinority = 2.seconds,
        releaseAfter = 40.seconds,
        selfUniqueAddress = memberA.uniqueAddress)
      val dExiting = exiting(memberD)
      val eExiting = exiting(memberE)
      List(memberA, memberB, memberC, dExiting, eExiting).foreach(lm.add)
      lm.addUnreachable(memberB)
      lm.addUnreachable(memberC)
      lm.addUnreachable(dExiting)
      lm.addUnreachable(eExiting)
      lm.setReachability(
        createReachability(
          List(memberA -> memberB, memberA -> memberC, dExiting -> eExiting, eExiting -> dExiting)))
      lm.hasIndirectlyConnected should ===(true)
      lm.hasDownableIndirectlyConnected should ===(false)
      lm.decide() should ===(AcquireLeaseAndDownUnreachable(2.seconds))

      // Path B: KeepMajority downs unreachable Up node F cleanly when only Exiting node E is indirectly connected
      val km = new KeepMajority(selfDc, role = None, selfUniqueAddress = memberA.uniqueAddress)
      List(memberA, memberB, memberC, eExiting, memberF).foreach(km.add)
      km.addUnreachable(eExiting)
      km.addUnreachable(memberF)
      km.setSeenBy(Set(memberA.address, memberB.address, memberC.address))
      km.setReachability(createReachability(List(memberA -> eExiting, eExiting -> memberF)))
      km.hasIndirectlyConnected should ===(true)
      km.hasDownableIndirectlyConnected should ===(false)
      km.decide() should ===(DownUnreachable)
      km.nodesToDown(DownUnreachable) should ===(Set(memberF.uniqueAddress))
    }

    "release an inherited LeaseMajority lease after restart on a healthy cluster" in {
      val sharedLease = new TestLease(testLeaseSettings, extSystem)
      // Simulate process-local singleton Lease already held before SBR actor restart
      sharedLease.setNextCheckLeaseResult(true)
      sharedLease.setNextReleaseResult(Future.successful(true))
      new SetupLeaseMajority(
        stableAfter = Duration.Zero,
        memberA.uniqueAddress,
        role = None,
        sharedLease,
        tickInterval = 100.seconds,
        releaseAfter = Duration.Zero) {
        memberUp(memberA, memberB, memberC)
        leader(memberA)
        awaitAssert {
          tick()
          sharedLease.probe.expectMsgType[TestLease.ReleaseReq](200.millis)
        }
        expectNoDecision(200.millis)
        stop()
      }
    }

    "log warning on StaticQuorum when Joining or WeaklyUp member pushes cluster size above quorum-size * 2 - 1" in
    new SetupStaticQuorum(
      stableAfter = Duration.Zero,
      memberA.uniqueAddress,
      size = 2,
      role = None) {
      memberUp(memberA, memberB, memberC)
      EventFilter.warning(pattern = "cluster size is \\[4\\].*not add more than \\[3\\]", occurrences = 1).intercept {
        a ! MemberJoined(joining(memberD))
      }
      EventFilter.warning(pattern = "cluster size is \\[4\\].*not add more than \\[3\\]", occurrences = 1).intercept {
        a ! MemberWeaklyUp(joining(memberD).copy(status = MemberStatus.WeaklyUp))
      }
      stop()
    }

  }

  "Split Brain Resolver downing provider" must {

    "be loadable through the cluster extension" in {
      Cluster(system).downingProvider shouldBe a[SplitBrainResolverProvider]
    }

    "create a fresh DowningStrategy instance on actor restart" in {
      val props = Cluster(system).downingProvider.downingActorProps.get
      val ref1 = TestActorRef[SplitBrainResolver](props)
      val ref2 = TestActorRef[SplitBrainResolver](props)
      try {
        val s1 = ref1.underlyingActor.strategy
        val s2 = ref2.underlyingActor.strategy
        (s1 ne s2) should ===(true)

        s1.addUnreachable(memberB)
        s2.unreachable should ===(Set.empty[UniqueAddress])
      } finally {
        system.stop(ref1)
        system.stop(ref2)
      }
    }
  }

}
