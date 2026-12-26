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

import scala.concurrent.{ Await, Future }
import scala.concurrent.duration._
import scala.util.control.NonFatal

import org.openjdk.jmh.annotations._

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.stream.scaladsl.{ Keep, RunnableGraph, Sink, Source }

/**
 * One operation materializes a prebuilt graph and waits for its result, not for cancellation delivery.
 * Use the same benchmark source on both revisions. Add -prof gc for bytes per materialization.
 */
@State(Scope.Benchmark)
@OutputTimeUnit(TimeUnit.SECONDS)
@BenchmarkMode(Array(Mode.Throughput))
class PredicateSinkBenchmark {
  // 1 decides on the first element; 0 requires the entire range and normal upstream completion.
  @Param(Array("1", "0"))
  var target: Int = 0

  private implicit var system: ActorSystem = null
  private var existsGraph: RunnableGraph[Future[Boolean]] = null
  private var forallGraph: RunnableGraph[Future[Boolean]] = null
  private var noneGraph: RunnableGraph[Future[Boolean]] = null

  @Setup
  def setup(): Unit = {
    system = ActorSystem("PredicateSinkBenchmark")
    try {
      val source = Source(1 to 4096)
      val value = target
      existsGraph = source.toMat(Sink.exists[Int](_ == value))(Keep.right)
      forallGraph = source.toMat(Sink.forall[Int](_ != value))(Keep.right)
      noneGraph = source.toMat(Sink.none[Int](_ == value))(Keep.right)
      require(exists() == (value == 1))
      require(forall() == (value == 0))
      require(none() == (value == 0))
    } catch {
      case NonFatal(ex) =>
        shutdown()
        throw ex
    }
  }

  @TearDown
  def shutdown(): Unit =
    if (system ne null) {
      try Await.result(system.terminate(), 5.seconds)
      finally system = null
    }

  @Benchmark
  def exists(): Boolean = Await.result(existsGraph.run(), 5.seconds)

  @Benchmark
  def forall(): Boolean = Await.result(forallGraph.run(), 5.seconds)

  @Benchmark
  def none(): Boolean = Await.result(noneGraph.run(), 5.seconds)
}
