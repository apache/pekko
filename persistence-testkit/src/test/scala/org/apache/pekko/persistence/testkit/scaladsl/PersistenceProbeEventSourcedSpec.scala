/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.testkit.scaladsl

import org.apache.pekko
import pekko.Done
import pekko.actor.typed.scaladsl.{ ActorContext, Behaviors }
import pekko.actor.typed.{ Behavior, RecipientRef }
import pekko.persistence.typed.scaladsl._
import pekko.persistence.typed.{ PersistenceId, RecoveryCompleted }

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

object PersistenceProbeEventSourcedSpec {
  object BehaviorUnderTest {
    sealed trait Command

    case class PersistDomainEvent(replyTo: RecipientRef[Done]) extends Command
    case class PersistDomainEventIfBefore(count: Int, replyTo: RecipientRef[Boolean]) extends Command
    case class PersistDomainEventAfter(count: Int, replyTo: RecipientRef[Done]) extends Command
    case class NotifyAfter(count: Int, notifyTo: RecipientRef[Done], replyTo: RecipientRef[Boolean]) extends Command
    case class GetSequenceNumber(replyTo: RecipientRef[Long]) extends Command
    case object SnapshotNow extends Command

    sealed trait Event
    case object DomainEvent extends Event
    case object SnapshotMade extends Event
    case class ObserverAdded(count: Int, notifyTo: RecipientRef[Done]) extends Event

    case class State(domainEvtCount: Int, notifyAfter: Map[Int, RecipientRef[Done]], nextNotifyAt: Int)

    val initialState = State(0, Map.empty, Int.MaxValue)

    def apply(id: String, recoveryDone: RecipientRef[Done]): Behavior[Command] =
      Behaviors.setup { context =>
        context.setLoggerName(s"entity-$id")

        EventSourcedBehavior[Command, Event, State](
          persistenceId = PersistenceId.ofUniqueId(id),
          emptyState = initialState,
          commandHandler = applyCommand(_, _, context),
          eventHandler = applyEvent(_, _))
          .receiveSignal {
            case (state, RecoveryCompleted) =>
              context.log.debug("Recovered state for id [{}] is [{}]", id, state)
              recoveryDone ! Done
          }
          .snapshotWhen {
            case (_, SnapshotMade, _) => true
            case _                    => false
          }
          .withRetention(RetentionCriteria.snapshotEvery(numberOfEvents = 3, keepNSnapshots = 2))
          .withTagger {
            case DomainEvent => Set("domain")
            case _           => Set.empty
          }
      }

    private def applyCommand(state: State, cmd: Command, context: ActorContext[Command]): Effect[Event, State] = {
      def persistDomainEvent[Reply](replyTo: RecipientRef[Reply], reply: Reply): Effect[Event, State] =
        Effect
          .persist[Event, State](DomainEvent)
          .thenRun { newState =>
            state.notifyAfter.keysIterator
              .filter { at =>
                (at <= newState.nextNotifyAt) && !newState.notifyAfter.isDefinedAt(at)
              }
              .foreach { at =>
                state.notifyAfter(at) ! Done
              }

            replyTo ! reply
          }
          .thenUnstashAll()

      cmd match {
        case PersistDomainEvent(replyTo) => persistDomainEvent(replyTo, Done)

        case PersistDomainEventIfBefore(count, replyTo) =>
          if (state.domainEvtCount >= count) {
            context.log.info("Rejecting PersistDomainEventIfBefore as domainEvtCount = {}", state.domainEvtCount)
            Effect.none.thenRun(_ => replyTo ! false)
          } else persistDomainEvent(replyTo, true)

        case PersistDomainEventAfter(count, replyTo) =>
          if (state.domainEvtCount < count) Effect.stash()
          else persistDomainEvent(replyTo, Done)

        case NotifyAfter(count, notifyTo, replyTo) =>
          if (state.domainEvtCount >= count) {
            Effect.none.thenRun { _ =>
              notifyTo ! Done
              replyTo ! true
            }
          } else if (state.notifyAfter.isDefinedAt(count)) {
            Effect.none.thenRun(_ => replyTo ! false)
          } else {
            Effect.persist(ObserverAdded(count, notifyTo)).thenRun(_ => replyTo ! true)
          }

        case SnapshotNow => Effect.persist(SnapshotMade)

        case GetSequenceNumber(replyTo) =>
          Effect.none.thenRun(_ => replyTo ! EventSourcedBehavior.lastSequenceNumber(context))
      }
    }

