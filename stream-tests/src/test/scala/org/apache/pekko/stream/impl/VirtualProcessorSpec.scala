/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.stream.impl

import java.util.concurrent.atomic.AtomicLong

import org.reactivestreams.{ Subscriber, Subscription }
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class VirtualProcessorSpec extends AnyWordSpec with Matchers {

  private def runEstablishingRequests(requests: Long*): Long = {
    val processor = new VirtualProcessor[Int]
    val upstreamRequested = new AtomicLong(0L)

    val upstreamSubscription = new Subscription {
      override def request(n: Long): Unit = upstreamRequested.addAndGet(n)
      override def cancel(): Unit = ()
    }

    val subscriber = new Subscriber[Int] {
      override def onSubscribe(s: Subscription): Unit = {
        requests.foreach(s.request)
      }
      override def onNext(t: Int): Unit = ()
      override def onError(t: Throwable): Unit = ()
      override def onComplete(): Unit = ()
    }

    processor.subscribe(subscriber)
    processor.onSubscribe(upstreamSubscription)
    upstreamRequested.get()
  }

  "VirtualProcessor" must {

    "sum non-overflowing buffered demand during subscription establishment" in {
      runEstablishingRequests(3L, 4L) should ===(7L)
    }

    "saturate buffered demand at Long.MaxValue on repeated unbounded requests" in {
      runEstablishingRequests(Long.MaxValue, Long.MaxValue) should ===(Long.MaxValue)
      runEstablishingRequests(Long.MaxValue, 1L) should ===(Long.MaxValue)
      runEstablishingRequests(Long.MaxValue - 5L, 10L) should ===(Long.MaxValue)
      runEstablishingRequests(Long.MaxValue, Long.MaxValue, Long.MaxValue) should ===(Long.MaxValue)
    }
  }
}
