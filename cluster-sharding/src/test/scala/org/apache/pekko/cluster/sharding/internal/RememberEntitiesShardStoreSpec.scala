/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2020-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.cluster.sharding.internal

import java.util.UUID

import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.{ ActorRef, Props }
import pekko.cluster.ddata.{ Replicator, ReplicatorSettings }
import pekko.cluster.sharding.ClusterShardingSettings
import pekko.cluster.sharding.ShardRegion.ShardId
import pekko.cluster.{ Cluster, MemberStatus }
import pekko.persistence.{ RememberEntitiesTestPlugins, SaveSnapshotSuccess, SelectedSnapshot }
import pekko.testkit.{ ImplicitSender, PekkoSpec, TestProbe, WithLogCapturing }

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.ConfigFactory

/**
 * Covers the interaction between the shard and the remember entities store
 */
object RememberEntitiesShardStoreSpec {
  def config =
    ConfigFactory.parseString(s"""
      pekko.loglevel=DEBUG
      pekko.loggers = ["org.apache.pekko.testkit.SilenceAllTestEventListener"]
      pekko.actor.provider = cluster
      pekko.remote.artery.canonical.port = 0
      pekko.remote.classic.netty.tcp.port = 0
      pekko.cluster.sharding.state-store-mode = ddata
      pekko.cluster.sharding.snapshot-after = 2
      pekko.cluster.sharding.remember-entities = on
      # no leaks between test runs thank you
      pekko.cluster.sharding.distributed-data.durable.keys = []
      pekko.persistence.journal.plugin = "pekko.persistence.journal.inmem"
      pekko.persistence.snapshot-store.plugin = "pekko.persistence.snapshot-store.local"
      pekko.persistence.snapshot-store.local.dir = "target/${classOf[RememberEntitiesShardStoreSpec].getName}-${UUID
                                  .randomUUID()
                                  .toString}"
    """.stripMargin)
}

// shared base class for both persistence and ddata specs
abstract class RememberEntitiesShardStoreSpec
    extends PekkoSpec(RememberEntitiesShardStoreSpec.config)
    with AnyWordSpecLike
    with ImplicitSender
    with WithLogCapturing {

  def storeName: String
  def storeProps(shardId: ShardId, typeName: String, settings: ClusterShardingSettings): Props

  override def atStartup(): Unit = {
    // Form a one node cluster
    val cluster = Cluster(system)
    cluster.join(cluster.selfAddress)
    awaitAssert(cluster.readView.members.count(_.status == MemberStatus.Up) should ===(1))
  }

  s"The $storeName" must {

    val shardingSettings = ClusterShardingSettings(system)

    "store starts and stops and list remembered entity ids" in {

      val store = system.actorOf(storeProps("FakeShardId", "FakeTypeName", shardingSettings))

      store ! RememberEntitiesShardStore.GetEntities
      expectMsgType[RememberEntitiesShardStore.RememberedEntities].entities should be(empty)

      store ! RememberEntitiesShardStore.Update(Set("1", "2", "3"), Set.empty)
      expectMsg(RememberEntitiesShardStore.UpdateDone(Set("1", "2", "3"), Set.empty))

      store ! RememberEntitiesShardStore.Update(Set("4", "5", "6"), Set("2", "3"))
      expectMsg(RememberEntitiesShardStore.UpdateDone(Set("4", "5", "6"), Set("2", "3")))

      store ! RememberEntitiesShardStore.Update(Set.empty, Set("6"))
      expectMsg(RememberEntitiesShardStore.UpdateDone(Set.empty, Set("6")))

      store ! RememberEntitiesShardStore.Update(Set("2"), Set.empty)
      expectMsg(RememberEntitiesShardStore.UpdateDone(Set("2"), Set.empty))

      // the store does not support get after update
      val storeIncarnation2 = system.actorOf(storeProps("FakeShardId", "FakeTypeName", shardingSettings))

      storeIncarnation2 ! RememberEntitiesShardStore.GetEntities
      expectMsgType[RememberEntitiesShardStore.RememberedEntities].entities should ===(Set("1", "2", "4", "5"))
    }

    "handle a late request" in {
      // the store does not support get after update
      val storeIncarnation3 = system.actorOf(storeProps("FakeShardId", "FakeTypeName", shardingSettings))

      Thread.sleep(500)
      storeIncarnation3 ! RememberEntitiesShardStore.GetEntities
      expectMsgType[RememberEntitiesShardStore.RememberedEntities].entities should ===(Set("1", "2", "4", "5")) // from previous test
    }

    "handle a large batch" in {
      var store = system.actorOf(storeProps("FakeShardIdLarge", "FakeTypeNameLarge", shardingSettings))
      store ! RememberEntitiesShardStore.GetEntities
      expectMsgType[RememberEntitiesShardStore.RememberedEntities].entities should be(empty)

      store ! RememberEntitiesShardStore.Update((1 to 1000).map(_.toString).toSet, (1001 to 2000).map(_.toString).toSet)
      val response = expectMsgType[RememberEntitiesShardStore.UpdateDone]
      response.started should have size 1000
      response.stopped should have size 1000

      watch(store)
      system.stop(store)
      expectTerminated(store)

      store = system.actorOf(storeProps("FakeShardIdLarge", "FakeTypeNameLarge", shardingSettings))
      store ! RememberEntitiesShardStore.GetEntities
      expectMsgType[RememberEntitiesShardStore.RememberedEntities].entities should have size 1000
    }

  }

}

