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

package org.apache.pekko.dispatch

import java.util.concurrent.RejectedExecutionException

import org.apache.pekko
import pekko.actor._
import pekko.testkit.{ EventFilter, PekkoSpec, TestProbe }

/**
 * A message is enqueued before its mailbox is submitted to the executor. If the submission is rejected,
 * the dispatcher has to submit the mailbox again by itself, because there may never be another message
 * to that actor. See https://github.com/apache/pekko/issues/3613.
 */
class RejectedMailboxRetrySpec extends PekkoSpec("""
    pekko.loggers = ["org.apache.pekko.testkit.TestEventListener"]
    rejecting-dispatcher.executor = "org.apache.pekko.dispatch.RejectingExecutorConfigurator"
  """) {

  import RejectingExecutorConfigurator.{ pendingTasks, rejecting, rejections }

  private val rejectedTwice = "registerForExecution was rejected twice!"

  // Only the actor under test uses the rejecting dispatcher, so every rejection belongs to its mailbox
  private def idleEchoActor(probe: TestProbe): InternalActorRef = {
    val ref = system.actorOf(Props(new Actor {
      override def receive: Receive = { case msg => probe.ref ! msg }
      override def postStop(): Unit = probe.ref ! "stopped"
    }).withDispatcher("rejecting-dispatcher"))
    ref ! "warmup"
    probe.expectMsg("warmup")
    // The mailbox is submitted only if it is idle, so wait for the whole task to finish
    awaitAssert(pendingTasks.get() shouldBe 0)
    ref.asInstanceOf[InternalActorRef]
  }

  private def whileRejecting(block: => Unit): Unit = {
    rejections.set(0)
    rejecting.set(true)
    try block
    finally rejecting.set(false)
    rejections.get() should be >= 2 // otherwise the test would pass without any rejection
  }

  "A mailbox rejected by the executor" must {

    "be run once the executor accepts again, without another message being sent" in {
      val probe = TestProbe()
      val ref = idleEchoActor(probe)

      EventFilter[RejectedExecutionException](message = rejectedTwice, occurrences = 1).intercept {
        whileRejecting { ref ! "hello" }
      }

      probe.expectMsg("hello")
    }

    "be run when only a system message is pending" in {
      val probe = TestProbe()
      val ref = idleEchoActor(probe)

      EventFilter[RejectedExecutionException](message = rejectedTwice, occurrences = 1).intercept {
        whileRejecting { ref.stop() }
      }

      probe.expectMsg("stopped")
    }

    "be retried repeatedly, by a single retry however many messages are sent" in {
      val probe = TestProbe()
      val ref = idleEchoActor(probe)
      val messages = 1 to 100

      // One report means that only the first message found the mailbox idle and started a retry
      EventFilter[RejectedExecutionException](message = rejectedTwice, occurrences = 1).intercept {
        whileRejecting {
          messages.foreach(ref ! _)
          // two rejections of the first message, and then three retries
          awaitCond(rejections.get() >= 5)
        }
      }

      messages.foreach(n => probe.expectMsg(n))
    }
  }
}
