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

import scala.util.control.NonFatal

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
   * The returned stage is normally completed by the thread that completes the last stage it has to wait for.
   * In a long chain of calls, where each one waits for the result of the one before, it may be completed by the
   * default executor of `CompletableFuture` instead, so that the chain doesn't overflow the stack.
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
   *
   * The returned stage is normally completed by the thread that completes the first of the stages.
   * In a long chain of calls, where each one waits for the result of the one before, it may be completed by the
   * default executor of `CompletableFuture` instead, so that the chain doesn't overflow the stack.
   *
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
          if (current ne null) completeResult(current, t, ex)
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

  // How many results a thread may complete on top of each other. Low enough for a small stack.
  private final val MaxNestedCompletions = 256

  /** How many results the current thread is completing, one on top of the other. */
  private final class Nesting {
    var depth = 0
  }

  private val nesting: ThreadLocal[Nesting] = ThreadLocal.withInitial(() => new Nesting)

  /**
   * Completes the result of a call, with the failure unless that is null.
   *
   * To complete a future runs what depends on it, which may be the callback of another call in this file that
   * then completes its own result, and so on: a long chain of calls would overflow the stack. So once a number
   * of completions are nested, the next one is left to another thread, which starts with an empty stack.
   *
   * It is not queued for the current thread: a callback of the user that this thread is running may be about to
   * wait for the result, and the queue would never be reached.
   */
  private def completeResult[T](result: CompletableFuture[T], value: T, failure: Throwable): Unit =
    // what nothing depends on yet can't nest
    if (result.getNumberOfDependents == 0) completeNow(result, value, failure)
    else {
      val current = nesting.get()
      if (current.depth == MaxNestedCompletions)
        result.defaultExecutor().execute(() => completeResult(result, value, failure))
      else {
        current.depth += 1
        try completeNow(result, value, failure)
        finally current.depth -= 1
      }
    }

  private def completeNow[T](result: CompletableFuture[T], value: T, failure: Throwable): Unit =
    if (failure ne null) result.completeExceptionally(failure)
    else result.complete(value)

  // What a dependent stage sees after one of the composing methods of CompletableFuture: a CompletionException
  // is kept, anything else becomes the cause of a new one.
  private def completionException(ex: Throwable): Throwable = ex match {
    case _: CompletionException => ex
    case _                      => new CompletionException(ex)
  }

  // A stage as a future whose value can be read once it is known. A stage need not be a CompletableFuture, and
  // one that is may still refuse to be read, like the one behind minimalCompletionStage, so the stage is asked
  // for one. toCompletableFuture is optional: a stage that does not offer it gets a future that follows it.
  private def toCompletableFuture[T](stage: CompletionStage[? <: T]): CompletableFuture[? <: T] =
    try stage.toCompletableFuture
    catch {
      case _: UnsupportedOperationException =>
        val future = new CompletableFuture[T]()
        val follow: BiConsumer[T, Throwable] = (value, failure) =>
          failure match {
            case null => future.complete(value)
            case _    => future.completeExceptionally(failure)
          }
        stage.whenCompleteAsync(follow, SameThread)
        future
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
    private val result = new CompletableFuture[R]()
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
      completeResult(result, value, null)
    }

    protected final def fail(ex: Throwable): Unit = failWith(completionException(ex))

    /** As `fail`, but with the exception as it is. */
    protected final def failWith(ex: Throwable): Unit = {
      stop()
      completeResult(result, null.asInstanceOf[R], ex)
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
      // not a do-while loop, which Scala 3 doesn't have
      var again = true
      while (again) {
        // the caller may have cancelled the result, or given it a timeout, while a stage was awaited
        if (!stopped && !result.isDone) {
          try {
            if (awaited)
              failure match {
                case null => onValue(value)
                case ex   => onFailure(ex)
              }
            var waiting = false
            // checked for every stage, as the result may also be cancelled during a run of completed stages
            while (!stopped && !waiting && !result.isDone) {
              if (!iterator.hasNext) onEnd()
              else {
                val future = toCompletableFuture[T](iterator.next())
                if (future.isDone && !future.isCompletedExceptionally) onValue(future.join())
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
        again = decrementAndGet() != 0
      }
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

  private final class FoldDriver[T, R](
      iterator: java.util.Iterator[? <: CompletionStage[? <: T]],
      zero: R,
      function: pekko.japi.function.Function2[R, T, R])
      extends Driver[T, R](iterator) {
    private var accumulated = zero

    override protected def onValue(value: T): Unit = accumulated = function(accumulated, value)

    override protected def onEnd(): Unit = complete(accumulated)
  }

  /**
   * As `FoldDriver`, but starting from the value of the first stage, which there has to be.
   */
  private final class ReduceDriver[T, R >: T](
      iterator: java.util.Iterator[? <: CompletionStage[? <: T]],
      function: pekko.japi.function.Function2[R, T, R])
      extends Driver[T, R](iterator) {
    private var accumulated: R = _
    private var isEmpty = true

    override protected def onValue(value: T): Unit =
      if (isEmpty) {
        accumulated = value
        isEmpty = false
      } else accumulated = function(accumulated, value)

    override protected def onEnd(): Unit =
      if (isEmpty) failWith(new NoSuchElementException("reduce of an empty iterable of CompletionStages"))
      else complete(accumulated)
  }

  /**
   * A failed stage does not end the call: the result is completed after the last stage, with the failure of the
   * first failed stage in the order of the stages. With an executor, it is the executor that completes it,
   * unless a stage failed and the executor fails to take the task.
   */
  private final class SequenceDriver[T](
      stages: java.util.List[CompletionStage[? <: T]],
      executor: Option[Executor])
      extends Driver[T, java.util.List[T]](stages.iterator())
      with Runnable {
    private val results = new java.util.ArrayList[T](stages.size)
    private var firstFailure: Option[Throwable] = None

    override protected def onValue(value: T): Unit = results.add(value)

    override protected def onFailure(ex: Throwable): Unit =
      if (firstFailure.isEmpty) firstFailure = Some(ex)

    override protected def onEnd(): Unit = {
      stop()
      executor match {
        case Some(completer) =>
          try completer.execute(this)
          catch {
            // the failure of the stage tells the caller more than the failure of the executor, which need not be a
            // RejectedExecutionException
            case NonFatal(_) if firstFailure.nonEmpty => run()
          }
        case None => run()
      }
    }

    override def run(): Unit =
      firstFailure match {
        case Some(ex) => fail(ex)
        case None     => complete(results)
      }
  }

  /**
   * Aggregate the results of the given stages using the given associative function and a zero value.
   * The stages are processed in the order they are given.
   *
   * The returned stage is normally completed by the thread that completes the last stage it has to wait for.
   * In a long chain of calls, where each one waits for the result of the one before, it may be completed by the
   * default executor of `CompletableFuture` instead, so that the chain doesn't overflow the stack.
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
    new FoldDriver[T, R](stages.iterator(), zero, function).start()

  /**
   * Reduce the results of the given stages using the given associative function.
   * The stages are processed in the order they are given.
   * If the given iterable is empty, the returned stage is completed with a `NoSuchElementException`.
   *
   * The returned stage is normally completed by the thread that completes the last stage it has to wait for.
   * In a long chain of calls, where each one waits for the result of the one before, it may be completed by the
   * default executor of `CompletableFuture` instead, so that the chain doesn't overflow the stack.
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
    new ReduceDriver[T, R](stages.iterator(), function).start()

  // sized for the input where that is known, so that taking the stages does not copy the list as it grows
  private def newStageList[T](input: java.lang.Iterable[?]): java.util.ArrayList[CompletionStage[? <: T]] =
    input match {
      case collection: java.util.Collection[?] => new java.util.ArrayList(collection.size)
      case _                                   => new java.util.ArrayList()
    }

  private def sequenceStages[T](
      stages: java.util.List[CompletionStage[? <: T]],
      executor: Executor): CompletionStage[java.util.List[T]] =
    if (stages.isEmpty) completedFuture(new java.util.ArrayList[T]())
    else new SequenceDriver[T](stages, Option(executor)).start()

  /**
   * Transform a `java.lang.Iterable` of `CompletionStage`s into a single `CompletionStage` with a `java.util.List`
   * of all the results.
   * The stages are processed in the order they are given.
   *
   * With `null` as the executor, the returned stage is normally completed by the thread that completes the last
   * stage it has to wait for.
   * In a long chain of calls, where each one waits for the result of the one before, it may be completed by the
   * default executor of `CompletableFuture` instead, so that the chain doesn't overflow the stack.
   *
   * @param stages the stages to sequence
   * @param executor the executor to use for asynchronous execution, or `null` to use synchronous execution
   * @return a `CompletionStage` that, when completed, will contain a `java.util.List` with all the results
   * @since 1.2.0
   */
  def sequence[T](
      stages: java.lang.Iterable[? <: CompletionStage[? <: T]],
      executor: Executor): CompletionStage[java.util.List[T]] = {
    val taken = newStageList[T](stages)
    stages.forEach(stage => taken.add(Objects.requireNonNull(stage)))
    sequenceStages(taken, executor)
  }

  /**
   * Transform a `java.lang.Iterable` of `CompletionStage`s into a single `CompletionStage` with a `java.util.List`
   * of all the results.
   * The stages are processed in the order they are given.
   *
   * With `null` as the executor, the returned stage is normally completed by the thread that completes the last
   * stage it has to wait for.
   * In a long chain of calls, where each one waits for the result of the one before, it may be completed by the
   * default executor of `CompletableFuture` instead, so that the chain doesn't overflow the stack.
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
    val stages = newStageList[R](input)
    input.forEach(element => stages.add(Objects.requireNonNull(function(element))))
    sequenceStages(stages, executor)
  }

}
