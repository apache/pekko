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

import java.util.concurrent.{ CountDownLatch, Executors, ThreadPoolExecutor, TimeUnit }
import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.{ Await, Future }
import scala.concurrent.duration._
import scala.util.control.NonFatal

import org.openjdk.jmh.annotations._

import org.apache.pekko
import pekko.actor.ActorSystem
import pekko.stream.scaladsl.{ Keep, Sink, Source }

import org.reactivestreams.{ Publisher, Subscriber, Subscription }

object FanoutDemandBenchmark {
  final val Size = 4096
  final class Token(val position: Int)
  private val items = Array.tabulate(Size * 2)(new Token(_))
  def stream(): Iterator[Token] = new Iterator[Token] {
    private var n = 0
    override def hasNext: Boolean = true
    override def next(): Token = {
      val result = items(n)
      n = (n + 1) & 8191
      result
    }
  }
  def waitFor(l: CountDownLatch, name: String): Unit =
    require(l.await(15, TimeUnit.SECONDS), name + " timed out")
  def parsePattern(kind: String): (Int, Boolean) =
    kind match {
      case "one"     => (1, false)
      case "batch32" => (32, false)
      case "burst32" => (32, true)
      case other     => throw new IllegalArgumentException(s"Unknown pattern: $other")
    }
  final class Reader(kind: String, ready: CountDownLatch, error: AtomicReference[Throwable])
      extends Subscriber[Token] {
    private val (block, burst) = parsePattern(kind)
    private var sub: Subscription = _
    private var done: CountDownLatch = _
    private var left = 0
    private var total = 0L
    private var expected = 0
    private def failure(t: Throwable): Unit = {
      error.compareAndSet(null, t)
      if (done != null) done.countDown()
    }
    override def onSubscribe(s: Subscription): Unit = {
      if (sub != null) {
        s.cancel()
        failure(new IllegalStateException("duplicate subscription"))
      } else sub = s
      ready.countDown()
    }
    private def issue(): Unit =
      if (burst) {
        var n = 0
        while (n < block) {
          sub.request(1L)
          n += 1
        }
      } else sub.request(block.toLong)
    def begin(barrier: CountDownLatch): Unit = synchronized {
      require(left == 0)
      done = barrier
      left = Size
      issue()
    }
    override def onNext(t: Token): Unit = {
      // Serialize the first replenishment with the opening request only.
      if (left == Size) synchronized { () }
      if (left <= 0 || t.position != expected) failure(new IllegalStateException("unexpected sequence"))
      else {
        total += 1
        expected = (expected + 1) & 8191
        left -= 1
        if (left == 0) done.countDown()
        else if (left % block == 0) issue()
      }
    }
    override def onError(t: Throwable): Unit = failure(t)
    override def onComplete(): Unit = failure(new IllegalStateException("unexpected completion"))
    def count: Long = total
    def cancel(): Unit = if (sub != null) sub.cancel()
  }
  final class Joiner(ready: CountDownLatch, err: AtomicReference[Throwable]) extends Subscriber[Token] {
    private var sub: Subscription = _
    override def onSubscribe(s: Subscription): Unit = {
      if (sub != null) {
        s.cancel()
        err.compareAndSet(null, new IllegalStateException("second subscription"))
      } else sub = s
      ready.countDown()
    }
    override def onNext(t: Token): Unit = err.compareAndSet(null, new IllegalStateException("no credit"))
    override def onError(t: Throwable): Unit = err.compareAndSet(null, t)
    override def onComplete(): Unit = err.compareAndSet(null, new IllegalStateException("early completion"))
    def cancel(): Unit = if (sub != null) sub.cancel()
  }
}