class DDataRememberEntitiesShardStoreSpec extends RememberEntitiesShardStoreSpec {

  val replicatorSettings = ReplicatorSettings(system)
  val replicator = system.actorOf(Replicator.props(replicatorSettings))

  override def storeName: String = "DDataRememberEntitiesShardStore"
  override def storeProps(shardId: ShardId, typeName: String, settings: ClusterShardingSettings): Props =
    DDataRememberEntitiesShardStore.props(shardId, typeName, settings, replicator, majorityMinCap = 1)
}

class EventSourcedRememberEntitiesShardStoreSpec extends RememberEntitiesShardStoreSpec {

  override def storeName: String = "EventSourcedRememberEntitiesShardStore"
  override def storeProps(shardId: ShardId, typeName: String, settings: ClusterShardingSettings): Props =
    EventSourcedRememberEntitiesShardStore.props(typeName, shardId, settings)

}

class EventSourcedRememberEntitiesShardStoreBatchSpec
    extends PekkoSpec(ConfigFactory.parseString(s"""
      pekko.actor.provider = local
      pekko.cluster.sharding.remember-entities-store = eventsourced
      pekko.cluster.sharding.event-sourced-remember-entities-store.max-updates-per-write = 3
      pekko.cluster.sharding.snapshot-after = 4
      pekko.persistence.journal.inmem.class = "${classOf[RememberEntitiesTestPlugins.Journal].getName}"
      pekko.persistence.journal.inmem.test-serialization = on
      pekko.persistence.snapshot-store.local.class = "${classOf[RememberEntitiesTestPlugins.Snapshots].getName}"
    """).withFallback(RememberEntitiesShardStoreSpec.config))
    with WithLogCapturing {

  import EventSourcedRememberEntitiesShardStore.{ EntitiesStarted, EntitiesStopped, State }
  import RememberEntitiesShardStore.{ GetEntities, RememberedEntities, Update, UpdateDone }
  import RememberEntitiesTestPlugins.Written

  private val writes = TestProbe()
  private val snapshots = TestProbe()
  system.eventStream.subscribe(writes.ref, classOf[Written])
  system.eventStream.subscribe(snapshots.ref, classOf[SaveSnapshotSuccess])
  system.eventStream.subscribe(snapshots.ref, classOf[SelectedSnapshot])

  private def start(id: String): ActorRef =
    system.actorOf(EventSourcedRememberEntitiesShardStore.props("batches", id, ClusterShardingSettings(system)))

  private def checkWrite(
      first: Long,
      expected: Seq[(String, Int)],
      beforeAck: => Unit = ()): Seq[Any] = {
    val written = writes.expectMsgType[Written]
    try {
      written.writes should have size 1
      val records = written.writes.head.payload
      val events = records.map(_.payload)
      val sizes = events.map {
        case EntitiesStarted(ids) => "start" -> ids.size
        case EntitiesStopped(ids) => "stop" -> ids.size
        case other                => fail(s"Unexpected event: $other")
      }
      sizes shouldBe expected
      records.map(_.sequenceNr) shouldBe expected.indices.map(first + _)
      sizes.map(_._2).sum should be <= 3
      beforeAck
      events
    } finally written.release.success(())
  }

  private def checkRecovery(requester: TestProbe, store: ActorRef, id: String, expected: Set[String]): Unit = {
    requester.send(store, GetEntities)
    requester.expectMsg(RememberedEntities(expected))
    requester.watch(store)
    system.stop(store)
    requester.expectTerminated(store)
    val recovered = start(id)
    requester.send(recovered, GetEntities)
    requester.expectMsg(RememberedEntities(expected))
  }

  "The event-sourced remember entities store" must {
    "bound mixed writes, finish before acknowledging and recover the snapshot plus the next update" in {
      val requester = TestProbe()
      val store = start("mixed")
      val initial = Set("keep", "old1", "old2")
      requester.send(store, Update(initial, Set.empty))
      checkWrite(1, Seq("start" -> 3))
      requester.expectMsg(UpdateDone(initial, Set.empty))

      val starts = Set("a", "b", "c", "d", "e", "f", "g", "h")
      val stops = Set("old1", "old2", "a", "b")
      val afterMixed = Set("keep", "c", "d", "e", "f", "g", "h")
      val next = TestProbe()
      requester.send(store, Update(starts, stops))
      // Exercise the store's command stashing while the first journal result is held back.
      val first = checkWrite(2, Seq("start" -> 3), next.send(store, Update(Set("later"), Set.empty)))
      val second = checkWrite(3, Seq("start" -> 3))
      val mixed = checkWrite(4, Seq("start" -> 2, "stop" -> 1))
      val last = checkWrite(6, Seq("stop" -> 3), {
          requester.expectNoMessage(100.millis)
          next.expectNoMessage(Duration.Zero)
          snapshots.expectNoMessage(Duration.Zero)
          writes.expectNoMessage(Duration.Zero)
        })

      val events = first ++ second ++ mixed ++ last
      events.collect { case EntitiesStarted(ids) => ids }.flatten.toSet shouldBe starts
      events.collect { case EntitiesStopped(ids) => ids }.flatten.toSet shouldBe stops
      requester.expectMsg(UpdateDone(starts, stops))
      checkWrite(7, Seq("start" -> 1))
      next.expectMsg(UpdateDone(Set("later"), Set.empty))
      next.send(store, GetEntities)
      next.expectMsg(RememberedEntities(afterMixed + "later"))
      // The snapshot threshold at sequence 4 was crossed in the middle of the update.
      snapshots.expectMsgType[SaveSnapshotSuccess].metadata.sequenceNr shouldBe 6L
      checkRecovery(requester, store, "mixed", afterMixed + "later")
      val loaded = snapshots.expectMsgType[SelectedSnapshot]
      loaded.metadata.sequenceNr shouldBe 6L
      loaded.snapshot shouldBe State(afterMixed)
    }

    "acknowledge an empty update without writing and keep a small mixed update atomic" in {
      val requester = TestProbe()
      val store = start("small")
      requester.send(store, Update(Set.empty, Set.empty))
      requester.send(store, GetEntities)
      requester.expectMsg(UpdateDone(Set.empty, Set.empty))
      requester.expectMsg(RememberedEntities(Set.empty))
      requester.send(store, Update(Set("old"), Set.empty))
      checkWrite(1, Seq("start" -> 1))
      requester.expectMsg(UpdateDone(Set("old"), Set.empty))
      requester.send(store, Update(Set("new", "keep"), Set("old")))
      checkWrite(2, Seq("start" -> 2, "stop" -> 1))
      requester.expectMsg(UpdateDone(Set("new", "keep"), Set("old")))
      checkRecovery(requester, store, "small", Set("new", "keep"))
    }

    "keep remainders that do not fit together in separate writes" in {
      val requester = TestProbe()
      val store = start("separate")
      val starts = Set("a", "b", "c", "d", "e")
      val stops = Set("a", "b")
      requester.send(store, Update(starts, stops))
      checkWrite(1, Seq("start" -> 3))
      checkWrite(2, Seq("start" -> 2))
      checkWrite(3, Seq("stop" -> 2))
      requester.expectMsg(UpdateDone(starts, stops))
      checkRecovery(requester, store, "separate", Set("c", "d", "e"))
    }

    "split starts and stops even when the other set is empty" in {
      val requester = TestProbe()
      val store = start("single-sided")
      val ids = Set("a", "b", "c", "d")
      requester.send(store, Update(ids, Set.empty))
      checkWrite(1, Seq("start" -> 3))
      checkWrite(2, Seq("start" -> 1))
      requester.expectMsg(UpdateDone(ids, Set.empty))
      requester.send(store, Update(Set.empty, ids))
      checkWrite(3, Seq("stop" -> 3))
      checkWrite(4, Seq("stop" -> 1))
      requester.expectMsg(UpdateDone(Set.empty, ids))
      snapshots.expectMsgType[SaveSnapshotSuccess].metadata.sequenceNr shouldBe 4L
      checkRecovery(requester, store, "single-sided", Set.empty)
      snapshots.expectMsgType[SelectedSnapshot].snapshot shouldBe State(Set.empty)
    }
  }
}
