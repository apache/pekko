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

import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec
import scala.collection.immutable

import org.apache.pekko
import pekko.actor.NoSerializationVerificationNeeded
import pekko.annotation.InternalApi
import pekko.io.dns.CachePolicy.CachePolicy
import pekko.io.dns.CachePolicy.Forever
import pekko.io.dns.CachePolicy.Never
import pekko.io.dns.CachePolicy.Ttl
import pekko.io.dns.DnsProtocol
import pekko.io.dns.DnsProtocol.{ RequestType, Resolved }

private[io] trait PeriodicCacheCleanup {
  def cleanup(): Unit
}

class SimpleDnsCache extends Dns with PeriodicCacheCleanup with NoSerializationVerificationNeeded {
  import SimpleDnsCache._
  private implicit val expiryOrdering: Ordering[ExpiryEntry[(String, RequestType)]] =
    expiryEntryOrdering[(String, RequestType)]()
  private val cacheRef = new AtomicReference(
    new Cache[(String, RequestType), Resolved](
      immutable.SortedSet.empty[ExpiryEntry[(String, RequestType)]],
      immutable.Map(),
      () => clock()))

  private val nanoBase = System.nanoTime()

  override def cached(request: DnsProtocol.Resolve): Option[DnsProtocol.Resolved] =
    cacheRef.get().get((request.name, request.requestType))

  // Milliseconds since start
  protected def clock(): Long = {
    val now = System.nanoTime()
    if (now - nanoBase < 0) 0
    else (now - nanoBase) / 1000000
  }

  /**
   * INTERNAL API
   */
  @InternalApi
  private[pekko] final def get(key: (String, RequestType)): Option[Resolved] = {
    cacheRef.get().get(key)
  }

  /**
   * INTERNAL API
   */
  @InternalApi
  @tailrec
  private[pekko] final def put(key: (String, RequestType), records: Resolved, ttl: CachePolicy): Unit = {
    val c = cacheRef.get()
    if (!cacheRef.compareAndSet(c, c.put(key, records, ttl)))
      put(key, records, ttl)
  }

  /**
   * INTERNAL API: Remove the cached entry for the given key, if any, so that the next lookup is resolved again.
   */
  @InternalApi
  @tailrec
  private[pekko] final def drop(key: (String, RequestType)): Unit = {
    val c = cacheRef.get()
    if (!cacheRef.compareAndSet(c, c.drop(key)))
      drop(key)
  }

  @tailrec
  override final def cleanup(): Unit = {
    val c = cacheRef.get()
    if (!cacheRef.compareAndSet(c, c.cleanup()))
      cleanup()
  }

}
object SimpleDnsCache {

  /**
   * INTERNAL API
   */
  @InternalApi
  private[io] class Cache[K, V](
      queue: immutable.SortedSet[ExpiryEntry[K]],
      cache: immutable.Map[K, CacheEntry[V]],
      clock: () => Long) {
    def get(name: K): Option[V] = {
      for {
        e <- cache.get(name)
        if e.isValid(clock())
      } yield e.answer
    }

    def put(name: K, answer: V, ttl: CachePolicy): Cache[K, V] = {
      val until = ttl match {
        case Forever  => Long.MaxValue
        case Never    => clock() - 1
        case ttl: Ttl => clock() + ttl.value.toMillis
      }

      new Cache[K, V](queue + new ExpiryEntry[K](name, until), cache + (name -> CacheEntry(answer, until)), clock)
    }

    def drop(name: K): Cache[K, V] =
      new Cache[K, V](queue.filterNot(_.name == name), cache - name, clock)

    def cleanup(): Cache[K, V] = {
      val now = clock()
      var q = queue
      var c = cache
      while (q.nonEmpty && !q.head.isValid(now)) {
        val minEntry = q.head
        val name = minEntry.name
        q -= minEntry
        if (c.get(name).filterNot(_.isValid(now)).isDefined)
          c -= name
      }
      new Cache(q, c, clock)
    }
  }

  private[io] case class CacheEntry[T](answer: T, until: Long) {
    def isValid(clock: Long): Boolean = clock < until
  }

  /**
   * INTERNAL API
   */
  @InternalApi
  private[io] class ExpiryEntry[K](val name: K, val until: Long) extends Ordered[ExpiryEntry[K]] {
    def isValid(clock: Long): Boolean = clock < until
    override def compare(that: ExpiryEntry[K]): Int = -until.compareTo(that.until)
  }

  /**
   * INTERNAL API
   */
  @InternalApi
  private[io] def expiryEntryOrdering[K](): Ordering[ExpiryEntry[K]] =
    (x: ExpiryEntry[K], y: ExpiryEntry[K]) => {
      val cmpUntil = java.lang.Long.compare(x.until, y.until)
      if (cmpUntil != 0) cmpUntil
      else if (x.name == y.name) 0
      else {
        def requestTypeRank(rt: RequestType): Int = rt match {
          case DnsProtocol.Srv              => 0
          case DnsProtocol.Ip(false, false) => 1
          case DnsProtocol.Ip(false, true)  => 2
          case DnsProtocol.Ip(true, false)  => 3
          case DnsProtocol.Ip(true, true)   => 4
        }
        (x.name, y.name) match {
          case ((n1: String, r1: RequestType), (n2: String, r2: RequestType)) =>
            val cmpName = n1.compareTo(n2)
            if (cmpName != 0) cmpName
            else Integer.compare(requestTypeRank(r1), requestTypeRank(r2))
          case (c1: Comparable[?], c2) if x.name.getClass == y.name.getClass =>
            c1.asInstanceOf[Comparable[Any]].compareTo(c2)
          case _ =>
            val cmpHash = Integer.compare(x.name.hashCode(), y.name.hashCode())
            if (cmpHash != 0) cmpHash
            else x.name.toString.compareTo(y.name.toString)
        }
      }
    }
}
