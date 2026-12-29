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

import scala.util.{ Failure, Success, Try }

import org.reactivestreams.Subscriber
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class CancellingSubscriberSpec extends AnyWordSpec with Matchers {

  "CancellingSubscriber" must {
    "reject null signal arguments directly as required by rule 2.13" in {
      val subscriber: Subscriber[String] = new CancellingSubscriber[String]
      val element = Try(subscriber.onNext("element"))
      val received = List(
        Try(subscriber.onSubscribe(null)),
        Try(subscriber.onNext(null)),
        Try(subscriber.onError(null)))
      val cause = Try(subscriber.onError(new IllegalStateException("failure signal")))

      element shouldBe Success(())
      cause shouldBe Success(())
      received.map {
        case Failure(_: NullPointerException) => true
        case _                                => false
      } shouldBe List(true, true, true)
    }
  }
}
