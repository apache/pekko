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
import pekko.remote.transport.{ AssociationHandle, TestAssociationHandle, TestTransport }
import pekko.testkit._
import pekko.util.ByteString

@nowarn("msg=deprecated")
class TestTransportSpec extends PekkoSpec with DefaultTimeout with ImplicitSender {

  val addressA: Address = Address("test", "testsytemA", "testhostA", 4321)
  val addressB: Address = Address("test", "testsytemB", "testhostB", 5432)
  val nonExistingAddress = Address("test", "nosystem", "nohost", 0)

  private class AssociationFixture {
    val registry = new AssociationRegistry
    val transportA = new TestTransport(addressA, registry)
    val transportB = new TestTransport(addressB, registry)
    private val inboundProbeB = TestProbe()

    Await.result(transportA.listen, timeout.duration)._2.success(ActorAssociationEventListener(self))
    Await.result(transportB.listen, timeout.duration)._2.success(ActorAssociationEventListener(inboundProbeB.ref))
    awaitCond(registry.transportsReady(addressA, addressB))

    // Starts an association from A to B and registers B's read handler, but not A's,
    // so the association is not activated yet.
    def startAssociation(probeB: TestProbe): (TestAssociationHandle, TestAssociationHandle) = {
      val associateFuture = transportA.associate(addressB)
      val handleB = inboundProbeB.expectMsgPF(timeout.duration) {
        case InboundAssociation(handle) if handle.remoteAddress == addressA => handle
      }
      handleB.readHandlerPromise.success(ActorHandleEventListener(probeB.ref))
      val handleA = Await.result(associateFuture, timeout.duration)
      (handleA.asInstanceOf[TestAssociationHandle], handleB.asInstanceOf[TestAssociationHandle])
    }

    // Establishes an association from A to B and waits until it is activated.
    def associate(probeA: TestProbe, probeB: TestProbe): (TestAssociationHandle, TestAssociationHandle) = {
      val (handleA, handleB) = startAssociation(probeB)
      handleA.readHandlerPromise.success(ActorHandleEventListener(probeA.ref))
      awaitCond(registry.getRemoteReadHandlerFor(handleA).isDefined)
      (handleA, handleB)
    }
  }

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

    "publish an association only once both directions are writable" in {
      val f = new AssociationFixture
      import f._
      val probeA = TestProbe()
      val probeB = TestProbe()

      // Publication order guarantee: once getRemoteReadHandlerFor is defined, both directions are writable.
      val (handleA, handleB) = associate(probeA, probeB)
      handleA.write(ByteString("a1")) should ===(true)
      handleB.write(ByteString("b1")) should ===(true)
      probeB.expectMsg(InboundPayload(ByteString("a1")))
      probeA.expectMsg(InboundPayload(ByteString("b1")))
      awaitCond(registry.existsAssociation(addressA, addressB))
      registry.activeBindingCount should ===(1)
    }

    "keep a newer association when an older one between the same addresses disassociates" in {
      val f = new AssociationFixture
      import f._
      val probeA1 = TestProbe()
      val probeB1 = TestProbe()
      val probeA2 = TestProbe()
      val probeB2 = TestProbe()

      val (handleA1, handleB1) = associate(probeA1, probeB1)
      // Establish a second association between the same (addressA, addressB) before the first disassociates.
      val (handleA2, handleB2) = associate(probeA2, probeB2)
      registry.activeBindingCount should ===(2)

      // Disassociating the first association must only notify peer 1, prune binding 1, and preserve association 2.
      handleA1.disassociate("first association closed", log)
      probeB1.expectMsgType[Disassociated]
      probeB2.expectNoMessage(100.millis)
      probeA2.expectNoMessage(100.millis)
      registry.getRemoteReadHandlerFor(handleA1) should ===(None)
      registry.activeBindingCount should ===(1)

      // Repeat disassociation on peer 1 must be an idempotent no-op and must not evict association 2.
      handleB1.disassociate("first peer cleanup", log)
      probeA1.expectNoMessage(100.millis)
      registry.existsAssociation(addressA, addressB) should ===(true)
      registry.activeBindingCount should ===(1)

      handleA2.write(ByteString("a2")) should ===(true)
      handleB2.write(ByteString("b2")) should ===(true)
      probeB2.expectMsg(InboundPayload(ByteString("a2")))
      probeA2.expectMsg(InboundPayload(ByteString("b2")))
    }

