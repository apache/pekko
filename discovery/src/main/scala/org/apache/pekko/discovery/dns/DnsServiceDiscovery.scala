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

import java.net.InetAddress

import scala.collection.{ immutable => im }
import scala.concurrent.Future
import scala.concurrent.duration.FiniteDuration
import scala.concurrent.duration._
import scala.util.Failure
import scala.util.Success

import org.apache.pekko
import pekko.actor.ActorRef
import pekko.actor.ExtendedActorSystem
import pekko.annotation.InternalApi
import pekko.discovery.ServiceDiscovery.{ Resolved, ResolvedTarget }
import pekko.discovery._
import pekko.dispatch.MessageDispatcher
import pekko.event.Logging
import pekko.io.SimpleDnsCache
import pekko.io.dns.DnsProtocol.{ Ip, Srv }
import pekko.io.dns.internal.AsyncDnsManager
import pekko.io.dns.{ AAAARecord, ARecord, DnsProtocol, SRVRecord }
import pekko.io.{ Dns, IO }
import pekko.pattern.AskTimeoutException
import pekko.pattern.ask
import pekko.util.OptionVal
import pekko.util.Timeout

/**
 * INTERNAL API
 */
@InternalApi
private object DnsServiceDiscovery {
  def srvRecordsToResolved(srvRequest: String, resolved: DnsProtocol.Resolved): Resolved = {
    val ips: Map[String, im.Seq[InetAddress]] =
      resolved.additionalRecords.foldLeft(Map.empty[String, im.Seq[InetAddress]]) {
        case (acc, a: ARecord) =>
          acc.updated(a.name, a.ip +: acc.getOrElse(a.name, Nil))
        case (acc, a: AAAARecord) =>
          acc.updated(a.name, a.ip +: acc.getOrElse(a.name, Nil))
        case (acc, _) =>
          acc
      }

    val addresses = resolved.records.flatMap {
      case srv: SRVRecord =>
        val addresses = ips.getOrElse(srv.target, Nil).map(ip => ResolvedTarget(srv.target, Some(srv.port), Some(ip)))
        if (addresses.isEmpty) {
          im.Seq(ResolvedTarget(srv.target, Some(srv.port), None))
        } else {
          addresses
        }
      case _ => im.Seq.empty[ResolvedTarget]
    }

    Resolved(srvRequest, addresses)
  }

}

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] class DnsServiceDiscovery(system: ExtendedActorSystem) extends ServiceDiscovery {

  import DnsServiceDiscovery._
  import ServiceDiscovery._

  private val log = Logging(system, classOf[DnsServiceDiscovery])
  private val dns = initializeDns()

  // exposed for testing
  private[dns] def initializeDns(): ActorRef = {
    if (system.settings.config.getString("pekko.io.dns.resolver") == "async-dns") {
      log.debug("using system resolver as it is set to async-dns")
      IO(Dns)(system)
    } else {
      log.debug("system resolver is not async-dns. Loading isolated resolver")
      Dns(system).loadAsyncDns("SD-DNS")
    }
  }

  @volatile private var asyncDnsCache: OptionVal[SimpleDnsCache] = OptionVal.None

  private implicit val ec: MessageDispatcher = system.dispatchers.internalDispatcher

  private val asyncDnsCacheFuture: Future[Option[SimpleDnsCache]] =
    dns.ask(AsyncDnsManager.GetCache)(Timeout(30.seconds)).transform {
      case Success(cache: SimpleDnsCache) =>
        asyncDnsCache = OptionVal.Some(cache)
        Success(Some(cache))
      case Success(other) =>
        log.error("Expected AsyncDnsCache but got [{}]", other.getClass.getName)
        Success(None)
      case Failure(e) =>
        log.error(e, "Couldn't retrieve DNS cache")
        Success(None)
    }

  // AsyncDnsResolver pre-populates "localhost" IP records once in its constructor (Ttl.effectivelyForever),
  // whereas SRV records are never pre-populated and must still honor withDiscardCache.
  private def shouldDiscardIpCache(lookup: Lookup): Boolean =
    lookup.discardCache &&
    !lookup.serviceName.equalsIgnoreCase("localhost") &&
    !lookup.serviceName.equalsIgnoreCase("localhost.")

  private def cleanIpString(ipString: String): String =
    if (ipString.startsWith("/")) ipString.tail else ipString

  override def lookup(lookup: Lookup, resolveTimeout: FiniteDuration): Future[Resolved] = {
    if (lookup.portName.isDefined && lookup.protocol.isDefined)
      lookupSrv(lookup, resolveTimeout)
    else
      lookupIp(lookup, resolveTimeout)
  }

  private def lookupSrv(lookup: Lookup, resolveTimeout: FiniteDuration) = {
    val srvRequest = s"_${lookup.portName.get}._${lookup.protocol.get}.${lookup.serviceName}"
    log.debug("Lookup [{}] translated to SRV query [{}] as contains portName and protocol", lookup, srvRequest)
    val mode = Srv

    def askResolve(): Future[Resolved] = {
      dns
        .ask(DnsProtocol.Resolve(srvRequest, mode))(resolveTimeout)
        .map {
          case resolved: DnsProtocol.Resolved =>
            log.debug("{} lookup result: {}", mode, resolved)
            srvRecordsToResolved(srvRequest, resolved)
          case resolved =>
            log.warning("Resolved UNEXPECTED (resolving to Nil): {}", resolved.getClass)
            Resolved(srvRequest, Nil)
        }
        .recoverWith(convertToTimeout(resolveTimeout))
    }

    val requestAndMode = (srvRequest, mode)
    asyncDnsCache match {
      case OptionVal.Some(cache) =>
        if (lookup.discardCache) {
          log.debug("Dropping cache for {} ({})", srvRequest, mode)
          cache.drop(requestAndMode)
        }
        cache.get(requestAndMode) match {
          case Some(resolved) =>
            log.debug("{} lookup cached: {}", mode, resolved)
            Future.successful(srvRecordsToResolved(srvRequest, resolved))
          case None =>
            askResolve()
        }
      case OptionVal.None if lookup.discardCache =>
        asyncDnsCacheFuture.flatMap {
          case Some(cache) =>
            log.debug("Dropping cache for {} ({})", srvRequest, mode)
            cache.drop(requestAndMode)
            askResolve()
          case None =>
            askResolve()
        }
      case OptionVal.None =>
        askResolve()
      case unexpected => throw new RuntimeException(s"Unexpected: $unexpected") // OptionVal exhaustiveness problem
    }
  }

  private def convertToTimeout(timeout: FiniteDuration): PartialFunction[Throwable, Future[Resolved]] = {
    case _: AskTimeoutException =>
      import pekko.util.PrettyDuration._
      Future.failed(new DiscoveryTimeoutException(s"Dns resolve did not respond within ${timeout.pretty}"))
  }

  private def lookupIp(lookup: Lookup, resolveTimeout: FiniteDuration) = {
    log.debug("Lookup[{}] translated to A/AAAA lookup as does not have portName and protocol", lookup)
    val mode = Ip()

    def ipRecordsToResolved(resolved: DnsProtocol.Resolved): Resolved = {
      val addresses = resolved.records.collect {
        case a: ARecord    => ResolvedTarget(cleanIpString(a.ip.getHostAddress), None, Some(a.ip))
        case a: AAAARecord => ResolvedTarget(cleanIpString(a.ip.getHostAddress), None, Some(a.ip))
      }
      Resolved(lookup.serviceName, addresses)
    }

    def askResolve(): Future[Resolved] = {
      dns
        .ask(DnsProtocol.Resolve(lookup.serviceName, mode))(resolveTimeout)
        .map {
          case resolved: DnsProtocol.Resolved =>
            log.debug("{} lookup result: {}", mode, resolved)
            ipRecordsToResolved(resolved)
          case resolved =>
            log.warning("Resolved UNEXPECTED (resolving to Nil): {}", resolved.getClass)
            Resolved(lookup.serviceName, Nil)
        }
        .recoverWith(convertToTimeout(resolveTimeout))
    }

    val requestAndMode = (lookup.serviceName, mode)
    asyncDnsCache match {
      case OptionVal.Some(cache) =>
        if (shouldDiscardIpCache(lookup)) {
          log.debug("Dropping cache for {} ({})", lookup.serviceName, mode)
          cache.drop(requestAndMode)
        }
        cache.get(requestAndMode) match {
          case Some(resolved) =>
            log.debug("{} lookup cached: {}", mode, resolved)
            Future.successful(ipRecordsToResolved(resolved))
          case None =>
            askResolve()
        }
      case OptionVal.None if shouldDiscardIpCache(lookup) =>
        asyncDnsCacheFuture.flatMap {
          case Some(cache) =>
            log.debug("Dropping cache for {} ({})", lookup.serviceName, mode)
            cache.drop(requestAndMode)
            askResolve()
          case None =>
            askResolve()
        }
      case OptionVal.None =>
        askResolve()
      case unexpected => throw new RuntimeException(s"Unexpected: $unexpected") // OptionVal exhaustiveness problem
    }

  }
}
