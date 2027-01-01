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

import scala.concurrent.Await
import scala.concurrent.Promise
import scala.concurrent.duration._

import org.openjdk.jmh.annotations._

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.ActorSystem
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source

@State(Scope.Benchmark)
@OutputTimeUnit(TimeUnit.SECONDS)
@BenchmarkMode(Array(Mode.Throughput))
class SinkOnCompleteBenchmark {
  @Param(Array("0", "1", "100", "10000"))
  var elements: Int = _

  private implicit val system: ActorSystem = ActorSystem("SinkOnCompleteBenchmark")
  private var source: Source[Int, NotUsed] = _

  @Setup
  def setup(): Unit = {
    source = elements match {
      case 0 => Source.empty[Int]
      case 1 => Source.single(1)
      case n => Source(Vector.fill(n)(1))
    }
  }

  // One operation includes sink construction, materialization and delivery of the terminal callback.
  @Benchmark
  def onComplete(): Done = {
    val completed = Promise[Done]()
    source.runWith(Sink.onComplete[Int](result => completed.complete(result)))
    Await.result(completed.future, 10.seconds)
  }

  @TearDown
  def shutdown(): Unit = {
    Await.result(system.terminate(), 10.seconds)
  }
}