    "restore an older association when a newer one between the same addresses disassociates first" in {
      val f = new AssociationFixture
      import f._
      val probeA = TestProbe()
      val probeB = TestProbe()

      // Both associations share structurally equal ActorHandleEventListener values.
      val (olderHandleA, _) = associate(probeA, probeB)
      val (newerHandleA, _) = associate(probeA, probeB)
      registry.activeBindingCount should ===(2)

      newerHandleA.disassociate("newer association closed while older stays active", log)
      probeB.expectMsgType[Disassociated]
      registry.existsAssociation(addressA, addressB) should ===(true)
      registry.activeBindingCount should ===(1)
      olderHandleA.write(ByteString("still-alive")) should ===(true)
      probeB.expectMsg(InboundPayload(ByteString("still-alive")))

      olderHandleA.disassociate("older association closed", log)
      probeB.expectMsgType[Disassociated]
      registry.existsAssociation(addressA, addressB) should ===(false)
      registry.activeBindingCount should ===(0)
    }

    "not activate an association that disassociated before its local read handler was registered" in {
      val f = new AssociationFixture
      import f._
      val probeA = TestProbe()
      val probeB = TestProbe()

      val (handleA, _) = startAssociation(probeB)
      handleA.disassociate("aborted before local reader registered", log)
      handleA.readHandlerPromise.success(ActorHandleEventListener(probeA.ref))
      probeB.expectNoMessage(100.millis)
      registry.existsAssociation(addressA, addressB) should ===(false)
      registry.activeBindingCount should ===(0)

      // A write that got past the `writable` check before the disassociate must return false instead of throwing.
      handleA.writable = true
      handleA.write(ByteString("after-close-race")) should ===(false)
    }

    "invalidate handles and fence pending activations on reset" in {
      val f = new AssociationFixture
      import f._
      val probeA = TestProbe()
      val probeB = TestProbe()
      val pendingProbeA = TestProbe()
      val pendingProbeB = TestProbe()

      val (handleA, handleB) = associate(probeA, probeB)
      val (pendingHandleA, _) = startAssociation(pendingProbeB)

      registry.reset()
      handleA.writable should ===(false)
      handleB.writable should ===(false)
      // A write that got past the `writable` check before the reset must return false instead of throwing.
      handleA.writable = true
      handleA.write(ByteString("after-reset-race")) should ===(false)

      // Completing a pre-reset local reader promise after reset() must not publish into the new generation.
      pendingHandleA.readHandlerPromise.success(ActorHandleEventListener(pendingProbeA.ref))
      pendingProbeB.expectNoMessage(100.millis)
      registry.existsAssociation(addressA, addressB) should ===(false)
      registry.activeBindingCount should ===(0)
    }

    "make both handles writable when activating a pair that is not tracked by the registry" in {
      val registry = new AssociationRegistry
      val transportA = new TestTransport(addressA, registry)
      val transportB = new TestTransport(addressB, registry)
      val probeA = TestProbe()
      val probeB = TestProbe()

      // Handles built directly, rather than by TestTransport.associate, have no binding in the registry.
      val handleA = TestAssociationHandle(addressA, addressB, transportA, inbound = false)
      val handleB = TestAssociationHandle(addressB, addressA, transportB, inbound = true)
      handleA.writable = false
      handleB.writable = false

      registry.activateHandlePair(
        handleA,
        handleB,
        (ActorHandleEventListener(probeA.ref), ActorHandleEventListener(probeB.ref)))
      handleA.writable should ===(true)
      handleB.writable should ===(true)
      registry.existsAssociation(addressA, addressB) should ===(true)
      registry.activeBindingCount should ===(0)

      handleA.write(ByteString("a")) should ===(true)
      handleB.write(ByteString("b")) should ===(true)
      probeB.expectMsg(InboundPayload(ByteString("a")))
      probeA.expectMsg(InboundPayload(ByteString("b")))

      handleA.disassociate("untracked association closed", log)
      probeB.expectMsgType[Disassociated]
      registry.existsAssociation(addressA, addressB) should ===(false)
    }

  }

}
