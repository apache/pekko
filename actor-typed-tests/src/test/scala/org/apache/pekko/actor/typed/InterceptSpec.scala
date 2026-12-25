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

package org.apache.pekko.actor.typed

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.ActorInitializationException
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.LoggingTestKit
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.testkit.typed.scaladsl.TestProbe
import pekko.actor.typed.internal.PoisonPill
import pekko.actor.typed.internal.PoisonPillInterceptor
import pekko.actor.typed.internal.Supervisor
import pekko.actor.typed.scaladsl.Behaviors

import org.scalatest.wordspec.AnyWordSpecLike

object InterceptSpec {
  final case class Msg(hello: String, replyTo: ActorRef[String])
  case object MyPoisonPill

  class SameTypeInterceptor extends BehaviorInterceptor[String, String] {
    import BehaviorInterceptor._
    override def aroundReceive(
        context: TypedActorContext[String],
        message: String,
        target: ReceiveTarget[String]): Behavior[String] = {
      target(context, message)
    }

    override def isSame(other: BehaviorInterceptor[Any, Any]): Boolean =
      other.isInstanceOf[SameTypeInterceptor]
  }

  // This is similar to how EventSourcedBehavior is implemented
  object MultiProtocol {
    final case class ExternalResponse(s: String)
    final case class Command(s: String)

    sealed trait InternalProtocol
    object InternalProtocol {
      final case class WrappedCommand(c: Command) extends InternalProtocol
      final case class WrappedExternalResponse(r: ExternalResponse) extends InternalProtocol
    }

    private class ProtocolTransformer extends BehaviorInterceptor[Any, InternalProtocol] {
      override def aroundReceive(
          ctx: TypedActorContext[Any],
          msg: Any,
          target: BehaviorInterceptor.ReceiveTarget[InternalProtocol]): Behavior[InternalProtocol] = {
        val wrapped = msg match {
          case c: Command          => InternalProtocol.WrappedCommand(c)
          case r: ExternalResponse => InternalProtocol.WrappedExternalResponse(r)
          case unexpected          => throw new RuntimeException(s"Unexpected: $unexpected")
        }
        target(ctx, wrapped)
      }

    }

    def apply(probe: ActorRef[String]): Behavior[Command] = {
      Behaviors
        .intercept(() => new ProtocolTransformer)(Behaviors.receiveMessagePartial[InternalProtocol] {
          case InternalProtocol.WrappedCommand(cmd) =>
            probe ! cmd.s
            Behaviors.same
          case InternalProtocol.WrappedExternalResponse(rsp) =>
            probe ! rsp.s
            Behaviors.same
        })
        .narrow
    }
  }
}

class InterceptSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with LogCapturing {
  import BehaviorInterceptor._
  import InterceptSpec._

  private def snitchingInterceptor(probe: ActorRef[String]) = new BehaviorInterceptor[String, String] {
    override def aroundReceive(
        context: TypedActorContext[String],
        message: String,
        target: ReceiveTarget[String]): Behavior[String] = {
      probe ! ("before " + message)
      val b = target(context, message)
      probe ! ("after " + message)
      b
    }
    // keeping the instance equality as "isSame" for these
  }

