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

package org.apache.pekko.pattern

import java.util.concurrent.{ CountDownLatch, TimeUnit }

import scala.concurrent.duration._
import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.actor._
import pekko.testkit._

import org.scalatest.concurrent.Eventually
import org.scalatest.prop.TableDrivenPropertyChecks._

object BackoffSupervisorSpec {

  class TestException extends RuntimeException with NoStackTrace

  object Child {
    def props(probe: ActorRef): Props =
      Props(new Child(probe))
  }

  class Child(probe: ActorRef) extends Actor {
    def receive: Receive = {
      case "boom" => throw new TestException
      case msg    => probe ! msg
    }
  }

  object ManualChild {
    def props(probe: ActorRef): Props =
      Props(new ManualChild(probe))
  }

  class ManualChild(probe: ActorRef) extends Actor {
    def receive: Receive = {
      case "boom" => throw new TestException
      case msg    =>
        probe ! msg
        context.parent ! BackoffSupervisor.Reset
    }
  }

  object SlowStoppingChild {
    def props(
        probe: ActorRef,
        enteringPostStop: CountDownLatch,
        allowPostStopToFinish: CountDownLatch): Props =
      Props(new SlowStoppingChild(probe, enteringPostStop, allowPostStopToFinish))
  }

  class SlowStoppingChild(
      probe: ActorRef,
      enteringPostStop: CountDownLatch,
      allowPostStopToFinish: CountDownLatch)
      extends Actor {
    private var blockInPostStop = false

    def receive: Receive = {
      case "boom" =>
        throw new TestException
      case "boom-slow-stop" =>
        blockInPostStop = true
        throw new TestException
      case msg =>
        probe ! msg
    }

    override def postStop(): Unit = {
      if (blockInPostStop) {
        enteringPostStop.countDown()
        allowPostStopToFinish.await(15, TimeUnit.SECONDS)
      }
    }
  }
}

class BackoffSupervisorSpec extends PekkoSpec with ImplicitSender with Eventually {
  import BackoffSupervisorSpec._

  def onStopOptions(props: Props = Child.props(testActor), maxNrOfRetries: Int = -1): BackoffOnStopOptions =
    BackoffOpts.onStop(props, "c1", 100.millis, 3.seconds, 0.2).withMaxNrOfRetries(maxNrOfRetries)
  def onFailureOptions(props: Props = Child.props(testActor), maxNrOfRetries: Int = -1): BackoffOnFailureOptions =
    BackoffOpts.onFailure(props, "c1", 100.millis, 3.seconds, 0.2).withMaxNrOfRetries(maxNrOfRetries)

  def create(options: BackoffOnStopOptions): ActorRef = system.actorOf(BackoffSupervisor.props(options))
  def create(options: BackoffOnFailureOptions): ActorRef = system.actorOf(BackoffSupervisor.props(options))