    private[scaladsl] def applyEvent(state: State, evt: Event): State =
      evt match {
        case DomainEvent =>
          val nextDomainEvtCount = state.domainEvtCount + 1

          if (nextDomainEvtCount < state.nextNotifyAt) state.copy(domainEvtCount = nextDomainEvtCount)
          else {
            import scala.collection.mutable

            val (nextNNA, nextNotifyAfter) = {
              var lowestNotifyAt = Int.MaxValue
              val inProgress = mutable.Map.empty[Int, RecipientRef[Done]]

              state.notifyAfter.keysIterator.foreach { at =>
                if (at > nextDomainEvtCount) {
                  lowestNotifyAt = lowestNotifyAt.min(at)
                  inProgress += (at -> state.notifyAfter(at))
                }
                // else ()
              }

              lowestNotifyAt -> inProgress.toMap
            }

            state.copy(domainEvtCount = nextDomainEvtCount, notifyAfter = nextNotifyAfter, nextNotifyAt = nextNNA)
          }

        case SnapshotMade                   => state
        case ObserverAdded(count, notifyTo) =>
          val nextNNA = state.nextNotifyAt.min(count)
          val nextNotifyAfter = state.notifyAfter.updated(count, notifyTo)

          state.copy(notifyAfter = nextNotifyAfter, nextNotifyAt = nextNNA)
      }
  }
}

class PersistenceProbeEventSourcedSpec extends AnyWordSpec with Matchers {
  import PersistenceProbeEventSourcedSpec._

  import pekko.actor.testkit.typed.scaladsl._

  import org.slf4j.event.Level

