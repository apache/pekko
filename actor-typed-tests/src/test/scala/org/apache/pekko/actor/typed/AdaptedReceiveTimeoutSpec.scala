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

import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.actor.{ NotInfluenceReceiveTimeout, Status }
import pekko.actor.testkit.typed.scaladsl.{ ManualTime, ScalaTestWithActorTestKit, TestProbe }
import pekko.actor.typed.scaladsl.Behaviors
import pekko.pattern.StatusReply
import pekko.util.Timeout
import org.scalatest.wordspec.AnyWordSpecLike

object AdaptedReceiveTimeoutSpec {
  sealed trait Raw
  case object RawWork extends Raw
  case object RawTick extends Raw with NotInfluenceReceiveTimeout

  sealed trait Command
  case object Work extends Command
  case object Tick extends Command with NotInfluenceReceiveTimeout
  case object Idle extends Command
  case object Fence extends Command with NotInfluenceReceiveTimeout

  final case class Request(replyTo: ActorRef[Any])
  final case class StatusRequest(replyTo: ActorRef[StatusReply[Raw]])
  final case class Seen(mapped: Int, handled: Int, expirations: Int)
}

abstract class AdapterTimeoutTestBase extends ScalaTestWithActorTestKit(ManualTime.config) with AnyWordSpecLike {
  import AdaptedReceiveTimeoutSpec._

  private val clock = ManualTime()
  protected val original = (1, 1) // observed at 10 and 16 seconds
  protected val renewed = (0, 1)
  protected val cancelled = (0, 0)

