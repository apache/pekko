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

package org.apache.pekko.actor

import java.util.concurrent.{ ConcurrentLinkedQueue, CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }

import scala.annotation.nowarn
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.util.control.NonFatal

import org.apache.pekko
import pekko.pattern.ask
import pekko.testkit.DefaultTimeout
import pekko.testkit.PekkoSpec
import pekko.testkit.TestProbe
import pekko.testkit.{ EventFilter, filterEvents }

object SupervisorMiscSpec {
  val config = """
    pinned-dispatcher {
      executor = thread-pool-executor
      type = PinnedDispatcher
    }
    test-dispatcher {
    }
    """
}

@nowarn
class SupervisorMiscSpec extends PekkoSpec(SupervisorMiscSpec.config) with DefaultTimeout {

  "A Supervisor" must {

    "restart a crashing actor and its dispatcher for any dispatcher" in {
      filterEvents(EventFilter[Exception]("Kill")) {
        val countDownLatch = new CountDownLatch(4)

        val supervisor = system.actorOf(Props(
          new Supervisor(OneForOneStrategy(maxNrOfRetries = 3, withinTimeRange = 5.seconds)(List(classOf[Exception])))))

        val workerProps = Props(new Actor {
          override def postRestart(cause: Throwable): Unit = { countDownLatch.countDown() }
          def receive = {
            case "status" => this.sender() ! "OK"
            case _        => this.context.stop(self)
          }
        })

        val actor1, actor2 =
          Await.result((supervisor ? workerProps.withDispatcher("pinned-dispatcher")).mapTo[ActorRef], timeout.duration)

        val actor3 =
          Await.result((supervisor ? workerProps.withDispatcher("test-dispatcher")).mapTo[ActorRef], timeout.duration)

        val actor4 =
          Await.result((supervisor ? workerProps.withDispatcher("pinned-dispatcher")).mapTo[ActorRef], timeout.duration)

        actor1 ! Kill
        actor2 ! Kill
        actor3 ! Kill
        actor4 ! Kill

        countDownLatch.await(10, TimeUnit.SECONDS)

        Seq("actor1" -> actor1, "actor2" -> actor2, "actor3" -> actor3, "actor4" -> actor4)
          .map {
            case (id, ref) => (id, ref ? "status")
          }
          .foreach {
            case (id, f) => (id, Await.result(f, timeout.duration)) should ===((id, "OK"))
          }
      }
    }

    "be able to create named children in its constructor" in {
      val a = system.actorOf(Props(new Actor {
        context.actorOf(Props.empty, "bob")
        def receive = { case x: Exception => throw x }
        override def preStart(): Unit = testActor ! "preStart"
      }))
      val m = "weird message"
      EventFilter[Exception](m, occurrences = 1).intercept {
        a ! new Exception(m)
      }
      expectMsg("preStart")
      expectMsg("preStart")
      a.isTerminated should ===(false)
    }

    "be able to recreate child when old child is Terminated" in {
      val parent = system.actorOf(Props(new Actor {
        val kid = context.watch(context.actorOf(Props.empty, "foo"))
        def receive = {
          case Terminated(`kid`) =>
            try {
              val newKid = context.actorOf(Props.empty, "foo")
              val result =
                if (newKid eq kid) "Failure: context.actorOf returned the same instance!"
                else if (!kid.isTerminated) "Kid is zombie"
                else if (newKid.isTerminated) "newKid was stillborn"
                else if (kid.path != newKid.path) "The kids do not share the same path"
                else "green"
              testActor ! result
            } catch {
              case NonFatal(e) => testActor ! e
            }
          case "engage" => context.stop(kid)
        }
      }))
      parent ! "engage"
      expectMsg("green")
    }

    "not be able to recreate child when old child is alive" in {
      val parent = system.actorOf(Props(new Actor {
        def receive = {
          case "engage" =>
            try {
              val kid = context.actorOf(Props.empty, "foo")
              context.stop(kid)
              context.actorOf(Props.empty, "foo")
              testActor ! "red"
            } catch {
              case _: InvalidActorNameException => testActor ! "green"
            }
        }
      }))
      parent ! "engage"
      expectMsg("green")
    }

    "be able to create a similar kid in the fault handling strategy" in {
      val parent = system.actorOf(Props(new Actor {
        override val supervisorStrategy = new OneForOneStrategy()(SupervisorStrategy.defaultStrategy.decider) {
          override def handleChildTerminated(
              context: ActorContext,
              child: ActorRef,
              children: Iterable[ActorRef]): Unit = {
            val newKid = context.actorOf(Props.empty, child.path.name)
            testActor ! { if ((newKid ne child) && newKid.path == child.path) "green" else "red" }
          }
        }

        def receive = { case "engage" => context.stop(context.actorOf(Props.empty, "Robert")) }
      }))
      parent ! "engage"
      expectMsg("green")
      EventFilter[IllegalStateException]("handleChildTerminated failed", occurrences = 1).intercept {
        system.stop(parent)
      }
    }

    "expose the failing child as sender during supervision but not after the failure is handled" in {
      val parent = system.actorOf(Props(new Actor {
        override val supervisorStrategy = OneForOneStrategy() {
          case _: Exception => testActor ! sender(); SupervisorStrategy.Stop
        }
        override def postStop(): Unit = testActor ! sender()
        def receive = {
          case "doit" => context.actorOf(Props.empty, "child") ! Kill
        }
      }))
      try {
        EventFilter[ActorKilledException](occurrences = 1).intercept {
          parent ! "doit"
        }
        val p = expectMsgType[ActorRef].path
        p.parent should ===(parent.path)
        p.name should ===("child")
      } finally system.stop(parent)

      // Stopping the parent is a system message: no intervening user message replaces its current sender.
      expectMsg(system.deadLetters)
    }

    "retain the failing child as sender in preRestart after escalation" in {
      val grandparent = system.actorOf(Props(new Supervisor(OneForOneStrategy(loggingEnabled = false) {
        case _: ActorKilledException => SupervisorStrategy.Restart
      })))
      try {
        val parentProps = Props(new Actor {
          override val supervisorStrategy = OneForOneStrategy(loggingEnabled = false) {
            case _: ActorKilledException => SupervisorStrategy.Escalate
          }
          override def preRestart(reason: Throwable, message: Option[Any]): Unit = {
            testActor ! sender()
            super.preRestart(reason, message)
          }
          def receive: Receive = {
            case "child" => sender() ! context.actorOf(Props.empty)
            case "ping"  => sender() ! "pong"
          }
        })
        grandparent.tell(parentProps, testActor)
        val parent = expectMsgType[ActorRef]
        parent.tell("child", testActor)
        val child = expectMsgType[ActorRef]
        child ! Kill

        // No intervening user message supplies this sender: it comes from the escalated failure.
        expectMsg(child)
        parent.tell("ping", testActor)
        expectMsg("pong")
      } finally system.stop(grandparent)
    }

    "clear the failing child's sender after resuming an escalated parent" in {
      withResumedParent() { (probe, parent, _) =>
        // No user message is sent to the parent between escalation and the postStop observation.
        system.stop(parent)
        probe.expectMsg(system.deadLetters)
      }
    }

    "not attribute a later child-termination callback failure to the resumed child" in {
      val later = new IllegalStateException("termination hook")
      withResumedParent(Some(later)) { (probe, _, child) =>
        EventFilter[IllegalStateException]("handleChildTerminated failed", occurrences = 1).intercept {
          system.stop(child)
        }
        // The new failure came from a system callback, not a child or a user message.
        probe.expectMsg((later, None, system.deadLetters))
      }
    }

    "not propagate handleChildTerminated failures to its supervisor during shutdown" in {
      val probe = TestProbe()
      val grandparentFailures = new AtomicInteger(0)
      val siblingRestarts = new AtomicInteger(0)
      val shutdownBoom = new IllegalStateException("shutdown handleChildTerminated boom")

      val grandparent = system.actorOf(Props(new Actor {
        override val supervisorStrategy = AllForOneStrategy(loggingEnabled = false) {
          case _ =>
            grandparentFailures.incrementAndGet()
            SupervisorStrategy.Restart
        }
        val sibling = context.actorOf(Props(new Actor {
            override def preRestart(reason: Throwable, message: Option[Any]): Unit = {
              siblingRestarts.incrementAndGet()
              super.preRestart(reason, message)
            }
            def receive: Receive = {
              case "ping" => sender() ! "alive"
            }
          }), "sibling")
        val victim = context.actorOf(Props(new Actor {
            override val supervisorStrategy = new OneForOneStrategy(loggingEnabled = false)(
              SupervisorStrategy.defaultDecider) {
              override def handleChildTerminated(
                  ctx: ActorContext,
                  child: ActorRef,
                  children: Iterable[ActorRef]): Unit =
                throw shutdownBoom
            }
            context.actorOf(Props.empty, "grandchild")
            def receive: Receive = {
              case "ready" => sender() ! "ready"
            }
          }), "victim")

        def receive: Receive = {
          case "refs" => sender() ! ((victim, sibling))
          case "ping" => sender() ! "grandparent-alive"
        }
      }))

      try {
        probe.send(grandparent, "refs")
        val (victim, sibling) = probe.expectMsgType[(ActorRef, ActorRef)]
        probe.send(victim, "ready")
        probe.expectMsg("ready")
        probe.send(sibling, "ping")
        probe.expectMsg("alive")

        watch(victim)
        EventFilter[IllegalStateException]("handleChildTerminated failed", occurrences = 1).intercept {
          system.stop(victim)
          expectTerminated(victim)
        }

        probe.send(grandparent, "ping")
        probe.expectMsg("grandparent-alive")
        probe.send(sibling, "ping")
        probe.expectMsg("alive")
        grandparentFailures.get() should ===(0)
        siblingRestarts.get() should ===(0)
      } finally system.stop(grandparent)
    }

    Seq("resume" -> SupervisorStrategy.Resume, "restart" -> SupervisorStrategy.Restart).foreach {
      case (label, directive) =>
        s"suppress cascading handleChildTerminated failures while awaiting $label without double-suspending" in {
          val probe = TestProbe()
          val firstFailure = new IllegalStateException(s"first failure before $label")
          val cascadingFailure = new IllegalStateException(s"cascading hook failure before $label")
          val supervisionCalls = new AtomicInteger(0)
          val parentEnteredDecider = new CountDownLatch(1)
          val releaseDirective = new CountDownLatch(1)
          val firstHookRan = new CountDownLatch(1)
          val secondHookRan = new CountDownLatch(1)
          val throwOnFirstG1 = new AtomicBoolean(true)

          val parent = system.actorOf(Props(new Actor {
            override val supervisorStrategy = OneForOneStrategy(maxNrOfRetries = 1, loggingEnabled = false) {
              case e if e eq firstFailure =>
                supervisionCalls.incrementAndGet()
                parentEnteredDecider.countDown()
                assert(releaseDirective.await(5, TimeUnit.SECONDS), "timed out waiting to release directive")
                directive
              case _ =>
                supervisionCalls.incrementAndGet()
                SupervisorStrategy.Stop
            }
            val child = context.actorOf(Props(new Actor {
                override val supervisorStrategy = new OneForOneStrategy(loggingEnabled = false)(
                  SupervisorStrategy.defaultDecider) {
                  override def handleChildTerminated(
                      ctx: ActorContext,
                      terminated: ActorRef,
                      children: Iterable[ActorRef]): Unit =
                    if (terminated.path.name == "g1" && throwOnFirstG1.compareAndSet(true, false)) {
                      firstHookRan.countDown()
                      throw cascadingFailure
                    } else if (terminated.path.name == "g2") {
                      secondHookRan.countDown()
                    }
                }
                val g1 = context.actorOf(Props.empty, "g1")
                val g2 = context.actorOf(Props.empty, "g2")

                def receive: Receive = {
                  case "grandchildren" => sender() ! ((g1, g2))
                  case "fail"          => throw firstFailure
                  case "ping"          => sender() ! "pong"
                }
              }), "child")

            def receive: Receive = {
              case "child" => sender() ! child
            }
          }))

          try {
            probe.send(parent, "child")
            val child = probe.expectMsgType[ActorRef]
            probe.send(child, "grandchildren")
            val (g1, g2) = probe.expectMsgType[(ActorRef, ActorRef)]

            child ! "fail"
            assert(parentEnteredDecider.await(5, TimeUnit.SECONDS), "parent did not enter supervisor decider")

            EventFilter[IllegalStateException]("handleChildTerminated failed", occurrences = 1).intercept {
              system.stop(g1)
              assert(firstHookRan.await(5, TimeUnit.SECONDS), "first child termination hook did not run")
              // Stopping g2 runs on the same actor mailbox after g1's handleInvokeFailure has returned.
              system.stop(g2)
              assert(secondHookRan.await(5, TimeUnit.SECONDS), "second child termination hook did not run")
            }

            releaseDirective.countDown()
            probe.send(child, "ping")
            probe.expectMsg("pong")
            supervisionCalls.get() should ===(1)
          } finally {
            releaseDirective.countDown()
            system.stop(parent)
          }
        }
    }

    "suppress cascading handleChildTerminated failures while awaiting supervision after a failed restart replacement" in {
      val probe = TestProbe()
      val firstFailure = new IllegalStateException("initial failure before fatal replacement")
      val replacementFailure = new IllegalStateException("replacement constructor failure")
      val cascadingFailure = new IllegalStateException("cascading hook failure while fatally failed")
      val recoveryFailure = new IllegalStateException("failure after recovery")
      val observedFailures = new ConcurrentLinkedQueue[Throwable]()
      val incCounter = new AtomicInteger(0)
      val preRestartAfterRecovery = new AtomicInteger(0)
      val fatalEnteredDecider = new CountDownLatch(1)
      val releaseFatalDirective = new CountDownLatch(1)
      val firstHookRan = new CountDownLatch(1)
      val secondHookRan = new CountDownLatch(1)

      val parent = system.actorOf(Props(new Actor {
        override val supervisorStrategy = OneForOneStrategy(maxNrOfRetries = 3, loggingEnabled = false) {
          case e if e eq firstFailure =>
            observedFailures.add(e)
            SupervisorStrategy.Restart
          case e: PostRestartException if e.getCause eq replacementFailure =>
            observedFailures.add(e)
            fatalEnteredDecider.countDown()
            assert(releaseFatalDirective.await(5, TimeUnit.SECONDS), "timed out waiting to release fatal directive")
            SupervisorStrategy.Restart
          case e if e eq recoveryFailure =>
            observedFailures.add(e)
            SupervisorStrategy.Restart
          case other =>
            observedFailures.add(other)
            SupervisorStrategy.Stop
        }
        val child = context.actorOf(Props(new Actor {
            val gen = incCounter.incrementAndGet()
            if (gen == 2) throw replacementFailure

            override val supervisorStrategy = new OneForOneStrategy(loggingEnabled = false)(
              SupervisorStrategy.defaultDecider) {
              override def handleChildTerminated(
                  ctx: ActorContext,
                  terminated: ActorRef,
                  children: Iterable[ActorRef]): Unit =
                if (terminated.path.name == "g1") {
                  firstHookRan.countDown()
                  throw cascadingFailure
                } else if (terminated.path.name == "g2") {
                  secondHookRan.countDown()
                }
            }

            override def preRestart(reason: Throwable, message: Option[Any]): Unit = {
              if (reason eq recoveryFailure) preRestartAfterRecovery.incrementAndGet()
              // Preserve surviving children across restart so they can terminate while fatally failed.
            }

            def receive: Receive = {
              case "spawn" =>
                val g1 = context.actorOf(Props.empty, "g1")
                val g2 = context.actorOf(Props.empty, "g2")
                sender() ! ((g1, g2))
              case "fail"         => throw firstFailure
              case "failRecovery" => throw recoveryFailure
              case "ping"         => sender() ! gen
            }
          }), "child")

        def receive: Receive = {
          case "child" => sender() ! child
        }
      }))

      try {
        probe.send(parent, "child")
        val child = probe.expectMsgType[ActorRef]
        probe.send(child, "spawn")
        val (g1, g2) = probe.expectMsgType[(ActorRef, ActorRef)]

        child ! "fail"
        assert(fatalEnteredDecider.await(5, TimeUnit.SECONDS), "parent did not observe PostRestartException")

        EventFilter[IllegalStateException]("handleChildTerminated failed", occurrences = 1).intercept {
          system.stop(g1)
          assert(firstHookRan.await(5, TimeUnit.SECONDS), "first child termination hook did not run")
          system.stop(g2)
          assert(secondHookRan.await(5, TimeUnit.SECONDS), "second child termination hook did not run")
        }

        releaseFatalDirective.countDown()
        probe.send(child, "ping")
        probe.expectMsg(3)
        observedFailures.size() should ===(2)

        // Fatal marker was cleared upon recovery, so a subsequent Restart calls preRestart normally.
        child ! "failRecovery"
        probe.send(child, "ping")
        probe.expectMsg(4)
        preRestartAfterRecovery.get() should ===(1)
        observedFailures.size() should ===(3)
      } finally {
        releaseFatalDirective.countDown()
        system.stop(parent)
      }
    }

    "not propagate handleChildTerminated failures during shutdown after a failed restart replacement" in {
      val probe = TestProbe()
      val firstFailure = new IllegalStateException("initial failure before fatal stop")
      val replacementFailure = new IllegalStateException("replacement failure before stop")
      val shutdownBoom = new IllegalStateException("shutdown hook boom after fatal restart")
      val observedFailures = new ConcurrentLinkedQueue[Throwable]()
      val incCounter = new AtomicInteger(0)

      val grandparent = system.actorOf(Props(new Actor {
        override val supervisorStrategy = OneForOneStrategy(maxNrOfRetries = 1, loggingEnabled = false) {
          case e if e eq firstFailure =>
            observedFailures.add(e)
            SupervisorStrategy.Restart
          case e: PostRestartException if e.getCause eq replacementFailure =>
            observedFailures.add(e)
            SupervisorStrategy.Stop
          case other =>
            observedFailures.add(other)
            SupervisorStrategy.Escalate
        }
        val sibling = context.actorOf(Props(new Actor {
            def receive: Receive = {
              case "ping" => sender() ! "alive"
            }
          }), "sibling")
        val victim = context.actorOf(Props(new Actor {
            val gen = incCounter.incrementAndGet()
            if (gen == 2) throw replacementFailure

            override val supervisorStrategy = new OneForOneStrategy(loggingEnabled = false)(
              SupervisorStrategy.defaultDecider) {
              override def handleChildTerminated(
                  ctx: ActorContext,
                  terminated: ActorRef,
                  children: Iterable[ActorRef]): Unit =
                throw shutdownBoom
            }

            override def preRestart(reason: Throwable, message: Option[Any]): Unit = {
              // Keep grandchild alive across restart so terminate() must wait for it.
            }

            def receive: Receive = {
              case "spawn" => sender() ! context.actorOf(Props.empty, "grandchild")
              case "fail"  => throw firstFailure
            }
          }), "victim")

        def receive: Receive = {
          case "refs" => sender() ! ((victim, sibling))
          case "ping" => sender() ! "grandparent-alive"
        }
      }))

      try {
        probe.send(grandparent, "refs")
        val (victim, sibling) = probe.expectMsgType[(ActorRef, ActorRef)]
        probe.send(victim, "spawn")
        probe.expectMsgType[ActorRef]

        watch(victim)
        EventFilter[IllegalStateException]("handleChildTerminated failed", occurrences = 1).intercept {
          victim ! "fail"
          expectTerminated(victim)
        }

        probe.send(grandparent, "ping")
        probe.expectMsg("grandparent-alive")
        probe.send(sibling, "ping")
        probe.expectMsg("alive")
        observedFailures.size() should ===(2)
      } finally system.stop(grandparent)
    }

    "not prematurely recreate a failed-creation child on a parent Resume(null)" in {
      val probe = TestProbe()
      val parentFailure = new IllegalStateException("parent own failure")
      val initFailure = new IllegalStateException("child init failure")
      val childAttempts = new AtomicInteger(0)
      val childEnteredCtor = new CountDownLatch(1)
      val releaseChildCtor = new CountDownLatch(1)
      val gpEnteredDecider = new CountDownLatch(1)
      val releaseGpResume = new CountDownLatch(1)

      val grandparent = system.actorOf(Props(new Actor {
        override val supervisorStrategy = OneForOneStrategy(loggingEnabled = false) {
          case e if e eq parentFailure =>
            gpEnteredDecider.countDown()
            assert(releaseGpResume.await(5, TimeUnit.SECONDS), "timed out waiting to resume parent")
            SupervisorStrategy.Resume
          case _ => SupervisorStrategy.Stop
        }
        val parent = context.actorOf(Props(new Actor {
            override val supervisorStrategy = OneForOneStrategy(loggingEnabled = false)(
              SupervisorStrategy.defaultDecider)

            def receive: Receive = {
              case "spawn" =>
                val c = context.actorOf(Props(new Actor {
                    val attempt = childAttempts.incrementAndGet()
                    if (attempt == 1) {
                      childEnteredCtor.countDown()
                      assert(releaseChildCtor.await(5, TimeUnit.SECONDS), "timed out in child constructor")
                    }
                    throw initFailure

                    def receive: Receive = Actor.emptyBehavior
                  }), "failingChild")
                sender() ! c
              case "failParent" => throw parentFailure
              case "ping"       => sender() ! "parent-alive"
            }
          }), "parent")

        def receive: Receive = {
          case "parent" => sender() ! parent
        }
      }))

      try {
        probe.send(grandparent, "parent")
        val parent = probe.expectMsgType[ActorRef]
        probe.send(parent, "spawn")
        val child = probe.expectMsgType[ActorRef]
        assert(childEnteredCtor.await(5, TimeUnit.SECONDS), "child constructor did not start")

        parent ! "failParent"
        assert(gpEnteredDecider.await(5, TimeUnit.SECONDS), "grandparent did not enter decider")

        // Let the child fail initial creation while parent is suspended (parent stashes child's Failed).
        releaseChildCtor.countDown()
        awaitCond(child.asInstanceOf[LocalActorRef].underlying.mailbox.suspendCount == 2)

        watch(child)
        releaseGpResume.countDown()
        expectTerminated(child)

        probe.send(parent, "ping")
        probe.expectMsg("parent-alive")
        childAttempts.get() should ===(1)
      } finally {
        releaseChildCtor.countDown()
        releaseGpResume.countDown()
        system.stop(grandparent)
      }
    }

    "not allow an in-flight Resume during shutdown to re-enable handleChildTerminated failure propagation" in {
      val probe = TestProbe()
      val firstFailure = new IllegalStateException("failure before concurrent shutdown")
      val shutdownBoom = new IllegalStateException("shutdown hook boom after in-flight resume")
      val gpFailures = new AtomicInteger(0)
      val siblingRestarts = new AtomicInteger(0)
      val gpEnteredDecider = new CountDownLatch(1)
      val releaseGpResume = new CountDownLatch(1)
      val gcInPostStop = new CountDownLatch(1)
      val allowGcStop = new CountDownLatch(1)

      val grandparent = system.actorOf(Props(new Actor {
        override val supervisorStrategy = AllForOneStrategy(loggingEnabled = false) {
          case e if e eq firstFailure =>
            gpFailures.incrementAndGet()
            gpEnteredDecider.countDown()
            assert(releaseGpResume.await(5, TimeUnit.SECONDS), "timed out waiting to release resume")
            SupervisorStrategy.Resume
          case _ =>
            gpFailures.incrementAndGet()
            SupervisorStrategy.Restart
        }
        val sibling = context.actorOf(Props(new Actor {
            override def preRestart(reason: Throwable, message: Option[Any]): Unit = {
              siblingRestarts.incrementAndGet()
              super.preRestart(reason, message)
            }
            def receive: Receive = {
              case "ping" => sender() ! "alive"
            }
          }), "sibling")
        val victim = context.actorOf(Props(new Actor {
            override val supervisorStrategy = new OneForOneStrategy(loggingEnabled = false)(
              SupervisorStrategy.defaultDecider) {
              override def handleChildTerminated(
                  ctx: ActorContext,
                  terminated: ActorRef,
                  children: Iterable[ActorRef]): Unit =
                throw shutdownBoom
            }
            context.actorOf(Props(new Actor {
                override def postStop(): Unit = {
                  gcInPostStop.countDown()
                  assert(allowGcStop.await(5, TimeUnit.SECONDS), "timed out waiting to finish grandchild postStop")
                }
                def receive: Receive = Actor.emptyBehavior
              }), "grandchild")

            def receive: Receive = {
              case "fail"  => throw firstFailure
              case "ready" => sender() ! "ready"
            }
          }), "victim")

        def receive: Receive = {
          case "refs" => sender() ! ((victim, sibling))
          case "ping" => sender() ! "grandparent-alive"
        }
      }))

      try {
        probe.send(grandparent, "refs")
        val (victim, sibling) = probe.expectMsgType[(ActorRef, ActorRef)]
        probe.send(victim, "ready")
        probe.expectMsg("ready")
        probe.send(sibling, "ping")
        probe.expectMsg("alive")

        victim ! "fail"
        assert(gpEnteredDecider.await(5, TimeUnit.SECONDS), "grandparent did not enter decider")

        watch(victim)
        system.stop(victim)
        assert(gcInPostStop.await(5, TimeUnit.SECONDS), "grandchild did not enter postStop")
        val victimCell = victim.asInstanceOf[LocalActorRef].underlying
        awaitCond(victimCell.childrenRefs.isTerminating && victimCell.mailbox.suspendCount == 2)

        // Deliver the in-flight Resume(firstFailure) while victim is waiting on grandchild in Termination.
        releaseGpResume.countDown()
        awaitCond(victimCell.mailbox.suspendCount == 1)

        EventFilter[IllegalStateException]("handleChildTerminated failed", occurrences = 1).intercept {
          allowGcStop.countDown()
          expectTerminated(victim)
        }

        probe.send(grandparent, "ping")
        probe.expectMsg("grandparent-alive")
        probe.send(sibling, "ping")
        probe.expectMsg("alive")
        gpFailures.get() should ===(1)
        siblingRestarts.get() should ===(0)
      } finally {
        releaseGpResume.countDown()
        allowGcStop.countDown()
        system.stop(grandparent)
      }
    }

    "not resurrect a stopping failed-creation actor when an in-flight Recreate arrives" in {
      val probe = TestProbe()
      val initFailure = new IllegalStateException("preStart failure after creating child")
      val attempts = new AtomicInteger(0)
      val parentSawInitFailure = new CountDownLatch(1)
      val releaseParentRestart = new CountDownLatch(1)
      val gcInPostStop = new CountDownLatch(1)
      val allowGcStop = new CountDownLatch(1)

      val parent = system.actorOf(Props(new Actor {
        override val supervisorStrategy = OneForOneStrategy(maxNrOfRetries = 3, loggingEnabled = false) {
          case e: ActorInitializationException if e.getCause eq initFailure =>
            parentSawInitFailure.countDown()
            assert(releaseParentRestart.await(5, TimeUnit.SECONDS), "timed out waiting to release restart")
            SupervisorStrategy.Restart
          case _ => SupervisorStrategy.Stop
        }
        def receive: Receive = {
          case "spawn" =>
            val child = context.actorOf(Props(new Actor {
                override def preStart(): Unit = {
                  val n = attempts.incrementAndGet()
                  if (n == 1) {
                    context.actorOf(Props(new Actor {
                        override def postStop(): Unit = {
                          gcInPostStop.countDown()
                          assert(allowGcStop.await(5, TimeUnit.SECONDS), "timed out in grandchild postStop")
                        }
                        def receive: Receive = Actor.emptyBehavior
                      }), "grandchild")
                    throw initFailure
                  }
                }
                def receive: Receive = Actor.emptyBehavior
              }), "child")
            sender() ! child
        }
      }))

      try {
        probe.send(parent, "spawn")
        val child = probe.expectMsgType[ActorRef]
        assert(parentSawInitFailure.await(5, TimeUnit.SECONDS), "parent did not see initialization failure")

        watch(child)
        system.stop(child)
        assert(gcInPostStop.await(5, TimeUnit.SECONDS), "grandchild did not enter postStop")
        val cell = child.asInstanceOf[LocalActorRef].underlying
        awaitCond(cell.childrenRefs.isTerminating && cell.mailbox.suspendCount == 2)

        releaseParentRestart.countDown()
        awaitCond(!cell.childrenRefs.isTerminating || cell.mailbox.suspendCount == 1)

        allowGcStop.countDown()
        expectTerminated(child)
        attempts.get() should ===(1)
      } finally {
        releaseParentRestart.countDown()
        allowGcStop.countDown()
        system.stop(parent)
      }
    }

    "suppress handleChildTerminated failures during an AllForOneStrategy sibling restart" in {
      val probe = TestProbe()
      val failingSiblingBoom = new IllegalStateException("c1 failure")
      val siblingHookBoom = new IllegalStateException("c2 handleChildTerminated boom during restart")
      val parentFailures = new AtomicInteger(0)
      val throwOnFirstRestart = new AtomicBoolean(true)

      val parent = system.actorOf(Props(new Actor {
        // Only one restart is permitted; a leaked failure from c2's restart hook would stop all children.
        override val supervisorStrategy = AllForOneStrategy(maxNrOfRetries = 1, loggingEnabled = false) {
          case _ =>
            parentFailures.incrementAndGet()
            SupervisorStrategy.Restart
        }
        val c1 = context.actorOf(Props(new Actor {
            def receive: Receive = {
              case "fail" => throw failingSiblingBoom
              case "ping" => sender() ! "c1-alive"
            }
          }), "c1")
        val c2 = context.actorOf(Props(new Actor {
            override val supervisorStrategy = new OneForOneStrategy(loggingEnabled = false)(
              SupervisorStrategy.defaultDecider) {
              override def handleChildTerminated(
                  ctx: ActorContext,
                  terminated: ActorRef,
                  children: Iterable[ActorRef]): Unit =
                if (throwOnFirstRestart.compareAndSet(true, false))
                  throw siblingHookBoom
            }
            context.actorOf(Props.empty, "gc")

            def receive: Receive = {
              case "ping" => sender() ! "c2-alive"
            }
          }), "c2")

        def receive: Receive = {
          case "refs" => sender() ! ((c1, c2))
          case "ping" => sender() ! "parent-alive"
        }
      }))

      try {
        probe.send(parent, "refs")
        val (c1, c2) = probe.expectMsgType[(ActorRef, ActorRef)]
        probe.send(c1, "ping")
        probe.expectMsg("c1-alive")
        probe.send(c2, "ping")
        probe.expectMsg("c2-alive")

        EventFilter[IllegalStateException]("handleChildTerminated failed", occurrences = 1).intercept {
          c1 ! "fail"
        }

        probe.send(parent, "ping")
        probe.expectMsg("parent-alive")
        probe.send(c1, "ping")
        probe.expectMsg("c1-alive")
        probe.send(c2, "ping")
        probe.expectMsg("c2-alive")
        parentFailures.get() should ===(1)
      } finally system.stop(parent)
    }
  }

