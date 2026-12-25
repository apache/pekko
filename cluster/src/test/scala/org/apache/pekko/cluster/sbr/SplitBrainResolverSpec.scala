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
import pekko.cluster.ClusterEvent.CurrentClusterState
import pekko.cluster.ClusterEvent.LeaderChanged
import pekko.cluster.ClusterEvent.MemberDowned
import pekko.cluster.ClusterEvent.MemberExited
import pekko.cluster.ClusterEvent.MemberJoined
import pekko.cluster.ClusterEvent.MemberLeft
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
import pekko.testkit.{ PekkoSpec, TestDuration }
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
        side2 = Set(memberD, memberE, joining(memberF))
      }
      import setup._
      // Joining not counted
      strategy(side1).decide() should ===(DownReachable)
      strategy(side2).decide() should ===(DownReachable)

      // if C becomes Up
      side1 = Set(memberA, memberB, memberC)
      strategy(side1).decide() should ===(DownUnreachable)
      strategy(side2).decide() should ===(DownReachable)

      // if F becomes Up, C still Joining
      side1 = Set(memberA, memberB, joining(memberC))
      side2 = Set(memberD, memberE, memberF)
      strategy(side1).decide() should ===(DownReachable)
      strategy(side2).decide() should ===(DownUnreachable)

      // if both C and F become Up, too many
      side1 = Set(memberA, memberB, memberC)
      side2 = Set(memberD, memberE, memberF)
      strategy(side1).decide() should ===(DownAll)
      strategy(side2).decide() should ===(DownAll)
    }

    "not down healthy cluster when a node crashes while a reachable replacement is joining" in {
      // quorum-size = 3: 5 Up nodes, 1 crashed (memberE), 1 reachable replacement Joining (memberF)
      val setup5 = new Setup2(size = 3, role = None) {
        side1 = Set(memberA, memberB, memberC, memberD, joining(memberF))
        side2 = Set(memberE)
      }
      setup5.strategy(setup5.side1).decide() should ===(DownUnreachable)
      setup5.strategy(setup5.side1).nodesToDown() should ===(Set(memberE.uniqueAddress))

      // Same with reachable WeaklyUp replacement
      val setup5WeaklyUp = new Setup2(size = 3, role = None) {
        side1 = Set(memberA, memberB, memberC, memberD, joining(memberF).copy(status = MemberStatus.WeaklyUp))
        side2 = Set(memberE)
      }
      setup5WeaklyUp.strategy(setup5WeaklyUp.side1).decide() should ===(DownUnreachable)
      setup5WeaklyUp.strategy(setup5WeaklyUp.side1).nodesToDown() should ===(Set(memberE.uniqueAddress))

      // quorum-size = 2: 3 Up nodes, 1 crashed (memberC), 1 reachable replacement Joining (memberD)
      val setup3 = new Setup2(size = 2, role = None) {
        side1 = Set(memberA, memberB, joining(memberD))
        side2 = Set(memberC)
      }
      setup3.strategy(setup3.side1).decide() should ===(DownUnreachable)
      setup3.strategy(setup3.side1).nodesToDown() should ===(Set(memberC.uniqueAddress))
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

      // On S1={A(Up), B(Leaving)}, B is still Leaving and D is still Joining.
      // Because reachable without Leaving/Exiting is below quorumSize while unreachable including Joining
      // reaches quorumSize, StaticQuorum must return DownAll to prevent split-brain.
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
      // Dropping interior edge n3 -> n11 while preserving unseen n11 in _unreachable lets minority S1 down itself cleanly.
      val kmAcyclic = buildStrategy(new KeepMajority(selfDc, role = None, n1.uniqueAddress), List(n11 -> n10))
      val downedAcyclic = kmAcyclic.nodesToDown()
      s1.map(_.uniqueAddress).toSet.subsetOf(downedAcyclic) should ===(true)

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

      // Case 5: Acyclic intra-S1 indirect edges (n4 -> n2 -> n3, all in seenBy) + cross-partition n3 -> n11 + n10 <-> n11.
      val kmAcyclicS1 = new KeepMajority(selfDc, role = None, n1.uniqueAddress)
      nodes.foreach(kmAcyclicS1.add)
      kmAcyclicS1.setSeenBy(s1.map(_.address).toSet)
      val n4 = nodes(3)
      val acyclicS1Edges =
        s2.take(5).map(target => n1 -> target).toList ++
        List(n4 -> n2, n2 -> n3, n3 -> n11, n10 -> n11, n11 -> n10)
      val rAcyclicS1 = createReachability(acyclicS1Edges)
      kmAcyclicS1.setReachability(rAcyclicS1)
      rAcyclicS1.allUnreachableOrTerminated.foreach { ua =>
        nodes.find(_.uniqueAddress == ua).foreach(kmAcyclicS1.addUnreachable)
      }
      s1.map(_.uniqueAddress).toSet.subsetOf(kmAcyclicS1.nodesToDown()) should ===(true)
    }

    "resolve sparse acyclic indirect connectivity chains without falling back to DownAll" in {
      // 12-node cluster with sparse acyclic chain n1 -> n2 -> n3 -> n4 where n2, n3, n4 have not seen current gossip.
      val nodes = (1 to 12).map { i =>
        new Member(
          UniqueAddress(addressA.copy(host = Some(f"acyclic-$i%02d")), 0L),
          upNumber = i,
          MemberStatus.Up,
          Set(ClusterSettings.DcRolePrefix + selfDc),
          pekko.util.Version.Zero)
      }
      val km = new KeepMajority(selfDc, role = None, nodes.head.uniqueAddress)
      nodes.foreach(km.add)
      km.setSeenBy((nodes.head +: nodes.drop(4)).map(_.address).toSet)
      val chainEdges = List(nodes(0) -> nodes(1), nodes(1) -> nodes(2), nodes(2) -> nodes(3))
      val r = createReachability(chainEdges)
      km.setReachability(r)
      r.allUnreachableOrTerminated.foreach { ua =>
        nodes.find(_.uniqueAddress == ua).foreach(km.addUnreachable)
      }
      km.decide() should ===(DownIndirectlyConnected)
      km.nodesToDown() should ===(Set(nodes(1).uniqueAddress, nodes(2).uniqueAddress, nodes(3).uniqueAddress))

      // Longer 5-node chain n1 -> n2 -> n3 -> n4 -> n5 should also down only n2..n5 without DownAll fallback.
      val km5 = new KeepMajority(selfDc, role = None, nodes.head.uniqueAddress)
      nodes.foreach(km5.add)
      km5.setSeenBy((nodes.head +: nodes.drop(5)).map(_.address).toSet)
      val chain5Edges = List(
        nodes(0) -> nodes(1),
        nodes(1) -> nodes(2),
        nodes(2) -> nodes(3),
        nodes(3) -> nodes(4))
      val r5 = createReachability(chain5Edges)
      km5.setReachability(r5)
      r5.allUnreachableOrTerminated.foreach { ua =>
        nodes.find(_.uniqueAddress == ua).foreach(km5.addUnreachable)
      }
      km5.decide() should ===(DownIndirectlyConnected)
      km5.nodesToDown() should ===(
        Set(nodes(1).uniqueAddress, nodes(2).uniqueAddress, nodes(3).uniqueAddress, nodes(4).uniqueAddress))

      // Mixed 2-node cycle connected to an acyclic indirect chain + crashed node:
      // memberA <-> memberB -> memberC -> memberD, memberE -> memberD (self = memberE, healthy {E, F, G}).
      // Must down only {A, B, C, D} without throwing IllegalStateException (double DownIndirectlyConnected -> DownAll).
      val kmMixed = new KeepMajority(selfDc, role = None, memberE.uniqueAddress)
      List(memberA, memberB, memberC, memberD, memberE, memberF, memberG).foreach(kmMixed.add)
      List(memberA, memberB, memberC, memberD).foreach(kmMixed.addUnreachable)
      kmMixed.setReachability(
        createReachability(
          List(
            memberA -> memberB,
            memberB -> memberA,
            memberB -> memberC,
            memberC -> memberD,
            memberE -> memberD)))
      kmMixed.setSeenBy(Set(memberA, memberE, memberF, memberG).map(_.address))
      kmMixed.decide() should ===(DownIndirectlyConnected)
      kmMixed.nodesToDown() should ===(
        Set(memberA.uniqueAddress, memberB.uniqueAddress, memberC.uniqueAddress, memberD.uniqueAddress))

      // Unseen remote cycle with an asymmetric unreachability record targeting selfUniqueAddress:
      // {A(self, lowest), B, C} vs {D, E, F} with D <-> E, E -> A(self), B -> F, unreachable = {D, E, F}.
      // E -> A(self) surviving filterRecords must NOT inject selfUniqueAddress into _unreachable during secondary
      // decision (which would either down self or flip 3-vs-3 tie-break into 4-vs-2 DownReachable against {B, C}).
      for (seen <- List(Set.empty[Address], Set(memberB.address, memberC.address))) {
        val kmSelfTarget = new KeepMajority(selfDc, role = None, memberA.uniqueAddress)
        List(memberA, memberB, memberC, memberD, memberE, memberF).foreach(kmSelfTarget.add)
        List(memberD, memberE, memberF).foreach(kmSelfTarget.addUnreachable)
        kmSelfTarget.setReachability(
          createReachability(
            List(
              memberD -> memberE,
              memberE -> memberD,
              memberE -> memberA,
              memberB -> memberF)))
        kmSelfTarget.setSeenBy(seen)
        kmSelfTarget.decide() should ===(DownIndirectlyConnected)
        kmSelfTarget.nodesToDown() should ===(
          Set(memberD.uniqueAddress, memberE.uniqueAddress, memberF.uniqueAddress))
      }
    }

    "keep subjects unreachable when their sole observer is downed during a partition until ReachableMember arrives" in {
      // 11-node cluster: S1 = n1..n5 (minority, 5) | S2 = n6..n11 (majority, 6), n3 is sole observer of n11 on S1.
      // Downing n3 on S1 must NOT count n11 as reachable (otherwise S1 sees 5 vs 5, wins tie-break, and split-brains).
      val nodes = (1 to 11).map { i =>
        new Member(
          UniqueAddress(addressA.copy(host = Some(f"down-obs-$i%02d")), 0L),
          upNumber = i,
          MemberStatus.Up,
          Set(ClusterSettings.DcRolePrefix + selfDc),
          pekko.util.Version.Zero)
      }
      val s1 = nodes.take(5)
      val s2 = nodes.drop(5)
      val n1 = nodes(0)
      val n2 = nodes(1)
      val n3 = nodes(2)
      val n4 = nodes(3)
      val n10 = nodes(9)
      val n11 = nodes(10)

      // Case 1: Clean partition, n3 is downed on S1 -> S1 must still see 4 vs 6 and decide DownReachable
      val km = new KeepMajority(selfDc, role = None, n1.uniqueAddress)
      nodes.foreach(km.add)
      km.setSeenBy(s1.map(_.address).toSet)
      val edges = s2.take(5).map(target => n1 -> target).toList :+ (n3 -> n11)
      val r = createReachability(edges)
      km.setReachability(r)
      s2.foreach(km.addUnreachable)

      km.add(downed(n3))
      km.unreachable should contain(n11.uniqueAddress)
      km.decide() should ===(DownReachable)
      km.nodesToDown() should ===(s1.filterNot(_ == n3).map(_.uniqueAddress).toSet)

      // Subsequent ReachabilityChanged retaining n3(Down) -> n11 must still keep n11 unreachable
      km.setReachability(r)
      km.unreachable should contain(n11.uniqueAddress)
      km.decide() should ===(DownReachable)

      // Positive ReachableMember evidence removes n11 from unreachable
      km.addReachable(n11)
      km.unreachable should not contain n11.uniqueAddress

      // Case 2: Combined with indirect connectivity (n2 <-> n4 on S1 and n10 <-> n11 on S2) while n3 is Down ->
      // additionalNodesToDownWhenIndirectlyConnected must STILL keep n11 unreachable so S1 downs itself (no split-brain)
      val kmIndirect = new KeepMajority(selfDc, role = None, n1.uniqueAddress)
      nodes.foreach(kmIndirect.add)
      kmIndirect.setSeenBy(s1.filterNot(_ == n3).map(_.address).toSet)
      val indirectEdges =
        s2.take(5).map(target => n1 -> target).toList ++
        List(n3 -> n11, n2 -> n4, n4 -> n2, n10 -> n11, n11 -> n10)
      val rIndirect = createReachability(indirectEdges)
      kmIndirect.setReachability(rIndirect)
      (s2 ++ Seq(n2, n4)).foreach(kmIndirect.addUnreachable)
      kmIndirect.add(downed(n3))
      val downedIndirect = kmIndirect.nodesToDown()
      s1.filterNot(_ == n3).map(_.uniqueAddress).toSet.subsetOf(downedIndirect) should ===(true)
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
        testLease.probe.expectMsgType[TestLease.AcquireReq](1.second.dilated)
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

    "not down healthy leader due to stale self-unreachability observed by an already Downed member while preserving peer unreachability until ReachableMember" in {
      // Case 1: Downed observer B had reported B -> self(A); stripping Down observers from _reachability
      // prevents healthy leader A from being dragged into indirectlyConnected and downing itself.
      new SetupKeepMajority(
        stableAfter = Duration.Zero,
        memberA.uniqueAddress,
        role = None,
        tickInterval = 100.seconds) {
        memberUp(memberA, memberB, memberC)
        leader(memberA)
        a ! SeenChanged(convergence = false, Set(memberA.address))
        a ! ReachabilityChanged(createReachability(List(memberB -> memberA)))

        // Operator downs faulty memberB; its stale B -> A observation must be stripped from _reachability
        a ! MemberDowned(downed(memberB))
        EventFilter.warning(pattern = "SBR took decision", occurrences = 0).intercept {
          tick()
          tick()
          expectNoDecision(200.millis)
        }
        stop()
      }

      // Case 2: Downed observer B had reported B -> C; downing B alone does NOT clear C from _unreachable
      // until positive ReachableMember(C) arrives (preventing split-brain when B was the sole observer).
      new SetupKeepMajority(
        stableAfter = Duration.Zero,
        memberA.uniqueAddress,
        role = None,
        tickInterval = 100.seconds) {
        memberUp(memberA, memberB, memberC, memberD)
        leader(memberA)
        unreachable(memberC)
        a ! ReachabilityChanged(createReachability(List(memberB -> memberC)))

        a ! MemberDowned(downed(memberB))
        a ! ReachableMember(memberC)
        EventFilter.warning(pattern = "SBR took decision", occurrences = 0).intercept {
          tick()
          tick()
          expectNoDecision(200.millis)
        }
        stop()
      }

      // Case 3: Multi-observer {A -> C, B -> C}: downing B keeps C unreachable and downs C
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

      // Case 4: Removing an observer B that observed self(A) resets stableDeadline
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
        List(memberA, memberB, memberC, memberD).foreach(m => removeObserverActor ! MemberUp(m))
        removeObserverActor ! MemberExited(bExiting)
        removeObserverActor ! LeaderChanged(Some(memberA.address))
        removeObserverActor ! ReachabilityChanged(createReachability(List(bExiting -> memberA)))
        removeObserverActor.underlyingActor.stableDeadline = Deadline.now - 1.second

        removeObserverActor ! MemberRemoved(bExiting.copy(status = MemberStatus.Removed), MemberStatus.Exiting)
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
          sharedLease.probe.expectMsgType[TestLease.ReleaseReq](1.second.dilated)
        }
        expectNoDecision(200.millis)
        stop()
      }
    }

    "wait for initial cluster state and keep inherited LeaseMajority lease until Down members are removed after restart" in {
      // Case 1: Downed member C is still in cluster after restart -> lease must NOT be released until C is removed
      val sharedLease = new TestLease(testLeaseSettings, extSystem)
      sharedLease.setNextCheckLeaseResult(true)
      sharedLease.setNextReleaseResult(Future.successful(true))
      new SetupLeaseMajority(
        stableAfter = Duration.Zero,
        memberA.uniqueAddress,
        role = None,
        sharedLease,
        tickInterval = 100.seconds,
        releaseAfter = Duration.Zero) {
        memberUp(memberA, memberB)
        a ! MemberDowned(downed(memberC))
        unreachable(downed(memberC))
        leader(memberA)

        // Even with releaseAfter = Duration.Zero, lease must stay held while memberC is still Down
        tick()
        tick()
        sharedLease.probe.expectNoMessage(200.millis)

        // Once memberC is removed, lease is released after releaseAfter elapses
        remove(downed(memberC))
        awaitAssert {
          tick()
          sharedLease.probe.expectMsgType[TestLease.ReleaseReq](1.second.dilated)
        }
        stop()
      }

      // Case 2: Waiting for CurrentClusterState barrier (mirrors SplitBrainResolver.preStart):
      // Tick arriving between MemberUp(self) and MemberDowned(C) must NOT prematurely schedule release
      val barrierLease = new TestLease(testLeaseSettings, extSystem)
      barrierLease.setNextCheckLeaseResult(true)
      barrierLease.setNextReleaseResult(Future.successful(true))
      val actorRef = TestActorRef(
        new DowningTestActor(
          stableAfter = Duration.Zero,
          new LeaseMajority(
            selfDc,
            role = None,
            barrierLease,
            acquireLeaseDelayForMinority = 20.millis,
            releaseAfter = Duration.Zero,
            memberA.uniqueAddress),
          testActor,
          memberA.uniqueAddress,
          selfDc,
          downAllWhenUnstable = Duration.Zero,
          tick = 100.seconds))
      try {
        actorRef.underlyingActor.hasInheritedLeasePending should ===(true)
        actorRef.underlyingActor.requestInitialClusterStateForInheritedLease()

        // InitialStateAsEvents sends MemberUp(self) before MemberDowned(C)
        actorRef ! MemberUp(memberA)
        actorRef ! SplitBrainResolver.Tick
        barrierLease.probe.expectNoMessage(200.millis)

        actorRef ! MemberDowned(downed(memberC))
        actorRef ! UnreachableMember(downed(memberC))
        actorRef ! LeaderChanged(Some(memberA.address))
        actorRef ! CurrentClusterState()

        // Initial state barrier received with C still Down -> WhenMembersRemoved(Set(C)), still must NOT release
        actorRef ! SplitBrainResolver.Tick
        barrierLease.probe.expectNoMessage(200.millis)

        // Removing C transitions to WhenTimeElapsed and releases the lease
        actorRef ! MemberRemoved(downed(memberC).copy(status = MemberStatus.Removed), MemberStatus.Down)
        awaitAssert {
          actorRef ! SplitBrainResolver.Tick
          barrierLease.probe.expectMsgType[TestLease.ReleaseReq](1.second.dilated)
        }
      } finally {
        system.stop(actorRef)
      }
    }

    "time out a hung lease release so later lease decisions are not blocked and ignore stale release completion" in {
      val shortOpTimeoutSettings = new LeaseSettings(
        "pekko-sbr",
        "test",
        new TimeoutSettings(1.second, 2.minutes, 100.millis),
        ConfigFactory.empty)
      val hungLease = new TestLease(shortOpTimeoutSettings, extSystem)
      new SetupLeaseMajority(
        stableAfter = Duration.Zero,
        memberA.uniqueAddress,
        role = None,
        hungLease,
        tickInterval = 100.seconds,
        releaseAfter = Duration.Zero) {
        memberUp(memberA, memberB, memberC, memberD)
        leader(memberA)
        unreachable(memberB)
        hungLease.setNextAcquireResult(Future.successful(true))
        tick()
        hungLease.probe.expectMsgType[TestLease.AcquireReq]
        expectDownCalled(memberB)

        hungLease.setNextCheckLeaseResult(true)
        remove(memberB)

        // Start a hung release() that never completes before operationTimeout (100ms)
        val hungReleasePromise = scala.concurrent.Promise[Boolean]()
        hungLease.setNextReleaseResult(hungReleasePromise.future)
        tick()
        hungLease.probe.expectMsgType[TestLease.ReleaseReq]

        // New incident arrives while release is hung; after operationTimeout fires, SBR unblocks
        // and explicitly calls acquire() instead of trusting stale checkLease() == true
        unreachable(memberC)
        hungLease.setNextAcquireResult(Future.successful(true))
        awaitAssert(
          {
            tick()
            hungLease.probe.expectMsgType[TestLease.AcquireReq](500.millis)
          },
          max = 10.seconds)
        expectDownCalled(memberC)
        a ! MemberDowned(downed(memberC))

        // Late completion of the stale hung release must NOT release or clear releaseLeaseCondition while C is still present
        hungReleasePromise.success(true)
        tick()
        hungLease.probe.expectNoMessage(200.millis)

        // Only after C is removed does SBR issue a fresh release
        hungLease.setNextReleaseResult(Future.successful(true))
        remove(memberC)
        awaitAssert {
          tick()
          hungLease.probe.expectMsgType[TestLease.ReleaseReq](1.second.dilated)
        }
        stop()
      }
    }

    "require explicit acquire after a failed lease release instead of trusting checkLease() fast path" in {
      val failingReleaseLease = new TestLease(testLeaseSettings, extSystem)
      new SetupLeaseMajority(
        stableAfter = Duration.Zero,
        memberA.uniqueAddress,
        role = None,
        failingReleaseLease,
        tickInterval = 100.seconds,
        releaseAfter = Duration.Zero) {
        memberUp(memberA, memberB, memberC, memberD)
        leader(memberA)
        unreachable(memberB)
        failingReleaseLease.setNextAcquireResult(Future.successful(true))
        tick()
        failingReleaseLease.probe.expectMsgType[TestLease.AcquireReq]
        expectDownCalled(memberB)

        failingReleaseLease.setNextCheckLeaseResult(true)
        remove(memberB)

        // release() fails with an async exception (e.g. LeaseTimeoutException from backend)
        failingReleaseLease.setNextReleaseResult(Future.failed(new RuntimeException("lease operation timeout")))
        tick()
        failingReleaseLease.probe.expectMsgType[TestLease.ReleaseReq]

        // Wait until the failed ReleaseLeaseAttemptResult(id, false) is processed, then trigger a new incident.
        // Even though checkLease() still returns true, SBR must explicitly call acquire().
        unreachable(memberC)
        failingReleaseLease.setNextAcquireResult(Future.successful(true))
        awaitAssert(
          {
            tick()
            failingReleaseLease.probe.expectMsgType[TestLease.AcquireReq](500.millis)
          },
          max = 10.seconds)
        expectDownCalled(memberC)
        stop()
      }
    }

    "release inherited LeaseMajority lease when restarting while self is Leaving or Exiting" in {
      // Case 1: Leaving leader restarts while holding lease -> regains responsibility and releases lease
      val leavingLease = new TestLease(testLeaseSettings, extSystem)
      leavingLease.setNextCheckLeaseResult(true)
      leavingLease.setNextReleaseResult(Future.successful(true))
      val leavingStrategy = new LeaseMajority(
        selfDc,
        role = None,
        leavingLease,
        acquireLeaseDelayForMinority = 2.seconds,
        releaseAfter = Duration.Zero,
        selfUniqueAddress = memberA.uniqueAddress)
      val leavingActor = TestActorRef(
        new DowningTestActor(
          stableAfter = Duration.Zero,
          leavingStrategy,
          testActor,
          memberA.uniqueAddress,
          selfDc,
          downAllWhenUnstable = Duration.Zero,
          tick = 100.seconds))
      try {
        leavingActor.underlyingActor.requestInitialClusterStateForInheritedLease()
        leavingActor ! MemberLeft(leaving(memberA))
        leavingActor ! MemberUp(memberB)
        leavingActor ! MemberUp(memberC)
        leavingActor ! LeaderChanged(Some(memberA.address))
        leavingActor ! CurrentClusterState()
        leavingActor.underlyingActor.isResponsible should ===(true)
        awaitAssert {
          leavingActor ! SplitBrainResolver.Tick
          leavingLease.probe.expectMsgType[TestLease.ReleaseReq](1.second.dilated)
        }
      } finally {
        system.stop(leavingActor)
      }

      // Case 2: Exiting node restarts while holding lease -> releases lease without becoming responsible
      val exitingLease = new TestLease(testLeaseSettings, extSystem)
      exitingLease.setNextCheckLeaseResult(true)
      exitingLease.setNextReleaseResult(Future.successful(true))
      val exitingStrategy = new LeaseMajority(
        selfDc,
        role = None,
        exitingLease,
        acquireLeaseDelayForMinority = 2.seconds,
        releaseAfter = Duration.Zero,
        selfUniqueAddress = memberA.uniqueAddress)
      val exitingActor = TestActorRef(
        new DowningTestActor(
          stableAfter = Duration.Zero,
          exitingStrategy,
          testActor,
          memberA.uniqueAddress,
          selfDc,
          downAllWhenUnstable = Duration.Zero,
          tick = 100.seconds))
      try {
        exitingActor.underlyingActor.requestInitialClusterStateForInheritedLease()
        exitingActor ! MemberExited(exiting(memberA))
        exitingActor ! MemberUp(memberB)
        exitingActor ! MemberUp(memberC)
        exitingActor ! CurrentClusterState()
        exitingActor.underlyingActor.isResponsible should ===(false)
        awaitAssert {
          exitingActor ! SplitBrainResolver.Tick
          exitingLease.probe.expectMsgType[TestLease.ReleaseReq](1.second.dilated)
        }
      } finally {
        system.stop(exitingActor)
      }
    }

    "never reclassify unseen remote nodes as reachable across indirect-connectivity edge cases (no split-brain)" in {
      val nodes = (1 to 12).map { i =>
        new Member(
          UniqueAddress(addressA.copy(host = Some(f"node-$i%02d")), 0L),
          upNumber = 13 - i, // n11 / n12 oldest
          MemberStatus.Up,
          Set(ClusterSettings.DcRolePrefix + selfDc),
          pekko.util.Version.Zero)
      }
      val n = (i: Int) => nodes(i - 1)
      val s1 = (1 to 5).map(n).toSet
      val s2 = (6 to 11).map(n).toSet
      val all11 = s1 ++ s2

      def runKeepMajority(members: Set[Member], seen: Set[Member], edges: List[(Member, Member)])
          : Set[UniqueAddress] = {
        val km = new KeepMajority(selfDc, role = None, selfUniqueAddress = n(1).uniqueAddress)
        members.foreach(km.add)
        val r = createReachability(edges)
        km.setReachability(r)
        edges.foreach { case (_, sub) => if (sub.uniqueAddress != n(1).uniqueAddress) km.addUnreachable(sub) }
        km.setSeenBy(seen.map(_.address))
        try km.nodesToDown()
        catch { case _: IllegalStateException => km.nodesToDown(DownAll) }
      }

      val baseCross = List(n(1) -> n(6), n(1) -> n(7), n(1) -> n(8), n(1) -> n(9), n(1) -> n(10))

      // Case 1: Leaked reverse edge n11->n04 + local n02->n03 must NOT drop cross-partition edge n03->n11
      val downed1 = runKeepMajority(all11, s1, baseCross ++ List(n(3) -> n(11), n(2) -> n(3), n(11) -> n(4)))
      s1.map(_.uniqueAddress).subsetOf(downed1) should ===(true)

      // Case 2: Cross-seenBy bidirectional edge n03<->n11 must NOT drop n03->n11 or reclassify n11 as reachable
      val downed2 = runKeepMajority(all11, s1, baseCross ++ List(n(3) -> n(11), n(11) -> n(3)))
      s1.map(_.uniqueAddress).subsetOf(downed2) should ===(true)

      // Case 3A: Remote unseen acyclic chain n06->n11->n10 must NOT reclassify n11 as reachable
      val downed3a = runKeepMajority(all11, s1, baseCross ++ List(n(6) -> n(11), n(11) -> n(10)))
      s1.map(_.uniqueAddress).subsetOf(downed3a) should ===(true)

      // Case 3B: Partial seenBy on S1 (n03 unseen) + KeepOldest with oldest n11 unseen must NOT keep S1
      val ko = new KeepOldest(selfDc, downIfAlone = true, role = None, selfUniqueAddress = n(1).uniqueAddress)
      all11.foreach(ko.add)
      val edges3b = baseCross ++ List(n(2) -> n(3), n(3) -> n(11), n(11) -> n(10))
      ko.setReachability(createReachability(edges3b))
      edges3b.foreach { case (_, sub) => ko.addUnreachable(sub) }
      ko.setSeenBy((s1 - n(3)).map(_.address))
      val downed3b =
        try ko.nodesToDown()
        catch { case _: IllegalStateException => ko.nodesToDown(DownAll) }
      s1.map(_.uniqueAddress).subsetOf(downed3b) should ===(true)

      // Case 4: Exiting observer n03(Exiting)->n11 combined with n10<->n11 must preserve n11 as unreachable
      val s1WithExiting = Set(n(1), n(2), exiting(n(3)), n(4), n(5), n(12))
      val activeS1 = Set(n(1), n(2), n(4), n(5), n(12))
      val downed4 = runKeepMajority(
        s1WithExiting ++ s2,
        activeS1,
        baseCross ++ List(exiting(n(3)) -> n(11), n(2) -> n(4), n(4) -> n(2), n(10) -> n(11), n(11) -> n(10)))
      activeS1.map(_.uniqueAddress).subsetOf(downed4) should ===(true)

      // Case 5: Removed Down observer B must not poison later clean partition with A<->C on healthy majority {A, C, D}
      val km5 = new KeepMajority(selfDc, role = None, selfUniqueAddress = memberA.uniqueAddress)
      List(memberA, memberB, memberC, memberD, memberE, memberF).foreach(km5.add)
      km5.setReachability(createReachability(List(memberA -> memberC, memberB -> memberC)))
      km5.addUnreachable(memberC)
      km5.add(downed(memberB))
      km5.remove(downed(memberB))
      km5.setReachability(
        createReachability(List(memberA -> memberC, memberC -> memberA, memberA -> memberE, memberA -> memberF)))
      km5.addUnreachable(memberA)
      km5.addUnreachable(memberE)
      km5.addUnreachable(memberF)
      km5.setSeenBy(Set(memberA.address, memberC.address, memberD.address))
      km5.nodesToDown() should ===(Set(memberA, memberC, memberE, memberF).map(_.uniqueAddress))
    }

    "reset downAllWhenUnstable stats when self is Exiting and only observed by another Exiting node" in {
      val strategy = new KeepMajority(selfDc, role = None, selfUniqueAddress = memberA.uniqueAddress)
      val exitingActor = TestActorRef(
        new DowningTestActor(
          stableAfter = 10.millis,
          strategy,
          testActor,
          memberA.uniqueAddress,
          selfDc,
          downAllWhenUnstable = 50.millis,
          tick = 100.seconds))
      try {
        List(memberA, memberB, memberC, memberD).foreach(m => exitingActor ! MemberUp(m))
        exitingActor ! MemberExited(exiting(memberA))
        exitingActor ! MemberExited(exiting(memberB))
        exitingActor ! ReachabilityChanged(createReachability(List(exiting(memberB) -> exiting(memberA))))
        exitingActor ! UnreachableMember(exiting(memberA))
        val deadline = Deadline.now + 100.millis
        awaitAssert(deadline.isOverdue() should ===(true), max = 2.seconds)
        EventFilter.warning(pattern = "SBR detected instability", occurrences = 0).intercept {
          exitingActor ! SplitBrainResolver.Tick
          expectNoMessage(100.millis)
        }
      } finally {
        system.stop(exitingActor)
      }
    }

    "not warn on StaticQuorum when a Joining replacement is added, and warn only when Up members exceed quorum-size * 2 - 1" in
    new SetupStaticQuorum(
      stableAfter = Duration.Zero,
      memberA.uniqueAddress,
      size = 2,
      role = None) {
      memberUp(memberA, memberB, memberC)
      EventFilter.warning(pattern = "cluster size is \\[4\\].*not add more than \\[3\\]", occurrences = 0).intercept {
        a ! MemberJoined(joining(memberD))
        a ! MemberWeaklyUp(joining(memberD).copy(status = MemberStatus.WeaklyUp))
      }
      EventFilter.warning(pattern = "cluster size is \\[4\\].*not add more than \\[3\\]", occurrences = 1).intercept {
        memberUp(memberD)
      }
      stop()
    }

    "down indirectly connected + crashed node without DownAll when seenBy is partial" in {
      // Review scenario: KeepMajority with A..E, A <-> B indirectly connected, C crashed, self = D.
      // Records: A -> B, B -> A, and A/B/D/E -> C.
      val allFive = List(memberA, memberB, memberC, memberD, memberE)
      val edges = List(
        memberA -> memberB,
        memberB -> memberA,
        memberA -> memberC,
        memberB -> memberC,
        memberD -> memberC,
        memberE -> memberC)

      def runWithSeenBy(seen: Set[Member]): (DowningStrategy.Decision, Set[UniqueAddress]) = {
        val km = new KeepMajority(selfDc, role = None, selfUniqueAddress = memberD.uniqueAddress)
        allFive.foreach(km.add)
        val r = createReachability(edges)
        km.setReachability(r)
        List(memberA, memberB, memberC).foreach(km.addUnreachable)
        km.setSeenBy(seen.map(_.address))
        val d = km.decide()
        (d, km.nodesToDown(d))
      }

      val expectedDown = Set(memberA, memberB, memberC).map(_.uniqueAddress)

      // Variant 1: seenBy = {A, D, E} (B has not seen latest gossip).
      // A is proven local via seenBy; A -> B and B -> A are dropped as same-SCC without falling back to DownAll,
      // leaving 3 reachable ({A, D, E}) vs 2 unreachable ({B, C}) -> DownUnreachable -> downs {A, B, C}, keeps {D, E}.
      val (dec1, downed1) = runWithSeenBy(Set(memberA, memberD, memberE))
      dec1 should ===(DownIndirectlyConnected)
      downed1 should ===(expectedDown)

      // Variant 2: seenBy = {D, E} (neither A nor B has seen latest gossip).
      // Because stale observations from unseen nodes cannot distinguish lagging local {A, B} from a remote
      // majority cycle on the other side of a partition, unseen {A, B} must remain unreachable rather than
      // risking split-brain: minority {D, E} conservatively decides DownReachable (downs {A, B, D, E}).
      val (dec2, downed2) = runWithSeenBy(Set(memberD, memberE))
      dec2 should ===(DownIndirectlyConnected)
      downed2 should ===(Set(memberA, memberB, memberD, memberE).map(_.uniqueAddress))

      // Variant 2b: In a 7-node cluster where a strict majority {D, E, F, G} has seen current gossip while
      // A <-> B lag seenBy and C crashed, SBR still resolves without DownAll and keeps {D, E, F, G}.
      val km7 = new KeepMajority(selfDc, role = None, selfUniqueAddress = memberD.uniqueAddress)
      val allSeven = List(memberA, memberB, memberC, memberD, memberE, memberF, memberG)
      allSeven.foreach(km7.add)
      km7.setReachability(
        createReachability(edges ++ List(memberF -> memberC, memberG -> memberC)))
      List(memberA, memberB, memberC).foreach(km7.addUnreachable)
      km7.setSeenBy(Set(memberD, memberE, memberF, memberG).map(_.address))
      km7.decide() should ===(DownIndirectlyConnected)
      km7.nodesToDown() should ===(expectedDown)

      // Variant 3: 4-node cluster with lowest-address A unreachable, B <-> C, B/C/D -> A, seenBy = {C, D}.
      // Indistinguishable on {C, D} from a 2-vs-2 partition {C, D} | {A, B} where stale B -> A healed on {A, B}
      // (which wins the lowest-address tie-breaker); keeping unseen B unreachable prevents split-brain.
      val km4 = new KeepMajority(selfDc, role = None, selfUniqueAddress = memberD.uniqueAddress)
      List(memberA, memberB, memberC, memberD).foreach(km4.add)
      km4.setReachability(
        createReachability(
          List(memberB -> memberC, memberC -> memberB, memberB -> memberA, memberC -> memberA, memberD -> memberA)))
      List(memberA, memberB, memberC).foreach(km4.addUnreachable)
      km4.setSeenBy(Set(memberC.address, memberD.address))
      km4.decide() should ===(DownIndirectlyConnected)
      Set(memberC.uniqueAddress, memberD.uniqueAddress).subsetOf(km4.nodesToDown()) should ===(true)

      // Variant 4: Minority S1 = {A, B} | Majority S2 = {(C, D, E)} where all unreachable S2 members lie in a
      // pre-partition remote cycle (so unreachable.diff(indirectlyConnected) is empty): minority S1 must down itself.
      val kmRemoteCycle = new KeepMajority(selfDc, role = None, selfUniqueAddress = memberA.uniqueAddress)
      allFive.foreach(kmRemoteCycle.add)
      val remoteCycleEdges = List(
        memberA -> memberC,
        memberA -> memberD,
        memberA -> memberE,
        memberB -> memberC,
        memberB -> memberD,
        memberB -> memberE,
        memberC -> memberD,
        memberD -> memberE,
        memberE -> memberC)
      kmRemoteCycle.setReachability(createReachability(remoteCycleEdges))
      List(memberC, memberD, memberE).foreach(kmRemoteCycle.addUnreachable)
      kmRemoteCycle.setSeenBy(Set(memberA.address, memberB.address))
      Set(memberA.uniqueAddress, memberB.uniqueAddress).subsetOf(kmRemoteCycle.nodesToDown()) should ===(true)

      // Variant 5: Unseen remote cycle without external observers, even when remote cycle members observe
      // another remote node in remainingUnreachable (6-node S1 = {A, B} | S2 = {C, D, E, F}, C <-> D, C/D -> E):
      // unseen C and D must remain unreachable so minority S1 (2 vs 4) downs itself (no split-brain).
      val kmUnseenRemoteCycle6 = new KeepMajority(selfDc, role = None, selfUniqueAddress = memberA.uniqueAddress)
      List(memberA, memberB, memberC, memberD, memberE, memberF).foreach(kmUnseenRemoteCycle6.add)
      kmUnseenRemoteCycle6.setReachability(
        createReachability(
          List(
            memberA -> memberE,
            memberA -> memberF,
            memberB -> memberE,
            memberB -> memberF,
            memberC -> memberD,
            memberD -> memberC,
            memberC -> memberE,
            memberD -> memberE)))
      List(memberC, memberD, memberE, memberF).foreach(kmUnseenRemoteCycle6.addUnreachable)
      kmUnseenRemoteCycle6.setSeenBy(Set(memberA.address, memberB.address))
      Set(memberA.uniqueAddress, memberB.uniqueAddress).subsetOf(kmUnseenRemoteCycle6.nodesToDown()) should ===(true)

      // Variant 6: 20-node cluster under default monitored-by-nr-of-members = 9 where minority S1 = {n1..n9}
      // observes n10..n18 and remote cycle n19 <-> n20 (also observing n18) has no S1 observer:
      // S1 must still see 9 vs 11 and down itself (no split-brain).
      val nodes20 = (1 to 20).map { i =>
        new Member(
          UniqueAddress(addressA.copy(host = Some(f"remote-cycle-$i%02d")), 0L),
          upNumber = i,
          MemberStatus.Up,
          Set(ClusterSettings.DcRolePrefix + selfDc),
          pekko.util.Version.Zero)
      }
      val s1Twenty = nodes20.take(9)
      val s2Twenty = nodes20.drop(9)
      val km20 = new KeepMajority(selfDc, role = None, selfUniqueAddress = nodes20.head.uniqueAddress)
      nodes20.foreach(km20.add)
      val edges20 =
        s2Twenty.take(9).map(target => nodes20.head -> target).toList ++
        List(
          nodes20(18) -> nodes20(19),
          nodes20(19) -> nodes20(18),
          nodes20(18) -> nodes20(17),
          nodes20(19) -> nodes20(17))
      km20.setReachability(createReachability(edges20))
      s2Twenty.foreach(km20.addUnreachable)
      km20.setSeenBy(s1Twenty.map(_.address).toSet)
      s1Twenty.map(_.uniqueAddress).toSet.subsetOf(km20.nodesToDown()) should ===(true)

      // Variant 7: Cross-seenBy bidirectional edge with remote peer also observing remainingUnreachable
      // (5-node S1 = {A, B} | S2 = {C, D, E} with A -> C/D, B <-> E, E -> D, and 11-node S1 = n1..n5 | S2 = n6..n11
      // with n1 -> n6..n10, n3 <-> n11, n11 -> n10): unseen remote E/n11 must stay unreachable across all strategies.
      val cross5Members = List(memberA, memberB, memberC, memberD, memberE)
      val cross5Edges = List(
        memberA -> memberC,
        memberA -> memberD,
        memberB -> memberE,
        memberE -> memberB,
        memberE -> memberD)
      List[DowningStrategy](
        new KeepMajority(selfDc, role = None, selfUniqueAddress = memberA.uniqueAddress),
        new StaticQuorum(selfDc, quorumSize = 3, role = None, selfUniqueAddress = memberA.uniqueAddress),
        new KeepOldest(selfDc, downIfAlone = true, role = None, selfUniqueAddress = memberA.uniqueAddress)).foreach {
        s =>
          cross5Members.foreach(s.add)
          s.setReachability(createReachability(cross5Edges))
          List(memberB, memberC, memberD, memberE).foreach(s.addUnreachable)
          s.setSeenBy(Set(memberA.address, memberB.address))
          Set(memberA.uniqueAddress, memberB.uniqueAddress).subsetOf(s.nodesToDown()) should ===(true)
      }

      val nodes11 = (1 to 11).map { i =>
        new Member(
          UniqueAddress(addressA.copy(host = Some(f"cross-seen-$i%02d")), 0L),
          upNumber = 12 - i, // n11 oldest
          MemberStatus.Up,
          Set(ClusterSettings.DcRolePrefix + selfDc),
          pekko.util.Version.Zero)
      }
      val s1Eleven = nodes11.take(5)
      val s2Eleven = nodes11.drop(5)
      val cross11Edges =
        s2Eleven.take(5).map(target => nodes11.head -> target).toList ++
        List(nodes11(2) -> nodes11(10), nodes11(10) -> nodes11(2), nodes11(10) -> nodes11(9))
      List[DowningStrategy](
        new KeepMajority(selfDc, role = None, selfUniqueAddress = nodes11.head.uniqueAddress),
        new StaticQuorum(selfDc, quorumSize = 6, role = None, selfUniqueAddress = nodes11.head.uniqueAddress),
        new KeepOldest(selfDc, downIfAlone = true, role = None, selfUniqueAddress = nodes11.head.uniqueAddress))
        .foreach { s =>
          nodes11.foreach(s.add)
          s.setReachability(createReachability(cross11Edges))
          (s2Eleven :+ nodes11(2)).foreach(s.addUnreachable)
          s.setSeenBy(s1Eleven.map(_.address).toSet)
          s1Eleven.map(_.uniqueAddress).toSet.subsetOf(s.nodesToDown()) should ===(true)
        }

      // Variant 8: Exiting observer A(Exiting) -> B(Up, in seenBy) alongside crashed D must clear seenBy subject B
      // during secondary decide() so healthy majority {B, C} keeps C instead of downing {B, C}.
      val kmExitingSeen = new KeepMajority(selfDc, role = None, selfUniqueAddress = memberC.uniqueAddress)
      val aExiting = exiting(memberA)
      List(aExiting, memberB, memberC, memberD).foreach(kmExitingSeen.add)
      kmExitingSeen.setReachability(
        createReachability(List(aExiting -> memberB, memberB -> memberD, memberC -> memberD)))
      List(memberB, memberD).foreach(kmExitingSeen.addUnreachable)
      kmExitingSeen.setSeenBy(Set(memberB.address, memberC.address))
      kmExitingSeen.decide() should ===(DownIndirectlyConnected)
      kmExitingSeen.nodesToDown() should ===(Set(memberB.uniqueAddress, memberD.uniqueAddress))
    }

    "accept late successful lease release after local safety timeout and stop retrying when a retry returns false" in {
      val shortTimeoutSettings = new LeaseSettings(
        "pekko-sbr",
        "test",
        new TimeoutSettings(1.second, 2.minutes, 50.millis),
        ConfigFactory.empty)

      // Case 1: Timed-out pending release does not trigger overlapping concurrent release(), and when the pending
      // release completes late with true (even if a subsequent release() would return false), SBR transitions to NoLease.
      val lease1 = new TestLease(shortTimeoutSettings, extSystem)
      new SetupLeaseMajority(
        stableAfter = Duration.Zero,
        memberA.uniqueAddress,
        role = None,
        lease1,
        tickInterval = 100.seconds,
        releaseAfter = Duration.Zero) {
        memberUp(memberA, memberB, memberC)
        leader(memberA)
        unreachable(memberB)
        lease1.setNextAcquireResult(Future.successful(true))
        tick()
        lease1.probe.expectMsgType[TestLease.AcquireReq]
        expectDownCalled(memberB)

        lease1.setNextCheckLeaseResult(true)
        remove(memberB)

        val slowReleasePromise = scala.concurrent.Promise[Boolean]()
        lease1.setNextReleaseResult(slowReleasePromise.future)
        tick()
        lease1.probe.expectMsgType[TestLease.ReleaseReq]

        // Wait past local safety timeout (2 * 50ms = 100ms); idle ticks must NOT issue a concurrent release()
        // while slowReleasePromise is still pending.
        val timeoutDeadline = Deadline.now + 140.millis
        awaitAssert(timeoutDeadline.isOverdue() should ===(true), max = 2.seconds)
        tick()
        lease1.probe.expectNoMessage(120.millis)

        // Arm false for any future release() call, then complete the timed-out release with true
        lease1.setNextCheckLeaseResult(false)
        lease1.setNextReleaseResult(Future.successful(false))
        slowReleasePromise.success(true)

        // Late true is accepted -> releaseLeaseCondition reaches NoLease and subsequent ticks do not call release()
        tick()
        tick()
        lease1.probe.expectNoMessage(150.millis)
        stop()
      }

      // Case 2: First release fails (e.g. client timeout after backend released the lease) and retry returns false
      // with checkLease() == false -> SBR stops retrying instead of calling release() on every tick forever.
      val lease2 = new TestLease(shortTimeoutSettings, extSystem)
      new SetupLeaseMajority(
        stableAfter = Duration.Zero,
        memberA.uniqueAddress,
        role = None,
        lease2,
        tickInterval = 100.seconds,
        releaseAfter = Duration.Zero) {
        memberUp(memberA, memberB, memberC)
        leader(memberA)
        unreachable(memberB)
        lease2.setNextAcquireResult(Future.successful(true))
        tick()
        lease2.probe.expectMsgType[TestLease.AcquireReq]
        expectDownCalled(memberB)

        lease2.setNextCheckLeaseResult(true)
        remove(memberB)

        // Attempt 1 fails with an exception while backend actually dropped lease ownership (checkLease -> false)
        lease2.setNextReleaseResult(Future.failed(new RuntimeException("client timeout after backend release")))
        tick()
        lease2.probe.expectMsgType[TestLease.ReleaseReq]

        // Allow failure message to be processed, then retry returns false with checkLease() == false
        lease2.setNextCheckLeaseResult(false)
        lease2.setNextReleaseResult(Future.successful(false))
        awaitAssert(
          {
            tick()
            lease2.probe.expectMsgType[TestLease.ReleaseReq](500.millis)
          },
          max = 10.seconds)

        // Condition must now be NoLease (with uncertain lease state), so further ticks do NOT retry release() forever
        lease2.setNextReleaseResult(Future.successful(false))
        tick()
        tick()
        lease2.probe.expectNoMessage(150.millis)
        stop()
      }

      // Case 3: Stale successful release arriving before a retry that returns false leaves condition at NoLease
      // and never loops, and a late release completing after re-acquire marks lease state uncertain again.
      val lease3 = new TestLease(shortTimeoutSettings, extSystem)
      new SetupLeaseMajority(
        stableAfter = Duration.Zero,
        memberA.uniqueAddress,
        role = None,
        lease3,
        tickInterval = 100.seconds,
        releaseAfter = Duration.Zero) {
        memberUp(memberA, memberB, memberC, memberD)
        leader(memberA)
        unreachable(memberB)
        lease3.setNextAcquireResult(Future.successful(true))
        tick()
        lease3.probe.expectMsgType[TestLease.AcquireReq]
        expectDownCalled(memberB)

        lease3.setNextCheckLeaseResult(true)
        remove(memberB)

        val hungRelease = scala.concurrent.Promise[Boolean]()
        lease3.setNextReleaseResult(hungRelease.future)
        tick()
        lease3.probe.expectMsgType[TestLease.ReleaseReq]

        // Incident 2 occurs after release safety timeout and re-acquires the lease
        unreachable(memberC)
        lease3.setNextAcquireResult(Future.successful(true))
        awaitAssert(
          {
            tick()
            lease3.probe.expectMsgType[TestLease.AcquireReq](500.millis)
          },
          max = 10.seconds)
        expectDownCalled(memberC)
        a ! MemberDowned(downed(memberC))

        // Timed-out release from before the re-acquire now completes with true in the backend!
        // Ensure the piped late release completion is processed first; even though checkLease() still reports true
        // locally, the subsequent incident (memberD) MUST skip the fast path and re-acquire explicitly.
        EventFilter
          .warning(start = "SBR received late successful completion for timed-out lease release", occurrences = 1)
          .intercept {
            hungRelease.success(true)
          }
        unreachable(memberD)
        lease3.setNextAcquireResult(Future.successful(true))
        tick()
        lease3.probe.expectMsgType[TestLease.AcquireReq]
        expectDownCalled(memberD)
        stop()
      }

      // Case 4: A stale successful release result arriving from the same acquire epoch followed by a retry
      // result that returns false reaches NoLease and never loops.
      val lease4 = new TestLease(shortTimeoutSettings, extSystem)
      new SetupLeaseMajority(
        stableAfter = Duration.Zero,
        memberA.uniqueAddress,
        role = None,
        lease4,
        tickInterval = 100.seconds,
        releaseAfter = Duration.Zero) {
        memberUp(memberA, memberB, memberC)
        leader(memberA)
        unreachable(memberB)
        lease4.setNextAcquireResult(Future.successful(true))
        tick()
        lease4.probe.expectMsgType[TestLease.AcquireReq]
        expectDownCalled(memberB)

        lease4.setNextCheckLeaseResult(true)
        remove(memberB)

        val retryPromise = scala.concurrent.Promise[Boolean]()
        lease4.setNextReleaseResult(retryPromise.future)
        tick()
        lease4.probe.expectMsgType[TestLease.ReleaseReq]

        // Earlier timed-out attempt from the same acquire epoch (epoch = 1) succeeds first, followed by retry returning false
        a ! SplitBrainResolver.ReleaseLeaseAttemptResult(id = -1L, epoch = 1L, released = true, failed = false)
        lease4.setNextCheckLeaseResult(false)
        retryPromise.success(false)

        // Lease condition must remain NoLease with zero subsequent release() retries
        lease4.setNextReleaseResult(Future.successful(false))
        tick()
        tick()
        lease4.probe.expectNoMessage(150.millis)
        stop()
      }

      // Case 5: A permanently hung release() from epoch 1 must NOT block releasing a newly acquired lease in epoch 2.
      val lease5 = new TestLease(shortTimeoutSettings, extSystem)
      new SetupLeaseMajority(
        stableAfter = Duration.Zero,
        memberA.uniqueAddress,
        role = None,
        lease5,
        tickInterval = 100.seconds,
        releaseAfter = Duration.Zero) {
        memberUp(memberA, memberB, memberC, memberD)
        leader(memberA)
        unreachable(memberB)
        lease5.setNextAcquireResult(Future.successful(true))
        tick()
        lease5.probe.expectMsgType[TestLease.AcquireReq]
        expectDownCalled(memberB)

        lease5.setNextCheckLeaseResult(true)
        remove(memberB)

        // Epoch 1 release() hangs forever (never completed)
        val neverCompletingRelease = scala.concurrent.Promise[Boolean]()
        lease5.setNextReleaseResult(neverCompletingRelease.future)
        tick()
        lease5.probe.expectMsgType[TestLease.ReleaseReq]

        // After safety timeout, epoch 2 acquires the lease for memberC
        unreachable(memberC)
        lease5.setNextAcquireResult(Future.successful(true))
        awaitAssert(
          {
            tick()
            lease5.probe.expectMsgType[TestLease.AcquireReq](500.millis)
          },
          max = 10.seconds)
        expectDownCalled(memberC)

        // Removing memberC must allow epoch 2 to release its lease even though epoch 1's release future never completed
        lease5.setNextReleaseResult(Future.successful(true))
        remove(memberC)
        awaitAssert(
          {
            tick()
            lease5.probe.expectMsgType[TestLease.ReleaseReq](500.millis)
          },
          max = 10.seconds)
        stop()
      }

      // Case 6: A timed-out release completing with true concurrently while a new acquire() is in flight in
      // waitingForLease must keep cached lease state uncertain so a subsequent decision re-acquires explicitly.
      val lease6 = new TestLease(shortTimeoutSettings, extSystem)
      new SetupLeaseMajority(
        stableAfter = Duration.Zero,
        memberA.uniqueAddress,
        role = None,
        lease6,
        tickInterval = 100.seconds,
        releaseAfter = Duration.Zero) {
        memberUp(memberA, memberB, memberC, memberD)
        leader(memberA)
        unreachable(memberB)
        lease6.setNextAcquireResult(Future.successful(true))
        tick()
        lease6.probe.expectMsgType[TestLease.AcquireReq]
        expectDownCalled(memberB)

        lease6.setNextCheckLeaseResult(true)
        remove(memberB)

        val slowRelease = scala.concurrent.Promise[Boolean]()
        lease6.setNextReleaseResult(slowRelease.future)
        tick()
        lease6.probe.expectMsgType[TestLease.ReleaseReq]

        // After safety timeout, start an async acquire() for memberC and keep it in flight
        val pendingAcquire = scala.concurrent.Promise[Boolean]()
        unreachable(memberC)
        lease6.setNextAcquireResult(pendingAcquire.future)
        awaitAssert(
          {
            tick()
            lease6.probe.expectMsgType[TestLease.AcquireReq](500.millis)
          },
          max = 10.seconds)

        // While acquire() is in flight, the timed-out release completes with true, then acquire() completes with true
        EventFilter
          .warning(start = "SBR received late successful completion for timed-out lease release", occurrences = 1)
          .intercept {
            slowRelease.success(true)
          }
        pendingAcquire.success(true)
        expectDownCalled(memberC)
        a ! MemberDowned(downed(memberC))

        // Even though checkLease() reports true, the next incident (memberD) must skip the fast path and re-acquire
        unreachable(memberD)
        lease6.setNextAcquireResult(Future.successful(true))
        tick()
        lease6.probe.expectMsgType[TestLease.AcquireReq]
        expectDownCalled(memberD)
        stop()
      }
    }

    "not leak the lease when an acquire() is still pending across an SBR actor restart" in {
      case object SimulateCrash
      val supervisorProps = (createStrategy: () => DowningStrategy, probeRef: ActorRef) =>
        Props(new pekko.actor.Actor {
          override val supervisorStrategy: pekko.actor.SupervisorStrategy =
            pekko.actor.OneForOneStrategy() {
              case _: RuntimeException => pekko.actor.SupervisorStrategy.Restart
            }
          val child: ActorRef = context.actorOf(
            Props(new DowningTestActor(
              stableAfter = Duration.Zero,
              createStrategy(),
              probeRef,
              memberA.uniqueAddress,
              selfDc,
              downAllWhenUnstable = Duration.Zero,
              tick = 100.seconds) {
              override def waitingForLease(decision: AcquireLeaseDecision): Receive =
                ({
                  case SimulateCrash => throw new RuntimeException("simulated SBR failure while acquire is pending")
                }: Receive).orElse(super.waitingForLease(decision))
            }))
          override def receive: Receive = {
            case msg => child.forward(msg)
          }
        })

      // Case 1: Restart while acquire() is in flight, cluster is healthy after restart -> late AcquireLeaseCompleted(true)
      // schedules release and releases the lease on tick.
      val sharedLease1 = new TestLease(testLeaseSettings, extSystem)
      val pendingAcquire1 = scala.concurrent.Promise[Boolean]()
      sharedLease1.setNextAcquireResult(pendingAcquire1.future)
      val sup1 = system.actorOf(
        supervisorProps(
          () =>
            new LeaseMajority(
              selfDc,
              role = None,
              sharedLease1,
              acquireLeaseDelayForMinority = 20.millis,
              releaseAfter = Duration.Zero,
              selfUniqueAddress = memberA.uniqueAddress),
          testActor))
      try {
        List(memberA, memberB, memberC).foreach(m => sup1 ! MemberUp(m))
        sup1 ! LeaderChanged(Some(memberA.address))
        sup1 ! UnreachableMember(memberB)
        sup1 ! SplitBrainResolver.Tick
        sharedLease1.probe.expectMsgType[TestLease.AcquireReq]

        // Actor crashes and restarts while acquire() is still pending (checkLease() is still false during preStart!)
        EventFilter[RuntimeException](message = "simulated SBR failure while acquire is pending", occurrences = 1)
          .intercept {
            sup1 ! SimulateCrash
          }

        // Replay healthy post-restart cluster state
        List(memberA, memberB, memberC).foreach(m => sup1 ! MemberUp(m))
        sup1 ! LeaderChanged(Some(memberA.address))

        // Now the pre-restart acquire() completes with true!
        sharedLease1.setNextCheckLeaseResult(true)
        sharedLease1.setNextReleaseResult(Future.successful(true))
        pendingAcquire1.success(true)

        // Next tick must release the lease instead of leaking it with NoLease
        awaitAssert(
          {
            sup1 ! SplitBrainResolver.Tick
            sharedLease1.probe.expectMsgType[TestLease.ReleaseReq](500.millis)
          },
          max = 10.seconds)
      } finally {
        system.stop(sup1)
      }

      // Case 2: Late pre-restart acquire() completes BEFORE post-restart initial state finishes replaying,
      // and a Down member C still exists -> must retain lease until C is removed, then release.
      val sharedLease2 = new TestLease(testLeaseSettings, extSystem)
      val pendingAcquire2 = scala.concurrent.Promise[Boolean]()
      sharedLease2.setNextAcquireResult(pendingAcquire2.future)
      val sup2 = system.actorOf(
        supervisorProps(
          () =>
            new LeaseMajority(
              selfDc,
              role = None,
              sharedLease2,
              acquireLeaseDelayForMinority = 20.millis,
              releaseAfter = Duration.Zero,
              selfUniqueAddress = memberA.uniqueAddress),
          testActor))
      try {
        List(memberA, memberB, memberC).foreach(m => sup2 ! MemberUp(m))
        sup2 ! LeaderChanged(Some(memberA.address))
        sup2 ! UnreachableMember(memberC)
        sup2 ! SplitBrainResolver.Tick
        sharedLease2.probe.expectMsgType[TestLease.AcquireReq]

        EventFilter[RuntimeException](message = "simulated SBR failure while acquire is pending", occurrences = 1)
          .intercept {
            sup2 ! SimulateCrash
          }

        // Pre-restart acquire completes with true BEFORE MemberUp(self) / MemberDowned(C) arrive!
        sharedLease2.setNextCheckLeaseResult(true)
        sharedLease2.setNextReleaseResult(Future.successful(true))
        pendingAcquire2.success(true)

        // Deliver post-restart cluster state with memberC Down
        sup2 ! MemberDowned(downed(memberC))
        sup2 ! MemberUp(memberA)
        sup2 ! MemberUp(memberB)
        sup2 ! LeaderChanged(Some(memberA.address))

        // Must NOT release lease while memberC is still Down
        sup2 ! SplitBrainResolver.Tick
        sharedLease2.probe.expectNoMessage(200.millis)

        // Once memberC is removed, lease is released
        sup2 ! MemberRemoved(downed(memberC).copy(status = MemberStatus.Removed), MemberStatus.Down)
        awaitAssert(
          {
            sup2 ! SplitBrainResolver.Tick
            sharedLease2.probe.expectMsgType[TestLease.ReleaseReq](500.millis)
          },
          max = 10.seconds)
      } finally {
        system.stop(sup2)
      }

      // Case 3: A CurrentClusterState stashed while waitingForLease before a restart must be dropped in preRestart
      // so it cannot prematurely satisfy the post-restart inherited-lease barrier while a Down member exists.
      val sharedLease3 = new TestLease(testLeaseSettings, extSystem)
      val pendingAcquire3 = scala.concurrent.Promise[Boolean]()
      sharedLease3.setNextAcquireResult(pendingAcquire3.future)
      val sup3 = system.actorOf(
        Props(new pekko.actor.Actor {
          override val supervisorStrategy: pekko.actor.SupervisorStrategy =
            pekko.actor.OneForOneStrategy() {
              case _: RuntimeException => pekko.actor.SupervisorStrategy.Restart
            }
          val child: ActorRef = context.actorOf(
            Props(new DowningTestActor(
              stableAfter = Duration.Zero,
              new LeaseMajority(
                selfDc,
                role = None,
                sharedLease3,
                acquireLeaseDelayForMinority = 20.millis,
                releaseAfter = Duration.Zero,
                selfUniqueAddress = memberA.uniqueAddress),
              testActor,
              memberA.uniqueAddress,
              selfDc,
              downAllWhenUnstable = Duration.Zero,
              tick = 100.seconds) {
              override def preStart(): Unit = {
                super.preStart()
                if (hasInheritedLeasePending)
                  requestInitialClusterStateForInheritedLease()
              }
              override def waitingForLease(decision: AcquireLeaseDecision): Receive =
                ({
                  case SimulateCrash =>
                    throw new RuntimeException("simulated SBR crash with stashed CurrentClusterState")
                }: Receive).orElse(super.waitingForLease(decision))
            }))
          override def receive: Receive = {
            case msg => child.forward(msg)
          }
        }))
      try {
        List(memberA, memberB, memberC).foreach(m => sup3 ! MemberUp(m))
        sup3 ! LeaderChanged(Some(memberA.address))
        sup3 ! UnreachableMember(memberC)
        sup3 ! SplitBrainResolver.Tick
        sharedLease3.probe.expectMsgType[TestLease.AcquireReq]

        // Stash a CurrentClusterState while waitingForLease, then crash and restart while checkLease() is true
        sup3 ! CurrentClusterState()
        sharedLease3.setNextCheckLeaseResult(true)
        sharedLease3.setNextReleaseResult(Future.successful(true))
        EventFilter[RuntimeException](
          message = "simulated SBR crash with stashed CurrentClusterState",
          occurrences = 1).intercept {
          sup3 ! SimulateCrash
        }

        // MemberUp(self) arrives before MemberDowned(C); stale stashed CurrentClusterState must NOT have cleared barrier
        sup3 ! MemberUp(memberA)
        sup3 ! SplitBrainResolver.Tick
        sharedLease3.probe.expectNoMessage(200.millis)

        // MemberDowned(C) and post-restart CurrentClusterState arrive -> still must hold lease until C is removed
        sup3 ! MemberDowned(downed(memberC))
        sup3 ! CurrentClusterState()
        sup3 ! SplitBrainResolver.Tick
        sharedLease3.probe.expectNoMessage(200.millis)

        sup3 ! MemberRemoved(downed(memberC).copy(status = MemberStatus.Removed), MemberStatus.Down)
        awaitAssert(
          {
            sup3 ! SplitBrainResolver.Tick
            sharedLease3.probe.expectMsgType[TestLease.ReleaseReq](500.millis)
          },
          max = 10.seconds)
      } finally {
        system.stop(sup3)
      }

      // Case 4: When self is Down (either on restart with checkLease() == true or after MemberUp + MemberDowned(self)
      // followed by late AcquireLeaseCompleted(true)), SBR must NOT actively release the lease before shutdown.
      val selfDownRestartLease = new TestLease(testLeaseSettings, extSystem)
      selfDownRestartLease.setNextCheckLeaseResult(true)
      selfDownRestartLease.setNextReleaseResult(Future.successful(true))
      val selfDownRestartActor = TestActorRef(
        new DowningTestActor(
          stableAfter = Duration.Zero,
          new LeaseMajority(
            selfDc,
            role = None,
            selfDownRestartLease,
            acquireLeaseDelayForMinority = 20.millis,
            releaseAfter = Duration.Zero,
            selfUniqueAddress = memberA.uniqueAddress),
          testActor,
          memberA.uniqueAddress,
          selfDc,
          downAllWhenUnstable = Duration.Zero,
          tick = 100.seconds))
      try {
        selfDownRestartActor.underlyingActor.requestInitialClusterStateForInheritedLease()
        selfDownRestartActor ! MemberDowned(downed(memberA))
        selfDownRestartActor ! MemberUp(memberB)
        selfDownRestartActor ! MemberUp(memberC)
        selfDownRestartActor ! CurrentClusterState()
        selfDownRestartActor ! SplitBrainResolver.Tick
        selfDownRestartActor ! SplitBrainResolver.Tick
        selfDownRestartLease.probe.expectNoMessage(200.millis)
      } finally {
        system.stop(selfDownRestartActor)
      }

      val selfDownLateAcquireLease = new TestLease(testLeaseSettings, extSystem)
      selfDownLateAcquireLease.setNextReleaseResult(Future.successful(true))
      new SetupLeaseMajority(
        stableAfter = Duration.Zero,
        memberA.uniqueAddress,
        role = None,
        selfDownLateAcquireLease,
        tickInterval = 100.seconds,
        releaseAfter = Duration.Zero) {
        memberUp(memberA, memberB, memberC)
        a ! MemberDowned(downed(memberA))
        a ! SplitBrainResolver.AcquireLeaseCompleted(id = -1L, holdingLease = true)
        tick()
        tick()
        selfDownLateAcquireLease.probe.expectNoMessage(200.millis)
        stop()
      }

      // Case 5: A timed-out pre-restart lease release completing late with true after actor restart must NOT clear
      // releaseLeaseUncertain when post-restart acquire epochs have advanced (monotonic JVM-wide acquire epoch).
      case object CrashForEpochTest
      val shortTimeoutLeaseSettings =
        new LeaseSettings("pekko-sbr", "test", new TimeoutSettings(20.millis, 40.millis, 5.millis), ConfigFactory.empty)
      val epochLease = new TestLease(shortTimeoutLeaseSettings, extSystem)
      @volatile var restartGen = 0
      val supEpoch = system.actorOf(
        Props(new pekko.actor.Actor {
          override val supervisorStrategy: pekko.actor.SupervisorStrategy =
            pekko.actor.OneForOneStrategy() {
              case _: RuntimeException => pekko.actor.SupervisorStrategy.Restart
            }
          val child: ActorRef = context.actorOf(
            Props(new DowningTestActor(
              stableAfter = Duration.Zero, {
                val rel = if (restartGen == 0) Duration.Zero else 10.seconds
                restartGen += 1
                new LeaseMajority(
                  selfDc,
                  role = None,
                  epochLease,
                  acquireLeaseDelayForMinority = Duration.Zero,
                  releaseAfter = rel,
                  selfUniqueAddress = memberA.uniqueAddress)
              },
              testActor,
              memberA.uniqueAddress,
              selfDc,
              downAllWhenUnstable = Duration.Zero,
              tick = 100.seconds) {
              override def receive: Receive =
                ({
                  case CrashForEpochTest =>
                    throw new RuntimeException("simulated SBR crash after timed-out release")
                }: Receive).orElse(super.receive)
            }))
          override def receive: Receive = {
            case msg => child.forward(msg)
          }
        }))
      try {
        // Pre-restart acquire #1 + clean release #1
        List(memberA, memberB, memberC, memberD, memberE).foreach(m => supEpoch ! MemberUp(m))
        supEpoch ! LeaderChanged(Some(memberA.address))
        epochLease.setNextAcquireResult(Future.successful(true))
        epochLease.setNextReleaseResult(Future.successful(true))
        supEpoch ! UnreachableMember(memberD)
        supEpoch ! SplitBrainResolver.Tick
        epochLease.probe.expectMsgType[TestLease.AcquireReq]
        expectMsg(DownCalled(memberD.address))
        supEpoch ! MemberDowned(downed(memberD))
        supEpoch ! MemberRemoved(downed(memberD).copy(status = MemberStatus.Removed), MemberStatus.Down)
        awaitAssert(
          {
            supEpoch ! SplitBrainResolver.Tick
            epochLease.probe.expectMsgType[TestLease.ReleaseReq](500.millis)
          },
          max = 10.seconds)

        // Pre-restart acquire #2 (pre-restart acquire epoch >= 2) + timed-out release #2 (safety timeout = 80ms)
        val timedOutReleasePromise = scala.concurrent.Promise[Boolean]()
        epochLease.setNextCheckLeaseResult(false)
        epochLease.setNextAcquireResult(Future.successful(true))
        epochLease.setNextReleaseResult(timedOutReleasePromise.future)
        supEpoch ! UnreachableMember(memberE)
        // a tick is ignored while the result of the previous release is still on its way to the actor
        awaitAssert(
          {
            supEpoch ! SplitBrainResolver.Tick
            epochLease.probe.expectMsgType[TestLease.AcquireReq](500.millis)
          },
          max = 10.seconds)
        expectMsg(DownCalled(memberE.address))
        supEpoch ! MemberDowned(downed(memberE))
        supEpoch ! MemberRemoved(downed(memberE).copy(status = MemberStatus.Removed), MemberStatus.Down)
        EventFilter.warning(pattern = ".*lease release attempt .* timed out.*", occurrences = 1).intercept {
          supEpoch ! SplitBrainResolver.Tick
          epochLease.probe.expectMsgType[TestLease.ReleaseReq]
        }

        // Restart SBR while checkLease() == true, then run a post-restart fast-path decision on memberC
        epochLease.setNextCheckLeaseResult(true)
        EventFilter[RuntimeException](message = "simulated SBR crash after timed-out release", occurrences = 1)
          .intercept {
            supEpoch ! CrashForEpochTest
          }
        List(memberA, memberB, memberC).foreach(m => supEpoch ! MemberUp(m))
        supEpoch ! LeaderChanged(Some(memberA.address))
        supEpoch ! UnreachableMember(memberC)
        supEpoch ! SplitBrainResolver.Tick
        expectMsg(DownCalled(memberC.address))
        supEpoch ! MemberDowned(downed(memberC))

        // Pre-restart timed-out release #2 now completes late with true: must mark releaseLeaseUncertain = true
        // rather than treating it as a current-epoch release and clearing releaseLeaseUncertain!
        EventFilter
          .warning(
            pattern = ".*late successful completion for timed-out lease release attempt.*",
            occurrences = 1)
          .intercept {
            timedOutReleasePromise.success(true)
          }

        // Even while stale cached checkLease() still returns true, next decision MUST explicitly call acquire()!
        epochLease.setNextCheckLeaseResult(true)
        epochLease.setNextAcquireResult(Future.successful(true))
        supEpoch ! UnreachableMember(memberB)
        supEpoch ! SplitBrainResolver.Tick
        epochLease.probe.expectMsgType[TestLease.AcquireReq]
        expectMsg(DownCalled(memberB.address))
      } finally {
        system.stop(supEpoch)
      }
    }

    "handle StaticQuorum surge-2 vs one-at-a-time rolling upgrades and KeepOldest/KeepMajority unreachable Joining nodes without unnecessary DownAll" in {
      // 1. StaticQuorum (5 Up nodes, quorum-size = 3):
      // One-at-a-time upgrade (A Leaving, B/C/D Up reachable; E crashed, F Joining unreachable) -> DownUnreachable
      val sqOneAtATime = new StaticQuorum(selfDc, quorumSize = 3, role = None, memberB.uniqueAddress)
      val fJoining = joining(memberF)
      val gJoining = joining(memberG)
      List(leaving(memberA), memberB, memberC, memberD, memberE, fJoining).foreach(sqOneAtATime.add)
      List(memberE, fJoining).foreach(sqOneAtATime.addUnreachable)
      sqOneAtATime.decide() should ===(DownUnreachable)
      sqOneAtATime.nodesToDown() should ===(Set(memberE.uniqueAddress, fJoining.uniqueAddress))

      // Surge-2 upgrade (A, B Leaving, C, D Up reachable; E Up + F, G Joining unreachable) -> DownAll for safety
      val sqSurge2 = new StaticQuorum(selfDc, quorumSize = 3, role = None, memberC.uniqueAddress)
      List(leaving(memberA), leaving(memberB), memberC, memberD, memberE, fJoining, gJoining).foreach(sqSurge2.add)
      List(memberE, fJoining, gJoining).foreach(sqSurge2.addUnreachable)
      sqSurge2.decide() should ===(DownAll)

      // 2. KeepOldest (down-if-alone = on) and KeepMajority with 1 Up node + 2 unreachable Joining nodes:
      // Because no Up/Leaving member is unreachable in selfDc, the unreachable Joining nodes cannot be promoted to Up
      // on the other side; SBR downs only the unreachable Joining nodes and keeps the single Up node running.
      new SetupKeepOldest(
        stableAfter = Duration.Zero,
        memberA.uniqueAddress,
        downIfAlone = true,
        role = None) {
        val bJoining = joining(memberB)
        val cJoining = joining(memberC)
        memberUp(memberA)
        a ! MemberJoined(bJoining)
        a ! MemberJoined(cJoining)
        leader(memberA)
        unreachable(bJoining, cJoining)
        tick()
        expectDownCalled(bJoining, cJoining)
        stop()
      }

      val kmSingleUp = new KeepMajority(selfDc, role = None, memberA.uniqueAddress)
      List(memberA, joining(memberB), joining(memberC)).foreach(kmSingleUp.add)
      List(joining(memberB), joining(memberC)).foreach(kmSingleUp.addUnreachable)
      kmSingleUp.decide() should ===(DownUnreachable)
      kmSingleUp.nodesToDown() should ===(Set(memberB.uniqueAddress, memberC.uniqueAddress))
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