  protected def observe(route: String, in: Raw, out: Command, expected: (Int, Int), change: String = ""): Unit = {
    val barriers = TestProbe[Seen]()
    val observed = TestProbe[Command]()
    val input = TestProbe[ActorRef[Raw]]()
    val request = TestProbe[Request]()
    val status = TestProbe[StatusRequest]()
    val result = Promise[Any]()
    val jResult = new java.util.concurrent.CompletableFuture[Any]()
    val failure = new IllegalStateException("declined") with NotInfluenceReceiveTimeout
    val initiatingThread = Thread.currentThread()
    val expectedInput: Try[Any] = route match {
      case "failedFuture" | "statusError" | "classicFailure" | "javaFailure" | "javaError" => Failure(failure)
      case "businessSuccess"                                                               => Success(Success(in))
      case "businessFailure"                                                               => Success(Failure(failure))
      case "businessClassicFailure"                                                        => Success(Status.Failure(failure))
      case "ordinaryAskStatus" | "javaBusinessStatus"                                      => Success(StatusReply.success(in))
      case "businessClassic"                                                               => Success(Status.Success(in))
      case "businessStatus"                                                                => Success(StatusReply.success(in))
      case _                                                                               => Success(in)
    }
    val ref = spawn(Behaviors.setup[Command] { ctx =>
      implicit val timeout: Timeout = Timeout(1.minute)
      ctx.setReceiveTimeout(10.seconds, Idle)
      var mapped = 0
      var mapperThread: Thread = null
      var handled = 0
      var expirations = 0

      def adapt(value: Try[Any]): Command = {
        mapperThread = Thread.currentThread()
        mapped += 1
        require(value == expectedInput, s"unexpected mapping input: $value")
        change match {
          case "reset"  => ctx.setReceiveTimeout(10.seconds, Idle)
          case "cancel" => ctx.cancelReceiveTimeout()
          case "long"   => ctx.setReceiveTimeout(20.seconds, Idle)
          case _        =>
        }
        out
      }

      def fromJava(value: Any, error: Throwable): Command =
        adapt(if (error == null) Success(value) else Failure(error))

      route match {
        case "javaAdapter" =>
          input.ref ! ctx.asJava.messageAdapter[Raw](classOf[Raw], (u: Raw) => adapt(Success(u)))
        case "javaAsk" =>
          ctx.asJava.ask[Request, Any](
            classOf[Any],
            request.ref,
            java.time.Duration.ofMinutes(1),
            (ref: ActorRef[Any]) => Request(ref),
            (v: Any, e: Throwable) => fromJava(v, e))
        case "javaStatus" | "javaError" =>
          ctx.asJava.askWithStatus[StatusRequest, Raw](
            classOf[Raw],
            status.ref,
            java.time.Duration.ofMinutes(1),
            (ref: ActorRef[StatusReply[Raw]]) => StatusRequest(ref),
            (v: Raw, e: Throwable) => fromJava(v, e))
        case "javaPipe" | "javaFailure" | "javaBusinessStatus" =>
          ctx.asJava.pipeToSelf[Any](jResult, (v: Any, e: Throwable) => fromJava(v, e))
        case "registered"                                                      => input.ref ! ctx.messageAdapter[Raw](u => adapt(Success(u)))
        case "spawned"                                                         => input.ref ! ctx.spawnMessageAdapter[Raw](u => adapt(Success(u)))
        case "ask" | "classicSuccess" | "classicFailure" | "ordinaryAskStatus" =>
          ctx.ask[Request, Any](request.ref, Request.apply)(adapt)
        case "askWithStatus" | "statusError" =>
          ctx.askWithStatus[StatusRequest, Raw](status.ref, StatusRequest.apply)(adapt)
        case "direct" =>
        case _        => ctx.pipeToSelf(result.future)(adapt)
      }

      Behaviors.receiveMessage {
        case Fence =>
          barriers.ref ! Seen(mapped, handled, expirations)
          Behaviors.same
        case Idle =>
          expirations += 1
          ctx.cancelReceiveTimeout()
          Behaviors.same
        case msg =>
          if (route != "direct") {
            require(mapperThread eq Thread.currentThread(), "mapper must run in the behavior turn")
            require(mapperThread ne initiatingThread, "mapper ran on the completion/sending thread")
          }
          handled += 1
          if (change == "handler-cancel") ctx.cancelReceiveTimeout()
          if (change == "handler-reset") ctx.setReceiveTimeout(10.seconds, Idle)
          if (change == "handler-long") ctx.setReceiveTimeout(20.seconds, Idle)
          observed.ref ! msg
          Behaviors.same
      }
    })

    // A new mailbox turn means ActorCell has finished the previous turn's finally.
    def snapshot(): Seen = {
      ref ! Fence
      barriers.receiveMessage()
    }

    try {
      snapshot() shouldBe Seen(0, 0, 0)
      clock.timePasses(6.seconds)
      route match {
        case "direct"                                 => ref ! out
        case "registered" | "spawned" | "javaAdapter" => input.receiveMessage() ! in
        case "ask" | "javaAsk"                        => request.receiveMessage().replyTo ! in
        case "classicSuccess"                         => request.receiveMessage().replyTo ! Status.Success(in)
        case "classicFailure"                         => request.receiveMessage().replyTo ! Status.Failure(failure)
        case "askWithStatus" | "javaStatus"           => status.receiveMessage().replyTo ! StatusReply.success(in)
        case "statusError" | "javaError"              => status.receiveMessage().replyTo ! StatusReply.error[Raw](failure)
        case "failedFuture"                           => result.failure(failure)
        case "javaPipe"                               => jResult.complete(in)
        case "javaFailure"                            => jResult.completeExceptionally(failure)
        case "businessSuccess"                        => result.success(Success(in))
        case "businessFailure"                        => result.success(Failure(failure))
        case "businessClassicFailure"                 => result.success(Status.Failure(failure))
        case "ordinaryAskStatus"                      => request.receiveMessage().replyTo ! StatusReply.success(in)
        case "javaBusinessStatus"                     => jResult.complete(StatusReply.success(in))
        case "businessClassic"                        => result.success(Status.Success(in))
        case "businessStatus"                         => result.success(StatusReply.success(in))
        case "pipe"                                   => result.success(in)
        case _                                        => fail("unknown route")
      }
      observed.expectMessage(out)
      val once = Seen(if (route == "direct") 0 else 1, 1, 0)
      snapshot() shouldBe once
      clock.timePasses(4.seconds)
      val at10 = snapshot()
      clock.timePasses(6.seconds)
      val at16 = snapshot()
      withClue(s"$route $in -> $out: ") {
        (at10.expirations, at16.expirations) shouldBe expected
        at10 shouldBe once.copy(expirations = expected._1)
        at16 shouldBe once.copy(expirations = expected._2)
        if (change == "long" || change == "handler-long") {
          clock.timePasses(10.seconds)
          snapshot() shouldBe once.copy(expirations = 1)
        }
      }
    } finally testKit.stop(ref)
  }

}

