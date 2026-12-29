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

package org.apache.pekko.actor

import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.duration._

import org.apache.pekko
import pekko.testkit.{ ExplicitlyTriggeredScheduler, PekkoSpec, TestProbe }

object FailedCreationTimersSpec {
  case object Read extends NotInfluenceReceiveTimeout
  case object SilentTick extends NotInfluenceReceiveTimeout
  case object Tick
  case object Barrier
  final case class Observed(timeouts: Int, ticks: Int)
}

class FailedCreationTimersSpec extends PekkoSpec("""
  pekko.scheduler.implementation = "org.apache.pekko.testkit.ExplicitlyTriggeredScheduler"
""") {
  import FailedCreationTimersSpec._

  private val clock = system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler]

  private def startChild(action: SupervisorStrategy.Directive, register: TimerScheduler => Unit): ActorRef = {
    val first = new AtomicBoolean(true)
    val failure = new IllegalStateException("initialization failed")
    val policy = OneForOneStrategy(maxNrOfRetries = 1, loggingEnabled = false) {
      case e: ActorInitializationException if e.getCause eq failure => action
      case _                                                        => SupervisorStrategy.Stop
    }
    childActorOf(Props(new Actor with Timers {
        private var timeouts = 0
        private var ticks = 0

        override def preStart(): Unit =
          if (first.getAndSet(false)) {
            register(timers)
            throw failure
          } else context.setReceiveTimeout(59.seconds)

        def receive: Receive = {
          case Tick | SilentTick => ticks += 1
          case ReceiveTimeout(_) =>
            timeouts += 1
            context.setReceiveTimeout(Duration.Undefined)
          case Read => sender() ! Observed(timeouts, ticks)
        }
      }), policy)
  }

  "Timers registered in a failed preStart" must {
    val timers = Seq[(String, TimerScheduler => Unit)](
      "single" -> (_.startSingleTimer("key", Tick, 37.seconds)),
      "fixed rate" -> (_.startTimerAtFixedRate("key", Tick, 37.seconds)),
      "fixed delay" -> (_.startTimerWithFixedDelay("key", Tick, 37.seconds)),
      "non-influencing" -> (_.startSingleTimer("key", SilentTick, 37.seconds)))

    timers.foreach { case (mode, register) =>
      s"not postpone the replacement's receive timeout ($mode)" in {
        val child = startChild(SupervisorStrategy.Restart, register)
        val client = TestProbe()
        def check(expected: Int): Unit = {
          client.send(child, Read)
          client.expectMsg(Observed(expected, 0))
        }
        try {
          check(0) // The replacement has started and armed its timeout.
          clock.timePasses(37.seconds)
          check(0) // Process any old timer delivery before advancing to the deadline.
          clock.timePasses(22.seconds)
          check(1)
        } finally {
          watch(child)
          system.stop(child)
          expectTerminated(child)
        }
      }
    }

    "not send a late periodic tick to a stopped actor" in {
      val child = startChild(SupervisorStrategy.Stop, _.startTimerAtFixedRate("key", Tick, 37.seconds))
      watch(child)
      expectTerminated(child)
      val events = TestProbe()
      system.eventStream.subscribe(events.ref, classOf[DeadLetter])
      try {
        clock.timePasses(37.seconds)
        events.ref ! Barrier
        events.fishForMessage() {
          case DeadLetter(_, _, recipient) if recipient == child => fail("timer fired after termination")
          case Barrier                                           => true
          case _                                                 => false
        }
      } finally system.eventStream.unsubscribe(events.ref)
    }
  }
}
