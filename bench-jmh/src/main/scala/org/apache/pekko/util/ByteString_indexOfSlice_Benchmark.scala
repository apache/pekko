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

package org.apache.pekko.util

import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

import org.openjdk.jmh.annotations._

@State(Scope.Benchmark)
@Measurement(timeUnit = TimeUnit.MILLISECONDS)
class ByteString_indexOfSlice_Benchmark {
  val start = ByteString("abcdefg") ++ ByteString("hijklmno") ++ ByteString("pqrstuv")
  val bss = start ++ start ++ start ++ start ++ start ++ ByteString("xyz")

  val bs = bss.compact // compacted
  val xyz = "xyz".getBytes(StandardCharsets.UTF_8)
  val hv = "hijklmnopqrstuv".getBytes(StandardCharsets.UTF_8)
  // A ByteString needle selects the Seq overload. Its first match spans two fragments in bss.
  val hvByteString = ByteString(hv)

  // Realistic multi-line HTTP headers separated by CRLF and terminated by CRLFCRLF.
  val httpHeaderEnd = "\r\n\r\n".getBytes(StandardCharsets.UTF_8)
  val bssHttpHeaders: ByteString = {
    val lines = (0 until 20).map(i =>
      ByteString(s"X-Custom-Header-$i: value-payload-$i-0123456789abcdef\r\n"))
    lines.reduce(_ ++ _) ++ ByteString("\r\nbody-bytes")
  }
  val bsHttpHeaders: ByteString = bssHttpHeaders.compact

  // Dense false starts: 4 KiB of '\r' bytes followed by "\r\n".
  val crlf = "\r\n".getBytes(StandardCharsets.UTF_8)
  val bssDenseFalseStarts: ByteString = {
    val chunk = Array.fill[Byte](64)('\r'.toByte)
    (0 until 64).map(_ => ByteString.fromArrayUnsafe(chunk.clone())).reduce(_ ++ _) ++ ByteString("\r\n")
  }
  val bsDenseFalseStarts: ByteString = bssDenseFalseStarts.compact

  @Benchmark
  def bss_indexOfSlice: Int = bss.indexOfSlice(xyz, 1)

  @Benchmark
  def bs_indexOfSlice_xyz: Int = bs.indexOfSlice(xyz, 1)

  @Benchmark
  def bs_indexOfSlice_hv: Int = bs.indexOfSlice(hv, 1)

  @Benchmark
  def bss_indexOfSlice_hv: Int = bss.indexOfSlice(hv, 1)

  @Benchmark
  def bs_indexOfSlice_hvByteString: Int = bs.indexOfSlice(hvByteString, 1)

  @Benchmark
  def bss_indexOfSlice_hvByteString: Int = bss.indexOfSlice(hvByteString, 1)

  @Benchmark
  def bs_indexOfSlice_httpHeaderEnd: Int = bsHttpHeaders.indexOfSlice(httpHeaderEnd, 0)

  @Benchmark
  def bss_indexOfSlice_httpHeaderEnd: Int = bssHttpHeaders.indexOfSlice(httpHeaderEnd, 0)

  @Benchmark
  def bs_indexOfSlice_denseFalseStarts: Int = bsDenseFalseStarts.indexOfSlice(crlf, 0)

  @Benchmark
  def bss_indexOfSlice_denseFalseStarts: Int = bssDenseFalseStarts.indexOfSlice(crlf, 0)
}
