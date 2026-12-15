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

import java.util.concurrent.{ CountDownLatch, TimeUnit }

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
