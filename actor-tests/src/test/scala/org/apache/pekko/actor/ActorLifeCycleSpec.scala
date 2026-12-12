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

import java.util.UUID.{ randomUUID => newUuid }
import java.util.concurrent.{ ConcurrentLinkedQueue, CountDownLatch }
import java.util.concurrent.atomic._

import scala.concurrent.{ Await, Future, Promise }

import org.apache.pekko
import pekko.actor.Actor._
import pekko.pattern.ask
import pekko.testkit._

import org.scalatest.BeforeAndAfterEach

object ActorLifeCycleSpec {

  class LifeCycleTestActor(testActor: ActorRef, id: String, generationProvider: AtomicInteger) extends Actor {
    def report(msg: Any) = testActor ! message(msg)
    def message(msg: Any): (Any, String, Int) = (msg, id, currentGen)
    val currentGen = generationProvider.getAndIncrement()
    override def preStart(): Unit = { report("preStart") }
    override def postStop(): Unit = { report("postStop") }
    def receive = { case "status" => sender() ! message("OK") }
  }

  private class CreationTestActor(
      attempts: AtomicInteger,
      interruptions: Vector[InterruptedException],
      interruptInConstructor: Boolean,
      messageFailure: Option[Throwable] = None)
      extends Actor {
    private val generation = attempts.getAndIncrement()
    private var started = false

    private def interruptIfRequested(): Unit =
      interruptions.lift(generation).foreach { throw _ }

    if (interruptInConstructor) interruptIfRequested()

    override def preStart(): Unit = {
      if (!interruptInConstructor) interruptIfRequested()
      started = true
    }

    override def receive: Receive = {
      case "creation-state" => sender() ! ((generation, started))
      case "fail"           => messageFailure.foreach { throw _ }
    }
  }

  final case class Become(recv: ActorContext => Receive)

}

class ActorLifeCycleSpec extends PekkoSpec with BeforeAndAfterEach with ImplicitSender with DefaultTimeout {
  import ActorLifeCycleSpec._

