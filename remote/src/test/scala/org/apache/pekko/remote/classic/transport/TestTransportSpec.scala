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

package org.apache.pekko.remote.classic.transport

import scala.annotation.nowarn
import scala.concurrent._
import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.Address
import pekko.remote.transport.AssociationHandle.{ ActorHandleEventListener, Disassociated, InboundPayload }
import pekko.remote.transport.TestTransport._
import pekko.remote.transport.Transport._
import pekko.remote.transport.{ AssociationHandle, TestTransport }
import pekko.testkit._
import pekko.util.ByteString

@nowarn("msg=deprecated")
class TestTransportSpec extends PekkoSpec with DefaultTimeout with ImplicitSender {

  val addressA: Address = Address("test", "testsytemA", "testhostA", 4321)
  val addressB: Address = Address("test", "testsytemB", "testhostB", 5432)
  val nonExistingAddress = Address("test", "nosystem", "nohost", 0)

  "TestTransport" must {

    "return an Address and promise when listen is called and log calls" in {
      val registry = new AssociationRegistry
      val transportA = new TestTransport(addressA, registry)

      val result = Await.result(transportA.listen, timeout.duration)

      result._1 should ===(addressA)
      result._2 should not be null

      registry.logSnapshot.exists {
        case ListenAttempt(address) => address == addressA
        case _                      => false
      } should ===(true)
    }

    "associate successfully with another TestTransport and log" in {
      val registry = new AssociationRegistry
      val transportA = new TestTransport(addressA, registry)
      val transportB = new TestTransport(addressB, registry)

      // Must complete the returned promise to receive events
      Await.result(transportA.listen, timeout.duration)._2.success(ActorAssociationEventListener(self))
      Await.result(transportB.listen, timeout.duration)._2.success(ActorAssociationEventListener(self))

      awaitCond(registry.transportsReady(addressA, addressB))

      transportA.associate(addressB)
      expectMsgPF(timeout.duration, "Expect InboundAssociation from A") {
        case InboundAssociation(handle) if handle.remoteAddress == addressA =>
      }

      registry.logSnapshot.contains(AssociateAttempt(addressA, addressB)) should ===(true)
    }

    "fail to associate with nonexisting address" in {
      val registry = new AssociationRegistry
      val transportA = new TestTransport(addressA, registry)

      Await.result(transportA.listen, timeout.duration)._2.success(ActorAssociationEventListener(self))

      // TestTransport throws IllegalAssociationException when trying to associate with non-existing system
      intercept[InvalidAssociationException] {
        Await.result(transportA.associate(nonExistingAddress), timeout.duration)
      }

    }

    "emulate sending PDUs and logs write" in {
      val registry = new AssociationRegistry
      val transportA = new TestTransport(addressA, registry)
      val transportB = new TestTransport(addressB, registry)

      Await.result(transportA.listen, timeout.duration)._2.success(ActorAssociationEventListener(self))
      Await.result(transportB.listen, timeout.duration)._2.success(ActorAssociationEventListener(self))

      awaitCond(registry.transportsReady(addressA, addressB))

      val associate: Future[AssociationHandle] = transportA.associate(addressB)
      val handleB = expectMsgPF(timeout.duration, "Expect InboundAssociation from A") {
        case InboundAssociation(handle) if handle.remoteAddress == addressA => handle
      }

      handleB.readHandlerPromise.success(ActorHandleEventListener(self))
      val handleA = Await.result(associate, timeout.duration)

      // Initialize handles
      handleA.readHandlerPromise.success(ActorHandleEventListener(self))

      val pekkoPDU = ByteString("PekkoPDU")

      awaitCond(registry.existsAssociation(addressA, addressB))

      handleA.write(pekkoPDU)
      expectMsgPF(timeout.duration, "Expect InboundPayload from A") {
        case InboundPayload(payload) if payload == pekkoPDU =>
      }

      registry.logSnapshot.exists {
        case WriteAttempt(sender, recipient, payload) =>
          sender == addressA && recipient == addressB && payload == pekkoPDU
        case _ => false
      } should ===(true)
    }

    "emulate disassociation and log it" in {
      val registry = new AssociationRegistry
      val transportA = new TestTransport(addressA, registry)
      val transportB = new TestTransport(addressB, registry)

      Await.result(transportA.listen, timeout.duration)._2.success(ActorAssociationEventListener(self))
      Await.result(transportB.listen, timeout.duration)._2.success(ActorAssociationEventListener(self))

      awaitCond(registry.transportsReady(addressA, addressB))

      val associate: Future[AssociationHandle] = transportA.associate(addressB)
      val handleB: AssociationHandle = expectMsgPF(timeout.duration, "Expect InboundAssociation from A") {
        case InboundAssociation(handle) if handle.remoteAddress == addressA => handle
      }

      handleB.readHandlerPromise.success(ActorHandleEventListener(self))
      val handleA = Await.result(associate, timeout.duration)

      // Initialize handles
      handleA.readHandlerPromise.success(ActorHandleEventListener(self))

      awaitCond(registry.existsAssociation(addressA, addressB))

      handleA.disassociate("Test disassociation", log)

      expectMsgPF(timeout.duration) {
        case Disassociated(_) =>
      }

      awaitCond(!registry.existsAssociation(addressA, addressB))

      registry.logSnapshot.exists {
        case DisassociateAttempt(requester, remote) if requester == addressA && remote == addressB => true
        case _                                                                                     => false
      } should ===(true)
    }

    "isolate overlapping associations and prune disassociated bindings" in {
      val registry = new AssociationRegistry
      val transportA = new TestTransport(addressA, registry)
      val transportB = new TestTransport(addressB, registry)
      val inboundProbeB = TestProbe()
      val probeA1 = TestProbe()
      val probeB1 = TestProbe()
      val probeA2 = TestProbe()
      val probeB2 = TestProbe()

      Await.result(transportA.listen, timeout.duration)._2.success(ActorAssociationEventListener(self))
      Await.result(transportB.listen, timeout.duration)._2.success(ActorAssociationEventListener(inboundProbeB.ref))
      awaitCond(registry.transportsReady(addressA, addressB))

      val assoc1Future = transportA.associate(addressB)
      val handleB1 = inboundProbeB.expectMsgPF(timeout.duration) {
        case InboundAssociation(handle) if handle.remoteAddress == addressA => handle
      }
      handleB1.readHandlerPromise.success(ActorHandleEventListener(probeB1.ref))
      val handleA1 = Await.result(assoc1Future, timeout.duration)
      handleA1.readHandlerPromise.success(ActorHandleEventListener(probeA1.ref))

      val rawHandleA1 = handleA1.asInstanceOf[pekko.remote.transport.TestAssociationHandle]
      awaitCond(registry.getRemoteReadHandlerFor(rawHandleA1).isDefined)
      // Publication order guarantee: once getRemoteReadHandlerFor is defined, both directions are writable.
      registry.existsAssociation(addressA, addressB) should ===(true)
      handleA1.write(ByteString("a1")) should ===(true)
      handleB1.write(ByteString("b1")) should ===(true)
      probeB1.expectMsg(InboundPayload(ByteString("a1")))
      probeA1.expectMsg(InboundPayload(ByteString("b1")))

      // Establish a second association between the same (addressA, addressB) before the first disassociates.
      val assoc2Future = transportA.associate(addressB)
      val handleB2 = inboundProbeB.expectMsgPF(timeout.duration) {
        case InboundAssociation(handle) if handle.remoteAddress == addressA => handle
      }
      handleB2.readHandlerPromise.success(ActorHandleEventListener(probeB2.ref))
      val handleA2 = Await.result(assoc2Future, timeout.duration)
      handleA2.readHandlerPromise.success(ActorHandleEventListener(probeA2.ref))

      val rawHandleA2 = handleA2.asInstanceOf[pekko.remote.transport.TestAssociationHandle]
      awaitCond(registry.getRemoteReadHandlerFor(rawHandleA2).isDefined)
      registry.activeBindingCount should ===(2)

      // Disassociating the first association must only notify peer 1, prune binding 1, and preserve association 2.
      handleA1.disassociate("first association closed", log)
      probeB1.expectMsgType[Disassociated]
      probeB2.expectNoMessage(100.millis)
      probeA2.expectNoMessage(100.millis)
      registry.getRemoteReadHandlerFor(rawHandleA1) should ===(None)
      registry.activeBindingCount should ===(1)

      // Repeat disassociation on peer 1 must be an idempotent no-op and must not evict association 2.
      handleB1.disassociate("first peer cleanup", log)
      registry.existsAssociation(addressA, addressB) should ===(true)

      handleA2.write(ByteString("a2")) should ===(true)
      handleB2.write(ByteString("b2")) should ===(true)
      probeB2.expectMsg(InboundPayload(ByteString("a2")))
      probeA2.expectMsg(InboundPayload(ByteString("b2")))

      // Establish a third association sharing the same ActorHandleEventListener value as association 2,
      // then close the newer association first to verify listenersTable restoration and final pruning.
      val assoc3Future = transportA.associate(addressB)
      val handleB3 = inboundProbeB.expectMsgPF(timeout.duration) {
        case InboundAssociation(handle) if handle.remoteAddress == addressA => handle
      }
      handleB3.readHandlerPromise.success(ActorHandleEventListener(probeB2.ref))
      val handleA3 = Await.result(assoc3Future, timeout.duration)
      handleA3.readHandlerPromise.success(ActorHandleEventListener(probeA2.ref))

      val rawHandleA3 = handleA3.asInstanceOf[pekko.remote.transport.TestAssociationHandle]
      awaitCond(registry.getRemoteReadHandlerFor(rawHandleA3).isDefined)
      registry.activeBindingCount should ===(2)

      handleA3.disassociate("third association closed while second stays active", log)
      probeB2.expectMsgType[Disassociated]
      registry.existsAssociation(addressA, addressB) should ===(true)
      registry.activeBindingCount should ===(1)
      handleA2.write(ByteString("a2-still-alive")) should ===(true)
      probeB2.expectMsg(InboundPayload(ByteString("a2-still-alive")))

      handleA2.disassociate("second association closed", log)
      probeB2.expectMsgType[Disassociated]
      registry.existsAssociation(addressA, addressB) should ===(false)
      registry.activeBindingCount should ===(0)

      // Disassociating before local readHandlerPromise completes must prevent delayed activation.
      val assoc4Future = transportA.associate(addressB)
      val handleB4 = inboundProbeB.expectMsgPF(timeout.duration) {
        case InboundAssociation(handle) if handle.remoteAddress == addressA => handle
      }
      val probeA4 = TestProbe()
      val probeB4 = TestProbe()
      handleB4.readHandlerPromise.success(ActorHandleEventListener(probeB4.ref))
      val handleA4 = Await.result(assoc4Future, timeout.duration)
      val rawHandleA4 = handleA4.asInstanceOf[pekko.remote.transport.TestAssociationHandle]
      handleA4.disassociate("aborted before local reader registered", log)
      handleA4.readHandlerPromise.success(ActorHandleEventListener(probeA4.ref))
      probeB4.expectNoMessage(100.millis)
      registry.existsAssociation(addressA, addressB) should ===(false)
      registry.activeBindingCount should ===(0)

      // Concurrent write racing past `if (writable)` with disassociate must return false instead of throwing,
      // and reset() must invalidate active handle writability and fence stale-generation activations.
      rawHandleA4.writable = true
      handleA4.write(ByteString("after-close-race")) should ===(false)

      val assoc5Future = transportA.associate(addressB)
      val handleB5 = inboundProbeB.expectMsgPF(timeout.duration) {
        case InboundAssociation(handle) if handle.remoteAddress == addressA => handle
      }
      val probeA5 = TestProbe()
      val probeB5 = TestProbe()
      handleB5.readHandlerPromise.success(ActorHandleEventListener(probeB5.ref))
      val handleA5 = Await.result(assoc5Future, timeout.duration)
      handleA5.readHandlerPromise.success(ActorHandleEventListener(probeA5.ref))
      val rawHandleA5 = handleA5.asInstanceOf[pekko.remote.transport.TestAssociationHandle]
      val rawHandleB5 = handleB5.asInstanceOf[pekko.remote.transport.TestAssociationHandle]
      awaitCond(registry.existsAssociation(addressA, addressB))

      val assoc6Future = transportA.associate(addressB)
      val handleB6 = inboundProbeB.expectMsgPF(timeout.duration) {
        case InboundAssociation(handle) if handle.remoteAddress == addressA => handle
      }
      val probeA6 = TestProbe()
      val probeB6 = TestProbe()
      handleB6.readHandlerPromise.success(ActorHandleEventListener(probeB6.ref))
      val handleA6 = Await.result(assoc6Future, timeout.duration)

      registry.reset()
      rawHandleA5.writable should ===(false)
      rawHandleB5.writable should ===(false)
      rawHandleA5.writable = true
      handleA5.write(ByteString("after-reset-race")) should ===(false)

      // Completing pre-reset local reader promise after reset() must not publish into the new generation.
      handleA6.readHandlerPromise.success(ActorHandleEventListener(probeA6.ref))
      probeB6.expectNoMessage(100.millis)
      registry.existsAssociation(addressA, addressB) should ===(false)
      registry.activeBindingCount should ===(0)
    }

  }

}
