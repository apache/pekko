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

package org.apache.pekko.cluster.ddata

import org.apache.pekko
import pekko.actor.Address
import pekko.cluster.UniqueAddress
import pekko.cluster.ddata.Replicator.Internal.DataEnvelope

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class DataEnvelopeSpec extends AnyWordSpec with Matchers {
  import PruningState._

  val node1 = UniqueAddress(Address("pekko", "Sys", "localhost", 7354), 1L)
  val node2 = UniqueAddress(node1.address.copy(port = Some(7355)), 2L)
  val node3 = UniqueAddress(node1.address.copy(port = Some(7356)), 3L)
  val node4 = UniqueAddress(node1.address.copy(port = Some(7357)), 4L)
  val obsoleteTimeInFuture = System.currentTimeMillis() + 3600 * 1000
  val oldObsoleteTime = System.currentTimeMillis() - 3600 * 1000

  "DataEnvelope" must {

    "handle pruning transitions" in {
      val g1 = GCounter.empty.increment(node1, 1)
      val d1 = DataEnvelope(g1)

      val d2 = d1.initRemovedNodePruning(node1, node2)
      d2.pruning(node1).isInstanceOf[PruningInitialized] should ===(true)
      d2.pruning(node1).asInstanceOf[PruningInitialized].owner should ===(node2)

      val d3 = d2.addSeen(node3.address)
      d3.pruning(node1).asInstanceOf[PruningInitialized].seen should ===(Set(node3.address))

      val d4 = d3.prune(node1, PruningPerformed(obsoleteTimeInFuture))
      d4.data.asInstanceOf[GCounter].modifiedByNodes should ===(Set(node2))
    }

    "merge correctly" in {
      val g1 = GCounter.empty.increment(node1, 1)
      val d1 = DataEnvelope(g1)
      val g2 = GCounter.empty.increment(node2, 2)
      val d2 = DataEnvelope(g2)

      val d3 = d1.merge(d2)
      d3.data.asInstanceOf[GCounter].value should ===(3)
      d3.data.asInstanceOf[GCounter].modifiedByNodes should ===(Set(node1, node2))
      val d4 = d3.initRemovedNodePruning(node1, node2)
      val d5 = d4.prune(node1, PruningPerformed(obsoleteTimeInFuture))
      d5.data.asInstanceOf[GCounter].modifiedByNodes should ===(Set(node2))

      // late update from node1
      val g11 = g1.increment(node1, 10)
      val d6 = d5.merge(DataEnvelope(g11))
      d6.data.asInstanceOf[GCounter].value should ===(3)
      d6.data.asInstanceOf[GCounter].modifiedByNodes should ===(Set(node2))

      // remove obsolete
      val d7 = d5.copy(pruning = d5.pruning.updated(node1, PruningPerformed(oldObsoleteTime)))
      val d8 = d5.copy(pruning = Map.empty)
      d8.merge(d7).pruning should ===(Map.empty)
      d7.merge(d8).pruning should ===(Map.empty)

      d5.merge(d7).pruning(node1) should ===(PruningPerformed(obsoleteTimeInFuture))
      d7.merge(d5).pruning(node1) should ===(PruningPerformed(obsoleteTimeInFuture))
    }

    "clean ORMap.PutDeltaOp (PNCounterMap) against PruningPerformed without double counting" in {
      val m1 = PNCounterMap.empty[String].increment(node1, "k", 10).resetDelta
      val m2 = m1.increment(node2, "k", 5).resetDelta
      val prunedEnv = DataEnvelope(m2)
        .initRemovedNodePruning(node1, node2)
        .prune(node1, PruningPerformed(obsoleteTimeInFuture))
      prunedEnv.data.asInstanceOf[PNCounterMap[String]].get("k") should ===(Some(BigInt(15)))
      prunedEnv.data.asInstanceOf[PNCounterMap[String]].modifiedByNodes should ===(Set(node2))

      // Surviving writer node3 has not yet observed PruningPerformed(node1) and emits PutDeltaOp carrying node1 -> 10
      val m3Delta = m1.increment(node3, "k", 1).delta.get
      val merged = prunedEnv.merge(DataEnvelope(m3Delta))
      val result = merged.data.asInstanceOf[PNCounterMap[String]]
      result.get("k") should ===(Some(BigInt(16)))
      result.modifiedByNodes should ===(Set(node2, node3))
    }

    "clean ORSet deltas against PruningPerformed without resurrecting deleted elements" in {
      val s1 = ORSet.empty[String].add(node1, "kept").add(node1, "deleted").resetDelta
      val s2 = s1.remove(node2, "deleted").resetDelta
      val prunedEnv = DataEnvelope(s2)
        .initRemovedNodePruning(node1, node2)
        .prune(node1, PruningPerformed(obsoleteTimeInFuture))
      prunedEnv.data.asInstanceOf[ORSet[String]].elements should ===(Set("kept"))
      prunedEnv.data.asInstanceOf[ORSet[String]].modifiedByNodes should ===(Set(node2))

      // Stale AddDeltaOp carrying node1's dot for "deleted" plus node3's new element "added"
      val staleAddDelta = ORSet.empty[String].add(node1, "deleted").delta.get
      val validAddDelta = ORSet.empty[String].add(node3, "added").delta.get
      val mergedAdd = prunedEnv.merge(DataEnvelope(staleAddDelta.merge(validAddDelta)))
      val afterAdd = mergedAdd.data.asInstanceOf[ORSet[String]]
      afterAdd.elements should ===(Set("kept", "added"))
      afterAdd.modifiedByNodes should ===(Set(node2, node3))

      // Stale FullStateDeltaOp (clear) carrying node1 in vvector
      val clearDelta = s1.clear().delta.get
      val mergedClear = prunedEnv.merge(DataEnvelope(clearDelta))
      val afterClear = mergedClear.data.asInstanceOf[ORSet[String]]
      afterClear.modifiedByNodes should ===(Set(node2))

      // Stale DeltaGroup (Add + Remove) carrying node1
      val removeDelta = s1.remove(node3, "deleted").delta.get
      val groupDelta = staleAddDelta.merge(removeDelta)
      val mergedGroup = prunedEnv.merge(DataEnvelope(groupDelta))
      val afterGroup = mergedGroup.data.asInstanceOf[ORSet[String]]
      afterGroup.elements should ===(Set("kept"))
      afterGroup.modifiedByNodes should ===(Set(node2, node3))
    }

    "clean ORMultiMap with value deltas (UpdateDeltaOp) against PruningPerformed" in {
      val mm1 = ORMultiMap.emptyWithValueDeltas[String, String].addBinding(node1, "k", "old").resetDelta
      val mm2 = mm1.addBinding(node2, "k", "keep").removeBinding(node2, "k", "old").resetDelta
      val prunedEnv = DataEnvelope(mm2)
        .initRemovedNodePruning(node1, node2)
        .prune(node1, PruningPerformed(obsoleteTimeInFuture))
      prunedEnv.data.asInstanceOf[ORMultiMap[String, String]].get("k") should ===(Some(Set("keep")))
      prunedEnv.data.asInstanceOf[ORMultiMap[String, String]].modifiedByNodes should ===(Set(node2))

      // Unpruned update emitting UpdateDeltaOp with stale node1 dot inside value delta
      val staleValDelta = mm1.addBinding(node1, "k", "old").delta.get
      val merged = prunedEnv.merge(DataEnvelope(staleValDelta))
      val result = merged.data.asInstanceOf[ORMultiMap[String, String]]
      result.get("k") should ===(Some(Set("keep")))
      result.modifiedByNodes should ===(Set(node2))
    }

    "drop empty dots in ORSet.pruningCleanup so AddDeltaOp merge matches full-state merge" in {
      val s0 = ORSet.empty[String].add(node1, "deletedBeforePrune").add(node1, "kept").resetDelta
      val cleanedS0 = s0.pruningCleanup(node1)
      cleanedS0.elements should ===(Set.empty[String])
      cleanedS0.elementsMap should ===(Map.empty[String, VersionVector])

      val leaderPruned = DataEnvelope(s0.remove(node2, "deletedBeforePrune").resetDelta)
        .initRemovedNodePruning(node1, node2)
        .prune(node1, PruningPerformed(obsoleteTimeInFuture))
      val leaderAfterAdd = leaderPruned.data.asInstanceOf[ORSet[String]].add(node2, "fromA")
      val deltaFromLeader = leaderPruned.copy(data = leaderAfterAdd.delta.get)
      val fullFromLeader = leaderPruned.copy(data = leaderAfterAdd.resetDelta)

      val envB0 = DataEnvelope(s0)
      val mergedDelta = envB0.merge(deltaFromLeader)
      val afterDelta = mergedDelta.data.asInstanceOf[ORSet[String]]
      val mergedFull = envB0.merge(fullFromLeader)
      afterDelta.elements should ===(Set("kept", "fromA"))
      afterDelta.elementsMap.values.foreach { dot =>
        dot.isEmpty should ===(false)
      }
      afterDelta.modifiedByNodes should ===(Set(node2))
      afterDelta should ===(mergedFull.data)

      // Also verify when AddDeltaOp carries only a disjoint element ("fromC" from node3):
      // no empty dots or ghost elements survive, and subsequent full-state sync converges identically.
      val onlyFromCDelta = DataEnvelope(
        ORSet.empty[String].add(node3, "fromC").delta.get,
        pruning = leaderPruned.pruning)
      val mergedOnlyFromC = envB0.merge(onlyFromCDelta)
      val afterOnlyFromC = mergedOnlyFromC.data.asInstanceOf[ORSet[String]]
      afterOnlyFromC.elements should ===(Set("fromC"))
      afterOnlyFromC.elementsMap.values.foreach { dot =>
        dot.isEmpty should ===(false)
      }
      mergedOnlyFromC.merge(fullFromLeader).data should ===(mergedFull.merge(onlyFromCDelta).data)
      mergedOnlyFromC.merge(fullFromLeader).data.asInstanceOf[ORSet[String]].elements should ===(
        Set("kept", "fromA", "fromC"))
    }

    "preserve ORSet.RemoveDeltaOp 1-element invariant and clean 0L dots under PruningPerformed" in {
      val prunedEnv = DataEnvelope(ORSet.empty[String].add(node2, "keep").resetDelta)
        .copy(pruning = Map(node1 -> PruningPerformed(obsoleteTimeInFuture)))

      // RemoveDeltaOp created by removed node1 after adding: underlying.vvector contains node1
      val removeAfterAdd = ORSet.empty[String].add(node1, "ghost").resetDelta.remove(node1, "ghost").delta.get
      val res1 = prunedEnv.merge(DataEnvelope(removeAfterAdd)).data.asInstanceOf[ORSet[String]]
      res1.elements should ===(Set("keep"))
      res1.modifiedByNodes should ===(Set(node2))

      // RemoveDeltaOp created by removed node1 without prior add: vvector is empty, dot has (node1 -> 0L)
      val removeWithoutAdd = ORSet.empty[String].remove(node1, "ghost").delta.get
      val res2 = prunedEnv.merge(DataEnvelope(removeWithoutAdd)).data.asInstanceOf[ORSet[String]]
      res2.elements should ===(Set("keep"))
      res2.modifiedByNodes should ===(Set(node2))

      // ORMap.RemoveDeltaOp wrapping ORSet.RemoveDeltaOp for removed node1 must also preserve 1-element invariant
      val prunedMapEnv = DataEnvelope(PNCounterMap.empty[String].increment(node2, "keep", 2).resetDelta)
        .copy(pruning = Map(node1 -> PruningPerformed(obsoleteTimeInFuture)))
      val mapRemoveDelta =
        PNCounterMap.empty[String].increment(node1, "ghost", 5).resetDelta.remove(node1, "ghost").delta.get
      val resMap = prunedMapEnv.merge(DataEnvelope(mapRemoveDelta)).data.asInstanceOf[PNCounterMap[String]]
      resMap.entries should ===(Map("keep" -> BigInt(2)))
      resMap.modifiedByNodes should ===(Set(node2))
    }

    "reuse existing DataEnvelope reference in cleanedIfNeeded when already clean" in {
      val cleanEnv = DataEnvelope(
        PNCounterMap.empty[String].increment(node2, "k", 5).resetDelta,
        pruning = Map(node1 -> PruningPerformed(obsoleteTimeInFuture)))
      (cleanEnv.cleanedIfNeeded eq cleanEnv) should ===(true)

      val obsoleteEnv = cleanEnv.copy(pruning = Map(node1 -> PruningPerformed(oldObsoleteTime)))
      obsoleteEnv.cleanedIfNeeded.pruning should ===(Map.empty)

      val dirtyEnv = DataEnvelope(
        PNCounterMap.empty[String].increment(node1, "k", 5).resetDelta,
        pruning = Map(node1 -> PruningPerformed(obsoleteTimeInFuture)))
      dirtyEnv.cleanedIfNeeded.data.asInstanceOf[PNCounterMap[String]].modifiedByNodes should ===(Set.empty)
    }

    "align ORMap values with cleaned keys on pruningCleanup while preserving ORMultiMap tombstones" in {
      val pm = PNCounterMap.empty[String]
        .increment(node1, "onlyRemoved", 5)
        .increment(node2, "live", 3)
        .resetDelta
      val cleanedPm = pm.pruningCleanup(node1)
      cleanedPm.entries should ===(Map("live" -> BigInt(3)))
      cleanedPm.contains("onlyRemoved") should ===(false)
      cleanedPm.underlying.values.keySet should ===(cleanedPm.underlying.keys.elements)

      val lww = LWWMap.empty[String, String]
        .put(SelfUniqueAddress(node1), "onlyRemoved", "v1")
        .put(SelfUniqueAddress(node2), "live", "v2")
        .resetDelta
      val cleanedLww = lww.pruningCleanup(node1)
      cleanedLww.entries should ===(Map("live" -> "v2"))
      cleanedLww.underlying.values.keySet should ===(cleanedLww.underlying.keys.elements)

      val mmWithTombstone = ORMultiMap.emptyWithValueDeltas[String, String]
        .addBinding(node1, "tomb", "a")
        .addBinding(node2, "tomb", "b")
        .resetDelta
        .removeBinding(node2, "tomb", "a")
        .removeBinding(node2, "tomb", "b")
        .resetDelta
      mmWithTombstone.underlying.keys.contains("tomb") should ===(false)
      mmWithTombstone.underlying.values.contains("tomb") should ===(true)

      val cleanedMm = mmWithTombstone.pruningCleanup(node1)
      cleanedMm.underlying.keys.contains("tomb") should ===(false)
      cleanedMm.underlying.values.contains("tomb") should ===(true)
      cleanedMm.underlying.values("tomb").modifiedByNodes should ===(Set(node2))
    }

    "drop stale ORMap PutDeltaOp and UpdateDeltaOp values when their key dot is removed by PruningPerformed" in {
      // 1. LWWMap (values do not implement RemovedNodePruning):
      // removed node1 wrote "k" -> "stale" with higher timestamp; node2 pruned node1 and holds "k" -> "live".
      val fixedClockLive: LWWRegister.Clock[String] = (_, _) => 100L
      val fixedClockStale: LWWRegister.Clock[String] = (_, _) => 200L
      val liveLww = LWWMap.empty[String, String].put(node2, "k", "live", fixedClockLive).resetDelta
      val prunedLwwEnv = DataEnvelope(liveLww, pruning = Map(node1 -> PruningPerformed(obsoleteTimeInFuture)))

      val staleLwwWithDelta = LWWMap.empty[String, String].put(node1, "k", "stale", fixedClockStale)
      val staleLwwDelta = staleLwwWithDelta.delta.get
      val staleLwwFull = staleLwwWithDelta.resetDelta

      val lwwAfterDelta = prunedLwwEnv.merge(DataEnvelope(staleLwwDelta)).data.asInstanceOf[LWWMap[String, String]]
      val lwwAfterFull = prunedLwwEnv.merge(DataEnvelope(staleLwwFull)).data.asInstanceOf[LWWMap[String, String]]
      lwwAfterDelta.get("k") should ===(Some("live"))
      lwwAfterDelta should ===(lwwAfterFull)

      // 2. PNCounterMap: old lifecycle had node3 -> 10 + node1 -> 1; node2 deleted & recreated "k" -> 5 and pruned node1.
      val oldLifecycle = PNCounterMap.empty[String].increment(node3, "k", 10).resetDelta
      val stalePmWithDelta = oldLifecycle.increment(node1, "k", 1)
      val stalePmDelta = stalePmWithDelta.delta.get
      val stalePmFull = stalePmWithDelta.resetDelta

      val recreatedLivePm = oldLifecycle.remove(node2, "k").increment(node2, "k", 5).resetDelta
      val prunedPmEnv = DataEnvelope(recreatedLivePm, pruning = Map(node1 -> PruningPerformed(obsoleteTimeInFuture)))

      val pmAfterDelta = prunedPmEnv.merge(DataEnvelope(stalePmDelta)).data.asInstanceOf[PNCounterMap[String]]
      val pmAfterFull = prunedPmEnv.merge(DataEnvelope(stalePmFull)).data.asInstanceOf[PNCounterMap[String]]
      pmAfterDelta.get("k") should ===(Some(BigInt(5)))
      pmAfterDelta should ===(pmAfterFull)

      // 3. ORMap[String, GSet[String]] UpdateDeltaOp: removed node1 updates "k" with "staleElem",
      // while prunedEnv has live node2's "k" -> Set("liveElem") and node3 adds a disjoint key "other".
      val liveOrMap = ORMap.empty[String, GSet[String]]
        .updated(node2, "k", GSet.empty[String], valueDeltas = false)(_ + "liveElem")
        .resetDelta
      val prunedOrMapEnv = DataEnvelope(liveOrMap, pruning = Map(node1 -> PruningPerformed(obsoleteTimeInFuture)))

      val staleUpdate = ORMap.empty[String, GSet[String]]
        .updated(node1, "k", GSet.empty[String], valueDeltas = false)(_ + "staleElem")
        .updated(node3, "other", GSet.empty[String], valueDeltas = false)(_ + "validElem")
      val staleUpdateDelta = staleUpdate.delta.get
      val staleUpdateFull = staleUpdate.resetDelta

      val orMapAfterDelta =
        prunedOrMapEnv.merge(DataEnvelope(staleUpdateDelta)).data.asInstanceOf[ORMap[String, GSet[String]]]
      val orMapAfterFull =
        prunedOrMapEnv.merge(DataEnvelope(staleUpdateFull)).data.asInstanceOf[ORMap[String, GSet[String]]]
      orMapAfterDelta.get("k").map(_.elements) should ===(Some(Set("liveElem")))
      orMapAfterDelta.get("other").map(_.elements) should ===(Some(Set("validElem")))
      orMapAfterDelta should ===(orMapAfterFull)
    }

    "clean removed-node data and deltaVersions in cleanedIfNeeded before dropping an obsolete PruningPerformed marker" in {
      val dirtyPm = PNCounterMap.empty[String].increment(node1, "k", 10).increment(node2, "k", 5).resetDelta
      val dirtyDV = VersionVector(node1, 3L).merge(VersionVector(node2, 2L))
      val expiredEnv = DataEnvelope(
        dirtyPm,
        pruning = Map(node1 -> PruningPerformed(oldObsoleteTime)),
        deltaVersions = dirtyDV)

      val afterCleanIfNeeded = expiredEnv.cleanedIfNeeded
      afterCleanIfNeeded.pruning should ===(Map.empty[UniqueAddress, PruningState])
      afterCleanIfNeeded.deltaVersions should ===(VersionVector(node2, 2L))
      afterCleanIfNeeded.data.asInstanceOf[PNCounterMap[String]].get("k") should ===(Some(BigInt(5)))
      afterCleanIfNeeded.data.asInstanceOf[PNCounterMap[String]].modifiedByNodes should ===(Set(node2))
    }

    "clean removed-node data and deltaVersions in merge when the incoming PruningPerformed marker is obsolete" in {
      val dirtyPm = PNCounterMap.empty[String].increment(node1, "k", 10).increment(node2, "k", 5).resetDelta
      val dirtyDV = VersionVector(node1, 3L).merge(VersionVector(node2, 2L))
      val ownerPruned = dirtyPm.prune(node1, node2)
      val mergedFromExpired = DataEnvelope(dirtyPm, deltaVersions = dirtyDV)
        .merge(DataEnvelope(ownerPruned, pruning = Map(node1 -> PruningPerformed(oldObsoleteTime))))
      mergedFromExpired.pruning should ===(Map.empty[UniqueAddress, PruningState])
      mergedFromExpired.deltaVersions should ===(VersionVector(node2, 2L))
      mergedFromExpired.data.asInstanceOf[PNCounterMap[String]].get("k") should ===(Some(BigInt(15)))
      mergedFromExpired.data.asInstanceOf[PNCounterMap[String]].modifiedByNodes should ===(Set(node2))
    }

  }
}
