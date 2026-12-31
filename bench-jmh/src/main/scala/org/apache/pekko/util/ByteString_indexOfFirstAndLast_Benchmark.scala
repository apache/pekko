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

package org.apache.pekko.util

import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

import org.openjdk.jmh.annotations._

@State(Scope.Benchmark)
@Measurement(timeUnit = TimeUnit.MILLISECONDS)
class ByteString_indexOfFirstAndLast_Benchmark {

  // Dense false starts: 4 KiB of '\r' bytes followed by "\r\n".
  val crlf: Array[Byte] = "\r\n".getBytes(StandardCharsets.UTF_8)
  val bssDenseFalseStarts: ByteString = {
    val chunk = Array.fill[Byte](64)('\r'.toByte)
    (0 until 64).map(_ => ByteString.fromArrayUnsafe(chunk.clone())).reduce(_ ++ _) ++ ByteString("\r\n")
  }
  val bsDenseFalseStarts: ByteString = bssDenseFalseStarts.compact

  // Realistic multi-line HTTP headers separated by CRLF and terminated by CRLFCRLF.
  val httpHeaderEnd: Array[Byte] = "\r\n\r\n".getBytes(StandardCharsets.UTF_8)
  val bssHttpHeaders: ByteString = {
    val lines = (0 until 20).map(i =>
      ByteString(s"X-Custom-Header-$i: value-payload-$i-0123456789abcdef\r\n"))
    lines.reduce(_ ++ _) ++ ByteString("\r\nbody-bytes")
  }
  val bsHttpHeaders: ByteString = bssHttpHeaders.compact

  // Clean 4 KiB payload with no '\r' until the end (illustrates 2-load vs 1-load tradeoff).
  val bsCleanPayload: ByteString = {
    val arr = Array.fill[Byte](4096)('a'.toByte)
    arr(4094) = '\r'.toByte
    arr(4095) = '\n'.toByte
    ByteString.fromArrayUnsafe(arr)
  }

  private def findWithSingleByteIndexOf(bs: ByteString, needle: Array[Byte]): Int = {
    val first = needle(0)
    val lastOffset = needle.length - 1
    val last = needle(lastOffset)
    val limit = bs.length - lastOffset
    var pos = 0
    while (pos < limit) {
      val hit = bs.indexOf(first, pos, limit)
      if (hit == -1) return -1
      if (bs.byteAtUnchecked(hit + lastOffset) == last &&
        (needle.length == 2 || bs.matchesAt(hit + 1, needle, 1, needle.length - 2))) return hit
      pos = hit + 1
    }
    -1
  }

  private def findWithIndexOfFirstAndLast(bs: ByteString, needle: Array[Byte]): Int = {
    val first = needle(0)
    val lastOffset = needle.length - 1
    val last = needle(lastOffset)
    val limit = bs.length - lastOffset
    if (needle.length == 2) bs.indexOfFirstAndLast(first, last, 1, 0, limit)
    else {
      var pos = 0
      while (pos < limit) {
        val hit = bs.indexOfFirstAndLast(first, last, lastOffset, pos, limit)
        if (hit == -1) return -1
        if (bs.matchesAt(hit + 1, needle, 1, needle.length - 2)) return hit
        pos = hit + 1
      }
      -1
    }
  }

  @Benchmark
  def bs_denseFalseStarts_singleByte: Int = findWithSingleByteIndexOf(bsDenseFalseStarts, crlf)

  @Benchmark
  def bs_denseFalseStarts_twoByteSwar: Int = findWithIndexOfFirstAndLast(bsDenseFalseStarts, crlf)

  @Benchmark
  def bss_denseFalseStarts_singleByte: Int = findWithSingleByteIndexOf(bssDenseFalseStarts, crlf)

  @Benchmark
  def bss_denseFalseStarts_twoByteSwar: Int = findWithIndexOfFirstAndLast(bssDenseFalseStarts, crlf)

  @Benchmark
  def bs_httpHeaderEnd_singleByte: Int = findWithSingleByteIndexOf(bsHttpHeaders, httpHeaderEnd)

  @Benchmark
  def bs_httpHeaderEnd_twoByteSwar: Int = findWithIndexOfFirstAndLast(bsHttpHeaders, httpHeaderEnd)

  @Benchmark
  def bss_httpHeaderEnd_singleByte: Int = findWithSingleByteIndexOf(bssHttpHeaders, httpHeaderEnd)

  @Benchmark
  def bss_httpHeaderEnd_twoByteSwar: Int = findWithIndexOfFirstAndLast(bssHttpHeaders, httpHeaderEnd)

  @Benchmark
  def bs_cleanPayload_singleByte: Int = findWithSingleByteIndexOf(bsCleanPayload, crlf)

  @Benchmark
  def bs_cleanPayload_twoByteSwar: Int = findWithIndexOfFirstAndLast(bsCleanPayload, crlf)
}
