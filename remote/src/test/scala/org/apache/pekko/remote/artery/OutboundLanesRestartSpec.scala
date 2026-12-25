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

package org.apache.pekko.remote.artery

import org.apache.pekko
import pekko.actor.ActorRef
import pekko.actor.DeadLetter
import pekko.actor.RootActorPath
import pekko.remote.RARP
import pekko.testkit.EventFilter
import pekko.testkit.ImplicitSender
import pekko.testkit.TestActors
import pekko.testkit.TestException
import pekko.testkit.TestProbe

import org.scalatest.concurrent.Eventually
import org.scalatest.time.Span

object OutboundLanesRestartSpec {
  val OutboundLanes = 4

  // must be longer than the test takes, so that the remote system doesn't stop its outbound streams
  val RemoteSystemConfig = "pekko.remote.artery.advanced.stop-idle-outbound-after = 5 minutes"
}

class OutboundLanesRestartSpec extends ArteryMultiNodeSpec(s"""
  pekko.loglevel = INFO
  pekko.remote.artery.advanced {
    outbound-lanes = ${OutboundLanesRestartSpec.OutboundLanes}
    stop-idle-outbound-after = 1 s
    connection-timeout = 2 s
    test-mode = on
  }
  """) with ImplicitSender with Eventually {
  import OutboundLanesRestartSpec._

  override implicit val patience: PatienceConfig = {
    import pekko.testkit.TestDuration
    PatienceConfig(testKitSettings.DefaultTimeout.duration.dilated * 2, Span(200, org.scalatest.time.Millis))
  }

  private def laneOf(ref: ActorRef): Int = math.abs(ref.path.uid % OutboundLanes)

  private def assertOrdinaryLanesActive(association: Association, expected: Boolean): Unit =
    (0 until OutboundLanes).foreach { i =>
      withClue(s"ordinary lane [$i]:") {
        association.isStreamActive(Association.OrdinaryQueueIndex + i) shouldBe expected
      }
    }

  "Outbound ordinary streams with several lanes" should {

    "be stopped when idle and restarted by a message routed to a lane other than the first" in withIdleStoppedLanes {
      (echoRef, association, localProbe, _) =>
        // the first message after the stop is routed to a lane other than the first, it must restart the stream
        echoRef.tell("ping2", localProbe.ref)
        localProbe.expectMsg("ping2")
        assertOrdinaryLanesActive(association, expected = true)
    }

    "be restarted by the next message when restarting them failed" in withIdleStoppedLanes {
      (echoRef, association, localProbe, transport) =>
        transport
          .managementCommand(TestManagementCommands.FailOutboundStreamMaterializationOnce(
            TestException("simulated restart failure")))
          .futureValue

        val deadLetters = TestProbe()
        system.eventStream.subscribe(deadLetters.ref, classOf[DeadLetter])

        // The restart fails, which is logged. The message stays in the queue, so the failure is not thrown
        // to the sender, which would send the message to dead letters although it is sent by the retry.
        EventFilter.warning(pattern = ".*failed to restart.*simulated restart failure.*", occurrences = 1).intercept {
          echoRef.tell("ping2", localProbe.ref)
        }
        assertOrdinaryLanesActive(association, expected = false)
        localProbe.expectNoMessage()
        deadLetters.expectNoMessage()

        // the next message must retry the restart, and the queued message is sent first
        echoRef.tell("ping3", localProbe.ref)
        localProbe.expectMsg("ping2")
        localProbe.expectMsg("ping3")
        assertOrdinaryLanesActive(association, expected = true)
    }

    "count a message that restarts them as use of the association" in withIdleStoppedLanes {
      (echoRef, association, localProbe, transport) =>
        // The idle timer stops the streams of an association that has not been used for a while. A new
        // stream marks the association as used when its handshake stage sends the first HandshakeReq, which
        // is after the stream has become visible to the idle timer. The restart is failed here so that
        // there is no new stream, and only the message itself can mark the association as used.
        transport
          .managementCommand(TestManagementCommands.FailOutboundStreamMaterializationOnce(
            TestException("simulated restart failure")))
          .futureValue

        val beforeSend = System.nanoTime()
        EventFilter.warning(pattern = ".*failed to restart.*simulated restart failure.*", occurrences = 1).intercept {
          echoRef.tell("ping2", localProbe.ref)
        }
        (association.associationState.lastUsedTimestamp.get - beforeSend) should be >= 0L
    }
  }

  /**
   * Sends a message to a remote echo actor that is not on the first outbound lane and waits until
   * the idle ordinary lanes have been stopped.
   */
  private def withIdleStoppedLanes(test: (ActorRef, Association, TestProbe, ArteryTransport) => Any): Unit = {
    // Only the outbound streams of the system under test are to be stopped when idle. Both systems are idle
    // for the same time, so the remote system would stop its own outbound streams at about the same time
    // as the test sends the next message. A reply that the echo actor sends while that stream is stopping
    // goes to dead letters and is never received.
    val remoteSystem = newRemoteSystem(extraConfig = Some(RemoteSystemConfig))
    try {
      val remoteAddress = RARP(remoteSystem).provider.getDefaultAddress
      // the outbound lane is selected by the recipient uid, so use an echo actor that is not on the first lane
      val remoteEchoName = Iterator
        .from(0)
        .map(i => remoteSystem.actorOf(TestActors.echoActorProps, s"echo-$i"))
        .find(laneOf(_) != 0)
        .get
        .path
        .name

      val echoRef = system
        .actorSelection(RootActorPath(remoteAddress) / "user" / remoteEchoName)
        .resolveOne(remainingOrDefault)
        .futureValue
      laneOf(echoRef) should !==(0)

      val localProbe = TestProbe()
      echoRef.tell("ping", localProbe.ref)
      localProbe.expectMsg("ping")

      val transport = RARP(system).provider.transport.asInstanceOf[ArteryTransport]
      val association = transport.association(remoteAddress)
      assertOrdinaryLanesActive(association, expected = true)

      eventually {
        assertOrdinaryLanesActive(association, expected = false)
      }

      test(echoRef, association, localProbe, transport)
    } finally {
      shutdown(remoteSystem)
    }
  }
}
