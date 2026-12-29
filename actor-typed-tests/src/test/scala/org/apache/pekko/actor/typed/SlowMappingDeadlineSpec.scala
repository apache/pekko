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

import java.util.concurrent.{ CountDownLatch, TimeUnit }

import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.NotInfluenceReceiveTimeout
import pekko.actor.testkit.typed.scaladsl.{ ManualTime, ScalaTestWithActorTestKit, TestProbe }
import pekko.actor.typed.scaladsl.Behaviors

import org.scalatest.wordspec.AnyWordSpecLike

object SlowMappingDeadlineSpec {
  sealed trait Command
  case object Work extends Command
  case object Quiet extends Command with NotInfluenceReceiveTimeout
  case object Idle extends Command
  case object Fence extends Command with NotInfluenceReceiveTimeout
  case object Before extends Command with NotInfluenceReceiveTimeout
  case object After extends Command with NotInfluenceReceiveTimeout
}

class SlowMappingDeadlineSpec extends ScalaTestWithActorTestKit(ManualTime.config) with AnyWordSpecLike {
  import SlowMappingDeadlineSpec._

  private val clock = ManualTime()

  private def spanDeadline(beforeMapping: Boolean, mapped: Command, expected: List[Int], edit: String = ""): Unit = {
    val endpoint = TestProbe[ActorRef[String]]()
    val snapshot = TestProbe[(Int, Int, Int)]()
    val started = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val tail = new CountDownLatch(1)
    val drain = new CountDownLatch(1)

    // Hold a real actor turn. No synthetic receive-timeout message or test scheduler logic.
    def pause(arrived: CountDownLatch, resume: CountDownLatch): Unit = {
      arrived.countDown()
      require(resume.await(10, TimeUnit.SECONDS), "test barrier deadline")
    }

    val ref = spawn(Behaviors.setup[Command] { ctx =>
      var calls = 0
      var handled = 0
      var expired = 0
      ctx.setReceiveTimeout(10.seconds, Idle)
      endpoint.ref ! ctx.messageAdapter[String] { _ =>
        calls += 1
        if (!beforeMapping) pause(started, release)
        if (edit == "replace") ctx.setReceiveTimeout(6.seconds, Idle)
        if (edit == "cancel") ctx.cancelReceiveTimeout()
        mapped
      }
      Behaviors.receiveMessage { cmd =>
        cmd match {
          case Work | Quiet => handled += 1
          case Before       => pause(started, release)
          case After        => pause(tail, drain)
          case Idle         => expired += 1
          case Fence        => snapshot.ref ! ((calls, handled, expired))
        }
        Behaviors.same
      }
    })

    def read(): (Int, Int, Int) = {
      ref ! Fence
      snapshot.receiveMessage()
    }

    try {
      val send = endpoint.receiveMessage()
      read() shouldBe ((0, 0, 0))
      clock.timePasses(6.seconds)
      if (beforeMapping) ref ! Before
      else send ! "ordinary"
      assert(started.await(5, TimeUnit.SECONDS))
      if (beforeMapping) send ! "ordinary"
      ref ! After
      // The deadline at t=10 passes while the actor is held. The old tick is now behind After.
      clock.timePasses(5.seconds)
      release.countDown()
      assert(tail.await(5, TimeUnit.SECONDS))
      // The adapter turn finished at t=11. Dequeue the old tick at t=14 instead: an invalidated
      // tick that silently reset the new timer would move its next deadline from t=21 to t=24.
      clock.timePasses(3.seconds)
      drain.countDown()
      val counts = read() :: List(3, 4, 3).map { seconds =>
        clock.timePasses(seconds.seconds)
        read()
      }
      counts shouldBe expected.map(n => (1, 1, n)) // t=14, 17, 21, 24
    } finally {
      release.countDown()
      drain.countDown()
      testKit.stop(ref)
    }
  }

  "A queued receive timeout" must {
    "not renew or expire the replacement deadline if queued before adaptation" in
    spanDeadline(true, Work, List(0, 0, 1, 1))
    "not renew or expire the replacement deadline if queued during adaptation" in
    spanDeadline(false, Work, List(0, 0, 1, 1))
    "remain valid and repeat from delivery when the result is marked" in
    spanDeadline(false, Quiet, List(1, 1, 1, 2))
    "respect an explicit duration change in a marked mapping" in
    spanDeadline(false, Quiet, List(0, 1, 1, 2), "replace")
    "respect a cancellation during adaptation" in
    spanDeadline(false, Quiet, List(0, 0, 0, 0), "cancel")
  }
}
