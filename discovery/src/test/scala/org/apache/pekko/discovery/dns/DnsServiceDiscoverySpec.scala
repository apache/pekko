/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2017-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.discovery.dns

import java.net.{ Inet6Address, InetAddress }

import scala.collection.{ immutable => im }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.ActorRef
import pekko.actor.ExtendedActorSystem
import pekko.discovery
import pekko.discovery.ServiceDiscovery
import pekko.discovery.ServiceDiscovery.DiscoveryTimeoutException
import pekko.discovery.ServiceDiscovery.{ Resolved, ResolvedTarget }
import pekko.io.SimpleDnsCache
import pekko.io.dns.CachePolicy
import pekko.io.dns.CachePolicy.Ttl
import pekko.io.dns.DnsProtocol.{ Ip, Srv }
import pekko.io.dns.{ AAAARecord, ARecord, DnsProtocol, SRVRecord }
import pekko.io.dns.internal.AsyncDnsManager.GetCache
import pekko.testkit.PekkoSpec
import pekko.testkit.TestProbe

import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

class DnsServiceDiscoverySpec extends PekkoSpec with AnyWordSpecLike with Matchers with ScalaFutures {

  private val ipResolved = DnsProtocol.Resolved(
    "cats.com",
    im.Seq(new ARecord("cats.com", Ttl.effectivelyForever, InetAddress.getByName("127.0.0.1"))))

  private val srvRequest = "_dog._snake.cats.com"
  private val srvResolved = DnsProtocol.Resolved(
    srvRequest,
    im.Seq(new SRVRecord(srvRequest, Ttl.effectivelyForever, 2, 3, 8080, "kittens.com")),
    im.Seq(new ARecord("kittens.com", Ttl.effectivelyForever, InetAddress.getByName("127.0.0.2"))))

  /**
   * A `DnsServiceDiscovery` using the given cache, after `cachedLookup` has been served from the cache once.
   */
  private def discoveryWithCache(
      cache: SimpleDnsCache,
      cachedLookup: discovery.Lookup): (TestProbe, DnsServiceDiscovery) = {
    val dnsProbe = TestProbe()
    val underTest = new DnsServiceDiscovery(system.asInstanceOf[ExtendedActorSystem]) {
      override def initializeDns(): ActorRef = dnsProbe.ref
    }
    dnsProbe.expectMsg(GetCache)
    dnsProbe.reply(cache)

    // the cache field is not synchronized/volatile so might not be seen initially
    dnsProbe.awaitAssert {
      val result = underTest.lookup(cachedLookup, 1.second)
      dnsProbe.expectNoMessage(100.millis)
      result.futureValue
    }
    (dnsProbe, underTest)
  }

