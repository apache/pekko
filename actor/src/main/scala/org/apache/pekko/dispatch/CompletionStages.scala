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

import java.util.{ Objects, Optional }
import java.util.concurrent.CompletableFuture.completedFuture
import java.util.concurrent.atomic.{ AtomicInteger, AtomicReference }
import java.util.concurrent.{ CompletableFuture, CompletionException, CompletionStage, Executor }
import java.util.function.BiConsumer

import org.apache.pekko

/**
 * CompletionStages provides utilities for working with `CompletionStage`s.
 */
object CompletionStages {

  /**
   * Convert a `CompletionStage` to a Scala `Future`.
   *
   * @deprecated Use `scala.jdk.javaapi.FutureConverters.asScala` instead.
   */
  @deprecated("Use scala.jdk.javaapi.FutureConverters.asScala instead.", since = "2.0.0")
  def asScala[T](stage: CompletionStage[T]): scala.concurrent.Future[T] = {
    import scala.jdk.FutureConverters._
    stage.asScala
  }

  /**
   * Return the first `CompletionStage` in the given `Iterable` that matches the given predicate.
   * If no stage matches the predicate, an empty `Optional` is returned.
   *
   * @param stages   the stages to search through
   * @param predicate the predicate to apply to each completed stage
   * @return a `CompletionStage` that, when completed, will contain an `Optional` with the first matching element,
   *         or an empty `Optional` if none matched
   * @since 1.2.0
   */
  def find[T <: AnyRef](
      stages: java.lang.Iterable[? <: CompletionStage[? <: T]],
      predicate: pekko.japi.function.Function[T, java.lang.Boolean]
  ): CompletionStage[Optional[T]] =
    new FindDriver[T](stages.iterator(), predicate).start()

  /**
   * Returns a new `CompletionStage` that, when completed, will contain the result of the first
   * of the given stages to complete, with the same value or exception.
   *
   * If the given iterable is empty, the returned stage never completes.
   * @param stages the stages
   * @return a `CompletionStage` that, when completed, will contain the result of the first stage to complete
   *         with the same value or exception.
   * @since 1.2.0
   */
  def firstCompletedOf[T <: AnyRef](stages: java.lang.Iterable[? <: CompletionStage[? <: T]]): CompletionStage[T] = {
    val iterator = stages.iterator()
    if (!iterator.hasNext) {
      new CompletableFuture[T]() // never completes
    } else {
      val promise = new CompletableFuture[T]()
      val holder = new AtomicReference[CompletableFuture[T]](promise) with BiConsumer[T, Throwable] {
        override def accept(t: T, ex: Throwable): Unit = {
          val current = getAndSet(null)
          if (current ne null) {
            if (ex != null) current.completeExceptionally(ex)
            else current.complete(t)
          }
        }
      }
      while (iterator.hasNext && (holder.get() ne null)) {
        iterator.next().whenComplete(holder)
      }
      promise
    }
  }

  // Runs the callback of a stage on the thread that completes the stage, whatever the stage would do by default.
  private val SameThread: Executor = _.run()

  // What a dependent stage sees after one of the composing methods of CompletableFuture: a CompletionException
  // is kept, anything else becomes the cause of a new one.
  private def completionException(ex: Throwable): Throwable = ex match {
    case _: CompletionException => ex
    case _                      => new CompletionException(ex)
  }

  // A stage as something whose value can be read once it is known. A stage need not be a CompletableFuture, and
  // one that is may still refuse to be read, like the one behind minimalCompletionStage: toCompletableFuture
  // is what gives a future that can be read, and null stands for a stage that does not offer one.
  private def toCompletableFuture[T](stage: CompletionStage[? <: T]): CompletableFuture[T] =
    try stage.toCompletableFuture.asInstanceOf[CompletableFuture[T]]
    catch {
      case _: UnsupportedOperationException => null
    }

