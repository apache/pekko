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

package org.apache.pekko.io.dns

import java.net.InetAddress

import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.ExtendedActorSystem
import pekko.io.dns.internal.ResolvConfParser
import pekko.testkit.PekkoSpec

import com.typesafe.config.ConfigFactory

class DnsSettingsSpec extends PekkoSpec {

  val eas = system.asInstanceOf[ExtendedActorSystem]

  final val defaultConfig = ConfigFactory.parseString("""
          nameservers = "default"
          resolve-timeout = 1s
          search-domains = []
          ndots = 1
          positive-ttl = forever
          negative-ttl = never
          id-generator-policy = thread-local-random
        """)

  "DNS settings" must {

    "use host servers if set to default" in {
      val dnsSettings = new DnsSettings(eas, defaultConfig)

      // Will differ based on name OS DNS servers so just validating it does not throw
      dnsSettings.NameServers
    }

    "parse a single name server" in {
      val dnsSettings =
        new DnsSettings(eas, ConfigFactory.parseString("nameservers = \"127.0.0.1\"").withFallback(defaultConfig))

      dnsSettings.NameServers.map(_.getAddress) shouldEqual List(InetAddress.getByName("127.0.0.1"))
    }

    "parse a list of name servers" in {
      val dnsSettings = new DnsSettings(
        eas,
        ConfigFactory.parseString("nameservers = [\"127.0.0.1\", \"127.0.0.2\"]").withFallback(defaultConfig))

      dnsSettings.NameServers.map(_.getAddress) shouldEqual List(
        InetAddress.getByName("127.0.0.1"),
        InetAddress.getByName("127.0.0.2"))
    }

    "use host search domains if set to default" in {
      val config = ConfigFactory.parseString("search-domains = \"default\"").withFallback(defaultConfig)
      val hostConfig = ResolvConfParser.parseLines(Iterator("search host.example other.example"))
      var hostReads = 0

      val searchDomains = DnsSettings.configuredSearchDomains(config, {
          hostReads += 1
          hostConfig.search
        })

      searchDomains shouldEqual List("host.example", "other.example")
      hostReads shouldEqual 1
    }

    "not evaluate host search domains when explicit suffixes are configured" in {
      var hostReads = 0
      def hostSearchDomains: List[String] = {
        hostReads += 1
        List("host.example")
      }
      val single = ConfigFactory.parseString("search-domains = \".first.example\"").withFallback(defaultConfig)
      val multiple =
        ConfigFactory.parseString("""search-domains = [".first.example", "second.example."]""").withFallback(
          defaultConfig)

      DnsSettings.configuredSearchDomains(single, hostSearchDomains) shouldEqual List("first.example")
      DnsSettings.configuredSearchDomains(multiple, hostSearchDomains) shouldEqual
      List("first.example", "second.example.")
      hostReads shouldEqual 0
    }

    "parse a single search domain" in {
      val dnsSettings = new DnsSettings(
        eas,
        ConfigFactory.parseString("""
          nameservers = "127.0.0.1"
          search-domains = "example.com"
        """).withFallback(defaultConfig))

      dnsSettings.SearchDomains shouldEqual List("example.com")
    }

    "parse a single list of search domains" in {
      val dnsSettings = new DnsSettings(
        eas,
        ConfigFactory.parseString("""
          nameservers = "127.0.0.1"
          search-domains = [ "example.com", "example.net" ]
        """).withFallback(defaultConfig))

      dnsSettings.SearchDomains shouldEqual List("example.com", "example.net")
    }

    "ignore a root search domain from the host configuration" in {
      val hostConfig = ResolvConfParser.parseLines(Iterator("search example.com", "search ."))
      val config = ConfigFactory.parseString("search-domains = \"default\"")

      DnsSettings.configuredSearchDomains(config, hostConfig.search) shouldEqual Nil
    }

    "ignore a single configured root search domain without changing ndots" in {
      val dnsSettings = new DnsSettings(
        eas,
        ConfigFactory.parseString("""
          nameservers = "127.0.0.1"
          search-domains = "."
          ndots = 5
        """).withFallback(defaultConfig))

      dnsSettings.SearchDomains shouldEqual Nil
      dnsSettings.NDots shouldEqual 5
    }

    "normalize search suffixes from the host configuration after parsing" in {
      val hostConfig = ResolvConfParser.parseLines(Iterator("search .example.net .. example.org example.net"))
      val config = ConfigFactory.parseString("search-domains = \"default\"")

      DnsSettings.configuredSearchDomains(config, hostConfig.search) shouldEqual List("example.net", "example.org")
    }

    "normalize search suffixes in a single configured domain without removing a trailing dot" in {
      val config = ConfigFactory.parseString("search-domains = \".example.net.\"")

      DnsSettings.configuredSearchDomains(config, Nil) shouldEqual List("example.net.")
    }

    "normalize search suffixes without changing first-occurrence order" in {
      val dnsSettings = new DnsSettings(
        eas,
        ConfigFactory.parseString("""
          nameservers = "127.0.0.1"
          search-domains = [ ".", ".example.net", "..", "", "example.org.", "example.net", "", "." ]
        """).withFallback(defaultConfig))

      dnsSettings.SearchDomains shouldEqual List("example.net", "", "example.org.")
    }

    "use host ndots if set to default" in {
      val dnsSettings = new DnsSettings(
        eas,
        ConfigFactory.parseString("""
          nameservers = "127.0.0.1"
          search-domains = "example.com"
          ndots = "default"
        """).withFallback(defaultConfig))

      // Will differ based on name OS DNS servers so just validating it does not throw
      dnsSettings.NDots
    }

    "parse ndots" in {
      val dnsSettings = new DnsSettings(
        eas,
        ConfigFactory.parseString("""
          nameservers = "127.0.0.1"
          search-domains = "example.com"
          ndots = 5
        """).withFallback(defaultConfig))

      dnsSettings.NDots shouldEqual 5
    }

    "parse ttl" in {
      val dnsSettingsNeverForever = new DnsSettings(eas, defaultConfig)

      dnsSettingsNeverForever.PositiveCachePolicy shouldEqual CachePolicy.Forever
      dnsSettingsNeverForever.NegativeCachePolicy shouldEqual CachePolicy.Never

      val dnsSettingsDuration = new DnsSettings(
        eas,
        ConfigFactory.parseString("""
          positive-ttl = 10 s
          negative-ttl = 10 d
        """).withFallback(defaultConfig))

      dnsSettingsDuration.PositiveCachePolicy shouldEqual CachePolicy.Ttl.fromPositive(10.seconds)
      dnsSettingsDuration.NegativeCachePolicy shouldEqual CachePolicy.Ttl.fromPositive(10.days)
    }

    "parse id-generator-policy" in {
      val dnsSettings = new DnsSettings(eas, defaultConfig)
      dnsSettings.IdGeneratorPolicy shouldEqual (IdGenerator.Policy.ThreadLocalRandom)
    }
  }
}
