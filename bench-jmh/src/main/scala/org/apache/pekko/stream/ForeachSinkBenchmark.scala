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
import pekko.Done
import pekko.actor.ActorSystem
import pekko.stream.scaladsl._

@State(Scope.Thread)
@OutputTimeUnit(TimeUnit.SECONDS)
@BenchmarkMode(Array(Mode.Throughput))
class ForeachSinkBenchmark {
  implicit val system: ActorSystem = ActorSystem("ForeachSinkBenchmark")

  @Param(Array("1", "100000"))
  var elements: Int = 0

  private var graph: RunnableGraph[Future[Done]] = _
  private var sum = 0L

  @Setup
  def setup(): Unit = {
    SystemMaterializer(system).materializer
    graph = Source(1 to elements).toMat(Sink.foreach[Int](n => sum += n))(Keep.right)
  }

  @TearDown
  def shutdown(): Unit = {
    Await.result(system.terminate(), 5.seconds)
  }

  @Benchmark
  def foreach(): Long = {
    sum = 0L
    Await.result(graph.run(), 5.seconds)
    sum
  }
}