class AdaptedReceiveTimeoutSpec extends AdapterTimeoutTestBase {
  import AdaptedReceiveTimeoutSpec._

  "Typed receive timeout" must {
    "renew for a direct ordinary command" in observe("direct", RawWork, Work, renewed)
    "honour a directly marked command" in observe("direct", RawWork, Tick, original)

    for (route <- List("registered", "spawned", "ask", "askWithStatus", "pipe")) {
      s"$route: neither marked" in observe(route, RawWork, Work, renewed)
      s"$route: raw only" in observe(route, RawTick, Work, renewed)
      s"$route: mapped only" in observe(route, RawWork, Tick, original)
      s"$route: both marked" in observe(route, RawTick, Tick, original)
    }
    for (route <- List("failedFuture", "statusError", "classicFailure")) {
      s"$route: ordinary mapped failure" in observe(route, RawWork, Work, renewed)
      s"$route: marked mapped failure" in observe(route, RawWork, Tick, original)
    }
    "renew when a marked classic promise payload maps to an ordinary command" in
    observe("classicSuccess", RawTick, Work, renewed)
    "preserve the deadline when a classic promise payload maps to a marked command" in
    observe("classicSuccess", RawWork, Tick, original)
    for (route <- List("businessSuccess", "businessFailure", "businessClassic", "businessClassicFailure",
        "businessStatus", "ordinaryAskStatus"))
      s"not unpack user data in $route" in observe(route, RawTick, Work, renewed)
    "respect explicit same-duration reset in the mapper" in observe("pipe", RawTick, Tick, renewed, "reset")
    "respect a longer timeout explicitly set in the mapper" in observe("registered", RawTick, Tick, (0, 0), "long")
    "respect a longer timeout explicitly set in the behavior" in observe("ask", RawWork, Work, (0, 0), "handler-long")
    "respect cancellation in the mapper" in observe("registered", RawTick, Tick, cancelled, "cancel")
    "respect same-duration reset in the behavior" in observe("ask", RawTick, Tick, renewed, "handler-reset")
    "respect cancellation in the behavior" in observe("spawned", RawTick, Tick, cancelled, "handler-cancel")
  }
}

class JavaAdapterTimeoutSpec extends AdapterTimeoutTestBase {
  import AdaptedReceiveTimeoutSpec._

  "The Java DSL from Scala" must {
    for (route <- List("javaAdapter", "javaAsk", "javaStatus", "javaPipe")) {
      s"$route: neither marked" in observe(route, RawWork, Work, renewed)
      s"$route: raw only" in observe(route, RawTick, Work, renewed)
      s"$route: mapped only" in observe(route, RawWork, Tick, original)
      s"$route: both marked" in observe(route, RawTick, Tick, original)
    }
    "not unwrap a user StatusReply on pipeToSelf" in observe("javaBusinessStatus", RawTick, Work, renewed)
    for (route <- List("javaFailure", "javaError")) {
      s"$route: ordinary mapped failure" in observe(route, RawWork, Work, renewed)
      s"$route: marked mapped failure" in observe(route, RawWork, Tick, original)
    }
  }
}