  /**
   * Runs one call of `find`, `fold`, `reduce`, `sequence` or `traverse`. It owns the result, the iterator and
   * the state accumulated so far, and takes the stages one at a time in a loop, so that nothing is chained
   * per element.
   *
   * The counter this class extends counts the reasons to run the loop: the call itself, and then each callback
   * of a stage. Whoever raises it from zero runs the loop until it is back at zero; a callback that finds it
   * raised only leaves its outcome behind for the loop that is running. A stage that calls back while
   * the callback is being registered therefore cannot grow the stack, and a stage that another thread completes
   * while the loop is still running is not handled concurrently. The other fields are plain: at most one stage
   * is awaited at a time, the fields are only used by the callback of that stage and by whoever runs the loop,
   * and the updates of the counter order those uses.
   */
  private abstract class Driver[T, R](iterator: java.util.Iterator[? <: CompletionStage[? <: T]])
      extends AtomicInteger(1)
      with BiConsumer[T, Throwable] {
    protected final val result = new CompletableFuture[R]()
    private var stopped = false
    private var value: T = _
    private var failure: Throwable = _

    /** Handles the value of the next stage, and may complete the result. */
    protected def onValue(value: T): Unit

    /** Handles the failure of the next stage. */
    protected def onFailure(ex: Throwable): Unit = fail(ex)

    /** Called once every stage has been handled: stops the loop and sees to it that the result is completed. */
    protected def onEnd(): Unit

    /** No further stage is taken after this. */
    protected final def stop(): Unit = stopped = true

    protected final def complete(value: R): Unit = {
      stop()
      result.complete(value)
    }

    protected final def fail(ex: Throwable): Unit = {
      stop()
      result.completeExceptionally(completionException(ex))
    }

    final def start(): CompletionStage[R] = {
      drain(resumed = false)
      result
    }

    override final def accept(t: T, ex: Throwable): Unit = {
      value = t
      failure = ex
      if (getAndIncrement() == 0) drain(resumed = true)
    }

    private def drain(resumed: Boolean): Unit = {
      // every pass but the first of the call itself starts with the outcome of the stage that was awaited
      var awaited = resumed
      do {
        if (!stopped) {
          try {
            if (awaited) {
              val ex = failure
              val v = value
              failure = null
              value = null.asInstanceOf[T]
              if (ex ne null) onFailure(ex) else onValue(v)
            }
            var waiting = false
            while (!stopped && !waiting) {
              if (!iterator.hasNext) onEnd()
              else {
                val stage = iterator.next()
                val future = toCompletableFuture[T](stage)
                if (future eq null) {
                  stage.whenCompleteAsync(this, SameThread)
                  waiting = true
                } else if (future.isDone && !future.isCompletedExceptionally)
                  onValue(future.getNow(null.asInstanceOf[T]))
                else {
                  // Also for a failed stage, which calls back at once: failures are handled in one place.
                  // A plain CompletableFuture runs the callback on the thread that completes it as it is,
                  // which is cheaper than going through an executor; a subclass may have changed that.
                  if (future.getClass eq classOf[CompletableFuture[?]]) future.whenComplete(this)
                  else future.whenCompleteAsync(this, SameThread)
                  waiting = true
                }
              }
            }
          } catch {
            // as CompletableFuture does for a function it runs, since nothing else would complete the result
            case t: Throwable => fail(t)
          }
        }
        awaited = true
      } while (decrementAndGet() != 0)
    }
  }

  private final class FindDriver[T <: AnyRef](
      iterator: java.util.Iterator[? <: CompletionStage[? <: T]],
      predicate: pekko.japi.function.Function[T, java.lang.Boolean])
      extends Driver[T, Optional[T]](iterator) {
    override protected def onValue(value: T): Unit =
      if (predicate(value)) complete(Optional.of(value))

    override protected def onEnd(): Unit = complete(Optional.empty())
  }

  /**
   * `fold` starts with its zero as the accumulated value, `reduce` takes the value of the first stage for it.
   */
  private final class FoldDriver[T, R](
      iterator: java.util.Iterator[? <: CompletionStage[? <: T]],
      private var accumulated: R,
      private var hasAccumulated: Boolean,
      function: pekko.japi.function.Function2[R, T, R])
      extends Driver[T, R](iterator) {
    override protected def onValue(value: T): Unit =
      if (hasAccumulated) accumulated = function(accumulated, value)
      else {
        accumulated = value.asInstanceOf[R]
        hasAccumulated = true
      }

    override protected def onEnd(): Unit =
      if (hasAccumulated) complete(accumulated)
      else {
        stop()
        result.completeExceptionally(new NoSuchElementException("reduce of an empty iterable of CompletionStages"))
      }
  }

