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
import pekko.stream.scaladsl.{ Flow, Keep, Sink, Source }
import pekko.{ Done, NotUsed }

object SubstreamBoundariesBenchmark {
  final val Size = 8192
  private final val Block = 128
  final class Item(val index: Int)

  final class Run(kind: String, pass: Item => Item)(implicit system: ActorSystem) {
    private val data = Array.tabulate(Size)(new Item(_))
    private var received = 0
    private val input = Source.fromIterator(() => data.iterator)
    private val collector = Sink.foreach[Item] { item =>
      if (received >= Size || item.index != received || (item ne data(received)))
        throw new IllegalStateException("Unexpected item at " + received)
      received += 1
    }

    private def runToEnd[M](source: Source[Item, M]): () => Future[Done] = {
      val graph = source.toMat(collector)(Keep.right)
      () => graph.run()
    }

    private val start: () => Future[Done] = kind match {
      case "plain"  => runToEnd(input.map(pass))
      case "single" => runToEnd(input.flatMapConcat(Source.single).map(pass))
      case "in"     => runToEnd(Source.lazySource(() => input.map(pass)))
      case "out"    =>
        val inner = Flow[Item].map(pass).toMat(collector)(Keep.right)
        val graph = input.toMat(Sink.lazySink(() => inner))(Keep.right)
        // Materializing the lazy sink is not enough: wait for its collector to finish too.
        () => Await.result(graph.run(), 20.seconds)
      case "both" | "async" =>
        val middle = Flow[Item].map(pass)
        val selected = if (kind == "async") middle.async else middle
        val inner = Flow[Item].map(pass).via(selected).map(pass)
        runToEnd(input.via(Flow.fromMaterializer[Item, Item, NotUsed]((_, _) => inner)))
      case "chunks" =>
        val groups = data.grouped(Block).toVector
        runToEnd(Source(groups).flatMapConcat(batch => Source.fromIterator(() => batch.iterator).map(pass)))
      case other => throw new IllegalArgumentException(s"Unknown benchmark shape: $other")
    }

    def once(): Int = {
      received = 0
      Await.result(start(), 20.seconds)
      require(received == Size, s"$kind observed $received")
      received
    }
  }
}

/**
 * Measures materialization and checked delivery per element. Use -prof gc to compare B/op.
 * Plain and single bypass the boundaries; in and out exercise SubSink and SubSource respectively.
 * Both and async cross both directions; chunks materializes 64 successive 128-element sources.
 */
@State(Scope.Thread)
@Threads(1)
@OutputTimeUnit(TimeUnit.SECONDS)
@BenchmarkMode(Array(Mode.Throughput))
class SubstreamBoundariesBenchmark {
  import SubstreamBoundariesBenchmark._

  @Param(Array("plain", "single", "in", "out", "both", "async", "chunks"))
  var shape: String = _

  private implicit var system: ActorSystem = _
  private var current: Run = _

  @Setup(Level.Trial)
  def setup(): Unit = {
    system = ActorSystem("SubstreamRate")
    try {
      SystemMaterializer(system).materializer
      current = new Run(shape, item => item)
    } catch {
      case NonFatal(ex) =>
        // JMH skips trial teardown if setup fails.
        try close()
        catch { case NonFatal(cleanup) => ex.addSuppressed(cleanup) }
        throw ex
    }
  }

  @Benchmark
  @OperationsPerInvocation(Size)
  def transfer(): Int = current.once()

  @TearDown(Level.Trial)
  def close(): Unit =
    if (system ne null) {
      Await.result(system.terminate(), 20.seconds)
      system = null
    }
}