  "Intercept" must {

    "intercept messages" in {
      val probe = TestProbe[String]()
      val interceptor = snitchingInterceptor(probe.ref)

      val ref: ActorRef[String] = spawn(Behaviors.intercept(() => interceptor)(Behaviors.receiveMessage[String] { m =>
        probe.ref ! s"actual behavior $m"
        Behaviors.same
      }))

      ref ! "message"

      probe.expectMessage("before message")
      probe.expectMessage("actual behavior message")
      probe.expectMessage("after message")

    }

    "intercept messages only using the outermost of the same interceptor (initially)" in {
      val probe = TestProbe[String]()

      val interceptor = snitchingInterceptor(probe.ref)
      def intercept(beh: Behavior[String]): Behavior[String] =
        Behaviors.intercept(() => interceptor)(beh)

      val beh: Behavior[String] =
        intercept(intercept(Behaviors.receiveMessage(_ => Behaviors.same)))

      val ref = spawn(beh)

      ref ! "message 1"
      // here'd we get duplicates if both intercepts stayed in effect
      probe.expectMessage("before message 1")
      probe.expectMessage("after message 1")
    }

    "intercept messages only using the latest of the same interceptor (recursively)" in {
      val probe = TestProbe[String]()

      val interceptor = snitchingInterceptor(probe.ref)
      def next(count: Int): Behavior[String] =
        Behaviors.intercept(() => interceptor)(Behaviors.receiveMessage(_ => next(count + 1)))

      val ref = spawn(next(1))

      ref ! "message 1"
      probe.expectMessage("before message 1")
      probe.expectMessage("after message 1")

      // here we'd get duplicates if it wasn't deduplicated
      // but instead of waiting for no-message we can confirm no duplicates by sending next
      ref ! "message 2"
      probe.expectMessage("before message 2")
      probe.expectMessage("after message 2")

      ref ! "message 3"
      probe.expectMessage("before message 3")
      probe.expectMessage("after message 3")
    }

    "intercept messages keeping all different interceptors (initially)" in {
      val probe = TestProbe[String]()

      def intercept(beh: Behavior[String]): Behavior[String] =
        // a new interceptor instance every call
        Behaviors.intercept(() => snitchingInterceptor(probe.ref))(beh)

      val beh: Behavior[String] =
        intercept(intercept(Behaviors.receiveMessage(_ => Behaviors.same)))

      val ref = spawn(beh)

      ref ! "message 1"
      probe.expectMessage("before message 1")
      probe.expectMessage("before message 1")
      probe.expectMessage("after message 1")
      probe.expectMessage("after message 1")

    }

    "intercept messages keeping all different interceptors (recursively)" in {
      val probe = TestProbe[String]()

      def next(count: Int): Behavior[String] =
        Behaviors.intercept(
          // a new instance every "recursion"
          () => snitchingInterceptor(probe.ref))(Behaviors.receiveMessage(_ => next(count + 1)))

      val ref = spawn(next(1))

      ref ! "message 1"
      probe.expectMessage("before message 1")
      probe.expectMessage("after message 1")

      ref ! "message 2"
      probe.expectMessage("before message 2")
      probe.expectMessage("before message 2")
      probe.expectMessage("after message 2")
      probe.expectMessage("after message 2")
    }

    "allow an interceptor to replace started behavior" in {
      val interceptor = new BehaviorInterceptor[String, String] {

        override def aroundStart(
            context: TypedActorContext[String],
            target: PreStartTarget[String]): Behavior[String] = {
          Behaviors.stopped
        }

        def aroundReceive(
            context: TypedActorContext[String],
            message: String,
            target: ReceiveTarget[String]): Behavior[String] =
          target(context, message)
      }

      val innerBehaviorStarted = new AtomicBoolean(false)
      val ref = spawn(Behaviors.intercept(() => interceptor)(Behaviors.setup { _ =>
        innerBehaviorStarted.set(true)
        Behaviors.unhandled[String]
      }))

      val probe = TestProbe()
      probe.expectTerminated(ref, 3.seconds)
      innerBehaviorStarted.get should ===(false)
    }

    "intercept with nested setup" in {
      val probe = TestProbe[String]()
      val interceptor = snitchingInterceptor(probe.ref)

      val ref: ActorRef[String] = spawn(Behaviors.intercept(() => interceptor)(Behaviors.setup { _ =>
        var count = 0
        Behaviors.receiveMessage[String] { m =>
          count += 1
          probe.ref ! s"actual behavior $m-$count"
          Behaviors.same
        }
      }))

      ref ! "a"
      probe.expectMessage("before a")
      probe.expectMessage("actual behavior a-1")
      probe.expectMessage("after a")

      ref ! "b"
      probe.expectMessage("before b")
      probe.expectMessage("actual behavior b-2")
      probe.expectMessage("after b")
    }

    "intercept with recursively setup" in {
      val probe = TestProbe[String]()
      val interceptor = snitchingInterceptor(probe.ref)

      def next(count1: Int): Behavior[String] = {
        Behaviors.intercept(() => interceptor)(Behaviors.setup { _ =>
          var count2 = 0
          Behaviors.receiveMessage[String] { m =>
            count2 += 1
            probe.ref ! s"actual behavior $m-$count1-$count2"
            next(count1 + 1)
          }
        })
      }

      val ref: ActorRef[String] = spawn(next(1))

      ref ! "a"
      probe.expectMessage("before a")
      probe.expectMessage("actual behavior a-1-1")
      probe.expectMessage("after a")

      ref ! "b"
      probe.expectMessage("before b")
      probe.expectMessage("actual behavior b-2-1")
      probe.expectMessage("after b")

      ref ! "c"
      probe.expectMessage("before c")
      probe.expectMessage("actual behavior c-3-1")
      probe.expectMessage("after c")
    }

    "not allow intercept setup(same)" in {
      val probe = TestProbe[String]()
      val interceptor = snitchingInterceptor(probe.ref)

      LoggingTestKit.error[ActorInitializationException].expect {
        val ref = spawn(Behaviors.intercept(() => interceptor)(Behaviors.setup[String] { _ =>
          Behaviors.same[String]
        }))
        probe.expectTerminated(ref, probe.remainingOrDefault)
      }

    }

    "be useful for implementing signal based PoisonPill" in {

      def inner(count: Int): Behavior[Msg] = Behaviors.receiveMessage {
        case Msg(hello, replyTo) =>
          replyTo ! s"$hello-$count"
          inner(count + 1)
      }

      val decorated: Behavior[Msg] =
        Behaviors.intercept(() => new PoisonPillInterceptor[Msg])(inner(0))

      val ref = spawn(decorated)
      val probe = TestProbe[String]()
      ref ! Msg("hello", probe.ref)
      probe.expectMessage("hello-0")
      ref ! Msg("hello", probe.ref)
      probe.expectMessage("hello-1")

      ref.unsafeUpcast[Any] ! PoisonPill

      probe.expectTerminated(ref, probe.remainingOrDefault)
    }

    "be useful for implementing custom message based PoisonPill" in {

      def inner(count: Int): Behavior[Msg] = Behaviors.receiveMessage {
        case Msg(hello, replyTo) =>
          replyTo ! s"$hello-$count"
          inner(count + 1)
      }

      val poisonInterceptor = new BehaviorInterceptor[Any, Msg] {
        override def aroundReceive(
            context: TypedActorContext[Any],
            message: Any,
            target: ReceiveTarget[Msg]): Behavior[Msg] =
          message match {
            case MyPoisonPill => Behaviors.stopped
            case m: Msg       => target(context, m)
            case _            => Behaviors.unhandled
          }

      }

      val decorated: Behavior[Msg] =
        Behaviors.intercept(() => poisonInterceptor)(inner(0)).narrow

      val ref = spawn(decorated)
      val probe = TestProbe[String]()
      ref ! Msg("hello", probe.ref)
      probe.expectMessage("hello-0")
      ref ! Msg("hello", probe.ref)
      probe.expectMessage("hello-1")

      ref.unsafeUpcast[Any] ! MyPoisonPill

      probe.expectTerminated(ref, probe.remainingOrDefault)
    }

    "be able to intercept message subclasses" in {
      trait Message
      class A extends Message
      class B extends Message

      val interceptProbe = TestProbe[Message]()

      val interceptor: BehaviorInterceptor[Message, Message] =
        new BehaviorInterceptor[Message, Message] {

          override def aroundReceive(
              ctx: TypedActorContext[Message],
              msg: Message,
              target: ReceiveTarget[Message]): Behavior[Message] = {
            interceptProbe.ref ! msg
            target(ctx, msg)
          }

        }

      val probe = TestProbe[Message]()
      val ref = spawn(Behaviors.intercept(() => interceptor)(Behaviors.receiveMessage { msg =>
        probe.ref ! msg
        Behaviors.same
      }))

      ref ! new A
      ref ! new B

      interceptProbe.expectMessageType[A]
      probe.expectMessageType[A]
      interceptProbe.expectMessageType[B]
      probe.expectMessageType[B]
    }

    "intercept PostStop" in {
      val probe = TestProbe[String]()
      val postStopInterceptor = new BehaviorSignalInterceptor[String] {
        override def aroundSignal(
            ctx: TypedActorContext[String],
            signal: Signal,
            target: SignalTarget[String]): Behavior[String] = {
          signal match {
            case PostStop =>
              probe.ref ! "interceptor-post-stop"
            case _ =>
          }
          target(ctx, signal)
        }
      }

      val ref = spawn(Behaviors.intercept(() => postStopInterceptor)(Behaviors.receiveMessage[String] { _ =>
        Behaviors.stopped { () =>
          probe.ref ! "callback-post-stop"
        }
      }))

      ref ! "stop"
      probe.awaitAssert {
        probe.expectMessage("interceptor-post-stop") // previous behavior when stopping get the signal
        probe.expectMessage("callback-post-stop")
      }
    }

    "not grow stack when nesting same interceptor" in {
      def next(n: Int, p: ActorRef[Array[StackTraceElement]]): Behavior[String] = {
        Behaviors.intercept(() => new SameTypeInterceptor) {

          Behaviors.receiveMessage { _ =>
            if (n == 20) {
              val e = new RuntimeException().fillInStackTrace()
              val trace = e.getStackTrace
              p ! trace
              Behaviors.stopped
            } else {
              next(n + 1, p)
            }
          }
        }
      }

      val probe = TestProbe[Array[StackTraceElement]]()
      val ref = spawn(next(0, probe.ref))
      (1 to 21).foreach { n =>
        ref ! n.toString
      }
      val elements = probe.receiveMessage()
      if (elements.count(_.getClassName == "SameTypeInterceptor") > 1)
        fail(s"Stack contains SameTypeInterceptor more than once: \n${elements.mkString("\n\t")}")
    }
  }

