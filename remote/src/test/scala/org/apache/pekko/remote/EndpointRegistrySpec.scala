/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2018-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.remote

import java.util.concurrent.{ ConcurrentHashMap, CountDownLatch, TimeUnit }
import java.util.concurrent.atomic.AtomicBoolean

import scala.annotation.nowarn
import scala.concurrent.{ Await, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.{ Actor, ActorRef, ActorSystem, Address, ExtendedActorSystem, Props }
import pekko.dispatch.Dispatchers
import pekko.event.{ Logging, LoggingAdapter }
import pekko.remote.EndpointManager._
import pekko.remote.transport.{
  AssociationHandle,
  HandshakeInfo,
  PekkoPduProtobufCodec,
  PekkoProtocolHandle,
  PekkoProtocolSettings,
  PekkoProtocolTransport,
  TestAssociationHandle,
  TestTransport,
  Transport
}
import pekko.remote.transport.AssociationHandle.DisassociateInfo
import pekko.testkit.{ EventFilter, PekkoSpec, TestActorRef, TestDuration, TestProbe }

import com.typesafe.config.ConfigFactory

@nowarn("msg=deprecated")
class EndpointRegistrySpec extends PekkoSpec {

  val actorA = system.actorOf(Props.empty, "actorA")
  val actorB = system.actorOf(Props.empty, "actorB")

  val address1 = Address("test", "testsys1", "testhost1", 1234)
  val address2 = Address("test", "testsys2", "testhost2", 1234)

  "EndpointRegistry" must {

    "be able to register a writable endpoint and policy" in {
      val reg = new EndpointRegistry

      reg.writableEndpointWithPolicyFor(address1) should ===(None)

      reg.registerWritableEndpoint(address1, None, actorA) should ===(actorA)

      reg.writableEndpointWithPolicyFor(address1) should ===(Some(Pass(actorA, None)))
      reg.readOnlyEndpointFor(address1) should ===(None)
      reg.isWritable(actorA) should ===(true)
      reg.isReadOnly(actorA) should ===(false)

      reg.isQuarantined(address1, 42) should ===(false)
    }

    "be able to register a read-only endpoint" in {
      val reg = new EndpointRegistry
      reg.readOnlyEndpointFor(address1) should ===(None)

      reg.registerReadOnlyEndpoint(address1, actorA, 0) should ===(actorA)

      reg.readOnlyEndpointFor(address1) should ===(Some((actorA, 0)))
      reg.writableEndpointWithPolicyFor(address1) should be(None)
      reg.isWritable(actorA) should ===(false)
      reg.isReadOnly(actorA) should ===(true)
      reg.isQuarantined(address1, 42) should ===(false)
    }

    "be able to register a writable and a read-only endpoint correctly" in {
      val reg = new EndpointRegistry
      reg.readOnlyEndpointFor(address1) should ===(None)
      reg.writableEndpointWithPolicyFor(address1) should ===(None)

      reg.registerReadOnlyEndpoint(address1, actorA, 1) should ===(actorA)
      reg.registerWritableEndpoint(address1, None, actorB) should ===(actorB)

      reg.readOnlyEndpointFor(address1) should ===(Some((actorA, 1)))
      reg.writableEndpointWithPolicyFor(address1) should ===(Some(Pass(actorB, None)))

      reg.isWritable(actorA) should ===(false)
      reg.isWritable(actorB) should ===(true)

      reg.isReadOnly(actorA) should ===(true)
      reg.isReadOnly(actorB) should ===(false)

    }

    "be able to register Gated policy for an address" in {
      val reg = new EndpointRegistry

      reg.writableEndpointWithPolicyFor(address1) should ===(None)
      reg.registerWritableEndpoint(address1, None, actorA)
      val deadline = Deadline.now
      reg.markAsFailed(actorA, deadline)
      reg.writableEndpointWithPolicyFor(address1) should ===(Some(Gated(deadline)))
      reg.isReadOnly(actorA) should ===(false)
      reg.isWritable(actorA) should ===(false)
    }

    "remove read-only endpoints if marked as failed" in {
      val reg = new EndpointRegistry

      reg.registerReadOnlyEndpoint(address1, actorA, 2)
      reg.markAsFailed(actorA, Deadline.now)
      reg.readOnlyEndpointFor(address1) should ===(None)
    }

    "keep tombstones when removing an endpoint" in {
      val reg = new EndpointRegistry

      reg.registerWritableEndpoint(address1, None, actorA)
      reg.registerWritableEndpoint(address2, None, actorB)
      val deadline = Deadline.now
      reg.markAsFailed(actorA, deadline)
      reg.markAsQuarantined(address2, 42, deadline)

      reg.unregisterEndpoint(actorA)
      reg.unregisterEndpoint(actorB)

      reg.writableEndpointWithPolicyFor(address1) should ===(Some(Gated(deadline)))
      reg.writableEndpointWithPolicyFor(address2) should ===(Some(Quarantined(42, deadline)))

    }

    "prune outdated Gated directives properly" in {
      val reg = new EndpointRegistry

      reg.registerWritableEndpoint(address1, None, actorA)
      reg.registerWritableEndpoint(address2, None, actorB)
      reg.markAsFailed(actorA, Deadline.now)
      val farInTheFuture = Deadline.now + Duration(60, SECONDS)
      reg.markAsFailed(actorB, farInTheFuture)
      reg.prune()

      reg.writableEndpointWithPolicyFor(address1) should ===(None)
      reg.writableEndpointWithPolicyFor(address2) should ===(Some(Gated(farInTheFuture)))
    }

    "be able to register Quarantined policy for an address" in {
      val reg = new EndpointRegistry
      val deadline = Deadline.now + 30.minutes

      reg.writableEndpointWithPolicyFor(address1) should ===(None)
      reg.markAsQuarantined(address1, 42, deadline)
      reg.isQuarantined(address1, 42) should ===(true)
      reg.isQuarantined(address1, 33) should ===(false)
      reg.writableEndpointWithPolicyFor(address1) should ===(Some(Quarantined(42, deadline)))
    }

    "keep refuseUid after register new endpoint" in {
      val reg = new EndpointRegistry
      val deadline = Deadline.now + 30.minutes

      reg.registerWritableEndpoint(address1, None, actorA)
      reg.markAsQuarantined(address1, 42, deadline)
      reg.refuseUid(address1) should ===(Some(42))
      reg.isQuarantined(address1, 42) should ===(true)

      reg.unregisterEndpoint(actorA)
      // Quarantined marker is kept so far
      reg.writableEndpointWithPolicyFor(address1) should ===(Some(Quarantined(42, deadline)))
      reg.refuseUid(address1) should ===(Some(42))
      reg.isQuarantined(address1, 42) should ===(true)

      reg.registerWritableEndpoint(address1, None, actorB)
      // Quarantined marker is gone
      reg.writableEndpointWithPolicyFor(address1) should ===(Some(Pass(actorB, None)))
      // but we still have the refuseUid
      reg.refuseUid(address1) should ===(Some(42))
      reg.isQuarantined(address1, 42) should ===(true)
    }

    "not evict a replacement endpoint when a late unregister or failure arrives for the previous endpoint" in {
      val reg = new EndpointRegistry
      val deadline = Deadline.now + 30.minutes

      // Writable replacement before late Terminated/unregister of quarantined actorA
      reg.registerWritableEndpoint(address1, Some(42), actorA)
      reg.markAsQuarantined(address1, 42, deadline)
      reg.registerWritableEndpoint(address1, Some(43), actorB)
      reg.unregisterEndpoint(actorA)
      reg.markAsFailed(actorA, deadline)
      reg.writableEndpointWithPolicyFor(address1) should ===(Some(Pass(actorB, Some(43))))
      reg.isWritable(actorA) should ===(false)
      reg.isWritable(actorB) should ===(true)

      // Read-only replacement before late Terminated/unregister of previous read-only actorA
      reg.registerReadOnlyEndpoint(address2, actorA, 10)
      reg.registerReadOnlyEndpoint(address2, actorB, 11)
      reg.unregisterEndpoint(actorA)
      reg.markAsFailed(actorA, deadline)
      reg.readOnlyEndpointFor(address2) should ===(Some((actorB, 11)))
      reg.isReadOnly(actorA) should ===(false)
      reg.isReadOnly(actorB) should ===(true)
    }

    "keep explicit quarantine and refuseUid separate from stale-UID fencing and probe-restore state" in {
      val reg = new EndpointRegistry
      val expired = Deadline.now - 1.second
      val activeDeadline = Deadline.now + 30.minutes

      // Explicit quarantine sets refuseUid and quarantinedUidToRestore while probing (Pass(_, None)).
      reg.markAsQuarantined(address1, 42, activeDeadline)
      reg.quarantinedUidToRestore(address1) should ===(Some(42))
      reg.refuseUid(address1) should ===(Some(42))
      reg.isQuarantined(address1, 42) should ===(true)
      reg.isStaleUid(address1, 42) should ===(false)

      reg.registerWritableEndpoint(address1, None, actorA)
      reg.quarantinedUidToRestore(address1) should ===(Some(42))

      // Confirming a restarted UID clears probe-restore quarantine while preserving refuseUid = Some(42).
      reg.registerWritableEndpointUid(address1, 43)
      reg.quarantinedUidToRestore(address1) should ===(None)
      reg.isQuarantined(address1, 42) should ===(true)
      reg.refuseUid(address1) should ===(Some(42))

      // Fencing stale uid 43 when uid 44 replaces it must not overwrite uid 42 in refuseUid or isQuarantined,
      // and must not arm probe-restore quarantine.
      reg.unregisterEndpoint(actorA)
      reg.registerStaleUid(address1, 43, expired)
      reg.registerWritableEndpoint(address1, Some(44), actorB)
      reg.quarantinedUidToRestore(address1) should ===(None)
      reg.isQuarantined(address1, 42) should ===(true)
      reg.refuseUid(address1) should ===(Some(42))
      reg.isQuarantined(address1, 43) should ===(false)
      reg.isStaleUid(address1, 43) should ===(true)
      reg.isQuarantined(address1, 44) should ===(false)
      reg.isStaleUid(address1, 44) should ===(false)

      // Calling registerStaleUid for an already-quarantined UID must not downgrade it.
      reg.registerStaleUid(address1, 42, activeDeadline)
      reg.isQuarantined(address1, 42) should ===(true)
      reg.isStaleUid(address1, 42) should ===(false)

      // Pruning drops expired stale uid 43 while preserving active explicit quarantine uid 42.
      reg.prune()
      reg.isQuarantined(address1, 42) should ===(true)
      reg.refuseUid(address1) should ===(Some(42))
      reg.isStaleUid(address1, 43) should ===(false)

      // Plain stale-UID fencing without markAsQuarantined never sets isQuarantined, refuseUid, or probe-restore.
      reg.registerStaleUid(address2, 99, activeDeadline)
      reg.isStaleUid(address2, 99) should ===(true)
      reg.isQuarantined(address2, 99) should ===(false)
      reg.refuseUid(address2) should ===(None)
      reg.quarantinedUidToRestore(address2) should ===(None)

      // Explicitly quarantining a previously stale-fenced UID upgrades it to quarantined and clears stale status.
      reg.markUidAsQuarantined(address2, 99, activeDeadline)
      reg.isQuarantined(address2, 99) should ===(true)
      reg.isStaleUid(address2, 99) should ===(false)
      reg.refuseUid(address2) should ===(Some(99))
      reg.quarantinedUidToRestore(address2) should ===(Some(99))
    }

    "suppress probe-restore when a confirmed read-only incarnation is active and prune expired probe-restore entries" in {
      val reg = new EndpointRegistry
      val expired = Deadline.now - 1.second
      val activeDeadline = Deadline.now + 30.minutes

      // Expired quarantine entry is dropped by prune().
      reg.markUidAsQuarantined(address1, 41, expired)
      reg.quarantinedUidToRestore(address1) should ===(Some(41))
      reg.prune()
      reg.isQuarantined(address1, 41) should ===(false)
      reg.refuseUid(address1) should ===(None)
      reg.quarantinedUidToRestore(address1) should ===(None)

      // When a confirmed read-only incarnation is active (e.g. use-passive-connections = off),
      // markUidAsQuarantined for an older UID must not arm probe-restore or disturb the read-only endpoint.
      reg.registerReadOnlyEndpoint(address1, actorA, 44)
      reg.markUidAsQuarantined(address1, 40, activeDeadline)
      reg.isQuarantined(address1, 40) should ===(true)
      reg.refuseUid(address1) should ===(Some(40))
      reg.quarantinedUidToRestore(address1) should ===(None)
      reg.registerWritableEndpoint(address1, None, actorB)
      reg.quarantinedUidToRestore(address1) should ===(None)
    }

    "maintain writableToAddress bijection when markAsQuarantined or removePolicy overwrites an existing Pass policy" in {
      val reg = new EndpointRegistry
      val activeDeadline = Deadline.now + 30.minutes

      reg.registerWritableEndpoint(address1, None, actorA)
      reg.isWritable(actorA) should ===(true)
      reg.addressForWriter(actorA) should ===(Some(address1))

      reg.markAsQuarantined(address1, 42, activeDeadline)
      reg.isWritable(actorA) should ===(false)
      reg.addressForWriter(actorA) should ===(None)
      reg.writableEndpointWithPolicyFor(address1) should ===(Some(Quarantined(42, activeDeadline)))

      reg.registerWritableEndpoint(address2, None, actorB)
      reg.isWritable(actorB) should ===(true)
      reg.removePolicy(address2)
      reg.isWritable(actorB) should ===(false)
      reg.addressForWriter(actorB) should ===(None)
      reg.writableEndpointWithPolicyFor(address2) should ===(None)
    }

  }

  "EndpointManager" must {

    final case class FailChild(cause: Throwable)

    final class EndpointManagerHarness(
        val remoteSys: ActorSystem,
        val managerRef: TestActorRef[EndpointManager],
        val localAddr: Address,
        val remoteAddr: Address,
        rawLocalAddr: Address,
        rawRemoteAddr: Address,
        underlyingTransport: TestTransport) {

      private val testThread = Thread.currentThread()
      private var gates = List.empty[CountDownLatch]
      private val disassociatedHandles = ConcurrentHashMap.newKeySet[PekkoProtocolHandle]()

      def wasDisassociated(handle: PekkoProtocolHandle): Boolean = disassociatedHandles.contains(handle)

      def manager: EndpointManager = managerRef.underlyingActor

      def newHandle(uid: Int): (PekkoProtocolHandle, AtomicBoolean, CountDownLatch) = {
        val gate = new CountDownLatch(1)
        val armPostStopGate = new AtomicBoolean(false)
        gates ::= gate
        val underlyingHandle = TestAssociationHandle(
          rawLocalAddr,
          rawRemoteAddr,
          underlyingTransport,
          inbound = true)
        val handle = new PekkoProtocolHandle(
          rawLocalAddr,
          rawRemoteAddr,
          Promise[AssociationHandle.HandleEventListener](),
          underlyingHandle,
          HandshakeInfo(rawRemoteAddr, uid),
          TestProbe()(remoteSys).ref,
          PekkoPduProtobufCodec,
          RARP(remoteSys.asInstanceOf[ExtendedActorSystem]).provider.remoteSettings.ProtocolName) {
          override def disassociate(info: DisassociateInfo, log: LoggingAdapter): Unit = {
            if (armPostStopGate.get() && Thread.currentThread() != testThread)
              gate.await(5, TimeUnit.SECONDS)
            disassociatedHandles.add(this)
            super.disassociate(info, log)
          }
          override def disassociate(reason: String, log: LoggingAdapter): Unit = {
            disassociatedHandles.add(this)
            super.disassociate(reason, log)
          }
        }
        (handle, armPostStopGate, gate)
      }

      /**
       * Drives a real passive read-only handoff through InboundAssociation -> StopReading -> StoppedReading
       * without hand-mutating pendingReadHandoffs.
       */
      def establishReadOnlyHandoff(writerProbe: TestProbe, handle: PekkoProtocolHandle): ActorRef = {
        managerRef ! Transport.InboundAssociation(handle)
        val stop = writerProbe.expectMsgType[EndpointWriter.StopReading](3.seconds.dilated)
        writerProbe.expectMsg(3.seconds.dilated, ReliableDeliverySupervisor.Ungate)
        stop.replyTo ! EndpointWriter.StoppedReading(writerProbe.ref)
        val (ro, _) = manager.endpoints.readOnlyEndpointFor(remoteAddr).getOrElse(fail("expected read-only endpoint"))
        // Wait until EndpointReader completes readHandlerPromise so Disassociated can drive real supervision.
        Await.result(handle.readHandlerPromise.future, 3.seconds.dilated)
        ro
      }

      /**
       * Triggers a real read-only endpoint failure (EndpointReader -> EndpointWriter -> EndpointManager
       * supervisorStrategy -> markAsFailed) while holding Terminated(ro) via postStopGate until the
       * returned latch is released.
       */
      def failReadOnlyBeforeTerminated(
          ro: ActorRef,
          handle: PekkoProtocolHandle,
          armPostStopGate: AtomicBoolean,
          postStopGate: CountDownLatch,
          info: DisassociateInfo = AssociationHandle.Unknown): CountDownLatch = {
        val listener = Await.result(handle.readHandlerPromise.future, 3.seconds.dilated)
        armPostStopGate.set(true)
        listener.notify(AssociationHandle.Disassociated(info))
        awaitAssert {
          manager.endpoints.readOnlyEndpointFor(remoteAddr) should not contain ((ro, handle.handshakeInfo.uid))
          manager.endpoints.isReadOnly(ro) should ===(false)
        }
        postStopGate
      }

      def spawnFailingChild(name: String, postStopGate: Option[CountDownLatch] = None): ActorRef = {
        postStopGate.foreach(gate => gates ::= gate)
        manager.context.actorOf(
          Props(new Actor {
            override def receive: Receive = {
              case FailChild(cause) => throw cause
            }
            override def postStop(): Unit = {
              postStopGate.foreach(_.await(5, TimeUnit.SECONDS))
            }
          }).withDispatcher(Dispatchers.DefaultDispatcherId),
          name)
      }

      def releaseAllGates(): Unit =
        gates.foreach(_.countDown())
    }

    def withEndpointManager(testName: String, usePassiveConnections: Boolean = true)(
        body: EndpointManagerHarness => Unit): Unit = {
      val config = ConfigFactory.parseString(s"""
        pekko {
          loggers = ["org.apache.pekko.testkit.TestEventListener"]
          actor.provider = remote
          remote {
            artery.enabled = off
            warn-about-direct-use = off
            use-unsafe-remote-features-outside-cluster = on
            classic {
              use-passive-connections = ${if (usePassiveConnections) "on" else "off"}
              retry-gate-closed-for = 5 s
              netty.tcp {
                hostname = "localhost"
                port = 0
              }
            }
          }
        }
      """)
      val remoteSys = ActorSystem(s"endpoint-manager-$testName", config)
      val localAddr = Address("pekko.test", remoteSys.name, "localhost", 2551)
      val rawLocalAddr = localAddr.copy(protocol = "test")
      val remoteAddr = Address("pekko.test", "remote-peer", "localhost", 2552)
      val rawRemoteAddr = remoteAddr.copy(protocol = "test")
      var harness: EndpointManagerHarness = null
      try {
        val underlyingTransport = new TestTransport(
          rawLocalAddr,
          new TestTransport.AssociationRegistry,
          schemeIdentifier = "test")
        val protocolTransport = new PekkoProtocolTransport(
          underlyingTransport,
          remoteSys,
          new PekkoProtocolSettings(remoteSys.settings.config),
          PekkoPduProtobufCodec)
        val managerRef = TestActorRef[EndpointManager](
          Props(new EndpointManager(remoteSys.settings.config, Logging(remoteSys, classOf[EndpointManager]))))(
          remoteSys)
        managerRef.underlyingActor.transportMapping += localAddr -> protocolTransport
        managerRef ! EndpointManager.StartupFinished
        harness = new EndpointManagerHarness(
          remoteSys,
          managerRef,
          localAddr,
          remoteAddr,
          rawLocalAddr,
          rawRemoteAddr,
          underlyingTransport)
        body(harness)
      } finally {
        if (harness ne null) {
          // Switch EndpointManager to flushing before releasing child postStop gates so waking
          // Terminated signals are ignored instead of racing with direct actor-field mutation.
          harness.managerRef ! EndpointManager.ShutdownAndFlush
          harness.releaseAllGates()
        }
        shutdown(remoteSys)
      }
    }

    "enforce sender identity in keepQuarantinedOr and restore quarantine on probe NonFatal and AssociationProblem failures" in {
      withEndpointManager("supervisor-keep-quarantined-or") { h =>
        val uid1 = 91
        val termProbe = TestProbe()(h.remoteSys)

        // Arm quarantine + probe-restore via real Quarantine message, then register an unconfirmed probe child.
        h.managerRef ! Quarantine(h.remoteAddr, Some(uid1))
        h.manager.endpoints.quarantinedUidToRestore(h.remoteAddr) should ===(Some(uid1))

        val activeProbe = h.spawnFailingChild("active-probe-writer")
        h.manager.endpoints.registerWritableEndpoint(h.remoteAddr, None, activeProbe)
        h.manager.endpoints.writableEndpointWithPolicyFor(h.remoteAddr) should ===(Some(Pass(activeProbe, None)))

        // Failures from OTHER children must NOT clobber Pass(activeProbe, None) or restore Quarantined(uid1).
        val otherFailures: Seq[(String, Throwable)] = Seq(
          "other-invalid" -> InvalidAssociation(h.localAddr, h.remoteAddr, new RuntimeException("invalid")),
          "other-shutdown" -> ShutDownAssociation(h.localAddr, h.remoteAddr, new RuntimeException("shutdown")),
          "other-hopeless-none" ->
          HopelessAssociation(h.localAddr, h.remoteAddr, None, new RuntimeException("hopeless")),
          "other-nonfatal" -> new RuntimeException("nonfatal-other")
        )
        otherFailures.foreach {
          case (name, cause) =>
            val other = h.spawnFailingChild(name)
            termProbe.watch(other)
            other ! FailChild(cause)
            termProbe.expectTerminated(other, 3.seconds.dilated)
            h.manager.endpoints.writableEndpointWithPolicyFor(h.remoteAddr) should ===(Some(Pass(activeProbe, None)))
            h.manager.endpoints.quarantinedUidToRestore(h.remoteAddr) should ===(Some(uid1))
        }

        // A failing read-only child (not in writableToAddress) hitting NonFatal removes only the read-only
        // endpoint and leaves Pass(activeProbe, None) intact.
        val readOnlyChild = h.spawnFailingChild("ro-nonfatal")
        h.manager.endpoints.registerReadOnlyEndpoint(h.remoteAddr, readOnlyChild, 92)
        termProbe.watch(readOnlyChild)
        readOnlyChild ! FailChild(new RuntimeException("ro-boom"))
        termProbe.expectTerminated(readOnlyChild, 3.seconds.dilated)
        awaitAssert {
          h.manager.endpoints.readOnlyEndpointFor(h.remoteAddr) should ===(None)
          h.manager.endpoints.writableEndpointWithPolicyFor(h.remoteAddr) should ===(Some(Pass(activeProbe, None)))
        }

        // Re-arm probe-restore quarantine on the unconfirmed Pass(activeProbe, None), then fail activeProbe
        // itself via the NonFatal branch: addressForWriter resolves remoteAddr and keepQuarantinedOr restores
        // Quarantined(uid1, _) instead of downgrading to Gated.
        h.managerRef ! Quarantine(h.remoteAddr, Some(uid1))
        h.manager.endpoints.quarantinedUidToRestore(h.remoteAddr) should ===(Some(uid1))
        termProbe.watch(activeProbe)
        activeProbe ! FailChild(new RuntimeException("probe-nonfatal-boom"))
        termProbe.expectTerminated(activeProbe, 3.seconds.dilated)
        awaitAssert {
          h.manager.endpoints.writableEndpointWithPolicyFor(h.remoteAddr) should matchPattern {
            case Some(Quarantined(`uid1`, _)) =>
          }
          h.manager.endpoints.isWritable(activeProbe) should ===(false)
        }

        // Also verify InvalidAssociation, ShutDownAssociation, and unknown-UID HopelessAssociation on the
        // active probe itself each restore Quarantined(uid1, _).
        val probeFailureCases: Seq[(String, Throwable)] = Seq(
          "probe-invalid" -> InvalidAssociation(h.localAddr, h.remoteAddr, new RuntimeException("probe-invalid")),
          "probe-shutdown" -> ShutDownAssociation(h.localAddr, h.remoteAddr, new RuntimeException("probe-shutdown")),
          "probe-hopeless-none" ->
          HopelessAssociation(h.localAddr, h.remoteAddr, None, new RuntimeException("probe-hopeless"))
        )
        probeFailureCases.foreach {
          case (name, cause) =>
            val probeChild = h.spawnFailingChild(name)
            h.manager.endpoints.registerWritableEndpoint(h.remoteAddr, None, probeChild)
            termProbe.watch(probeChild)
            probeChild ! FailChild(cause)
            termProbe.expectTerminated(probeChild, 3.seconds.dilated)
            awaitAssert {
              h.manager.endpoints.writableEndpointWithPolicyFor(h.remoteAddr) should matchPattern {
                case Some(Quarantined(`uid1`, _)) =>
              }
              h.manager.endpoints.isWritable(probeChild) should ===(false)
            }
        }
      }
    }

    "isolate HopelessAssociation with known UID when another incarnation is active and deduplicate QuarantinedEvent" in {
      withEndpointManager("supervisor-hopeless-known-uid", usePassiveConnections = false) { h =>
        val uidOld = 95
        val uidActive = 96
        val termProbe = TestProbe()(h.remoteSys)
        val quarantineProbe = TestProbe()(h.remoteSys)
        h.remoteSys.eventStream.subscribe(quarantineProbe.ref, classOf[QuarantinedEvent])

        // Case A: active writable Pass(activeWriter, Some(uidActive)) stays intact when an old child
        // escalates HopelessAssociation(Some(uidOld)).
        val activeWriter = h.spawnFailingChild("active-writer")
        h.manager.endpoints.registerWritableEndpoint(h.remoteAddr, Some(uidActive), activeWriter)

        val staleChild1 = h.spawnFailingChild("stale-hopeless-1")
        termProbe.watch(staleChild1)
        staleChild1 ! FailChild(
          HopelessAssociation(h.localAddr, h.remoteAddr, Some(uidOld), new RuntimeException("old-uid-failed")))
        termProbe.expectTerminated(staleChild1, 3.seconds.dilated)

        quarantineProbe.expectMsg(3.seconds.dilated, QuarantinedEvent(h.remoteAddr, uidOld.toLong))
        h.manager.endpoints.writableEndpointWithPolicyFor(h.remoteAddr) should ===(
          Some(Pass(activeWriter, Some(uidActive))))
        h.manager.endpoints.isQuarantined(h.remoteAddr, uidOld) should ===(true)
        h.manager.endpoints.refuseUid(h.remoteAddr) should ===(Some(uidOld))
        h.manager.endpoints.quarantinedUidToRestore(h.remoteAddr) should ===(None)

        // Repeated HopelessAssociation for the same already-quarantined UID must not re-publish QuarantinedEvent.
        val staleChild2 = h.spawnFailingChild("stale-hopeless-2")
        termProbe.watch(staleChild2)
        staleChild2 ! FailChild(
          HopelessAssociation(h.localAddr, h.remoteAddr, Some(uidOld), new RuntimeException("old-uid-failed-again")))
        termProbe.expectTerminated(staleChild2, 3.seconds.dilated)
        quarantineProbe.expectNoMessage(200.millis)

        // Case B: HopelessAssociation matching the active writable UID stops & quarantines activeWriter.
        val activeWriterTermProbe = TestProbe()(h.remoteSys)
        activeWriterTermProbe.watch(activeWriter)
        val matchingChild = h.spawnFailingChild("matching-hopeless")
        termProbe.watch(matchingChild)
        matchingChild ! FailChild(
          HopelessAssociation(h.localAddr, h.remoteAddr, Some(uidActive), new RuntimeException("active-uid-failed")))
        termProbe.expectTerminated(matchingChild, 3.seconds.dilated)
        activeWriterTermProbe.expectTerminated(activeWriter, 3.seconds.dilated)
        quarantineProbe.expectMsg(3.seconds.dilated, QuarantinedEvent(h.remoteAddr, uidActive.toLong))
        awaitAssert {
          h.manager.endpoints.writableEndpointWithPolicyFor(h.remoteAddr) should matchPattern {
            case Some(Quarantined(`uidActive`, _)) =>
          }
        }

        // Case C: active read-only incarnation (uid3) prevents HopelessAssociation(Some(uidOld2)) from
        // clobbering the address policy into Quarantined or arming probe-restore.
        val uidOld2 = 97
        val uidRo = 98
        val (roHandle, _, _) = h.newHandle(uidRo)
        h.managerRef ! Transport.InboundAssociation(roHandle)
        val (roActor, _) = h.manager.endpoints.readOnlyEndpointFor(h.remoteAddr).getOrElse(fail("expected roActor"))
        h.manager.endpoints.writableEndpointWithPolicyFor(h.remoteAddr) should ===(None)

        val staleChild3 = h.spawnFailingChild("stale-hopeless-with-ro")
        termProbe.watch(staleChild3)
        staleChild3 ! FailChild(
          HopelessAssociation(h.localAddr, h.remoteAddr, Some(uidOld2), new RuntimeException("old-uid2-failed")))
        termProbe.expectTerminated(staleChild3, 3.seconds.dilated)
        quarantineProbe.expectMsg(3.seconds.dilated, QuarantinedEvent(h.remoteAddr, uidOld2.toLong))
        h.manager.endpoints.readOnlyEndpointFor(h.remoteAddr) should ===(Some((roActor, uidRo)))
        h.manager.endpoints.writableEndpointWithPolicyFor(h.remoteAddr) should ===(None)
        h.manager.endpoints.quarantinedUidToRestore(h.remoteAddr) should ===(None)
        h.manager.endpoints.isQuarantined(h.remoteAddr, uidOld2) should ===(true)
      }
    }

    "recover paused writer reader when GotUid arrives after Failed(ro) cleared addressToReadonly" in {
      // Case 1: same-UID GotUid with ro1 not having dispatched messages -> ResumeReading
      withEndpointManager("gotuid-after-failed-ro-resume") { h =>
        val writerProbe = TestProbe()(h.remoteSys)
        val uid1 = 101
        val (handle1, armGate1, gate1) = h.newHandle(uid1)

        h.manager.endpoints.registerWritableEndpoint(h.remoteAddr, Some(uid1), writerProbe.ref)
        val ro1 = h.establishReadOnlyHandoff(writerProbe, handle1)

        // Drive real supervision Failed(ro1) -> markAsFailed(ro1) before Terminated(ro1) arrives.
        h.failReadOnlyBeforeTerminated(ro1, handle1, armGate1, gate1)
        h.manager.endpoints.readOnlyEndpointFor(h.remoteAddr) should ===(None)

        h.managerRef.tell(ReliableDeliverySupervisor.GotUid(uid1, h.remoteAddr), writerProbe.ref)
        writerProbe.expectMsg(3.seconds.dilated, EndpointWriter.ResumeReading)
        gate1.countDown()
      }

      // Case 2: same-UID GotUid with ro1 having dispatched messages -> Reconnect (preserves ordering)
      withEndpointManager("gotuid-after-failed-ro-reconnect") { h =>
        val writerProbe = TestProbe()(h.remoteSys)
        val uid1 = 102
        val (handle1, armGate1, gate1) = h.newHandle(uid1)
        handle1.inboundMessageDispatched.set(true)

        h.manager.endpoints.registerWritableEndpoint(h.remoteAddr, Some(uid1), writerProbe.ref)
        val ro1 = h.establishReadOnlyHandoff(writerProbe, handle1)

        h.failReadOnlyBeforeTerminated(ro1, handle1, armGate1, gate1)
        h.managerRef.tell(ReliableDeliverySupervisor.GotUid(uid1, h.remoteAddr), writerProbe.ref)
        writerProbe.expectMsg(3.seconds.dilated, ReliableDeliverySupervisor.Reconnect)
        gate1.countDown()
      }

      // Case 3: cross-UID GotUid with ro1 having dispatched messages for old uid1 -> ResumeReading for new uid2
      withEndpointManager("gotuid-after-failed-ro-cross-uid") { h =>
        val writerProbe = TestProbe()(h.remoteSys)
        val uid1 = 103
        val uid2 = 104
        val (handle1, armGate1, gate1) = h.newHandle(uid1)
        handle1.inboundMessageDispatched.set(true)

        h.manager.endpoints.registerWritableEndpoint(h.remoteAddr, Some(uid1), writerProbe.ref)
        val ro1 = h.establishReadOnlyHandoff(writerProbe, handle1)

        h.failReadOnlyBeforeTerminated(ro1, handle1, armGate1, gate1)
        h.managerRef.tell(ReliableDeliverySupervisor.GotUid(uid2, h.remoteAddr), writerProbe.ref)
        writerProbe.expectMsg(3.seconds.dilated, EndpointWriter.ResumeReading)
        gate1.countDown()
      }

      // Case 4 (Path A): ro1 dispatched -> Failed(ro1) -> handle2 enters pendingReadHandoffs(writer) ->
      // Terminated(ro1) copies dispatched flag to handle2 -> GotUid(uid1) resolves pendingReadHandoffs -> Reconnect
      withEndpointManager("gotuid-pending-handoff-dispatched-after-terminated") { h =>
        val writerProbe = TestProbe()(h.remoteSys)
        val termProbe = TestProbe()(h.remoteSys)
        val uid1 = 105
        val (handle1, armGate1, gate1) = h.newHandle(uid1)
        handle1.inboundMessageDispatched.set(true)
        val (handle2, _, _) = h.newHandle(uid1)

        h.manager.endpoints.registerWritableEndpoint(h.remoteAddr, Some(uid1), writerProbe.ref)
        val ro1 = h.establishReadOnlyHandoff(writerProbe, handle1)
        h.failReadOnlyBeforeTerminated(ro1, handle1, armGate1, gate1)

        h.managerRef ! Transport.InboundAssociation(handle2)
        writerProbe.expectMsgType[EndpointWriter.StopReading](3.seconds.dilated)
        writerProbe.expectMsg(3.seconds.dilated, ReliableDeliverySupervisor.Ungate)

        termProbe.watch(ro1)
        gate1.countDown()
        termProbe.expectTerminated(ro1, 3.seconds.dilated)
        awaitAssert {
          handle2.inboundMessageDispatched.get() should ===(true)
        }

        h.managerRef.tell(ReliableDeliverySupervisor.GotUid(uid1, h.remoteAddr), writerProbe.ref)
        writerProbe.expectMsg(3.seconds.dilated, ReliableDeliverySupervisor.Reconnect)
      }

      // Case 5 (Path B): ro1 dispatched -> Failed(ro1) -> handle2 enters pendingReadHandoffs(writer) ->
      // GotUid(uid1) arrives BEFORE Terminated(ro1) -> must send Reconnect (not ResumeReading)
      withEndpointManager("gotuid-pending-handoff-dispatched-before-terminated") { h =>
        val writerProbe = TestProbe()(h.remoteSys)
        val uid1 = 106
        val (handle1, armGate1, gate1) = h.newHandle(uid1)
        handle1.inboundMessageDispatched.set(true)
        val (handle2, _, _) = h.newHandle(uid1)

        h.manager.endpoints.registerWritableEndpoint(h.remoteAddr, Some(uid1), writerProbe.ref)
        val ro1 = h.establishReadOnlyHandoff(writerProbe, handle1)
        h.failReadOnlyBeforeTerminated(ro1, handle1, armGate1, gate1)

        h.managerRef ! Transport.InboundAssociation(handle2)
        writerProbe.expectMsgType[EndpointWriter.StopReading](3.seconds.dilated)
        writerProbe.expectMsg(3.seconds.dilated, ReliableDeliverySupervisor.Ungate)

        h.managerRef.tell(ReliableDeliverySupervisor.GotUid(uid1, h.remoteAddr), writerProbe.ref)
        writerProbe.expectMsg(3.seconds.dilated, ReliableDeliverySupervisor.Reconnect)
        gate1.countDown()
        writerProbe.expectNoMessage(200.millis)
      }
    }

    "drop a same-UID pending read handoff and resume the writer's reader when GotUid arrives first" in {
      withEndpointManager("gotuid-drops-pending-handoff") { h =>
        val writerProbe = TestProbe()(h.remoteSys)
        val uid1 = 107
        val (handle1, _, _) = h.newHandle(uid1)

        h.manager.endpoints.registerWritableEndpoint(h.remoteAddr, Some(uid1), writerProbe.ref)
        h.managerRef ! Transport.InboundAssociation(handle1)
        val stop = writerProbe.expectMsgType[EndpointWriter.StopReading](3.seconds.dilated)
        writerProbe.expectMsg(3.seconds.dilated, ReliableDeliverySupervisor.Ungate)
        h.manager.pendingReadHandoffs.get(writerProbe.ref) should ===(Some(handle1))
        h.wasDisassociated(handle1) should ===(false)

        // The writer reconnected before its reader answered StopReading: the manager keeps the fresh
        // outbound reader and disassociates the pending inbound handle itself.
        h.managerRef.tell(ReliableDeliverySupervisor.GotUid(uid1, h.remoteAddr), writerProbe.ref)
        writerProbe.expectMsg(3.seconds.dilated, EndpointWriter.ResumeReading)
        h.wasDisassociated(handle1) should ===(true)
        h.manager.pendingReadHandoffs.contains(writerProbe.ref) should ===(false)

        // The late StoppedReading for the dropped handoff must not create a read-only endpoint.
        stop.replyTo ! EndpointWriter.StoppedReading(writerProbe.ref)
        h.manager.endpoints.readOnlyEndpointFor(h.remoteAddr) should ===(None)
        h.manager.endpoints.writableEndpointWithPolicyFor(h.remoteAddr) should ===(
          Some(Pass(writerProbe.ref, Some(uid1))))
      }
    }

    "log a warning when rejecting an inbound association or an outbound GotUid for a stale-fenced UID" in {
      withEndpointManager("stale-fence-warnings") { h =>
        val writerProbe = TestProbe()(h.remoteSys)
        val staleUid = 108
        val newUid = 109

        // The writer reconnects to a restarted peer: GotUid(newUid) fences staleUid.
        h.manager.endpoints.registerWritableEndpoint(h.remoteAddr, Some(staleUid), writerProbe.ref)
        h.managerRef.tell(ReliableDeliverySupervisor.GotUid(newUid, h.remoteAddr), writerProbe.ref)
        h.manager.endpoints.isStaleUid(h.remoteAddr, staleUid) should ===(true)

        val (staleHandle, _, _) = h.newHandle(staleUid)
        EventFilter
          .warning(pattern = s"Rejecting inbound association from .* with UID \\[$staleUid\\].*superseded",
            occurrences = 1)
          .intercept {
            h.managerRef ! Transport.InboundAssociation(staleHandle)
          }(h.remoteSys)
        h.wasDisassociated(staleHandle) should ===(true)
        h.manager.endpoints.writableEndpointWithPolicyFor(h.remoteAddr) should ===(
          Some(Pass(writerProbe.ref, Some(newUid))))

        EventFilter
          .warning(pattern = s"Outbound association to .* reached UID \\[$staleUid\\].*gated", occurrences = 1)
          .intercept {
            h.managerRef.tell(ReliableDeliverySupervisor.GotUid(staleUid, h.remoteAddr), writerProbe.ref)
          }(h.remoteSys)
        h.manager.endpoints.writableEndpointWithPolicyFor(h.remoteAddr) should matchPattern {
          case Some(Gated(_)) =>
        }
        h.manager.endpoints.isQuarantined(h.remoteAddr, staleUid) should ===(false)
      }
    }

    "preserve single resumption owner and dispatched flag when a new read-only endpoint replaces a failed one before Terminated" in {
      // Sub-case A: ro1 dispatched -> Failed(ro1) -> ro2 created (not dispatched) -> ro2 stops first -> Reconnect
      withEndpointManager("single-owner-ro1-dispatched") { h =>
        val writerProbe = TestProbe()(h.remoteSys)
        val uid1 = 111
        val (handle1, armGate1, gate1) = h.newHandle(uid1)
        handle1.inboundMessageDispatched.set(true)
        val (handle2, _, _) = h.newHandle(uid1)

        h.manager.endpoints.registerWritableEndpoint(h.remoteAddr, Some(uid1), writerProbe.ref)
        val ro1 = h.establishReadOnlyHandoff(writerProbe, handle1)

        h.failReadOnlyBeforeTerminated(ro1, handle1, armGate1, gate1)
        val ro2 = h.establishReadOnlyHandoff(writerProbe, handle2)
        ro2 should not be ro1

        // Stop ro2 while ro1 is still held before Terminated; ro2 inherited ro1's dispatched flag -> Reconnect.
        h.remoteSys.stop(ro2)
        writerProbe.expectMsg(3.seconds.dilated, ReliableDeliverySupervisor.Reconnect)
        gate1.countDown()
      }

      // Sub-case B: ro1 not dispatched -> Failed(ro1) -> ro2 created (dispatched) -> Failed(ro2) ->
      // Terminated(ro1) arrives first (must NOT send ResumeReading) -> Terminated(ro2) -> Reconnect
      withEndpointManager("single-owner-ro2-dispatched") { h =>
        val writerProbe = TestProbe()(h.remoteSys)
        val termProbe = TestProbe()(h.remoteSys)
        val uid1 = 112
        val (handle1, armGate1, gate1) = h.newHandle(uid1)
        val (handle2, armGate2, gate2) = h.newHandle(uid1)
        handle2.inboundMessageDispatched.set(true)

        h.manager.endpoints.registerWritableEndpoint(h.remoteAddr, Some(uid1), writerProbe.ref)
        val ro1 = h.establishReadOnlyHandoff(writerProbe, handle1)
        h.failReadOnlyBeforeTerminated(ro1, handle1, armGate1, gate1)

        val ro2 = h.establishReadOnlyHandoff(writerProbe, handle2)
        h.failReadOnlyBeforeTerminated(ro2, handle2, armGate2, gate2)

        termProbe.watch(ro1)
        gate1.countDown()
        termProbe.expectTerminated(ro1, 3.seconds.dilated)
        writerProbe.expectNoMessage(200.millis)

        gate2.countDown()
        writerProbe.expectMsg(3.seconds.dilated, ReliableDeliverySupervisor.Reconnect)
      }
    }

    "not resurrect a failed read-only endpoint or clear quarantinedUidToRestore on late TookOver" in {
      withEndpointManager("late-tookover-after-failed-ro", usePassiveConnections = false) { h =>
        val uid0 = 120
        val uid1 = 121
        val postStopGate = new CountDownLatch(1)
        val termProbe = TestProbe()(h.remoteSys)
        val (handle2, _, _) = h.newHandle(uid1)

        // Register a real child actor as the read-only endpoint so real InboundAssociation(handle2)
        // populates pendingReadHandoffs and real supervisorStrategy(ShutDownAssociation) removes it
        // while postStopGate holds Terminated until the late TookOver has been processed.
        val ro1 = h.spawnFailingChild("ro-late-tookover", postStopGate = Some(postStopGate))
        h.manager.endpoints.registerReadOnlyEndpoint(h.remoteAddr, ro1, uid1)

        h.managerRef ! Transport.InboundAssociation(handle2)
        h.manager.pendingReadHandoffs.get(ro1) should ===(Some(handle2))

        termProbe.watch(ro1)
        ro1 ! FailChild(ShutDownAssociation(h.localAddr, h.remoteAddr, new RuntimeException("ro1 shutdown")))
        awaitAssert {
          h.manager.endpoints.readOnlyEndpointFor(h.remoteAddr) should ===(None)
          h.manager.endpoints.isReadOnly(ro1) should ===(false)
        }

        h.managerRef ! Quarantine(h.remoteAddr, Some(uid0))
        h.manager.endpoints.quarantinedUidToRestore(h.remoteAddr) should ===(Some(uid0))

        // Late TookOver arrives after ro1 was already removed by supervisorStrategy -> markAsFailed.
        h.managerRef ! EndpointWriter.TookOver(ro1, handle2)
        h.manager.endpoints.readOnlyEndpointFor(h.remoteAddr) should ===(None)
        h.manager.endpoints.quarantinedUidToRestore(h.remoteAddr) should ===(Some(uid0))
        h.manager.pendingReadHandoffs.contains(ro1) should ===(false)

        postStopGate.countDown()
        termProbe.expectTerminated(ro1, 3.seconds.dilated)
      }
    }

    "fold prior dispatched resumption owners into an active read-only endpoint on GotUid" in {
      withEndpointManager("gotuid-active-ro-fold-prior-owner") { h =>
        val writerProbe = TestProbe()(h.remoteSys)
        val uid1 = 133
        val (handle1, armGate1, gate1) = h.newHandle(uid1)
        handle1.inboundMessageDispatched.set(true)
        val (handle2, _, _) = h.newHandle(uid1)

        h.manager.endpoints.registerWritableEndpoint(h.remoteAddr, Some(uid1), writerProbe.ref)
        val ro1 = h.establishReadOnlyHandoff(writerProbe, handle1)

        // Real Failed(ro1) removes ro1 from addressToReadonly while ro2 is established without dispatched=true.
        h.failReadOnlyBeforeTerminated(ro1, handle1, armGate1, gate1)
        val ro2 = h.establishReadOnlyHandoff(writerProbe, handle2)

        // GotUid arrives while ro2 is active: preserves ro2's ownership and folded dispatched flag.
        h.managerRef.tell(ReliableDeliverySupervisor.GotUid(uid1, h.remoteAddr), writerProbe.ref)
        writerProbe.expectNoMessage(100.millis)

        // Stopping ro2 must trigger Reconnect because ro1's dispatched flag was folded into ro2.
        h.remoteSys.stop(ro2)
        writerProbe.expectMsg(3.seconds.dilated, ReliableDeliverySupervisor.Reconnect)
        gate1.countDown()
      }
    }

  }

}
