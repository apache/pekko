/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2014-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.tck

import org.testng.annotations.Test

import org.apache.pekko
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source
import pekko.stream.testkit.TestSubscriber

import org.reactivestreams.Publisher

class FanoutPublisherTest extends PekkoPublisherVerification[Int] {

  override def createFailedPublisher(): Publisher[Int] =
    Source.failed[Int](new IllegalStateException("upstream failed")).runWith(Sink.asPublisher(true))

  def createPublisher(elements: Long): Publisher[Int] = {
    val source = Source.fromIterator(() => Iterator.from(0))
    elementLimit(elements).fold(source)(source.take).runWith(Sink.asPublisher(true))
  }

  // The TCK reserves Long.MaxValue for an unbounded source.
  private def elementLimit(elements: Long): Option[Long] =
    if (elements == Long.MaxValue) None else Some(elements)

  @Test
  def emptyPublisherCompletesWithoutElements(): Unit = {
    val probe = TestSubscriber.manualProbe[Int]()
    createPublisher(0L).subscribe(probe)
    val subscription = probe.expectSubscription()
    try {
      subscription.request(1)
      probe.expectComplete()
    } finally subscription.cancel()
  }

  @Test
  def threeElementPublisherCompletesAfterTwoRequests(): Unit = {
    val probe = TestSubscriber.manualProbe[Int]()
    createPublisher(3L).subscribe(probe)
    val subscription = probe.expectSubscription()
    try {
      subscription.request(1)
      probe.expectNext(0)
      subscription.request(2)
      probe.expectNext(1, 2).expectComplete()
    } finally subscription.cancel()
  }

  @Test
  def largeAndUnboundedPublishersEmitTheRequestedPrefix(): Unit = {
    List(Int.MaxValue.toLong + 1, Long.MaxValue - 1, Long.MaxValue).foreach { elements =>
      val probe = TestSubscriber.manualProbe[Int]()
      createPublisher(elements).subscribe(probe)
      val subscription = probe.expectSubscription()
      try {
        subscription.request(1)
        probe.expectNext(0)
        subscription.request(2)
        probe.expectNext(1, 2)
      } finally subscription.cancel()
    }
  }

  @Test
  def onlyLongMaxValueHasNoElementLimit(): Unit = {
    val aboveIntMax = Int.MaxValue.toLong + 1
    assert(elementLimit(aboveIntMax).contains(aboveIntMax))
    assert(elementLimit(Long.MaxValue - 1).contains(Long.MaxValue - 1))
    assert(elementLimit(Long.MaxValue).isEmpty)
  }
}
