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

package org.apache.pekko.stream

import java.util.concurrent.TimeUnit

import scala.concurrent.duration._
import scala.concurrent.{ Await, Future }

import org.openjdk.jmh.annotations._

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.stream.scaladsl._
import pekko.util.ByteString

@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@BenchmarkMode(Array(Mode.AverageTime))
class DelimiterFramingBenchmark {

  private implicit var system: ActorSystem = _

  private var falseStartLargeFrameGraph: RunnableGraph[Future[Int]] = _
  private var singleByteNewlineGraph: RunnableGraph[Future[Int]] = _

  @Setup(Level.Trial)
  def setup(): Unit = {
    system = ActorSystem("DelimiterFramingBenchmark")
    SystemMaterializer(system).materializer

    val countSink = Sink.fold[Int, ByteString](0)((acc, bs) => acc + bs.length)

    // 64 KiB frame with an isolated false '\r' near offset 63 KiB
    val frameSize = 64 * 1024
    val falseStartBytes = Array.fill(frameSize)('a'.toByte)
    falseStartBytes(frameSize - 1024) = '\r'.toByte
    falseStartBytes(frameSize - 1023) = 'x'.toByte
    val largeFrameInput = (ByteString.fromArrayUnsafe(falseStartBytes) ++ ByteString("\r\nsecond\r\n")).compact
    falseStartLargeFrameGraph = Source
      .single(largeFrameInput)
      .via(Framing.delimiter(ByteString("\r\n"), maximumFrameLength = frameSize + 1024))
      .toMat(countSink)(Keep.right)

    // Single-byte '\n' delimiter: 16 x 64 KiB (1 MiB, 4096 frames)
    val linePayload = "a" * 255 + "\n"
    val singleByteInput = ByteString(linePayload * 256).compact
    singleByteNewlineGraph = Source
      .repeat(singleByteInput)
      .take(16)
      .via(Framing.delimiter(ByteString("\n"), maximumFrameLength = 1024))
      .toMat(countSink)(Keep.right)
  }

  @TearDown(Level.Trial)
  def shutdown(): Unit = {
    Await.result(system.terminate(), 10.seconds)
  }

  @Benchmark
  def falseStartInLargeFrame(): Int =
    Await.result(falseStartLargeFrameGraph.run(), 10.seconds)

  @Benchmark
  def singleByteNewline(): Int =
    Await.result(singleByteNewlineGraph.run(), 10.seconds)
}
