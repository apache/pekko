/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2017-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.cluster

import scala.collection.immutable.SortedSet

import org.apache.pekko
import pekko.actor.Address
import pekko.cluster.MemberStatus.Up

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class MembershipStateSpec extends AnyWordSpec with Matchers {
  // DC-a is in reverse age order
  val a1 = TestMember(Address("pekko", "sys", "a4", 7355), Up, 1, "dc-a")
  val a2 = TestMember(Address("pekko", "sys", "a3", 7355), Up, 2, "dc-a")
  val a3 = TestMember(Address("pekko", "sys", "a2", 7355), Up, 3, "dc-a")
  val a4 = TestMember(Address("pekko", "sys", "a1", 7355), Up, 4, "dc-a")

  // DC-b it is the first and the last that are the oldest
  val b1 = TestMember(Address("pekko", "sys", "b3", 7355), Up, 1, "dc-b")
  val b3 = TestMember(Address("pekko", "sys", "b2", 7355), Up, 3, "dc-b")
  // Won't be replaced by b3
  val b2 = TestMember(Address("pekko", "sys", "b1", 7355), Up, 2, "dc-b")
  // for the case that we don't replace it ever
  val bOldest = TestMember(Address("pekko", "sys", "b0", 7355), Up, 0, "dc-b")

  "Membership state" must {
    "sort by upNumber for oldest top members" in {
      val gossip = Gossip(SortedSet(a1, a2, a3, a4, b1, b2, b3, bOldest))
      val membershipState = MembershipState(gossip, a1.uniqueAddress, "dc-a", 2)

      membershipState.ageSortedTopOldestMembersPerDc should equal(
        Map("dc-a" -> SortedSet(a1, a2), "dc-b" -> SortedSet(bOldest, b1)))
    }

    "find two oldest as targets for Exiting change" in {
      val a1Exiting = a1.copy(MemberStatus.Leaving).copy(MemberStatus.Exiting)
      val gossip = Gossip(SortedSet(a1Exiting, a2, a3, a4))
      val membershipState = MembershipState(gossip, a1.uniqueAddress, "dc-a", 2)

      membershipState.gossipTargetsForExitingMembers(Set(a1Exiting)) should ===(Set(a1Exiting, a2))
    }

    "find two oldest in DC as targets for Exiting change" in {
      val a4Exiting = a4.copy(MemberStatus.Leaving).copy(MemberStatus.Exiting)
      val gossip = Gossip(SortedSet(a2, a3, a4Exiting, b1, b2))
      val membershipState = MembershipState(gossip, a1.uniqueAddress, "dc-a", 2)

      membershipState.gossipTargetsForExitingMembers(Set(a4Exiting)) should ===(Set(a2, a3))
    }

    "find two oldest per role as targets for Exiting change" in {
      val a5 = TestMember(
        Address("pekko", "sys", "a5", 7355),
        MemberStatus.Exiting,
        roles = Set("role1", "role2"),
        upNumber = 5,
        dataCenter = "dc-a")
      val a6 = TestMember(
        Address("pekko", "sys", "a6", 7355),
        MemberStatus.Exiting,
        roles = Set("role1", "role3"),
        upNumber = 6,
        dataCenter = "dc-a")
      val a7 = TestMember(
        Address("pekko", "sys", "a7", 7355),
        MemberStatus.Exiting,
        roles = Set("role1"),
        upNumber = 7,
        dataCenter = "dc-a")
      val a8 = TestMember(
        Address("pekko", "sys", "a8", 7355),
        MemberStatus.Exiting,
        roles = Set("role1"),
        upNumber = 8,
        dataCenter = "dc-a")
      val a9 = TestMember(
        Address("pekko", "sys", "a9", 7355),
        MemberStatus.Exiting,
        roles = Set("role2"),
        upNumber = 9,
        dataCenter = "dc-a")
      val b5 = TestMember(
        Address("pekko", "sys", "b5", 7355),
        MemberStatus.Exiting,
        roles = Set("role1"),
        upNumber = 5,
        dataCenter = "dc-b")
      val b6 = TestMember(
        Address("pekko", "sys", "b6", 7355),
        MemberStatus.Exiting,
        roles = Set("role2"),
        upNumber = 6,
        dataCenter = "dc-b")
      val theExiting = Set(a5, a6)
      val gossip = Gossip(SortedSet(a1, a2, a3, a4, a5, a6, a7, a8, a9, b1, b2, b3, b5, b6))
      val membershipState = MembershipState(gossip, a1.uniqueAddress, "dc-a", 2)

      membershipState.gossipTargetsForExitingMembers(theExiting) should ===(Set(a1, a2, a5, a6, a9))
    }

    "not need gossip speedup in a healthy converged multi-DC cluster" in {
      val gossip = Gossip(SortedSet(a1, a2, b1, b2))
        .seen(a1.uniqueAddress)
        .seen(a2.uniqueAddress)
        .seen(b1.uniqueAddress)
        .seen(b2.uniqueAddress)
      val membershipState = MembershipState(gossip, a1.uniqueAddress, "dc-a", 2)

      membershipState.isGossipSpeedupNeeded should ===(false)
    }

    "not need gossip speedup when only a remote-DC member is Down" in {
      val b2Down = b2.copy(MemberStatus.Down)
      val gossip = Gossip(SortedSet(a1, a2, b1, b2Down))
        .seen(a1.uniqueAddress)
        .seen(a2.uniqueAddress)
        .seen(b1.uniqueAddress)
      val membershipState = MembershipState(gossip, a1.uniqueAddress, "dc-a", 2)

      membershipState.isGossipSpeedupNeeded should ===(false)
    }

    "need gossip speedup in a multi-DC cluster when a local-DC member is Down" in {
      val a2Down = a2.copy(MemberStatus.Down)
      val gossip = Gossip(SortedSet(a1, a2Down, b1, b2))
        .seen(a1.uniqueAddress)
        .seen(b1.uniqueAddress)
        .seen(b2.uniqueAddress)
      val membershipState = MembershipState(gossip, a1.uniqueAddress, "dc-a", 2)

      membershipState.isGossipSpeedupNeeded should ===(true)
    }

    "need gossip speedup in a multi-DC cluster when fewer than half of local-DC members have seen the gossip" in {
      val gossip = Gossip(SortedSet(a1, a2, a3, a4, b1, b2))
        .seen(a1.uniqueAddress)
        .seen(b1.uniqueAddress)
        .seen(b2.uniqueAddress)
      val membershipState = MembershipState(gossip, a1.uniqueAddress, "dc-a", 2)

      membershipState.isGossipSpeedupNeeded should ===(true)
    }

    "need gossip speedup for odd-sized clusters and data centers when strictly fewer than half have seen the gossip" in {
      val a5 = TestMember(Address("pekko", "sys", "a5", 7355), Up, 5, "dc-a")

      // 3-node local DC in multi-DC cluster: 1 of 3 seen -> true, 2 of 3 seen -> false
      val multiDc3OneSeen = Gossip(SortedSet(a1, a2, a3, b1, b2))
        .seen(a1.uniqueAddress)
        .seen(b1.uniqueAddress)
        .seen(b2.uniqueAddress)
      MembershipState(multiDc3OneSeen, a1.uniqueAddress, "dc-a", 2).isGossipSpeedupNeeded should ===(true)

      val multiDc3TwoSeen = multiDc3OneSeen.seen(a2.uniqueAddress)
      MembershipState(multiDc3TwoSeen, a1.uniqueAddress, "dc-a", 2).isGossipSpeedupNeeded should ===(false)

      // 5-node local DC in multi-DC cluster: 2 of 5 seen -> true, 3 of 5 seen -> false
      val multiDc5TwoSeen = Gossip(SortedSet(a1, a2, a3, a4, a5, b1, b2))
        .seen(a1.uniqueAddress)
        .seen(a2.uniqueAddress)
        .seen(b1.uniqueAddress)
        .seen(b2.uniqueAddress)
      MembershipState(multiDc5TwoSeen, a1.uniqueAddress, "dc-a", 2).isGossipSpeedupNeeded should ===(true)

      val multiDc5ThreeSeen = multiDc5TwoSeen.seen(a3.uniqueAddress)
      MembershipState(multiDc5ThreeSeen, a1.uniqueAddress, "dc-a", 2).isGossipSpeedupNeeded should ===(false)

      // 3-node single-DC cluster: 1 of 3 seen -> true, 2 of 3 seen -> false
      val singleDc3OneSeen = Gossip(SortedSet(a1, a2, a3)).seen(a1.uniqueAddress)
      MembershipState(singleDc3OneSeen, a1.uniqueAddress, "dc-a", 2).isGossipSpeedupNeeded should ===(true)

      val singleDc3TwoSeen = singleDc3OneSeen.seen(a2.uniqueAddress)
      MembershipState(singleDc3TwoSeen, a1.uniqueAddress, "dc-a", 2).isGossipSpeedupNeeded should ===(false)

      // 5-node single-DC cluster: 2 of 5 seen -> true, 3 of 5 seen -> false
      val singleDc5TwoSeen = Gossip(SortedSet(a1, a2, a3, a4, a5))
        .seen(a1.uniqueAddress)
        .seen(a2.uniqueAddress)
      MembershipState(singleDc5TwoSeen, a1.uniqueAddress, "dc-a", 2).isGossipSpeedupNeeded should ===(true)

      val singleDc5ThreeSeen = singleDc5TwoSeen.seen(a3.uniqueAddress)
      MembershipState(singleDc5ThreeSeen, a1.uniqueAddress, "dc-a", 2).isGossipSpeedupNeeded should ===(false)
    }

    "count seen members across all data centers until local data center has a convergence member" in {
      val a5 = TestMember(Address("pekko", "sys", "a5", 7355), Up, 5, "dc-a")
      val b1Joining = TestMember(Address("pekko", "sys", "b3", 7355), MemberStatus.Joining, 1, "dc-b")
      val b1WeaklyUp = TestMember(Address("pekko", "sys", "b3", 7355), MemberStatus.WeaklyUp, 1, "dc-b")
      val b2Joining = TestMember(Address("pekko", "sys", "b1", 7355), MemberStatus.Joining, 2, "dc-b")

      // 5 Up in dc-a + first dc-b node Joining (6 total): speeds up at 1/6 and 2/6, stops at 3/6
      val joining1Seen = Gossip(SortedSet(a1, a2, a3, a4, a5, b1Joining)).seen(b1Joining.uniqueAddress)
      MembershipState(joining1Seen, b1Joining.uniqueAddress, "dc-b", 2).isGossipSpeedupNeeded should ===(true)

      val joining2Seen = joining1Seen.seen(a1.uniqueAddress)
      MembershipState(joining2Seen, b1Joining.uniqueAddress, "dc-b", 2).isGossipSpeedupNeeded should ===(true)

      val joining3Seen = joining2Seen.seen(a2.uniqueAddress)
      MembershipState(joining3Seen, b1Joining.uniqueAddress, "dc-b", 2).isGossipSpeedupNeeded should ===(false)

      // WeaklyUp first member in dc-b follows the same global seen count
      val weaklyUp1Seen = Gossip(SortedSet(a1, a2, a3, a4, a5, b1WeaklyUp)).seen(b1WeaklyUp.uniqueAddress)
      MembershipState(weaklyUp1Seen, b1WeaklyUp.uniqueAddress, "dc-b", 2).isGossipSpeedupNeeded should ===(true)

      // Concurrent merge with 2 Joining nodes in dc-b + 3 Up in dc-a (5 total): seen={b1} is 1/5 -> true
      val concurrentJoin = Gossip(SortedSet(a1, a2, a3, b1Joining, b2Joining)).seen(b1Joining.uniqueAddress)
      MembershipState(concurrentJoin, b1Joining.uniqueAddress, "dc-b", 2).isGossipSpeedupNeeded should ===(true)

      // Remote-DC Down does not trigger speedup on a bootstrapping DC once >= half globally have seen the gossip
      val remoteDownHalfSeen = Gossip(SortedSet(a1, a2, a3, a4, a5.copy(MemberStatus.Down), b1Joining))
        .seen(a1.uniqueAddress)
        .seen(a2.uniqueAddress)
        .seen(b1Joining.uniqueAddress)
      MembershipState(remoteDownHalfSeen, b1Joining.uniqueAddress, "dc-b", 2).isGossipSpeedupNeeded should ===(false)

      // Once b1 moves to Up, dc-b has a convergence member and switches to local-DC seen counting
      val b1UpOnlyLocalSeen = Gossip(SortedSet(a1, a2, a3, a4, a5, b1)).seen(b1.uniqueAddress)
      MembershipState(b1UpOnlyLocalSeen, b1.uniqueAddress, "dc-b", 2).isGossipSpeedupNeeded should ===(false)
    }

    "compute gossip speedup accurately in a single-DC cluster" in {
      val singletonUnseen = Gossip(SortedSet(a1))
      MembershipState(singletonUnseen, a1.uniqueAddress, "dc-a", 2).isGossipSpeedupNeeded should ===(false)

      val convergedGossip = Gossip(SortedSet(a1, a2, a3, a4))
        .seen(a1.uniqueAddress)
        .seen(a2.uniqueAddress)
      MembershipState(convergedGossip, a1.uniqueAddress, "dc-a", 2).isGossipSpeedupNeeded should ===(false)

      val unseenGossip = Gossip(SortedSet(a1, a2, a3, a4)).seen(a1.uniqueAddress)
      MembershipState(unseenGossip, a1.uniqueAddress, "dc-a", 2).isGossipSpeedupNeeded should ===(true)

      val downGossip = Gossip(SortedSet(a1, a2.copy(MemberStatus.Down), a3, a4))
        .seen(a1.uniqueAddress)
        .seen(a3.uniqueAddress)
        .seen(a4.uniqueAddress)
      MembershipState(downGossip, a1.uniqueAddress, "dc-a", 2).isGossipSpeedupNeeded should ===(true)
    }
  }
}
