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
import pekko.Done
import pekko.actor.ActorSystem
import pekko.remote.artery.BenchTestSourceSameElement
import pekko.stream.scaladsl.{ Flow, Keep, RunnableGraph, Sink, Source }
import pekko.stream.stage.{ GraphStage, GraphStageLogic, InHandler, OutHandler }

object GraphStageEmitBenchmark {
  final val OperationsPerInvocation = 100000

  private final class DirectEmitStage extends GraphStage[FlowShape[java.lang.Integer, java.lang.Integer]] {
    private val in = Inlet[java.lang.Integer]("DirectEmitStage.in")
    private val out = Outlet[java.lang.Integer]("DirectEmitStage.out")
    override val shape: FlowShape[java.lang.Integer, java.lang.Integer] = FlowShape(in, out)

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with InHandler with OutHandler {
        override def onPush(): Unit = emit(out, grab(in))
        override def onPull(): Unit = pull(in)
        setHandlers(in, out, this)
      }
  }

  private final class QueuedPairEmitStage extends GraphStage[FlowShape[java.lang.Integer, java.lang.Integer]] {
    private val in = Inlet[java.lang.Integer]("QueuedPairEmitStage.in")
    private val out = Outlet[java.lang.Integer]("QueuedPairEmitStage.out")
    override val shape: FlowShape[java.lang.Integer, java.lang.Integer] = FlowShape(in, out)

    override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
      new GraphStageLogic(shape) with InHandler with OutHandler {
        override def onPush(): Unit = {
          val elem = grab(in)
          emit(out, elem)
          emit(out, elem)
        }
        override def onPull(): Unit = pull(in)
        setHandlers(in, out, this)
      }
  }
}

@State(Scope.Benchmark)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@BenchmarkMode(Array(Mode.AverageTime))
@Fork(3)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
class GraphStageEmitBenchmark {
  import GraphStageEmitBenchmark._

  implicit private var system: ActorSystem = _
  private var directEmitGraph: RunnableGraph[Future[Done]] = _
  private var queuedPairGraph: RunnableGraph[Future[Done]] = _
  private var intersperseGraph: RunnableGraph[Future[Done]] = _

  @Setup(Level.Trial)
  def setup(): Unit = {
    system = ActorSystem("GraphStageEmitBenchmark")
    try {
      SystemMaterializer(system).materializer
      val zero = Integer.valueOf(0)
      val one = Integer.valueOf(1)

      directEmitGraph =
        Source.fromGraph(new BenchTestSourceSameElement[java.lang.Integer](OperationsPerInvocation, one))
          .via(new DirectEmitStage)
          .toMat(Sink.ignore)(Keep.right)

      queuedPairGraph =
        Source.fromGraph(new BenchTestSourceSameElement[java.lang.Integer](OperationsPerInvocation / 2, one))
          .via(new QueuedPairEmitStage)
          .toMat(Sink.ignore)(Keep.right)

      intersperseGraph =
        Source.fromGraph(new BenchTestSourceSameElement[java.lang.Integer](OperationsPerInvocation / 2, one))
          .via(Flow[java.lang.Integer].intersperse(zero))
          .toMat(Sink.ignore)(Keep.right)
    } catch {
      case NonFatal(ex) =>
        try tearDown()
        catch { case NonFatal(cleanup) => ex.addSuppressed(cleanup) }
        throw ex
    }
  }

  @TearDown(Level.Trial)
  def tearDown(): Unit =
    if (system ne null) {
      Await.result(system.terminate(), 30.seconds)
      system = null
    }

  @Benchmark
  @OperationsPerInvocation(OperationsPerInvocation)
  def emitDirect100k(): Done =
    Await.result(directEmitGraph.run(), 30.seconds)

  @Benchmark
  @OperationsPerInvocation(OperationsPerInvocation)
  def emitQueuedPair100k(): Done =
    Await.result(queuedPairGraph.run(), 30.seconds)

  @Benchmark
  @OperationsPerInvocation(OperationsPerInvocation)
  def intersperseEmitMultiple100k(): Done =
    Await.result(intersperseGraph.run(), 30.seconds)
}
