/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.cluster.ddata

import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.Actor
import pekko.actor.ActorSystem
import pekko.actor.Address
import pekko.actor.Props
import pekko.cluster.Cluster
import pekko.cluster.ClusterEvent.MemberRemoved
import pekko.cluster.ClusterEvent.MemberUp
import pekko.cluster.ClusterSettings
import pekko.cluster.Member
import pekko.cluster.MemberStatus
import pekko.cluster.UniqueAddress
import pekko.cluster.ddata.DurableStore.DurableDataEnvelope
import pekko.cluster.ddata.DurableStore.LoadAll
import pekko.cluster.ddata.DurableStore.LoadAllCompleted
import pekko.cluster.ddata.DurableStore.LoadData
import pekko.cluster.ddata.DurableStore.Store
import pekko.cluster.ddata.PruningState.PruningInitialized
import pekko.cluster.ddata.PruningState.PruningPerformed
import pekko.cluster.ddata.Replicator.Internal
import pekko.cluster.ddata.Replicator.Internal.DataEnvelope
import pekko.cluster.ddata.Replicator.Internal.Delta
import pekko.cluster.ddata.Replicator.Internal.DeltaPropagation
import pekko.testkit.PekkoSpec
import pekko.testkit.TestProbe
import pekko.util.Version

import com.typesafe.config.ConfigFactory

