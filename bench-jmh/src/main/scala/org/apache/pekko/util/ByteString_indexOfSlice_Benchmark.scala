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
}
