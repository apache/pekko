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

package org.apache.pekko.io

import java.net.InetAddress
import java.util.concurrent.atomic.AtomicLong

import scala.concurrent.duration._

import org.apache.pekko
import pekko.io.dns.ARecord
import pekko.io.dns.CachePolicy.Ttl
import pekko.io.dns.DnsProtocol
import pekko.io.dns.DnsProtocol.Ip

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class SimpleDnsCacheSpec extends AnyWordSpec with Matchers {
  "Cache" should {
    "not reply with expired but not yet swept out entries" in {
      val localClock = new AtomicLong(0)
      val cache: SimpleDnsCache = new SimpleDnsCache() {
        override protected def clock() = localClock.get
      }
      val ttl = Ttl.fromPositive(5000.millis)
      val cacheEntry = DnsProtocol.Resolved(
        "test.local",
        Seq(ARecord("test.local", ttl, InetAddress.getByName("127.0.0.1"))))
      cache.put(("test.local", Ip()), cacheEntry, ttl)

      cache.cached(DnsProtocol.Resolve("test.local")) should ===(Some(cacheEntry))
      localClock.set(4999)
      cache.cached(DnsProtocol.Resolve("test.local")) should ===(Some(cacheEntry))
      localClock.set(5000)
      cache.cached(DnsProtocol.Resolve("test.local")) should ===(None)
    }

    "sweep out expired entries on cleanup()" in {
      val localClock = new AtomicLong(0)
      val cache: SimpleDnsCache = new SimpleDnsCache() {
        override protected def clock() = localClock.get
      }
      val ttl = Ttl.fromPositive(5000.millis)
      val cacheEntry =
        DnsProtocol.Resolved(
          "test.local",
          Seq(ARecord("test.local", ttl, InetAddress.getByName("127.0.0.1"))))
      cache.put(("test.local", Ip()), cacheEntry, ttl)

      cache.cached(DnsProtocol.Resolve("test.local")) should ===(Some(cacheEntry))
      localClock.set(5000)
      cache.cached(DnsProtocol.Resolve("test.local")) should ===(None)
      localClock.set(0)
      cache.cached(DnsProtocol.Resolve("test.local")) should ===(Some(cacheEntry))
      localClock.set(5000)
      cache.cleanup()
      cache.cached(DnsProtocol.Resolve("test.local")) should ===(None)
      localClock.set(0)
      cache.cached(DnsProtocol.Resolve("test.local")) should ===(None)
    }

    "drop a specific key" in {
      val localClock = new AtomicLong(0)
      val cache: SimpleDnsCache = new SimpleDnsCache() {
        override protected def clock() = localClock.get
      }
      val ttl = Ttl.fromPositive(5000.millis)
      val cacheEntry1 =
        DnsProtocol.Resolved("test.local", Seq(ARecord("test.local", ttl, InetAddress.getByName("127.0.0.1"))))
      cache.put(("test.local", Ip()), cacheEntry1, ttl)
      val cacheEntry2 =
        DnsProtocol.Resolved("example.com", Seq(ARecord("example.com", ttl, InetAddress.getByName("127.0.0.1"))))
      cache.put(("example.com", Ip()), cacheEntry2, ttl)
      cache.drop(("example.com", Ip()))
      cache.cached(DnsProtocol.Resolve("example.com")) should ===(None)
      cache.cached(DnsProtocol.Resolve("test.local")) should ===(Some(cacheEntry1))

      // the dropped key can be cached again
      cache.put(("example.com", Ip()), cacheEntry2, ttl)
      cache.cached(DnsProtocol.Resolve("example.com")) should ===(Some(cacheEntry2))

      // dropping a key that isn't cached is a no-op
      cache.drop(("unknown.local", Ip()))
      cache.cached(DnsProtocol.Resolve("test.local")) should ===(Some(cacheEntry1))
    }

    "sweep out all expired entries sharing the same expiry timestamp on cleanup()" in {
      val localClock = new AtomicLong(0)
      val cache: SimpleDnsCache = new SimpleDnsCache() {
        override protected def clock() = localClock.get
      }
      val ttl = Ttl.fromPositive(5000.millis)
      val entry1 =
        DnsProtocol.Resolved("test.local", Seq(ARecord("test.local", ttl, InetAddress.getByName("127.0.0.1"))))
      val entry2 =
        DnsProtocol.Resolved("example.com", Seq(ARecord("example.com", ttl, InetAddress.getByName("127.0.0.1"))))
      val entry3 =
        DnsProtocol.Resolved("example.com", Seq.empty)

      cache.put(("test.local", Ip()), entry1, ttl)
      cache.put(("example.com", Ip()), entry2, ttl)
      cache.put(("example.com", DnsProtocol.Srv), entry3, ttl)

      localClock.set(5000)
      cache.cleanup()

      // Rewind clock to verify every colliding key was actually removed from the underlying map
      localClock.set(0)
      cache.cached(DnsProtocol.Resolve("test.local", Ip())) should ===(None)
      cache.cached(DnsProtocol.Resolve("example.com", Ip())) should ===(None)
      cache.cached(DnsProtocol.Resolve("example.com", DnsProtocol.Srv)) should ===(None)
    }

  }

  // TODO test that the old protocol is converted correctly
}
