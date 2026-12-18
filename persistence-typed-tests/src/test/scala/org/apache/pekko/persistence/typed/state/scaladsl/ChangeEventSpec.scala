/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.typed.state.scaladsl

import scala.annotation.nowarn
import scala.concurrent.Future

import org.apache.pekko
import pekko.Done
import pekko.actor.ActorInitializationException
import pekko.actor.ExtendedActorSystem
import pekko.actor.testkit.typed.scaladsl._
import pekko.actor.typed.ActorRef
import pekko.actor.typed.Behavior
import pekko.actor.typed.SupervisorStrategy
import pekko.actor.typed.scaladsl.ActorContext
import pekko.actor.typed.scaladsl.Behaviors
import pekko.persistence.query.Offset
import pekko.persistence.query.Sequence
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.query.typed.scaladsl.CurrentEventsBySliceQuery
import pekko.persistence.query.typed.scaladsl.EventsBySliceQuery
import pekko.persistence.state.DurableStateStoreProvider
import pekko.persistence.state.DurableStateStoreRegistry
import pekko.persistence.state.javadsl.{ DurableStateStore => JDurableStateStore }
import pekko.persistence.state.scaladsl.DurableStateStore
import pekko.persistence.state.scaladsl.DurableStateUpdateStore
import pekko.persistence.state.scaladsl.GetObjectResult
import pekko.persistence.testkit.PersistenceTestKitDurableStateStorePlugin
import pekko.persistence.typed.PersistenceId
import pekko.persistence.typed.state.javadsl
import pekko.stream.scaladsl.Sink
import pekko.stream.testkit.scaladsl.TestSink

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory

object ChangeEventSpec {

  val NoChangeEventStorePluginId = "no-change-event-store"

  def conf: Config =
    PersistenceTestKitDurableStateStorePlugin.config.withFallback(ConfigFactory.parseString(s"""
    pekko.loglevel = INFO
    $NoChangeEventStorePluginId.class = "${classOf[NoChangeEventStoreProvider].getName}"
    """))

  /**
   * A store that only implements `DurableStateUpdateStore`, without change event support.
   */
  class NoChangeEventStore extends DurableStateUpdateStore[Any] {
    override def getObject(persistenceId: String): Future[GetObjectResult[Any]] =
      Future.successful(GetObjectResult(None, 0L))
    override def upsertObject(persistenceId: String, revision: Long, value: Any, tag: String): Future[Done] =
      Future.successful(Done)
    override def deleteObject(persistenceId: String): Future[Done] = Future.successful(Done)
    override def deleteObject(persistenceId: String, revision: Long): Future[Done] = Future.successful(Done)
  }

  class NoChangeEventStoreProvider(
      @nowarn("msg=never used") system: ExtendedActorSystem) extends DurableStateStoreProvider {
    override def scaladslDurableStateStore(): DurableStateStore[Any] = new NoChangeEventStore
    override def javadslDurableStateStore(): JDurableStateStore[AnyRef] = null
  }

  sealed trait Command
  final case class Update(value: String, replyTo: ActorRef[Done]) extends Command
  final case class Delete(replyTo: ActorRef[Done]) extends Command
  final case class GetLastSeqNr(replyTo: ActorRef[Long]) extends Command

  private def commandHandler(ctx: ActorContext[Command]): (String, Command) => Effect[String] = { (state, command) =>
    command match {
      case Update(value, replyTo) =>
        Effect.persist(state + value).thenReply(replyTo)(_ => Done)
      case Delete(replyTo) =>
        Effect.delete[String]().thenReply(replyTo)(_ => Done)
      case GetLastSeqNr(replyTo) =>
        Effect.reply(replyTo)(DurableStateBehavior.lastSequenceNumber(ctx))
    }
  }