class ReplicatorPruningDeltaSpec
    extends PekkoSpec(ConfigFactory.parseString("""
      pekko.actor.provider = cluster
      pekko.remote.classic.netty.tcp.port = 0
      pekko.remote.classic.netty.tcp.hostname = 127.0.0.1
      pekko.remote.artery.canonical.port = 0
      pekko.remote.artery.canonical.hostname = 127.0.0.1
      pekko.cluster.jmx.multi-mbeans-in-same-jvm = on
      pekko.cluster.roles = [replica]
      pekko.cluster.distributed-data.gossip-interval = 100s
      pekko.cluster.distributed-data.pruning-interval = 100s
    """)) {

  private val cluster = Cluster(system)

  override protected def atStartup(): Unit = {
    cluster.join(cluster.selfAddress)
    awaitAssert(cluster.selfMember.status shouldEqual MemberStatus.Up)
  }

  private def memberOn(port: Int): Member =
    Member(
      UniqueAddress(Address(cluster.selfAddress.protocol, system.name, "127.0.0.1", port), port.toLong),
      Set("replica", ClusterSettings.DcRolePrefix + cluster.settings.SelfDataCenter),
      Version.Zero).copy(MemberStatus.Up)

  private def withReplicator(test: (pekko.actor.ActorRef, TestProbe) => Unit): Unit = {
    val probe = TestProbe()
    val settings = ReplicatorSettings(system)
      .withRole("replica")
      .withGossipInterval(100.seconds)
      .withPruning(100.seconds, 1.second)
    val replicator = system.actorOf(Replicator.props(settings))
    probe.send(replicator, Replicator.GetReplicaCount)
    probe.expectMsg(Replicator.ReplicaCount(1))
    try test(replicator, probe)
    finally {
      val term = TestProbe()
      term.watch(replicator)
      system.stop(replicator)
      term.expectTerminated(replicator)
    }
  }

  "Replicator delta propagation with removed-node pruning" must {

    "clean deltas arriving on a fresh peer under PruningPerformed and prevent post-expiry corruption" in
    withReplicator {
      (replicator, probe) =>
        val removed = memberOn(21001)
        val owner = memberOn(21002)
        probe.send(replicator, MemberUp(owner))

        val obsoleteFuture = System.currentTimeMillis() + 3600 * 1000
        val mapKey = PNCounterMapKey[String]("fresh-peer-map")
        val setKey = ORSetKey[String]("fresh-peer-set")

        val prePrunedMap = PNCounterMap.empty[String].increment(removed.uniqueAddress, "k", 10).resetDelta
        val prePrunedMapDelta = prePrunedMap.increment(owner.uniqueAddress, "k", 5).delta.get
        val prePrunedSet = ORSet.empty[String].add(removed.uniqueAddress, "x").resetDelta
        val prePrunedSetDelta = prePrunedSet.clear().delta.get

        val pruningMap = Map[UniqueAddress, PruningState](removed.uniqueAddress -> PruningPerformed(obsoleteFuture))
        probe.send(
          replicator,
          DeltaPropagation(
            owner.uniqueAddress,
            reply = true,
            Map(
              mapKey.id -> Delta(DataEnvelope(prePrunedMapDelta, pruningMap), 1L, 1L),
              setKey.id -> Delta(DataEnvelope(prePrunedSetDelta, pruningMap), 1L, 1L))))
        probe.expectMsg(Internal.WriteAck)
        probe.expectMsg(Internal.WriteAck)

        probe.send(replicator, Replicator.Get(mapKey, Replicator.ReadLocal))
        val storedMap = probe.expectMsgType[Replicator.GetSuccess[PNCounterMap[String]]].get(mapKey)
        storedMap.modifiedByNodes should not contain removed.uniqueAddress

        probe.send(replicator, Replicator.Get(setKey, Replicator.ReadLocal))
        val storedSet = probe.expectMsgType[Replicator.GetSuccess[ORSet[String]]].get(setKey)
        storedSet.modifiedByNodes should not contain removed.uniqueAddress

        // After marker expiry, merging owner's pruned full state (no marker) must yield exact value with no double count
        val ownerPrunedMap = prePrunedMap.increment(owner.uniqueAddress, "k", 5).resetDelta
          .prune(removed.uniqueAddress, owner.uniqueAddress)
        probe.send(replicator, Internal.Write(mapKey.id, DataEnvelope(ownerPrunedMap), Some(owner.uniqueAddress)))
        probe.expectMsg(Internal.WriteAck)

        probe.send(replicator, Replicator.Get(mapKey, Replicator.ReadLocal))
        val finalMap = probe.expectMsgType[Replicator.GetSuccess[PNCounterMap[String]]].get(mapKey)
        finalMap.get("k") should ===(Some(BigInt(15)))
        finalMap.modifiedByNodes should ===(Set(owner.uniqueAddress))
    }

    "clean deltas from an unpruned surviving writer on an already-pruned replica" in withReplicator {
      (replicator, probe) =>
        val removed = memberOn(21003)
        val writerD = memberOn(21004)
        probe.send(replicator, MemberUp(writerD))

        val selfUA = cluster.selfUniqueAddress
        val obsoleteFuture = System.currentTimeMillis() + 3600 * 1000
        val mapKey = PNCounterMapKey[String]("owner-pruned-map")
        val setKey = ORSetKey[String]("owner-pruned-set")

        val baseMap = PNCounterMap.empty[String].increment(removed.uniqueAddress, "k", 10).resetDelta
        val prunedMap = baseMap.increment(selfUA, "k", 5).resetDelta.prune(removed.uniqueAddress, selfUA)
        val baseSet =
          ORSet.empty[String].add(removed.uniqueAddress, "deleted").add(removed.uniqueAddress, "kept").resetDelta
        val prunedSet = baseSet.remove(selfUA, "deleted").resetDelta.prune(removed.uniqueAddress, selfUA)

        val pruningMap = Map[UniqueAddress, PruningState](removed.uniqueAddress -> PruningPerformed(obsoleteFuture))
        probe.send(replicator, Internal.Write(mapKey.id, DataEnvelope(prunedMap, pruningMap), Some(selfUA)))
        probe.expectMsg(Internal.WriteAck)
        probe.send(replicator, Internal.Write(setKey.id, DataEnvelope(prunedSet, pruningMap), Some(selfUA)))
        probe.expectMsg(Internal.WriteAck)

        // Unpruned writerD increments map (+1) and sends stale ORSet AddDeltaOp carrying removed's dot for "deleted"
        val mapDeltaFromD = baseMap.increment(writerD.uniqueAddress, "k", 1).delta.get
        val setDeltaFromD = ORSet.empty[String].add(removed.uniqueAddress, "deleted").delta.get
        probe.send(
          replicator,
          DeltaPropagation(
            writerD.uniqueAddress,
            reply = true,
            Map(
              mapKey.id -> Delta(DataEnvelope(mapDeltaFromD), 1L, 1L),
              setKey.id -> Delta(DataEnvelope(setDeltaFromD), 1L, 1L))))
        probe.expectMsg(Internal.WriteAck)
        probe.expectMsg(Internal.WriteAck)

        probe.send(replicator, Replicator.Get(mapKey, Replicator.ReadLocal))
        val resMap = probe.expectMsgType[Replicator.GetSuccess[PNCounterMap[String]]].get(mapKey)
        resMap.get("k") should ===(Some(BigInt(16)))
        resMap.modifiedByNodes should ===(Set(selfUA, writerD.uniqueAddress))

        probe.send(replicator, Replicator.Get(setKey, Replicator.ReadLocal))
        val resSet = probe.expectMsgType[Replicator.GetSuccess[ORSet[String]]].get(setKey)
        resSet.elements should ===(Set("kept"))
        resSet.modifiedByNodes should ===(Set(selfUA))
    }

    "invalidate queued pre-pruning deltas with NoDeltaPlaceholder when performing pruning" in withReplicator {
      (replicator, probe) =>
        val removed = memberOn(21005)
        val selfUA = cluster.selfUniqueAddress
        val mapKey = PNCounterMapKey[String]("sender-pruned-map")

        // Seed entry with removed node's increment and record a pre-pruning local update (delta seqNr = 1)
        val seedMap = PNCounterMap.empty[String].increment(removed.uniqueAddress, "k", 10).resetDelta
        probe.send(replicator, Internal.Write(mapKey.id, DataEnvelope(seedMap), Some(selfUA)))
        probe.expectMsg(Internal.WriteAck)

        probe.send(
          replicator,
          Replicator.Update(mapKey, PNCounterMap.empty[String], Replicator.WriteLocal)(
            _.increment(selfUA, "k", 5)))
        probe.expectMsg(Replicator.UpdateSuccess(mapKey, None))

        // Read envelope before pruning: deltaVersions(selfUA) == 1
        probe.send(replicator, Internal.Read(mapKey.id, Some(selfUA)))
        val beforeEnv = probe.expectMsgType[Internal.ReadResult].envelope.get
        beforeEnv.deltaVersions.versionAt(selfUA) should ===(1L)

        // Transition removed node through PruningInitialized -> performRemovedNodePruning
        probe.send(replicator, MemberRemoved(removed.copy(MemberStatus.Removed), MemberStatus.Exiting))
        val initEnv = beforeEnv.copy(
          pruning = Map(removed.uniqueAddress -> PruningInitialized(selfUA, Set(selfUA.address))))
        probe.send(replicator, Internal.Write(mapKey.id, initEnv, Some(selfUA)))
        probe.expectMsg(Internal.WriteAck)

        probe.send(replicator, Internal.RemovedNodePruningTick)

        probe.send(replicator, Internal.Read(mapKey.id, Some(selfUA)))
        val afterEnv = probe.expectMsgType[Internal.ReadResult].envelope.get
        afterEnv.pruning.get(removed.uniqueAddress) should matchPattern { case Some(_: PruningPerformed) => }
        afterEnv.data.asInstanceOf[PNCounterMap[String]].get("k") should ===(Some(BigInt(15)))
        afterEnv.data.asInstanceOf[PNCounterMap[String]].modifiedByNodes should ===(Set(selfUA))
        // NoDeltaPlaceholder recorded on pruning advances selfUA's delta sequence number (1 -> 2),
        // collapsing queued pre-pruning deltas and forcing lagging peers to sync the pruned full state first.
        afterEnv.deltaVersions.versionAt(selfUA) should ===(2L)
    }

    "fence fresh peer delta sequence number on first PruningPerformed so unpruned peers cannot lose folded state" in {
      val removedR = memberOn(21006)
      val leaderA = memberOn(21007)
      val freshPeerC = memberOn(21008)
      val selfUA = cluster.selfUniqueAddress
      val obsoleteFuture = System.currentTimeMillis() + 3600 * 1000
      val mapKey = PNCounterMapKey[String]("four-node-causal-fence")

      val unprunedByR = PNCounterMap.empty[String].increment(removedR.uniqueAddress, "keptKey", 5).resetDelta
      val prunedByLeader = unprunedByR.prune(removedR.uniqueAddress, leaderA.uniqueAddress)
      val pruningMap = Map[UniqueAddress, PruningState](removedR.uniqueAddress -> PruningPerformed(obsoleteFuture))

      // Step 1: freshPeerC starts with None, receives leaderA's pruned full state, then performs a local update.
      var emittedFromSeqNr = 0L
      withReplicator { (freshCReplicator, probe) =>
        probe.send(freshCReplicator, MemberUp(leaderA))
        probe.send(
          freshCReplicator,
          Internal.Write(mapKey.id, DataEnvelope(prunedByLeader, pruningMap), Some(leaderA.uniqueAddress)))
        probe.expectMsg(Internal.WriteAck)

        // Receiving PruningPerformed on None must record NoDeltaPlaceholder (seqNr = 1).
        probe.send(freshCReplicator, Internal.Read(mapKey.id, Some(selfUA)))
        val envAfterGossip = probe.expectMsgType[Internal.ReadResult].envelope.get
        envAfterGossip.deltaVersions.versionAt(selfUA) should ===(1L)

        // Fresh peer then increments "fromC" -> its first real delta must start at seqNr = 2.
        probe.send(
          freshCReplicator,
          Replicator.Update(mapKey, PNCounterMap.empty[String], Replicator.WriteLocal)(
            _.increment(selfUA, "fromC", 1)))
        probe.expectMsg(Replicator.UpdateSuccess(mapKey, None))

        probe.send(freshCReplicator, Internal.Read(mapKey.id, Some(selfUA)))
        val envAfterUpdate = probe.expectMsgType[Internal.ReadResult].envelope.get
        emittedFromSeqNr = envAfterUpdate.deltaVersions.versionAt(selfUA)
        emittedFromSeqNr should ===(2L)
      }

      // Step 2: unprunedPeerB still holds removedR's "keptKey" -> 5 and has seenSeqC = 0.
      // Receiving freshPeerC's delta carrying PruningPerformed(removedR) must be DeltaNack'd (2 > 0 + 1),
      // preserving "keptKey" -> 5 until full-state gossip delivers leaderA's folded value.
      withReplicator { (unprunedBReplicator, probe) =>
        probe.send(unprunedBReplicator, MemberUp(freshPeerC))
        probe.send(unprunedBReplicator, Internal.Write(mapKey.id, DataEnvelope(unprunedByR), Some(selfUA)))
        probe.expectMsg(Internal.WriteAck)

        val deltaFromC = prunedByLeader.increment(freshPeerC.uniqueAddress, "fromC", 1).delta.get
        probe.send(
          unprunedBReplicator,
          DeltaPropagation(
            freshPeerC.uniqueAddress,
            reply = true,
            Map(mapKey.id -> Delta(DataEnvelope(deltaFromC, pruningMap), emittedFromSeqNr, emittedFromSeqNr))))
        probe.expectMsg(Internal.DeltaNack)

        probe.send(unprunedBReplicator, Replicator.Get(mapKey, Replicator.ReadLocal))
        val storedOnB = probe.expectMsgType[Replicator.GetSuccess[PNCounterMap[String]]].get(mapKey)
        storedOnB.get("keptKey") should ===(Some(BigInt(5)))
      }
    }

    "keep an ORSet element added by the removed node on an unpruned peer until the pruned full state arrives" in
    withReplicator {
      (replicator, probe) =>
        val removed = memberOn(21011)
        val owner = memberOn(21012)
        probe.send(replicator, MemberUp(owner))

        val selfUA = cluster.selfUniqueAddress
        val obsoleteFuture = System.currentTimeMillis() + 3600 * 1000
        val setKey = ORSetKey[String]("unpruned-peer-set")
        val pruningMap = Map[UniqueAddress, PruningState](removed.uniqueAddress -> PruningPerformed(obsoleteFuture))

        // This peer has not pruned yet: the only birth dot of "x" is from the removed node.
        val unpruned = ORSet.empty[String].add(removed.uniqueAddress, "x").resetDelta
        probe.send(replicator, Internal.Write(setKey.id, DataEnvelope(unpruned), Some(selfUA)))
        probe.expectMsg(Internal.WriteAck)

        val changedProbe = TestProbe()
        replicator.tell(Replicator.Subscribe(setKey, changedProbe.ref), changedProbe.ref)
        replicator ! Replicator.FlushChanges
        changedProbe.expectMsgType[Replicator.Changed[ORSet[String]]].get(setKey).elements should ===(Set("x"))

        // The owner pruned (which re-homes "x" to the owner) and then added "y". Its first delta after pruning
        // has seqNr 2, because pruning recorded a NoDeltaPlaceholder as seqNr 1. That delta carries the
        // PruningPerformed marker but not the re-added "x", so applying it here would clean "x" away.
        val prunedByOwner = unpruned.prune(removed.uniqueAddress, owner.uniqueAddress)
        val updatedByOwner = prunedByOwner.add(owner.uniqueAddress, "y")
        probe.send(
          replicator,
          DeltaPropagation(
            owner.uniqueAddress,
            reply = true,
            Map(setKey.id -> Delta(DataEnvelope(updatedByOwner.delta.get, pruningMap), 2L, 2L))))
        probe.expectMsg(Internal.DeltaNack)

        probe.send(replicator, Replicator.Get(setKey, Replicator.ReadLocal))
        probe.expectMsgType[Replicator.GetSuccess[ORSet[String]]].get(setKey).elements should ===(Set("x"))
        replicator ! Replicator.FlushChanges
        changedProbe.expectNoMessage(100.millis)

        // The owner's full state carries both the marker and the re-added "x": subscribers go straight from
        // Set("x") to Set("x", "y") without seeing "x" removed.
        probe.send(
          replicator,
          Internal.Write(setKey.id, DataEnvelope(updatedByOwner.resetDelta, pruningMap), Some(owner.uniqueAddress)))
        probe.expectMsg(Internal.WriteAck)

        replicator ! Replicator.FlushChanges
        val changed = changedProbe.expectMsgType[Replicator.Changed[ORSet[String]]].get(setKey)
        changed.elements should ===(Set("x", "y"))
        changed.modifiedByNodes should ===(Set(owner.uniqueAddress))
        changedProbe.expectNoMessage(100.millis)
    }

    "avoid redundant durable Store writes on LoadData for already-clean entries with active PruningPerformed" in {
      val removedR = memberOn(21009)
      val leaderA = memberOn(21010)
      val obsoleteFuture = System.currentTimeMillis() + 3600 * 1000

      val cleanKey = PNCounterMapKey[String]("durable-clean-pruned")
      val dirtyKey = PNCounterMapKey[String]("durable-dirty-pruned")
      val sentinelKey = GCounterKey("durable-sentinel")

      val pruningMap = Map[UniqueAddress, PruningState](removedR.uniqueAddress -> PruningPerformed(obsoleteFuture))
      val cleanData = PNCounterMap.empty[String].increment(leaderA.uniqueAddress, "k", 5).resetDelta
      val dirtyData = PNCounterMap.empty[String].increment(removedR.uniqueAddress, "k", 5).resetDelta

      val initialLoad = Map(
        cleanKey.id -> new DurableDataEnvelope(DataEnvelope(cleanData, pruningMap)),
        dirtyKey.id -> new DurableDataEnvelope(DataEnvelope(dirtyData, pruningMap)))

      val durableProbe = TestProbe()
      val storeProps = Props(new Actor {
        override def receive: Receive = {
          case LoadAll =>
            sender() ! LoadData(initialLoad)
            sender() ! LoadAllCompleted
          case s: Store =>
            durableProbe.ref ! s
            s.reply.foreach(r => r.replyTo ! r.successMsg)
        }
      })

      val probe = TestProbe()
      val settings = ReplicatorSettings(system)
        .withRole("replica")
        .withGossipInterval(100.seconds)
        .withPruning(100.seconds, 1.second)
        .withDurableKeys(Set(cleanKey.id, dirtyKey.id, sentinelKey.id))
        .withDurableStoreProps(storeProps)
      val replicator = system.actorOf(Replicator.props(settings))
      try {
        awaitAssert {
          probe.send(replicator, Replicator.GetReplicaCount)
          probe.expectMsg(Replicator.ReplicaCount(1))
        }

        // Trigger a deterministic sentinel Store after LoadAllCompleted.
        val selfUA = cluster.selfUniqueAddress
        probe.send(replicator,
          Replicator.Update(sentinelKey, GCounter.empty, Replicator.WriteLocal)(_.increment(selfUA, 1)))
        probe.expectMsg(Replicator.UpdateSuccess(sentinelKey, None))

        // Only dirtyKey (which required cleaning) and sentinelKey should be written to durableStore — never cleanKey.
        val firstStore = durableProbe.expectMsgType[Store]
        firstStore.key should ===(dirtyKey.id)
        firstStore.data.data.asInstanceOf[PNCounterMap[String]].modifiedByNodes should not contain
        removedR.uniqueAddress

        val secondStore = durableProbe.expectMsgType[Store]
        secondStore.key should ===(sentinelKey.id)

        // Clean entry was still loaded and fenced for delta propagation.
        probe.send(replicator, Internal.Read(cleanKey.id, Some(selfUA)))
        val loadedClean = probe.expectMsgType[Internal.ReadResult].envelope.get
        loadedClean.data.asInstanceOf[PNCounterMap[String]].get("k") should ===(Some(BigInt(5)))
        loadedClean.deltaVersions.versionAt(selfUA) should ===(1L)
      } finally {
        val term = TestProbe()
        term.watch(replicator)
        system.stop(replicator)
        term.expectTerminated(replicator)
      }
    }

    "preserve folded counts on unpruned peers for non-causal GCounter/PNCounter updates and clean Update deltas before marker expiry" in {
      val peerSystem = ActorSystem(system.name, system.settings.config)
      try {
        val peerCluster = Cluster(peerSystem)
        peerCluster.join(cluster.selfAddress)
        awaitAssert {
          peerCluster.selfMember.status shouldEqual MemberStatus.Up
          cluster.state.members.count(_.status == MemberStatus.Up) should ===(2)
        }

        def startNamedReplicator(
            sys: ActorSystem,
            name: String,
            markerTtl: FiniteDuration = 1.hour): (pekko.actor.ActorRef, TestProbe) = {
          val p = TestProbe()(sys)
          val s = ReplicatorSettings(sys)
            .withRole("replica")
            .withGossipInterval(100.seconds)
            .withPruning(100.seconds, 0.millis)
            .withPruningMarkerTimeToLive(markerTtl, markerTtl)
          val r = sys.actorOf(Replicator.props(s), name)
          p.send(r, Internal.TestFullStateGossip(enabled = false))
          awaitAssert {
            p.send(r, Replicator.GetReplicaCount)
            p.expectMsg(Replicator.ReplicaCount(2))
          }
          (r, p)
        }

        def stopNamedReplicator(sys: ActorSystem, ref: pekko.actor.ActorRef): Unit = {
          val term = TestProbe()(sys)
          term.watch(ref)
          sys.stop(ref)
          term.expectTerminated(ref)
        }

        // 1. Non-causal GCounter WriteAll from a pruned replica must carry folded counts and never regress an unpruned peer
        val (repC, probeC) = startNamedReplicator(system, "ddata-noncausal-gcounter")
        val (repB, probeB) = startNamedReplicator(peerSystem, "ddata-noncausal-gcounter")
        try {
          val removedR = memberOn(21021)
          val ownerA = memberOn(21022)
          val uaC = cluster.selfUniqueAddress
          val uaB = peerCluster.selfUniqueAddress
          val gKey = GCounterKey("noncausal-gcounter-writeall")
          val obsoleteFuture = System.currentTimeMillis() + 3600 * 1000
          val pruningMap = Map[UniqueAddress, PruningState](removedR.uniqueAddress -> PruningPerformed(obsoleteFuture))

          val unprunedG = GCounter.empty.increment(removedR.uniqueAddress, 10).resetDelta
          probeB.send(repB, Internal.Write(gKey.id, DataEnvelope(unprunedG), Some(uaB)))
          probeB.expectMsg(Internal.WriteAck)

          val subB = TestProbe()(peerSystem)
          repB.tell(Replicator.Subscribe(gKey, subB.ref), subB.ref)
          repB ! Replicator.FlushChanges
          subB.expectMsgType[Replicator.Changed[GCounter]].get(gKey).value should ===(BigInt(10))

          val prunedOnC = unprunedG.prune(removedR.uniqueAddress, ownerA.uniqueAddress).resetDelta
          probeC.send(repC, Internal.Write(gKey.id, DataEnvelope(prunedOnC, pruningMap), Some(uaC)))
          probeC.expectMsg(Internal.WriteAck)

          probeC.send(
            repC,
            Replicator.Update(gKey, GCounter.empty, Replicator.WriteAll(3.seconds))(_.increment(uaC, 1)))
          probeC.expectMsg(Replicator.UpdateSuccess(gKey, None))

          repB ! Replicator.FlushChanges
          val changedG = subB.expectMsgType[Replicator.Changed[GCounter]].get(gKey)
          changedG.value should ===(BigInt(11))
          changedG.modifiedByNodes should ===(Set(ownerA.uniqueAddress, uaC))
        } finally {
          stopNamedReplicator(system, repC)
          stopNamedReplicator(peerSystem, repB)
        }

        // 2. 2-node non-causal PNCounter post-pruning decrements via DeltaPropagationTick must preserve folded increments
        val (rep1, probe1) = startNamedReplicator(system, "ddata-noncausal-pncounter")
        val (rep2, probe2) = startNamedReplicator(peerSystem, "ddata-noncausal-pncounter")
        try {
          val isSys1Leader = cluster.state.leader.contains(cluster.selfAddress)
          val (leaderRep, leaderProbe, leaderUA, peerRep, peerProbe, peerUA) =
            if (isSys1Leader) (rep1, probe1, cluster.selfUniqueAddress, rep2, probe2, peerCluster.selfUniqueAddress)
            else (rep2, probe2, peerCluster.selfUniqueAddress, rep1, probe1, cluster.selfUniqueAddress)

          val removedR = memberOn(21023)
          val pnKey = PNCounterKey("noncausal-2node-pncounter")
          val seedPn = PNCounter.empty.increment(removedR.uniqueAddress, 10).resetDelta
          val initEnv = DataEnvelope(
            seedPn,
            pruning = Map(
              removedR.uniqueAddress -> PruningInitialized(leaderUA, Set(leaderUA.address, peerUA.address))))

          leaderProbe.send(leaderRep, Internal.Write(pnKey.id, initEnv, Some(leaderUA)))
          leaderProbe.expectMsg(Internal.WriteAck)
          peerProbe.send(peerRep, Internal.Write(pnKey.id, initEnv, Some(peerUA)))
          peerProbe.expectMsg(Internal.WriteAck)

          leaderProbe.send(leaderRep, MemberRemoved(removedR.copy(MemberStatus.Removed), MemberStatus.Exiting))
          leaderProbe.send(leaderRep, Internal.RemovedNodePruningTick)

          leaderProbe.send(
            leaderRep,
            Replicator.Update(pnKey, PNCounter.empty, Replicator.WriteLocal)(_.decrement(leaderUA, 1)))
          leaderProbe.expectMsg(Replicator.UpdateSuccess(pnKey, None))
          leaderProbe.send(leaderRep, Internal.DeltaPropagationTick)

          leaderProbe.send(
            leaderRep,
            Replicator.Update(pnKey, PNCounter.empty, Replicator.WriteLocal)(_.decrement(leaderUA, 1)))
          leaderProbe.expectMsg(Replicator.UpdateSuccess(pnKey, None))
          leaderProbe.send(leaderRep, Internal.DeltaPropagationTick)

          awaitAssert {
            peerProbe.send(peerRep, Replicator.Get(pnKey, Replicator.ReadLocal))
            val pnOnPeer = peerProbe.expectMsgType[Replicator.GetSuccess[PNCounter]].get(pnKey)
            pnOnPeer.value should ===(BigInt(8))
            pnOnPeer.modifiedByNodes should ===(Set(leaderUA))
          }
        } finally {
          stopNamedReplicator(system, rep1)
          stopNamedReplicator(peerSystem, rep2)
        }

        // 3. receiveUpdate under active PruningPerformed must clean queued delta before marker expires
        val (rep3, probe3) = startNamedReplicator(system, "ddata-update-delta-clean", markerTtl = 150.millis)
        val (rep4, probe4) = startNamedReplicator(peerSystem, "ddata-update-delta-clean", markerTtl = 150.millis)
        try {
          val isSys1Leader = cluster.state.leader.contains(cluster.selfAddress)
          val (leaderRep, leaderProbe, leaderUA, peerRep, peerProbe, peerUA) =
            if (isSys1Leader) (rep3, probe3, cluster.selfUniqueAddress, rep4, probe4, peerCluster.selfUniqueAddress)
            else (rep4, probe4, peerCluster.selfUniqueAddress, rep3, probe3, cluster.selfUniqueAddress)

          val removedR = memberOn(21024)
          val pmKey = PNCounterMapKey[String]("update-delta-cleaned-before-expiry")
          val staleSnapshot = PNCounterMap.empty[String].increment(removedR.uniqueAddress, "k", 10).resetDelta
          val initEnv = DataEnvelope(
            staleSnapshot,
            pruning = Map(
              removedR.uniqueAddress -> PruningInitialized(leaderUA, Set(leaderUA.address, peerUA.address))))

          leaderProbe.send(leaderRep, Internal.Write(pmKey.id, initEnv, Some(leaderUA)))
          leaderProbe.expectMsg(Internal.WriteAck)

          leaderProbe.send(leaderRep, MemberRemoved(removedR.copy(MemberStatus.Removed), MemberStatus.Exiting))
          leaderProbe.send(leaderRep, Internal.RemovedNodePruningTick)
          leaderProbe.send(leaderRep, Internal.DeltaPropagationTick)

          leaderProbe.send(leaderRep, Internal.Read(pmKey.id, Some(leaderUA)))
          val prunedEnv = leaderProbe.expectMsgType[Internal.ReadResult].envelope.get
          peerProbe.send(peerRep, Internal.Write(pmKey.id, prunedEnv, Some(leaderUA)))
          peerProbe.expectMsg(Internal.WriteAck)

          leaderProbe.send(
            leaderRep,
            Replicator.Update(pmKey, PNCounterMap.empty[String], Replicator.WriteLocal)(_ =>
              staleSnapshot.increment(leaderUA, "k", 15)))
          leaderProbe.expectMsg(Replicator.UpdateSuccess(pmKey, None))

          // Wait until marker TTL elapses and deleteObsoletePruningPerformed drops the marker on both replicas
          awaitAssert {
            leaderProbe.send(leaderRep, Internal.RemovedNodePruningTick)
            peerProbe.send(peerRep, Internal.RemovedNodePruningTick)
            leaderProbe.send(leaderRep, Internal.Read(pmKey.id, Some(leaderUA)))
            leaderProbe.expectMsgType[Internal.ReadResult].envelope.get.pruning should ===(
              Map.empty[UniqueAddress, PruningState])
            peerProbe.send(peerRep, Internal.Read(pmKey.id, Some(peerUA)))
            peerProbe.expectMsgType[Internal.ReadResult].envelope.get.pruning should ===(
              Map.empty[UniqueAddress, PruningState])
          }

          leaderProbe.send(leaderRep, Internal.DeltaPropagationTick)
          awaitAssert {
            peerProbe.send(peerRep, Replicator.Get(pmKey, Replicator.ReadLocal))
            val mapOnPeer = peerProbe.expectMsgType[Replicator.GetSuccess[PNCounterMap[String]]].get(pmKey)
            mapOnPeer.get("k") should ===(Some(BigInt(15)))
            mapOnPeer.modifiedByNodes should ===(Set(leaderUA))
          }
        } finally {
          stopNamedReplicator(system, rep3)
          stopNamedReplicator(peerSystem, rep4)
        }
      } finally {
        Cluster(peerSystem).leave(Cluster(peerSystem).selfAddress)
        shutdown(peerSystem)
      }
    }
  }
}