  "Protocol transformer interceptor" must {
    import MultiProtocol._

    "be possible to combine with another interceptor" in {
      val probe = createTestProbe[String]()

      val toUpper = new BehaviorInterceptor[Command, Command] {
        override def aroundReceive(
            ctx: TypedActorContext[Command],
            msg: Command,
            target: BehaviorInterceptor.ReceiveTarget[Command]): Behavior[Command] = {
          target(ctx, Command(msg.s.toUpperCase()))
        }

      }

      val ref = spawn(Behaviors.intercept(() => toUpper)(MultiProtocol(probe.ref)))

      ref ! Command("a")
      probe.expectMessage("A")
      ref.unsafeUpcast ! ExternalResponse("b")
      probe.expectMessage("b") // bypass toUpper interceptor
    }

    "be possible to combine with transformMessages" in {
      val probe = createTestProbe[String]()
      val ref = spawn(MultiProtocol(probe.ref).transformMessages[String] {
        case s => Command(s.toUpperCase())
      })

      ref ! "a"
      probe.expectMessage("A")
      ref.unsafeUpcast ! ExternalResponse("b")
      probe.expectMessage("b") // bypass transformMessages interceptor
    }

    "be possible to combine with MDC" in {
      val probe = createTestProbe[String]()
      val ref = spawn(Behaviors.setup[Command] { _ =>
        Behaviors.withMdc(staticMdc = Map("x" -> "y"),
          mdcForMessage = (msg: Command) => {
            probe.ref ! s"mdc:${msg.s.toUpperCase()}"
            Map("msg" -> msg.s.toUpperCase())
          }) {
          MultiProtocol(probe.ref)
        }
      })

      ref ! Command("a")
      probe.expectMessage("mdc:A")
      probe.expectMessage("a")
      ref.unsafeUpcast ! ExternalResponse("b")
      probe.expectMessage("b") // bypass mdc interceptor

    }

    "be possible to combine with PoisonPillInterceptor" in {
      val probe = createTestProbe[String]()
      val ref =
        spawn(Behaviors.intercept(() => new PoisonPillInterceptor[MultiProtocol.Command])(MultiProtocol(probe.ref)))

      ref ! Command("a")
      probe.expectMessage("a")
      ref.unsafeUpcast ! PoisonPill
      probe.expectTerminated(ref, probe.remainingOrDefault)
    }

    "stop immediately on PoisonPill received during restartWithBackoff when stash is empty" in {
      val probe = createTestProbe[String]()
      val behavior: Behavior[String] = Behaviors.intercept(() => new PoisonPillInterceptor[String])(
        Behaviors
          .supervise[String](Behaviors.setup { _ =>
            probe.ref ! "started"
            Behaviors
              .receiveMessage[String] {
                case "fail" => throw new RuntimeException("boom")
                case msg    =>
                  probe.ref ! msg
                  Behaviors.same
              }
              .receiveSignal {
                case (_, PreRestart) =>
                  probe.ref ! "preRestart"
                  Behaviors.same
                case (_, PostStop) =>
                  probe.ref ! "postStop"
                  Behaviors.same
              }
          })
          .onFailure[RuntimeException](
            SupervisorStrategy.restartWithBackoff(10.seconds, 10.seconds, 0.0).withLoggingEnabled(false)))

      val ref = spawn(behavior)
      probe.expectMessage("started")
      ref ! "fail"
      probe.expectMessage("preRestart")

      // Send PoisonPill during the 10s backoff window; it must stop immediately rather than waiting 10s or staying alive
      ref.unsafeUpcast[Any] ! PoisonPill
      probe.expectTerminated(ref, 3.seconds)
    }

    "stop immediately on PoisonPill received during restartWithBackoff with stashCapacity = 0" in {
      val probe = createTestProbe[String]()
      val behavior: Behavior[String] = Behaviors.intercept(() => new PoisonPillInterceptor[String])(
        Behaviors
          .supervise[String](Behaviors.setup { _ =>
            probe.ref ! "started"
            Behaviors
              .receiveMessage[String] {
                case "fail" => throw new RuntimeException("boom")
                case msg    =>
                  probe.ref ! msg
                  Behaviors.same
              }
              .receiveSignal {
                case (_, PreRestart) =>
                  probe.ref ! "preRestart"
                  Behaviors.same
              }
          })
          .onFailure[RuntimeException](
            SupervisorStrategy
              .restartWithBackoff(10.seconds, 10.seconds, 0.0)
              .withStashCapacity(0)
              .withLoggingEnabled(false)))

      val ref = spawn(behavior)
      probe.expectMessage("started")
      ref ! "fail"
      probe.expectMessage("preRestart")

      ref.unsafeUpcast[Any] ! PoisonPill
      probe.expectTerminated(ref, 3.seconds)
    }

    "process pre-PoisonPill stashed messages after restartWithBackoff, discard later ones, and stop even when stash is full" in {
      val probe = createTestProbe[String]()
      val behavior: Behavior[String] = Behaviors.intercept(() => new PoisonPillInterceptor[String])(
        Behaviors
          .supervise[String](Behaviors.setup { _ =>
            probe.ref ! "started"
            Behaviors
              .receiveMessage[String] {
                case "fail" => throw new RuntimeException("boom")
                case msg    =>
                  probe.ref ! msg
                  Behaviors.same
              }
              .receiveSignal {
                case (_, PreRestart) =>
                  probe.ref ! "preRestart"
                  Behaviors.same
                case (_, PostStop) =>
                  probe.ref ! "postStop"
                  Behaviors.same
              }
          })
          .onFailure[RuntimeException](
            SupervisorStrategy
              .restartWithBackoff(300.millis, 300.millis, 0.0)
              .withStashCapacity(1)
              .withLoggingEnabled(false)))

      val ref = spawn(behavior)
      probe.expectMessage("started")
      ref ! "fail"
      probe.expectMessage("preRestart")

      // Fill the backoff stash (capacity = 1), then send PoisonPill, then send a post-PoisonPill message
      ref ! "before-poison"
      ref.unsafeUpcast[Any] ! PoisonPill
      ref ! "after-poison"

      probe.expectMessage("started")
      probe.expectMessage("before-poison")
      probe.expectMessage("postStop")
      probe.expectTerminated(ref, 3.seconds)
      probe.expectNoMessage(100.millis)
    }

    "preserve PoisonPill intent across synchronous restart when inner behavior handles PoisonPill and then fails" in {
      val probe = createTestProbe[String]()
      var generation = 0
      val behavior: Behavior[String] = Behaviors.intercept(() => new PoisonPillInterceptor[String])(
        Behaviors
          .supervise[String](Behaviors.setup { _ =>
            generation += 1
            val currentGen = generation
            probe.ref ! s"started-$currentGen"
            var gotPoisonPill = false
            Behaviors
              .receiveMessage[String] {
                case "fail" => throw new RuntimeException("boom")
                case "done" =>
                  probe.ref ! s"done-$currentGen-$gotPoisonPill"
                  if (gotPoisonPill) Behaviors.stopped else Behaviors.same
                case msg =>
                  probe.ref ! s"$msg-$currentGen"
                  Behaviors.same
              }
              .receiveSignal {
                case (_, PoisonPill) =>
                  gotPoisonPill = true
                  probe.ref ! s"poison-$currentGen"
                  Behaviors.same
                case (_, PostStop) =>
                  probe.ref ! s"postStop-$currentGen"
                  Behaviors.same
              }
          })
          .onFailure[RuntimeException](SupervisorStrategy.restart.withLoggingEnabled(false)))

      val ref = spawn(behavior)
      probe.expectMessage("started-1")

      // Inner behavior defers PoisonPill, then crashes before stopping
      ref.unsafeUpcast[Any] ! PoisonPill
      probe.expectMessage("poison-1")
      ref ! "fail"

      // Because there is no stashed work, RestartSupervisor stops cleanly instead of restarting and losing PoisonPill
      probe.expectMessage("postStop-1")
      probe.expectTerminated(ref, 3.seconds)
    }

    "not throw DeathPactException when a watched non-child terminates during backoff after PoisonPill" in {
      val probe = createTestProbe[String]()
      val watched = spawn(Behaviors.receiveMessage[String] {
        case "stop" => Behaviors.stopped
        case _      => Behaviors.same
      })

      val behavior: Behavior[String] = Behaviors.intercept(() => new PoisonPillInterceptor[String])(
        Behaviors
          .supervise[String](Behaviors.setup { ctx =>
            ctx.watch(watched)
            probe.ref ! "started"
            Behaviors
              .receiveMessage[String] {
                case "fail" => throw new RuntimeException("boom")
                case msg    =>
                  probe.ref ! msg
                  Behaviors.same
              }
              .receiveSignal {
                case (_, Terminated(_)) =>
                  probe.ref ! "terminated"
                  Behaviors.same
                case (_, PreRestart) =>
                  probe.ref ! "preRestart"
                  Behaviors.same
                case (_, PostStop) =>
                  probe.ref ! "postStop"
                  Behaviors.same
              }
          })
          .onFailure[RuntimeException](
            SupervisorStrategy.restartWithBackoff(300.millis, 300.millis, 0.0).withLoggingEnabled(false)))

      val ref = spawn(behavior)
      probe.expectMessage("started")
      ref ! "fail"
      probe.expectMessage("preRestart")

      // Stash a message before PoisonPill, then send PoisonPill, then stop the watched actor during backoff
      ref ! "before-poison"
      ref.unsafeUpcast[Any] ! PoisonPill
      watched ! "stop"
      probe.expectTerminated(watched, 3.seconds)

      // Must NOT crash with DeathPactException; must restart, process "before-poison", emit postStop, and stop cleanly
      probe.expectMessage("started")
      probe.expectMessage("before-poison")
      probe.expectMessage("postStop")
      probe.expectTerminated(ref, 3.seconds)
    }

    "deliver PostStop to newly started behavior when last unstashed message throws after PoisonPill" in {
      val probe = createTestProbe[String]()
      val childStopping = new CountDownLatch(1)
      val allowChildStop = new CountDownLatch(1)
      var gen = 0
      val behavior: Behavior[String] = Behaviors.intercept(() => new PoisonPillInterceptor[String])(
        Behaviors
          .supervise[String](Behaviors.setup { ctx =>
            gen += 1
            val currentGen = gen
            if (currentGen == 1) {
              ctx.spawn(
                Behaviors.receiveSignal[String] {
                  case (_, PostStop) =>
                    childStopping.countDown()
                    allowChildStop.await(5, TimeUnit.SECONDS)
                    Behaviors.same
                },
                "slow-child")
            }
            probe.ref ! s"started-$currentGen"
            Behaviors
              .receiveMessage[String] {
                case "fail" => throw new RuntimeException(s"boom-$currentGen")
                case msg    =>
                  probe.ref ! s"$msg-$currentGen"
                  Behaviors.same
              }
              .receiveSignal {
                case (_, PreRestart) =>
                  probe.ref ! s"preRestart-$currentGen"
                  Behaviors.same
                case (_, PostStop) =>
                  probe.ref ! s"postStop-$currentGen"
                  Behaviors.same
              }
          })
          .onFailure[RuntimeException](
            SupervisorStrategy.restartWithBackoff(20.millis, 20.millis, 0.0).withLoggingEnabled(false)))

      val ref = spawn(behavior)
      probe.expectMessage("started-1")
      ref ! "fail"
      probe.expectMessage("preRestart-1")
      childStopping.await(5, TimeUnit.SECONDS) should ===(true)

      // Stash "fail" before PoisonPill so generation 2 throws while processing the last unstashed message
      ref ! "fail"
      ref.unsafeUpcast[Any] ! PoisonPill
      allowChildStop.countDown()

      probe.expectMessage("started-2")
      probe.expectMessage("postStop-2")
      probe.expectTerminated(ref, 3.seconds)
    }

    "deliver PostStop to newly started behavior when handling deferred PoisonPill throws after restart" in {
      val probe = createTestProbe[String]()
      val childStopping = new CountDownLatch(1)
      val allowChildStop = new CountDownLatch(1)
      var gen = 0
      val behavior: Behavior[String] = Behaviors.intercept(() => new PoisonPillInterceptor[String])(
        Behaviors
          .supervise[String](Behaviors.setup { ctx =>
            gen += 1
            val currentGen = gen
            if (currentGen == 1) {
              ctx.spawn(
                Behaviors.receiveSignal[String] {
                  case (_, PostStop) =>
                    childStopping.countDown()
                    allowChildStop.await(5, TimeUnit.SECONDS)
                    Behaviors.same
                },
                "slow-child")
            }
            probe.ref ! s"started-$currentGen"
            Behaviors
              .receiveMessage[String] {
                case "fail" => throw new RuntimeException(s"boom-$currentGen")
                case msg    =>
                  probe.ref ! s"$msg-$currentGen"
                  Behaviors.same
              }
              .receiveSignal {
                case (_, PoisonPill) =>
                  throw new RuntimeException(s"poison-boom-$currentGen")
                case (_, PreRestart) =>
                  probe.ref ! s"preRestart-$currentGen"
                  Behaviors.same
                case (_, PostStop) =>
                  probe.ref ! s"postStop-$currentGen"
                  Behaviors.same
              }
          })
          .onFailure[RuntimeException](
            SupervisorStrategy.restartWithBackoff(20.millis, 20.millis, 0.0).withLoggingEnabled(false)))

      val ref = spawn(behavior)
      probe.expectMessage("started-1")
      ref ! "fail"
      probe.expectMessage("preRestart-1")
      childStopping.await(5, TimeUnit.SECONDS) should ===(true)

      ref ! "ok"
      ref.unsafeUpcast[Any] ! PoisonPill
      allowChildStop.countDown()

      probe.expectMessage("started-2")
      probe.expectMessage("ok-2")
      probe.expectMessage("postStop-2")
      probe.expectTerminated(ref, 3.seconds)
    }

    "deliver PostStop to newly started behavior after recursive Restart during unstash with PoisonPill" in {
      val probe = createTestProbe[String]()
      val childStopping = new CountDownLatch(1)
      val allowChildStop = new CountDownLatch(1)
      var gen = 0

      val behavior: Behavior[String] = Behaviors.intercept(() => new PoisonPillInterceptor[String])(
        Behaviors
          .supervise[String](Behaviors.setup { ctx =>
            gen += 1
            val currentGen = gen
            if (currentGen == 1) {
              ctx.spawn(
                Behaviors.receiveSignal[String] {
                  case (_, PostStop) =>
                    childStopping.countDown()
                    allowChildStop.await(5, TimeUnit.SECONDS)
                    Behaviors.same
                },
                "slow-child")
            }
            probe.ref ! s"started-$currentGen"
            Behaviors
              .receiveMessage[String] {
                case "fail" => throw new RuntimeException(s"boom-$currentGen")
                case msg    =>
                  probe.ref ! s"$msg-$currentGen"
                  Behaviors.same
              }
              .receiveSignal {
                case (_, PreRestart) =>
                  probe.ref ! s"preRestart-$currentGen"
                  Behaviors.same
                case (_, PostStop) =>
                  probe.ref ! s"postStop-$currentGen"
                  Behaviors.same
              }
          })
          .onFailure[RuntimeException](SupervisorStrategy.restart.withLoggingEnabled(false)))

      val ref = spawn(behavior)
      probe.expectMessage("started-1")

      // Gen 1 fails and waits for slow-child to stop (ActorAdapter.behavior is now Behaviors.empty).
      ref ! "fail"
      probe.expectMessage("preRestart-1")
      childStopping.await(5, TimeUnit.SECONDS) should ===(true)

      // Stash "fail" (will fail gen 2 during unstashAll, leaving "ok" in stash -> recursive synchronous Restart)
      // followed by "ok" and PoisonPill before releasing the child stop.
      ref ! "fail"
      ref ! "ok"
      ref.unsafeUpcast[Any] ! PoisonPill
      allowChildStop.countDown()

      probe.expectMessage("started-2")
      probe.expectMessage("preRestart-2")
      probe.expectMessage("started-3")
      probe.expectMessage("ok-3")
      probe.expectMessage("postStop-3")
      probe.expectTerminated(ref, 3.seconds)
    }

    "deliver PostStop only to newly started behavior on synchronous Restart with external stash and PoisonPill" in {
      val probe = createTestProbe[String]()
      val hasExternalStash = new AtomicBoolean(true)
      var gen = 0

      val behavior: Behavior[String] = Behaviors.intercept(() => new PoisonPillInterceptor[String])(
        Supervisor.applyWithExternalStash[String, RuntimeException](
          Behaviors.setup { _ =>
            gen += 1
            val currentGen = gen
            probe.ref ! s"started-$currentGen"
            Behaviors
              .receiveMessage[String] {
                case "fail" => throw new RuntimeException(s"boom-$currentGen")
                case msg    =>
                  probe.ref ! s"$msg-$currentGen"
                  Behaviors.same
              }
              .receiveSignal {
                case (_, PoisonPill) if currentGen == 1 =>
                  probe.ref ! s"poison-$currentGen"
                  Behaviors.same
                case (_, PreRestart) =>
                  probe.ref ! s"preRestart-$currentGen"
                  Behaviors.same
                case (_, PostStop) =>
                  probe.ref ! s"postStop-$currentGen"
                  Behaviors.same
              }
          },
          SupervisorStrategy.restart.withLoggingEnabled(false),
          () => hasExternalStash.get()))

      val ref = spawn(behavior)
      probe.expectMessage("started-1")

      // Gen 1 accepts PoisonPill (simulating deferred stop while external stash is non-empty),
      // then fails synchronously with no children -> synchronous Restart creates gen 2 which
      // receives PoisonPill (unhandled) and stops immediately.
      ref.unsafeUpcast[Any] ! PoisonPill
      probe.expectMessage("poison-1")
      ref ! "fail"

      probe.expectMessage("preRestart-1")
      probe.expectMessage("started-2")
      probe.expectMessage("postStop-2")
      probe.expectTerminated(ref, 3.seconds)
      probe.expectNoMessage(100.millis)
    }

    "deliver PostStop to newly started behavior when deferred PoisonPill hits maxRestarts or unmatched failure" in {
      // Case 1: Backoff strategy hits maxRestarts = 1 while handling deferred PoisonPill in restartCompleted
      val backoffProbe = createTestProbe[String]()
      val backoffChildStopping = new CountDownLatch(1)
      val backoffAllowChildStop = new CountDownLatch(1)
      var backoffGen = 0
      val backoffRef = spawn(
        Behaviors.intercept(() => new PoisonPillInterceptor[String])(
          Behaviors
            .supervise[String](Behaviors.setup { ctx =>
              backoffGen += 1
              val currentGen = backoffGen
              if (currentGen == 1) {
                ctx.spawn(
                  Behaviors.receiveSignal[String] {
                    case (_, PostStop) =>
                      backoffChildStopping.countDown()
                      backoffAllowChildStop.await(5, TimeUnit.SECONDS)
                      Behaviors.same
                  },
                  "slow-child")
              }
              backoffProbe.ref ! s"started-$currentGen"
              Behaviors
                .receiveMessage[String] {
                  case "fail" => throw new RuntimeException(s"boom-$currentGen")
                  case msg    =>
                    backoffProbe.ref ! s"$msg-$currentGen"
                    Behaviors.same
                }
                .receiveSignal {
                  case (_, PoisonPill) =>
                    throw new RuntimeException(s"poison-boom-$currentGen")
                  case (_, PreRestart) =>
                    backoffProbe.ref ! s"preRestart-$currentGen"
                    Behaviors.same
                  case (_, PostStop) =>
                    backoffProbe.ref ! s"postStop-$currentGen"
                    Behaviors.same
                }
            })
            .onFailure[RuntimeException](
              SupervisorStrategy
                .restartWithBackoff(20.millis, 20.millis, 0.0)
                .withMaxRestarts(1)
                .withLoggingEnabled(false))))

      backoffProbe.expectMessage("started-1")
      backoffRef ! "fail"
      backoffProbe.expectMessage("preRestart-1")
      backoffChildStopping.await(5, TimeUnit.SECONDS) should ===(true)
      backoffRef ! "ok"
      backoffRef.unsafeUpcast[Any] ! PoisonPill
      backoffAllowChildStop.countDown()

      backoffProbe.expectMessage("started-2")
      backoffProbe.expectMessage("ok-2")
      backoffProbe.expectMessage("postStop-2")
      backoffProbe.expectTerminated(backoffRef, 3.seconds)
      backoffProbe.expectNoMessage(100.millis)

      // Case 2: Unmatched exception type thrown while handling deferred PoisonPill on synchronous Restart
      val unmatchedProbe = createTestProbe[String]()
      val hasExternalStash = new AtomicBoolean(true)
      var unmatchedGen = 0
      val unmatchedRef = spawn(
        Behaviors.intercept(() => new PoisonPillInterceptor[String])(
          Supervisor.applyWithExternalStash[String, IllegalArgumentException](
            Behaviors.setup { _ =>
              unmatchedGen += 1
              val currentGen = unmatchedGen
              unmatchedProbe.ref ! s"started-$currentGen"
              Behaviors
                .receiveMessage[String] {
                  case "fail" => throw new IllegalArgumentException(s"boom-$currentGen")
                  case _      => Behaviors.same
                }
                .receiveSignal {
                  case (_, PoisonPill) if currentGen == 1 =>
                    unmatchedProbe.ref ! "poison-1"
                    Behaviors.same
                  case (_, PoisonPill) =>
                    throw new IllegalStateException(s"unmatched-poison-$currentGen")
                  case (_, PreRestart) =>
                    unmatchedProbe.ref ! s"preRestart-$currentGen"
                    Behaviors.same
                  case (_, PostStop) =>
                    unmatchedProbe.ref ! s"postStop-$currentGen"
                    Behaviors.same
                }
            },
            SupervisorStrategy.restart.withLoggingEnabled(false),
            () => hasExternalStash.get())))

      unmatchedProbe.expectMessage("started-1")
      unmatchedRef.unsafeUpcast[Any] ! PoisonPill
      unmatchedProbe.expectMessage("poison-1")
      LoggingTestKit.error[IllegalStateException].expect {
        unmatchedRef ! "fail"
        unmatchedProbe.expectMessage("preRestart-1")
        unmatchedProbe.expectMessage("started-2")
        unmatchedProbe.expectMessage("postStop-2")
        unmatchedProbe.expectTerminated(unmatchedRef, 3.seconds)
      }
      unmatchedProbe.expectNoMessage(100.millis)

      // Case 3: Inner SupervisorStrategy.stop returns FailedBehavior when handling deferred PoisonPill
      val innerStopProbe = createTestProbe[String]()
      val innerChildStopping = new CountDownLatch(1)
      val innerAllowChildStop = new CountDownLatch(1)
      var innerStopGen = 0
      val innerStopRef = spawn(
        Behaviors.intercept(() => new PoisonPillInterceptor[String])(
          Behaviors
            .supervise[String](Behaviors.setup { ctx =>
              innerStopGen += 1
              val currentGen = innerStopGen
              if (currentGen == 1) {
                ctx.spawn(
                  Behaviors.receiveSignal[String] {
                    case (_, PostStop) =>
                      innerChildStopping.countDown()
                      innerAllowChildStop.await(5, TimeUnit.SECONDS)
                      Behaviors.same
                  },
                  "slow-child")
              }
              innerStopProbe.ref ! s"started-$currentGen"
              Behaviors
                .supervise[String](
                  Behaviors
                    .receiveMessage[String] {
                      case "fail" => throw new IllegalArgumentException(s"outer-boom-$currentGen")
                      case msg    =>
                        innerStopProbe.ref ! s"$msg-$currentGen"
                        Behaviors.same
                    }
                    .receiveSignal {
                      case (_, PoisonPill) =>
                        throw new IllegalStateException(s"inner-stop-boom-$currentGen")
                      case (_, PreRestart) =>
                        innerStopProbe.ref ! s"preRestart-$currentGen"
                        Behaviors.same
                      case (_, PostStop) =>
                        innerStopProbe.ref ! s"postStop-$currentGen"
                        Behaviors.same
                    })
                .onFailure[IllegalStateException](SupervisorStrategy.stop.withLoggingEnabled(false))
            })
            .onFailure[IllegalArgumentException](
              SupervisorStrategy.restartWithBackoff(20.millis, 20.millis, 0.0).withLoggingEnabled(false))))

      innerStopProbe.expectMessage("started-1")
      innerStopRef ! "fail"
      innerStopProbe.expectMessage("preRestart-1")
      innerChildStopping.await(5, TimeUnit.SECONDS) should ===(true)
      innerStopRef ! "ok"
      innerStopRef.unsafeUpcast[Any] ! PoisonPill
      innerAllowChildStop.countDown()

      innerStopProbe.expectMessage("started-2")
      innerStopProbe.expectMessage("ok-2")
      innerStopProbe.expectMessage("postStop-2")
      innerStopProbe.expectTerminated(innerStopRef, 3.seconds)
      innerStopProbe.expectNoMessage(100.millis)
    }

    "not deliver duplicate PostStop to previous generation when synchronous Restart returns Behaviors.stopped" in {
      val probe = createTestProbe[String]()
      var gen = 0
      val ref = spawn(
        Behaviors
          .supervise[String](Behaviors.setup { _ =>
            gen += 1
            val currentGen = gen
            probe.ref ! s"started-$currentGen"
            if (currentGen == 2) {
              Behaviors.stopped(() => probe.ref ! "stopped-callback-2")
            } else {
              Behaviors
                .receiveMessage[String] {
                  case "fail" => throw new RuntimeException(s"boom-$currentGen")
                  case _      => Behaviors.same
                }
                .receiveSignal {
                  case (_, PreRestart) =>
                    probe.ref ! s"preRestart-$currentGen"
                    Behaviors.same
                  case (_, PostStop) =>
                    probe.ref ! s"postStop-$currentGen"
                    Behaviors.same
                }
            }
          })
          .onFailure[RuntimeException](SupervisorStrategy.restart.withLoggingEnabled(false)))

      probe.expectMessage("started-1")
      ref ! "fail"

      probe.expectMessage("preRestart-1")
      probe.expectMessage("started-2")
      probe.expectMessage("stopped-callback-2")
      probe.expectTerminated(ref, 3.seconds)
      probe.expectNoMessage(100.millis)
    }

    "not deliver duplicate PostStop when PreRestart clears external stash before prepareRestart" in {
      val probe = createTestProbe[String]()
      val hasExternalStash = new AtomicBoolean(true)
      var gen = 0

      val ref = spawn(
        Behaviors.intercept(() => new PoisonPillInterceptor[String])(
          Supervisor.applyWithExternalStash[String, RuntimeException](
            Behaviors.setup { _ =>
              gen += 1
              val currentGen = gen
              probe.ref ! s"started-$currentGen"
              Behaviors
                .receiveMessage[String] {
                  case "fail" => throw new RuntimeException(s"boom-$currentGen")
                  case _      => Behaviors.same
                }
                .receiveSignal {
                  case (_, PoisonPill) =>
                    probe.ref ! s"poison-$currentGen"
                    Behaviors.same
                  case (_, PreRestart) =>
                    hasExternalStash.set(false)
                    probe.ref ! s"preRestart-$currentGen"
                    Behaviors.same
                  case (_, PostStop) =>
                    probe.ref ! s"postStop-$currentGen"
                    Behaviors.same
                }
            },
            SupervisorStrategy.restartWithBackoff(150.millis, 150.millis, 0.0).withLoggingEnabled(false),
            () => hasExternalStash.get())))

      probe.expectMessage("started-1")
      ref.unsafeUpcast[Any] ! PoisonPill
      probe.expectMessage("poison-1")
      ref ! "fail"

      probe.expectMessage("preRestart-1")
      probe.expectTerminated(ref, 3.seconds)
      probe.expectNoMessage(100.millis)
    }

    "deliver PostStop to unstashed behavior when UnstashException triggers stopOnPoisonPill" in {
      val probe = createTestProbe[String]()

      val ref = spawn(
        Behaviors.intercept(() => new PoisonPillInterceptor[String])(
          Behaviors
            .supervise[String](Behaviors.withStash[String](10) { stash =>
              def stateB: Behavior[String] =
                Behaviors
                  .receiveMessage[String] {
                    case "boom" => throw new RuntimeException("boom-in-B")
                    case msg    =>
                      probe.ref ! s"B:$msg"
                      Behaviors.same
                  }
                  .receiveSignal {
                    case (_, PostStop) =>
                      probe.ref ! "postStop-B"
                      Behaviors.same
                  }

              def stateA: Behavior[String] =
                Behaviors
                  .receiveMessage[String] {
                    case "go" =>
                      stash.unstashAll(stateB)
                    case other =>
                      stash.stash(other)
                      Behaviors.same
                  }
                  .receiveSignal {
                    case (_, PoisonPill) =>
                      probe.ref ! "poison-A"
                      Behaviors.same
                    case (_, PostStop) =>
                      probe.ref ! "postStop-A"
                      Behaviors.same
                  }

              stateA
            })
            .onFailure[RuntimeException](
              SupervisorStrategy.restartWithBackoff(150.millis, 150.millis, 0.0).withLoggingEnabled(false))))

      ref ! "boom"
      ref.unsafeUpcast[Any] ! PoisonPill
      probe.expectMessage("poison-A")
      ref ! "go"

      probe.expectMessage("postStop-B")
      probe.expectTerminated(ref, 3.seconds)
      probe.expectNoMessage(100.millis)
    }
  }

}