  def behaviorWithChangeEvent(
      persistenceId: PersistenceId,
      probe: ActorRef[String],
      pluginId: Option[String] = None): Behavior[Command] = {
    val changeEventHandler = ChangeEventHandler[Command, String, String](
      updateHandler = { (previousState, newState, _) =>
        val chgEvent = newState.stripPrefix(previousState)
        probe ! s"update: $previousState, $newState => $chgEvent"
        chgEvent
      },
      deleteHandler = { (previousState, _) =>
        val chgEvent = "DEL"
        probe ! s"delete: $previousState => $chgEvent"
        chgEvent
      })

    Behaviors.setup { ctx =>
      val base = DurableStateBehavior[Command, String](
        persistenceId,
        emptyState = "",
        commandHandler = commandHandler(ctx)).withChangeEventHandler(changeEventHandler)
      pluginId.fold(base)(base.withDurableStateStorePluginId)
    }
  }
}

class ChangeEventSpec extends ScalaTestWithActorTestKit(ChangeEventSpec.conf) with AnyWordSpecLike with LogCapturing {
  import ChangeEventSpec._

  "DurableStateBehavior with change event" must {
    "call the change event handler" in {
      val changeHandlerProbe = TestProbe[String]()
      val b = behaviorWithChangeEvent(PersistenceId("Test", "p1"), changeHandlerProbe.ref)
      val ref = spawn(b)
      ref ! Update("a", system.ignoreRef)
      changeHandlerProbe.expectMessage("update: , a => a")
      ref ! Update("b", system.ignoreRef)
      changeHandlerProbe.expectMessage("update: a, ab => b")
      ref ! Update("c", system.ignoreRef)
      changeHandlerProbe.expectMessage("update: ab, abc => c")
    }

    "call the delete change event handler" in {
      val probe = TestProbe[String]()
      val b = behaviorWithChangeEvent(PersistenceId("Test", "p2"), probe.ref)
      val ref = spawn(b)
      ref ! Update("a", system.ignoreRef)
      probe.expectMessage("update: , a => a")
      ref ! Update("b", system.ignoreRef)
      probe.expectMessage("update: a, ab => b")
      ref ! Delete(system.ignoreRef)
      probe.expectMessage("delete: ab => DEL")
    }

    "persist change event and retrieve with currentEventsBySlices" in {
      val replyProbe = TestProbe[Done]()
      val probe = TestProbe[String]()
      val pid = PersistenceId("Test", "p3")

      val b = behaviorWithChangeEvent(pid, probe.ref)
      val ref = spawn(b)
      ref ! Update("a", system.ignoreRef)
      ref ! Update("b", system.ignoreRef)
      ref ! Update("c", system.ignoreRef)
      ref ! Delete(replyProbe.ref)
      replyProbe.expectMessage(Done)

      val query = DurableStateStoreRegistry(system)
        .durableStateStoreFor[DurableStateStore[Any]](PersistenceTestKitDurableStateStorePlugin.PluginId)
        .asInstanceOf[CurrentEventsBySliceQuery]
      val sliceRange = query.sliceRanges(1).head
      val currentEventsBySlices =
        query
          .currentEventsBySlices[String](pid.entityTypeHint, sliceRange.min, sliceRange.max, Offset.noOffset)
          .filter(_.persistenceId == pid.id)
          .runWith(Sink.seq)
          .futureValue

      currentEventsBySlices.map(_.event) shouldBe Vector("a", "b", "c", "DEL")
      currentEventsBySlices.map(_.sequenceNr) shouldBe Vector(1L, 2L, 3L, 4L)
    }

    "complete currentEventsBySlices when there are no matching change events" in {
      val query = DurableStateStoreRegistry(system)
        .durableStateStoreFor[DurableStateStore[Any]](PersistenceTestKitDurableStateStorePlugin.PluginId)
        .asInstanceOf[CurrentEventsBySliceQuery]
      val sliceRange = query.sliceRanges(1).head
      query
        .currentEventsBySlices[String]("NoSuchEntityType", sliceRange.min, sliceRange.max, Offset.noOffset)
        .runWith(Sink.seq)
        .futureValue shouldBe empty
    }

    "persist change event and retrieve with eventsBySlices" in {
      val replyProbe = TestProbe[Done]()
      val probe = TestProbe[String]()
      val pid = PersistenceId("Test", "p4")

      val query = DurableStateStoreRegistry(system)
        .durableStateStoreFor[DurableStateStore[Any]](PersistenceTestKitDurableStateStorePlugin.PluginId)
        .asInstanceOf[EventsBySliceQuery]
      val sliceRange = query.sliceRanges(1).head
      val eventsBySlices =
        query
          .eventsBySlices[String](pid.entityTypeHint, sliceRange.min, sliceRange.max, Offset.noOffset)
          .filter(_.persistenceId == pid.id)
          .runWith(TestSink[EventEnvelope[String]]())
      eventsBySlices.request(100)

      val b = behaviorWithChangeEvent(pid, probe.ref)
      val ref = spawn(b)
      ref ! Update("a", system.ignoreRef)
      ref ! Update("b", system.ignoreRef)
      ref ! Update("c", replyProbe.ref)
      replyProbe.expectMessage(Done)

      eventsBySlices.expectNext().event shouldBe "a"
      eventsBySlices.expectNext().event shouldBe "b"
      eventsBySlices.expectNext().event shouldBe "c"

      ref ! Update("d", system.ignoreRef)
      ref ! Delete(replyProbe.ref)
      eventsBySlices.expectNext().event shouldBe "d"
      eventsBySlices.expectNext().event shouldBe "DEL"
      eventsBySlices.cancel()
    }

    "fail early when the store doesn't support change events" in {
      val probe = TestProbe[String]()
      val b = behaviorWithChangeEvent(
        PersistenceId("Test", "p5"),
        probe.ref,
        pluginId = Some(NoChangeEventStorePluginId))
      val ref = LoggingTestKit
        .error[ActorInitializationException]
        .withMessageContains("doesn't implement [DurableStateUpdateWithChangeEventStore]")
        .expect {
          spawn(b)
        }
      probe.expectTerminated(ref)
    }

    "persist delete change event when deleting from initial emptyState" in {
      val replyProbe = TestProbe[Done]()
      val probe = TestProbe[String]()
      val pid = PersistenceId("Test", "p6")

      val ref = spawn(behaviorWithChangeEvent(pid, probe.ref))
      ref ! Delete(replyProbe.ref)
      probe.expectMessage("delete:  => DEL")
      replyProbe.expectMessage(Done)

      val query = DurableStateStoreRegistry(system)
        .durableStateStoreFor[DurableStateStore[Any]](PersistenceTestKitDurableStateStorePlugin.PluginId)
        .asInstanceOf[CurrentEventsBySliceQuery]
      val sliceRange = query.sliceRanges(1).head
      val envelopes = query
        .currentEventsBySlices[String](pid.entityTypeHint, sliceRange.min, sliceRange.max, Offset.noOffset)
        .filter(_.persistenceId == pid.id)
        .runWith(Sink.seq)
        .futureValue

      envelopes.map(_.event) shouldBe Vector("DEL")
      envelopes.map(_.sequenceNr) shouldBe Vector(1L)
    }

    "reject null change event returned by handler" in {
      val replyProbe = TestProbe[Done]()
      val pid = PersistenceId("Test", "p7")
      val nullHandler = ChangeEventHandler[Command, String, String](
        updateHandler = (_, _, _) => null,
        deleteHandler = (_, _) => null)
      val behavior = Behaviors.setup[Command] { ctx =>
        DurableStateBehavior[Command, String](
          pid,
          emptyState = "",
          commandHandler = commandHandler(ctx)).withChangeEventHandler(nullHandler)
      }

      val ref = spawn(behavior)
      LoggingTestKit
        .error[NullPointerException]
        .withMessageContains("ChangeEventHandler.updateHandler must not return null")
        .expect {
          ref ! Update("a", replyProbe.ref)
        }
      replyProbe.expectTerminated(ref)

      val deleteBehavior = Behaviors.setup[Command] { ctx =>
        DurableStateBehavior[Command, String](
          PersistenceId("Test", "p7-delete"),
          emptyState = "",
          commandHandler = commandHandler(ctx)).withChangeEventHandler(nullHandler)
      }
      val deleteRef = spawn(deleteBehavior)
      LoggingTestKit
        .error[NullPointerException]
        .withMessageContains("ChangeEventHandler.deleteHandler must not return null")
        .expect {
          deleteRef ! Delete(replyProbe.ref)
        }
      replyProbe.expectTerminated(deleteRef)
    }

    "preserve monotonic sequenceNr after deleting from initial emptyState and restarting" in {
      val replyProbe = TestProbe[Done]()
      val probe = TestProbe[String]()
      val pid = PersistenceId("Test", "p8")

      val ref1 = spawn(behaviorWithChangeEvent(pid, probe.ref))
      ref1 ! Delete(replyProbe.ref)
      probe.expectMessage("delete:  => DEL")
      replyProbe.expectMessage(Done)
      testKit.stop(ref1)

      val ref2 = spawn(behaviorWithChangeEvent(pid, probe.ref))
      ref2 ! Update("a", replyProbe.ref)
      probe.expectMessage("update: , a => a")
      replyProbe.expectMessage(Done)

      val query = DurableStateStoreRegistry(system)
        .durableStateStoreFor[DurableStateStore[Any]](PersistenceTestKitDurableStateStorePlugin.PluginId)
        .asInstanceOf[CurrentEventsBySliceQuery]
      val sliceRange = query.sliceRanges(1).head
      val envelopes = query
        .currentEventsBySlices[String](pid.entityTypeHint, sliceRange.min, sliceRange.max, Offset.noOffset)
        .filter(_.persistenceId == pid.id)
        .runWith(Sink.seq)
        .futureValue

      envelopes.map(_.event) shouldBe Vector("DEL", "a")
      envelopes.map(_.sequenceNr) shouldBe Vector(1L, 2L)
    }

    "not drop change events in eventsBySlices under backpressure bursts larger than 512" in {
      val replyProbe = TestProbe[Done]()
      val pid = PersistenceId("Test", "p9")
      val burstSize = 600

      val query = DurableStateStoreRegistry(system)
        .durableStateStoreFor[DurableStateStore[Any]](PersistenceTestKitDurableStateStorePlugin.PluginId)
        .asInstanceOf[EventsBySliceQuery with CurrentEventsBySliceQuery]
      val sliceRange = query.sliceRanges(1).head
      val liveSink = query
        .eventsBySlices[String](pid.entityTypeHint, sliceRange.min, sliceRange.max, Offset.noOffset)
        .filter(_.persistenceId == pid.id)
        .runWith(TestSink[EventEnvelope[String]]())
      val otherEntityType = "BurstOther"
      val nonMatchingSink = query
        .eventsBySlices[String](otherEntityType, sliceRange.min, sliceRange.max, Offset.noOffset)
        .runWith(TestSink[EventEnvelope[String]]())
      nonMatchingSink.request(1)

      val ref = spawn(behaviorWithChangeEvent(pid, system.ignoreRef))
      for (i <- 1 to burstSize) {
        ref ! Update(s"$i,", if (i == burstSize) replyProbe.ref else system.ignoreRef)
      }
      replyProbe.expectMessage(Done)

      liveSink.request(burstSize.toLong)
      val received = (1 to burstSize).map(_ => liveSink.expectNext())
      received.map(_.sequenceNr) shouldBe (1L to burstSize.toLong)
      received.map(_.event) shouldBe (1 to burstSize).map(i => s"$i,")
      liveSink.cancel()

      // Resume from a mid-burst offset to exercise binary search offset skipping in both queries
      val midOffset = received(499).offset.asInstanceOf[Sequence]
      val remainingCurrent = query
        .currentEventsBySlices[String](pid.entityTypeHint, sliceRange.min, sliceRange.max, midOffset)
        .filter(_.persistenceId == pid.id)
        .runWith(Sink.seq)
        .futureValue
      remainingCurrent.map(_.sequenceNr) shouldBe (501L to burstSize.toLong)

      val resumedLive = query
        .eventsBySlices[String](pid.entityTypeHint, sliceRange.min, sliceRange.max, midOffset)
        .filter(_.persistenceId == pid.id)
        .runWith(TestSink[EventEnvelope[String]]())
      resumedLive.request(100)
      val remainingLive = (1 to 100).map(_ => resumedLive.expectNext())
      remainingLive.map(_.sequenceNr) shouldBe (501L to burstSize.toLong)
      resumedLive.cancel()

      // Non-matching consumer advances past non-matching writes and still delivers a later matching event
      val otherRef = spawn(behaviorWithChangeEvent(PersistenceId(otherEntityType, "after-burst"), system.ignoreRef))
      otherRef ! Update("ok", replyProbe.ref)
      replyProbe.expectMessage(Done)
      val matchedAfterBurst = nonMatchingSink.expectNext()
      matchedAfterBurst.event shouldBe "ok"
      matchedAfterBurst.sequenceNr shouldBe 1L
      nonMatchingSink.cancel()
    }

    "restore lastSequenceNumber when changeEventHandler throws under outer resume supervision" in {
      val replyProbe = TestProbe[Done]()
      val seqProbe = TestProbe[Long]()
      val pid = PersistenceId("Test", "p10")

      val handler = ChangeEventHandler[Command, String, String](
        updateHandler = (_, newState, _) =>
          if (newState.endsWith("!")) throw new IllegalStateException("boom-update")
          else newState,
        deleteHandler = (_, _) => throw new IllegalStateException("boom-delete"))

      val supervised = Behaviors
        .supervise(
          Behaviors.setup[Command] { ctx =>
            DurableStateBehavior[Command, String](
              pid,
              emptyState = "",
              commandHandler = commandHandler(ctx)).withChangeEventHandler(handler)
          })
        .onFailure[IllegalStateException](SupervisorStrategy.resume)

      val ref = spawn(supervised)
      ref ! GetLastSeqNr(seqProbe.ref)
      seqProbe.expectMessage(0L)

      LoggingTestKit.error[IllegalStateException].withMessageContains("boom-update").expect {
        ref ! Update("!", system.ignoreRef)
      }
      ref ! GetLastSeqNr(seqProbe.ref)
      seqProbe.expectMessage(0L)

      ref ! Update("ok", replyProbe.ref)
      replyProbe.expectMessage(Done)
      ref ! GetLastSeqNr(seqProbe.ref)
      seqProbe.expectMessage(1L)

      LoggingTestKit.error[IllegalStateException].withMessageContains("boom-delete").expect {
        ref ! Delete(system.ignoreRef)
      }
      ref ! GetLastSeqNr(seqProbe.ref)
      seqProbe.expectMessage(1L)
    }

    "treat null from javadsl changeEventHandler() as undefined and reject null function handlers" in {
      intercept[NullPointerException] {
        ChangeEventHandler[Command, String, String](null, (_, _) => "DEL")
      }
      intercept[NullPointerException] {
        ChangeEventHandler[Command, String, String]((_, _, _) => "UPD", null)
      }

      class JavaNullHandlerBehavior
          extends javadsl.DurableStateBehavior[Command, String](PersistenceId("Test", "p11")) {
        override def durableStateStorePluginId: String = NoChangeEventStorePluginId
        override protected def emptyState: String = ""
        override protected def commandHandler(): javadsl.CommandHandler[Command, String] =
          newCommandHandlerBuilder()
            .forAnyState()
            .onAnyCommand((state: String, cmd: Command) =>
              cmd match {
                case Update(value, replyTo) => Effect.persist(state + value).thenReply(replyTo, (_: String) => Done)
                case _                      => Effect.none()
              })
        override protected def changeEventHandler(): javadsl.ChangeEventHandler[? >: Command, ? >: String, ?] = null
      }

      val replyProbe = TestProbe[Done]()
      val ref = spawn(new JavaNullHandlerBehavior())
      ref ! Update("ok", replyProbe.ref)
      replyProbe.expectMessage(Done)
    }
  }
}
