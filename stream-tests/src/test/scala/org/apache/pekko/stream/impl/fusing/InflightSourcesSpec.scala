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

package org.apache.pekko.stream.impl.fusing

import java.lang.management.ManagementFactory

import scala.util.{ Failure, Success }
import scala.util.control.NoStackTrace

import org.apache.pekko.stream.impl.fusing.InflightSources.{
  InflightCompletedFutureSource,
  InflightPendingFutureSource,
  InflightSource
}

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class InflightSourcesSpec extends AnyWordSpec with Matchers {

  private val boom = new RuntimeException("boom") with NoStackTrace

  private def completedWith[T](result: scala.util.Try[T]): InflightPendingFutureSource[T] = {
    val source = new InflightPendingFutureSource[T](_ => ())
    source(result)
    source
  }

  /**
   * The bytes this thread allocates while asking `source` for its failure `calls` times.
   */
  private def bytesAllocatedByFailure(source: InflightSource[?], calls: Int): Long =
    ManagementFactory.getThreadMXBean match {
      case threads: com.sun.management.ThreadMXBean
          if threads.isThreadAllocatedMemorySupported && threads.isThreadAllocatedMemoryEnabled =>
        source.failure // not counted: the first call loads classes
        val before = threads.getCurrentThreadAllocatedBytes
        (1 to calls).foreach { _ =>
          source.failure
          ()
        }
        threads.getCurrentThreadAllocatedBytes - before
      case _ => cancel("this JVM does not report the memory a thread allocates")
    }

  "An InflightCompletedFutureSource" should {
    "have no failure for a successful result" in {
      val source = new InflightCompletedFutureSource[Int](Success(1))
      source.failure shouldBe None
      source.hasFailed shouldBe false
    }

    "have the failure of a failed result" in {
      val source = new InflightCompletedFutureSource[Int](Failure(boom))
      source.failure shouldBe Some(boom)
      source.hasFailed shouldBe true
    }

    "not allocate to tell that a successful result has no failure" in {
      val calls = 10000
      // An exception per call, as `Success.failed` creates, is far more than this.
      bytesAllocatedByFailure(new InflightCompletedFutureSource[Int](Success(1)), calls) should be < (calls * 32L)
    }
  }

  "An InflightPendingFutureSource" should {
    "have no failure while its future is pending" in {
      val source = new InflightPendingFutureSource[Int](_ => ())
      source.failure shouldBe None
      source.hasFailed shouldBe false
    }

    "have no failure once its future succeeded" in {
      val source = completedWith[Int](Success(1))
      source.failure shouldBe None
      source.hasFailed shouldBe false
    }

    "have the failure of its future once it failed" in {
      val source = completedWith[Int](Failure(boom))
      source.failure shouldBe Some(boom)
      source.hasFailed shouldBe true
    }

    "not allocate to tell that a succeeded future has no failure" in {
      val calls = 10000
      // An exception per call, as `Success.failed` creates, is far more than this.
      bytesAllocatedByFailure(completedWith[Int](Success(1)), calls) should be < (calls * 32L)
    }
  }
}