  "DnsServiceDiscovery" must {
    "use cache for IP lookup" in {
      val cache = new SimpleDnsCache
      cache.put(("cats.com", Ip()), ipResolved, CachePolicy.Forever)
      val (dnsProbe, underTest) = discoveryWithCache(cache, discovery.Lookup("cats.com"))

      underTest.lookup(discovery.Lookup("cats.com"), 1.second).futureValue.addresses.map(_.host) shouldEqual
      im.Seq("127.0.0.1")
      dnsProbe.expectNoMessage(100.millis)
    }

    "discard cache for IP lookup when requested" in {
      val cache = new SimpleDnsCache
      cache.put(("cats.com", Ip()), ipResolved, CachePolicy.Forever)
      val (dnsProbe, underTest) = discoveryWithCache(cache, discovery.Lookup("cats.com"))

      val result = underTest.lookup(discovery.Lookup("cats.com").withDiscardCache, 1.second)
      cache.cached(DnsProtocol.Resolve("cats.com", Ip())) shouldBe None
      dnsProbe.expectMsg(DnsProtocol.Resolve("cats.com", Ip()))
      dnsProbe.reply(ipResolved)
      result.futureValue.addresses.map(_.host) shouldEqual im.Seq("127.0.0.1")
    }

    "discard cache for SRV lookup when requested" in {
      val srvLookup = discovery.Lookup("cats.com").withPortName("dog").withProtocol("snake")
      val cache = new SimpleDnsCache
      cache.put((srvRequest, Srv), srvResolved, CachePolicy.Forever)
      val (dnsProbe, underTest) = discoveryWithCache(cache, srvLookup)

      val result = underTest.lookup(srvLookup.withDiscardCache, 1.second)
      cache.cached(DnsProtocol.Resolve(srvRequest, Srv)) shouldBe None
      dnsProbe.expectMsg(DnsProtocol.Resolve(srvRequest, Srv))
      dnsProbe.reply(srvResolved)
      result.futureValue.addresses shouldEqual
      im.Seq(ResolvedTarget("kittens.com", Some(8080), Some(InetAddress.getByName("127.0.0.2"))))
    }

    "discard cache even before GetCache reply has been observed" in {
      val cache = new SimpleDnsCache
      cache.put(("cats.com", Ip()), ipResolved, CachePolicy.Forever)
      val dnsProbe = TestProbe()
      val underTest = new DnsServiceDiscovery(system.asInstanceOf[ExtendedActorSystem]) {
        override def initializeDns(): ActorRef = dnsProbe.ref
      }

      val result = underTest.lookup(discovery.Lookup("cats.com").withDiscardCache, 1.second)
      dnsProbe.expectMsg(GetCache)
      dnsProbe.reply(cache)
      dnsProbe.expectMsg(DnsProtocol.Resolve("cats.com", Ip()))
      cache.cached(DnsProtocol.Resolve("cats.com", Ip())) shouldBe None
      dnsProbe.reply(ipResolved)
      result.futureValue.addresses.map(_.host) shouldEqual im.Seq("127.0.0.1")
    }

    "not discard permanent localhost entry from cache" in {
      val localhostResolved = DnsProtocol.Resolved(
        "localhost",
        im.Seq(new ARecord("localhost", Ttl.effectivelyForever, InetAddress.getByName("127.0.0.1"))))
      val cache = new SimpleDnsCache
      cache.put(("localhost", Ip()), localhostResolved, CachePolicy.Forever)
      val (dnsProbe, underTest) = discoveryWithCache(cache, discovery.Lookup("localhost"))

      val result = underTest.lookup(discovery.Lookup("localhost").withDiscardCache, 1.second)
      result.futureValue.addresses.map(_.host) shouldEqual im.Seq("127.0.0.1")
      cache.cached(DnsProtocol.Resolve("localhost", Ip())) shouldBe Some(localhostResolved)
      dnsProbe.expectNoMessage(100.millis)
    }

    "discard cache for localhost SRV lookup when requested" in {
      val localhostSrvReq = "_http._tcp.localhost"
      val localhostSrvLookup = discovery.Lookup("localhost").withPortName("http").withProtocol("tcp")
      val localhostSrvResolved = DnsProtocol.Resolved(
        localhostSrvReq,
        im.Seq(new SRVRecord(localhostSrvReq, Ttl.effectivelyForever, 1, 1, 8080, "localhost")),
        im.Seq(new ARecord("localhost", Ttl.effectivelyForever, InetAddress.getByName("127.0.0.1"))))
      val cache = new SimpleDnsCache
      cache.put((localhostSrvReq, Srv), localhostSrvResolved, CachePolicy.Forever)
      val (dnsProbe, underTest) = discoveryWithCache(cache, localhostSrvLookup)

      val result = underTest.lookup(localhostSrvLookup.withDiscardCache, 1.second)
      cache.cached(DnsProtocol.Resolve(localhostSrvReq, Srv)) shouldBe None
      dnsProbe.expectMsg(DnsProtocol.Resolve(localhostSrvReq, Srv))
      dnsProbe.reply(localhostSrvResolved)
      result.futureValue.addresses shouldEqual
      im.Seq(ResolvedTarget("localhost", Some(8080), Some(InetAddress.getByName("127.0.0.1"))))
    }

    "fail future with DiscoveryTimeoutException if IP dns resolve does not respond" in {
      val dnsProbe = TestProbe()
      val underTest = new DnsServiceDiscovery(system.asInstanceOf[ExtendedActorSystem]) {
        override def initializeDns(): ActorRef = dnsProbe.ref
      }
      val result = underTest.lookup("cats.com", 1.second)
      result.failed.futureValue shouldBe a[DiscoveryTimeoutException]
    }

    "fail future with DiscoveryTimeoutException if SRV dns resolve does not respond" in {
      val dnsProbe = TestProbe()
      val underTest = new DnsServiceDiscovery(system.asInstanceOf[ExtendedActorSystem]) {
        override def initializeDns(): ActorRef = dnsProbe.ref
      }
      val result = underTest.lookup(discovery.Lookup("cats.com").withPortName("dog").withProtocol("snake"), 1.second)
      result.failed.futureValue shouldBe a[DiscoveryTimeoutException]
    }
  }

