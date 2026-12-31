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

package org.apache.pekko.util

import java.util.concurrent.TimeUnit

import scala.concurrent.ExecutionContext

import org.openjdk.jmh.annotations._

@State(Scope.Thread)
@BenchmarkMode(Array(Mode.AverageTime))
@OutputTimeUnit(TimeUnit.NANOSECONDS)
class SerializedSuspendableExecutionContextBenchmark {
  private final val BatchSize = 1024

  private val context = SerializedSuspendableExecutionContext(Int.MaxValue)(ExecutionContext.fromExecutor(_.run()))
  private var completed = 0
  private val increment: Runnable = () => completed += 1
  private val resubmit = new Runnable {
    override def run(): Unit = {
      completed += 1
      if (completed < BatchSize) context.execute(this)
    }
  }

  @Benchmark
  def submitWhileIdle(): Int = {
    completed = 0
    context.execute(increment)
    completed
  }

  @Benchmark
  @OperationsPerInvocation(BatchSize)
  def submitWhileRunning(): Int = {
    completed = 0
    context.execute(resubmit)
    completed
  }

  @Benchmark
  @OperationsPerInvocation(BatchSize)
  def submitWhileSuspended(): Int = {
    completed = 0
    context.suspend()
    var i = 0
    while (i < BatchSize) {
      context.execute(increment)
      i += 1
    }
    context.resume()
    completed
  }
}
