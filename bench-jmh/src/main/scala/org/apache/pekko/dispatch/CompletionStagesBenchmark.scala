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

package org.apache.pekko.dispatch

import java.util.Optional
import java.util.concurrent.{ CompletableFuture, CompletionStage, TimeUnit }
import java.util.concurrent.CompletableFuture.completedFuture

import scala.concurrent.{ ExecutionContext, Future }
import scala.jdk.FutureConverters._

import org.openjdk.jmh.annotations._

import org.apache.pekko
import pekko.japi.function.{ Function => JFunction, Function2 => JFunction2 }
import pekko.util.SerializedSuspendableExecutionContext

object CompletionStagesBenchmark {
  val One: Integer = 1

  // neither of these allocates, so that the allocation rate is that of the traversal alone
  val Max: JFunction2[Integer, Integer, Integer] = (max, i) => if (i.intValue > max.intValue) i else max
  val Never: JFunction[Integer, java.lang.Boolean] = i => java.lang.Boolean.valueOf(i.intValue < 0)

  type Stages = java.util.Iterator[? <: CompletionStage[? <: Integer]]

  /**
   * `CompletionStages.fold` as it was first written. It nests one call per stage that is already completed,
   * so it is only measured for sizes that do not overflow the stack.
   */
  def foldRecursively(iterator: Stages, previous: Integer): CompletionStage[Integer] =
    if (iterator.hasNext) iterator.next().thenCompose { i => foldRecursively(iterator, Max(previous, i)) }
    else completedFuture(previous)

  /**
   * `CompletionStages.fold` as it was made stack-safe: each step is composed onto the previous one and run by
   * an executor of its own.
   */
  def foldWithSerializedExecutor(iterator: Stages, zero: Integer): CompletionStage[Integer] = {
    val executor = SerializedSuspendableExecutionContext(Int.MaxValue)(ExecutionContext.fromExecutor(_.run()))

    def loop(previous: Integer): CompletionStage[Integer] =
      if (!iterator.hasNext) completedFuture(previous)
      else iterator.next().thenComposeAsync(i => loop(Max(previous, i)), executor)

    loop(zero)
  }

  /**
   * `CompletionStages.sequence` as it was first written: one `thenCombine` per stage.
   */
  def sequenceWithThenCombine(iterator: Stages): CompletionStage[java.util.List[Integer]] = {
    var result: CompletionStage[java.util.List[Integer]] = completedFuture(new java.util.ArrayList[Integer]())
    while (iterator.hasNext) {
      result = result.thenCombine[Integer, java.util.List[Integer]](iterator.next(),
        (list, i) => {
          list.add(i)
          list
        })
    }
    result
  }
}

@State(Scope.Thread)
abstract class CompletionStagesBenchmarkInput {
  import CompletionStagesBenchmark.One

  def size: Int

  /**
   * - `completedFuture`: plain `CompletableFuture`s that are completed before the call
   * - `completedStage`: completed stages that are not plain `CompletableFuture`s
   * - `convertedFuture`: completed Scala `Future`s seen as stages, which run their callbacks on the common pool
   * - `pending`: `CompletableFuture`s that are completed in order, after the call
   */
  @Param(Array("completedFuture", "completedStage", "convertedFuture", "pending"))
  var stages: String = _

  private var completed: java.util.List[CompletionStage[Integer]] = _
  private var pending: Array[CompletableFuture[Integer]] = _

  @Setup
  def setup(): Unit = {
    completed = new java.util.ArrayList[CompletionStage[Integer]](size)
    stages match {
      case "completedFuture" => (0 until size).foreach(_ => completed.add(completedFuture(One)))
      case "completedStage"  => (0 until size).foreach(_ => completed.add(CompletableFuture.completedStage(One)))
      case "convertedFuture" => (0 until size).foreach(_ => completed.add(Future.successful(One).asJava))
      case "pending"         =>
        pending = new Array[CompletableFuture[Integer]](size)
        (0 until size).foreach(_ => completed.add(null))
    }
  }

  /** The stages to pass to the measured call. */
  final def input(): java.util.List[CompletionStage[Integer]] = {
    if (pending ne null) {
      var i = 0
      while (i < size) {
        val stage = new CompletableFuture[Integer]()
        pending(i) = stage
        completed.set(i, stage)
        i += 1
      }
    }
    completed
  }

  /** Completes the stages that are still pending, and waits for the result of the measured call. */
  final def await[R](result: CompletionStage[R]): R = {
    if (pending ne null) {
      var i = 0
      while (i < size) {
        pending(i).complete(One)
        i += 1
      }
    }
    result.toCompletableFuture.join()
  }
}

/**
 * Run with the GC profiler to see the allocation per call as well:
 * {{{
 * sbt "bench-jmh/Jmh/run -prof gc .*CompletionStagesBenchmark"
 * }}}
 */
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(1)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
class CompletionStagesBenchmark extends CompletionStagesBenchmarkInput {
  import CompletionStagesBenchmark._

  @Param(Array("1", "10", "100", "10000"))
  var size: Int = _

  @Benchmark
  def fold(): Integer = await(CompletionStages.fold[Integer, Integer](One, input(), Max))

  @Benchmark
  def reduce(): Integer = await(CompletionStages.reduce[Integer, Integer](input(), Max))

  @Benchmark
  def find(): Optional[Integer] = await(CompletionStages.find[Integer](input(), Never))

  @Benchmark
  def sequence(): java.util.List[Integer] = await(CompletionStages.sequence[Integer](input(), null))

  @Benchmark
  def foldWithSerializedExecutor(): Integer =
    await(CompletionStagesBenchmark.foldWithSerializedExecutor(input().iterator(), One))

  @Benchmark
  def sequenceWithThenCombine(): java.util.List[Integer] =
    await(CompletionStagesBenchmark.sequenceWithThenCombine(input().iterator()))
}

/**
 * The first implementation of `CompletionStages.fold`, for the sizes it can handle.
 */
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(1)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
class CompletionStagesRecursiveBenchmark extends CompletionStagesBenchmarkInput {
  import CompletionStagesBenchmark.One

  @Param(Array("1", "10", "100"))
  var size: Int = _

  @Benchmark
  def foldRecursively(): Integer =
    await(CompletionStagesBenchmark.foldRecursively(input().iterator(), One))
}
