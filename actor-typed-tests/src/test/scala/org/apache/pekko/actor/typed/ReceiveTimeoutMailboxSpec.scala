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

import scala.annotation.nowarn
import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.{ NotInfluenceReceiveTimeout, ReceiveTimeout }
import pekko.actor.testkit.typed.scaladsl.{ ManualTime, ScalaTestWithActorTestKit, TestProbe }
import pekko.actor.typed.scaladsl.Behaviors
import pekko.dispatch.{ PriorityGenerator, UnboundedStablePriorityMailbox }

import com.typesafe.config.{ Config, ConfigFactory }

import org.scalatest.wordspec.AnyWordSpecLike

object ReceiveTimeoutMailboxSpec {
  sealed trait Command
  case object Work extends Command
  case object Idle extends Command
  final case class Hold(started: CountDownLatch, release: CountDownLatch) extends Command
      with NotInfluenceReceiveTimeout

  // A user-defined mailbox can only recognise the public message type.
  // The constructor signature is the one that Mailboxes looks up reflectively.
  @nowarn("msg=never used")
  class TimeoutFirstMailbox(settings: pekko.actor.ActorSystem.Settings, config: Config)
      extends UnboundedStablePriorityMailbox(PriorityGenerator {
        case _: ReceiveTimeout => 0
        case _                 => 1
      })

  val config: Config = ConfigFactory.parseString(s"""
    timeout-first-mailbox.mailbox-type = "${classOf[TimeoutFirstMailbox].getName}"
    """).withFallback(ManualTime.config)
}

class ReceiveTimeoutMailboxSpec extends ScalaTestWithActorTestKit(ReceiveTimeoutMailboxSpec.config)
    with AnyWordSpecLike {
  import ReceiveTimeoutMailboxSpec._

  private val clock = ManualTime()

  "A typed receive timeout" must {
    "be enqueued as the public ReceiveTimeout so that a priority mailbox can recognise it" in {
      val observed = TestProbe[Command]()
      val started = new CountDownLatch(1)
      val release = new CountDownLatch(1)

      val ref = spawn(
        Behaviors.setup[Command] { ctx =>
          ctx.setReceiveTimeout(10.seconds, Idle)
          Behaviors.receiveMessage {
            case Hold(arrived, resume) =>
              arrived.countDown()
              require(resume.await(10, TimeUnit.SECONDS), "test barrier deadline")
              Behaviors.same
            case msg =>
              observed.ref ! msg
              Behaviors.same
          }
        },
        MailboxSelector.fromConfig("timeout-first-mailbox"))

      try {
        ref ! Hold(started, release)
        assert(started.await(5, TimeUnit.SECONDS))
        // Work is queued before the deadline passes, the timeout after it.
        ref ! Work
        clock.timePasses(10.seconds)
        release.countDown()

        observed.expectMessage(Idle)
        observed.expectMessage(Work)
      } finally {
        release.countDown()
        testKit.stop(ref)
      }
    }
  }
}
