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

import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.{ Address, Props }
import pekko.remote.EndpointManager._
import pekko.testkit.PekkoSpec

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

    "retain all non-expired quarantined and refused UIDs for an address and distinguish probe restore from stale-UID fencing" in {
      val reg = new EndpointRegistry
      val expired = Deadline.now - 1.second
      val activeDeadline = Deadline.now + 30.minutes

      // Explicit quarantine sets quarantinedUidToRestore while probing (Pass(_, None)),
      // and retains uid 42 even after a newer stale uid 43 is fenced.
      reg.markAsQuarantined(address1, 42, activeDeadline)
      reg.quarantinedUidToRestore(address1) should ===(Some(42))

      reg.registerWritableEndpoint(address1, None, actorA)
      reg.quarantinedUidToRestore(address1) should ===(Some(42))

      // Confirming a restarted UID clears probe-restore quarantine while keeping uid 42 refused.
      reg.registerWritableEndpointUid(address1, 43)
      reg.quarantinedUidToRestore(address1) should ===(None)
      reg.isQuarantined(address1, 42) should ===(true)

      // Fencing uid 43 when uid 44 replaces it must not erase uid 42's quarantine, nor set probe-restore quarantine.
      reg.unregisterEndpoint(actorA)
      reg.registerWritableEndpointRefuseUid(address1, 43, expired)
      reg.registerWritableEndpoint(address1, Some(44), actorB)
      reg.quarantinedUidToRestore(address1) should ===(None)
      reg.isQuarantined(address1, 42) should ===(true)
      reg.isQuarantined(address1, 43) should ===(true)
      reg.isQuarantined(address1, 44) should ===(false)

      // Pruning drops expired uid 43 while preserving active uid 42 in both isQuarantined and refuseUid.
      reg.prune()
      reg.isQuarantined(address1, 42) should ===(true)
      reg.isQuarantined(address1, 43) should ===(false)
      reg.refuseUid(address1) should ===(Some(42))

      // Plain stale-UID fencing without markAsQuarantined never sets quarantinedUidToRestore.
      reg.registerWritableEndpointRefuseUid(address2, 99, activeDeadline)
      reg.quarantinedUidToRestore(address2) should ===(None)
      reg.isQuarantined(address2, 99) should ===(true)
    }

    "distinguish explicit quarantine from stale-UID fencing and suppress probe-restore when a confirmed read-only incarnation is active" in {
      val reg = new EndpointRegistry
      val expired = Deadline.now - 1.second
      val activeDeadline = Deadline.now + 30.minutes

      // Explicit quarantine marks both isQuarantined and isExplicitlyQuarantined, whereas fencing only marks isQuarantined.
      reg.markAsQuarantined(address1, 42, activeDeadline)
      reg.registerWritableEndpointRefuseUid(address1, 43, activeDeadline)
      reg.markUidAsQuarantined(address1, 41, expired)
      reg.isQuarantined(address1, 41) should ===(true)
      reg.isExplicitlyQuarantined(address1, 41) should ===(true)
      reg.isQuarantined(address1, 42) should ===(true)
      reg.isExplicitlyQuarantined(address1, 42) should ===(true)
      reg.isQuarantined(address1, 43) should ===(true)
      reg.isExplicitlyQuarantined(address1, 43) should ===(false)

      reg.prune()
      reg.isQuarantined(address1, 41) should ===(false)
      reg.isExplicitlyQuarantined(address1, 41) should ===(false)
      reg.isExplicitlyQuarantined(address1, 42) should ===(true)

      // When a confirmed read-only incarnation is active (e.g. use-passive-connections = off),
      // markUidAsQuarantined for an older UID must not arm probe-restore or disturb the read-only endpoint.
      reg.removePolicy(address1)
      reg.registerReadOnlyEndpoint(address1, actorA, 44)
      reg.markUidAsQuarantined(address1, 40, activeDeadline)
      reg.isExplicitlyQuarantined(address1, 40) should ===(true)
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

}
