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
import pekko.stream.scaladsl.{ Keep, RunnableGraph, Sink, Source }

import com.typesafe.config.{ Config, ConfigFactory }

private object HeadLastSinkBenchmark {
  val timeout: FiniteDuration = 5.seconds

  val config: Config = ConfigFactory.parseString(s"""
    pekko.stream.materializer.sync-processing-limit = ${Int.MaxValue}
  """).withFallback(ConfigFactory.load())
}

@State(Scope.Benchmark)
@OutputTimeUnit(TimeUnit.SECONDS)
@BenchmarkMode(Array(Mode.Throughput))
class HeadSinkBenchmark {
  import HeadLastSinkBenchmark._

  implicit val system: ActorSystem = ActorSystem("HeadSinkBenchmark", config)

  private val single = Source.single(1)
  private val headGraph = single.toMat(Sink.head)(Keep.right)
  private val headOptionGraph = single.toMat(Sink.headOption)(Keep.right)

  @Setup def setup(): Unit = {
    // eager init of materializer
    val _ = SystemMaterializer(system).materializer
  }

  @Benchmark def head(): Int = Await.result(headGraph.run(), timeout)
  @Benchmark def headOption(): Option[Int] = Await.result(headOptionGraph.run(), timeout)

  @TearDown def shutdown(): Unit = {
    Await.result(system.terminate(), timeout)
  }
}

@State(Scope.Benchmark)
@OutputTimeUnit(TimeUnit.SECONDS)
@BenchmarkMode(Array(Mode.Throughput))
class LastSinkBenchmark {
  import HeadLastSinkBenchmark._

  implicit val system: ActorSystem = ActorSystem("LastSinkBenchmark", config)

  @Param(Array("1", "100", "10000"))
  var elements: Int = 0

  private var lastGraph: RunnableGraph[Future[Int]] = _
  private var lastOptionGraph: RunnableGraph[Future[Option[Int]]] = _

  @Setup def setup(): Unit = {
    SystemMaterializer(system).materializer
    val source = if (elements == 1) Source.single(1) else Source((1 to elements).toList)
    lastGraph = source.toMat(Sink.last)(Keep.right)
    lastOptionGraph = source.toMat(Sink.lastOption)(Keep.right)
  }

  @Benchmark def last(): Int = Await.result(lastGraph.run(), timeout)
  @Benchmark def lastOption(): Option[Int] = Await.result(lastOptionGraph.run(), timeout)

  @TearDown def shutdown(): Unit = {
    Await.result(system.terminate(), timeout)
  }
}
