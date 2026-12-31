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

import scala.collection.immutable
import scala.concurrent.{ Await, Future }
import scala.concurrent.duration._
import scala.util.control.NonFatal

import org.openjdk.jmh.annotations._

import org.apache.pekko
import pekko.{ Done, NotUsed }
import pekko.actor.ActorSystem
import pekko.remote.artery.BenchTestSourceSameElement
import pekko.stream.scaladsl.{ GraphDSL, MergePrioritized, RunnableGraph, Sink, Source }
import pekko.stream.stage.GraphStage

object MergePrioritizedBenchmark {
  final val OperationsPerInvocation = 96000
}

@State(Scope.Benchmark)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@BenchmarkMode(Array(Mode.AverageTime))
@Fork(3)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
class MergePrioritizedBenchmark {
  import MergePrioritizedBenchmark._

  @Param(Array("2", "3", "16"))
  var inletCount: Int = 0

  @Param(Array("list", "vector"))
  var seqKind: String = _

  implicit private var system: ActorSystem = _
  private var priorities: immutable.Seq[Int] = _
  private var drainGraph: RunnableGraph[Future[Done]] = _
  private var oneElementPerInletGraph: RunnableGraph[Future[Done]] = _

  @Setup(Level.Trial)
  def setup(): Unit = {
    system = ActorSystem("MergePrioritizedBenchmark")
    try {
      SystemMaterializer(system).materializer
      val weights = (1 to inletCount).map(i => (i % 8) + 1)
      priorities =
        if (seqKind == "vector") weights.toVector
        else weights.toList

      drainGraph = mergeGraph(OperationsPerInvocation / inletCount)
      oneElementPerInletGraph = mergeGraph(1)
    } catch {
      case NonFatal(ex) =>
        try tearDown()
        catch { case NonFatal(cleanup) => ex.addSuppressed(cleanup) }
        throw ex
    }
  }

  private def mergeGraph(elementsPerInlet: Int): RunnableGraph[Future[Done]] = {
    val elem = Integer.valueOf(1)
    val inputs: immutable.IndexedSeq[Graph[SourceShape[java.lang.Integer], NotUsed]] =
      Vector.fill(inletCount)(new BenchTestSourceSameElement(elementsPerInlet, elem))

    RunnableGraph.fromGraph(GraphDSL.createGraph(Sink.ignore) { implicit b => sink =>
      import GraphDSL.Implicits._
      val merge = b.add(MergePrioritized[java.lang.Integer](priorities))
      var i = 0
      while (i < inletCount) {
        Source.fromGraph(inputs(i)) ~> merge.in(i)
        i += 1
      }
      merge.out ~> sink
      ClosedShape
    })
  }

  @TearDown(Level.Trial)
  def tearDown(): Unit =
    if (system ne null) {
      Await.result(system.terminate(), 30.seconds)
      system = null
    }

  @Benchmark
  def constructStage(): GraphStage[UniformFanInShape[java.lang.Integer, java.lang.Integer]] =
    MergePrioritized[java.lang.Integer](priorities)

  @Benchmark
  def materialize(): Done =
    Await.result(oneElementPerInletGraph.run(), 30.seconds)

  @Benchmark
  @OperationsPerInvocation(OperationsPerInvocation)
  def drainReadyInlets(): Done =
    Await.result(drainGraph.run(), 30.seconds)
}