@State(Scope.Benchmark)
@Threads(1)
@OutputTimeUnit(TimeUnit.SECONDS)
@BenchmarkMode(Array(Mode.Throughput))
class FanoutSteadyDemandBenchmark {
  import FanoutDemandBenchmark._
  @Param(Array("1", "8")) var readers = 0
  @Param(Array("one", "batch32", "burst32")) var pattern: String = _
  private implicit var system: ActorSystem = _
  private var stopped: Future[org.apache.pekko.Done] = _
  private var consumers: Array[Reader] = _
  private val error = new AtomicReference[Throwable]()
  private var end = 0L
  @Setup(Level.Trial)
  def setup(): Unit = {
    parsePattern(pattern)
    system = ActorSystem("FanoutWindow")
    try {
      val (closed, pub) = Source
        .fromIterator(() => stream())
        .watchTermination(Keep.right)
        .toMat(Sink.asPublisher[Token](true))(Keep.both)
        .run()
      stopped = closed
      val ready = new CountDownLatch(readers)
      consumers = Array.fill(readers)(new Reader(pattern, ready, error))
      consumers.foreach(c => pub.subscribe(c))
      waitFor(ready, "subscriptions")
      require(error.get() == null)
    } catch {
      case NonFatal(ex) =>
        try {
          if (consumers != null) consumers.foreach(_.cancel())
          if (system != null) Await.result(system.terminate(), 15.seconds)
        } catch {
          case NonFatal(cleanupEx) => ex.addSuppressed(cleanupEx)
        }
        throw ex
    }
  }
  @Benchmark
  @OperationsPerInvocation(4096)
  def transfer(): Long = {
    val done = new CountDownLatch(readers)
    var i = 0
    while (i < readers) {
      consumers(i).begin(done)
      i += 1
    }
    waitFor(done, "delivery")
    if (error.get() != null) throw new IllegalStateException("delivery failed", error.get())
    end += Size
    i = 0
    while (i < readers) {
      require(consumers(i).count == end)
      i += 1
    }
    end
  }
  @TearDown(Level.Trial)
  def close(): Unit =
    try {
      if (consumers != null) consumers.foreach(_.cancel())
      if (stopped != null) Await.result(stopped, 15.seconds)
      require(error.get() == null)
    } finally {
      if (system != null) Await.result(system.terminate(), 15.seconds)
    }
}

@State(Scope.Benchmark)
@Threads(1)
@OutputTimeUnit(TimeUnit.SECONDS)
@BenchmarkMode(Array(Mode.Throughput))
class FanoutBurstDemandBenchmark {
  import FanoutDemandBenchmark._
  @Param(Array("1", "4")) var workers = 0
  @Param(Array("8", "32")) var readers = 0
  private implicit var system: ActorSystem = _
  private var pool: ThreadPoolExecutor = _
  @Setup(Level.Trial)
  def setup(): Unit = {
    system = ActorSystem("FanoutJoin")
    try {
      pool = Executors.newFixedThreadPool(workers).asInstanceOf[ThreadPoolExecutor]
      pool.prestartAllCoreThreads()
    } catch {
      case NonFatal(ex) =>
        try {
          if (pool != null) pool.shutdownNow()
          if (system != null) Await.result(system.terminate(), 15.seconds)
        } catch {
          case NonFatal(cleanupEx) => ex.addSuppressed(cleanupEx)
        }
        throw ex
    }
  }
  // One operation includes materialization, registration, cancellation and upstream stop.
  @Benchmark
  def joinAndClose(): Int = {
    val (upstream, pub) = Source.maybe[Token].toMat(Sink.asPublisher[Token](true))(Keep.both).run()
    val ready = new CountDownLatch(readers)
    val err = new AtomicReference[Throwable]()
    val cohort = Array.fill(readers)(new Joiner(ready, err))
    val opened = new CountDownLatch(1)
    val waiting = new CountDownLatch(workers)
    val issued = new CountDownLatch(workers)
    for (id <- 0 until workers)
      pool.execute(new Runnable {
        override def run(): Unit = {
          waiting.countDown()
          waitFor(opened, "registration gate")
          var i = id
          while (i < readers) {
            pub.subscribe(cohort(i))
            i += workers
          }
          issued.countDown()
        }
      })
    waitFor(waiting, "registration workers")
    opened.countDown()
    waitFor(issued, "registration returns")
    waitFor(ready, "onSubscribe")
    cohort.foreach(_.cancel())
    require(Await.result(upstream.future, 15.seconds).isEmpty)
    if (err.get() != null) throw new IllegalStateException("unexpected terminal", err.get())
    readers
  }
  @TearDown(Level.Trial)
  def close(): Unit =
    try {
      if (pool != null) {
        pool.shutdown()
        require(pool.awaitTermination(15, TimeUnit.SECONDS), "pool termination timed out")
      }
    } finally {
      if (system != null) Await.result(system.terminate(), 15.seconds)
    }
}

@State(Scope.Benchmark)
@Threads(1)
@OutputTimeUnit(TimeUnit.SECONDS)
@BenchmarkMode(Array(Mode.Throughput))
class FanoutBuildDemandBenchmark {
  @Benchmark
  def blueprint(): Sink[FanoutDemandBenchmark.Token, Publisher[FanoutDemandBenchmark.Token]] =
    Sink.asPublisher[FanoutDemandBenchmark.Token](true)
}