  private def withResumedParent(terminationFailure: Option[Exception] = None)(
      check: (TestProbe, ActorRef, ActorRef) => Unit): Unit = {
    val probe = TestProbe()
    val grandparent = system.actorOf(Props(new Supervisor(OneForOneStrategy(loggingEnabled = false) {
      case _: ActorKilledException             => SupervisorStrategy.Resume
      case e if terminationFailure.contains(e) => SupervisorStrategy.Restart
    })))
    try {
      val escalate: SupervisorStrategy.Decider = { case _: ActorKilledException => SupervisorStrategy.Escalate }
      val parentProps = Props(new Actor {
        override val supervisorStrategy = new OneForOneStrategy(loggingEnabled = false)(escalate) {
          override def handleChildTerminated(ctx: ActorContext, child: ActorRef, children: Iterable[ActorRef]): Unit =
            terminationFailure.foreach(e => throw e)
        }
        override def postStop(): Unit = probe.ref ! sender()
        override def preRestart(reason: Throwable, message: Option[Any]): Unit = {
          probe.ref ! ((reason, message, sender()))
          super.preRestart(reason, message)
        }
        def receive: Receive = { case "child" => sender() ! context.actorOf(Props.empty) }
      })
      probe.send(grandparent, parentProps)
      val parent = probe.expectMsgType[ActorRef]
      probe.send(parent, "child")
      val child = probe.expectMsgType[ActorRef]

      // Same sender and recipient: Identify can only run after the parent has resumed its failed child.
      probe.send(child, Kill)
      probe.send(child, Identify("resumed"))
      probe.expectMsg(ActorIdentity("resumed", Some(child)))
      check(probe, parent, child)
    } finally system.stop(grandparent)
  }
}
