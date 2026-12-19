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

import java.util.concurrent.ConcurrentHashMap

import scala.annotation.nowarn
import scala.concurrent.Promise
import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.{ ActorRef, Address, Nobody, RootActorPath, Terminated }
import pekko.dispatch.sysmsg.Watch
import pekko.remote.EndpointManager.{ Link, ResendState, Send }
import pekko.remote.ReliableDeliverySupervisor.AckFromReader
import pekko.remote.transport._
import pekko.testkit.{ ImplicitSender, PekkoSpec, TestActorRef, TestProbe }
import pekko.util.OptionVal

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
    import scala.concurrent.Await
    import pekko.actor.{ Actor, OneForOneStrategy, Props, SupervisorStrategy }
    import pekko.testkit.EventFilter

    "defer TookOver until old EndpointReader stops and preserve replacement handle if old reader fails" in {
      val registry = new TestTransport.AssociationRegistry
      val underlyingTransport =
        new TestTransport(localAddress.copy(protocol = "test"), registry, schemeIdentifier = "test")
      underlyingTransport.writeBehavior.pushConstant(true)
      val protocolTransport = new PekkoProtocolTransport(
        underlyingTransport,
        system,
        new PekkoProtocolSettings(system.settings.config),
        PekkoPduProtobufCodec)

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
        val oldListener = Await.result(initialHandle.readHandlerPromise.future, 3.seconds)
        writer ! EndpointWriter.TakeOver(replacementHandle, replyProbe.ref)
        // newProtocolHandle uses a dummy TestProbe as stateActor rather than a ProtocolStateActor, so
        // Disassociated(Unknown) is delivered explicitly here to verify TookOver waits for oldReader termination.
        replyProbe.expectNoMessage(100.millis)
        replacementHandle.readHandlerPromise.isCompleted should ===(false)

        oldListener.notify(AssociationHandle.Disassociated(AssociationHandle.Unknown))
        replyProbe.expectMsg(EndpointWriter.TookOver(writer, replacementHandle))
        Await.result(replacementHandle.readHandlerPromise.future, 3.seconds)
      } finally {
        system.stop(writer)
      }

      // Part B: if oldReader fails with ShutDownAssociation during handoff, postStop must not disassociate newHandle
      val registry2 = new TestTransport.AssociationRegistry
      val underlyingTransport2 =
        new TestTransport(localAddress.copy(protocol = "test"), registry2, schemeIdentifier = "test")
      underlyingTransport2.writeBehavior.pushConstant(true)
      val protocolTransport2 = new PekkoProtocolTransport(
        underlyingTransport2,
        system,
        new PekkoProtocolSettings(system.settings.config),
        PekkoPduProtobufCodec)
      val initialHandle2 = newProtocolHandle(oldUid, underlyingTransport2)
      val replacementUnderlying2 = TestAssociationHandle(
        localAddress.copy(protocol = "test"),
        remoteAddress.copy(protocol = "test"),
        underlyingTransport2,
        inbound = true)
      val replacementDisassociated = new java.util.concurrent.atomic.AtomicBoolean(false)
      val replacementHandle2 = new PekkoProtocolHandle(
        localAddress,
        remoteAddress,
        Promise[AssociationHandle.HandleEventListener](),
        replacementUnderlying2,
        HandshakeInfo(remoteAddress, oldUid),
        TestProbe().ref,
        PekkoPduProtobufCodec,
        RARP(system).provider.remoteSettings.ProtocolName) {
        override def disassociate(reason: String, log: pekko.event.LoggingAdapter): Unit = {
          replacementDisassociated.set(true)
          super.disassociate(reason, log)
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
      stoppingSupervisor.tell("get", testActor)
      val writer2 = expectMsgType[ActorRef]
      watchProbe2.watch(writer2)
      val oldListener2 = Await.result(initialHandle2.readHandlerPromise.future, 3.seconds)
      writer2 ! EndpointWriter.TakeOver(replacementHandle2, replyProbe2.ref)
      replyProbe2.expectNoMessage(100.millis)
      // Simulate queued Disassociated(Shutdown) throwing ShutDownAssociation in oldReader
      oldListener2.notify(AssociationHandle.Disassociated(AssociationHandle.Shutdown))
      watchProbe2.expectTerminated(writer2, 3.seconds)
      replyProbe2.expectNoMessage(100.millis)
      replacementDisassociated.get() should ===(false)
      system.stop(stoppingSupervisor)
    }

    "complete TakeOver via bounded handoff timeout when underlying handle never delivers Disassociated" in {
      val registry = new TestTransport.AssociationRegistry
      val underlyingTransport =
        new TestTransport(localAddress.copy(protocol = "test"), registry, schemeIdentifier = "test")
      underlyingTransport.writeBehavior.pushConstant(true)
      val protocolTransport = new PekkoProtocolTransport(
        underlyingTransport,
        system,
        new PekkoProtocolSettings(system.settings.config),
        PekkoPduProtobufCodec)
      val fastFlushSettings = new RemoteSettings(
        ConfigFactory
          .parseString("pekko.remote.classic.flush-wait-on-shutdown = 150 ms")
          .withFallback(system.settings.config))

      val initialHandle = newProtocolHandle(oldUid, underlyingTransport)
      val replacementHandle = newProtocolHandle(oldUid, underlyingTransport)
      val replyProbe = TestProbe()
      val writer = system.actorOf(
        EndpointWriter.props(
          handleOrActive = Some(initialHandle),
          localAddress = localAddress,
          remoteAddress = remoteAddress,
          refuseUid = None,
          transport = protocolTransport,
          settings = fastFlushSettings,
          codec = PekkoPduProtobufCodec,
          receiveBuffers = new ConcurrentHashMap[Link, ResendState],
          reliableDeliverySupervisor = None))
      try {
        Await.result(initialHandle.readHandlerPromise.future, 3.seconds)
        // Do NOT call oldListener.notify(Disassociated): verify HandoffTimeout stops oldReader and completes TakeOver
        EventFilter.warning(start = "Timed out waiting", occurrences = 1).intercept {
          writer ! EndpointWriter.TakeOver(replacementHandle, replyProbe.ref)
          replyProbe.expectMsg(3.seconds, EndpointWriter.TookOver(writer, replacementHandle))
        }
        Await.result(replacementHandle.readHandlerPromise.future, 3.seconds)
      } finally {
        system.stop(writer)
      }
    }

    "flush buffered messages before stopping when FlushAndStop arrives during EndpointWriter handoff" in {
      val registry = new TestTransport.AssociationRegistry
      val underlyingTransport =
        new TestTransport(localAddress.copy(protocol = "test"), registry, schemeIdentifier = "test")
      underlyingTransport.writeBehavior.pushConstant(true)
      val protocolTransport = new PekkoProtocolTransport(
        underlyingTransport,
        system,
        new PekkoProtocolSettings(system.settings.config),
        PekkoPduProtobufCodec)

      val initialHandle = newProtocolHandle(oldUid, underlyingTransport)
      val replacementHandle = newProtocolHandle(oldUid, underlyingTransport)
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
      val oldListener = Await.result(initialHandle.readHandlerPromise.future, 3.seconds)
      registry.clearLog()

      writer ! EndpointWriter.TakeOver(replacementHandle, replyProbe.ref)
      writer ! send(10L)
      writer ! EndpointWriter.FlushAndStop
      // Still waiting for oldReader to stop before flushing buffered message and stopping
      watchProbe.expectNoMessage(100.millis)

      oldListener.notify(AssociationHandle.Disassociated(AssociationHandle.Unknown))
      replyProbe.expectMsg(EndpointWriter.TookOver(writer, replacementHandle))
      watchProbe.expectTerminated(writer, 3.seconds)
      registry.logSnapshot.exists {
        case TestTransport.WriteAttempt(_, _, _) => true
        case _                                   => false
      } should ===(true)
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

  private def newProtocolHandle(uid: Int): PekkoProtocolHandle =
    newProtocolHandle(
      uid,
      new TestTransport(
        localAddress.copy(protocol = "test"),
        new TestTransport.AssociationRegistry,
        schemeIdentifier = "test"))

  private def newProtocolHandle(uid: Int, underlyingTransport: TestTransport): PekkoProtocolHandle = {
    val underlyingHandle =
      TestAssociationHandle(localAddress.copy(protocol = "test"), remoteAddress.copy(protocol = "test"),
        underlyingTransport, inbound = true)
    new PekkoProtocolHandle(
      localAddress,
      remoteAddress,
      Promise[AssociationHandle.HandleEventListener](),
      underlyingHandle,
      HandshakeInfo(remoteAddress, uid),
      TestProbe().ref,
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