  /**
   * `slots` holds every stage of the call to begin with. Each stage is replaced by its value once that is
   * known, so the same list ends up as the list of the results, which is why it is used with two element types.
   * A failed stage does not end the call: the result is completed after the last stage, with the failure of the
   * first failed stage in the order of the list.
   */
  private final class SequenceDriver[T](slots: java.util.ArrayList[CompletionStage[? <: T]], executor: Executor)
      extends Driver[T, java.util.List[T]](slots.iterator())
      with Runnable {
    private var index = 0
    private var firstFailure: Throwable = _

    override protected def onValue(value: T): Unit = {
      slots.asInstanceOf[java.util.ArrayList[T]].set(index, value)
      index += 1
    }

    override protected def onFailure(ex: Throwable): Unit = {
      if (firstFailure eq null) firstFailure = ex
      index += 1
    }

    override protected def onEnd(): Unit = {
      stop()
      if (executor eq null) run() else executor.execute(this)
    }

    override def run(): Unit =
      if (firstFailure eq null) result.complete(slots.asInstanceOf[java.util.List[T]])
      else result.completeExceptionally(completionException(firstFailure))
  }

  /**
   * Aggregate the results of the given stages using the given associative function and a zero value.
   * The stages are processed in the order they are given.
   *
   * @param zero     the zero value
   * @param stages   the stages to aggregate
   * @param function the associative function to use for aggregation
   * @return a `CompletionStage` that, when completed, will contain the aggregated result
   * @since 1.2.0
   */
  def fold[T <: AnyRef, R](
      zero: R,
      stages: java.lang.Iterable[? <: CompletionStage[? <: T]],
      function: pekko.japi.function.Function2[R, T, R]): CompletionStage[R] =
    new FoldDriver[T, R](stages.iterator(), zero, true, function).start()

  /**
   * Reduce the results of the given stages using the given associative function.
   * The stages are processed in the order they are given.
   * If the given iterable is empty, the returned stage is completed with a `NoSuchElementException`.
   *
   * @param stages   the stages to reduce
   * @param function the associative function to use for reduction
   * @return a `CompletionStage` that, when completed, will contain the reduced result of the stages
   *         or a `NoSuchElementException` if the given iterable is empty
   * @since 1.2.0
   */
  def reduce[T <: AnyRef, R >: T](
      stages: java.lang.Iterable[? <: CompletionStage[? <: T]],
      function: pekko.japi.function.Function2[R, T, R]): CompletionStage[R] =
    new FoldDriver[T, R](stages.iterator(), null.asInstanceOf[R], false, function).start()

  private def newSlots[T](input: java.lang.Iterable[?]): java.util.ArrayList[CompletionStage[? <: T]] =
    input match {
      case collection: java.util.Collection[?] => new java.util.ArrayList(collection.size)
      case _                                   => new java.util.ArrayList()
    }

  private def sequenceSlots[T](
      slots: java.util.ArrayList[CompletionStage[? <: T]],
      executor: Executor): CompletionStage[java.util.List[T]] =
    if (slots.isEmpty) completedFuture(new java.util.ArrayList[T]())
    else new SequenceDriver[T](slots, executor).start()

  /**
   * Transform a `java.lang.Iterable` of `CompletionStage`s into a single `CompletionStage` with a `java.util.List`
   * of all the results.
   * The stages are processed in the order they are given.
   *
   * @param stages the stages to sequence
   * @param executor the executor to use for asynchronous execution, or `null` to use synchronous execution
   * @return a `CompletionStage` that, when completed, will contain a `java.util.List` with all the results
   * @since 1.2.0
   */
  def sequence[T](
      stages: java.lang.Iterable[? <: CompletionStage[? <: T]],
      executor: Executor): CompletionStage[java.util.List[T]] = {
    val slots = newSlots[T](stages)
    val iterator = stages.iterator()
    while (iterator.hasNext) {
      slots.add(Objects.requireNonNull(iterator.next()))
    }
    sequenceSlots(slots, executor)
  }

  /**
   * Transform a `java.lang.Iterable` of `CompletionStage`s into a single `CompletionStage` with a `java.util.List`
   * of all the results.
   * The stages are processed in the order they are given.
   *
   * @param input the input iterable
   * @param function the function to apply to each element
   * @param executor the executor to use for asynchronous execution, or `null` to use synchronous execution
   * @return a `CompletionStage` that, when completed, will contain a `java.util.List` with all the results
   * @since 1.2.0
   */
  def traverse[T, R](
      input: java.lang.Iterable[T],
      function: pekko.japi.function.Function[T, CompletionStage[R]],
      executor: Executor): CompletionStage[java.util.List[R]] = {
    val slots = newSlots[R](input)
    val iterator = input.iterator()
    while (iterator.hasNext) {
      slots.add(Objects.requireNonNull(function.apply(iterator.next())))
    }
    sequenceSlots(slots, executor)
  }

}
