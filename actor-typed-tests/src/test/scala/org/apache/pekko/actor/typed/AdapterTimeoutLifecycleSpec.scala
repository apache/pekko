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

package org.apache.pekko.actor.typed

import java.util.concurrent.TimeoutException

import scala.concurrent.duration._
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.actor.testkit.typed.scaladsl.{ ManualTime, ScalaTestWithActorTestKit, TestProbe }
import pekko.actor.typed.scaladsl.Behaviors
import pekko.pattern.StatusReply
import pekko.util.Timeout

import org.scalatest.wordspec.AnyWordSpecLike

class AdapterTimeoutLifecycleSpec extends ScalaTestWithActorTestKit(ManualTime.config) with AnyWordSpecLike {
  import AdaptedReceiveTimeoutSpec._

  private val clock = ManualTime()

  private def askDeadline(javaApi: Boolean, withStatus: Boolean, mapped: Command): Unit = {
    val req = TestProbe[Request]()
    val statusReq = TestProbe[StatusRequest]()
    val ack = TestProbe[Command]()
    val state = TestProbe[Seen]()
    val ref = spawn(Behaviors.setup[Command] { ctx =>
      ctx.setReceiveTimeout(10.seconds, Idle)
      implicit val timeout: Timeout = Timeout(6.seconds)
      var calls = 0
      var deliveries = 0
      var expired = 0
      def convert(value: Try[Any]): Command = {
        calls += 1
        value match {
          case Failure(_: TimeoutException) => mapped
          case other                        => throw new AssertionError("unexpected reply " + other)
        }
      }
      def convertJava(value: Any, error: Throwable): Command =
        convert(if (error == null) Success(value) else Failure(error))

      val six = java.time.Duration.ofSeconds(6)
      if (javaApi && withStatus)
        ctx.asJava.askWithStatus[StatusRequest, Raw](classOf[Raw], statusReq.ref, six,
          (reply: ActorRef[StatusReply[Raw]]) => StatusRequest(reply), (v: Raw, e: Throwable) => convertJava(v, e))
      else if (javaApi)
        ctx.asJava.ask[Request, Any](classOf[Any], req.ref, six,
          (reply: ActorRef[Any]) => Request(reply), (v: Any, e: Throwable) => convertJava(v, e))
      else if (withStatus)
        ctx.askWithStatus[StatusRequest, Raw](statusReq.ref, StatusRequest.apply)(convert)
      else
        ctx.ask[Request, Any](req.ref, Request.apply)(convert)

      Behaviors.receiveMessage { msg =>
        msg match {
          case Idle =>
            expired += 1
            ctx.cancelReceiveTimeout()
          case Fence => state.ref ! Seen(calls, deliveries, expired)
          case _     =>
            deliveries += 1
            ack.ref ! msg
        }
        Behaviors.same
      }
    })
    def read(): Seen = {
      ref ! Fence
      state.receiveMessage()
    }
    try {
      val late = if (withStatus) {
        val reply = statusReq.receiveMessage().replyTo
        () => reply ! StatusReply.success(RawTick)
      } else {
        val reply = req.receiveMessage().replyTo
        () => reply ! RawTick
      }
      read() shouldBe Seen(0, 0, 0)
      clock.timePasses(6.seconds)
      ack.expectMessage(mapped)
      late()
      read() shouldBe Seen(1, 1, 0)
      clock.timePasses(4.seconds)
      read() shouldBe Seen(1, 1, if (mapped == Tick) 1 else 0)
      clock.timePasses(6.seconds)
      read() shouldBe Seen(1, 1, 1)
    } finally testKit.stop(ref)
  }

  "A timed out ask" must {
    for {
      javaApi <- List(false, true)
      withStatus <- List(false, true)
      mapped <- List(Work, Tick)
    } {
      val language = if (javaApi) "Java" else "Scala"
      val method = if (withStatus) "askWithStatus" else "ask"
      s"honour only the mapped $mapped and not map a late reply in $language $method" in
      askDeadline(javaApi, withStatus, mapped)
    }
  }

  private def adaptFailure(mode: String, expected: Seen, atTen: Int): Unit = {
    val inbox = TestProbe[ActorRef[Any]]()
    val state = TestProbe[Seen]()
    val errors = TestProbe[Throwable]()
    val unhandled = createUnhandledMessageProbe()
    val problem = new IllegalArgumentException("rejected by mapper")
    def behavior: Behavior[Command] = Behaviors.setup { ctx =>
      var calls = 0
      var deliveries = 0
      var expired = 0
      ctx.setReceiveTimeout(10.seconds, Idle)
      val ref = if (mode == "unregistered") {
        // As in MessageAdapterSpec, exercise a reply with no matching registered class.
        ctx.messageAdapter[String](_ => Work).unsafeUpcast[Any]
      } else {
        ctx.messageAdapter[Raw] { _ =>
          calls += 1
          mode match {
            case "null"      => null
            case "unhandled" => Tick
            case _           => throw problem
          }
        }.unsafeUpcast[Any]
      }
      inbox.ref ! ref
      Behaviors.receiveMessage[Command] {
        case Fence =>
          state.ref ! Seen(calls, deliveries, expired)
          Behaviors.same
        case Idle =>
          expired += 1
          ctx.cancelReceiveTimeout()
          Behaviors.same
        case _ =>
          deliveries += 1
          Behaviors.unhandled
      }.receiveSignal {
        case (_, MessageAdaptionFailure(cause)) =>
          if (mode == "restart") throw cause
          errors.ref ! cause
          Behaviors.same
      }
    }
    val ref = spawn(Behaviors.supervise(behavior).onFailure[IllegalArgumentException](
      SupervisorStrategy.restart.withLoggingEnabled(false)))
    def read(): Seen = {
      ref ! Fence
      state.receiveMessage()
    }
    try {
      val send = inbox.receiveMessage()
      read() shouldBe Seen(0, 0, 0)
      clock.timePasses(6.seconds)
      send ! (if (mode == "unhandled") RawWork else RawTick)
      mode match {
        case "unregistered" => unhandled.receiveMessage().message shouldBe RawTick
        case "unhandled"    => unhandled.receiveMessage().message shouldBe Tick
        case "restart"      => inbox.receiveMessage()
        case "signal"       => errors.expectMessage(problem)
        case _              =>
      }
      read() shouldBe expected
      clock.timePasses(4.seconds)
      read() shouldBe expected.copy(expirations = atTen)
      clock.timePasses(6.seconds)
      read() shouldBe expected.copy(expirations = 1)
    } finally testKit.stop(ref)
  }

  "Adaptation that does not produce a handled command" must {
    "renew when the mapper returns null, even for marked input" in adaptFailure("null", Seen(1, 0, 0), 0)
    "renew for an unmatched registration" in adaptFailure("unregistered", Seen(0, 0, 0), 0)
    "renew when MessageAdaptionFailure is handled" in adaptFailure("signal", Seen(1, 0, 0), 0)
    "allow a supervisor to start a new deadline" in adaptFailure("restart", Seen(0, 0, 0), 0)
    "respect a marked adapted command even when unhandled" in adaptFailure("unhandled", Seen(1, 1, 0), 1)
  }
}
