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

package org.apache.pekko.remote

import java.util.concurrent.{ ConcurrentHashMap, CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger, AtomicReference }

import scala.annotation.nowarn
import scala.concurrent.{ Await, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.{
  Actor,
  ActorRef,
  Address,
  Cancellable,
  ExtendedActorSystem,
  Nobody,
  OneForOneStrategy,
  Props,
  RootActorPath,
  SupervisorStrategy,
  Terminated
}
import pekko.dispatch.sysmsg.Watch
import pekko.event.Logging
import pekko.remote.EndpointManager.{ Link, ResendState, Send }
import pekko.remote.ReliableDeliverySupervisor.AckFromReader
import pekko.remote.WireFormats.SerializedMessage
import pekko.remote.transport._
import pekko.testkit.{ EventFilter, ImplicitSender, PekkoSpec, TestActorRef, TestDuration, TestProbe }
import pekko.util.{ ByteString, OptionVal }

import com.typesafe.config.ConfigFactory

object ReliableDeliverySupervisorSpec {
  final case class TestPriorityMessage(payload: String) extends PriorityMessage

  val config = ConfigFactory.parseString("""
    pekko {
      actor.provider = remote
      actor.allow-java-serialization = on
      actor.warn-about-java-serializer-usage = off

      remote {
        artery.enabled = off
        warn-about-direct-use = off
        use-unsafe-remote-features-outside-cluster = on

        classic {
          resend-interval = 30 s
          system-message-buffer-size = 10
          system-message-ack-piggyback-timeout = 30 s

          netty.tcp {
            hostname = "localhost"
            port = 0
          }
        }
      }
    }
  """)
}

@nowarn("msg=deprecated")
class ReliableDeliverySupervisorSpec extends PekkoSpec(ReliableDeliverySupervisorSpec.config) with ImplicitSender {

  private val localAddress = Address("pekko.test", system.name, "localhost", 2551)
  private val remoteAddress = Address("pekko.test", "remote-system", "localhost", 2552)
  private val oldUid = 1
  private val newUid = 2

  "EndpointWriter" must {
    "defer TookOver until old EndpointReader stops and preserve replacement handle if old reader fails" in {
      val (_, underlyingTransport, protocolTransport) = newProtocolTransport()

      val initialHandle = newProtocolHandle(oldUid, underlyingTransport)
      val replacementHandle = newProtocolHandle(oldUid, underlyingTransport)
      val replyProbe = TestProbe()
      val parentProbe = TestProbe()
      val writer = system.actorOf(
        EndpointWriter.props(
          handleOrActive = Some(initialHandle),
          localAddress = localAddress,
          remoteAddress = remoteAddress,
          refuseUid = None,
          transport = protocolTransport,
          settings = RARP(system).provider.remoteSettings,
          codec = PekkoPduProtobufCodec,
          receiveBuffers = new ConcurrentHashMap[Link, ResendState],
          reliableDeliverySupervisor = Some(parentProbe.ref)))
      try {
        val oldListener = Await.result(initialHandle.readHandlerPromise.future, 3.seconds.dilated)
        writer ! EndpointWriter.TakeOver(replacementHandle, replyProbe.ref)
        // newProtocolHandle uses a dummy TestProbe as stateActor rather than a ProtocolStateActor, so
        // Disassociated(Unknown) is delivered explicitly here to verify TookOver waits for oldReader termination.
        replyProbe.expectNoMessage(100.millis)
        replacementHandle.readHandlerPromise.isCompleted should ===(false)

        oldListener.notify(AssociationHandle.Disassociated(AssociationHandle.Unknown))
        replyProbe.expectMsg(EndpointWriter.TookOver(writer, replacementHandle))
        Await.result(replacementHandle.readHandlerPromise.future, 3.seconds.dilated)
      } finally {
        system.stop(writer)
      }

      // Part B: if oldReader fails with ShutDownAssociation during handoff, postStop must not disassociate newHandle
      val (_, underlyingTransport2, protocolTransport2) = newProtocolTransport()
      val initialHandle2 = newProtocolHandle(oldUid, underlyingTransport2)
      val replacementUnderlying2 = TestAssociationHandle(
        localAddress.copy(protocol = "test"),
        remoteAddress.copy(protocol = "test"),
        underlyingTransport2,
        inbound = true)
      val replacementStateProbe = TestProbe()
      val replacementDisassociated = new AtomicBoolean(false)
      val replacementHandle2 = new PekkoProtocolHandle(
        localAddress,
        remoteAddress,
        Promise[AssociationHandle.HandleEventListener](),
        replacementUnderlying2,
        HandshakeInfo(remoteAddress, oldUid),
        replacementStateProbe.ref,
        PekkoPduProtobufCodec,
        RARP(system).provider.remoteSettings.ProtocolName) {
        override def disassociate(reason: String, log: pekko.event.LoggingAdapter): Unit = {
          replacementDisassociated.set(true)
          super.disassociate(reason, log)
        }
        override def disassociate(
            info: AssociationHandle.DisassociateInfo,
            log: pekko.event.LoggingAdapter): Unit = {
          replacementDisassociated.set(true)
          super.disassociate(info, log)
        }
      }
      val replyProbe2 = TestProbe()
      val watchProbe2 = TestProbe()
      val writerProps2 = EndpointWriter.props(
        handleOrActive = Some(initialHandle2),
        localAddress = localAddress,
        remoteAddress = remoteAddress,
        refuseUid = None,
        transport = protocolTransport2,
        settings = RARP(system).provider.remoteSettings,
        codec = PekkoPduProtobufCodec,
        receiveBuffers = new ConcurrentHashMap[Link, ResendState],
        reliableDeliverySupervisor = None)
      val stoppingSupervisor = system.actorOf(Props(new Actor {
        override val supervisorStrategy = OneForOneStrategy(loggingEnabled = false) {
          case _: Exception => SupervisorStrategy.Stop
        }
        private val child = context.actorOf(writerProps2, "writer")
        override def receive: Receive = {
          case "get" => sender() ! child
        }
      }))
      try {
        stoppingSupervisor.tell("get", testActor)
        val writer2 = expectMsgType[ActorRef]
        watchProbe2.watch(writer2)
        val oldListener2 = Await.result(initialHandle2.readHandlerPromise.future, 3.seconds.dilated)
        writer2 ! EndpointWriter.TakeOver(replacementHandle2, replyProbe2.ref)
        replyProbe2.expectNoMessage(100.millis)
        // Simulate queued Disassociated(Shutdown) throwing ShutDownAssociation in oldReader
        oldListener2.notify(AssociationHandle.Disassociated(AssociationHandle.Shutdown))
        watchProbe2.expectTerminated(writer2, 3.seconds)
        replyProbe2.expectNoMessage(100.millis)
        replacementStateProbe.expectNoMessage(100.millis)
        replacementDisassociated.get() should ===(false)
      } finally {
        system.stop(stoppingSupervisor)
      }
    }

    "complete TakeOver via handoff timeout independently of flush-wait-on-shutdown when handle never delivers Disassociated" in {
      // Part A: verify real EndpointWriter does not inherit a short flush-wait-on-shutdown for TakeOver handoff
      val (_, underlyingTransport1, protocolTransport1) = newProtocolTransport()
      val fastFlushWaitSettings = new RemoteSettings(
        ConfigFactory
          .parseString("pekko.remote.classic.flush-wait-on-shutdown = 50 ms")
          .withFallback(system.settings.config))
      val initialHandle1 = newProtocolHandle(oldUid, underlyingTransport1)
      val replacementHandle1 = newProtocolHandle(oldUid, underlyingTransport1)
      val replyProbe1 = TestProbe()
      val realWriter = system.actorOf(
        EndpointWriter.props(
          handleOrActive = Some(initialHandle1),
          localAddress = localAddress,
          remoteAddress = remoteAddress,
          refuseUid = None,
          transport = protocolTransport1,
          settings = fastFlushWaitSettings,
          codec = PekkoPduProtobufCodec,
          receiveBuffers = new ConcurrentHashMap[Link, ResendState],
          reliableDeliverySupervisor = None))
      try {
        val oldListener1 = Await.result(initialHandle1.readHandlerPromise.future, 3.seconds.dilated)
        realWriter ! EndpointWriter.TakeOver(replacementHandle1, replyProbe1.ref)
        // Must not prematurely time out at flush-wait-on-shutdown (50 ms)
        replyProbe1.expectNoMessage(200.millis)
        oldListener1.notify(AssociationHandle.Disassociated(AssociationHandle.Unknown))
        replyProbe1.expectMsg(3.seconds, EndpointWriter.TookOver(realWriter, replacementHandle1))
      } finally {
        system.stop(realWriter)
      }

      // Part B: verify HandoffTimeout sends Disassociated(Unknown) to oldReader and completes TakeOver
      val (_, underlyingTransport2, protocolTransport2) = newProtocolTransport()
      val initialHandle2 = newProtocolHandle(oldUid, underlyingTransport2)
      val replacementHandle2 = newProtocolHandle(oldUid, underlyingTransport2)
      val replyProbe2 = TestProbe()
      val writer = system.actorOf(
        endpointWriterPropsWithHandoffTimeout(
          timeout = 150.millis,
          handleOrActive = Some(initialHandle2),
          transport = protocolTransport2))
      try {
        Await.result(initialHandle2.readHandlerPromise.future, 3.seconds.dilated)
        // Do NOT call oldListener.notify(Disassociated): verify HandoffTimeout drives reader stop and TakeOver.
        EventFilter.warning(start = "Timed out waiting", occurrences = 1).intercept {
          writer ! EndpointWriter.TakeOver(replacementHandle2, replyProbe2.ref)
          replyProbe2.expectMsg(3.seconds, EndpointWriter.TookOver(writer, replacementHandle2))
        }
        Await.result(replacementHandle2.readHandlerPromise.future, 3.seconds.dilated)
      } finally {
        system.stop(writer)
      }
    }

    "drain queued inbound payloads on old EndpointReader when handoff timeout expires before backlog finishes" in {
      def verifyBacklogDrain(notifyTransportDisassociated: Boolean): Unit = {
        val (_, underlyingTransport, protocolTransport) = newProtocolTransport()
        val firstDecodeStarted = new CountDownLatch(1)
        val releaseBacklog = new CountDownLatch(1)
        val blockingCodec = firstDecodeBlockingCodec(firstDecodeStarted, releaseBacklog)
        val recipientProbe = TestProbe()
        val warningProbe = TestProbe()
        val replyProbe = TestProbe()

        val initialHandle = newProtocolHandle(oldUid, underlyingTransport)
        val replacementHandle = newProtocolHandle(oldUid, underlyingTransport)
        val writer = system.actorOf(
          endpointWriterPropsWithHandoffTimeout(
            timeout = 50.millis,
            handleOrActive = Some(initialHandle),
            transport = protocolTransport,
            codec = blockingCodec))
        system.eventStream.subscribe(warningProbe.ref, classOf[Logging.Warning])
        try {
          val oldListener = Await.result(initialHandle.readHandlerPromise.future, 3.seconds.dilated)
          val totalMessages = 200
          val extSystem = system.asInstanceOf[ExtendedActorSystem]
          val payloads = (1 to totalMessages).map { i =>
            val serialized = MessageSerializer.serialize(extSystem, s"backlog-$i")
            PekkoPduProtobufCodec.constructMessage(
              localAddress = localAddress,
              recipient = recipientProbe.ref,
              serializedMessage = serialized,
              senderOption = OptionVal.None)
          }

          payloads.foreach(p => oldListener.notify(AssociationHandle.InboundPayload(p)))
          firstDecodeStarted.await(3.seconds.dilated.toMillis, TimeUnit.MILLISECONDS) should ===(true)

          EventFilter.warning(start = "Timed out waiting", occurrences = 1).intercept {
            writer ! EndpointWriter.TakeOver(replacementHandle, replyProbe.ref)
            if (notifyTransportDisassociated)
              oldListener.notify(AssociationHandle.Disassociated(AssociationHandle.Unknown))

            warningProbe.fishForMessage(3.seconds) {
              case w: Logging.Warning => w.message.toString.startsWith("Timed out waiting")
              case _                  => false
            }
            // Old reader is still blocked on payload #1; TakeOver must not complete prematurely.
            replyProbe.expectNoMessage(50.millis)

            releaseBacklog.countDown()

            val received = (1 to totalMessages).map(_ => recipientProbe.expectMsgType[String](3.seconds))
            received should ===((1 to totalMessages).map(i => s"backlog-$i"))
            replyProbe.expectMsg(3.seconds, EndpointWriter.TookOver(writer, replacementHandle))
          }
          Await.result(replacementHandle.readHandlerPromise.future, 3.seconds.dilated)
        } finally {
          releaseBacklog.countDown()
          system.eventStream.unsubscribe(warningProbe.ref)
          system.stop(writer)
        }
      }

      // Case 1: transport never delivers Disassociated; HandoffTimeout's own Disassociated(Unknown) lands behind backlog.
      verifyBacklogDrain(notifyTransportDisassociated = false)
      // Case 2: transport queues Disassociated(Unknown) behind backlog and timeout fires before backlog finishes.
      verifyBacklogDrain(notifyTransportDisassociated = true)
    }

    "disassociate pending replacement handle and stop immediately when FlushAndStop arrives during handoff" in {
      val (_, underlyingTransport, protocolTransport) = newProtocolTransport()
      val initialHandle = newProtocolHandle(oldUid, underlyingTransport)
      val replacementStateProbe = TestProbe()
      val replacementHandle = newProtocolHandle(oldUid, underlyingTransport, replacementStateProbe.ref)
      val replyProbe = TestProbe()
      val watchProbe = TestProbe()
      val writer = system.actorOf(
        EndpointWriter.props(
          handleOrActive = Some(initialHandle),
          localAddress = localAddress,
          remoteAddress = remoteAddress,
          refuseUid = None,
          transport = protocolTransport,
          settings = RARP(system).provider.remoteSettings,
          codec = PekkoPduProtobufCodec,
          receiveBuffers = new ConcurrentHashMap[Link, ResendState],
          reliableDeliverySupervisor = None))
      watchProbe.watch(writer)
      try {
        Await.result(initialHandle.readHandlerPromise.future, 3.seconds.dilated)
        writer ! EndpointWriter.TakeOver(replacementHandle, replyProbe.ref)
        writer ! EndpointWriter.FlushAndStop

        replacementStateProbe.expectMsg(
          3.seconds,
          ActorTransportAdapter.DisassociateUnderlying(AssociationHandle.Shutdown))
        watchProbe.expectTerminated(writer, 3.seconds)
        replyProbe.expectNoMessage(100.millis)
      } finally {
        system.stop(writer)
      }
    }

    "preserve the original handoff timer across repeated TakeOver messages and disassociate superseded handles" in {
      val (_, underlyingTransport, protocolTransport) = newProtocolTransport()
      val firstDecodeStarted = new CountDownLatch(1)
      val releaseBacklog = new CountDownLatch(1)
      val blockingCodec = firstDecodeBlockingCodec(firstDecodeStarted, releaseBacklog)
      val recipientProbe = TestProbe()
      val warningProbe = TestProbe()
      val replyProbe = TestProbe()

      val fastFlushWaitSettings = new RemoteSettings(
        ConfigFactory
          .parseString("pekko.remote.classic.flush-wait-on-shutdown = 50 ms")
          .withFallback(system.settings.config))
      val scheduledCount = new AtomicInteger(0)
      val scheduledDelay = new AtomicReference[FiniteDuration]()
      val firstTimerAction = new AtomicReference[Runnable]()
      val firstTimerScheduled = new CountDownLatch(1)
      val firstTimerCancelled = new AtomicBoolean(false)
      val forceTimerCancelled = new AtomicBoolean(false)

      val initialHandle = newProtocolHandle(oldUid, underlyingTransport)
      val stateProbe1 = TestProbe()
      val replacementHandle1 = newProtocolHandle(oldUid, underlyingTransport, stateProbe1.ref)
      val stateProbe2 = TestProbe()
      val replacementHandle2 = newProtocolHandle(oldUid, underlyingTransport, stateProbe2.ref)
      val replacementHandle3 = newProtocolHandle(oldUid, underlyingTransport)

      val writer = system.actorOf(
        Props(
          new EndpointWriter(
            handleOrActive = Some(initialHandle),
            localAddress = localAddress,
            remoteAddress = remoteAddress,
            refuseUid = None,
            transport = protocolTransport,
            settings = fastFlushWaitSettings,
            codec = blockingCodec,
            receiveBuffers = new ConcurrentHashMap[Link, ResendState],
            reliableDeliverySupervisor = None) {
            override def scheduleHandoffTimeout(delay: FiniteDuration, runnable: Runnable): Cancellable = {
              val n = scheduledCount.incrementAndGet()
              if (n == 1) {
                scheduledDelay.set(delay)
                firstTimerAction.set(runnable)
                firstTimerScheduled.countDown()
                new Cancellable {
                  override def cancel(): Boolean = firstTimerCancelled.compareAndSet(false, true)
                  override def isCancelled: Boolean = firstTimerCancelled.get()
                }
              } else {
                new Cancellable {
                  override def cancel(): Boolean = forceTimerCancelled.compareAndSet(false, true)
                  override def isCancelled: Boolean = forceTimerCancelled.get()
                }
              }
            }
          }))
      system.eventStream.subscribe(warningProbe.ref, classOf[Logging.Warning])
      try {
        val oldListener = Await.result(initialHandle.readHandlerPromise.future, 3.seconds.dilated)
        val extSystem = system.asInstanceOf[ExtendedActorSystem]
        val payload = PekkoPduProtobufCodec.constructMessage(
          localAddress = localAddress,
          recipient = recipientProbe.ref,
          serializedMessage = MessageSerializer.serialize(extSystem, "hold-1"),
          senderOption = OptionVal.None)
        oldListener.notify(AssociationHandle.InboundPayload(payload))
        firstDecodeStarted.await(3.seconds.dilated.toMillis, TimeUnit.MILLISECONDS) should ===(true)

        EventFilter.warning(start = "Timed out waiting", occurrences = 1).intercept {
          writer ! EndpointWriter.TakeOver(replacementHandle1, replyProbe.ref)
          firstTimerScheduled.await(3.seconds.dilated.toMillis, TimeUnit.MILLISECONDS) should ===(true)
          scheduledCount.get() should ===(1)
          // Verify un-overridden handoffTimeout uses DefaultHandoffTimeout (2 s), not flush-wait-on-shutdown (50 ms).
          scheduledDelay.get() should ===(EndpointWriter.DefaultHandoffTimeout)
          firstTimerCancelled.get() should ===(false)

          // Second TakeOver before timeout fires must keep the original timer and disassociate handle #1.
          writer ! EndpointWriter.TakeOver(replacementHandle2, replyProbe.ref)
          stateProbe1.expectMsg(
            3.seconds,
            ActorTransportAdapter.DisassociateUnderlying(AssociationHandle.Unknown))
          scheduledCount.get() should ===(1)
          firstTimerCancelled.get() should ===(false)

          // Deterministically trigger the original handoff timer; barrier probe completes via TestProbe and nudges reader.
          firstTimerAction.get().run()
          warningProbe.fishForMessage(3.seconds) {
            case w: Logging.Warning => w.message.toString.startsWith("Timed out waiting")
            case _                  => false
          }
          forceTimerCancelled.get() should ===(true)
          val countAfterTimeout = scheduledCount.get()

          // Third TakeOver after timeout already nudged oldReader must not arm another timer and must disassociate handle #2.
          writer ! EndpointWriter.TakeOver(replacementHandle3, replyProbe.ref)
          stateProbe2.expectMsg(
            3.seconds,
            ActorTransportAdapter.DisassociateUnderlying(AssociationHandle.Unknown))
          scheduledCount.get() should ===(countAfterTimeout)

          releaseBacklog.countDown()
          recipientProbe.expectMsg(3.seconds, "hold-1")
          replyProbe.expectMsg(3.seconds, EndpointWriter.TookOver(writer, replacementHandle3))
        }
        Await.result(replacementHandle3.readHandlerPromise.future, 3.seconds.dilated)
      } finally {
        releaseBacklog.countDown()
        system.eventStream.unsubscribe(warningProbe.ref)
        system.stop(writer)
      }
    }

    "wait for delayed stateActor to forward queued payloads before nudging old EndpointReader on handoff timeout" in {
      val (_, underlyingTransport, protocolTransport) = newProtocolTransport()
      val recipientProbe = TestProbe()
      val replyProbe = TestProbe()
      val stateActorBlocked = new CountDownLatch(1)
      val releaseStateActor = new CountDownLatch(1)
      val oldListenerRef = new AtomicReference[AssociationHandle.HandleEventListener]()
      val extSystem = system.asInstanceOf[ExtendedActorSystem]
      val delayedPayload = PekkoPduProtobufCodec.constructMessage(
        localAddress = localAddress,
        recipient = recipientProbe.ref,
        serializedMessage = MessageSerializer.serialize(extSystem, "from-delayed-state-actor"),
        senderOption = OptionVal.None)

      val delayedStateActor = system.actorOf(Props(new Actor {
        override def receive: Receive = {
          case "hold" =>
            stateActorBlocked.countDown()
            releaseStateActor.await(10.seconds.dilated.toMillis, TimeUnit.MILLISECONDS)
            oldListenerRef.get().notify(AssociationHandle.InboundPayload(delayedPayload))
          case ActorTransportAdapter.DisassociateUnderlying(info) =>
            oldListenerRef.get().notify(AssociationHandle.Disassociated(info))
            context.stop(self)
        }
      }))

      val initialHandle = newProtocolHandle(oldUid, underlyingTransport, delayedStateActor)
      val replacementHandle = newProtocolHandle(oldUid, underlyingTransport)
      val firstTimerAction = new AtomicReference[Runnable]()
      val firstTimerScheduled = new CountDownLatch(1)
      val forceTimerScheduled = new CountDownLatch(1)
      val forceTimerCancelled = new AtomicBoolean(false)
      val scheduledCount = new AtomicInteger(0)

      val writer = system.actorOf(
        Props(
          new EndpointWriter(
            handleOrActive = Some(initialHandle),
            localAddress = localAddress,
            remoteAddress = remoteAddress,
            refuseUid = None,
            transport = protocolTransport,
            settings = RARP(system).provider.remoteSettings,
            codec = PekkoPduProtobufCodec,
            receiveBuffers = new ConcurrentHashMap[Link, ResendState],
            reliableDeliverySupervisor = None) {
            override def scheduleHandoffTimeout(delay: FiniteDuration, runnable: Runnable): Cancellable = {
              val n = scheduledCount.incrementAndGet()
              if (n == 1) {
                firstTimerAction.set(runnable)
                firstTimerScheduled.countDown()
                Cancellable.alreadyCancelled
              } else {
                forceTimerScheduled.countDown()
                new Cancellable {
                  override def cancel(): Boolean = forceTimerCancelled.compareAndSet(false, true)
                  override def isCancelled: Boolean = forceTimerCancelled.get()
                }
              }
            }
          }))
      try {
        oldListenerRef.set(Await.result(initialHandle.readHandlerPromise.future, 3.seconds.dilated))
        delayedStateActor ! "hold"
        stateActorBlocked.await(3.seconds.dilated.toMillis, TimeUnit.MILLISECONDS) should ===(true)

        writer ! EndpointWriter.TakeOver(replacementHandle, replyProbe.ref)
        firstTimerScheduled.await(3.seconds.dilated.toMillis, TimeUnit.MILLISECONDS) should ===(true)

        // Fire HandoffTimeout while delayedStateActor still holds an unforwarded payload ahead of DisassociateUnderlying.
        firstTimerAction.get().run()
        forceTimerScheduled.await(3.seconds.dilated.toMillis, TimeUnit.MILLISECONDS) should ===(true)
        // oldReader must NOT have been stopped yet while Identify waits behind delayedStateActor's mailbox.
        replyProbe.expectNoMessage(50.millis)

        releaseStateActor.countDown()
        recipientProbe.expectMsg(3.seconds, "from-delayed-state-actor")
        replyProbe.expectMsg(3.seconds, EndpointWriter.TookOver(writer, replacementHandle))
        forceTimerCancelled.get() should ===(true)
        Await.result(replacementHandle.readHandlerPromise.future, 3.seconds.dilated)
      } finally {
        releaseStateActor.countDown()
        system.stop(delayedStateActor)
        system.stop(writer)
      }
    }

    "complete TakeOver via bounded force timeout when stateActor is completely unresponsive" in {
      val (_, underlyingTransport, protocolTransport) = newProtocolTransport()
      val replyProbe = TestProbe()
      val frozenStarted = new CountDownLatch(1)
      val releaseFrozen = new CountDownLatch(1)
      val frozenStateActor = system.actorOf(Props(new Actor {
        override def receive: Receive = {
          case "freeze" =>
            frozenStarted.countDown()
            releaseFrozen.await(10.seconds.dilated.toMillis, TimeUnit.MILLISECONDS)
          case _ =>
        }
      }))

      val initialHandle = newProtocolHandle(oldUid, underlyingTransport, frozenStateActor)
      val replacementHandle = newProtocolHandle(oldUid, underlyingTransport)
      val writer = system.actorOf(
        endpointWriterPropsWithHandoffTimeout(
          timeout = 80.millis,
          handleOrActive = Some(initialHandle),
          transport = protocolTransport))
      try {
        Await.result(initialHandle.readHandlerPromise.future, 3.seconds.dilated)
        frozenStateActor ! "freeze"
        frozenStarted.await(3.seconds.dilated.toMillis, TimeUnit.MILLISECONDS) should ===(true)

        // frozenStateActor cannot reply to DisassociateUnderlying or Identify; HandoffForceTimeout (2 * 80 ms) must still complete TakeOver.
        EventFilter.warning(start = "Timed out waiting [160 ms]", occurrences = 1).intercept {
          writer ! EndpointWriter.TakeOver(replacementHandle, replyProbe.ref)
          replyProbe.expectMsg(3.seconds, EndpointWriter.TookOver(writer, replacementHandle))
        }
        Await.result(replacementHandle.readHandlerPromise.future, 3.seconds.dilated)
      } finally {
        releaseFrozen.countDown()
        system.stop(frozenStateActor)
        system.stop(writer)
      }
    }

    "reject TakeOver without leaving initializing state when no EndpointReader is active" in {
      val registry = new TestTransport.AssociationRegistry
      val underlyingTransport =
        new TestTransport(localAddress.copy(protocol = "test"), registry, schemeIdentifier = "test")
      underlyingTransport.writeBehavior.pushConstant(true)
      val associatePromise = Promise[PekkoProtocolHandle]()
      val protocolTransport = new PekkoProtocolTransport(
        underlyingTransport,
        system,
        new PekkoProtocolSettings(system.settings.config),
        PekkoPduProtobufCodec) {
        override def associate(remoteAddress: Address, refuseUid: Option[Int])
            : scala.concurrent.Future[PekkoProtocolHandle] =
          associatePromise.future
      }

      val parentProbe = TestProbe()
      val replyProbe = TestProbe()
      val unexpectedStateProbe = TestProbe()
      val unexpectedHandle = newProtocolHandle(oldUid, underlyingTransport, unexpectedStateProbe.ref)
      val outboundHandle = newProtocolHandle(oldUid, underlyingTransport)

      val writer = TestActorRef[EndpointWriter](
        EndpointWriter.props(
          handleOrActive = None,
          localAddress = localAddress,
          remoteAddress = remoteAddress,
          refuseUid = None,
          transport = protocolTransport,
          settings = RARP(system).provider.remoteSettings,
          codec = PekkoPduProtobufCodec,
          receiveBuffers = new ConcurrentHashMap[Link, ResendState],
          reliableDeliverySupervisor = Some(parentProbe.ref)),
        parentProbe.ref)
      try {
        writer ! EndpointWriter.TakeOver(unexpectedHandle, replyProbe.ref)
        unexpectedStateProbe.expectMsg(
          3.seconds,
          ActorTransportAdapter.DisassociateUnderlying(AssociationHandle.Unknown))
        replyProbe.expectNoMessage(100.millis)

        associatePromise.success(outboundHandle)
        parentProbe.expectMsg(3.seconds, ReliableDeliverySupervisor.GotUid(oldUid, remoteAddress))
        Await.result(outboundHandle.readHandlerPromise.future, 3.seconds.dilated)
      } finally {
        system.stop(writer)
      }
    }
  }

  "ReliableDeliverySupervisor" must {
    "ignore ACKs from stale EndpointReader UIDs after a new UID is confirmed" in {
      val parentProbe = TestProbe()
      val supervisor = newSupervisor(initialUid = oldUid, parentProbe.ref)
      val underlying = supervisor.underlyingActor

      supervisor ! ReliableDeliverySupervisor.GotUid(newUid, remoteAddress)
      parentProbe.expectMsg(ReliableDeliverySupervisor.GotUid(newUid, remoteAddress))
      underlying.resendBuffer = bufferWith(0L, 1L)

      supervisor ! AckFromReader(oldUid, Ack(SeqNo(0)))

      underlying.resendBuffer.nonAcked.map(_.seq) should ===(Vector(SeqNo(0), SeqNo(1)))

      supervisor ! Ack(SeqNo(0))

      underlying.resendBuffer.nonAcked.map(_.seq) should ===(Vector(SeqNo(0), SeqNo(1)))

      supervisor ! AckFromReader(newUid, Ack(SeqNo(0)))

      underlying.resendBuffer.nonAcked.map(_.seq) should ===(Vector(SeqNo(1)))
      underlying.resendBuffer = new AckedSendBuffer[Send](0)
    }

    "recreate the writer when resuming reading while idle" in {
      val parentProbe = TestProbe()
      val supervisor = newSupervisor(initialUid = oldUid, parentProbe.ref)
      val oldWriter = supervisor.underlyingActor.writer
      val writerProbe = TestProbe()

      writerProbe.watch(oldWriter)
      supervisor.unwatch(oldWriter)
      system.stop(oldWriter)
      writerProbe.expectTerminated(oldWriter)

      supervisor.receive(Terminated(oldWriter)(existenceConfirmed = true, addressTerminated = false))
      parentProbe.expectMsg(EndpointWriter.StoppedReading(supervisor))
      supervisor.underlyingActor.currentHandle = Some(newProtocolHandle(oldUid))

      supervisor.receive(EndpointWriter.ResumeReading)

      supervisor.underlyingActor.writer should not be oldWriter
      expectActive(supervisor)
    }

    "recreate the writer when resuming reading while gated" in {
      val parentProbe = TestProbe()
      val supervisor = newSupervisor(initialUid = oldUid, parentProbe.ref)
      val underlying = supervisor.underlyingActor
      val oldWriter = supervisor.underlyingActor.writer
      val writerProbe = TestProbe()

      writerProbe.watch(oldWriter)
      supervisor.unwatch(oldWriter)
      system.stop(oldWriter)
      writerProbe.expectTerminated(oldWriter)
      underlying.currentHandle = Some(newProtocolHandle(oldUid))
      underlying.context.become(underlying.gated(writerTerminated = true, earlyUngateRequested = false))

      supervisor.receive(EndpointWriter.ResumeReading)

      supervisor.underlyingActor.writer should not be oldWriter
      expectActive(supervisor)
    }

    "forward resume reading while gated before the writer terminates" in {
      val parentProbe = TestProbe()
      val supervisor = newSupervisor(initialUid = oldUid, parentProbe.ref)
      val underlying = supervisor.underlyingActor
      val writerProbe = TestProbe()

      underlying.writer = writerProbe.ref
      underlying.context.become(underlying.gated(writerTerminated = false, earlyUngateRequested = false))

      supervisor.receive(EndpointWriter.ResumeReading)

      writerProbe.expectMsg(EndpointWriter.ResumeReading)
    }

    "reconnect without discarding buffered system messages" in {
      val parentProbe = TestProbe()
      val supervisor = newSupervisor(initialUid = oldUid, parentProbe.ref)
      val underlying = supervisor.underlyingActor
      val oldWriter = underlying.writer
      val writerProbe = TestProbe()
      val supervisorProbe = TestProbe()

      underlying.resendBuffer = bufferWith(0L, 1L)
      underlying.seqCounter = 2L
      writerProbe.watch(oldWriter)
      supervisorProbe.watch(supervisor)
      supervisor.unwatch(oldWriter)

      supervisor.receive(ReliableDeliverySupervisor.Reconnect)
      writerProbe.expectTerminated(oldWriter)
      underlying.currentHandle shouldBe None
      underlying.uidConfirmed shouldBe false
      underlying.resendBuffer.nonAcked.map(_.seq) should ===(Vector(SeqNo(0), SeqNo(1)))
      underlying.seqCounter should ===(2L)

      underlying.writer = writerProbe.ref
      underlying.context.become(underlying.receive)
      val systemSend = Send(Watch(remoteRef, remoteRef), OptionVal.None, remoteRef, seqOpt = None)
      supervisor.receive(systemSend)

      writerProbe.expectNoMessage(100.millis)
      underlying.resendBuffer.nonAcked.map(_.seq) should ===(Vector(SeqNo(0), SeqNo(1), SeqNo(2)))
      underlying.seqCounter should ===(3L)

      supervisor.receive(ReliableDeliverySupervisor.GotUid(oldUid, remoteAddress))
      parentProbe.expectMsg(ReliableDeliverySupervisor.GotUid(oldUid, remoteAddress))
      writerProbe.expectMsg(send(0L))
      writerProbe.expectMsg(send(1L))
      writerProbe.expectMsg(systemSend.copy(seqOpt = Some(SeqNo(2L))))
      underlying.uidConfirmed shouldBe true

      underlying.resendBuffer = new AckedSendBuffer[Send](0)
      supervisorProbe.expectNoMessage(100.millis)
    }

    "flush buffered priority messages when EndpointWriter finishes handshake without ordinary messages" in {
      val registry = new TestTransport.AssociationRegistry
      val underlyingTransport =
        new TestTransport(localAddress.copy(protocol = "test"), registry, schemeIdentifier = "test")
      underlyingTransport.writeBehavior.pushConstant(true)
      // Hold associate so EndpointWriter stays in initializing while the priority message is enqueued.
      val associatePromise = Promise[PekkoProtocolHandle]()
      val protocolTransport = new PekkoProtocolTransport(
        underlyingTransport,
        system,
        new PekkoProtocolSettings(system.settings.config),
        PekkoPduProtobufCodec) {
        override def associate(remoteAddress: Address, refuseUid: Option[Int])
            : scala.concurrent.Future[PekkoProtocolHandle] =
          associatePromise.future
      }

      val parentProbe = TestProbe()
      val writer = TestActorRef[EndpointWriter](
        EndpointWriter.props(
          handleOrActive = None,
          localAddress = localAddress,
          remoteAddress = remoteAddress,
          refuseUid = None,
          transport = protocolTransport,
          settings = RARP(system).provider.remoteSettings,
          codec = PekkoPduProtobufCodec,
          receiveBuffers = new ConcurrentHashMap[Link, ResendState],
          reliableDeliverySupervisor = Some(parentProbe.ref)),
        parentProbe.ref)

      try {
        val prioSend = Send(
          message = ReliableDeliverySupervisorSpec.TestPriorityMessage("hb-1"),
          senderOption = OptionVal.None,
          recipient = remoteRef,
          seqOpt = None)
        writer.receive(prioSend)
        writer.underlyingActor.buffer.isEmpty should ===(true)
        writer.underlyingActor.prioBuffer.size should ===(1)

        val handle = newProtocolHandle(oldUid, underlyingTransport)
        writer.receive(EndpointWriter.Handle(handle))
        parentProbe.expectMsg(ReliableDeliverySupervisor.GotUid(oldUid, remoteAddress))

        awaitCond(
          registry.logSnapshot.exists {
            case TestTransport.WriteAttempt(_, _, _) => true
            case _                                   => false
          },
          max = 3.seconds)
        writer.underlyingActor.prioBuffer.isEmpty should ===(true)
      } finally {
        system.stop(writer)
      }
    }

    "preserve StopReading and ResumeReading FIFO order when buffered in EndpointWriter" in {
      val registry = new TestTransport.AssociationRegistry
      val underlyingTransport =
        new TestTransport(localAddress.copy(protocol = "test"), registry, schemeIdentifier = "test")
      underlyingTransport.writeBehavior.pushConstant(true)
      val associatePromise = Promise[PekkoProtocolHandle]()
      val protocolTransport = new PekkoProtocolTransport(
        underlyingTransport,
        system,
        new PekkoProtocolSettings(system.settings.config),
        PekkoPduProtobufCodec) {
        override def associate(remoteAddress: Address, refuseUid: Option[Int])
            : scala.concurrent.Future[PekkoProtocolHandle] =
          associatePromise.future
      }

      val parentProbe = TestProbe()
      val replyProbe = TestProbe()
      val echoProbe = TestProbe()
      val echoActor = system.actorOf(
        pekko.actor.Props(new pekko.actor.Actor {
          override def receive: Receive = {
            case msg => echoProbe.ref ! msg
          }
        }),
        "buffered-handoff-receiver")

      val writer = TestActorRef[EndpointWriter](
        EndpointWriter.props(
          handleOrActive = None,
          localAddress = localAddress,
          remoteAddress = remoteAddress,
          refuseUid = None,
          transport = protocolTransport,
          settings = RARP(system).provider.remoteSettings,
          codec = PekkoPduProtobufCodec,
          receiveBuffers = new ConcurrentHashMap[Link, ResendState],
          reliableDeliverySupervisor = Some(parentProbe.ref)),
        parentProbe.ref)

      try {
        // StopReading followed by ResumeReading while reader is still None (initializing)
        writer ! EndpointWriter.StopReading(writer, replyProbe.ref)
        writer ! EndpointWriter.ResumeReading
        writer.underlyingActor.buffer.size should ===(2)

        val handle = newProtocolHandle(oldUid, underlyingTransport)
        writer ! EndpointWriter.Handle(handle)
        parentProbe.expectMsg(ReliableDeliverySupervisor.GotUid(oldUid, remoteAddress))
        replyProbe.expectMsg(EndpointWriter.StoppedReading(writer))
        writer.underlyingActor.buffer.isEmpty should ===(true)

        val listener = Await.result(handle.readHandlerPromise.future, 3.seconds)
        val serialized = MessageSerializer.serialize(system.asInstanceOf[pekko.actor.ExtendedActorSystem], "resumed-ok")
        val pdu = PekkoPduProtobufCodec.constructMessage(
          echoActor.path.address,
          echoActor,
          serialized,
          OptionVal.None)
        listener.notify(AssociationHandle.InboundPayload(pdu))
        echoProbe.expectMsg("resumed-ok")
      } finally {
        val stopProbe = TestProbe()
        stopProbe.watch(writer)
        system.stop(writer)
        stopProbe.expectTerminated(writer)
        system.stop(echoActor)
      }
    }

    "not let ResumeReading overtake buffered StopReading behind backpressured sends in EndpointWriter" in {
      val registry = new TestTransport.AssociationRegistry
      val underlyingTransport =
        new TestTransport(localAddress.copy(protocol = "test"), registry, schemeIdentifier = "test")
      // Initially backpressure outbound writes so buffer cannot drain on Handle arrival
      underlyingTransport.writeBehavior.pushConstant(false)
      val associatePromise = Promise[PekkoProtocolHandle]()
      val protocolTransport = new PekkoProtocolTransport(
        underlyingTransport,
        system,
        new PekkoProtocolSettings(system.settings.config),
        PekkoPduProtobufCodec) {
        override def associate(remoteAddress: Address, refuseUid: Option[Int])
            : scala.concurrent.Future[PekkoProtocolHandle] =
          associatePromise.future
      }

      val parentProbe = TestProbe()
      val replyProbe = TestProbe()
      val echoProbe = TestProbe()
      val echoActor = system.actorOf(
        pekko.actor.Props(new pekko.actor.Actor {
          override def receive: Receive = {
            case msg => echoProbe.ref ! msg
          }
        }),
        "backpressured-handoff-receiver")

      val writer = TestActorRef[EndpointWriter](
        EndpointWriter.props(
          handleOrActive = None,
          localAddress = localAddress,
          remoteAddress = remoteAddress,
          refuseUid = None,
          transport = protocolTransport,
          settings = RARP(system).provider.remoteSettings,
          codec = PekkoPduProtobufCodec,
          receiveBuffers = new ConcurrentHashMap[Link, ResendState],
          reliableDeliverySupervisor = Some(parentProbe.ref)),
        parentProbe.ref)

      try {
        writer ! send(0L)
        writer ! EndpointWriter.StopReading(writer, replyProbe.ref)
        writer.underlyingActor.buffer.size should ===(2)

        val handle = newProtocolHandle(oldUid, underlyingTransport)
        writer ! EndpointWriter.Handle(handle)
        parentProbe.expectMsg(ReliableDeliverySupervisor.GotUid(oldUid, remoteAddress))
        // reader is now defined, but send(0L) backpressured so StopReading is still queued in buffer
        writer.underlyingActor.reader.isDefined should ===(true)
        replyProbe.expectNoMessage(50.millis)

        // ResumeReading arriving in buffering must queue behind StopReading rather than overtaking it
        writer ! EndpointWriter.ResumeReading
        writer.underlyingActor.buffer.size should ===(3)

        // Release backpressure without popping to defaultWrite and wait for the scheduled BackoffTimer to drain
        underlyingTransport.writeBehavior.pushConstant(true)
        replyProbe.expectMsg(EndpointWriter.StoppedReading(writer))
        awaitAssert({
            // Sending through the mailbox synchronizes with the scheduled BackoffTimer draining buffer
            writer ! EndpointWriter.BackoffTimer
            writer.underlyingActor.buffer.isEmpty should ===(true)
          }, 3.seconds)

        val listener = Await.result(handle.readHandlerPromise.future, 3.seconds)
        val serialized =
          MessageSerializer.serialize(system.asInstanceOf[pekko.actor.ExtendedActorSystem], "resumed-after-backoff")
        val pdu = PekkoPduProtobufCodec.constructMessage(
          echoActor.path.address,
          echoActor,
          serialized,
          OptionVal.None)
        listener.notify(AssociationHandle.InboundPayload(pdu))
        echoProbe.expectMsg("resumed-after-backoff")
      } finally {
        val stopProbe = TestProbe()
        stopProbe.watch(writer)
        system.stop(writer)
        stopProbe.expectTerminated(writer)
        system.stop(echoActor)
      }
    }

    "not emit duplicate or dead-letter StoppedReading while gated" in {
      val parentProbe = TestProbe()
      val supervisor = newSupervisor(initialUid = oldUid, parentProbe.ref)
      val underlying = supervisor.underlyingActor
      underlying.context.become(underlying.gated(writerTerminated = true, earlyUngateRequested = false))

      val replyProbe = TestProbe()
      val deadLetterProbe = TestProbe()
      system.eventStream.subscribe(deadLetterProbe.ref, classOf[pekko.actor.DeadLetter])
      try {
        supervisor.tell(EndpointWriter.StopReading(supervisor, replyProbe.ref), replyProbe.ref)
        replyProbe.expectMsg(EndpointWriter.StoppedReading(supervisor))
        replyProbe.expectNoMessage(100.millis)

        supervisor.tell(EndpointWriter.StopReading(supervisor, replyProbe.ref), ActorRef.noSender)
        replyProbe.expectMsg(EndpointWriter.StoppedReading(supervisor))
        deadLetterProbe.expectNoMessage(100.millis)
      } finally {
        system.eventStream.unsubscribe(deadLetterProbe.ref)
      }
    }

    "recreate the writer after Terminated when ResumeReading arrived while gated before writer termination" in {
      val parentProbe = TestProbe()
      val supervisor = newSupervisor(initialUid = oldUid, parentProbe.ref)
      val underlying = supervisor.underlyingActor
      val oldWriter = underlying.writer
      val writerProbe = TestProbe()

      writerProbe.watch(oldWriter)
      supervisor.unwatch(oldWriter)
      system.stop(oldWriter)
      writerProbe.expectTerminated(oldWriter)

      underlying.currentHandle = Some(newProtocolHandle(oldUid))
      underlying.context.become(underlying.gated(writerTerminated = false, earlyUngateRequested = false))

      // ResumeReading arrives before Terminated(oldWriter) with an empty resendBuffer
      supervisor.receive(EndpointWriter.ResumeReading)
      supervisor.receive(Terminated(oldWriter)(existenceConfirmed = true, addressTerminated = false))

      awaitAssert({
          underlying.writer should not be oldWriter
          expectActive(supervisor)
        }, 3.seconds)
    }

    "not recreate the writer on Ungate when Reconnect cancels a pending ResumeReading while gated" in {
      val parentProbe = TestProbe()
      val supervisor = newSupervisor(initialUid = oldUid, parentProbe.ref)
      try {
        val underlying = supervisor.underlyingActor
        val oldWriter = underlying.writer
        val writerProbe = TestProbe()

        writerProbe.watch(oldWriter)
        supervisor.unwatch(oldWriter)
        system.stop(oldWriter)
        writerProbe.expectTerminated(oldWriter)

        underlying.currentHandle = Some(newProtocolHandle(oldUid))
        underlying.context.become(
          underlying.gated(writerTerminated = true, earlyUngateRequested = true, resumeReadingRequested = true))

        supervisor.receive(ReliableDeliverySupervisor.Reconnect)

        val idleProbe = TestProbe()
        supervisor.tell(ReliableDeliverySupervisor.IsIdle, idleProbe.ref)
        idleProbe.expectMsg(ReliableDeliverySupervisor.Idle)
        underlying.maxSilenceTimer.isDefined should ===(true)
        underlying.currentHandle shouldBe None
        underlying.writer should be(oldWriter)
      } finally {
        system.stop(supervisor)
      }
    }

    "buffer StopReading and ResumeReading during TakeOver handoff in EndpointWriter" in {
      val registry = new TestTransport.AssociationRegistry
      val underlyingTransport =
        new TestTransport(localAddress.copy(protocol = "test"), registry, schemeIdentifier = "test")
      underlyingTransport.writeBehavior.pushConstant(true)
      val protocolTransport = new PekkoProtocolTransport(
        underlyingTransport,
        system,
        new PekkoProtocolSettings(system.settings.config),
        PekkoPduProtobufCodec)

      val parentProbe = TestProbe()
      val takeOverProbe = TestProbe()
      val replyProbe = TestProbe()
      val echoProbe = TestProbe()
      val echoActor = system.actorOf(
        pekko.actor.Props(new pekko.actor.Actor {
          override def receive: Receive = {
            case msg => echoProbe.ref ! msg
          }
        }),
        "takeover-handoff-receiver")

      val firstHandle = newProtocolHandle(oldUid, underlyingTransport)
      val writer = TestActorRef[EndpointWriter](
        EndpointWriter.props(
          handleOrActive = Some(firstHandle),
          localAddress = localAddress,
          remoteAddress = remoteAddress,
          refuseUid = None,
          transport = protocolTransport,
          settings = RARP(system).provider.remoteSettings,
          codec = PekkoPduProtobufCodec,
          receiveBuffers = new ConcurrentHashMap[Link, ResendState],
          reliableDeliverySupervisor = Some(parentProbe.ref)),
        parentProbe.ref)

      try {
        // First handoff: StopReading arrives first (with empty buffer) followed by ResumeReading
        val firstListener = Await.result(firstHandle.readHandlerPromise.future, 3.seconds)
        val secondHandle = newProtocolHandle(newUid, underlyingTransport)
        writer ! EndpointWriter.TakeOver(secondHandle, takeOverProbe.ref)
        takeOverProbe.expectNoMessage(50.millis)

        writer ! EndpointWriter.StopReading(writer, replyProbe.ref)
        writer.underlyingActor.buffer.size should ===(1)
        replyProbe.expectNoMessage(50.millis)

        writer ! EndpointWriter.ResumeReading
        writer.underlyingActor.buffer.size should ===(2)

        firstListener.notify(AssociationHandle.Disassociated(AssociationHandle.Unknown))
        takeOverProbe.expectMsg(EndpointWriter.TookOver(writer, secondHandle))
        replyProbe.expectMsg(EndpointWriter.StoppedReading(writer))
        val secondListener = Await.result(secondHandle.readHandlerPromise.future, 3.seconds)
        awaitAssert({
            writer.underlyingActor.buffer.isEmpty should ===(true)
          }, 3.seconds)

        val firstSerialized =
          MessageSerializer.serialize(
            system.asInstanceOf[pekko.actor.ExtendedActorSystem],
            "resumed-after-first-handoff")
        val firstPdu = PekkoPduProtobufCodec.constructMessage(
          echoActor.path.address,
          echoActor,
          firstSerialized,
          OptionVal.None)
        secondListener.notify(AssociationHandle.InboundPayload(firstPdu))
        echoProbe.expectMsg("resumed-after-first-handoff")

        // Second handoff: ResumeReading arrives first (with empty buffer) followed by StopReading
        val thirdHandle = newProtocolHandle(oldUid + newUid, underlyingTransport)
        writer ! EndpointWriter.TakeOver(thirdHandle, takeOverProbe.ref)
        takeOverProbe.expectNoMessage(50.millis)

        writer ! EndpointWriter.ResumeReading
        writer.underlyingActor.buffer.size should ===(1)

        writer ! EndpointWriter.StopReading(writer, replyProbe.ref)
        writer.underlyingActor.buffer.size should ===(2)
        replyProbe.expectNoMessage(50.millis)

        secondListener.notify(AssociationHandle.Disassociated(AssociationHandle.Unknown))
        takeOverProbe.expectMsg(EndpointWriter.TookOver(writer, thirdHandle))
        replyProbe.expectMsg(EndpointWriter.StoppedReading(writer))
        val thirdListener = Await.result(thirdHandle.readHandlerPromise.future, 3.seconds)
        awaitAssert({
            writer.underlyingActor.buffer.isEmpty should ===(true)
          }, 3.seconds)

        val secondSerialized =
          MessageSerializer.serialize(
            system.asInstanceOf[pekko.actor.ExtendedActorSystem],
            "suspended-after-second-handoff")
        val secondPdu = PekkoPduProtobufCodec.constructMessage(
          echoActor.path.address,
          echoActor,
          secondSerialized,
          OptionVal.None)
        thirdListener.notify(AssociationHandle.InboundPayload(secondPdu))
        echoProbe.expectNoMessage(100.millis)

        writer ! EndpointWriter.ResumeReading
        echoProbe.expectMsg("suspended-after-second-handoff")
      } finally {
        val stopProbe = TestProbe()
        stopProbe.watch(writer)
        system.stop(writer)
        stopProbe.expectTerminated(writer)
        system.stop(echoActor)
      }
    }

    "not recreate the writer on Ungate when StopReading cancels a pending ResumeReading while gated" in {
      val parentProbe = TestProbe()
      val supervisor = newSupervisor(initialUid = oldUid, parentProbe.ref)
      try {
        val underlying = supervisor.underlyingActor
        val oldWriter = underlying.writer
        val writerProbe = TestProbe()
        val replyProbe = TestProbe()

        writerProbe.watch(oldWriter)
        supervisor.unwatch(oldWriter)
        system.stop(oldWriter)
        writerProbe.expectTerminated(oldWriter)

        underlying.currentHandle = Some(newProtocolHandle(oldUid))
        underlying.context.become(underlying.gated(writerTerminated = false, earlyUngateRequested = false))

        supervisor.receive(EndpointWriter.ResumeReading)
        supervisor.receive(EndpointWriter.StopReading(supervisor, replyProbe.ref))
        replyProbe.expectMsg(EndpointWriter.StoppedReading(supervisor))
        supervisor.receive(Terminated(oldWriter)(existenceConfirmed = true, addressTerminated = false))

        val idleProbe = TestProbe()
        supervisor.tell(ReliableDeliverySupervisor.IsIdle, idleProbe.ref)
        idleProbe.expectMsg(ReliableDeliverySupervisor.Idle)
        underlying.maxSilenceTimer.isDefined should ===(true)
        underlying.writer should be(oldWriter)
      } finally {
        system.stop(supervisor)
      }
    }
  }

  private def newSupervisor(initialUid: Int, parent: ActorRef): TestActorRef[ReliableDeliverySupervisor] = {
    val registry = new TestTransport.AssociationRegistry
    val underlyingTransport =
      new TestTransport(localAddress.copy(protocol = "test"), registry, schemeIdentifier = "test")
    underlyingTransport.writeBehavior.pushConstant(true)
    val protocolTransport = new PekkoProtocolTransport(
      underlyingTransport,
      system,
      new PekkoProtocolSettings(system.settings.config),
      PekkoPduProtobufCodec)

    TestActorRef[ReliableDeliverySupervisor](
      ReliableDeliverySupervisor.props(
        handleOrActive = Some(newProtocolHandle(initialUid, underlyingTransport)),
        localAddress,
        remoteAddress,
        refuseUid = None,
        protocolTransport,
        RARP(system).provider.remoteSettings,
        PekkoPduProtobufCodec,
        new ConcurrentHashMap[Link, ResendState]),
      parent)
  }

  private def expectActive(supervisor: ActorRef): Unit = {
    val idleProbe = TestProbe()
    supervisor.tell(ReliableDeliverySupervisor.IsIdle, idleProbe.ref)
    idleProbe.expectNoMessage(100.millis)
  }

  private def newProtocolTransport(): (TestTransport.AssociationRegistry, TestTransport, PekkoProtocolTransport) = {
    val registry = new TestTransport.AssociationRegistry
    val underlyingTransport =
      new TestTransport(localAddress.copy(protocol = "test"), registry, schemeIdentifier = "test")
    underlyingTransport.writeBehavior.pushConstant(true)
    val protocolTransport = new PekkoProtocolTransport(
      underlyingTransport,
      system,
      new PekkoProtocolSettings(system.settings.config),
      PekkoPduProtobufCodec)
    (registry, underlyingTransport, protocolTransport)
  }

  private def endpointWriterPropsWithHandoffTimeout(
      timeout: FiniteDuration,
      handleOrActive: Option[PekkoProtocolHandle],
      transport: PekkoProtocolTransport,
      settings: RemoteSettings = RARP(system).provider.remoteSettings,
      codec: PekkoPduCodec = PekkoPduProtobufCodec,
      reliableDeliverySupervisor: Option[ActorRef] = None): Props =
    Props(
      new EndpointWriter(
        handleOrActive = handleOrActive,
        localAddress = localAddress,
        remoteAddress = remoteAddress,
        refuseUid = None,
        transport = transport,
        settings = settings,
        codec = codec,
        receiveBuffers = new ConcurrentHashMap[Link, ResendState],
        reliableDeliverySupervisor = reliableDeliverySupervisor) {
        override def handoffTimeout: FiniteDuration = timeout
      })

  private def firstDecodeBlockingCodec(
      firstDecodeStarted: CountDownLatch,
      releaseBacklog: CountDownLatch): PekkoPduCodec = new PekkoPduCodec {
    private val blockedFirst = new AtomicBoolean(false)

    override def decodePdu(raw: ByteString): PekkoPduCodec.PekkoPdu = PekkoPduProtobufCodec.decodePdu(raw)
    override def constructPayload(payload: ByteString): ByteString = PekkoPduProtobufCodec.constructPayload(payload)
    override def constructAssociate(info: HandshakeInfo): ByteString = PekkoPduProtobufCodec.constructAssociate(info)
    override def constructDisassociate(reason: AssociationHandle.DisassociateInfo): ByteString =
      PekkoPduProtobufCodec.constructDisassociate(reason)
    override def constructHeartbeat: ByteString = PekkoPduProtobufCodec.constructHeartbeat
    override def decodeMessage(
        raw: ByteString,
        provider: RemoteActorRefProvider,
        localAddress: Address): (Option[Ack], Option[PekkoPduCodec.Message]) = {
      if (blockedFirst.compareAndSet(false, true)) {
        firstDecodeStarted.countDown()
        releaseBacklog.await(10.seconds.dilated.toMillis, TimeUnit.MILLISECONDS)
      }
      PekkoPduProtobufCodec.decodeMessage(raw, provider, localAddress)
    }
    override def constructMessage(
        localAddress: Address,
        recipient: ActorRef,
        serializedMessage: SerializedMessage,
        senderOption: OptionVal[ActorRef],
        seqOption: Option[SeqNo] = None,
        ackOption: Option[Ack] = None): ByteString =
      PekkoPduProtobufCodec.constructMessage(localAddress, recipient, serializedMessage, senderOption, seqOption,
        ackOption)
    override def constructPureAck(ack: Ack): ByteString = PekkoPduProtobufCodec.constructPureAck(ack)
  }

  private def newProtocolHandle(uid: Int): PekkoProtocolHandle =
    newProtocolHandle(
      uid,
      new TestTransport(
        localAddress.copy(protocol = "test"),
        new TestTransport.AssociationRegistry,
        schemeIdentifier = "test"))

  private def newProtocolHandle(uid: Int, underlyingTransport: TestTransport): PekkoProtocolHandle =
    newProtocolHandle(uid, underlyingTransport, TestProbe().ref)

  private def newProtocolHandle(
      uid: Int,
      underlyingTransport: TestTransport,
      stateActor: ActorRef): PekkoProtocolHandle = {
    val underlyingHandle =
      TestAssociationHandle(localAddress.copy(protocol = "test"), remoteAddress.copy(protocol = "test"),
        underlyingTransport, inbound = true)
    new PekkoProtocolHandle(
      localAddress,
      remoteAddress,
      Promise[AssociationHandle.HandleEventListener](),
      underlyingHandle,
      HandshakeInfo(remoteAddress, uid),
      stateActor,
      PekkoPduProtobufCodec,
      RARP(system).provider.remoteSettings.ProtocolName)
  }

  private def bufferWith(seqNumbers: Long*): AckedSendBuffer[Send] =
    seqNumbers.foldLeft(new AckedSendBuffer[Send](10)) { (buffer, seq) =>
      buffer.buffer(send(seq))
    }

  private def send(seq: Long): Send =
    Send(
      message = s"msg-$seq",
      senderOption = OptionVal.None,
      recipient = remoteRef,
      seqOpt = Some(SeqNo(seq)))

  private def remoteRef: RemoteActorRef =
    new RemoteActorRef(
      RARP(system).provider.transport,
      localAddress,
      RootActorPath(remoteAddress) / "user" / "recipient",
      Nobody,
      props = None,
      deploy = None,
      acceptProtocolNames = Set("pekko"))
}
