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

package org.apache.pekko.stream.impl.io

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import org.apache.pekko.io.DirectByteBufferPool

class TlsBufferManagerSpec extends AnyWordSpec with Matchers {
  private def withHeapOutput(poolSize: Int)(test: TlsBufferManager => Unit): Unit = {
    val buffers = new TlsBufferManager
    buffers.setPool(new DirectByteBufferPool(poolSize, 2), poolSize, useHeapWrapOutput = true)
    try test(buffers)
    finally buffers.release()
  }

  "TLS heap wrap output" must {
    "reserve batch headroom without occupying an entire large TCP buffer" in withHeapOutput(128 * 1024) { buffers =>
      buffers.allocate(16 * 1024)
      buffers.input.isDirect shouldBe true
      buffers.input.capacity() shouldBe 128 * 1024
      buffers.output.isDirect shouldBe false
      buffers.output.capacity() shouldBe 80 * 1024
      val initial = buffers.output
      buffers.ensureOutputForPacket(1024) shouldBe 80 * 1024
      buffers.shrinkOutputIfNeeded(80 * 1024) shouldBe false
      (buffers.output eq initial) shouldBe true
    }

    "not enlarge the existing batch when the TCP pool has room for fewer records" in
    withHeapOutput(32 * 1024) { buffers =>
      buffers.allocate(12 * 1024)
      buffers.output.capacity() shouldBe 32 * 1024
      buffers.ensureOutputForPacket(40 * 1024) shouldBe 40 * 1024
      buffers.output.capacity() shouldBe 40 * 1024
    }

    "preserve pending ciphertext across growth and shrink only an empty destination" in
    withHeapOutput(128 * 1024) { buffers =>
      buffers.allocate(16 * 1024)
      buffers.output.putInt(0x01020304)
      buffers.ensureOutputForPacket(18 * 1024) shouldBe 90 * 1024
      buffers.output.capacity() shouldBe 90 * 1024
      buffers.output.position() shouldBe 4
      buffers.output.getInt(0) shouldBe 0x01020304

      // A failed empty wrap can establish a larger floor than the session estimate.
      val learned = 180 * 1024
      buffers.ensureOutputCapacity(learned)
      val expanded = buffers.output
      buffers.output.getInt(0) shouldBe 0x01020304
      val floorAfterHandshake = buffers.ensureOutputForPacket(16 * 1024)
      buffers.shrinkOutputIfNeeded(floorAfterHandshake) shouldBe false
      buffers.output.clear()
      buffers.shrinkOutputIfNeeded(learned) shouldBe false
      (buffers.output eq expanded) shouldBe true
      buffers.shrinkOutputIfNeeded(floorAfterHandshake) shouldBe true
      buffers.output.capacity() shouldBe 80 * 1024
    }

    "retain the pool-sized strategy's bounded terminal retry" in withHeapOutput(128 * 1024) { buffers =>
      buffers.allocate(16 * 1024)
      buffers.growTerminalOutput(16 * 1024, 256 * 1024) shouldBe true
      buffers.output.capacity() shouldBe 256 * 1024
      buffers.growTerminalOutput(16 * 1024, 256 * 1024) shouldBe false
    }
  }
}