  "srvRecordsToResolved" must {
    "fill in ips from A records" in {
      val resolved = DnsProtocol.Resolved(
        "cats.com",
        im.Seq(new SRVRecord("cats.com", Ttl.fromPositive(1.second), 2, 3, 4, "kittens.com")),
        im.Seq(
          new ARecord("kittens.com", Ttl.fromPositive(1.second), InetAddress.getByName("127.0.0.2")),
          new ARecord("kittens.com", Ttl.fromPositive(1.second), InetAddress.getByName("127.0.0.3")),
          new ARecord("donkeys.com", Ttl.fromPositive(1.second), InetAddress.getByName("127.0.0.4"))))

      val result: ServiceDiscovery.Resolved =
        DnsServiceDiscovery.srvRecordsToResolved("cats.com", resolved)

      result.serviceName shouldEqual "cats.com"
      result.addresses.toSet shouldEqual Set(
        ResolvedTarget("kittens.com", Some(4), Some(InetAddress.getByName("127.0.0.2"))),
        ResolvedTarget("kittens.com", Some(4), Some(InetAddress.getByName("127.0.0.3"))))
    }

    // Naughty DNS server
    "use SRV target and port if no additional records" in {
      val resolved = DnsProtocol.Resolved(
        "cats.com",
        im.Seq(new SRVRecord("cats.com", Ttl.fromPositive(1.second), 2, 3, 8080, "kittens.com")),
        im.Seq(new ARecord("donkeys.com", Ttl.fromPositive(1.second), InetAddress.getByName("127.0.0.4"))))

      val result =
        DnsServiceDiscovery.srvRecordsToResolved("cats.com", resolved)

      result shouldEqual Resolved("cats.com", im.Seq(ResolvedTarget("kittens.com", Some(8080), None)))
    }

    "fill in ips from AAAA records" in {
      val resolved = DnsProtocol.Resolved(
        "cats.com",
        im.Seq(new SRVRecord("cats1.com", Ttl.fromPositive(1.second), 2, 3, 4, "kittens.com")),
        im.Seq(
          new AAAARecord(
            "kittens.com",
            Ttl.fromPositive(2.seconds),
            InetAddress.getByName("::1").asInstanceOf[Inet6Address]),
          new AAAARecord(
            "kittens.com",
            Ttl.fromPositive(2.seconds),
            InetAddress.getByName("::2").asInstanceOf[Inet6Address]),
          new AAAARecord(
            "donkeys.com",
            Ttl.fromPositive(2.seconds),
            InetAddress.getByName("::3").asInstanceOf[Inet6Address])))

      val result: ServiceDiscovery.Resolved =
        DnsServiceDiscovery.srvRecordsToResolved("cats.com", resolved)

      result.serviceName shouldEqual "cats.com"
      result.addresses.toSet shouldEqual Set(
        ResolvedTarget("kittens.com", Some(4), Some(InetAddress.getByName("::1"))),
        ResolvedTarget("kittens.com", Some(4), Some(InetAddress.getByName("::2"))))
    }

  }
}
