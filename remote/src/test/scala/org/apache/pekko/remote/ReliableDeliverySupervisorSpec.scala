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
import scala.concurrent.{ Await, Promise }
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

    "buffer StopReading and ResumeReading for the new reader during EndpointWriter handoff" in {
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
      val replyProbe = TestProbe()
      val echoProbe = TestProbe()
      val echoActor = system.actorOf(
        pekko.actor.Props(new pekko.actor.Actor {
          override def receive: Receive = {
            case msg => echoProbe.ref ! msg
          }
        }),
        "takeover-handoff-receiver")

      val writer = TestActorRef[EndpointWriter](
        EndpointWriter.props(
          handleOrActive = Some(newProtocolHandle(oldUid, underlyingTransport)),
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
        val oldReader = writer.underlyingActor.reader.get
        val newHandle = newProtocolHandle(oldUid, underlyingTransport)
        writer ! EndpointWriter.TakeOver(newHandle, replyProbe.ref)
        replyProbe.expectMsg(EndpointWriter.TookOver(writer, newHandle))

        // The old reader is still alive, but read-control commands must wait for its replacement
        writer ! EndpointWriter.StopReading(writer, replyProbe.ref)
        writer ! EndpointWriter.ResumeReading
        writer.underlyingActor.reader should ===(Some(oldReader))
        writer.underlyingActor.buffer.toArray.toList should ===(
          List[AnyRef](EndpointWriter.StopReading(writer, replyProbe.ref), EndpointWriter.ResumeReading))

        // Terminating the old reader completes the handoff and drains the buffer to the new reader
        system.stop(oldReader)
        replyProbe.expectMsg(EndpointWriter.StoppedReading(writer))

        val listener = Await.result(newHandle.readHandlerPromise.future, 3.seconds)
        val serialized =
          MessageSerializer.serialize(system.asInstanceOf[pekko.actor.ExtendedActorSystem], "resumed-after-handoff")
        val pdu = PekkoPduProtobufCodec.constructMessage(
          echoActor.path.address,
          echoActor,
          serialized,
          OptionVal.None)
        listener.notify(AssociationHandle.InboundPayload(pdu))
        echoProbe.expectMsg("resumed-after-handoff")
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

    "not recreate the writer after Terminated when StopReading cancels a pending ResumeReading while gated" in {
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

        // maxSilenceTimer is only set when entering idle, so this also shows that the gate was left
        underlying.maxSilenceTimer.isDefined should ===(true)
        underlying.writer should be(oldWriter)
      } finally {
        system.stop(supervisor)
      }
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
        takeOverProbe.expectMsg(EndpointWriter.TookOver(writer, secondHandle))

        writer ! EndpointWriter.StopReading(writer, replyProbe.ref)
        writer.underlyingActor.buffer.size should ===(1)
        replyProbe.expectNoMessage(50.millis)

        writer ! EndpointWriter.ResumeReading
        writer.underlyingActor.buffer.size should ===(2)

        firstListener.notify(AssociationHandle.Disassociated(AssociationHandle.Unknown))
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
        takeOverProbe.expectMsg(EndpointWriter.TookOver(writer, thirdHandle))

        writer ! EndpointWriter.ResumeReading
        writer.underlyingActor.buffer.size should ===(1)

        writer ! EndpointWriter.StopReading(writer, replyProbe.ref)
        writer.underlyingActor.buffer.size should ===(2)
        replyProbe.expectNoMessage(50.millis)

        secondListener.notify(AssociationHandle.Disassociated(AssociationHandle.Unknown))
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
