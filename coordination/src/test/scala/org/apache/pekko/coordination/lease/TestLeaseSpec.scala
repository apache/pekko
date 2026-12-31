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

package org.apache.pekko.coordination.lease

import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.{ Await, Future, Promise }
import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.ExtendedActorSystem
import pekko.coordination.lease.TestLease.{ AcquireReq, ReleaseReq }
import pekko.testkit.PekkoSpec

import com.typesafe.config.ConfigFactory

class TestLeaseSpec extends PekkoSpec {
  import system.dispatcher

  private val lease = new TestLease(
    new LeaseSettings("test", "owner", new TimeoutSettings(1.second, 2.minutes, 1.second), ConfigFactory.empty()),
    system.asInstanceOf[ExtendedActorSystem])

  // Runs the request on another thread, as an actor that uses the lease does, and prepares the result of the next
  // request as soon as this one is seen. Repeated, as the two threads are not coordinated any further.
  private def checkResultOfRequest(
      message: Any,
      setNextResult: Future[Boolean] => Unit,
      request: () => Future[Boolean]): Unit = (1 to 5000).foreach { _ =>
    val result = Promise[Boolean]().future
    val returned = new AtomicReference[Future[Boolean]]()
    setNextResult(result)
    val done = Future(returned.set(request()))
    lease.probe.expectMsg(message)
    setNextResult(Promise[Boolean]().future)
    Await.result(done, 3.seconds)
    (returned.get should be).theSameInstanceAs(result)
  }

  "TestLease" must {

    "not use a result for an acquire that is set after the acquire is seen by the probe" in {
      checkResultOfRequest(AcquireReq("owner"), lease.setNextAcquireResult, () => lease.acquire())
    }

    "not use a result for a release that is set after the release is seen by the probe" in {
      checkResultOfRequest(ReleaseReq("owner"), result => lease.setNextReleaseResult(result), () => lease.release())
    }
  }
}