  "BackoffSupervisor" must {
    "start child again when it stops when using `Backoff.onStop`" in {
      val supervisor = create(onStopOptions())
      supervisor ! BackoffSupervisor.GetCurrentChild
      val c1 = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
      watch(c1)
      c1 ! PoisonPill
      expectTerminated(c1)
      awaitAssert {
        supervisor ! BackoffSupervisor.GetCurrentChild
        // new instance
        expectMsgType[BackoffSupervisor.CurrentChild].ref.get should !==(c1)
      }
    }

    "forward messages to the child" in {
      def assertForward(supervisor: ActorRef) = {
        supervisor ! "hello"
        expectMsg("hello")
      }
      assertForward(create(onStopOptions()))
      assertForward(create(onFailureOptions()))
    }

    "support custom supervision strategy" in {
      def assertCustomStrategy(supervisor: ActorRef) = {
        supervisor ! BackoffSupervisor.GetCurrentChild
        val c1 = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
        watch(c1)
        c1 ! "boom"
        expectTerminated(c1)
        awaitAssert {
          supervisor ! BackoffSupervisor.GetCurrentChild
          // new instance
          expectMsgType[BackoffSupervisor.CurrentChild].ref.get should !==(c1)
        }
      }
      filterException[TestException] {
        val stoppingStrategy = OneForOneStrategy() {
          case _: TestException => SupervisorStrategy.Stop
        }
        val restartingStrategy = OneForOneStrategy() {
          case _: TestException => SupervisorStrategy.Restart
        }

        assertCustomStrategy(create(onStopOptions().withSupervisorStrategy(stoppingStrategy)))

        assertCustomStrategy(create(onFailureOptions().withSupervisorStrategy(restartingStrategy)))
      }
    }

    "support default stopping strategy when using `Backoff.onStop`" in {
      filterException[TestException] {
        val supervisor = create(onStopOptions().withDefaultStoppingStrategy)
        supervisor ! BackoffSupervisor.GetCurrentChild
        val c1 = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
        watch(c1)
        supervisor ! BackoffSupervisor.GetRestartCount
        expectMsg(BackoffSupervisor.RestartCount(0))

        c1 ! "boom"
        expectTerminated(c1)
        awaitAssert {
          supervisor ! BackoffSupervisor.GetCurrentChild
          // new instance
          expectMsgType[BackoffSupervisor.CurrentChild].ref.get should !==(c1)
        }
        supervisor ! BackoffSupervisor.GetRestartCount
        expectMsg(BackoffSupervisor.RestartCount(1))

      }
    }

    "support manual reset" in {
      filterException[TestException] {
        def assertManualReset(supervisor: ActorRef) = {
          supervisor ! BackoffSupervisor.GetCurrentChild
          val c1 = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
          watch(c1)
          c1 ! "boom"
          expectTerminated(c1)

          awaitAssert {
            supervisor ! BackoffSupervisor.GetRestartCount
            expectMsg(BackoffSupervisor.RestartCount(1))
          }

          awaitAssert {
            supervisor ! BackoffSupervisor.GetCurrentChild
            // new instance
            expectMsgType[BackoffSupervisor.CurrentChild].ref.get should !==(c1)
          }

          supervisor ! "hello"
          expectMsg("hello")

          // making sure the Reset is handled by supervisor
          supervisor ! "hello"
          expectMsg("hello")

          supervisor ! BackoffSupervisor.GetRestartCount
          expectMsg(BackoffSupervisor.RestartCount(0))
        }

        val stoppingStrategy = OneForOneStrategy() {
          case _: TestException => SupervisorStrategy.Stop
        }
        val restartingStrategy = OneForOneStrategy() {
          case _: TestException => SupervisorStrategy.Restart
        }

        assertManualReset(
          create(onStopOptions(ManualChild.props(testActor)).withManualReset.withSupervisorStrategy(stoppingStrategy)))

        assertManualReset(
          create(
            onFailureOptions(ManualChild.props(testActor)).withManualReset.withSupervisorStrategy(restartingStrategy)))
      }
    }

    "reply to sender if replyWhileStopped is specified" in {
      filterException[TestException] {
        val supervisor = create(
          BackoffOpts
            .onFailure(Child.props(testActor), "c1", 100.seconds, 300.seconds, 0.2)
            .withMaxNrOfRetries(-1)
            .withReplyWhileStopped("child was stopped"))
        supervisor ! BackoffSupervisor.GetCurrentChild
        val c1 = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
        watch(c1)
        supervisor ! BackoffSupervisor.GetRestartCount
        expectMsg(BackoffSupervisor.RestartCount(0))

        c1 ! "boom"
        expectTerminated(c1)

        awaitAssert {
          supervisor ! BackoffSupervisor.GetRestartCount
          expectMsg(BackoffSupervisor.RestartCount(1))
        }

        supervisor ! "boom"
        expectMsg("child was stopped")
      }
    }

    "use provided actor while stopped and withHandlerWhileStopped is specified" in {
      val handler = system.actorOf(Props(new Actor {
        override def receive: Receive = {
          case "still there?" =>
            sender() ! "not here!"
        }
      }))
      filterException[TestException] {
        val supervisor = create(
          BackoffOpts
            .onFailure(Child.props(testActor), "c1", 100.seconds, 300.seconds, 0.2)
            .withMaxNrOfRetries(-1)
            .withHandlerWhileStopped(handler))
        supervisor ! BackoffSupervisor.GetCurrentChild
        val c1 = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
        watch(c1)
        supervisor ! BackoffSupervisor.GetRestartCount
        expectMsg(BackoffSupervisor.RestartCount(0))

        c1 ! "boom"
        expectTerminated(c1)

        awaitAssert {
          supervisor ! BackoffSupervisor.GetRestartCount
          expectMsg(BackoffSupervisor.RestartCount(1))
        }

        supervisor ! "still there?"
        expectMsg("not here!")
      }
    }

    "not reply to sender if replyWhileStopped is NOT specified" in {
      filterException[TestException] {
        val supervisor =
          create(
            BackoffOpts.onFailure(Child.props(testActor), "c1", 100.seconds, 300.seconds, 0.2).withMaxNrOfRetries(-1))
        supervisor ! BackoffSupervisor.GetCurrentChild
        val c1 = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
        watch(c1)
        supervisor ! BackoffSupervisor.GetRestartCount
        expectMsg(BackoffSupervisor.RestartCount(0))

        c1 ! "boom"
        expectTerminated(c1)

        awaitAssert {
          supervisor ! BackoffSupervisor.GetRestartCount
          expectMsg(BackoffSupervisor.RestartCount(1))
        }

        EventFilter.warning(pattern = ".*boom.*", occurrences = 1).intercept {
          supervisor ! "boom" // this will be sent to deadLetters
          expectNoMessage(500.milliseconds)
        }
      }
    }

    "correctly calculate the delay" in {
      val delayTable =
        Table(
          ("restartCount", "minBackoff", "maxBackoff", "randomFactor", "expectedResult"),
          (0, 0.minutes, 0.minutes, 0d, 0.minutes), (0, 5.minutes, 7.minutes, 0d, 5.minutes),
          (2, 5.seconds, 7.seconds, 0d, 7.seconds), (2, 5.seconds, 7.days, 0d, 20.seconds),
          (29, 5.minutes, 10.minutes, 0d, 10.minutes), (29, 10000.days, 10000.days, 0d, 10000.days),
          (Int.MaxValue, 10000.days, 10000.days, 0d, 10000.days))
      forAll(delayTable) {
        (
            restartCount: Int,
            minBackoff: FiniteDuration,
            maxBackoff: FiniteDuration,
            randomFactor: Double,
            expectedResult: FiniteDuration) =>
          val calculatedValue = RetrySupport.calculateDelay(restartCount, minBackoff, maxBackoff, randomFactor)
          assert(calculatedValue === expectedResult)
      }
    }

    "stop restarting the child after reaching maxNrOfRetries limit (Backoff.onStop)" in {
      val supervisorWatcher = TestProbe()
      val supervisor = create(onStopOptions(maxNrOfRetries = 2))
      def waitForChild: Option[ActorRef] = {
        eventually(timeout(1.second), interval(50.millis)) {
          supervisor ! BackoffSupervisor.GetCurrentChild
          val c = expectMsgType[BackoffSupervisor.CurrentChild].ref
          c.isDefined shouldBe true
        }

        supervisor ! BackoffSupervisor.GetCurrentChild
        expectMsgType[BackoffSupervisor.CurrentChild].ref
      }

      supervisorWatcher.watch(supervisor)

      supervisor ! BackoffSupervisor.GetRestartCount
      expectMsg(BackoffSupervisor.RestartCount(0))

      supervisor ! BackoffSupervisor.GetCurrentChild
      val c1 = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
      watch(c1)
      c1 ! PoisonPill
      expectTerminated(c1)

      // that we saw c1 terminated does not mean the supervisor did yet
      awaitAssert {
        supervisor ! BackoffSupervisor.GetRestartCount
        expectMsg(BackoffSupervisor.RestartCount(1))
      }
      val c2 = waitForChild.get
      awaitAssert(c2 should !==(c1))
      watch(c2)
      c2 ! PoisonPill
      expectTerminated(c2)

      // that we saw c2 terminated does not mean the supervisor did yet
      awaitAssert {
        supervisor ! BackoffSupervisor.GetRestartCount
        expectMsg(BackoffSupervisor.RestartCount(2))
      }
      val c3 = waitForChild.get
      awaitAssert(c3 should !==(c2))
      watch(c3)
      c3 ! PoisonPill
      expectTerminated(c3)
      supervisorWatcher.expectTerminated(supervisor)
    }

    "stop restarting the child after reaching maxNrOfRetries limit (Backoff.onFailure)" in {
      filterException[TestException] {
        val supervisorWatcher = TestProbe()
        val supervisor = create(onFailureOptions(maxNrOfRetries = 2))

        def waitForChild: Option[ActorRef] = {
          eventually(timeout(1.second), interval(50.millis)) {
            supervisor ! BackoffSupervisor.GetCurrentChild
            val c = expectMsgType[BackoffSupervisor.CurrentChild].ref
            c.isDefined shouldBe true
          }

          supervisor ! BackoffSupervisor.GetCurrentChild
          expectMsgType[BackoffSupervisor.CurrentChild].ref
        }

        supervisorWatcher.watch(supervisor)

        supervisor ! BackoffSupervisor.GetRestartCount
        expectMsg(BackoffSupervisor.RestartCount(0))

        supervisor ! BackoffSupervisor.GetCurrentChild
        val c1 = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
        watch(c1)
        c1 ! "boom"
        expectTerminated(c1)

        // that we saw c1 terminated does not mean the supervisor did yet
        awaitAssert {
          supervisor ! BackoffSupervisor.GetRestartCount
          expectMsg(BackoffSupervisor.RestartCount(1))
        }
        val c2 = waitForChild.get
        awaitAssert(c2 should !==(c1))
        watch(c2)
        c2 ! "boom"
        expectTerminated(c2)

        // that we saw c2 terminated does not mean the supervisor did yet
        awaitAssert {
          supervisor ! BackoffSupervisor.GetRestartCount
          expectMsg(BackoffSupervisor.RestartCount(2))
        }

        val c3 = waitForChild.get
        awaitAssert(c3 should !==(c2))
        watch(c3)
        c3 ! "boom"
        expectTerminated(c3)
        supervisorWatcher.expectTerminated(supervisor)
      }
    }

    "stop restarting the child if final stop message received (Backoff.onStop)" in {
      val stopMessage = "stop"
      val supervisorWatcher = TestProbe()
      val supervisor: ActorRef = create(onStopOptions(maxNrOfRetries = 100).withFinalStopMessage(_ == stopMessage))
      supervisor ! BackoffSupervisor.GetCurrentChild
      val c1 = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
      watch(c1)
      supervisorWatcher.watch(supervisor)

      supervisor ! stopMessage
      expectMsg("stop")
      c1 ! PoisonPill
      expectTerminated(c1)
      supervisorWatcher.expectTerminated(supervisor)
    }

    "supervisor must not stop when final stop message has not been received" in {
      val stopMessage = "stop"
      val supervisorWatcher = TestProbe()
      val supervisor: ActorRef = create(onStopOptions(maxNrOfRetries = 100).withFinalStopMessage(_ == stopMessage))
      supervisor ! BackoffSupervisor.GetCurrentChild
      val c1 = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
      watch(c1)
      supervisorWatcher.watch(supervisor)

      c1 ! PoisonPill
      expectTerminated(c1)
      // since actor stopped we can expect the two messages to end up in dead letters
      EventFilter.warning(pattern = ".*(ping|stop).*", occurrences = 1).intercept {
        supervisor ! "ping"
        supervisorWatcher.expectNoMessage(20.millis) // supervisor must not terminate

        supervisor ! stopMessage
        supervisorWatcher.expectTerminated(supervisor)
      }
    }

    "not let a stale AutoReset timer from a previous withinTimeRange window reset restartCount in a new window" in {
      filterException[TestException] {
        val supervisorWatcher = TestProbe()
        val supervisor = create(
          BackoffOpts
            .onFailure(Child.props(testActor), "c1", 50.millis, 5.seconds.dilated, 0.0)
            .withAutoReset(2800.millis.dilated)
            .withSupervisorStrategy(OneForOneStrategy(maxNrOfRetries = 2, withinTimeRange = 2000.millis.dilated) {
              case _: TestException => SupervisorStrategy.Restart
            }))
        supervisorWatcher.watch(supervisor)

        supervisor ! BackoffSupervisor.GetCurrentChild
        val c1 = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
        watch(c1)
        c1 ! "boom"
        expectTerminated(c1)

        val c2 = awaitAssert {
          supervisor ! BackoffSupervisor.GetCurrentChild
          val ref = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
          ref should !==(c1)
          ref
        }

        // Let window 1 (2000ms) elapse while c2's AutoReset (2800ms) still has ~650ms remaining
        expectNoMessage(2150.millis.dilated)
        supervisor ! BackoffSupervisor.GetRestartCount
        expectMsg(BackoffSupervisor.RestartCount(0))

        // Crash c2 to open window 2 (2000ms budget) with restartCount = 1
        watch(c2)
        c2 ! "boom"
        expectTerminated(c2)

        val c3 = awaitAssert {
          supervisor ! BackoffSupervisor.GetCurrentChild
          val ref = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
          ref should !==(c2)
          ref
        }
        supervisor ! BackoffSupervisor.GetRestartCount
        expectMsg(BackoffSupervisor.RestartCount(1))

        // Wait past c2's original 2800ms AutoReset deadline while keeping > 1s left in window 2 and < 2800ms for c3
        expectNoMessage(850.millis.dilated)
        supervisor ! BackoffSupervisor.GetRestartCount
        expectMsg(BackoffSupervisor.RestartCount(1))

        // Exhausting the remaining retry budget inside window 2 must still terminate the supervisor
        watch(c3)
        c3 ! "boom"
        expectTerminated(c3)

        val c4 = awaitAssert {
          supervisor ! BackoffSupervisor.GetCurrentChild
          val ref = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
          ref should !==(c3)
          ref
        }
        c4 ! "boom"
        supervisorWatcher.expectTerminated(supervisor)
      }
    }

    "not let a stale withinTimeRange timer from a window cleared by AutoReset reset a newer window" in {
      filterException[TestException] {
        val supervisorWatcher = TestProbe()
        val supervisor = create(
          BackoffOpts
            .onFailure(Child.props(testActor), "c1", 50.millis, 5.seconds.dilated, 0.0)
            .withAutoReset(1400.millis.dilated)
            .withSupervisorStrategy(OneForOneStrategy(maxNrOfRetries = 2, withinTimeRange = 2200.millis.dilated) {
              case _: TestException => SupervisorStrategy.Restart
            }))
        supervisorWatcher.watch(supervisor)

        supervisor ! BackoffSupervisor.GetCurrentChild
        val c1 = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
        watch(c1)
        c1 ! "boom"
        expectTerminated(c1)

        val c2 = awaitAssert {
          supervisor ! BackoffSupervisor.GetCurrentChild
          val ref = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
          ref should !==(c1)
          ref
        }

        // Let c2 run past AutoReset (1400ms) while window 1's 2200ms timer is still ~600ms away
        expectNoMessage(1550.millis.dilated)
        supervisor ! BackoffSupervisor.GetRestartCount
        expectMsg(BackoffSupervisor.RestartCount(0))

        // Crash c2 at ~1600ms to open window 2 (closes at ~3800ms) with restartCount = 1; c3 AutoReset is at ~3050ms
        watch(c2)
        c2 ! "boom"
        expectTerminated(c2)

        val c3 = awaitAssert {
          supervisor ! BackoffSupervisor.GetCurrentChild
          val ref = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
          ref should !==(c2)
          ref
        }
        supervisor ! BackoffSupervisor.GetRestartCount
        expectMsg(BackoffSupervisor.RestartCount(1))

        // Wait past window 1's stale 2200ms timer (~2400ms total), well before c3's 3050ms AutoReset and window 2's 3800ms end
        expectNoMessage(750.millis.dilated)
        supervisor ! BackoffSupervisor.GetRestartCount
        expectMsg(BackoffSupervisor.RestartCount(1))

        watch(c3)
        c3 ! "boom"
        expectTerminated(c3)

        val c4 = awaitAssert {
          supervisor ! BackoffSupervisor.GetCurrentChild
          val ref = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
          ref should !==(c3)
          ref
        }
        c4 ! "boom"
        supervisorWatcher.expectTerminated(supervisor)
      }
    }

    "reset restartCount when withinTimeRange elapses while a failed child is still stopping" in {
      filterException[TestException] {
        val enteringPostStop = new CountDownLatch(1)
        val allowPostStopToFinish = new CountDownLatch(1)
        val supervisor = create(
          BackoffOpts
            .onFailure(
              SlowStoppingChild.props(testActor, enteringPostStop, allowPostStopToFinish),
              "c1",
              50.millis,
              5.seconds.dilated,
              0.0)
            .withManualReset
            .withSupervisorStrategy(OneForOneStrategy(maxNrOfRetries = 2, withinTimeRange = 1500.millis.dilated) {
              case _: TestException => SupervisorStrategy.Restart
            }))

        def awaitNewChild(previous: ActorRef): ActorRef = awaitAssert {
          supervisor ! BackoffSupervisor.GetCurrentChild
          val ref = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
          ref should !==(previous)
          ref
        }

        try {
          supervisor ! BackoffSupervisor.GetCurrentChild
          val c1 = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
          c1 ! "boom"
          val c2 = awaitNewChild(c1)

          // Second failure of the window: hold the child in postStop until the window has elapsed
          c2 ! "boom-slow-stop"
          enteringPostStop.await(10, TimeUnit.SECONDS) shouldBe true
          expectNoMessage(1700.millis.dilated)
          allowPostStopToFinish.countDown()

          val c3 = awaitNewChild(c2)
          supervisor ! BackoffSupervisor.GetRestartCount
          expectMsg(BackoffSupervisor.RestartCount(0))

          // The retry budget is fresh again, so another failure must not terminate the supervisor
          c3 ! "boom"
          awaitNewChild(c3)
          supervisor ! BackoffSupervisor.GetRestartCount
          expectMsg(BackoffSupervisor.RestartCount(1))
        } finally {
          allowPostStopToFinish.countDown()
        }
      }
    }

    "not reset restartCount when AutoReset expires while a failed child is still stopping" in {
      filterException[TestException] {
        def assertNoResetDuringSlowPostStop(useOnStop: Boolean): Unit = {
          val enteringPostStop = new CountDownLatch(1)
          val allowPostStopToFinish = new CountDownLatch(1)
          val childProps = SlowStoppingChild.props(testActor, enteringPostStop, allowPostStopToFinish)
          val supervisorWatcher = TestProbe()
          val supervisor =
            if (useOnStop)
              create(
                BackoffOpts
                  .onStop(childProps, "c1", 50.millis, 5.seconds.dilated, 0.0)
                  .withAutoReset(1500.millis.dilated)
                  .withDefaultStoppingStrategy
                  .withMaxNrOfRetries(2))
            else
              create(
                BackoffOpts
                  .onFailure(childProps, "c1", 50.millis, 5.seconds.dilated, 0.0)
                  .withAutoReset(1500.millis.dilated)
                  .withMaxNrOfRetries(2))
          supervisorWatcher.watch(supervisor)

          try {
            supervisor ! BackoffSupervisor.GetCurrentChild
            val c1 = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
            watch(c1)
            c1 ! "boom"
            expectTerminated(c1)

            val c2 = awaitAssert {
              supervisor ! BackoffSupervisor.GetCurrentChild
              val ref = expectMsgType[BackoffSupervisor.CurrentChild].ref.get
              ref should !==(c1)
              ref
            }
            awaitAssert {
              supervisor ! BackoffSupervisor.GetRestartCount
              expectMsg(BackoffSupervisor.RestartCount(1))
            }

            // Fail c2 well before its 1500ms AutoReset and hold it in postStop
            c2 ! "boom-slow-stop"
            enteringPostStop.await(10, TimeUnit.SECONDS) shouldBe true

            // Let c2's 1500ms AutoReset timer fire while c2 is still terminating
            expectNoMessage(1700.millis.dilated)
          } finally {
            allowPostStopToFinish.countDown()
          }

          awaitAssert {
            supervisor ! BackoffSupervisor.GetRestartCount
            expectMsg(BackoffSupervisor.RestartCount(2))
          }

          val c3 = awaitAssert {
            supervisor ! BackoffSupervisor.GetCurrentChild
            expectMsgType[BackoffSupervisor.CurrentChild].ref.get
          }
          c3 ! "boom"
          supervisorWatcher.expectTerminated(supervisor)
        }

        assertNoResetDuringSlowPostStop(useOnStop = false)
        assertNoResetDuringSlowPostStop(useOnStop = true)
      }
    }
  }
}