  "PersistenceProbe EventSourcedBehavior" must {
    "generate a failing behavior from a non-EventSourcedBehavior" in {
      val notEventSourced =
        Behaviors.receive[Any] { (context, msg) =>
          context.log.info("Got message {}", msg)
          Behaviors.same
        }

      val persistenceProbe = PersistenceProbeBehavior.fromEventSourced[Any, Any, Any](notEventSourced)
      an[AssertionError] shouldBe thrownBy { persistenceProbe.behaviorTestKit }
      an[AssertionError] shouldBe thrownBy { persistenceProbe.eventProbe.extract() }
      an[AssertionError] shouldBe thrownBy { persistenceProbe.snapshotProbe.extract() }
    }

    "generate a Behavior from an EventSourcedBehavior and process RecoveryCompleted" in {
      import BehaviorUnderTest._

      val recoveryDone = TestInbox[Done]()
      val behavior = BehaviorUnderTest("test-1", recoveryDone.ref)

      // accessor API
      val persistenceProbe = PersistenceProbeBehavior.fromEventSourced[Command, Event, State](behavior)
      val testkit = persistenceProbe.behaviorTestKit
      val eventProbe = persistenceProbe.eventProbe
      val snapshotProbe = persistenceProbe.snapshotProbe

      assert(!eventProbe.hasEffects, "should not be events")
      assert(!snapshotProbe.hasEffects, "should not be snapshots")
      recoveryDone.expectMessage(Done)
      val logs = testkit.logEntries()
      logs.size shouldBe 1
      logs.head.level shouldBe Level.DEBUG
      logs.head.message shouldBe s"Recovered state for id [test-1] is [${State(0, Map.empty, Int.MaxValue)}]"
    }

    "publish events and evolve observed state in response to commands" in {
      import BehaviorUnderTest._

      val behavior = BehaviorUnderTest("test-1", TestInbox[Done]().ref)
      val replyTo = TestInbox[Done]()

      // resource-style API
      PersistenceProbeBehavior.fromEventSourced[Command, Event, State](behavior) {
        (testkit, eventProbe, snapshotProbe) =>
          testkit.clearLog()

          testkit.run(PersistDomainEvent(replyTo.ref))
          replyTo.expectMessage(Done)
          eventProbe.expectPersisted(DomainEvent, Set("domain"))
          snapshotProbe.drain() shouldBe empty
          assert(!testkit.hasEffects(), "should have no effects")
          testkit.clearLog()

          testkit.run(SnapshotNow)
          assert(!replyTo.hasMessages, "should not be a reply")

          val PersistenceEffect(_, seqNr, tags) = eventProbe.expectPersistedType[SnapshotMade.type]()
          seqNr shouldBe 2
          tags shouldBe empty

          snapshotProbe.expectPersisted(State(1, Map.empty, Int.MaxValue))
      }
    }

    "tag each event in a batch with its own resulting state" in {
      val behavior = EventSourcedBehavior[Unit, Int, Int](
        PersistenceId.ofUniqueId("batch-tags"),
        0,
        (_, _) => Effect.persist(List(2, 3)),
        _ + _).withTaggerForState((state, _) => Set(s"total-$state"))

      PersistenceProbeBehavior.fromEventSourced[Unit, Int, Int](behavior) { (testkit, events, _) =>
        testkit.run(())
        events.drain() shouldBe Seq(PersistenceEffect(2, 1L, Set("total-2")), PersistenceEffect(3, 2L, Set("total-5")))
      }
    }

    "evaluate the snapshot predicate during the batch and snapshot its final state once" in {
      val behavior = EventSourcedBehavior[Unit, Int, Int](
        PersistenceId.ofUniqueId("batch-snapshot"),
        0,
        (_, _) => Effect.persist(List(2, 3, 4)),
        _ + _).snapshotWhen((state, event, seqNr) => state == 2 && event == 3 && seqNr == 2L)

      PersistenceProbeBehavior.fromEventSourced[Unit, Int, Int](behavior) { (testkit, _, snapshots) =>
        testkit.run(())
        snapshots.drain() shouldBe Seq(PersistenceEffect(9, 3L, Set.empty))
      }
    }

    "notice a retention boundary inside a batch even when it starts at a nonzero offset" in {
      val behavior = EventSourcedBehavior[Unit, Int, Int](
        PersistenceId.ofUniqueId("batch-retention"),
        0,
        (_, _) => Effect.persist(List(2, 3)),
        _ + _).withRetention(RetentionCriteria.snapshotEvery(numberOfEvents = 3, keepNSnapshots = 2))

      PersistenceProbeBehavior.fromEventSourced[Unit, Int, Int](behavior, Some(10 -> 2L)) { (testkit, _, snapshots) =>
        testkit.run(())
        snapshots.drain() shouldBe Seq(PersistenceEffect(15, 4L, Set.empty))
      }
    }

    "not publish a prefix of a lazy batch if a later event handler fails" in {
      val behavior = EventSourcedBehavior[Unit, Int, Int](
        PersistenceId.ofUniqueId("batch-failure"),
        0,
        (_, _) => Effect.persist(LazyList(2, 3)),
        (state, evt) => if (evt == 3) throw new IllegalStateException("rejected") else state + evt)

      PersistenceProbeBehavior.fromEventSourced[Unit, Int, Int](behavior) { (testkit, events, snapshots) =>
        val failure = the[IllegalStateException] thrownBy testkit.run(())
        failure.getMessage shouldBe "rejected"
        events.hasEffects shouldBe false
        snapshots.hasEffects shouldBe false
      }
    }

    "not publish events if the event handler fails" in {
      val behavior =
        EventSourcedBehavior[Int, Int, Unit](
          persistenceId = PersistenceId.ofUniqueId("degenerator"),
          emptyState = (),
          commandHandler = { (_, cmd: Int) =>
            cmd match {
              case nothing if nothing < 1 => Effect.none
              case 1                      => Effect.persist(1)
              case n                      => Effect.persist(Range(n, 0, -1)) // count down to 1
            }
          },
          eventHandler = { (_, evt) =>
            if (evt == 1) throw new RuntimeException("Kaboom!")
          })

      PersistenceProbeBehavior.fromEventSourced[Int, Int, Unit](behavior) { (testkit, eventProbe, _) =>
        val oneException = the[RuntimeException] thrownBy testkit.run(1)
        oneException.getMessage shouldBe "Kaboom!"
        eventProbe.hasEffects shouldBe false

        val twoException = the[RuntimeException] thrownBy testkit.run(2)
        twoException.getMessage shouldBe "Kaboom!"
        eventProbe.hasEffects shouldBe false
      }
    }

    "allow a state and starting offset to be injected" in {
      import BehaviorUnderTest._

      val recoveryDone = TestInbox[Done]()
      val behavior = BehaviorUnderTest("test-1", recoveryDone.ref)

      val notify3 = TestInbox[Done]()
      val initialState =
        Seq(ObserverAdded(3, notify3.ref), SnapshotMade, DomainEvent, DomainEvent)
          .foldLeft(State(0, Map.empty, Int.MaxValue))(applyEvent _)

      PersistenceProbeBehavior.fromEventSourced[Command, Event, State](behavior, Some(initialState -> 41L)) {
        (testkit, eventProbe, snapshotProbe) =>
          recoveryDone.expectMessage(Done)
          val logs = testkit.logEntries()
          logs.size shouldBe 1
          logs.head.level shouldBe Level.DEBUG
          logs.head.message shouldBe s"Recovered state for id [test-1] is [$initialState]"
          eventProbe.drain() shouldBe empty
          snapshotProbe.drain() shouldBe empty
          assert(!notify3.hasMessages, "no messages should be sent to notify3")

          val replyTo = TestInbox[Done]()
          testkit.run(PersistDomainEventAfter(2, replyTo.ref))
          assert(!testkit.hasEffects(), "should be no testkit effects")
          eventProbe.extract() shouldBe PersistenceEffect(DomainEvent, 42, Set("domain"))
          snapshotProbe.expectPersisted(State(3, Map.empty, Int.MaxValue))

          notify3.expectMessage(Done)
          replyTo.expectMessage(Done)
      }
    }

    "stash and unstash properly" in {
      import BehaviorUnderTest._

      val behavior = BehaviorUnderTest("test-1", TestInbox[Done]().ref)

      PersistenceProbeBehavior.fromEventSourced[Command, Event, State](behavior, None) {
        (testkit, eventProbe, snapshotProbe) =>
          val replyTo1 = TestInbox[Done]()
          val pde = PersistDomainEvent(TestInbox[Done]().ref)

          // stashes
          testkit.run(PersistDomainEventAfter(1, replyTo1.ref))
          eventProbe.drain() shouldBe empty
          snapshotProbe.drain() shouldBe empty
          assert(!replyTo1.hasMessages, "have not persisted first domain event")

          // unstashes
          testkit.run(pde)
          replyTo1.expectMessage(Done)

          // unstash, but nothing in the stash
          testkit.run(pde)
          assert(!replyTo1.hasMessages, "should not send again")
      }
    }

    "retrieve sequence number properly" in {
      import BehaviorUnderTest._

      val behavior = BehaviorUnderTest("test-1", TestInbox[Done]().ref)

      val randomStartingOffset =
        scala.util.Random.nextLong() match {
          case Long.MinValue => Long.MaxValue
          case x if x < 0    => -x
          case x             => x
        }

      PersistenceProbeBehavior.fromEventSourced[Command, Event, State](behavior,
        Some(initialState -> randomStartingOffset)) {
        (testkit, eventProbe, snapshotProbe) =>
          val replyTo = TestInbox[Long]()

          testkit.run(GetSequenceNumber(replyTo.ref))
          eventProbe.drain() shouldBe empty
          snapshotProbe.drain() shouldBe empty
          replyTo.expectMessage(randomStartingOffset)
      }
    }
  }
}