  "An Actor" must {

    "invoke preRestart, preStart, postRestart when using OneForOneStrategy" in {
      filterException[ActorKilledException] {
        val id = newUuid.toString
        val supervisor =
          system.actorOf(Props(classOf[Supervisor], OneForOneStrategy(maxNrOfRetries = 3)(List(classOf[Exception]))))
        val gen = new AtomicInteger(0)
        val restarterProps = Props(new LifeCycleTestActor(testActor, id, gen) {
          override def preRestart(reason: Throwable, message: Option[Any]): Unit = { report("preRestart") }
          override def postRestart(reason: Throwable): Unit = { report("postRestart") }
        }).withDeploy(Deploy.local)
        val restarter = Await.result((supervisor ? restarterProps).mapTo[ActorRef], timeout.duration)

        expectMsg(("preStart", id, 0))
        restarter ! Kill
        expectMsg(("preRestart", id, 0))
        expectMsg(("postRestart", id, 1))
        restarter ! "status"
        expectMsg(("OK", id, 1))
        restarter ! Kill
        expectMsg(("preRestart", id, 1))
        expectMsg(("postRestart", id, 2))
        restarter ! "status"
        expectMsg(("OK", id, 2))
        restarter ! Kill
        expectMsg(("preRestart", id, 2))
        expectMsg(("postRestart", id, 3))
        restarter ! "status"
        expectMsg(("OK", id, 3))
        restarter ! Kill
        expectMsg(("postStop", id, 3))
        expectNoMessage()
        system.stop(supervisor)
      }
    }

    "default for preRestart and postRestart is to call postStop and preStart respectively" in {
      filterException[ActorKilledException] {
        val id = newUuid().toString
        val supervisor =
          system.actorOf(Props(classOf[Supervisor], OneForOneStrategy(maxNrOfRetries = 3)(List(classOf[Exception]))))
        val gen = new AtomicInteger(0)
        val restarterProps = Props(classOf[LifeCycleTestActor], testActor, id, gen)
        val restarter = Await.result((supervisor ? restarterProps).mapTo[ActorRef], timeout.duration)

        expectMsg(("preStart", id, 0))
        restarter ! Kill
        expectMsg(("postStop", id, 0))
        expectMsg(("preStart", id, 1))
        restarter ! "status"
        expectMsg(("OK", id, 1))
        restarter ! Kill
        expectMsg(("postStop", id, 1))
        expectMsg(("preStart", id, 2))
        restarter ! "status"
        expectMsg(("OK", id, 2))
        restarter ! Kill
        expectMsg(("postStop", id, 2))
        expectMsg(("preStart", id, 3))
        restarter ! "status"
        expectMsg(("OK", id, 3))
        restarter ! Kill
        expectMsg(("postStop", id, 3))
        expectNoMessage()
        system.stop(supervisor)
      }
    }

    "not invoke preRestart and postRestart when never restarted using OneForOneStrategy" in {
      val id = newUuid().toString
      val supervisor =
        system.actorOf(Props(classOf[Supervisor], OneForOneStrategy(maxNrOfRetries = 3)(List(classOf[Exception]))))
      val gen = new AtomicInteger(0)
      val props = Props(classOf[LifeCycleTestActor], testActor, id, gen)
      val a = Await.result((supervisor ? props).mapTo[ActorRef], timeout.duration)
      expectMsg(("preStart", id, 0))
      a ! "status"
      expectMsg(("OK", id, 0))
      system.stop(a)
      expectMsg(("postStop", id, 0))
      expectNoMessage()
      system.stop(supervisor)
    }

    "log failures in postStop" in {
      val a = system.actorOf(Props(new Actor {
        def receive = Actor.emptyBehavior
        override def postStop(): Unit = { throw new Exception("hurrah") }
      }))
      EventFilter[Exception]("hurrah", occurrences = 1).intercept {
        a ! PoisonPill
      }
    }

    "clear the behavior stack upon restart" in {
      val a = system.actorOf(Props(new Actor {
        def receive: Receive = {
          case Become(beh) => { context.become(beh(context), discardOld = false); sender() ! "ok" }
          case _           => sender() ! 42
        }
      }))
      a ! "hello"
      expectMsg(42)
      a ! Become(ctx => {
        case "fail" => throw new RuntimeException("buh")
        case _      => ctx.sender() ! 43
      })
      expectMsg("ok")
      a ! "hello"
      expectMsg(43)
      EventFilter[RuntimeException]("buh", occurrences = 1).intercept {
        a ! "fail"
      }
      a ! "hello"
      expectMsg(42)
    }

    "retry interrupted preStart and later resume the recovered instance" in {
      val attempts = new AtomicInteger(0)
      val interruption = new InterruptedException("interrupted preStart")
      val laterFailure = new IllegalStateException("receive failure after interrupted preStart")
      val observedInitializationFailure = Promise[ActorInitializationException]()
      val observedLaterFailure = Promise[Throwable]()
      val childProps = Props(
        new CreationTestActor(
          attempts,
          Vector(interruption),
          interruptInConstructor = false,
          messageFailure = Some(laterFailure))).withDeploy(Deploy.local)
      val strategy = OneForOneStrategy(maxNrOfRetries = 1) {
        case failure: ActorInitializationException =>
          observedInitializationFailure.trySuccess(failure)
          SupervisorStrategy.Restart
        case failure if failure eq laterFailure =>
          observedLaterFailure.trySuccess(failure)
          SupervisorStrategy.Resume
        case _ => SupervisorStrategy.Escalate
      }
      val supervisor = system.actorOf(Props(classOf[Supervisor], strategy))

      try {
        filterEvents(
          EventFilter[ActorInitializationException](occurrences = 1),
          EventFilter.error(start = "changing Recreate into Create after", occurrences = 1),
          EventFilter.warning(message = laterFailure.getMessage, occurrences = 1)) {
          val child = Await.result((supervisor ? childProps).mapTo[ActorRef], timeout.duration)
          val failure = Await.result(observedInitializationFailure.future, timeout.duration)
          failure.getActor shouldBe child
          assert(failure.getCause eq interruption)
          failure.getMessage should include("interruption during creation")
          Await.result((child ? "creation-state").mapTo[(Int, Boolean)], timeout.duration) shouldBe ((1, true))

          child ! "fail"
          assert(Await.result(observedLaterFailure.future, timeout.duration) eq laterFailure)
          Await.result((child ? "creation-state").mapTo[(Int, Boolean)], timeout.duration) shouldBe ((1, true))
          attempts.get() shouldBe 2
        }
      } finally system.stop(supervisor)
    }

    // The fourth combination (preStart / Restart) also verifies a later ordinary Resume above.
    // These are observable controls for the fresh-creation properties in FaultHandling.lean.
    for ((phase, inConstructor, decision, directive, conversion) <- List(
        ("constructor", true, "Resume", SupervisorStrategy.Resume, "Resume"),
        ("constructor", true, "Restart", SupervisorStrategy.Restart, "Recreate"),
        ("preStart", false, "Resume", SupervisorStrategy.Resume, "Resume"))) {
      s"try fresh creation when $phase is interrupted and the supervisor chooses $decision" in {
        val attempts = new AtomicInteger(0)
        val interruption = new InterruptedException(s"interrupted $phase before $decision")
        val failures = new ConcurrentLinkedQueue[ActorInitializationException]()
        val childProps =
          Props(new CreationTestActor(attempts, Vector(interruption), interruptInConstructor = inConstructor))
            .withDeploy(Deploy.local)
        // Only Restart spends this allowance, even if Resume requests a fresh creation.
        val maxNrOfRetries = if (directive == SupervisorStrategy.Resume) 0 else 1
        val strategy = OneForOneStrategy(maxNrOfRetries = maxNrOfRetries) {
          case failure: ActorInitializationException =>
            failures.add(failure)
            directive
          case _ => SupervisorStrategy.Escalate
        }
        val supervisor = system.actorOf(Props(classOf[Supervisor], strategy))

        val failureLog = directive match {
          case SupervisorStrategy.Restart => EventFilter[ActorInitializationException](occurrences = 1)
          case _                          => EventFilter.warning(message = interruption.getMessage, occurrences = 1)
        }
        try {
          filterEvents(
            failureLog,
            EventFilter.error(start = s"changing $conversion into Create after", occurrences = 1)) {
            val child = Await.result((supervisor ? childProps).mapTo[ActorRef], timeout.duration)
            Await.result((child ? "creation-state").mapTo[(Int, Boolean)], timeout.duration) shouldBe ((1, true))
            attempts.get() shouldBe 2

            failures.size() shouldBe 1
            val failure = failures.remove()
            failure.getActor shouldBe child
            assert(failure.getCause eq interruption)
            failure.getMessage should include("interruption during creation")
          }
        } finally system.stop(supervisor)
      }
    }

    "replace a child created by an interrupted preStart before reusing its name" in {
      val firstWorker = Promise[ActorRef]()
      val props = Props(new Actor {
        override def preStart(): Unit = {
          val worker = context.actorOf(TestActors.echoActorProps, "worker")
          if (firstWorker.trySuccess(worker)) throw new InterruptedException("first preStart")
        }

        override def receive: Receive = { case "worker" => sender() ! context.child("worker").get }
      }).withDeploy(Deploy.local)
      val strategy = OneForOneStrategy(maxNrOfRetries = 1) {
        case _: ActorInitializationException => SupervisorStrategy.Restart
      }
      val supervisor = system.actorOf(Props(classOf[Supervisor], strategy))

      try {
        filterEvents(
          EventFilter[ActorInitializationException](occurrences = 1),
          EventFilter.error(start = "changing Recreate into Create after", occurrences = 1)) {
          val supervised = Await.result((supervisor ? props).mapTo[ActorRef], timeout.duration)
          val oldWorker = Await.result(firstWorker.future, timeout.duration)
          watch(oldWorker)
          val newWorker = Await.result((supervised ? "worker").mapTo[ActorRef], timeout.duration)
          // Reusing the path must not keep the previous worker incarnation alive.
          newWorker.path shouldBe oldWorker.path
          assert(newWorker != oldWorker)
          expectTerminated(oldWorker)
          newWorker ! "ping"
          expectMsg("ping")
          lastSender shouldBe newWorker
        }
      } finally system.stop(supervisor)
    }

    "terminate the child when the retry allowance is exhausted after interrupted creation" in {
      val attempts = new AtomicInteger(0)
      val interruptions = Vector(new InterruptedException("interrupted first preStart"),
        new InterruptedException("interrupted second preStart"))
      val failures = new ConcurrentLinkedQueue[ActorInitializationException]()
      val childProps =
        Props(new CreationTestActor(attempts, interruptions, interruptInConstructor = false)).withDeploy(Deploy.local)
      val strategy = OneForOneStrategy(maxNrOfRetries = 1) {
        case failure: ActorInitializationException =>
          failures.add(failure)
          SupervisorStrategy.Restart
        case _ => SupervisorStrategy.Escalate
      }
      val supervisor = system.actorOf(Props(classOf[Supervisor], strategy))

      try {
        filterEvents(
          EventFilter[ActorInitializationException](occurrences = 2),
          EventFilter.error(start = "changing Recreate into Create after", occurrences = 1)) {
          val child = Await.result((supervisor ? childProps).mapTo[ActorRef], timeout.duration)
          watch(child)
          expectTerminated(child)
          attempts.get() shouldBe 2
          failures.size() shouldBe 2
          interruptions.foreach { cause =>
            assert(failures.remove().getCause eq cause)
          }
        }
      } finally system.stop(supervisor)
    }

    "not break supervisor strategy due to unhandled exception in preStart" in {
      val id = newUuid.toString
      val gen = new AtomicInteger(0)
      val maxRetryNum = 3

      val childProps = Props(new LifeCycleTestActor(testActor, id, gen) {
        override def preStart(): Unit = {
          report("preStart")
          throw new Exception("test exception")
        }
      }).withDeploy(Deploy.local)

      val supervisorStrategy: SupervisorStrategy =
        OneForOneStrategy(maxNrOfRetries = maxRetryNum, timeout.duration) {
          case _: ActorInitializationException => SupervisorStrategy.Restart
          case _                               => SupervisorStrategy.Escalate
        }
      val supervisor = system.actorOf(Props(classOf[Supervisor], supervisorStrategy))
      Await.result((supervisor ? childProps).mapTo[ActorRef], timeout.duration)

      (0 to maxRetryNum).foreach(i => {
        expectMsg(("preStart", id, i))
      })
      expectNoMessage()
      system.stop(supervisor)
    }
  }

  "have a non null context after termination" in {
    class StopBeforeFutureFinishes(val latch: CountDownLatch) extends Actor {
      import context.dispatcher

      import pekko.pattern._

      override def receive: Receive = {
        case "ping" =>
          val replyTo = sender()

          context.stop(self)

          Future {
            latch.await()
            Thread.sleep(50)
            "po"
          }
            // Here, we implicitly close over the actor instance and access the context
            // when the flatMap thunk is run. Previously, the context was nulled when the actor
            // was terminated. This isn't done any more. Still, the pattern of `import context.dispatcher`
            // is discouraged as closing over `context` is unsafe in general.
            .flatMap(x => Future { x + "ng" } /* implicitly: (this.context.dispatcher) */ )
            .recover { case _: NullPointerException => "npe" }
            .pipeTo(replyTo)
      }
    }

    val latch = new CountDownLatch(1)
    val actor = system.actorOf(Props(new StopBeforeFutureFinishes(latch)))
    watch(actor)

    actor ! "ping"

    expectTerminated(actor)
    latch.countDown()

    expectMsg("pong")
  }
}
