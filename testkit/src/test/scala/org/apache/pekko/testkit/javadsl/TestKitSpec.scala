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

package org.apache.pekko.testkit.javadsl

import java.time.Duration

import org.apache.pekko
import pekko.testkit.PekkoSpec

class TestKitSpec extends PekkoSpec {

  "The Java TestKit" must {

    "return the expected message from expectMsg with a hint" in {
      val probe = new TestKit(system)
      probe.getRef ! "hello"
      probe.expectMsg(Duration.ofSeconds(3), "hello", "greeting") should ===("hello")
    }

    "include the hint when expectMsg with a hint times out" in {
      val probe = new TestKit(system)
      val error = intercept[AssertionError] {
        probe.expectMsg(Duration.ofMillis(10), "hello", "greeting")
      }
      error.getMessage should include("greeting")
    }
  }
}
