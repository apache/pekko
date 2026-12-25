/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2014-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.javadsl

import java.util
import java.util.Optional
import java.util.concurrent.{ CompletableFuture, CompletionStage }

import scala.annotation.unchecked.uncheckedVariance
import scala.annotation.{ nowarn, varargs }
import scala.collection.immutable
import scala.concurrent.ExecutionContext.parasitic
import scala.concurrent.Promise
import scala.jdk.CollectionConverters._
import scala.jdk.DurationConverters._
import scala.jdk.FutureConverters._
import scala.jdk.OptionConverters._
import scala.reflect.ClassTag
import scala.util.control.NonFatal
import scala.util.{ Failure, Success }

import org.jspecify.annotations.Nullable

import org.apache.pekko
import pekko.actor.{ ActorRef, Cancellable, ClassicActorSystemProvider }
import pekko.event.{ LogMarker, LoggingAdapter, MarkerLoggingAdapter }
import pekko.japi.function.Creator
import pekko.japi.{ JavaPartialFunction, Pair, function }
import pekko.stream._
import pekko.stream.impl.Stages.DefaultAttributes
import pekko.stream.impl.fusing.{ RangeSource, ResourceMapper, StatefulMapConcat, WireTapFunction, ZipWithIndexJava }
import pekko.stream.impl.{ LinearTraversalBuilder, UnfoldAsyncJava, UnfoldJava }
import pekko.util._
import pekko.{ Done, NotUsed }

import org.reactivestreams.{ Publisher, Subscriber }

/** Java API */
object Source {
  private[this] val _empty = new Source[Any, NotUsed](scaladsl.Source.empty)

  /**
   * Create a `Source` with no elements, i.e. an empty stream that is completed immediately
   * for every connected `Sink`.
   */
  def empty[O](): Source[O, NotUsed] = _empty.asInstanceOf[Source[O, NotUsed]]

  /**
   * Create a `Source` with no elements. The result is the same as calling `Source.<O>empty()`
   */
  def empty[T](@nowarn("msg=never used") clazz: Class[T]): Source[T, NotUsed] = empty[T]()

  /**
   * Create a `Source` which materializes a [[java.util.concurrent.CompletableFuture]] which controls what element
   * will be emitted by the Source.
   * If the materialized promise is completed with a filled Optional, that value will be produced downstream,
   * followed by completion.
   * If the materialized promise is completed with an empty Optional, no value will be produced downstream and completion will
   * be signalled immediately.
   * If the materialized promise is completed with a failure, then the source will fail with that error.
   * If the downstream of this source cancels or fails before the promise has been completed, then the promise will be completed
   * with an empty Optional.
   */
  def maybe[T]: Source[T, CompletableFuture[Optional[T]]] = {
    new Source(scaladsl.Source.maybe[T].mapMaterializedValue { (scalaOptionPromise: Promise[Option[T]]) =>
      val javaOptionPromise = new CompletableFuture[Optional[T]]()
      scalaOptionPromise.completeWith(javaOptionPromise.asScala.map(_.toScala)(parasitic))
      scalaOptionPromise.future.onComplete {
        case Success(v)  => javaOptionPromise.complete(v.toJava)
        case Failure(ex) => javaOptionPromise.completeExceptionally(ex)
      }(parasitic)

      javaOptionPromise
    })
  }

  /**
   * Helper to create [[Source]] from `Publisher`.
   *
   * Construct a transformation starting with given publisher. The transformation steps
   * are executed by a series of [[org.reactivestreams.Processor]] instances
   * that mediate the flow of elements downstream and the propagation of
   * back-pressure upstream.
   */
  def fromPublisher[O](publisher: Publisher[O]): javadsl.Source[O, NotUsed] =
    new Source(scaladsl.Source.fromPublisher(publisher))

  /**
   * Helper to create [[Source]] from `Iterator`.
   * Example usage:
   *
   * {{{
   * List<Integer> data = new ArrayList<Integer>();
   * data.add(1);
   * data.add(2);
   * data.add(3);
   * Source.from(() -> data.iterator());
   * }}}
   *
   * Start a new `Source` from the given function that produces an Iterator. The produced stream of elements
   * will continue until the iterator runs empty or fails during evaluation of
   * the `next()` method. Elements are pulled out of the iterator
   * in accordance with the demand coming from the downstream transformation
   * steps.
   */
  def fromIterator[O](f: function.Creator[? <: java.util.Iterator[O]]): javadsl.Source[O, NotUsed] =
    new Source(scaladsl.Source.fromIterator(() => f.create().asScala))

  /**
   * Creates a source that wraps a Java stream. Pass a supplier that returns a fresh stream when called.
   * When this source runs as its own stage, it advances the Java stream on demand at that stage.
   * Other operators or asynchronous boundaries may prefetch.
   *
   * You can use [[Source.async]] to create asynchronous boundaries between synchronous java stream
   * and the rest of flow.
   */
  def fromJavaStream[O, S <: java.util.stream.BaseStream[O, S]](
      stream: function.Creator[? <: java.util.stream.BaseStream[O, S]]): javadsl.Source[O, NotUsed] =
    StreamConverters.fromJavaStream(stream)

  /**
   * Helper to create 'cycled' [[Source]] from iterator provider.
   * Example usage:
   *
   * {{{
   * Source.cycle(() -> List.of(1, 2, 3).iterator());
   * }}}
   *
   * Each materialization calls `f` on its first pull and again whenever the iterator runs out.
   * Return a fresh iterator on each call. The source emits its elements in order and may
   * start the next cycle before another request arrives. With default supervision, an
   * empty iterator fails the stream with `IllegalArgumentException`.
   */
  def cycle[O](f: function.Creator[? <: java.util.Iterator[O]]): javadsl.Source[O, NotUsed] =
    new Source(scaladsl.Source.cycle(() => f.create().asScala))

  /**
   * Creates a Source from an existing base Source outputting an optional element
   * and applying an additional viaFlow only if the element in the stream is defined.
   *
   * '''Emits when''' the provided viaFlow runs with defined elements
   *
   * '''Backpressures when''' the viaFlow runs for the defined elements and downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   *
   * @param source The base source that outputs an optional element
   * @param viaFlow The flow that gets used if the optional element in is defined.
   * @param combine How to combine the materialized values of source and viaFlow
   * @return a Source with the viaFlow applied onto defined elements of the flow. The output value
   *         is contained within an Optional which indicates whether the original source's element had viaFlow
   *         applied.
   * @since 1.1.0
   */
  def optionalVia[SOut, FOut, SMat, FMat, Mat](source: Source[Optional[SOut], SMat],
      viaFlow: Flow[SOut, FOut, FMat],
      combine: function.Function2[? >: SMat, ? >: FMat, ? <: Mat]
  ): Source[Optional[FOut], Mat] =
    scaladsl.Source.optionalVia(source.map(_.toScala).asScala, viaFlow.asScala)(combinerToScala[SMat, FMat, Mat](
      combine)).map(
      _.toJava).asJava

  /**
   * Helper to create [[Source]] from `Iterable`.
   * Example usage:
   * {{{
   * List<Integer> data = new ArrayList<Integer>();
   * data.add(1);
   * data.add(2);
   * data.add(3);
   * Source.from(data);
   * }}}
   *
   * Starts a new `Source` from the given `Iterable`. This is like starting from an
   * Iterator, but every Subscriber directly attached to the Publisher of this
   * stream will see an individual flow of elements (always starting from the
   * beginning) regardless of when they subscribed.
   *
   * Make sure that the `Iterable` is immutable or at least not modified after
   * being used as a `Source`. Otherwise the stream may fail with
   * `ConcurrentModificationException` or other more subtle errors may occur.
   */
  def from[O](iterable: java.lang.Iterable[? <: O]): javadsl.Source[O, NotUsed] = {
    // this adapter is not immutable if the underlying java.lang.Iterable is modified
    // but there is not anything we can do to prevent that from happening.
    // ConcurrentModificationException will be thrown in some cases.
    iterable match {
      case c: java.util.Collection[?] if c.isEmpty     => empty()
      case c: java.util.Collection[?] if c.size() == 1 => single[O](iterable.iterator().next())
      case _                                           =>
        val scalaIterable = new immutable.Iterable[O] {
          override def iterator: Iterator[O] = iterable.iterator().asScala
        }
        new Source(scaladsl.Source(scalaIterable))
    }
  }

  /**
   * Creates a `Source` from an array, if the array is empty, the stream is completed immediately,
   * otherwise, every element of the array will be emitted sequentially.
   *
   * @since 1.1.0
   */
  def fromArray[T](array: Array[T]): javadsl.Source[T, NotUsed] = new Source(scaladsl.Source(array))

  /**
   * Create a `Source` from an `Optional` value, emitting the value if it is present.
   *
   * @since 1.3.0
   */
  def fromOption[T](optional: Optional[? <: T]): Source[T, NotUsed] =
    if (optional.isPresent) single(optional.get()) else empty()

  /**
   * Creates [[Source]] that represents integer values in range ''[start;end]'', step equals to 1.
   * It allows to create `Source` out of range as simply as on Scala `Source(1 to N)`
   *
   * Uses [[scala.collection.immutable.Range.inclusive(Int, Int)]] internally
   *
   * @see [[scala.collection.immutable.Range.inclusive(Int, Int)]]
   */
  def range(start: Int, end: Int): javadsl.Source[Integer, NotUsed] = range(start, end, 1)

  /**
   * Creates [[Source]] that represents integer values in range ''[start;end]'', with the given step.
   * It allows to create `Source` out of range as simply as on Scala `Source(1 to N)`
   *
   * Uses [[scala.collection.immutable.Range.inclusive(Int, Int, Int)]] internally
   *
   * @see [[scala.collection.immutable.Range.inclusive(Int, Int, Int)]]
   */
  def range(start: Int, end: Int, step: Int): javadsl.Source[Integer, NotUsed] =
    new Source(
      scaladsl.Source.fromGraph(
        new RangeSource[Integer](Range.inclusive(start, end, step), DefaultAttributes.iterableSource)))

  /**
   * Elements are emitted periodically with the specified interval.
   * The tick element will be delivered to downstream consumers that has requested any elements.
   * If a consumer has not requested any elements at the point in time when the tick
   * element is produced it will not receive that tick element later. It will
   * receive new tick elements as soon as it has requested more elements.
   */
  def tick[O](initialDelay: java.time.Duration, interval: java.time.Duration, tick: O): javadsl.Source[O, Cancellable] =
    new Source(scaladsl.Source.tick(initialDelay.toScala, interval.toScala, tick))

  /**
   * Create a `Source` with one element.
   * Every connected `Sink` of this stream will see an individual stream consisting of one element.
   */
  def single[T](element: T): Source[T, NotUsed] =
    new Source(scaladsl.Source.single(element))

  /**
   * Create a `Source` from the given elements.
   *
   * @since 1.3.0
   */
  @varargs
  @SafeVarargs
  @SuppressWarnings(Array("varargs"))
  def items[T](items: T*): javadsl.Source[T, NotUsed] = {
    if (items.isEmpty) {
      empty()
    } else if (items.length == 1) {
      single(items.head)
    } else {
      new Source(scaladsl.Source(items))
    }
  }

  /**
   * Create a `Source` that will continually emit the given element.
   */
  def repeat[T](element: T): Source[T, NotUsed] =
    new Source(scaladsl.Source.repeat(element))

  /**
   * Create a `Source` that will unfold a value of type `S` into
   * a pair of the next state `S` and output elements of type `E`.
   */
  def unfold[S, E](s: S, f: function.Function[? >: S, ? <: Optional[? <: Pair[S, E]]]): Source[E, NotUsed] =
    // the stage only applies f and reads the result, so the wildcard bounds are safe to drop
    new Source(scaladsl.Source.fromGraph(new UnfoldJava[S, E](s,
      f.asInstanceOf[function.Function[S, Optional[Pair[S, E]]]])))

  /**
   * Same as [[unfold]], but uses an async function to generate the next state-element tuple.
   */
  def unfoldAsync[S, E](s: S, f: function.Function[? >: S, ? <: CompletionStage[? <: Optional[? <: Pair[S, E]]]])
      : Source[E, NotUsed] =
    // the stage only applies f and reads the completed value, so the wildcard bounds are safe to drop
    new Source(scaladsl.Source.fromGraph(new UnfoldAsyncJava[S, E](s,
      f.asInstanceOf[function.Function[S, CompletionStage[Optional[Pair[S, E]]]]])))

  /**
   * Creates a sequential `Source` by iterating with the given predicate and function,
   * starting with the given `seed` value. Each candidate is tested before it is emitted.
   * The first candidate for which the predicate returns `false` is not emitted, even if it is the seed.
   *
   * @see [[unfold]]
   * @since 1.1.0
   */
  def iterate[T](seed: T, p: function.Predicate[? >: T], f: function.Function[? >: T, ? <: T]): Source[T, NotUsed] =
    new Source(scaladsl.Source.iterate(seed)(elem => p.test(elem), elem => f(elem)))

  /**
   * Creates an infinite sequential `Source` by iterating with the given function,
   * starting with the given `seed` value.
   *
   * @see [[unfold]]
   * @since 1.1.0
   */
  def iterate[T](seed: T, f: function.Function[? >: T, ? <: T]): Source[T, NotUsed] =
    new Source(scaladsl.Source.iterate(seed)(ConstantFun.anyToTrue, elem => f(elem)))

  /**
   * Create a `Source` that immediately ends the stream with the `cause` failure to every connected `Sink`.
   */
  def failed[T](cause: Throwable): Source[T, NotUsed] =
    new Source(scaladsl.Source.failed(cause))

  /**
   * Never emits any elements, never completes and never fails.
   * This stream could be useful in tests.
   */
  def never[T]: Source[T, NotUsed] =
    scaladsl.Source.never.asJava

  /**
   * Emits a single value when the given `CompletionStage` is successfully completed and then completes the stream.
   * If the `CompletionStage` is completed with a failure the stream is failed.
   */
  def completionStage[T](completionStage: CompletionStage[? <: T]): Source[T, NotUsed] =
    new Source(scaladsl.Source.future[T](completionStage.asScala))

  /**
   * Turn a `CompletionStage[Source]` into a source that will emit the values of the source when the future completes successfully.
   * If the `CompletionStage` is completed with a failure the stream is failed.
   */
  def completionStageSource[T, M](
      completionStageSource: CompletionStage[? <: Graph[? <: SourceShape[? <: T], M]]): Source[T, CompletionStage[M]] =
    scaladsl.Source
      .futureSource(
        completionStageSource.asScala.map(g => scaladsl.Source.fromGraph(sourceGraph(g)))(parasitic))
      .mapMaterializedValue(_.asJava)
      .asJava

  /**
   * Defers invoking the `create` function to create a single element until there is downstream demand.
   *
   * If the `create` function fails when invoked the stream is failed.
   *
   * Note that asynchronous boundaries (and other operators) in the stream may do pre-fetching which counter acts
   * the laziness and will trigger the factory immediately.
   *
   * This source materializes to `NotUsed`.
   */
  def lazySingle[T](create: Creator[? <: T]): Source[T, NotUsed] =
    new Source(scaladsl.Source.lazySingle(() => create.create()))

  /**
   * Defers invoking the `create` function to create a future element until there is downstream demand.
   *
   * The returned future element will be emitted downstream when it completes, or fail the stream if the future
   * is failed or the `create` function itself fails.
   *
   * Note that asynchronous boundaries (and other operators) in the stream may do pre-fetching which counter acts
   * the laziness and will trigger the factory immediately.
   *
   * This source materializes to `NotUsed`. The `CompletionStage` returned by `create` supplies the element.
   */
  def lazyCompletionStage[T](create: Creator[? <: CompletionStage[? <: T]]): Source[T, NotUsed] =
    new Source(scaladsl.Source.lazyFuture(() => stageToScala(create.create())))

  /**
   * Defers invoking the `create` function to create a future source until there is downstream demand.
   *
   * The returned source will emit downstream and behave just like it was the outer source. Downstream completes
   * when the created source completes and fails when the created source fails.
   *
   * Note that asynchronous boundaries (and other operators) in the stream may do pre-fetching which counter acts
   * the laziness and will trigger the factory immediately.
   *
   * The materialized future value is completed with the materialized value of the created source when
   * it has been materialized. If the function throws or the source materialization fails the future materialized value
   * is failed with the thrown exception.
   *
   * If downstream cancels or fails before the function is invoked the materialized value
   * is failed with a [[pekko.stream.NeverMaterializedException]]
   */
  def lazySource[T, M](create: Creator[? <: Source[T, M]]): Source[T, CompletionStage[M]] =
    scaladsl.Source.lazySource(() => create.create().asScala).mapMaterializedValue(_.asJava).asJava

  /**
   *  Defers invoking the `create` function to create a future source until there is downstream demand.
   *
   * The returned future source will emit downstream and behave just like it was the outer source when the `CompletionStage` completes
   * successfully. Downstream completes when the created source completes and fails when the created source fails.
   * If the `CompletionStage` or the `create` function fails the stream is failed.
   *
   * Note that asynchronous boundaries (and other operators) in the stream may do pre-fetching which counter acts
   * the laziness and triggers the factory immediately.
   *
   * The materialized `CompletionStage` value is completed with the materialized value of the created source when
   * it has been materialized. If the function throws or the source materialization fails the future materialized value
   * is failed with the thrown exception.
   *
   * If downstream cancels or fails before the function is invoked the materialized value
   * is failed with a [[pekko.stream.NeverMaterializedException]]
   */
  def lazyCompletionStageSource[T, M](
      create: Creator[? <: CompletionStage[? <: Source[T, M]]]): Source[T, CompletionStage[M]] =
    lazySource[T, CompletionStage[M]](() => completionStageSource(create.create()))
      .mapMaterializedValue(_.thenCompose(csm => csm))

  /**
   * Creates a `Source` that is materialized as a [[org.reactivestreams.Subscriber]]
   */
  def asSubscriber[T](): Source[T, Subscriber[T]] =
    new Source(scaladsl.Source.asSubscriber)

  /**
   * Creates a `Source` that is materialized as a [[pekko.actor.ActorRef]].
   * Messages sent to this actor will be emitted to the stream if there is demand from downstream,
   * otherwise they will be buffered until request for demand is received.
   *
   * Depending on the defined [[pekko.stream.OverflowStrategy]] it might drop elements if
   * there is no space available in the buffer.
   *
   * The strategy [[pekko.stream.OverflowStrategy.backpressure]] is not supported, and an
   * IllegalArgument("Backpressure overflowStrategy not supported") will be thrown if it is passed as argument.
   *
   * The buffer can be disabled by using `bufferSize` of 0 and then received messages are dropped if there is no demand
   * from downstream. When `bufferSize` is 0 the `overflowStrategy` does not matter.
   *
   * The stream can be completed successfully by sending the actor reference a message that is matched by
   * `completionMatcher` in which case already buffered elements will be signaled before signaling
   * completion.
   *
   * The stream can be completed with failure by sending a message that is matched by `failureMatcher`. The extracted
   * [[java.lang.Throwable]] will be used to fail the stream. In case the Actor is still draining its internal buffer (after having received
   * a message matched by `completionMatcher`) before signaling completion and it receives a message matched by `failureMatcher`,
   * the failure will be signaled downstream immediately (instead of the completion signal).
   *
   * Note that terminating the actor without first completing it, either with a success or a
   * failure, will prevent the actor triggering downstream completion and the stream will continue
   * to run even though the source actor is dead. Therefore you should **not** attempt to
   * manually terminate the actor such as with a [[pekko.actor.PoisonPill]].
   *
   * The actor will be stopped when the stream is completed, failed or canceled from downstream,
   * i.e. you can watch it to get notified when that happens.
   *
   * See also [[pekko.stream.scaladsl.Source.queue]].
   *
   * @param completionMatcher catches the completion message to end the stream
   * @param failureMatcher catches the failure message to fail the stream
   * @param bufferSize The size of the buffer in element count
   * @param overflowStrategy Strategy that is used when incoming elements cannot fit inside the buffer
   */
  def actorRef[T](
      completionMatcher: pekko.japi.function.Function[Any, ? <: java.util.Optional[? <: CompletionStrategy]],
      failureMatcher: pekko.japi.function.Function[Any, ? <: java.util.Optional[Throwable]],
      bufferSize: Int,
      overflowStrategy: OverflowStrategy): Source[T, ActorRef] =
    new Source(scaladsl.Source.actorRef(new JavaPartialFunction[Any, CompletionStrategy] {
        override def apply(x: Any, isCheck: Boolean): CompletionStrategy = {
          val result = completionMatcher(x)
          if (!result.isPresent) throw JavaPartialFunction.noMatch()
          else result.get()
        }
      },
      new JavaPartialFunction[Any, Throwable] {
        override def apply(x: Any, isCheck: Boolean): Throwable = {
          val result = failureMatcher(x)
          if (!result.isPresent) throw JavaPartialFunction.noMatch()
          else result.get()
        }
      }, bufferSize, overflowStrategy))

  /**
   * Creates a `Source` that is materialized as a [[pekko.actor.ActorRef]].
   * Messages sent to this actor will be emitted to the stream if there is demand from downstream,
   * and a new message will only be accepted after the previous messages has been consumed and acknowledged back.
   * The stream will complete with failure if a message is sent before the acknowledgement has been replied back.
   *
   * The stream can be completed with failure by sending a message that is matched by `failureMatcher`. The extracted
   * [[java.lang.Throwable]] will be used to fail the stream. In case the Actor is still draining its internal buffer (after having received
   * a message matched by `completionMatcher`) before signaling completion and it receives a message matched by `failureMatcher`,
   * the failure will be signaled downstream immediately (instead of the completion signal).
   *
   * The actor will be stopped when the stream is completed, failed or canceled from downstream,
   * i.e. you can watch it to get notified when that happens.
   */
  def actorRefWithBackpressure[T](
      ackMessage: Any,
      completionMatcher: pekko.japi.function.Function[Any, ? <: java.util.Optional[? <: CompletionStrategy]],
      failureMatcher: pekko.japi.function.Function[Any, ? <: java.util.Optional[Throwable]]): Source[T, ActorRef] =
    new Source(scaladsl.Source.actorRefWithBackpressure(ackMessage,
      new JavaPartialFunction[Any, CompletionStrategy] {
        override def apply(x: Any, isCheck: Boolean): CompletionStrategy = {
          val result = completionMatcher(x)
          if (!result.isPresent) throw JavaPartialFunction.noMatch()
          else result.get()
        }
      },
      new JavaPartialFunction[Any, Throwable] {
        override def apply(x: Any, isCheck: Boolean): Throwable = {
          val result = failureMatcher(x)
          if (!result.isPresent) throw JavaPartialFunction.noMatch()
          else result.get()
        }
      }))

  /**
   * A graph with the shape of a source logically is a source, this method makes
   * it so also in type.
   */
  def fromGraph[T, M](g: Graph[? <: SourceShape[? <: T], M]): Source[T, M] =
    g match {
      case s: Source[T, M] @unchecked      => s
      case s if s eq scaladsl.Source.empty => empty().asInstanceOf[Source[T, M]]
      case other                           => new Source(scaladsl.Source.fromGraph(sourceGraph(other)))
    }

  /**
   * Defers the creation of a [[Source]] until materialization. The `factory` function
   * exposes [[Materializer]] which is going to be used during materialization and
   * [[Attributes]] of the [[Source]] returned by this method.
   */
  def fromMaterializer[T, M](
      factory: function.Function2[? >: Materializer, ? >: Attributes, ? <: Graph[? <: SourceShape[? <: T], M]])
      : Source[T, CompletionStage[M]] =
    scaladsl.Source
      .fromMaterializer((mat, attr) => scaladsl.Source.fromGraph(sourceGraph(factory(mat, attr))))
      .mapMaterializedValue(_.asJava)
      .asJava

  /**
   * Combines several sources with fan-in strategy like [[Merge]] or [[Concat]] into a single [[Source]].
   */
  def combine[T, U](
      first: Source[T, ? <: Any],
      second: Source[T, ? <: Any],
      @Nullable rest: java.lang.Iterable[? <: Graph[? <: SourceShape[? <: T], ?]],
      fanInStrategy: function.Function[? >: java.lang.Integer, ? <: Graph[UniformFanInShape[T, U], NotUsed]])
      : Source[U, NotUsed] = {
    import scala.jdk.CollectionConverters._
    val seq = if (rest ne null) rest.asScala.map(g => scaladsl.Source.fromGraph(sourceGraph(g))).toSeq else Seq()
    new Source(scaladsl.Source.combine(first.asScala, second.asScala, seq: _*)(num => fanInStrategy.apply(num)))
  }

  /**
   * Combines two sources with fan-in strategy like `Merge` or `Concat` and returns `Source` with a materialized value.
   */
  def combineMat[T, U, M1, M2, M](
      first: Source[T, M1],
      second: Source[T, M2],
      fanInStrategy: function.Function[? >: java.lang.Integer, ? <: Graph[UniformFanInShape[T, U], NotUsed]],
      combine: function.Function2[? >: M1, ? >: M2, ? <: M]): Source[U, M] = {
    new Source(
      scaladsl.Source.combineMat(first.asScala, second.asScala)(num => fanInStrategy.apply(num))(
        combinerToScala(combine)))
  }

  /**
   * Combines several sources with fan-in strategy like [[Merge]] or [[Concat]] into a single [[Source]].
   * @since 1.1.0
   */
  def combine[T, U, M](
      @Nullable sources: java.lang.Iterable[? <: Graph[? <: SourceShape[? <: T], M]],
      fanInStrategy: function.Function[? >: java.lang.Integer, ? <: Graph[UniformFanInShape[T, U], NotUsed]])
      : Source[U, java.util.List[M]] = {
    import pekko.util.Collections._
    val seq = if (sources ne null) sources.collectToImmutableSeq {
      case source: Source[T @unchecked, M @unchecked] => source.asScala
      case other                                      => sourceGraph(other)
    }
    else Seq()
    new Source(scaladsl.Source.combine(seq)(size => fanInStrategy(size)).mapMaterializedValue(_.asJava))
  }

  /**
   * Combine the elements of multiple streams into a stream of lists.
   */
  def zipN[T](
      @Nullable sources: java.lang.Iterable[? <: Graph[? <: SourceShape[? <: T], ?]])
      : Source[java.util.List[T], NotUsed] = {
    import scala.jdk.CollectionConverters._
    val seq = if (sources ne null) sources.asScala.map(g => scaladsl.Source.fromGraph(sourceGraph(g))).toSeq else Seq()
    new Source(scaladsl.Source.zipN(seq).map(_.asJava))
  }

  /**
   * Combine the elements of multiple streams into a stream of lists using a combiner function.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * If the combiner function throws and the supervision decision is [[pekko.stream.Supervision#stop]]
   * the stream fails. If the supervision decision is [[pekko.stream.Supervision#resume]] or
   * [[pekko.stream.Supervision#restart]] the zipped element is dropped and the stream continues.
   */
  def zipWithN[T, O](
      zipper: function.Function[? >: java.util.List[T], ? <: O],
      @Nullable sources: java.lang.Iterable[? <: Graph[? <: SourceShape[? <: T], ?]]): Source[O, NotUsed] = {
    import scala.jdk.CollectionConverters._
    val seq = if (sources ne null) sources.asScala.map(g => scaladsl.Source.fromGraph(sourceGraph(g))).toSeq else Seq()
    new Source(scaladsl.Source.zipWithN[T, O](seq => zipper.apply(seq.asJava))(seq))
  }

  /**
   * Creates a `Source` that is materialized as a [[pekko.stream.BoundedSourceQueue]].
   * You can push elements to the queue and they will be emitted to the stream if there is demand from downstream,
   * otherwise they will be buffered until request for demand is received. The buffer size is passed in as a parameter.
   * Elements in the buffer will be discarded if downstream is terminated.
   *
   * Pushed elements may be dropped if there is no space available in the buffer. Elements will also be dropped if the
   * queue is failed through the materialized `BoundedSourceQueue` or the `Source` is cancelled by the downstream.
   * An element that was reported to be `enqueued` is not guaranteed to be processed by the rest of the stream. If the
   * queue is failed by calling `BoundedSourceQueue.fail` or the downstream cancels the stream, elements in the buffer
   * are discarded.
   *
   * Acknowledgement of pushed elements is immediate.
   * [[pekko.stream.BoundedSourceQueue.offer]] returns [[pekko.stream.QueueOfferResult]] which is implemented as:
   *
   * `QueueOfferResult.enqueued()`     element was added to buffer, but may still be discarded later when the queue is
   *                                   failed or cancelled
   * `QueueOfferResult.dropped()`      element was dropped
   * `QueueOfferResult.QueueClosed`    the queue was completed with [[pekko.stream.BoundedSourceQueue.complete]]
   * `QueueOfferResult.Failure`        the queue was failed with [[pekko.stream.BoundedSourceQueue.fail]] or if the
   *                                   stream failed
   *
   * @param bufferSize size of the buffer in number of elements
   */
  def queue[T](bufferSize: Int): Source[T, BoundedSourceQueue[T]] =
    scaladsl.Source.queue(bufferSize).asJava

  /**
   * Creates a Source that will immediately execute the provided function `producer` with a [[BoundedSourceQueue]] when materialized.
   * This allows defining element production logic at Source creation time.
   *
   * The function `producer` can push elements to the stream using the provided queue. The queue behaves the same as in [[Source.queue]]:
   * <br>
   * - Elements are emitted when there is downstream demand, buffered otherwise
   * <br>
   * - Elements are dropped if the buffer is full
   * <br>
   * - Buffered elements are discarded if downstream terminates
   * <br>
   * You should never block the producer thread, as it will block the stream from processing elements.
   * If the function `producer` throws an exception, the queue will be failed and the exception will be propagated to the stream.
   *
   * Example usage:
   * {{{
   * Source.create[Int](10) { queue =>
   *   // This code is executed when the source is materialized
   *   queue.offer(1)
   *   queue.offer(2)
   *   queue.offer(3)
   *   queue.complete()
   * }
   * }}}
   *
   * @param bufferSize the size of the buffer (number of elements)
   * @param producer function that receives the queue and defines how to produce data
   * @return a Source that emits elements pushed to the queue
   * @since 1.2.0
   */
  def create[T](bufferSize: Int, producer: function.Procedure[BoundedSourceQueue[T]]): Source[T, NotUsed] =
    scaladsl.Source.create(bufferSize)(producer(_)).asJava

  /**
   * Creates a `Source` that is materialized as a [[pekko.stream.javadsl.SourceQueueWithComplete]].
   * You can push elements to the queue and they will be emitted to the stream if there is demand from downstream,
   * otherwise they will be buffered until request for demand is received. Elements in the buffer will be discarded
   * if downstream is terminated.
   *
   * Depending on the defined [[pekko.stream.OverflowStrategy]] it might drop elements if
   * there is no space available in the buffer.
   *
   * Acknowledgement mechanism is available.
   * [[pekko.stream.javadsl.SourceQueueWithComplete.offer]] returns `CompletionStage<QueueOfferResult>` which completes with
   * `QueueOfferResult.enqueued()` if element was added to buffer or sent downstream. It completes with
   * `QueueOfferResult.dropped()` if element was dropped. Can also complete with `QueueOfferResult.Failure` -
   * when stream failed or `QueueOfferResult.QueueClosed` when downstream is completed.
   *
   * The strategy [[pekko.stream.OverflowStrategy.backpressure]] will not complete last `offer():CompletionStage`
   * call when buffer is full.
   *
   * To drop the newest elements, it's recommended to combining with `Source.queue(bufferSize)`
   * which returns a [[QueueOfferResult]] synchronously.
   *
   * You can watch accessibility of stream with [[pekko.stream.javadsl.SourceQueueWithComplete.watchCompletion]].
   * It returns a future that completes with success when this operator is completed or fails when stream is failed.
   *
   * The buffer can be disabled by using `bufferSize` of 0 and then received message will wait
   * for downstream demand unless there is another message waiting for downstream demand, in that case
   * offer result will be completed according to the overflow strategy.
   *
   * The materialized SourceQueue may only be used from a single producer.
   *
   * @param bufferSize size of buffer in element count
   * @param overflowStrategy Strategy that is used when incoming elements cannot fit inside the buffer
   */
  @deprecated(
    "Prefer Source.queue(bufferSize) which materializes a BoundedSourceQueue with synchronous feedback " +
    "(dropping the newest element when the buffer is full). For backpressure, use Source.actorRefWithBackpressure " +
    "or MergeHub.source instead. See the Pekko Streams documentation for the Source.queue migration guide.",
    since = "2.0.0")
  @nowarn("msg=deprecated")
  def queue[T](bufferSize: Int, overflowStrategy: OverflowStrategy): Source[T, SourceQueueWithComplete[T]] =
    new Source(
      scaladsl.Source.queue[T](bufferSize, overflowStrategy, maxConcurrentOffers = 1).mapMaterializedValue(_.asJava))

  /**
   * Creates a `Source` that is materialized as a [[pekko.stream.javadsl.SourceQueueWithComplete]].
   * You can push elements to the queue and they will be emitted to the stream if there is demand from downstream,
   * otherwise they will be buffered until request for demand is received. Elements in the buffer will be discarded
   * if downstream is terminated.
   *
   * Depending on the defined [[pekko.stream.OverflowStrategy]] it might drop elements if
   * there is no space available in the buffer.
   *
   * Acknowledgement mechanism is available.
   * [[pekko.stream.javadsl.SourceQueueWithComplete.offer]] returns `CompletionStage<QueueOfferResult>` which completes with
   * `QueueOfferResult.enqueued()` if element was added to buffer or sent downstream. It completes with
   * `QueueOfferResult.dropped()` if element was dropped. Can also complete with `QueueOfferResult.Failure` -
   * when stream failed or `QueueOfferResult.QueueClosed` when downstream is completed.
   *
   * With a positive `bufferSize`, [[pekko.stream.OverflowStrategy.backpressure]] lets up to
   * `maxConcurrentOffers` offers wait for space in a full buffer.
   *
   * To drop the newest elements, it's recommended combining with `Source.queue(bufferSize)`
   * which returns a [[QueueOfferResult]] synchronously.
   *
   * You can watch accessibility of stream with [[pekko.stream.javadsl.SourceQueueWithComplete.watchCompletion]].
   * It returns a future that completes with success when this operator is completed or fails when stream is failed.
   *
   * With `bufferSize = 0`, up to `maxConcurrentOffers` offers can wait for downstream demand
   * under any overflow strategy. The strategy applies if an offer arrives with no downstream
   * demand and no free pending slot.
   *
   * The materialized SourceQueue may be used by up to maxConcurrentOffers concurrent producers.
   *
   * @param bufferSize size of buffer in element count
   * @param overflowStrategy Strategy that is used when incoming elements cannot fit inside the buffer
   * @param maxConcurrentOffers maximum number of offers waiting for space or demand. Must be positive.
   */
  @deprecated(
    "Prefer Source.queue(bufferSize) which materializes a BoundedSourceQueue with synchronous feedback " +
    "(dropping the newest element when the buffer is full). For backpressure, use Source.actorRefWithBackpressure " +
    "or MergeHub.source instead. See the Pekko Streams documentation for the Source.queue migration guide.",
    since = "2.0.0")
  @nowarn("msg=deprecated")
  def queue[T](
      bufferSize: Int,
      overflowStrategy: OverflowStrategy,
      maxConcurrentOffers: Int): Source[T, SourceQueueWithComplete[T]] =
    new Source(
      scaladsl.Source.queue[T](bufferSize, overflowStrategy, maxConcurrentOffers).mapMaterializedValue(_.asJava))

  /**
   * Start a new `Source` from some resource which can be opened, read and closed.
   * Interaction with resource happens in a blocking way.
   *
   * Given a `Path path` to a UTF-8 file, emit each line, including blank lines.
   * `Optional.ofNullable` preserves an empty string and signals end of input only when `readLine()` returns `null`.
   * {{{
   * Source<String, NotUsed> lines =
   *     Source.<String, BufferedReader>unfoldResource(
   *         () -> Files.newBufferedReader(path, StandardCharsets.UTF_8),
   *         reader -> Optional.ofNullable(reader.readLine()),
   *         BufferedReader::close);
   * }}}
   *
   * You can use the supervision strategy to handle exceptions for `read` function. All exceptions thrown by `create`
   * or `close` will fail the stream.
   *
   * `Restart` supervision strategy will close and create blocking IO again. Default strategy is `Stop` which means
   * that stream will be terminated on error in `read` function by default.
   *
   * You can configure the default dispatcher for this Source by changing the `pekko.stream.materializer.blocking-io-dispatcher` or
   * set it for a given Source by using [[ActorAttributes]].
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * @param create - function that is called on stream start and creates/opens resource.
   * @param read - function that reads data from opened resource. It is called each time backpressure signal
   *             is received. Stream calls close and completes when `read` returns an empty Optional.
   * @param close - function that closes resource
   * @tparam T - the element type
   * @tparam R - the resource type
   */
  def unfoldResource[T, R](
      create: function.Creator[? <: R],
      read: function.Function[? >: R, ? <: Optional[? <: T]],
      close: function.Procedure[R]): javadsl.Source[T, NotUsed] =
    new Source(scaladsl.Source.unfoldResource[T, R](create.create _,
      (resource: R) => optionalToScala(read.apply(resource)),
      close.apply))

  /**
   * Start a new `Source` from some resource which can be opened, read and closed.
   * It's similar to `unfoldResource` but takes functions that return `CompletionStage` instead of plain values.
   *
   * You can use the supervision strategy to handle exceptions for `read` function or failures of produced `Futures`.
   * All exceptions thrown by `create` or `close` as well as fails of returned futures will fail the stream.
   *
   * `Restart` supervision strategy will close and create resource. Default strategy is `Stop` which means
   * that stream will be terminated on error in `read` function (or future) by default.
   *
   * You can configure the default dispatcher for this Source by changing the `pekko.stream.materializer.blocking-io-dispatcher` or
   * set it for a given Source by using [[ActorAttributes]].
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * @param create - function that is called on stream start and creates/opens resource.
   * @param read - reads from the opened resource on demand. If its `CompletionStage` yields `Optional.empty()`,
   *             the stream invokes `close` and completes only after the close `CompletionStage` succeeds.
   * @param close - function that closes resource
   * @tparam T the element type
   * @tparam R the resource type
   */
  def unfoldResourceAsync[T, R](
      create: function.Creator[? <: CompletionStage[? <: R]],
      read: function.Function[? >: R, ? <: CompletionStage[? <: Optional[? <: T]]],
      close: function.Function[? >: R, ? <: CompletionStage[Done]]): javadsl.Source[T, NotUsed] =
    new Source(
      scaladsl.Source.unfoldResourceAsync[T, R](
        () => stageToScala(create.create()),
        (resource: R) => stageToScala(read.apply(resource)).map(_.toScala)(parasitic),
        (resource: R) => close.apply(resource).asScala))

  /**
   * Upcast a stream of elements to a stream of supertypes of that element. Useful in combination with
   * fan-in operators where you do not want to pay the cost of casting each element in a `map`.
   *
   * Example:
   *
   * {{{
   * Source<Apple, NotUsed> apples = Source.single(new Apple());
   * Source<Orange, NotUsed> oranges = Source.single(new Orange());
   * Source<Fruit, NotUsed> appleFruits = Source.upcast(apples);
   * Source<Fruit, NotUsed> orangeFruits = Source.upcast(oranges);
   *
   * Source<Fruit, NotUsed> fruits = appleFruits.merge(orangeFruits);
   * }}}
   *
   * @tparam SuperOut a supertype to the type of elements in stream
   * @return A source with the supertype as elements
   */
  def upcast[SuperOut, Out <: SuperOut, Mat](source: Source[Out, Mat]): Source[SuperOut, Mat] =
    source.asInstanceOf[Source[SuperOut, Mat]]

  /**
   * Merge multiple [[Source]]s. Prefer the sources depending on the 'priority' parameters.
   * The provided sources and priorities must have the same size and order.
   *
   * '''emits''' when one of the inputs has an element available, preferring inputs based on the 'priority' parameters if both have elements available
   *
   * '''backpressures''' when downstream backpressures
   *
   * '''completes''' when both upstreams complete (This behavior is changeable to completing when any upstream completes by setting `eagerComplete=true`.)
   *
   * '''Cancels when''' downstream cancels
   */
  def mergePrioritizedN[T](
      @Nullable sourcesAndPriorities: java.lang.Iterable[? <: Pair[? <: Graph[? <: SourceShape[? <: T], ?],
        java.lang.Integer]],
      eagerComplete: Boolean): javadsl.Source[T, NotUsed] = {
    import scala.jdk.CollectionConverters._
    val seq =
      if (sourcesAndPriorities ne null)
        sourcesAndPriorities.asScala.map(pair =>
          (scaladsl.Source.fromGraph(sourceGraph(pair.first)), pair.second.intValue())).toSeq
      else
        Seq()
    new Source(scaladsl.Source.mergePrioritizedN(seq, eagerComplete))
  }
}

/**
 * Java API
 *
 * A `Source` is a set of stream processing steps that has one open output and an attached input.
 * Can be used as a `Publisher`
 */
final class Source[Out, Mat](delegate: scaladsl.Source[Out, Mat]) extends Graph[SourceShape[Out], Mat] {

  import scala.jdk.CollectionConverters._

  override def shape: SourceShape[Out] = delegate.shape

  override def traversalBuilder: LinearTraversalBuilder = delegate.traversalBuilder

  override def toString: String = delegate.toString

  /**
   * Converts this Java DSL element to its Scala DSL counterpart.
   */
  def asScala: scaladsl.Source[Out, Mat] = delegate

  /**
   * Transform only the materialized value of this Source, leaving all other properties as they were.
   */
  def mapMaterializedValue[Mat2](f: function.Function[? >: Mat, ? <: Mat2]): Source[Out, Mat2] =
    new Source(delegate.mapMaterializedValue(f.apply _))

  /**
   * Materializes this Source, immediately returning (1) its materialized value, and (2) a new Source
   * that can be used to consume elements from the newly materialized Source.
   *
   * Note that the `ActorSystem` can be used as the `systemProvider` parameter.
   *
   * Note that `preMaterialize` is implemented through a reactive streams `Publisher` which means that a buffer is
   * introduced and that errors are not propagated upstream but are turned into cancellations without error details.
   */
  def preMaterialize(systemProvider: ClassicActorSystemProvider)
      : Pair[Mat @uncheckedVariance, Source[Out @uncheckedVariance, NotUsed]] = {
    val (mat, src) = delegate.preMaterialize()(SystemMaterializer(systemProvider.classicSystem).materializer)
    Pair(mat, new Source(src))
  }

  /**
   * Materializes this Source, immediately returning (1) its materialized value, and (2) a new Source
   * that can be used to consume elements from the newly materialized Source.
   *
   * Prefer the method taking an `ActorSystem` unless you have special requirements.
   *
   * Note that `preMaterialize` is implemented through a reactive streams `Publisher` which means that a buffer is
   * introduced and that errors are not propagated upstream but are turned into cancellations without error details.
   */
  def preMaterialize(
      materializer: Materializer): Pair[Mat @uncheckedVariance, Source[Out @uncheckedVariance, NotUsed]] = {
    val (mat, src) = delegate.preMaterialize()(materializer)
    Pair(mat, new Source(src))
  }

  /**
   * Materializes this [[Source]] using the [[Sink]], immediately returning the values via the
   * provided [[Sink]] as a new [[Source]].
   *
   * @param sink A sink which needs to materialize into a [[CompletionStage]], typically one
   *             that collects values such as [[Sink.head]] or [[Sink.seq]]
   * @return A new [[Source]] that contains the results of the provided [[Source]]'s
   *         elements run with the [[Sink]]
   * @since 1.2.0
   */
  def materializeIntoSource[Mat2](
      sink: Graph[? <: SinkShape[? >: Out], CompletionStage[Mat2]]): Source[Mat2, CompletionStage[NotUsed]] =
    Source.fromMaterializer { (mat, attr) =>
      Source.completionStage(this.withAttributes(attr).toMat(sinkGraph(sink),
        Keep.right[Mat, CompletionStage[Mat2]]).run(mat))
    }

  /**
   * Transform this [[Source]] by appending the given processing operators.
   * {{{
   *     +----------------------------+
   *     | Resulting Source           |
   *     |                            |
   *     |  +------+        +------+  |
   *     |  |      |        |      |  |
   *     |  | this | ~Out~> | flow | ~~> T
   *     |  |      |        |      |  |
   *     |  +------+        +------+  |
   *     +----------------------------+
   * }}}
   * The materialized value of the combined [[Flow]] will be the materialized
   * value of the current flow (ignoring the other Flow’s value), use
   * `viaMat` if a different strategy is needed.
   */
  def via[T, M](flow: Graph[? <: FlowShape[? >: Out, ? <: T], M]): javadsl.Source[T, Mat] =
    new Source(delegate.via(flowGraph(flow)))

  /**
   * Transform this [[Source]] by appending the given processing operators.
   * {{{
   *     +----------------------------+
   *     | Resulting Source           |
   *     |                            |
   *     |  +------+        +------+  |
   *     |  |      |        |      |  |
   *     |  | this | ~Out~> | flow | ~~> T
   *     |  |      |        |      |  |
   *     |  +------+        +------+  |
   *     +----------------------------+
   * }}}
   * The `combine` function is used to compose the materialized values of this flow and that
   * flow into the materialized value of the resulting Flow.
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   */
  def viaMat[T, M, M2](
      flow: Graph[? <: FlowShape[? >: Out, ? <: T], M],
      combine: function.Function2[? >: Mat, ? >: M, ? <: M2]): javadsl.Source[T, M2] =
    new Source(delegate.viaMat(flowGraph(flow))(combinerToScala(combine)))

  /**
   * Connect this [[Source]] to a [[Sink]], concatenating the processing steps of both.
   * {{{
   *     +----------------------------+
   *     | Resulting RunnableGraph    |
   *     |                            |
   *     |  +------+        +------+  |
   *     |  |      |        |      |  |
   *     |  | this | ~Out~> | sink |  |
   *     |  |      |        |      |  |
   *     |  +------+        +------+  |
   *     +----------------------------+
   * }}}
   * The materialized value of the combined [[Sink]] will be the materialized
   * value of the current flow (ignoring the given Sink’s value), use
   * `toMat` if a different strategy is needed.
   */
  def to[M](sink: Graph[? <: SinkShape[? >: Out], M]): javadsl.RunnableGraph[Mat] =
    RunnableGraph.fromGraph(delegate.to(sinkGraph(sink)))

  /**
   * Connect this [[Source]] to a [[Sink]], concatenating the processing steps of both.
   * {{{
   *     +----------------------------+
   *     | Resulting RunnableGraph    |
   *     |                            |
   *     |  +------+        +------+  |
   *     |  |      |        |      |  |
   *     |  | this | ~Out~> | sink |  |
   *     |  |      |        |      |  |
   *     |  +------+        +------+  |
   *     +----------------------------+
   * }}}
   * The `combine` function is used to compose the materialized values of this flow and that
   * Sink into the materialized value of the resulting Sink.
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   */
  def toMat[M, M2](sink: Graph[? <: SinkShape[? >: Out], M], combine: function.Function2[? >: Mat, ? >: M, ? <: M2])
      : javadsl.RunnableGraph[M2] =
    RunnableGraph.fromGraph(delegate.toMat(sinkGraph(sink))(combinerToScala(combine)))

  /**
   * Connect this `Source` to the `Sink.ignore` and run it. Elements from the stream will be consumed and discarded.
   *
   * Note that the `ActorSystem` can be used as the `materializer` parameter to use the
   * [[pekko.stream.SystemMaterializer]] for running the stream.
   */
  def run(materializer: Materializer): CompletionStage[Done] =
    delegate.run()(materializer).asJava

  /**
   * Connect this `Source` to the `Sink.ignore` and run it. Elements from the stream will be consumed and discarded.
   *
   * Note that the `ActorSystem` can be used as the `systemProvider` parameter to use the
   * [[pekko.stream.SystemMaterializer]] for running the stream.
   */
  def run(systemProvider: ClassicActorSystemProvider): CompletionStage[Done] =
    delegate.run()(SystemMaterializer(systemProvider.classicSystem).materializer).asJava

  /**
   * Connect this `Source` to a `Sink` and run it. The returned value is the materialized value
   * of the `Sink`, e.g. the `Publisher` of a `Sink.asPublisher`.
   *
   * Note that the classic or typed `ActorSystem` can be used as the `systemProvider` parameter.
   */
  def runWith[M](sink: Graph[? <: SinkShape[? >: Out], M], systemProvider: ClassicActorSystemProvider): M =
    delegate.runWith(sinkGraph(sink))(SystemMaterializer(systemProvider.classicSystem).materializer)

  /**
   * Connect this `Source` to a `Sink` and run it. The returned value is the materialized value
   * of the `Sink`, e.g. the `Publisher` of a `Sink.asPublisher`.
   *
   * Prefer the method taking an `ActorSystem` unless you have special requirements
   */
  def runWith[M](sink: Graph[? <: SinkShape[? >: Out], M], materializer: Materializer): M =
    delegate.runWith(sinkGraph(sink))(materializer)

  /**
   * Shortcut for running this `Source` with a fold function.
   * The given function is invoked for every received element, giving it its previous
   * output (or the given `zero` value) and the element as input.
   * The returned [[java.util.concurrent.CompletionStage]] will be completed with value of the final
   * function evaluation when the input stream ends, or completed with `Failure`
   * if there is a failure is signaled in the stream.
   *
   * Note that the classic or typed `ActorSystem` can be used as the `systemProvider` parameter.
   */
  def runFold[U](
      zero: U,
      f: function.Function2[? >: U, ? >: Out, ? <: U],
      systemProvider: ClassicActorSystemProvider): CompletionStage[U] =
    runWith(Sink.fold(zero, f), systemProvider)

  /**
   * Shortcut for running this `Source` with a fold function.
   * The given function is invoked for every received element, giving it its previous
   * output (or the given `zero` value) and the element as input.
   * The returned [[java.util.concurrent.CompletionStage]] will be completed with value of the final
   * function evaluation when the input stream ends, or completed with `Failure`
   * if there is a failure is signaled in the stream.
   *
   * Prefer the method taking an ActorSystem unless you have special requirements.
   */
  def runFold[U](zero: U, f: function.Function2[? >: U, ? >: Out, ? <: U], materializer: Materializer)
      : CompletionStage[U] =
    runWith(Sink.fold(zero, f), materializer)

  /**
   * Shortcut for running this `Source` with an asynchronous fold function.
   * The given function is invoked for every received element, giving it its previous
   * output (or the given `zero` value) and the element as input.
   * The returned [[java.util.concurrent.CompletionStage]] will be completed with value of the final
   * function evaluation when the input stream ends, or completed with `Failure`
   * if there is a failure is signaled in the stream.
   *
   * Note that the classic or typed `ActorSystem` can be used as the `systemProvider` parameter.
   */
  def runFoldAsync[U](
      zero: U,
      f: function.Function2[? >: U, ? >: Out, ? <: CompletionStage[? <: U]],
      systemProvider: ClassicActorSystemProvider): CompletionStage[U] = runWith(Sink.foldAsync(zero, f), systemProvider)

  /**
   * Shortcut for running this `Source` with an asynchronous fold function.
   * The given function is invoked for every received element, giving it its previous
   * output (or the given `zero` value) and the element as input.
   * The returned [[java.util.concurrent.CompletionStage]] will be completed with value of the final
   * function evaluation when the input stream ends, or completed with `Failure`
   * if there is a failure is signaled in the stream.
   *
   * Prefer the method taking an `ActorSystem` unless you have special requirements
   */
  def runFoldAsync[U](
      zero: U,
      f: function.Function2[? >: U, ? >: Out, ? <: CompletionStage[? <: U]],
      materializer: Materializer): CompletionStage[U] = runWith(Sink.foldAsync(zero, f), materializer)

  /**
   * Shortcut for running this `Source` with a reduce function.
   * The given function is invoked for every received element, giving it its previous
   * output (from the second ones) an the element as input.
   * The returned [[java.util.concurrent.CompletionStage]] will be completed with value of the final
   * function evaluation when the input stream ends, or completed with `Failure`
   * if there is a failure is signaled in the stream.
   *
   * If the stream is empty (i.e. completes before signalling any elements),
   * the reduce operator will fail its downstream with a [[NoSuchElementException]],
   * which is semantically in-line with that Scala's standard library collections
   * do in such situations.
   *
   * Note that the classic or typed `ActorSystem` can be used as the `systemProvider` parameter.
   */
  def runReduce(
      f: function.Function2[? >: Out, ? >: Out, ? <: Out],
      systemProvider: ClassicActorSystemProvider): CompletionStage[Out] =
    runWith(Sink.reduce(f), systemProvider.classicSystem)

  /**
   * Shortcut for running this `Source` with a reduce function.
   * The given function is invoked for every received element, giving it its previous
   * output (from the second ones) an the element as input.
   * The returned [[java.util.concurrent.CompletionStage]] will be completed with value of the final
   * function evaluation when the input stream ends, or completed with `Failure`
   * if there is a failure is signaled in the stream.
   *
   * If the stream is empty (i.e. completes before signalling any elements),
   * the reduce operator will fail its downstream with a [[NoSuchElementException]],
   * which is semantically in-line with that Scala's standard library collections
   * do in such situations.
   *
   * Prefer the method taking an `ActorSystem` unless you have special requirements
   */
  def runReduce(f: function.Function2[? >: Out, ? >: Out, ? <: Out], materializer: Materializer): CompletionStage[Out] =
    runWith(Sink.reduce(f), materializer)

  /**
   * Concatenate this [[Source]] with the given one, meaning that once current
   * is exhausted and all result elements have been generated,
   * the given source elements will be produced.
   *
   * Note that the [[Source]] is materialized together with this Flow and is "detached" meaning it will
   * in effect behave as a one element buffer in front of both the sources, that eagerly demands an element on start
   * (so it can not be combined with `Source.lazy` to defer materialization of `that`).
   *
   * The second source is then kept from producing elements by asserting back-pressure until its time comes.
   *
   * When needing a concat operator that is not detached use [[#concatLazy]]
   *
   * '''Emits when''' element is available from current source or from the given [[Source]] when current is completed
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' given [[Source]] completes
   *
   * '''Cancels when''' downstream cancels
   */
  def concat[M](that: Graph[? <: SourceShape[? <: Out], M]): javadsl.Source[Out, Mat] =
    new Source(delegate.concat(sourceGraph(that)))

  /**
   * Concatenate the given [[Source]] to this [[Flow]], meaning that once this
   * Flow’s input is exhausted and all result elements have been generated,
   * the Source’s elements will be produced.
   *
   * Note that the [[Source]] is materialized together with this Flow. If `lazy` materialization is what is needed
   * the operator can be combined with for example `Source.lazySource` to defer materialization of `that` until the
   * time when this source completes.
   *
   * The second source is then kept from producing elements by asserting back-pressure until its time comes.
   *
   * For a concat operator that is detached, use [[#concat]]
   *
   * If this [[Source]] gets upstream error - no elements from the given [[Source]] will be pulled.
   *
   * '''Emits when''' element is available from current stream or from the given [[Source]] when current is completed
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' given [[Source]] completes
   *
   * '''Cancels when''' downstream cancels
   */
  def concatLazy[M](that: Graph[? <: SourceShape[? <: Out], M]): javadsl.Source[Out, Mat] =
    new Source(delegate.concatLazy(sourceGraph(that)))

  /**
   * Concatenate the given [[Source]]s to this one, meaning that once this
   * Flow’s input is exhausted and all result elements have been generated,
   * the Source’s elements will be produced.
   *
   * Note that the [[Source]]s are materialized together with this Flow. If `lazy` materialization is what is needed
   * the operator can be combined with for example `Source.lazySource` to defer materialization of `that` until the
   * time when this source completes.
   *
   * The second source is then kept from producing elements by asserting back-pressure until its time comes.
   *
   * For a concat operator that is detached, use [[#concat]]
   *
   * If this [[Source]] gets upstream error - no elements from the given [[Source]]s will be pulled.
   *
   * '''Emits when''' element is available from current stream or from the given [[Source]]s when current is completed
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' all the given [[Source]]s completes
   *
   * '''Cancels when''' downstream cancels
   */
  @varargs
  @SafeVarargs
  def concatAllLazy(those: Graph[? <: SourceShape[? <: Out], ?]*): javadsl.Source[Out, Mat] =
    new Source(delegate.concatAllLazy(those.map(sourceGraph(_)): _*))

  /**
   * Concatenate this [[Source]] with the given one, meaning that once current
   * is exhausted and all result elements have been generated,
   * the given source elements will be produced.
   *
   * Note that the [[Source]] is materialized together with this Flow and is "detached" meaning it will
   * in effect behave as a one element buffer in front of both the sources, that eagerly demands an element on start
   * (so it can not be combined with `Source.lazy` to defer materialization of `that`).
   *
   * The second source is then kept from producing elements by asserting back-pressure until its time comes.
   *
   * When needing a concat operator that is not detached use [[#concatLazyMat]]
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   *
   * @see [[#concat]].
   */
  def concatMat[M, M2](
      that: Graph[? <: SourceShape[? <: Out], M],
      matF: function.Function2[? >: Mat, ? >: M, ? <: M2]): javadsl.Source[Out, M2] =
    new Source(delegate.concatMat(sourceGraph(that))(combinerToScala(matF)))

  /**
   * Concatenate the given [[Source]] to this [[Flow]], meaning that once this
   * Flow’s input is exhausted and all result elements have been generated,
   * the Source’s elements will be produced.
   *
   * Note that the [[Source]] is materialized together with this Flow, if `lazy` materialization is what is needed
   * the operator can be combined with `Source.lazy` to defer materialization of `that`.
   *
   * The second source is then kept from producing elements by asserting back-pressure until its time comes.
   *
   * For a concat operator that is detached, use [[#concatMat]]
   *
   * @see [[#concatLazy]].
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   */
  def concatLazyMat[M, M2](
      that: Graph[? <: SourceShape[? <: Out], M],
      matF: function.Function2[? >: Mat, ? >: M, ? <: M2]): javadsl.Source[Out, M2] =
    new Source(delegate.concatLazyMat(sourceGraph(that))(combinerToScala(matF)))

  /**
   * Prepend the given [[Source]] to this one, meaning that once the given source
   * is exhausted and all result elements have been generated, the current source's
   * elements will be produced.
   *
   * Note that the [[Source]] is materialized together with this Flow and is "detached" meaning
   * in effect behave as a one element buffer in front of both the sources, that eagerly demands an element on start
   * (so it can not be combined with `Source.lazy` to defer materialization of `that`).
   *
   * This flow will then be kept from producing elements by asserting back-pressure until its time comes.
   *
   * When needing a prepend operator that is not detached use [[#prependLazy]]
   *
   * '''Emits when''' element is available from current source or from the given [[Source]] when current is completed
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' given [[Source]] completes
   *
   * '''Cancels when''' downstream cancels
   */
  def prepend[M](that: Graph[? <: SourceShape[? <: Out], M]): javadsl.Source[Out, Mat] =
    new Source(delegate.prepend(sourceGraph(that)))

  /**
   * Prepend the given [[Source]] to this [[Flow]], meaning that before elements
   * are generated from this Flow, the Source's elements will be produced until it
   * is exhausted, at which point Flow elements will start being produced.
   *
   * Note that the [[Source]] is materialized together with this Flow and will then be kept from producing elements
   * by asserting back-pressure until its time comes.
   *
   * When needing a prepend operator that is also detached use [[#prepend]]
   *
   * If the given [[Source]] gets upstream error - no elements from this [[Flow]] will be pulled.
   *
   * '''Emits when''' element is available from the given [[Source]] or from current stream when the [[Source]] is completed
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' this [[Flow]] completes
   *
   * '''Cancels when''' downstream cancels
   */
  def prependLazy[M](that: Graph[? <: SourceShape[? <: Out], M]): javadsl.Source[Out, Mat] =
    new Source(delegate.prependLazy(sourceGraph(that)))

  /**
   * Prepend the given [[Source]] to this one, meaning that once the given source
   * is exhausted and all result elements have been generated, the current source's
   * elements will be produced.
   *
   * Both inputs are materialized together. This operator eagerly requests one element
   * from each input and buffers it until downstream needs it.
   *
   * For a prepend operator that does not prefetch, use [[#prependLazyMat]].
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   *
   * @see [[#prepend]].
   */
  def prependMat[M, M2](
      that: Graph[? <: SourceShape[? <: Out], M],
      matF: function.Function2[? >: Mat, ? >: M, ? <: M2]): javadsl.Source[Out, M2] =
    new Source(delegate.prependMat(sourceGraph(that))(combinerToScala(matF)))

  /**
   * Prepend the given [[Source]] to this one, emitting its elements before those
   * of the current source.
   *
   * Both inputs are materialized together, but this operator does not pull this source
   * until the prepended [[Source]] completes. Use [[#prependMat]] to prefetch from both inputs.
   *
   * @see [[#prependLazy]].
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   */
  def prependLazyMat[M, M2](
      that: Graph[? <: SourceShape[? <: Out], M],
      matF: function.Function2[? >: Mat, ? >: M, ? <: M2]): javadsl.Source[Out, M2] =
    new Source(delegate.prependLazyMat(sourceGraph(that))(combinerToScala(matF)))

  /**
   * Provides a secondary source that will be consumed if this source completes without any
   * elements passing by. As soon as the first element comes through this stream, the alternative
   * will be cancelled.
   *
   * Note that this Flow will be materialized together with the [[Source]] and just kept
   * from producing elements by asserting back-pressure until its time comes or it gets
   * cancelled.
   *
   * On errors the operator is failed regardless of source of the error.
   *
   * '''Emits when''' element is available from first stream or first stream closed without emitting any elements and an element
   *                  is available from the second stream
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' the primary stream completes after emitting at least one element, when the primary stream completes
   *                      without emitting and the secondary stream already has completed or when the secondary stream completes
   *
   * '''Cancels when''' downstream cancels and additionally the alternative is cancelled as soon as an element passes
   *                    by from this stream.
   */
  def orElse[M](secondary: Graph[? <: SourceShape[? <: Out], M]): javadsl.Source[Out, Mat] =
    new Source(delegate.orElse(sourceGraph(secondary)))

  /**
   * Provides a secondary source that will be consumed if this source completes without any
   * elements passing by. As soon as the first element comes through this stream, the alternative
   * will be cancelled.
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   *
   * @see [[#orElse]]
   */
  def orElseMat[M, M2](
      secondary: Graph[? <: SourceShape[? <: Out], M],
      matF: function.Function2[? >: Mat, ? >: M, ? <: M2]): javadsl.Source[Out, M2] =
    new Source(delegate.orElseMat(sourceGraph(secondary))(combinerToScala(matF)))

  /**
   * Attaches the given [[Sink]] to this [[Source]], meaning that elements that passes
   * through will also be sent to the [[Sink]].
   *
   * It is similar to [[#wireTap]] but will backpressure instead of dropping elements when the given [[Sink]] is not ready.
   *
   * '''Emits when''' element is available and demand exists both from the Sink and the downstream.
   *
   * '''Backpressures when''' downstream or Sink backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream or Sink cancels
   */
  def alsoTo(that: Graph[? <: SinkShape[? >: Out], ?]): javadsl.Source[Out, Mat] =
    new Source(delegate.alsoTo(sinkGraph(that)))

  /**
   * Attaches the given [[Sink]] to this [[Source]], meaning that elements that pass
   * through will also be sent to the [[Sink]].
   *
   * When `propagateCancellation` is `false`, cancellation or failure of the side [[Sink]]
   * will not cancel the main stream. Elements will continue to flow to the main downstream only.
   *
   * When `propagateCancellation` is `true` (the default), this behaves identically to [[#alsoTo]].
   *
   * '''Emits when''' element is available and demand exists both from the Sink and the downstream.
   *
   * '''Backpressures when''' downstream or Sink backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels (the side [[Sink]] is also cancelled).
   *                        When `propagateCancellation` is `true`, cancellation or failure of
   *                        the side [[Sink]] also cancels the downstream.
   *
   * @since 2.0.0
   */
  def alsoTo(that: Graph[? <: SinkShape[? >: Out], ?], propagateCancellation: Boolean): javadsl.Source[Out, Mat] =
    new Source(delegate.alsoTo(sinkGraph(that), propagateCancellation))

  /**
   * Attaches the given [[Sink]]s to this [[Source]], meaning that elements that passes
   * through will also be sent to all those [[Sink]]s.
   *
   * It is similar to [[#wireTap]] but will backpressure instead of dropping elements when the given [[Sink]]s is not ready.
   *
   * '''Emits when''' element is available and demand exists both from the Sinks and the downstream.
   *
   * '''Backpressures when''' downstream or any of the [[Sink]]s backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream or any of the [[Sink]]s cancels
   */
  @varargs
  @SafeVarargs
  def alsoToAll(those: Graph[? <: SinkShape[? >: Out], ?]*): javadsl.Source[Out, Mat] =
    new Source(delegate.alsoToAll(those.map(sinkGraph(_)): _*))

  /**
   * Attaches the given [[Sink]] to this [[Flow]], meaning that elements that passes
   * through will also be sent to the [[Sink]].
   *
   * It is similar to [[#wireTapMat]] but will backpressure instead of dropping elements when the given [[Sink]] is not ready.
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   *
   * @see [[#alsoTo]]
   */
  def alsoToMat[M2, M3](
      that: Graph[? <: SinkShape[? >: Out], M2],
      matF: function.Function2[? >: Mat, ? >: M2, ? <: M3]): javadsl.Source[Out, M3] =
    new Source(delegate.alsoToMat(sinkGraph(that))(combinerToScala(matF)))

  /**
   * Attaches the given [[Sink]] to this [[Source]], meaning that elements that pass
   * through will also be sent to the [[Sink]].
   *
   * @see [[#alsoTo]]
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   *
   * @since 2.0.0
   */
  def alsoToMat[M2, M3](
      that: Graph[? <: SinkShape[? >: Out], M2],
      propagateCancellation: Boolean,
      matF: function.Function2[? >: Mat, ? >: M2, ? <: M3]): javadsl.Source[Out, M3] =
    new Source(delegate.alsoToMat(sinkGraph(that), propagateCancellation)(combinerToScala(matF)))

  /**
   * Attaches the given [[Sink]] to this [[Flow]], meaning that elements will be sent to the [[Sink]]
   * instead of being passed through if the predicate `when` returns `true`.
   *
   * '''Emits when''' emits when an element is available from the input and the chosen output has demand
   *
   * '''Backpressures when''' the currently chosen output back-pressures
   *
   * '''Completes when''' upstream completes and no output is pending
   *
   * '''Cancels when''' any of the downstreams cancel
   */
  def divertTo(that: Graph[? <: SinkShape[? >: Out], ?], when: function.Predicate[? >: Out]): javadsl.Source[Out, Mat] =
    new Source(delegate.divertTo(sinkGraph(that), when.test))

  /**
   * Attaches the given [[Sink]] to this [[Flow]], meaning that elements will be sent to the [[Sink]]
   * instead of being passed through if the predicate `when` returns `true`.
   *
   * @see [[#divertTo]]
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   */
  def divertToMat[M2, M3](
      that: Graph[? <: SinkShape[? >: Out], M2],
      when: function.Predicate[? >: Out],
      matF: function.Function2[? >: Mat, ? >: M2, ? <: M3]): javadsl.Source[Out, M3] =
    new Source(delegate.divertToMat(sinkGraph(that), when.test)(combinerToScala(matF)))

  /**
   * Attaches the given [[Sink]] as a tap without letting it backpressure the main stream.
   * When the tap outlet has no demand, the junction keeps only the latest element for it.
   * A later pull can receive that element without waiting for another element on the main stream.
   * The stream can end without delivering the pending element.
   *
   * Use [[#alsoTo]] if the side sink should backpressure the main stream.
   *
   * '''Emits when''' an element is available and the main output has demand
   *
   * '''Backpressures when''' the main output backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' the main output cancels
   */
  def wireTap(that: Graph[? <: SinkShape[? >: Out], ?]): javadsl.Source[Out, Mat] =
    new Source(delegate.wireTap(sinkGraph(that)))

  /**
   * Attaches the given [[Sink]] as a tap without letting it backpressure the main stream.
   * When the tap outlet has no demand, the junction keeps only the latest element for it.
   * A later pull can receive that element without waiting for another element on the main stream.
   * The stream can end without delivering the pending element.
   *
   * Use [[#alsoToMat]] if the side sink should backpressure the main stream.
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   *
   * @see [[#wireTap]]
   */
  def wireTapMat[M2, M3](
      that: Graph[? <: SinkShape[? >: Out], M2],
      matF: function.Function2[? >: Mat, ? >: M2, ? <: M3]): javadsl.Source[Out, M3] =
    new Source(delegate.wireTapMat(sinkGraph(that))(combinerToScala(matF)))

  /**
   * Interleave is a deterministic merge of the given [[Source]] with elements of this [[Source]].
   * It first emits `segmentSize` number of elements from this flow to downstream, then - same amount for `that` source,
   * then repeat process.
   *
   * Example:
   * {{{
   * Source.from(List.of(1, 2, 3)).interleave(Source.from(List.of(4, 5, 6, 7)), 2)
   * // 1, 2, 4, 5, 3, 6, 7
   * }}}
   *
   * After one of sources is complete than all the rest elements will be emitted from the second one
   *
   * If one of sources gets upstream error - stream completes with failure.
   *
   * '''Emits when''' element is available from the currently consumed upstream
   *
   * '''Backpressures when''' downstream backpressures. Signal to current
   * upstream, switch to next upstream when received `segmentSize` elements
   *
   * '''Completes when''' this [[Source]] and given one completes
   *
   * '''Cancels when''' downstream cancels
   */
  def interleave(that: Graph[? <: SourceShape[? <: Out], ?], segmentSize: Int): javadsl.Source[Out, Mat] =
    new Source(delegate.interleave(sourceGraph(that), segmentSize))

  /**
   * Interleave is a deterministic merge of the given [[Source]] with elements of this [[Flow]].
   * It first emits `segmentSize` number of elements from this flow to downstream, then - same amount for `that` source,
   * then repeat process.
   *
   * If eagerClose is false and one of the upstreams complete the elements from the other upstream will continue passing
   * through the interleave operator. If eagerClose is true and one of the upstream complete interleave will cancel the
   * other upstream and complete itself.
   *
   * If this [[Flow]] or [[Source]] gets upstream error - stream completes with failure.
   *
   * '''Emits when''' element is available from the currently consumed upstream
   *
   * '''Backpressures when''' downstream backpressures. Signal to current
   * upstream, switch to next upstream when received `segmentSize` elements
   *
   * '''Completes when''' both upstreams complete if `eagerClose` is `false`, otherwise when either completes.
   *
   * '''Cancels when''' downstream cancels
   */
  def interleave(that: Graph[? <: SourceShape[? <: Out], ?], segmentSize: Int, eagerClose: Boolean)
      : javadsl.Source[Out, Mat] =
    new Source(delegate.interleave(sourceGraph(that), segmentSize, eagerClose))

  /**
   * Interleave is a deterministic merge of the given [[Source]] with elements of this [[Source]].
   * It first emits `segmentSize` number of elements from this flow to downstream, then - same amount for `that` source,
   * then repeat process.
   *
   * After one of sources is complete than all the rest elements will be emitted from the second one
   *
   * If one of sources gets upstream error - stream completes with failure.
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   *
   * @see [[#interleave]].
   */
  def interleaveMat[M, M2](
      that: Graph[? <: SourceShape[? <: Out], M],
      segmentSize: Int,
      matF: function.Function2[? >: Mat, ? >: M, ? <: M2]): javadsl.Source[Out, M2] =
    new Source(delegate.interleaveMat(sourceGraph(that), segmentSize)(combinerToScala(matF)))

  /**
   * Interleave is a deterministic merge of the given [[Source]] with elements of this [[Source]].
   * It first emits `segmentSize` number of elements from this flow to downstream, then - same amount for `that` source,
   * then repeat process.
   *
   * If eagerClose is false and one of the upstreams complete the elements from the other upstream will continue passing
   * through the interleave operator. If eagerClose is true and one of the upstream complete interleave will cancel the
   * other upstream and complete itself.
   *
   * If this [[Flow]] or [[Source]] gets upstream error - stream completes with failure.
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   *
   * @see [[#interleave]]
   */
  def interleaveMat[M, M2](
      that: Graph[? <: SourceShape[? <: Out], M],
      segmentSize: Int,
      eagerClose: Boolean,
      matF: function.Function2[? >: Mat, ? >: M, ? <: M2]): javadsl.Source[Out, M2] =
    new Source(delegate.interleaveMat(sourceGraph(that), segmentSize, eagerClose)(combinerToScala(matF)))

  /**
   * Interleave is a deterministic merge of the given [[Source]] with elements of this [[Flow]].
   * It first emits `segmentSize` number of elements from this flow to downstream, then - same amount for `that` source,
   * then repeat process.
   *
   * If eagerClose is false and one of the upstreams complete the elements from the other upstream will continue passing
   * through the interleave operator. If eagerClose is true and one of the upstream complete interleave will cancel the
   * other upstream and complete itself.
   *
   * If this [[Flow]] or [[Source]] gets upstream error - stream completes with failure.
   *
   * '''Emits when''' element is available from the currently consumed upstream
   *
   * '''Backpressures when''' downstream backpressures. Signal to current
   * upstream, switch to next upstream when received `segmentSize` elements
   *
   * '''Completes when''' the [[Flow]] and given [[Source]] completes
   *
   * '''Cancels when''' downstream cancels
   */
  def interleaveAll(
      @Nullable those: java.lang.Iterable[? <: Graph[? <: SourceShape[? <: Out], ? <: Any]],
      segmentSize: Int,
      eagerClose: Boolean): javadsl.Source[Out, Mat] = {
    import pekko.util.Collections._
    val seq = if (those ne null) those.collectToImmutableSeq {
      case source: Source[Out @unchecked, ?] => source.asScala
      case other                             => other
    }
    else Seq()
    new Source(delegate.interleaveAll(seq.map(sourceGraph(_)), segmentSize, eagerClose))
  }

  /**
   * Merge the given [[Source]] to the current one, emitting available elements from the inputs.
   * The relative order of elements from different inputs is not guaranteed.
   *
   * '''Emits when''' one of the inputs has an element available
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' all upstreams complete
   *
   * '''Cancels when''' downstream cancels
   */
  def merge(that: Graph[? <: SourceShape[? <: Out], ?]): javadsl.Source[Out, Mat] =
    new Source(delegate.merge(sourceGraph(that)))

  /**
   * Merge the given [[Source]] to the current one, emitting available elements from the inputs.
   * The relative order of elements from different inputs is not guaranteed.
   *
   * '''Emits when''' one of the inputs has an element available
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' all upstreams complete (eagerComplete=false) or one upstream completes (eagerComplete=true), default value is `false`
   *
   * '''Cancels when''' downstream cancels
   */
  def merge(that: Graph[? <: SourceShape[? <: Out], ?], eagerComplete: Boolean): javadsl.Source[Out, Mat] =
    new Source(delegate.merge(sourceGraph(that), eagerComplete))

  /**
   * Merge the given [[Source]] to the current one, emitting available elements from the inputs.
   * The relative order of elements from different inputs is not guaranteed.
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   *
   * @see [[#merge]].
   */
  def mergeMat[M, M2](that: Graph[? <: SourceShape[? <: Out], M], matF: function.Function2[? >: Mat, ? >: M, ? <: M2])
      : javadsl.Source[Out, M2] =
    new Source(delegate.mergeMat(sourceGraph(that))(combinerToScala(matF)))

  /**
   * Merge the given [[Source]] to the current one, emitting available elements from the inputs.
   * The relative order of elements from different inputs is not guaranteed.
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   *
   * @see [[#merge]]
   */
  def mergeMat[M, M2](
      that: Graph[? <: SourceShape[? <: Out], M],
      matF: function.Function2[? >: Mat, ? >: M, ? <: M2],
      eagerComplete: Boolean): javadsl.Source[Out, M2] =
    new Source(delegate.mergeMat(sourceGraph(that), eagerComplete)(combinerToScala(matF)))

  /**
   * Merge the given [[Source]]s to the current one, emitting available elements from the inputs.
   * The relative order of elements from different inputs is not guaranteed.
   *
   * '''Emits when''' one of the inputs has an element available
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' all upstreams complete (eagerComplete=false) or one upstream completes (eagerComplete=true), default value is `false`
   *
   * '''Cancels when''' downstream cancels
   */
  def mergeAll(
      @Nullable those: java.lang.Iterable[? <: Graph[? <: SourceShape[? <: Out], ? <: Any]],
      eagerComplete: Boolean): javadsl.Source[Out, Mat] = {
    import pekko.util.Collections._
    val seq = if (those ne null) those.collectToImmutableSeq {
      case source: Source[Out @unchecked, ?] => source.asScala
      case other                             => other
    }
    else Seq()
    new Source(delegate.mergeAll(seq.map(sourceGraph(_)), eagerComplete))
  }

  /**
   * MergeLatest joins elements from N input streams into stream of lists of size N.
   * i-th element in list is the latest emitted element from i-th input stream.
   * MergeLatest emits list for each element emitted from some input stream,
   * but only after each input stream emitted at least one element.
   *
   * '''Emits when''' an element is available from some input and each input emits at least one element from stream start
   *
   * '''Backpressures when''' an input has a list waiting for demand. That input is not pulled again until its list is emitted.
   *
   * '''Completes when''' all upstreams complete (eagerComplete=false) or one upstream completes (eagerComplete=true),
   * after emitting any pending lists
   */
  def mergeLatest[M](
      that: Graph[? <: SourceShape[? <: Out], M],
      eagerComplete: Boolean): javadsl.Source[java.util.List[Out], Mat] =
    new Source(delegate.mergeLatest(sourceGraph(that), eagerComplete).map(_.asJava))

  /**
   * MergeLatest joins elements from N input streams into stream of lists of size N.
   * i-th element in list is the latest emitted element from i-th input stream.
   * MergeLatest emits list for each element emitted from some input stream,
   * but only after each input stream emitted at least one element.
   *
   * @see [[#mergeLatest]].
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   */
  def mergeLatestMat[Mat2, Mat3](
      that: Graph[? <: SourceShape[? <: Out], Mat2],
      eagerComplete: Boolean,
      matF: function.Function2[? >: Mat, ? >: Mat2, ? <: Mat3]): javadsl.Source[java.util.List[Out], Mat3] =
    new Source(delegate.mergeLatestMat(sourceGraph(that), eagerComplete)(combinerToScala[Mat, Mat2, Mat3](matF))).map(
      _.asJava)

  /**
   * Merge two sources. Prefer one source if both sources have elements ready.
   *
   * '''emits''' when either input has an element available. When both do, `preferred = true` favors this
   * stream (left) and `preferred = false` favors `that` (right).
   *
   * '''backpressures''' when downstream backpressures
   *
   * '''completes''' when all upstreams complete (This behavior is changeable to completing when any upstream completes by setting `eagerComplete=true`.)
   */
  def mergePreferred[M](
      that: Graph[? <: SourceShape[? <: Out], M],
      preferred: Boolean,
      eagerComplete: Boolean): javadsl.Source[Out, Mat] =
    new Source(delegate.mergePreferred(sourceGraph(that), preferred, eagerComplete))

  /**
   * Merge two sources. Prefer one source if both sources have elements ready.
   *
   * @see [[#mergePreferred]]
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   */
  def mergePreferredMat[Mat2, Mat3](
      that: Graph[? <: SourceShape[? <: Out], Mat2],
      preferred: Boolean,
      eagerComplete: Boolean,
      matF: function.Function2[? >: Mat, ? >: Mat2, ? <: Mat3]): javadsl.Source[Out, Mat3] =
    new Source(delegate.mergePreferredMat(sourceGraph(that), preferred, eagerComplete)(combinerToScala(matF)))

  /**
   * Merge two sources. Prefer the sources depending on the 'priority' parameters.
   *
   * '''emits''' when one of the inputs has an element available, preferring inputs based on the 'priority' parameters if both have elements available
   *
   * '''backpressures''' when downstream backpressures
   *
   * '''completes''' when both upstreams complete (This behavior is changeable to completing when any upstream completes by setting `eagerComplete=true`.)
   */
  def mergePrioritized[M](
      that: Graph[? <: SourceShape[? <: Out], M],
      leftPriority: Int,
      rightPriority: Int,
      eagerComplete: Boolean): javadsl.Source[Out, Mat] =
    new Source(delegate.mergePrioritized(sourceGraph(that), leftPriority, rightPriority, eagerComplete))

  /**
   * Merge multiple sources. Prefer the sources depending on the 'priority' parameters.
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   */
  def mergePrioritizedMat[Mat2, Mat3](
      that: Graph[? <: SourceShape[? <: Out], Mat2],
      leftPriority: Int,
      rightPriority: Int,
      eagerComplete: Boolean,
      matF: function.Function2[? >: Mat, ? >: Mat2, ? <: Mat3]): javadsl.Source[Out, Mat3] =
    new Source(delegate.mergePrioritizedMat(sourceGraph(that), leftPriority, rightPriority, eagerComplete)(
      combinerToScala(matF)))

  /**
   * Merge the given [[Source]] to this [[Source]], taking elements as they arrive from input streams,
   * picking always the smallest of the available elements (waiting for one element from each side
   * to be available). This means that possible contiguity of the input streams is not exploited to avoid
   * waiting for elements, this merge will block when one of the inputs does not have more elements (and
   * does not complete).
   *
   * '''Emits when''' all of the inputs have an element available
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' all upstreams complete
   *
   * '''Cancels when''' downstream cancels
   */
  def mergeSorted[M](that: Graph[? <: SourceShape[? <: Out], M], comp: util.Comparator[Out]): javadsl.Source[Out, Mat] =
    new Source(delegate.mergeSorted(sourceGraph(that))(Ordering.comparatorToOrdering(comp)))

  /**
   * Merge the given [[Source]] to this [[Source]], taking elements as they arrive from input streams,
   * picking always the smallest of the available elements (waiting for one element from each side
   * to be available). This means that possible contiguity of the input streams is not exploited to avoid
   * waiting for elements, this merge will block when one of the inputs does not have more elements (and
   * does not complete).
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   *
   * @see [[#mergeSorted]].
   */
  def mergeSortedMat[Mat2, Mat3](
      that: Graph[? <: SourceShape[? <: Out], Mat2],
      comp: util.Comparator[Out],
      matF: function.Function2[? >: Mat, ? >: Mat2, ? <: Mat3]): javadsl.Source[Out, Mat3] =
    new Source(delegate.mergeSortedMat(sourceGraph(that))(combinerToScala(matF))(Ordering.comparatorToOrdering(comp)))

  /**
   * Combine the elements of current [[Source]] and the given one into a stream of tuples.
   *
   * '''Emits when''' all of the inputs has an element available
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' any upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def zip[T](that: Graph[? <: SourceShape[? <: T], ?]): javadsl.Source[Out @uncheckedVariance Pair T, Mat] =
    zipMat(sourceGraph(that), Keep.left)

  /**
   * Combine the elements of current [[Source]] and the given one into a stream of tuples.
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   *
   * @see [[#zip]].
   */
  def zipMat[T, M, M2](
      that: Graph[? <: SourceShape[? <: T], M],
      matF: function.Function2[? >: Mat, ? >: M, ? <: M2]): javadsl.Source[Out @uncheckedVariance Pair T, M2] =
    this.viaMat(Flow.create[Out]().zipMat(sourceGraph(that), Keep.right[NotUsed, M]), matF)

  /**
   * Combine the elements of current flow and the given [[Source]] into a stream of tuples.
   *
   * '''Emits when''' at first emits when both inputs emit, and then as long as any input emits (coupled to the default value of the completed input).
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' all upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def zipAll[U, A >: Out](that: Graph[? <: SourceShape[? <: U], ?], thisElem: A, thatElem: U): Source[Pair[A, U], Mat] =
    new Source(delegate.zipAll(sourceGraph(that), thisElem, thatElem).map { case (a, u) => Pair.create(a, u) })

  /**
   * Combine the elements of current flow and the given [[Source]] into a stream of tuples.
   *
   * @see [[#zipAll]]
   *
   * '''Emits when''' at first emits when both inputs emit, and then as long as any input emits (coupled to the default value of the completed input).
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' all upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def zipAllMat[U, Mat2, Mat3, A >: Out](that: Graph[? <: SourceShape[? <: U], Mat2], thisElem: A, thatElem: U,
      matF: (Mat, Mat2) => Mat3): Source[Pair[A, U], Mat3] =
    new Source(delegate.zipAllMat(sourceGraph(that), thisElem, thatElem)(matF).map { case (a, u) => Pair.create(a, u) })

  /**
   * Combine the elements of 2 streams into a stream of tuples, picking always the latest element of each.
   *
   * A `ZipLatest` has a `left` and a `right` input port and one `out` port.
   *
   * No element is emitted until at least one element from each Source becomes available.
   *
   * '''Emits when''' all of the inputs have at least an element available, and then each time an element becomes
   * *   available on either of the inputs
   *
   * '''Backpressures when''' downstream backpressures. Even with downstream demand, the stage may stop pulling
   * an input that has supplied a value while it waits for another input's first value.
   *
   * '''Completes when''' any upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def zipLatest[T](that: Graph[? <: SourceShape[? <: T], ?]): javadsl.Source[Out @uncheckedVariance Pair T, Mat] =
    zipLatestMat(sourceGraph(that), Keep.left)

  /**
   * Combine the elements of current [[Source]] and the given one into a stream of tuples, picking always the latest element of each.
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   *
   * @see [[#zipLatest]].
   */
  def zipLatestMat[T, M, M2](
      that: Graph[? <: SourceShape[? <: T], M],
      matF: function.Function2[? >: Mat, ? >: M, ? <: M2]): javadsl.Source[Out @uncheckedVariance Pair T, M2] =
    this.viaMat(Flow.create[Out]().zipLatestMat(sourceGraph(that), Keep.right[NotUsed, M]), matF)

  /**
   * Put together the elements of current [[Source]] and the given one
   * into a stream of combined elements using a combiner function.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * If the combiner function throws and the supervision decision is [[pekko.stream.Supervision#stop]]
   * the stream fails. If the supervision decision is [[pekko.stream.Supervision#resume]] or
   * [[pekko.stream.Supervision#restart]] the zipped element is dropped and the stream continues.
   *
   * '''Emits when''' all of the inputs has an element available
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' any upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def zipWith[Out2, Out3](
      that: Graph[? <: SourceShape[? <: Out2], ?],
      combine: function.Function2[? >: Out, ? >: Out2, ? <: Out3]): javadsl.Source[Out3, Mat] =
    new Source(delegate.zipWith[Out2, Out3](sourceGraph(that))(combinerToScala(combine)))

  /**
   * Put together the elements of current [[Source]] and the given one
   * into a stream of combined elements using a combiner function.
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   *
   * @see [[#zipWith]].
   */
  def zipWithMat[Out2, Out3, M, M2](
      that: Graph[? <: SourceShape[? <: Out2], M],
      combine: function.Function2[? >: Out, ? >: Out2, ? <: Out3],
      matF: function.Function2[? >: Mat, ? >: M, ? <: M2]): javadsl.Source[Out3, M2] =
    new Source(delegate.zipWithMat[Out2, Out3, M, M2](sourceGraph(that))(combinerToScala(combine))(
      combinerToScala(matF)))

  /**
   * Combine the elements of multiple streams into a stream of combined elements using a combiner function,
   * picking always the latest of the elements of each source.
   *
   * No element is emitted until at least one element from each Source becomes available. Whenever a new
   * element appears, the zipping function is invoked with a tuple containing the new element
   * and the other last seen elements.
   *
   *   '''Emits when''' all of the inputs have at least an element available, and then each time an element becomes
   *   available on either of the inputs
   *
   *   '''Backpressures when''' downstream backpressures. Even with downstream demand, the stage may stop pulling
   *   an input that has supplied a value while it waits for another input's first value.
   *
   *   '''Completes when''' an upstream completes without ever emitting an element. Otherwise, the first upstream
   *   completion ends the stream. If a combination is pending, it is emitted before completion.
   *
   *   '''Cancels when''' downstream cancels
   */
  def zipLatestWith[Out2, Out3](
      that: Graph[? <: SourceShape[? <: Out2], ?],
      combine: function.Function2[? >: Out, ? >: Out2, ? <: Out3]): javadsl.Source[Out3, Mat] =
    new Source(delegate.zipLatestWith[Out2, Out3](sourceGraph(that))(combinerToScala(combine)))

  /**
   * Combine the elements of multiple streams into a stream of combined elements using a combiner function,
   * picking always the latest of the elements of each source.
   *
   * No element is emitted until at least one element from each Source becomes available. Whenever a new
   * element appears, the zipping function is invoked with a tuple containing the new element
   * and the other last seen elements.
   *
   *   '''Emits when''' all of the inputs have at least an element available, and then each time an element becomes
   *   available on either of the inputs
   *
   *   '''Backpressures when''' downstream backpressures. Even with downstream demand, the stage may stop pulling
   *   an input that has supplied a value while it waits for another input's first value.
   *
   *   '''Completes when''' an upstream completes without ever emitting an element. Otherwise, the first upstream
   *   completion ends the stream if `eagerComplete` is true, or the last if it is false.
   *   If a combination is pending, it is emitted before completion.
   *
   *   '''Cancels when''' downstream cancels
   */
  def zipLatestWith[Out2, Out3](
      that: Graph[? <: SourceShape[? <: Out2], ?],
      eagerComplete: Boolean,
      combine: function.Function2[? >: Out, ? >: Out2, ? <: Out3]): javadsl.Source[Out3, Mat] =
    new Source(delegate.zipLatestWith[Out2, Out3](sourceGraph(that), eagerComplete)(combinerToScala(combine)))

  /**
   * Put together the elements of current [[Source]] and the given one
   * into a stream of combined elements using a combiner function,
   * picking always the latest of the elements of each source.
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   *
   * @see [[#zipLatestWith]].
   */
  def zipLatestWithMat[Out2, Out3, M, M2](
      that: Graph[? <: SourceShape[? <: Out2], M],
      combine: function.Function2[? >: Out, ? >: Out2, ? <: Out3],
      matF: function.Function2[? >: Mat, ? >: M, ? <: M2]): javadsl.Source[Out3, M2] =
    new Source(delegate.zipLatestWithMat[Out2, Out3, M, M2](sourceGraph(that))(combinerToScala(combine))(
      combinerToScala(matF)))

  /**
   * Put together the elements of current [[Source]] and the given one
   * into a stream of combined elements using a combiner function,
   * picking always the latest of the elements of each source.
   *
   * It is recommended to use the internally optimized `Keep.left` and `Keep.right` combiners
   * where appropriate instead of manually writing functions that pass through one of the values.
   *
   * @see [[#zipLatestWith]].
   */
  def zipLatestWithMat[Out2, Out3, M, M2](
      that: Graph[? <: SourceShape[? <: Out2], M],
      eagerComplete: Boolean,
      combine: function.Function2[? >: Out, ? >: Out2, ? <: Out3],
      matF: function.Function2[? >: Mat, ? >: M, ? <: M2]): javadsl.Source[Out3, M2] =
    new Source(
      delegate.zipLatestWithMat[Out2, Out3, M, M2](sourceGraph(that), eagerComplete)(combinerToScala(combine))(
        combinerToScala(matF)))

  /**
   * Combine the elements of current [[Source]] into a stream of tuples consisting
   * of all elements paired with their index. Indices start at 0.
   *
   * '''Emits when''' upstream emits an element and is paired with their index
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def zipWithIndex: javadsl.Source[Pair[Out @uncheckedVariance, java.lang.Long], Mat] =
    new Source(delegate.via(
      ZipWithIndexJava.asInstanceOf[Graph[FlowShape[Out, Pair[Out, java.lang.Long]], NotUsed]]))

  /**
   * Shortcut for running this `Source` with a foreach procedure. The given procedure is invoked
   * for each received element.
   * The returned [[java.util.concurrent.CompletionStage]] will be completed normally when reaching the
   * normal end of the stream, or completed exceptionally if there is a failure is signaled in
   * the stream.
   *
   * Note that the classic or typed `ActorSystem` can be used as the `systemProvider` parameter.
   */
  def runForeach(f: function.Procedure[Out], systemProvider: ClassicActorSystemProvider): CompletionStage[Done] =
    runWith(Sink.foreach(f), systemProvider)

  /**
   * Shortcut for running this `Source` with a foreach procedure. The given procedure is invoked
   * for each received element.
   * The returned [[java.util.concurrent.CompletionStage]] will be completed normally when reaching the
   * normal end of the stream, or completed exceptionally if there is a failure is signaled in
   * the stream.
   *
   * Prefer the method taking an `ActorSystem` unless you have special requirements
   */
  def runForeach(f: function.Procedure[Out], materializer: Materializer): CompletionStage[Done] =
    runWith(Sink.foreach(f), materializer)

  // COMMON OPS //

  /**
   * Transform this stream by applying the given function to each of the elements
   * as they pass through this processing step.
   *
   * '''Emits when''' the mapping function returns an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def map[T](f: function.Function[? >: Out, ? <: T]): javadsl.Source[T, Mat] =
    new Source(delegate.map(f.apply))

  /**
   * Transform each input element into an `Optional` of output element.
   * If the mapping function returns `Optional.empty()`, the element is filtered out.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' the mapping function returns `Optional`
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   *
   * @since 1.3.0
   */
  def mapOption[T](f: function.Function[? >: Out, ? <: Optional[? <: T]]): javadsl.Source[T, Mat] =
    new Source(delegate.map(f(_)).collect {
      case e if e.isPresent => e.get()
    }.addAttributes(DefaultAttributes.mapOption))

  /**
   * Calls `f` synchronously before forwarding each element. A slow function slows the stream.
   * If `f` throws a non-fatal exception, the element is still forwarded. The default supervision
   * strategy disables the tap for subsequent elements. Resume and Restart keep the tap active.
   *
   * Use this to inspect elements without changing them, for example to record metrics.
   * Use [[#alsoTo]] if the side sink should backpressure the main stream.
   *
   * For logging signals (elements, completion, error) consider using the [[log]] operator instead,
   * along with appropriate `ActorAttributes.createLogLevels`.
   *
   * '''Emits when''' an element is available and the main output has demand
   *
   * '''Backpressures when''' the main output backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels; Note that failures of the `f` function will not cause cancellation
   */
  def wireTap(f: function.Procedure[Out]): javadsl.Source[Out, Mat] =
    new Source(delegate.via(WireTapFunction(f)))

  /**
   * Recover allows to send last element on failure and gracefully complete the stream.
   *
   * Since the underlying failure signal onError arrives out-of-band, it might jump over existing elements.
   * This operator can recover the failure signal, but not the skipped elements, which will be dropped.
   *
   * Throwing an exception inside `recover` _will_ be logged on ERROR level automatically.
   *
   * '''Emits when''' element is available from the upstream or upstream is failed and pf returns an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes or upstream failed with exception pf can handle
   *
   * '''Cancels when''' downstream cancels
   */
  def recover(pf: PartialFunction[Throwable, Out]): javadsl.Source[Out, Mat] =
    new Source(delegate.recover(pf))

  /**
   * Recover allows to send last element on failure and gracefully complete the stream.
   *
   * Since the underlying failure signal onError arrives out-of-band, it might jump over existing elements.
   * This operator can recover the failure signal, but not the skipped elements, which will be dropped.
   *
   * Throwing an exception inside `recover` _will_ be logged on ERROR level automatically.
   *
   * '''Emits when''' element is available from the upstream or upstream is failed and pf returns an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes or upstream failed with exception pf can handle
   *
   * '''Cancels when''' downstream cancels
   */
  def recover(clazz: Class[? <: Throwable], creator: function.Creator[? <: Out]): javadsl.Source[Out, Mat] =
    recover {
      case elem if clazz.isInstance(elem) => creator.create()
    }

  /**
   * Recover allows to send last element on failure and gracefully complete the stream.
   *
   * Since the underlying failure signal onError arrives out-of-band, it might jump over existing elements.
   * This operator can recover the failure signal, but not the skipped elements, which will be dropped.
   *
   * Throwing an exception inside `recover` _will_ be logged on ERROR level automatically.
   *
   * '''Emits when''' element is available from the upstream or upstream is failed and pf returns an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes or upstream failed with exception pf can handle
   *
   * '''Cancels when''' downstream cancels
   *
   * @since 1.3.0
   */
  def recover(clazz: Class[? <: Throwable], fallbackValue: Out): javadsl.Source[Out, Mat] =
    recover {
      case elem if clazz.isInstance(elem) => fallbackValue
    }

  /**
   * Recover allows to send last element on failure and gracefully complete the stream.
   *
   * Since the underlying failure signal onError arrives out-of-band, it might jump over existing elements.
   * This operator can recover the failure signal, but not the skipped elements, which will be dropped.
   *
   * Throwing an exception inside `recover` _will_ be logged on ERROR level automatically.
   *
   * '''Emits when''' element is available from the upstream or upstream is failed and pf returns an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes or upstream failed with exception pf can handle
   *
   * '''Cancels when''' downstream cancels
   *
   * @since 1.3.0
   */
  def recover(p: function.Predicate[? >: Throwable], creator: function.Creator[? <: Out]): javadsl.Source[Out, Mat] =
    recover {
      case elem if p.test(elem) => creator.create()
    }

  /**
   * Recover allows to send last element on failure and gracefully complete the stream.
   *
   * Since the underlying failure signal onError arrives out-of-band, it might jump over existing elements.
   * This operator can recover the failure signal, but not the skipped elements, which will be dropped.
   *
   * Throwing an exception inside `recover` _will_ be logged on ERROR level automatically.
   *
   * '''Emits when''' element is available from the upstream or upstream is failed and pf returns an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes or upstream failed with exception pf can handle
   *
   * '''Cancels when''' downstream cancels
   *
   * @since 1.3.0
   */
  def recover(p: function.Predicate[? >: Throwable], fallbackValue: Out): javadsl.Source[Out, Mat] =
    recover {
      case elem if p.test(elem) => fallbackValue
    }

  /**
   * Transforms a matching upstream failure into another failure, not a fallback element.
   * Use `recover` to emit a final element and complete normally instead.
   *
   * Return the mapped exception rather than throwing it. Returning it does not log a stage error.
   * A non-fatal exception thrown by the mapper is subject to the stage's error logging settings.
   *
   * A failure can overtake buffered elements. This operator cannot restore skipped elements.
   *
   * '''Emits when''' upstream provides an element and downstream has demand. The element passes through unchanged.
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes normally
   *
   * '''Fails when''' upstream fails. If `pf` matches, downstream receives the exception returned by `pf`.
   * Otherwise, the original failure passes through unchanged.
   *
   * '''Cancels when''' downstream cancels
   */
  def mapError(pf: PartialFunction[Throwable, Throwable]): javadsl.Source[Out, Mat] =
    new Source(delegate.mapError(pf))

  /**
   * Transforms a matching upstream failure into another failure, not a fallback element.
   * Use `recover` to emit a final element and complete normally instead.
   *
   * Return the mapped exception rather than throwing it. Returning it does not log a stage error.
   * A non-fatal exception thrown by the mapper is subject to the stage's error logging settings.
   *
   * A failure can overtake buffered elements. This operator cannot restore skipped elements.
   *
   * '''Emits when''' upstream provides an element and downstream has demand. The element passes through unchanged.
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes normally
   *
   * '''Fails when''' upstream fails. If the exception is an instance of `clazz` or a subclass, downstream
   * receives the exception returned by `f`. Otherwise, the original failure passes through unchanged.
   *
   * '''Cancels when''' downstream cancels
   */
  def mapError[E <: Throwable](clazz: Class[E], f: function.Function[? >: E, ? <: Throwable])
      : javadsl.Source[Out, Mat] =
    mapError {
      case err if clazz.isInstance(err) => f(clazz.cast(err))
    }

  /**
   * RecoverWith allows to switch to alternative Source on flow failure. It will stay in effect after
   * a failure has been recovered so that each time there is a failure it is fed into the `pf` and a new
   * Source may be materialized.
   *
   * Since the underlying failure signal onError arrives out-of-band, it might jump over existing elements.
   * This operator can recover the failure signal, but not the skipped elements, which will be dropped.
   *
   * Throwing an exception inside `recoverWith` _will_ be logged on ERROR level automatically.
   *
   * It will keep trying to recover indefinitely, if you want to limit the number of attempts, use `recoverWithRetries`.
   *
   * '''Emits when''' an element is available from the original upstream or the current recovery source
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' the original upstream or the current recovery source completes normally
   *
   * '''Cancels when''' downstream cancels
   */
  def recoverWith(pf: PartialFunction[Throwable, ? <: Graph[? <: SourceShape[? <: Out], NotUsed]]): Source[Out, Mat] =
    new Source(delegate.recoverWith(pf.asInstanceOf[PartialFunction[Throwable, Graph[SourceShape[Out], NotUsed]]]))

  /**
   * Switches to a replacement source for failures of type `clazz` or any subclass.
   * On a match, `creator.create()` supplies the replacement without receiving the exception.
   * A non-matching failure propagates without calling the creator.
   *
   * Since the underlying failure signal onError arrives out-of-band, it might jump over existing elements.
   * This operator can recover the failure signal, but not the skipped elements, which will be dropped.
   *
   * Throwing an exception inside `recoverWith` _will_ be logged on ERROR level automatically.
   *
   * Matching failures from replacement sources can also trigger recovery, without a limit.
   * Use `recoverWithRetries` to limit the number of replacements.
   *
   * '''Emits when''' an element is available from the original upstream or the current recovery source
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' the original upstream or the current recovery source completes normally
   *
   * '''Cancels when''' downstream cancels
   */
  def recoverWith(
      clazz: Class[? <: Throwable],
      creator: function.Creator[? <: Graph[? <: SourceShape[? <: Out], NotUsed]]): Source[Out, Mat] =
    recoverWith({
      case elem if clazz.isInstance(elem) => sourceGraph(creator.create())
    }: PartialFunction[Throwable, Graph[SourceShape[Out], NotUsed]])

  /**
   * RecoverWithRetries allows to switch to alternative Source on flow failure. It will stay in effect after
   * a failure has been recovered up to `attempts` number of times so that each time there is a failure
   * it is fed into the `pf` and a new Source may be materialized. Note that if you pass in 0, this won't
   * attempt to recover at all.
   *
   * A negative `attempts` number is interpreted as "infinite", which results in the exact same behavior as `recoverWith`.
   *
   * Since the underlying failure signal onError arrives out-of-band, it might jump over existing elements.
   * This operator can recover the failure signal, but not the skipped elements, which will be dropped.
   *
   * Throwing an exception inside `recoverWithRetries` _will_ be logged on ERROR level automatically.
   *
   * '''Emits when''' an element is available from the original upstream or the current recovery source
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' the original upstream or the current recovery source completes normally
   *
   * '''Cancels when''' downstream cancels
   */
  def recoverWithRetries(
      attempts: Int,
      pf: PartialFunction[Throwable, ? <: Graph[? <: SourceShape[? <: Out], NotUsed]]): Source[Out, Mat] =
    new Source(delegate.recoverWithRetries(attempts,
      pf.asInstanceOf[PartialFunction[Throwable, Graph[SourceShape[Out], NotUsed]]]))

  /**
   * Switches to a replacement source for failures of type `clazz` or any subclass.
   * If a match occurs with attempts left, `creator.create()` supplies the replacement
   * without receiving the exception.
   * A non-matching failure propagates without calling the creator.
   *
   * Each switch counts towards `attempts`, including switches after a replacement source fails.
   * Once the limit is reached, the next failure propagates without calling the creator.
   *
   * Since the underlying failure signal onError arrives out-of-band, it might jump over existing elements.
   * This operator can recover the failure signal, but not the skipped elements, which will be dropped.
   *
   * Throwing an exception inside `recoverWithRetries` _will_ be logged on ERROR level automatically.
   *
   * '''Emits when''' an element is available from the original upstream or the current recovery source
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' the original upstream or the current recovery source completes normally
   *
   * '''Cancels when''' downstream cancels
   *
   * @param attempts maximum number of replacements; zero disables recovery and any negative value
   *                 removes the limit, as in `recoverWith`
   * @param clazz exception class to match
   * @param creator creates a new source for each recovery
   */
  def recoverWithRetries(
      attempts: Int,
      clazz: Class[? <: Throwable],
      creator: function.Creator[? <: Graph[? <: SourceShape[? <: Out], NotUsed]]): Source[Out, Mat] =
    recoverWithRetries(attempts,
      {
        case elem if clazz.isInstance(elem) => sourceGraph(creator.create())
      }: PartialFunction[Throwable, Graph[SourceShape[Out], NotUsed]])

  /**
   * onErrorComplete allows to complete the stream when an upstream error occurs.
   *
   * Since the underlying failure signal onError arrives out-of-band, it might jump over existing elements.
   * This operator can recover the failure signal, but not the skipped elements, which will be dropped.
   *
   * '''Emits when''' element is available from the upstream
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes or failed with exception is an instance of the provided type
   *
   * '''Cancels when''' downstream cancels
   *  @since 1.1.0
   */
  def onErrorComplete(): javadsl.Source[Out, Mat] = onErrorComplete(classOf[Throwable])

  /**
   * onErrorComplete allows to complete the stream when an upstream error occurs.
   *
   * Since the underlying failure signal onError arrives out-of-band, it might jump over existing elements.
   * This operator can recover the failure signal, but not the skipped elements, which will be dropped.
   *
   * '''Emits when''' element is available from the upstream
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes or failed with exception is an instance of the provided type
   *
   * '''Cancels when''' downstream cancels
   *  @since 1.1.0
   */
  def onErrorComplete(clazz: Class[? <: Throwable]): javadsl.Source[Out, Mat] =
    onErrorComplete(ex => clazz.isInstance(ex))

  /**
   * onErrorComplete allows to complete the stream when an upstream error occurs.
   *
   * Since the underlying failure signal onError arrives out-of-band, it might jump over existing elements.
   * This operator can recover the failure signal, but not the skipped elements, which will be dropped.
   *
   * '''Emits when''' element is available from the upstream
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes or failed with predicate return true
   *
   * '''Cancels when''' downstream cancels
   *  @since 1.1.0
   */
  def onErrorComplete(predicate: function.Predicate[? >: Throwable]): javadsl.Source[Out, Mat] =
    new Source(delegate.onErrorComplete {
      case ex: Throwable if predicate.test(ex) => true
    })

  /**
   * Continues the stream when an upstream error occurs.
   *
   * When an error is signaled from upstream, the `errorConsumer` function is invoked with the
   * `Throwable`, and the stream resumes processing subsequent elements. The element that caused
   * the error is dropped.
   *
   * '''Note:''' This operator requires stream operators to support supervision. If supervision
   * is not supported, this operator will have no effect.
   *
   * '''Emits when''' an element is available from upstream
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   *
   * @param errorConsumer function invoked when an error occurs
   * @since 1.3.0
   */
  def onErrorContinue(errorConsumer: function.Procedure[? >: Throwable]): javadsl.Source[Out, Mat] =
    new Source(delegate.onErrorContinue[Throwable](errorConsumer.apply))

  /**
   * Continues the stream when an upstream error occurs.
   *
   * When an error is signaled from upstream, the `errorConsumer` function is invoked with the
   * `Throwable`, and the stream resumes processing subsequent elements. The element that caused
   * the error is dropped.
   *
   * '''Note:''' This operator requires stream operators to support supervision. If supervision
   * is not supported, this operator will have no effect.
   *
   * '''Emits when''' an element is available from upstream
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   *
   * @param clazz the class of the failure cause
   * @param errorConsumer function invoked when an error occurs
   * @since 1.3.0
   */
  def onErrorContinue[T <: Throwable](clazz: Class[T], errorConsumer: function.Procedure[? >: Throwable])
      : javadsl.Source[Out, Mat] =
    new Source(delegate.onErrorContinue(clazz.isInstance)(errorConsumer.apply))

  /**
   * Continues the stream when an upstream error occurs.
   *
   * When an error is signaled from upstream, the `errorConsumer` function is invoked with the
   * `Throwable`, and the stream resumes processing subsequent elements. The element that caused
   * the error is dropped.
   *
   * '''Note:''' This operator requires stream operators to support supervision. If supervision
   * is not supported, this operator will have no effect.
   *
   * '''Emits when''' an element is available from upstream
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   *
   * @param p predicate which determines if the exception should be handled
   * @param errorConsumer function invoked when an error occurs
   * @since 1.3.0
   */
  def onErrorContinue[T <: Throwable](p: function.Predicate[? >: Throwable],
      errorConsumer: function.Procedure[? >: Throwable]): javadsl.Source[Out, Mat] =
    new Source(delegate.onErrorContinue(p.test)(errorConsumer.apply))

  /**
   * Transform a failure signal into a Source of elements provided by a factory function.
   * This allows to continue processing with another stream when a failure occurs.
   *
   * Since the underlying failure signal onError arrives out-of-band, it might jump over existing elements.
   * This operator can recover the failure signal, but not the skipped elements, which will be dropped.
   *
   * '''Emits when''' element is available from the upstream or upstream is failed and fallback Source produces an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes or upstream failed with exception and fallback Source completes
   *
   * '''Cancels when''' downstream cancels
   *
   * @param fallback Function which produces a Source to continue the stream
   * @since 1.3.0
   */
  def onErrorResume[T >: Out](
      fallback: function.Function[? >: Throwable, ? <: Graph[? <: SourceShape[? <: T], NotUsed]])
      : javadsl.Source[T, Mat] =
    new Source(delegate.recoverWith {
      case NonFatal(ex) => sourceGraph(fallback(ex))
    })

  /**
   * Transform a failure signal into a stream of elements provided by a factory function.
   * This allows to continue processing with another stream when a failure occurs.
   *
   * Since the underlying failure signal onError arrives out-of-band, it might jump over existing elements.
   * This operator can recover the failure signal, but not the skipped elements, which will be dropped.
   *
   * '''Emits when''' element is available from the upstream or upstream is failed and fallback Source produces an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes or upstream failed with exception and fallback Source completes
   *
   * '''Cancels when''' downstream cancels
   *
   * @param clazz the class object of the failure cause
   * @param fallback Function which produces a Source to continue the stream
   * @since 1.3.0
   */
  def onErrorResume[T >: Out](
      clazz: Class[? <: Throwable],
      fallback: function.Function[? >: Throwable, ? <: Graph[? <: SourceShape[? <: T], NotUsed]])
      : javadsl.Source[T, Mat] =
    new Source(delegate.recoverWith {
      case NonFatal(ex) if clazz.isInstance(ex) => sourceGraph(fallback(ex))
    })

  /**
   * Transform a failure signal into a stream of elements provided by a factory function.
   * This allows to continue processing with another stream when a failure occurs.
   *
   * Since the underlying failure signal onError arrives out-of-band, it might jump over existing elements.
   * This operator can recover the failure signal, but not the skipped elements, which will be dropped.
   *
   * '''Emits when''' element is available from the upstream or upstream is failed and fallback Source produces an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes or upstream failed with exception and fallback Source completes
   *
   * '''Cancels when''' downstream cancels
   *
   * @param predicate Predicate which determines if the exception should be handled
   * @param fallback Function which produces a Source to continue the stream
   * @since 1.3.0
   */
  def onErrorResume[T >: Out](
      predicate: function.Predicate[? >: Throwable],
      fallback: function.Function[? >: Throwable, ? <: Graph[? <: SourceShape[? <: T], NotUsed]])
      : javadsl.Source[T, Mat] =
    new Source(delegate.recoverWith {
      case NonFatal(ex) if predicate.test(ex) => sourceGraph(fallback(ex))
    })

  /**
   * Transform each input element into an `Iterable` of output elements that is
   * then flattened into the output stream.
   *
   * Make sure that the `Iterable` is immutable or at least not modified after
   * being used as an output sequence. Otherwise the stream may fail with
   * `ConcurrentModificationException` or other more subtle errors may occur.
   *
   * The returned `Iterable` MUST NOT contain `null` values,
   * as they are illegal as stream elements - according to the Reactive Streams specification.
   *
   * '''Emits when''' the mapping function returns an element or there are still remaining elements
   * from the previously calculated collection
   *
   * '''Backpressures when''' downstream backpressures or there are still remaining elements from the
   * previously calculated collection
   *
   * '''Completes when''' upstream completes and all remaining elements has been emitted
   *
   * '''Cancels when''' downstream cancels
   */
  def mapConcat[T](f: function.Function[? >: Out, ? <: java.lang.Iterable[? <: T]]): javadsl.Source[T, Mat] =
    new Source(delegate.mapConcat(elem => iterableToScala(f.apply(elem))))

  /**
   * Transform each stream element with the help of a state.
   *
   * The state creation function is invoked once when the stream is materialized and the returned state is passed to
   * the mapping function for mapping the first element. The mapping function returns a mapped element to emit
   * downstream and a state to pass to the next mapping function. The state can be the same for each mapping return,
   * be a new immutable state but it is also safe to use a mutable state. The returned `T` MUST NOT be `null` as it is
   * illegal as stream element - according to the Reactive Streams specification.
   *
   * For stateless variant see [[map]].
   *
   * `onComplete` closes the current state once, whether upstream completes or fails, or downstream cancels.
   * The stage waits for demand to emit any final element from `onComplete` before signaling completion or failure.
   * Downstream cancellation discards any pending final element.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' downstream has demand for a mapped element or an element returned by `onComplete`
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes and any final element has been emitted
   *
   * '''Cancels when''' downstream cancels
   *
   * @tparam S the type of the state, `null` is allowed as a valid state value
   * @tparam T the type of the output elements
   * @param create a function that creates the initial state
   * @param f a function that transforms the upstream element and the state into a pair of next state and output element
   * @param onComplete a function that transforms the ongoing state into an optional output element
   */
  def statefulMap[S, T](
      create: function.Creator[? <: S],
      f: function.Function2[? >: S, ? >: Out, ? <: Pair[? <: S, ? <: T]],
      onComplete: function.Function[? >: S, ? <: Optional[? <: T]]): javadsl.Source[T, Mat] =
    new Source(
      delegate.statefulMap(() => create.create())(
        (s: S, out: Out) => f.apply(s, out).toScala,
        (s: S) => optionalToScala(onComplete.apply(s))))

  /**
   * Transform each stream element with the help of a resource.
   *
   * The stage calls `create` before processing any input. For each element, `f` receives the current resource
   * and must return a non-null element.
   *
   * If `f` throws a non-fatal exception, the default `Stop` fails the stream. `Resume` skips that input and keeps
   * the resource, including any changes made by `f`. `Restart` skips the input, closes the resource and calls
   * `create` again if cleanup succeeds. Neither directive retries the input.
   * With `Stop`, the stage can emit a value returned by `close` before signaling the mapper failure.
   *
   * The stage calls `close` once per successful acquisition, not once per stream. On restart, a value
   * returned by `close` can be emitted before the next mapped result. On upstream completion or failure,
   * the stage waits for demand to emit any such value before terminating. Downstream cancellation discards it.
   *
   * Early completion can be done with combination of the [[takeWhile]] operator.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * You can configure the default dispatcher for this Source by changing the `pekko.stream.materializer.blocking-io-dispatcher` or
   * set it for a given Source by using [[ActorAttributes]].
   *
   * '''Emits when''' `f` or `close` returns an element and downstream is ready to consume it
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   *
   * @tparam R the type of the resource
   * @tparam T the type of the output elements
   * @param create function that creates the resource
   * @param f function that transforms the upstream element and the resource to output element
   * @param close function that closes the current resource and may return an element to emit
   * @since 1.1.0
   */
  def mapWithResource[R, T](
      create: function.Creator[? <: R],
      f: function.Function2[? >: R, ? >: Out, ? <: T],
      close: function.Function[? >: R, ? <: Optional[? <: T]]): javadsl.Source[T, Mat] =
    new Source(
      ResourceMapper[Out, Mat, R, T](delegate)(
        () => create.create(),
        (resource, out) => f(resource, out),
        resource => optionalToScala(close.apply(resource)),
        f))

  /**
   * Transform each stream element with the help of an [[AutoCloseable]] resource and close it when the stream finishes or fails.
   *
   * The stage calls `create` before processing any input. For each element, `f` receives the current resource
   * and must return a non-null element.
   *
   * If `f` throws a non-fatal exception, the default `Stop` fails the stream. `Resume` skips that input and keeps
   * the resource, including any changes made by `f`. `Restart` skips the input, closes the resource and calls
   * `create` again if cleanup succeeds. Neither directive retries the input.
   *
   * The stage calls `AutoCloseable.close()` once per successful acquisition, including when replacing the
   * resource on restart. Closing the resource does not emit an element.
   *
   * Early completion can be done with combination of the [[takeWhile]] operator.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * You can configure the default dispatcher for this Source by changing the `pekko.stream.materializer.blocking-io-dispatcher` or
   * set it for a given Source by using [[ActorAttributes]].
   *
   * '''Emits when''' the mapping function returns an element and downstream is ready to consume it
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   *
   * @tparam R the type of the resource
   * @tparam T the type of the output elements
   * @param create function that creates the resource
   * @param f function that transforms the upstream element and the resource to output element
   * @since 1.1.0
   */
  def mapWithResource[R <: AutoCloseable, T](
      create: function.Creator[? <: R],
      f: function.Function2[? >: R, ? >: Out, ? <: T]): javadsl.Source[T, Mat] =
    mapWithResource(create, f,
      (resource: AutoCloseable) => {
        resource.close()
        Optional.empty()
      })

  /**
   * Transform each input element into zero or more output elements without requiring tuple or collection allocations
   * imposed by the operator API itself.
   *
   * A new [[Gatherer]] is created for each materialization and can keep mutable state in fields or via captured variables.
   * The provided [[GatherCollector]] can emit zero or more output elements for each input element.
   *
   * The collector is only valid while the callback is running. Emitted elements MUST NOT be `null`.
   *
   * The `onComplete` callback is invoked once whenever the stage terminates or restarts: on upstream completion,
   * upstream failure, supervision stop or restart, downstream cancellation, or abrupt stage termination.
   * Elements emitted from `onComplete` are drained before failure, completion, or restart,
   * and are ignored on downstream cancellation and abrupt termination.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' the gatherer emits an element and downstream is ready to consume it
   *
   * '''Backpressures when''' downstream backpressures or output from the previous input is pending
   *
   * '''Completes when''' upstream completes and the gatherer has emitted all pending elements, including `onComplete`
   *
   * '''Cancels when''' downstream cancels
   *
   * @since 2.1.0
   */
  def gather[T](create: function.Creator[? <: javadsl.Gatherer[Out, T]]): javadsl.Source[T, Mat] =
    new Source(delegate.gather(Gatherers.toScala(create)))

  /**
   * Transform each input element into an `Iterable` of output elements that is
   * then flattened into the output stream. The transformation is meant to be stateful,
   * which is enabled by creating the transformation function anew for every materialization —
   * the returned function will typically close over mutable objects to store state between
   * invocations. For the stateless variant see [[#mapConcat]].
   *
   * Make sure that the `Iterable` is immutable or at least not modified after
   * being used as an output sequence. Otherwise the stream may fail with
   * `ConcurrentModificationException` or other more subtle errors may occur.
   *
   * The returned `Iterable` MUST NOT contain `null` values,
   * as they are illegal as stream elements - according to the Reactive Streams specification.
   *
   * This operator doesn't handle upstream's completion signal since the state kept in the closure can be lost.
   * Use [[FlowOps.statefulMap]], or return a [[StatefulMapConcatAccumulator]] instead.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' the mapping function returns an element or there are still remaining elements
   * from the previously calculated collection
   *
   * '''Backpressures when''' downstream backpressures or there are still remaining elements from the
   * previously calculated collection
   *
   * '''Completes when''' upstream completes and all remaining elements has been emitted
   *
   * '''Cancels when''' downstream cancels
   */
  def statefulMapConcat[T](
      f: function.Creator[? <: function.Function[Out, ? <: java.lang.Iterable[? <: T]]]): javadsl.Source[T, Mat] = {
    import scaladsl.StatefulMapConcatAccumulatorFactory._
    // cast drops the wildcards so Scala 3 can resolve `asFactory`; erasure is unchanged
    new Source(delegate.via(new StatefulMapConcat(f.asInstanceOf[function.Creator[function.Function[Out,
      java.lang.Iterable[T]]]].asFactory)))
  }

  /**
   * Transform this stream by applying the given function to each of the elements
   * as they pass through this processing step. The function returns a `CompletionStage` and the
   * value of that future will be emitted downstream. The number of CompletionStages
   * that shall run in parallel is given as the first argument to ``mapAsync``.
   * These CompletionStages may complete in any order, but the elements that
   * are emitted downstream are in the same order as received from upstream.
   *
   * If the function `f` throws an exception or if the `CompletionStage` is completed
   * with failure and the supervision decision is [[pekko.stream.Supervision#stop]]
   * the stream will be completed with failure.
   *
   * If the function `f` throws an exception or if the `CompletionStage` is completed
   * with failure and the supervision decision is [[pekko.stream.Supervision#resume]] or
   * [[pekko.stream.Supervision#restart]] or the `CompletionStage` completed with `null`,
   * the element is dropped and the stream continues.
   *
   * The function `f` is always invoked on the elements in the order they arrive.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' the CompletionStage returned by the provided function finishes for the next element in sequence
   *
   * '''Backpressures when''' the number of CompletionStages reaches the configured parallelism and the downstream
   * backpressures or the first CompletionStage is not completed
   *
   * '''Completes when''' upstream completes and all CompletionStages has been completed and all elements has been emitted
   *
   * '''Cancels when''' downstream cancels
   *
   * @see [[#mapAsyncUnordered]]
   */
  def mapAsync[T](parallelism: Int, f: function.Function[? >: Out, ? <: CompletionStage[? <: T]])
      : javadsl.Source[T, Mat] =
    new Source(delegate.mapAsync(parallelism)(x => stageToScala(f(x))))

  /**
   * Transforms this stream. Works very similarly to [[#mapAsync]] but with an additional
   * partition step before the transform step. The transform function receives the an individual
   * stream entry and the calculated partition value for that entry. The max parallelism of per partition is 1.
   *
   * The function `partitioner` is always invoked on the elements in the order they arrive.
   * The function `f` is always invoked on the elements which in the same partition in the order they arrive.
   *
   * If the function `partitioner` or `f` throws an exception or if the [[CompletionStage]] is completed
   * with failure and the supervision decision is [[pekko.stream.Supervision.Stop]]
   * the stream will be completed with failure, otherwise the stream continues and the current element is dropped.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' the Future returned by the provided function finishes for the next element in sequence
   *
   * '''Backpressures when''' the number of futures reaches the configured parallelism and the downstream
   * backpressures
   *
   * '''Completes when''' upstream completes and all futures have been completed and all elements have been emitted
   *
   * '''Cancels when''' downstream cancels
   *
   * @since 1.1.0
   * @see [[#mapAsync]]
   * @see [[#mapAsyncPartitionedUnordered]]
   */
  def mapAsyncPartitioned[T, P](
      parallelism: Int,
      partitioner: function.Function[? >: Out, ? <: P],
      f: function.Function2[? >: Out, ? >: P, ? <: CompletionStage[? <: T]]): javadsl.Source[T, Mat] =
    new Source(delegate.mapAsyncPartitioned(parallelism)(partitioner(_))((a, b) => stageToScala(f(a, b))))

  /**
   * Transforms this stream. Works very similarly to [[#mapAsyncUnordered]] but with an additional
   * partition step before the transform step. The transform function receives the an individual
   * stream entry and the calculated partition value for that entry.The max parallelism of per partition is 1.
   *
   * The function `partitioner` is always invoked on the elements in the order they arrive.
   * The function `f` is always invoked on the elements which in the same partition in the order they arrive.
   *
   * If the function `partitioner` or `f` throws an exception or if the [[CompletionStage]] is completed
   * with failure and the supervision decision is [[pekko.stream.Supervision.Stop]]
   * the stream will be completed with failure, otherwise the stream continues and the current element is dropped.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' the Future returned by the provided function finishes and downstream available.
   *
   * '''Backpressures when''' the number of futures reaches the configured parallelism and the downstream
   * backpressures
   *
   * '''Completes when''' upstream completes and all futures have been completed and all elements have been emitted
   *
   * '''Cancels when''' downstream cancels
   *
   * @since 1.1.0
   * @see [[#mapAsyncUnordered]]
   * @see [[#mapAsyncPartitioned]]
   */
  def mapAsyncPartitionedUnordered[T, P](
      parallelism: Int,
      partitioner: function.Function[? >: Out, ? <: P],
      f: function.Function2[? >: Out, ? >: P, ? <: CompletionStage[? <: T]]): javadsl.Source[T, Mat] =
    new Source(delegate.mapAsyncPartitionedUnordered(parallelism)(partitioner(_))((a, b) => stageToScala(f(a, b))))

  /**
   * Transform this stream by applying the given function to each of the elements
   * as they pass through this processing step. The function returns a `CompletionStage` and the
   * value of that future will be emitted downstream. The number of CompletionStages
   * that shall run in parallel is given as the first argument to ``mapAsyncUnordered``.
   * Each processed element will be emitted downstream as soon as it is ready, i.e. it is possible
   * that the elements are not emitted downstream in the same order as received from upstream.
   *
   * If the function `f` throws an exception or if the `CompletionStage` is completed
   * with failure and the supervision decision is [[pekko.stream.Supervision#stop]]
   * the stream will be completed with failure.
   *
   * If the function `f` throws an exception or if the `CompletionStage` is completed
   * with failure and the supervision decision is [[pekko.stream.Supervision#resume]] or
   * [[pekko.stream.Supervision#restart]] or the `CompletionStage` completed with `null`,
   * the element is dropped and the stream continues.
   *
   * The function `f` is always invoked on the elements in the order they arrive (even though the result of the CompletionStages
   * returned by `f` might be emitted in a different order).
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' any of the CompletionStages returned by the provided function complete
   *
   * '''Backpressures when''' the number of CompletionStages reaches the configured parallelism and the downstream backpressures
   *
   * '''Completes when''' upstream completes and all CompletionStages has been completed and all elements has been emitted
   *
   * '''Cancels when''' downstream cancels
   *
   * @see [[#mapAsync]]
   */
  def mapAsyncUnordered[T](parallelism: Int, f: function.Function[? >: Out, ? <: CompletionStage[? <: T]])
      : javadsl.Source[T, Mat] =
    new Source(delegate.mapAsyncUnordered(parallelism)(x => stageToScala(f(x))))

  /**
   * Use the `ask` pattern to send a request-reply message to the target `ref` actor.
   * If any of the asks times out it will fail the stream with a [[pekko.pattern.AskTimeoutException]].
   *
   * The `mapTo` class parameter is used to cast the incoming responses to the expected response type.
   *
   * Similar to the plain ask pattern, the target actor is allowed to reply with `org.apache.pekko.util.Status`.
   * An `org.apache.pekko.util.Status#Failure` will cause the operator to fail with the cause carried in the `Failure` message.
   *
   * Defaults to parallelism of 2 messages in flight, since while one ask message may be being worked on, the second one
   * still be in the mailbox, so defaulting to sending the second one a bit earlier than when first ask has replied maintains
   * a slightly healthier throughput.
   *
   * The operator fails with a [[pekko.stream.WatchedActorTerminatedException]] if the target actor is terminated.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' any of the CompletionStages returned by the provided function complete
   *
   * '''Backpressures when''' the number of futures reaches the configured parallelism and the downstream backpressures
   *
   * '''Completes when''' upstream completes and all futures have been completed and all elements have been emitted
   *
   * '''Fails when''' the passed in actor terminates, or a timeout is exceeded in any of the asks performed
   *
   * '''Cancels when''' downstream cancels
   */
  def ask[S](ref: ActorRef, mapTo: Class[S], timeout: Timeout): javadsl.Source[S, Mat] =
    ask(2, ref, mapTo, timeout)

  /**
   * Use the `ask` pattern to send a request-reply message to the target `ref` actor.
   * If any of the asks times out it will fail the stream with a [[pekko.pattern.AskTimeoutException]].
   *
   * The `mapTo` class parameter is used to cast the incoming responses to the expected response type.
   *
   * Similar to the plain ask pattern, the target actor is allowed to reply with `org.apache.pekko.util.Status`.
   * An `org.apache.pekko.util.Status#Failure` will cause the operator to fail with the cause carried in the `Failure` message.
   *
   * Parallelism limits the number of how many asks can be "in flight" at the same time.
   * Please note that the elements emitted by this operator are in-order with regards to the asks being issued
   * (i.e. same behavior as mapAsync).
   *
   * The operator fails with a [[pekko.stream.WatchedActorTerminatedException]] if the target actor is terminated.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' any of the CompletionStages returned by the provided function complete
   *
   * '''Backpressures when''' the number of futures reaches the configured parallelism and the downstream backpressures
   *
   * '''Completes when''' upstream completes and all futures have been completed and all elements have been emitted
   *
   * '''Fails when''' the passed in actor terminates, or a timeout is exceeded in any of the asks performed
   *
   * '''Cancels when''' downstream cancels
   */
  def ask[S](parallelism: Int, ref: ActorRef, mapTo: Class[S], timeout: Timeout): javadsl.Source[S, Mat] =
    new Source(delegate.ask[S](parallelism)(ref)(timeout, ClassTag(mapTo)))

  /**
   * The operator fails with a [[pekko.stream.WatchedActorTerminatedException]] if the target actor is terminated.
   *
   * '''Emits when''' upstream emits
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Fails when''' the watched actor terminates
   *
   * '''Cancels when''' downstream cancels
   */
  def watch(ref: ActorRef): javadsl.Source[Out, Mat] =
    new Source(delegate.watch(ref))

  /**
   * Only pass on those elements that satisfy the given predicate.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' the given predicate returns true for the element
   *
   * '''Backpressures when''' the given predicate returns true for the element and downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def filter(p: function.Predicate[? >: Out]): javadsl.Source[Out, Mat] =
    new Source(delegate.filter(p.test))

  /**
   * Only pass on those elements that NOT satisfy the given predicate.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' the given predicate returns false for the element
   *
   * '''Backpressures when''' the given predicate returns false for the element and downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def filterNot(p: function.Predicate[? >: Out]): javadsl.Source[Out, Mat] =
    new Source(delegate.filterNot(p.test))

  /**
   * Run the given function when the first element is received.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute. On `Supervision.Resume` the
   * first element is dropped and the function is not retried; on `Supervision.Restart` the next
   * element is treated as the first.
   *
   * '''Emits when''' upstream emits an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   *
   * @since 1.3.0
   */
  def doOnFirst(f: function.Procedure[Out]): javadsl.Source[Out, Mat] = new Source(delegate.doOnFirst(f(_)))

  /**
   * Run the given function when the downstream cancels.
   *
   * The first parameter is the cause of the cancellation, and the second parameter indicates whether
   * the downstream was cancelled normally.
   *
   * '''Emits when''' upstream emits an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   *
   * @param f function to be run on cancellation, the first parameter is the cause of the cancellation,
   *          and the second parameter indicates whether the downstream was cancelled normally.
   * @since 1.3.0
   */
  def doOnCancel(f: function.Procedure2[? >: Throwable, java.lang.Boolean]): javadsl.Source[Out, Mat] =
    new Source(delegate.doOnCancel((ex: Throwable, wasCancelledNormally: Boolean) => f(ex, wasCancelledNormally)))

  /**
   * Only pass on those elements that are distinct from the previous element.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' the element is distinct from the previous element
   *
   * '''Backpressures when''' the element is distinct from the previous element and downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   *
   * @since 1.2.0
   */
  def dropRepeated(): javadsl.Source[Out, Mat] =
    new Source(delegate.dropRepeated())

  /**
   * Only pass on those elements that are distinct from the previous element according to the given predicate.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' the element is distinct from the previous element
   *
   * '''Backpressures when''' the element is distinct from the previous element and downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   *
   * @since 1.2.0
   */
  def dropRepeated(p: function.Function2[? >: Out, ? >: Out, Boolean]): javadsl.Source[Out, Mat] =
    new Source(delegate.dropRepeated(p.apply))

  /**
   * Transform this stream by applying the given partial function to each of the elements
   * on which the function is defined as they pass through this processing step.
   * Non-matching elements are filtered out.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' the provided partial function is defined for the element
   *
   * '''Backpressures when''' the partial function is defined for the element and downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def collect[T](pf: PartialFunction[Out, T]): javadsl.Source[T, Mat] =
    new Source(delegate.collect(pf))

  /**
   * Transform this stream by applying the given partial function to the first element
   * on which the function is defined as it pass through this processing step, and cancel the upstream publisher
   * after the first element is emitted.
   *
   * Non-matching elements are filtered out.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' the provided partial function is defined for the first element
   *
   * '''Backpressures when''' the partial function is defined for the element and downstream backpressures
   *
   * '''Completes when''' upstream completes or the first element is emitted
   *
   * '''Cancels when''' downstream cancels
   */
  def collectFirst[T](pf: PartialFunction[Out, T]): javadsl.Source[T, Mat] =
    new Source(delegate.collectFirst(pf))

  /**
   * Transform this stream by applying the given partial function to each of the elements
   * on which the function is defined as they pass through this processing step, and cancel the
   * upstream publisher after the partial function is not applied.
   *
   * The stream will be completed without producing any elements if the partial function is not applied for
   * the first stream element, eg: there is a downstream buffer.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' the provided partial function is defined for the element
   *
   * '''Backpressures when''' the partial function is defined for the element and downstream backpressures
   *
   * '''Completes when''' upstream completes or the partial function is not applied.
   *
   * '''Cancels when''' downstream cancels
   * @since 1.1.0
   */
  def collectWhile[T](pf: PartialFunction[Out, T]): javadsl.Source[T, Mat] =
    new Source(delegate.collectWhile(pf))

  /**
   * Transform this stream by testing the type of each of the elements
   * on which the element is an instance of the provided type as they pass through this processing step.
   * Non-matching elements are filtered out.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' the element is an instance of the provided type
   *
   * '''Backpressures when''' the element is an instance of the provided type and downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def collectType[T](clazz: Class[T]): javadsl.Source[T, Mat] =
    new Source(delegate.collectType[T](ClassTag[T](clazz)))

  /**
   * Chunk up this stream into groups of the given size, with the last group
   * possibly smaller than requested due to end-of-stream.
   *
   * `n` must be positive, otherwise IllegalArgumentException is thrown.
   *
   * '''Emits when''' the group contains `n` elements, or when upstream completes
   * normally with a nonempty partial group.
   *
   * '''Backpressures when''' there is no downstream demand, both before the first group and between groups.
   * A request for one group lets the stage keep pulling to fill that group.
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def grouped(n: Int): javadsl.Source[java.util.List[Out @uncheckedVariance], Mat] =
    new Source(delegate.grouped(n).map(_.asJava))

  /**
   * Chunk up this stream into groups of elements that have a cumulative weight greater than or equal to
   * the `minWeight`, with the last group possibly smaller than requested `minWeight` due to end-of-stream.
   *
   * `minWeight` must be positive, otherwise IllegalArgumentException is thrown.
   * `costFn` must return a non-negative result for all inputs, otherwise the stage will fail
   * with an IllegalArgumentException.
   *
   * '''Emits when''' the cumulative weight reaches or exceeds `minWeight`, or when upstream completes
   * normally with a nonempty partial group.
   *
   * '''Backpressures when''' there is no downstream demand, both before the first group and between groups.
   * A request for one group lets the stage keep pulling to fill that group.
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def groupedWeighted(minWeight: Long, costFn: function.Function[? >: Out, java.lang.Long])
      : javadsl.Source[java.util.List[Out @uncheckedVariance], Mat] =
    new Source(delegate.groupedWeighted(minWeight)(costFn.apply).map(_.asJava))

  /**
   * Partitions this stream into chunks by a delimiter function, which is applied to each incoming element,
   * when the result of the function is not the same as the previous element's result, a chunk is emitted.
   *
   * The `f` function must return a non-null value for all elements, otherwise the stage will fail.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute (applied to the key function).
   * On `Supervision.Resume` the offending element is skipped; on `Supervision.Restart` the current group is dropped.
   *
   * '''Emits when''' the delimiter function returns a different value than the previous element's result
   *
   * '''Backpressures when''' a chunk has been assembled and downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   *
   * @since 1.2.0
   */
  def groupedAdjacentBy[R](
      f: function.Function[? >: Out, ? <: R]): javadsl.Source[java.util.List[Out @uncheckedVariance], Mat] =
    new Source(delegate.groupedAdjacentBy(f.apply).map(_.asJava))

  /**
   * Partitions this stream into chunks by a delimiter function, which is applied to each incoming element,
   * when the result of the function is not the same as the previous element's result, or the accumulated weight exceeds
   * the `maxWeight`, a chunk is emitted.
   *
   * The `f` function must return a non-null value , and the `costFn` must return a non-negative result for all inputs,
   * otherwise the stage will fail.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute (applied to both the key and cost functions). On `Supervision.Resume` the offending element is skipped; on `Supervision.Restart` the current group is dropped.
   *
   * '''Emits when''' the grouping key changes or the configured weight limit requires a split
   * based on the accumulated weight.
   * On normal upstream completion, the final nonempty chunk is emitted when downstream has demand.
   *
   * '''Backpressures when''' a chunk has been assembled and downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   *
   * @since 1.2.0
   */
  def groupedAdjacentByWeighted[R](f: function.Function[? >: Out, ? <: R],
      maxWeight: Long,
      costFn: function.Function[? >: Out, java.lang.Long])
      : javadsl.Source[java.util.List[Out @uncheckedVariance], Mat] =
    new Source(delegate.groupedAdjacentByWeighted(f.apply, maxWeight)(costFn.apply).map(_.asJava))

  /**
   * Ensure stream boundedness by limiting the number of elements from upstream.
   * If the number of incoming elements exceeds max, it will signal
   * upstream failure `StreamLimitReachedException` downstream.
   *
   * Due to input buffering some elements may have been
   * requested from upstream publishers that will then not be processed downstream
   * of this step.
   *
   * '''Emits when''' upstream emits and the number of emitted elements has not reached max
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes and the number of emitted elements has not reached max
   *
   * '''Errors when''' the total number of incoming elements exceeds max
   *
   * '''Cancels when''' downstream cancels
   *
   * See also [[Flow.take]], [[Flow.takeWithin]], [[Flow.takeWhile]]
   */
  def limit(n: Int): javadsl.Source[Out, Mat] = new Source(delegate.limit(n))

  /**
   * Use `costFn` to assign a cost to each element. The total cost may reach `n`.
   * A zero-cost element can still pass after the total reaches `n`.
   * If the next element would put the total over `n`, the stream fails with
   * `StreamLimitReachedException` instead of emitting that element.
   *
   * Due to input buffering some elements may have been
   * requested from upstream publishers that will then not be processed downstream
   * of this step.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' upstream emits and the total cost including that element is at most `n`
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes normally, even if the total cost equals `n`
   *
   * '''Errors when''' the accumulated cost exceeds `n`
   *
   * '''Cancels when''' downstream cancels
   *
   * See also [[Flow.take]], [[Flow.takeWithin]], [[Flow.takeWhile]]
   */
  def limitWeighted(n: Long, costFn: function.Function[? >: Out, java.lang.Long]): javadsl.Source[Out, Mat] =
    new Source(delegate.limitWeighted(n)(costFn.apply))

  /**
   * Apply a sliding window over the stream and return the windows as groups of elements, with the last group
   * possibly smaller than requested due to end-of-stream.
   *
   * `n` must be positive, otherwise IllegalArgumentException is thrown.
   * `step` must be positive, otherwise IllegalArgumentException is thrown.
   *
   * '''Emits when''' enough elements have been collected within the window or upstream completed
   *
   * '''Backpressures when''' a window has been assembled and downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def sliding(n: Int, step: Int): javadsl.Source[java.util.List[Out @uncheckedVariance], Mat] =
    new Source(delegate.sliding(n, step).map(_.asJava))

  /**
   * Similar to `fold` but is not a terminal operation,
   * emits its current value which starts at `zero` and then
   * applies the current and next value to the given function `f`,
   * emitting the next current value.
   *
   * If the function `f` throws an exception and the supervision decision is
   * [[pekko.stream.Supervision#restart]] current value starts at `zero` again
   * the stream will continue.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * Note that the `zero` value must be immutable.
   *
   * '''Emits when''' the function scanning the element returns a new element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def scan[T](zero: T, f: function.Function2[? >: T, ? >: Out, ? <: T]): javadsl.Source[T, Mat] =
    new Source(delegate.scan(zero)(f.apply))

  /**
   * Like `scan`, this operator emits `zero` on first demand, even if the
   * input completes normally without an element. For each input element,
   * `f` takes the current value and the element and returns a `CompletionStage`.
   * The operator emits the resolved value and uses it as the next accumulator.
   *
   * If the function `f` throws an exception and the supervision decision is
   * [[pekko.stream.Supervision.Restart]] current value starts at `zero` again
   * the stream will continue.
   *
   * If the function `f` throws an exception and the supervision decision is
   * [[pekko.stream.Supervision.Resume]] current value starts at the previous
   * current value, or zero when it doesn't have one, and the stream will continue.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * Note that the `zero` value must be immutable.
   *
   * '''Emits when''' downstream first requests an element (`zero`), then when each `CompletionStage` completes successfully
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream has completed and the operator has emitted `zero` and any pending result
   *
   * '''Cancels when''' downstream cancels
   *
   * See also [[FlowOps#scan]]
   */
  def scanAsync[T](zero: T, f: function.Function2[? >: T, ? >: Out, ? <: CompletionStage[? <: T]])
      : javadsl.Source[T, Mat] =
    new Source(delegate.scanAsync(zero) { (out, in) =>
      stageToScala(f(out, in))
    })

  /**
   * Similar to `scan` but only emits its result when the upstream completes,
   * after which it also completes. Applies the given function `f` towards its current and next value,
   * yielding the next current value.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * If the function `f` throws an exception and the supervision decision is
   * [[pekko.stream.Supervision#restart]] current value starts at `zero` again
   * the stream will continue.
   *
   * Note that the `zero` value must be immutable.
   *
   * '''Emits when''' upstream completes
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def fold[T](zero: T, f: function.Function2[? >: T, ? >: Out, ? <: T]): javadsl.Source[T, Mat] =
    new Source(delegate.fold(zero)(f.apply))

  /**
   * Similar to `scan` but only emits its result when the upstream completes or the predicate `p` returns `false`.
   * after which it also completes. Applies the given function towards its current and next value,
   * yielding the next current value.
   *
   * If the function `f` throws an exception and the supervision decision is
   * [[pekko.stream.Supervision.Restart]] current value starts at `zero` again
   * the stream will continue.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * Note that the `zero` value must be immutable.
   *
   * '''Emits when''' upstream completes or the predicate `p` returns `false`
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   *
   * See also [[FlowOps.fold]]
   */
  def foldWhile[T](zero: T, p: function.Predicate[? >: T], f: function.Function2[? >: T, ? >: Out, ? <: T])
      : javadsl.Source[T, Mat] =
    new Source(delegate.foldWhile(zero)(p.test)(f.apply))

  /**
   * Similar to `fold` but with an asynchronous function.
   * Applies the given function towards its current and next value,
   * yielding the next current value.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * If the function `f` returns a failure and the supervision decision is
   * [[pekko.stream.Supervision.Restart]] current value starts at `zero` again
   * the stream will continue.
   *
   * Note that the `zero` value must be immutable.
   *
   * '''Emits when''' upstream completes
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def foldAsync[T](zero: T, f: function.Function2[? >: T, ? >: Out, ? <: CompletionStage[? <: T]])
      : javadsl.Source[T, Mat] =
    new Source(delegate.foldAsync(zero) { (out, in) =>
      stageToScala(f(out, in))
    })

  /**
   * Similar to `fold` but uses first element as zero element.
   * Applies the given function towards its current and next value,
   * yielding the next current value.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' upstream completes
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def reduce(f: function.Function2[? >: Out, ? >: Out, ? <: Out @uncheckedVariance]): javadsl.Source[Out, Mat] =
    new Source(delegate.reduce(f.apply))

  /**
   * Intersperses stream with provided element, similar to how [[scala.collection.immutable.List.mkString]]
   * injects a separator between a List's elements.
   *
   * Additionally can inject start and end marker elements to stream.
   *
   * Examples:
   *
   * {{{
   * Source<Integer, ?> nums = Source.from(List.of(0, 1, 2, 3));
   * nums.intersperse(",");            //   1 , 2 , 3
   * nums.intersperse("[", ",", "]");  // [ 1 , 2 , 3 ]
   * }}}
   *
   * In case you want to only prepend or only append an element (yet still use the `intercept` feature
   * to inject a separator between elements, you may want to use the following pattern instead of the 3-argument
   * version of intersperse (See [[Source.concat]] for semantics details):
   *
   * {{{
   * Source.single(">> ").concat(list.intersperse(","))
   * list.intersperse(",").concat(Source.single("END"))
   * }}}
   * '''Emits when''' upstream emits (or before with the `start` element if provided)
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def intersperse(start: Out, inject: Out, end: Out): javadsl.Source[Out, Mat] =
    new Source(delegate.intersperse(start, inject, end))

  /**
   * Intersperses stream with provided element, similar to how [[scala.collection.immutable.List.mkString]]
   * injects a separator between a List's elements.
   *
   * Additionally can inject start and end marker elements to stream.
   *
   * Examples:
   *
   * {{{
   * Source<Integer, ?> nums = Source.from(List.of(0, 1, 2, 3));
   * nums.intersperse(",");            //   1 , 2 , 3
   * nums.intersperse("[", ",", "]");  // [ 1 , 2 , 3 ]
   * }}}
   *
   * '''Emits when''' upstream emits (or before with the `start` element if provided)
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def intersperse(inject: Out): javadsl.Source[Out, Mat] =
    new Source(delegate.intersperse(inject))

  /**
   * Chunk up this stream into groups of elements received within a time window,
   * or limited by the given number of elements, whatever happens first.
   * Empty groups will not be emitted if no elements are received from upstream.
   * The last group before end-of-stream will contain the buffered elements
   * since the previously emitted group.
   *
   * '''Emits when''' the configured time elapses since the last group has been emitted or `n` elements is buffered
   *
   * '''Backpressures when''' downstream backpressures, and there are `n+1` buffered elements
   *
   * '''Completes when''' upstream completes (emits last group)
   *
   * '''Cancels when''' downstream completes
   *
   * `maxNumber` must be positive, and `duration` must be greater than 0 seconds, otherwise
   * IllegalArgumentException is thrown.
   */
  def groupedWithin(
      maxNumber: Int,
      duration: java.time.Duration): javadsl.Source[java.util.List[Out @uncheckedVariance], Mat] =
    new Source(delegate.groupedWithin(maxNumber, duration.toScala).map(_.asJava)) // TODO optimize to one step

  /**
   * Chunk up this stream into groups of elements received within a time window,
   * or limited by the weight of the elements, whatever happens first.
   * Empty groups will not be emitted if no elements are received from upstream.
   * The last group before end-of-stream will contain the buffered elements
   * since the previously emitted group.
   *
   * For example, with `maxWeight = 10`, an element of weight 11 forms a group of its own.
   * If a group is already open, the operator emits it first. Each group requires downstream demand.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute. On `Supervision.Resume` the
   * offending element is skipped and the current group is kept; on `Supervision.Restart` the current
   * group is dropped.
   *
   * '''Emits when''' the configured time elapses since the last group has been emitted or weight limit reached
   *
   * '''Backpressures when''' downstream backpressures, and buffered group (+ pending element) weighs more than `maxWeight`
   *
   * '''Completes when''' upstream completes (emits last group)
   *
   * '''Cancels when''' downstream completes
   *
   * `maxWeight` must be positive, and `duration` must be greater than 0 seconds, otherwise
   * IllegalArgumentException is thrown.
   */
  def groupedWeightedWithin(
      maxWeight: Long,
      costFn: function.Function[? >: Out, java.lang.Long],
      duration: java.time.Duration): javadsl.Source[java.util.List[Out @uncheckedVariance], Mat] =
    new Source(delegate.groupedWeightedWithin(maxWeight, duration.toScala)(costFn.apply).map(_.asJava))

  /**
   * Chunk up this stream into groups of elements received within a time window,
   * or limited by the weight and number of the elements, whatever happens first.
   * Empty groups will not be emitted if no elements are received from upstream.
   * The last group before end-of-stream will contain the buffered elements
   * since the previously emitted group.
   *
   * For example, with `maxWeight = 10`, an element of weight 11 forms a group of its own.
   * If a group is already open, the operator emits it first. Each group requires downstream demand.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute. On `Supervision.Resume` the
   * offending element is skipped and the current group is kept; on `Supervision.Restart` the current
   * group is dropped.
   *
   * '''Emits when''' the configured time elapses since the last group has been emitted or weight limit reached
   *
   * '''Backpressures when''' downstream backpressures, and buffered group (+ pending element) weighs more than
   * `maxWeight` or has more than `maxNumber` elements
   *
   * '''Completes when''' upstream completes (emits last group)
   *
   * '''Cancels when''' downstream completes
   *
   * `maxWeight` must be positive, `maxNumber` must be positive, and `duration` must be greater than 0 seconds,
   * otherwise IllegalArgumentException is thrown.
   */
  def groupedWeightedWithin(
      maxWeight: Long,
      maxNumber: Int,
      costFn: function.Function[? >: Out, java.lang.Long],
      duration: java.time.Duration): javadsl.Source[java.util.List[Out @uncheckedVariance], Mat] =
    new Source(delegate.groupedWeightedWithin(maxWeight, maxNumber, duration.toScala)(costFn.apply).map(_.asJava))

  /**
   * Shifts elements emission in time by a specified amount. It allows to store elements
   * in internal buffer while waiting for next element to be emitted. Depending on the defined
   * [[pekko.stream.DelayOverflowStrategy]] it might drop elements or backpressure the upstream if
   * there is no space available in the buffer.
   *
   * Delay precision is 10ms to avoid unnecessary timer scheduling cycles
   *
   * Internal buffer has default capacity 16. You can set buffer size by calling `withAttributes(inputBuffer)`
   *
   * '''Emits when''' there is a pending element in the buffer and configured time for this element elapsed
   *  * EmitEarly - strategy do not wait to emit element if buffer is full
   *
   * '''Backpressures when''' depending on OverflowStrategy
   *  * Backpressure - backpressures when buffer is full
   *  * DropHead, DropTail, DropBuffer - never backpressures
   *  * Fail - fails the stream if buffer gets full
   *
   * '''Completes when''' upstream completes and buffered elements has been drained
   *
   * '''Cancels when''' downstream cancels
   *
   * @param of time to shift all messages
   * @param strategy Strategy that is used when incoming elements cannot fit inside the buffer
   */
  def delay(of: java.time.Duration, strategy: DelayOverflowStrategy): Source[Out, Mat] =
    new Source(delegate.delay(of.toScala, strategy))

  /**
   * Shifts elements emission in time by an amount individually determined through delay strategy a specified amount.
   * It allows to store elements in internal buffer while waiting for next element to be emitted. Depending on the defined
   * [[pekko.stream.DelayOverflowStrategy]] it might drop elements or backpressure the upstream if
   * there is no space available in the buffer.
   *
   * It determines delay for each ongoing element invoking `DelayStrategy.nextDelay(elem: T): FiniteDuration`.
   *
   * Note that elements are not re-ordered: if an element is given a delay much shorter than its predecessor,
   * it will still have to wait for the preceding element before being emitted.
   * It is also important to notice that [[DelayStrategy]] can be stateful.
   *
   * Delay precision is 10ms to avoid unnecessary timer scheduling cycles.
   *
   * Internal buffer has default capacity 16. You can set buffer size by calling `addAttributes(inputBuffer)`
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute. On `Supervision.Resume` the
   * offending element is dropped; on `Supervision.Restart` the delay strategy is recreated from the
   * supplier (already-buffered elements keep their delays).
   *
   * '''Emits when''' there is a pending element in the buffer and configured time for this element elapsed
   *  * EmitEarly - strategy do not wait to emit element if buffer is full
   *
   * '''Backpressures when''' depending on OverflowStrategy
   *  * Backpressure - backpressures when buffer is full
   *  * DropHead, DropTail, DropBuffer - never backpressures
   *  * Fail - fails the stream if buffer gets full
   *
   * '''Completes when''' upstream completes and buffered elements have been drained
   *
   * '''Cancels when''' downstream cancels
   *
   * @param delayStrategyCreator creates new [[DelayStrategy]] object for each materialization
   * @param overFlowStrategy Strategy that is used when incoming elements cannot fit inside the buffer
   */
  def delayWith(
      delayStrategyCreator: function.Creator[? <: DelayStrategy[Out]],
      overFlowStrategy: DelayOverflowStrategy): Source[Out, Mat] =
    new Source(delegate.delayWith(() => DelayStrategy.asScala(delayStrategyCreator.create()), overFlowStrategy))

  /**
   * Discard the given number of elements at the beginning of the stream.
   * No elements will be dropped if `n` is zero or negative.
   *
   * '''Emits when''' the specified number of elements has been dropped already
   *
   * '''Backpressures when''' the specified number of elements has been dropped and downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def drop(n: Long): javadsl.Source[Out, Mat] =
    new Source(delegate.drop(n))

  /**
   * Discard the elements received within the given duration at beginning of the stream.
   *
   * '''Emits when''' the specified time elapsed and a new upstream element arrives
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def dropWithin(duration: java.time.Duration): javadsl.Source[Out, Mat] =
    new Source(delegate.dropWithin(duration.toScala))

  /**
   * Emit elements while `p` returns `true`. When `p` first returns `false`, emit that element
   * only if `inclusive` is `true`, then complete without waiting for another element.
   * This also applies to the first element.
   *
   * Input buffering may have requested more elements than this stage processes.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' `p` returns `true`, or when it first returns `false` and `inclusive` is `true`
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' `p` first returns `false` or upstream completes
   *
   * '''Cancels when''' `p` first returns `false` or downstream cancels
   *
   * See also [[Source.limit]], [[Source.limitWeighted]]
   */
  def takeWhile(p: function.Predicate[? >: Out], inclusive: Boolean): javadsl.Source[Out, Mat] =
    new Source(delegate.takeWhile(p.test, inclusive))

  /**
   * Emit elements while `p` returns `true`. Complete without emitting the first element for which
   * `p` returns `false`. If this is the first element, the result is empty.
   *
   * Input buffering may have requested more elements than this stage processes.
   *
   * '''Emits when''' `p` returns `true`
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' `p` first returns `false` or upstream completes
   *
   * '''Cancels when''' `p` first returns `false` or downstream cancels
   *
   * See also [[Source.limit]], [[Source.limitWeighted]]
   */
  def takeWhile(p: function.Predicate[? >: Out]): javadsl.Source[Out, Mat] = new Source(delegate.takeWhile(p.test))

  /**
   * Emit elements up to and including the first element for which `p` returns `true`, then complete.
   * If the first element matches, emit just that element.
   *
   * Input buffering may have requested more elements than this stage processes.
   *
   * '''Emits when''' `p` returns `false` or first returns `true`
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' `p` first returns `true` or upstream completes
   *
   * '''Cancels when''' `p` first returns `true` or downstream cancels
   *
   * See also [[Source.limit]], [[Source.limitWeighted]], [[Source.takeWhile]]
   * @since 1.2.0
   */
  def takeUntil(p: function.Predicate[? >: Out]): javadsl.Source[Out, Mat] = new Source(delegate.takeUntil(p.test))

  /**
   * Discard elements at the beginning of the stream while predicate is true.
   * No elements will be dropped after predicate first time returned false.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' predicate returned false and for all following stream elements
   *
   * '''Backpressures when''' predicate returned false and downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   *
   * @param p predicate is evaluated for each new element until first time returns false
   */
  def dropWhile(p: function.Predicate[? >: Out]): javadsl.Source[Out, Mat] = new Source(delegate.dropWhile(p.test))

  /**
   * Terminate processing (and cancel the upstream publisher) after the given
   * number of elements. Due to input buffering some elements may have been
   * requested from upstream publishers that will then not be processed downstream
   * of this step.
   *
   * The stream will be completed without producing any elements if `n` is zero
   * or negative.
   *
   * '''Emits when''' the specified number of elements to take has not yet been reached
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' the defined number of elements has been taken or upstream completes
   *
   * '''Cancels when''' the defined number of elements has been taken or downstream cancels
   */
  def take(n: Long): javadsl.Source[Out, Mat] =
    new Source(delegate.take(n))

  /**
   * Terminate processing (and cancel the upstream publisher) after the given
   * duration. Due to input buffering some elements may have been
   * requested from upstream publishers that will then not be processed downstream
   * of this step.
   *
   * Note that this can be combined with [[#take]] to limit the number of elements
   * within the duration.
   *
   * '''Emits when''' an upstream element arrives
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes or timer fires
   *
   * '''Cancels when''' downstream cancels or timer fires
   */
  def takeWithin(duration: java.time.Duration): javadsl.Source[Out, Mat] =
    new Source(delegate.takeWithin(duration.toScala))

  /**
   * Allows a faster upstream to progress independently of a slower subscriber by conflating elements into a summary
   * until the subscriber is ready to accept them. For example a conflate step might average incoming numbers if the
   * upstream publisher is faster.
   *
   * This version of conflate allows to derive a seed from the first element and change the aggregated type to be
   * different than the input type. See [[Flow.conflate]] for a simpler version that does not change types.
   *
   * This element only rolls up elements if the upstream is faster, but if the downstream is faster it will not
   * duplicate elements.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' downstream stops backpressuring and there is a conflated element available
   *
   * '''Backpressures when''' never
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   *
   * see also [[Source.conflate]]  [[Source.batch]] [[Source.batchWeighted]]
   *
   * @param seed Provides the first state for a conflated value using the first unconsumed element as a start
   * @param aggregate Takes the currently aggregated value and the current pending element to produce a new aggregate
   */
  def conflateWithSeed[S](
      seed: function.Function[? >: Out, ? <: S],
      aggregate: function.Function2[? >: S, ? >: Out, ? <: S]): javadsl.Source[S, Mat] =
    new Source(delegate.conflateWithSeed(seed.apply)(aggregate.apply))

  /**
   * Allows a faster upstream to progress independently of a slower subscriber by conflating elements into a summary
   * until the subscriber is ready to accept them. For example a conflate step might average incoming numbers if the
   * upstream publisher is faster.
   * This version of conflate does not change the output type of the stream. See [[Source.conflateWithSeed]] for a
   * more flexible version that can take a seed function and transform elements while rolling up.
   *
   * This element only rolls up elements if the upstream is faster, but if the downstream is faster it will not
   * duplicate elements.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' downstream stops backpressuring and there is a conflated element available
   *
   * '''Backpressures when''' never
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   *
   * see also [[Source.conflateWithSeed]]  [[Source.batch]] [[Source.batchWeighted]]
   *
   * @param aggregate Takes the currently aggregated value and the current pending element to produce a new aggregate
   */
  def conflate(aggregate: function.Function2[? >: Out, ? >: Out, ? <: Out]): javadsl.Source[Out, Mat] =
    new Source(delegate.conflate(aggregate.apply))

  /**
   * Allows a faster upstream to progress independently of a slower subscriber by aggregating elements into batches
   * until the subscriber is ready to accept them. For example a batch step might store received elements in
   * an array up to the allowed max limit if the upstream publisher is faster.
   *
   * This element only rolls up elements if the upstream is faster, but if the downstream is faster it will not
   * duplicate elements.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' downstream stops backpressuring and there is an aggregated element available
   *
   * '''Backpressures when''' there are `max` batched elements and 1 pending element and downstream backpressures
   *
   * '''Completes when''' upstream completes and there is no batched/pending element waiting
   *
   * '''Cancels when''' downstream cancels
   *
   * See also [[Source.conflate]], [[Source.batchWeighted]]
   *
   * @param max maximum number of elements to batch before backpressuring upstream (must be positive non-zero)
   * @param seed Provides the first state for a batched value using the first unconsumed element as a start
   * @param aggregate Takes the currently batched value and the current pending element to produce a new aggregate
   */
  def batch[S](
      max: Long,
      seed: function.Function[? >: Out, ? <: S],
      aggregate: function.Function2[? >: S, ? >: Out, ? <: S]): javadsl.Source[S, Mat] =
    new Source(delegate.batch(max, seed.apply)(aggregate.apply))

  /**
   * Allows a faster upstream to progress independently of a slower subscriber by aggregating elements into batches
   * until the subscriber is ready to accept them. For example a batch step might concatenate `ByteString`
   * elements up to the allowed max limit if the upstream publisher is faster.
   *
   * This element only rolls up elements if the upstream is faster, but if the downstream is faster it will not
   * duplicate elements.
   *
   * Batching will apply for all elements, even if a single element cost is greater than the total allowed limit.
   * In this case, previous batched elements will be emitted, then the "heavy" element will be emitted (after
   * being applied with the `seed` function) without batching further elements with it, and then the rest of the
   * incoming elements are batched.
   *
   * '''Emits when''' downstream stops backpressuring and there is a batched element available
   *
   * '''Backpressures when''' there are `max` weighted batched elements + 1 pending element and downstream backpressures
   *
   * '''Completes when''' upstream completes and there is no batched/pending element waiting
   *
   * '''Cancels when''' downstream cancels
   *
   * See also [[Source.conflate]], [[Source.batch]]
   *
   * @param max maximum weight of elements to batch before backpressuring upstream (must be positive non-zero)
   * @param costFn a function to compute a single element weight
   * @param seed Provides the first state for a batched value using the first unconsumed element as a start
   * @param aggregate Takes the currently batched value and the current pending element to produce a new batch
   */
  def batchWeighted[S](
      max: Long,
      costFn: function.Function[? >: Out, java.lang.Long],
      seed: function.Function[? >: Out, ? <: S],
      aggregate: function.Function2[? >: S, ? >: Out, ? <: S]): javadsl.Source[S, Mat] =
    new Source(delegate.batchWeighted(max, costFn.apply, seed.apply)(aggregate.apply))

  /**
   * Allows a faster downstream to progress independently of a slower publisher by extrapolating elements from an older
   * element until new element comes from the upstream. For example an expand step might repeat the last element for
   * the subscriber until it receives an update from upstream.
   *
   * Under normal operation all upstream elements go through at least one extrapolation step.
   * If supervision drops a failed element, that element is not emitted.
   * If the upstream is actually faster than the downstream it will be backpressured by the downstream subscriber.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * If the `expander` function or the iterator it produces throws during evaluation (`hasNext`/`next`) and the
   * supervision decision is [[pekko.stream.Supervision#stop]] the stream fails. If the supervision decision is
   * [[pekko.stream.Supervision#resume]] the failed element is dropped and the stream continues, keeping current
   * extrapolation state when available. If the supervision decision is [[pekko.stream.Supervision#restart]] the
   * failed element is dropped and the current extrapolation state is reset. Note that iterator-evaluation failures
   * necessarily discard the current iterator under both `resume` and `restart`, because a corrupt iterator cannot
   * be reused.
   *
   * See also [[#extrapolate]] for a version that always preserves the original element and allows for an initial "startup" element.
   *
   * '''Emits when''' downstream stops backpressuring
   *
   * '''Backpressures when''' downstream backpressures or iterator runs empty
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   *
   * @param expander       Takes the current extrapolation state to produce an output element and the next extrapolation
   *                       state.
   * @see [[#extrapolate]]
   */
  def expand[U](expander: function.Function[? >: Out, ? <: java.util.Iterator[U]]): javadsl.Source[U, Mat] =
    new Source(delegate.expand(in => expander(in).asScala))

  /**
   * Allows a faster downstream to progress independent of a slower upstream.
   *
   * This is achieved by introducing "extrapolated" elements - based on those from upstream - whenever downstream
   * signals demand.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * If the `extrapolator` function or the iterator it produces throws during evaluation (`hasNext`/`next`) and the
   * supervision decision is [[pekko.stream.Supervision#stop]] the stream fails. If the supervision decision is
   * [[pekko.stream.Supervision#resume]] the failed element is dropped and any previously active extrapolation is
   * retained. If the supervision decision is [[pekko.stream.Supervision#restart]] the failed element is dropped and
   * the current extrapolation state is reset. For iterator-evaluation failures, `resume` and `restart` both discard
   * the corrupt iterator because it cannot be reused.
   *
   * See also [[#expand]] for a version that can overwrite the original element.
   *
   * '''Emits when''' downstream stops backpressuring, AND EITHER upstream emits OR initial element is present OR
   * `extrapolate` is non-empty and applicable
   *
   * '''Backpressures when''' downstream backpressures or current `extrapolate` runs empty
   *
   * <strong>Completes when</strong> upstream completes normally and any pending original element has been emitted.
   * The operator does not drain the remaining extrapolated elements.
   *
   * '''Cancels when''' downstream cancels
   *
   * @param extrapolator Takes the current upstream element and provides a sequence of "extrapolated" elements based
   *                    on the original, to be emitted in case downstream signals demand.
   * @see [[#expand]]
   */
  def extrapolate(
      extrapolator: function.Function[? >: Out @uncheckedVariance, ? <: java.util.Iterator[Out @uncheckedVariance]])
      : Source[Out, Mat] =
    new Source(delegate.extrapolate(in => extrapolator(in).asScala))

  /**
   * Allows a faster downstream to progress independent of a slower upstream.
   *
   * This is achieved by introducing "extrapolated" elements - based on those from upstream - whenever downstream
   * signals demand.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * If the `extrapolator` function or the iterator it produces throws during evaluation (`hasNext`/`next`) and the
   * supervision decision is [[pekko.stream.Supervision#stop]] the stream fails. If the supervision decision is
   * [[pekko.stream.Supervision#resume]] the failed element is dropped and any previously active extrapolation is
   * retained. If the supervision decision is [[pekko.stream.Supervision#restart]] the failed element is dropped and
   * the current extrapolation state is reset. For iterator-evaluation failures, `resume` and `restart` both discard
   * the corrupt iterator because it cannot be reused.
   *
   * See also [[#expand]] for a version that can overwrite the original element.
   *
   * '''Emits when''' downstream stops backpressuring, AND EITHER upstream emits OR initial element is present OR
   * `extrapolate` is non-empty and applicable
   *
   * '''Backpressures when''' downstream backpressures or current `extrapolate` runs empty
   *
   * <strong>Completes when</strong> upstream completes normally and any pending original element has been emitted.
   * The operator does not drain the remaining extrapolated elements.
   *
   * '''Cancels when''' downstream cancels
   *
   * @param extrapolator takes the current upstream element and provides a sequence of "extrapolated" elements based
   *                     on the original, to be emitted in case downstream signals demand.
   * @param initial      the initial element to be emitted, in case upstream is able to stall the entire stream.
   * @see [[#expand]]
   */
  def extrapolate(
      extrapolator: function.Function[? >: Out @uncheckedVariance, ? <: java.util.Iterator[Out @uncheckedVariance]],
      initial: Out @uncheckedVariance): Source[Out, Mat] =
    new Source(delegate.extrapolate(in => extrapolator(in).asScala, Some(initial)))

  /**
   * Adds a fixed size buffer in the flow that allows to store elements from a faster upstream until it becomes full.
   * Depending on the defined [[pekko.stream.OverflowStrategy]] it might drop elements or backpressure the upstream if
   * there is no space available
   *
   * '''Emits when''' downstream stops backpressuring and there is a pending element in the buffer
   *
   * '''Backpressures when''' downstream backpressures or depending on OverflowStrategy:
   *  <ul>
   *    <li>Backpressure - backpressures when buffer is full</li>
   *    <li>DropHead, DropTail, DropBuffer - never backpressures</li>
   *    <li>Fail - fails the stream if buffer gets full</li>
   *  </ul>
   *
   * '''Completes when''' upstream completes and buffered elements has been drained
   *
   * '''Cancels when''' downstream cancels
   *
   * @param size The size of the buffer in element count
   * @param overflowStrategy Strategy that is used when incoming elements cannot fit inside the buffer
   */
  def buffer(size: Int, overflowStrategy: OverflowStrategy): javadsl.Source[Out, Mat] =
    new Source(delegate.buffer(size, overflowStrategy))

  /**
   * Emits one pair: a prefix of up to `n` elements
   * and a source for the remaining elements.
   * If upstream completes early, the pair contains the available prefix and an empty tail.
   * If `n` is zero or negative, the prefix is empty and the tail contains the entire input.
   *
   * An upstream failure before the pair is emitted fails the output of this operator. A later upstream
   * failure is signalled on the still-open tail instead.
   *
   * Materialize a live tail promptly, even if only to cancel it. The subscription timeout
   * (`pekko.stream.materializer.subscription-timeout.timeout`, default `5s`) is not a deadline for
   * consuming the tail. Observe the tail consumer's result to check whether processing succeeded.
   *
   * '''Emits when''' there is demand and either the prefix is ready or upstream has completed normally
   *
   * '''Backpressures when''' downstream has not requested the pair or the live tail backpressures
   *
   * '''Completes when''' the pair has been emitted, without waiting for the tail to be consumed
   *
   * '''Cancels when''' downstream cancels before the pair is emitted, the live tail is cancelled,
   * or an unmaterialized tail times out in `cancel` mode (the default)
   */
  def prefixAndTail(n: Int): javadsl.Source[
    Pair[java.util.List[Out @uncheckedVariance], javadsl.Source[Out @uncheckedVariance, NotUsed]], Mat] =
    new Source(delegate.prefixAndTail(n).map { case (taken, tail) => Pair(taken.asJava, tail.asJava) })

  /**
   * Collects up to `n` elements and passes this prefix to `f` to select a nested flow. Only the remaining
   * elements are sent to that flow. If upstream completes normally before emitting `n` elements,
   * `f` receives the shorter prefix. The selected flow then sees completed input and can still emit elements.
   *
   * <strong>Emits when</strong> the nested flow emits and downstream has demand.
   *
   * <strong>Backpressures when</strong> the nested flow's input backpressures. For positive `n` on a live upstream,
   * downstream demand normally starts prefix collection. The operator can collect the whole prefix
   * without another downstream request. After materialization, the nested flow's input drives further pulls.
   * A flow with independent input and output can keep consuming input after its output completes.
   *
   * <strong>Completes when</strong> the nested flow's output completes.
   *
   * <strong>Cancels when</strong> the nested flow cancels its input. If downstream cancellation reaches this operator
   * before the nested flow materializes, the default `EagerCancellation` policy cancels without calling `f`.
   * The opt-in `PropagateToNested` policy, available through
   * `Attributes.nestedMaterializationCancellationPolicyPropagateToNested()`, lets the operator continue
   * collecting the prefix. If the nested flow materializes, the operator cancels its output with the original cause.
   *
   * @param n the maximum number of elements to collect for the prefix
   * @param f selects the nested flow from the prefix
   */
  def flatMapPrefix[Out2, Mat2](
      n: Int,
      f: function.Function[? >: java.util.List[Out], ? <: javadsl.Flow[Out, Out2, Mat2]]): javadsl.Source[Out2, Mat] = {
    val newDelegate = delegate.flatMapPrefix(n)(seq => f(seq.asJava).asScala)
    new javadsl.Source(newDelegate)
  }

  /**
   * Like [[#flatMapPrefix]], but `matF` combines the original materialized value with a `CompletionStage`
   * for the nested flow's materialized value. This stage reports materialization, not stream completion.
   * If upstream fails or downstream cancels under the default `EagerCancellation` policy before the nested
   * flow materializes, the `CompletionStage` fails with a `NeverMaterializedException`.
   */
  def flatMapPrefixMat[Out2, Mat2, Mat3](
      n: Int,
      f: function.Function[? >: java.util.List[Out], ? <: javadsl.Flow[Out, Out2, Mat2]],
      matF: function.Function2[? >: Mat, ? >: CompletionStage[Mat2], ? <: Mat3]): javadsl.Source[Out2, Mat3] = {
    val newDelegate = delegate.flatMapPrefixMat(n)(seq => f(seq.asJava).asScala) { (m1, fm2) =>
      matF(m1, fm2.asJava)
    }
    new javadsl.Source(newDelegate)
  }

  /**
   * This operation demultiplexes the incoming stream into separate output
   * streams, one for each element key. The key is computed for each element
   * using the given function. A new key opens a substream if there is room.
   * Elements for an active key go to its existing substream even at the limit.
   *
   * WARNING: If `allowClosedSubstreamRecreation` is set to `false` (default behavior) the operator
   * keeps track of all keys of streams that have already been closed. If you expect an infinite
   * number of keys this can cause memory issues. Elements belonging to those keys are drained
   * directly and not send to the substream.
   *
   * Note: If `allowClosedSubstreamRecreation` is set to `true` substream completion and incoming
   * elements are subject to race-conditions. If elements arrive for a stream that is in the process
   * of closing these elements might get lost.
   *
   * This method returns a [[SubSource]]. Subsequent operators apply to each substream.
   * Call [[SubSource#mergeSubstreams mergeSubstreams()]] to merge the substreams into a single [[Source]].
   * To attach a [[Sink]] to each substream instead, use [[SubSource#to to(sink)]], which returns a [[RunnableGraph]].
   *
   * It is important to note that the substreams also propagate back-pressure as
   * any other stream, which means that blocking one substream will block the `groupBy`
   * operator itself—and thereby all substreams—once all internal or
   * explicit buffers are filled.
   *
   * If the group by function `f` throws an exception and the supervision decision
   * is [[pekko.stream.Supervision#stop]] the stream and substreams will be completed
   * with failure.
   *
   * If the group by function `f` throws an exception and the supervision decision
   * is [[pekko.stream.Supervision#resume]] or [[pekko.stream.Supervision#restart]]
   * the element is dropped and the stream and substreams continue.
   *
   * Function `f`  MUST NOT return `null`. This will throw exception and trigger supervision decision mechanism.
   *
   * '''Emits when''' a new substream is opened for a key. Emits that substream.
   *
   * '''Backpressures when''' there is an element pending for a group whose substream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels and all substreams cancel
   *
   * @param maxSubstreams maximum number of active and remembered closed keys combined.
   *        With recreation enabled, only active keys count. If a new substream would exceed the limit,
   *        the supervision decider receives `TooManySubstreamsOpenException`. The default `Stop` fails
   *        the stream and active substreams. `Resume` drops that element and keeps the existing groups.
   * @param f computes the key for each element
   * @param allowClosedSubstreamRecreation enables recreation of already closed substreams if elements with their
   *        corresponding keys arrive after completion
   */
  def groupBy[K](
      maxSubstreams: Int,
      f: function.Function[? >: Out, ? <: K],
      allowClosedSubstreamRecreation: Boolean): SubSource[Out, Mat] =
    new SubSource(delegate.groupBy(maxSubstreams, f.apply, allowClosedSubstreamRecreation))

  /**
   * This operation demultiplexes the incoming stream into separate output
   * streams, one for each element key. The key is computed for each element
   * using the given function. A new key opens a substream if there is room.
   * Elements for an active key go to its existing substream even at the limit.
   *
   * This method returns a [[SubSource]]. Subsequent operators apply to each substream.
   * Call [[SubSource#mergeSubstreams mergeSubstreams()]] to merge the substreams into a single [[Source]].
   * To attach a [[Sink]] to each substream instead, use [[SubSource#to to(sink)]], which returns a [[RunnableGraph]].
   *
   * It is important to note that the substreams also propagate back-pressure as
   * any other stream, which means that blocking one substream will block the `groupBy`
   * operator itself—and thereby all substreams—once all internal or
   * explicit buffers are filled.
   *
   * If the group by function `f` throws an exception and the supervision decision
   * is [[pekko.stream.Supervision#stop]] the stream and substreams will be completed
   * with failure.
   *
   * If the group by function `f` throws an exception and the supervision decision
   * is [[pekko.stream.Supervision#resume]] or [[pekko.stream.Supervision#restart]]
   * the element is dropped and the stream and substreams continue.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' a new substream is opened for a key. Emits that substream.
   *
   * '''Backpressures when''' there is an element pending for a group whose substream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels and all substreams cancel
   *
   * @param maxSubstreams maximum number of active and remembered closed keys combined.
   *        If a new substream would exceed the limit, the supervision decider receives
   *        `TooManySubstreamsOpenException`. The default `Stop` fails the stream and active substreams.
   *        `Resume` drops that element and keeps the existing groups.
   */
  def groupBy[K](maxSubstreams: Int, f: function.Function[? >: Out, ? <: K]): SubSource[Out @uncheckedVariance, Mat] =
    new SubSource(delegate.groupBy(maxSubstreams, f.apply))

  /**
   * This operation applies the given predicate to all incoming elements and
   * emits them to a stream of output streams, always beginning a new one with
   * the current element if the given predicate returns true for it. This means
   * that for the following series of predicate values, three substreams will
   * be produced with lengths 1, 2, and 3:
   *
   * {{{
   * false,             // element goes into first substream
   * true, false,       // elements go into second substream
   * true, false, false // elements go into third substream
   * }}}
   *
   * In case the *first* element of the stream matches the predicate, the first
   * substream emitted by splitWhen will start from that element. For example:
   *
   * {{{
   * true, false, false // first substream starts from the split-by element
   * true, false        // subsequent substreams operate the same way
   * }}}
   *
   * This method returns a [[SubSource]]. Subsequent operators apply to each substream.
   * Call [[SubSource#mergeSubstreams mergeSubstreams()]] to merge the substreams into a single [[Source]].
   * To attach a [[Sink]] to each substream instead, use [[SubSource#to to(sink)]], which returns a [[RunnableGraph]].
   *
   * It is important to note that the substreams also propagate back-pressure as
   * any other stream, which means that blocking one substream will block the `splitWhen`
   * operator itself—and thereby all substreams—once all internal or
   * explicit buffers are filled.
   *
   * If the predicate `p` throws a non-fatal exception while a substream is active, the supervision
   * decision `Resume` drops the element and continues in the same substream. `Stop` and `Restart`
   * fail both the active substream and the outer stream with that exception.
   *
   * If a consumer cancels the active substream normally while upstream and the outer stream are still open,
   * `Stop` propagates cancellation upstream. With `Resume` or `Restart`, `splitWhen` skips non-matching
   * elements and starts a new substream with the next matching element, if any.
   *
   * '''Emits when''' the first input element arrives or a later element satisfies the predicate.
   * That element is the first element of the new substream.
   *
   * '''Backpressures when''' there is an element pending for the next substream, but the previous is not fully consumed yet, or the substream backpressures
   *
   * '''Completes when''' upstream completes. With the default cancellation strategy, `Stop` also
   * completes the outer stream when the active substream is cancelled normally.
   *
   * '''Cancels when''' the outer stream cancels with no active substream, the active substream
   * cancels and the supervision decision is `Stop`, or both have cancelled. If the outer stream
   * cancels first and the substream then cancels under `Resume` or `Restart`, `splitWhen` can
   * keep pulling until the next match or upstream completion.
   *
   * See also [[Source.splitAfter]].
   */
  def splitWhen(p: function.Predicate[? >: Out]): SubSource[Out, Mat] =
    new SubSource(delegate.splitWhen(p.test))

  /**
   * This operation applies the given predicate to all incoming elements and
   * emits them to a stream of output streams. It *ends* the current substream when the
   * predicate is true. This means that for the following series of predicate values,
   * three substreams will be produced with lengths 2, 2, and 3:
   *
   * {{{
   * false, true,        // elements go into first substream
   * false, true,        // elements go into second substream
   * false, false, true  // elements go into third substream
   * }}}
   *
   * This method returns a [[SubSource]]. Subsequent operators apply to each substream.
   * Call [[SubSource#mergeSubstreams mergeSubstreams()]] to merge the substreams into a single [[Source]].
   * To attach a [[Sink]] to each substream instead, use [[SubSource#to to(sink)]], which returns a [[RunnableGraph]].
   *
   * It is important to note that the substreams also propagate back-pressure as
   * any other stream, which means that blocking one substream will block the `splitAfter`
   * operator itself—and thereby all substreams—once all internal or
   * explicit buffers are filled.
   *
   * If the predicate throws a non-fatal exception, [[pekko.stream.Supervision.Resume]] drops that element
   * without treating it as a split point. [[pekko.stream.Supervision.Stop]] and
   * [[pekko.stream.Supervision.Restart]] fail the stream.
   *
   * If downstream cancels the current substream before it reaches a split, [[pekko.stream.Supervision.Stop]]
   * propagates the cancellation to the outer stream. [[pekko.stream.Supervision.Resume]] and
   * [[pekko.stream.Supervision.Restart]] drain the rest of that substream and continue at the next split.
   *
   * '''Emits when''' an element passes through. When the provided predicate is true it emits the element
   * and opens a new substream for subsequent element
   *
   * '''Backpressures when''' there is an element pending for the next substream, but the previous
   * is not fully consumed yet, or the substream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' an active substream propagates cancellation, or downstream cancels with no active substream
   *
   * See also [[Source.splitWhen]].
   */
  def splitAfter(p: function.Predicate[? >: Out]): SubSource[Out, Mat] =
    new SubSource(delegate.splitAfter(p.test))

  /**
   * Transform each input element into a `Source` of output elements that is
   * then flattened into the output stream by concatenation,
   * fully consuming one Source after the other.
   *
   * If `f` throws a non-fatal exception, [[ActorAttributes.SupervisionStrategy]] applies.
   * The default `Stop` fails the stream, while `Resume` skips that input.
   * A failure signalled by the returned `Source` still fails the stream, even with `Resume`.
   *
   * '''Emits when''' a currently consumed substream has an element available
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes and all consumed substreams complete
   *
   * '''Cancels when''' downstream cancels
   */
  def flatMapConcat[T, M](f: function.Function[? >: Out, ? <: Graph[? <: SourceShape[? <: T], M]]): Source[T, Mat] =
    new Source(delegate.flatMapConcat[T, M]((x: Out) => sourceGraph(f(x))))

  /**
   * Transform each input element into a `Source` of output elements that is
   * then flattened into the output stream by concatenation,
   * fully consuming one Source after the other.
   * `parallelism` can be used to config the max inflight sources, which will be materialized at the same time.
   *
   * If `f` throws a non-fatal exception, [[ActorAttributes.SupervisionStrategy]] applies.
   * The default `Stop` fails the stream, while `Resume` skips that input.
   * A failure signalled by the returned `Source` still fails the stream, even with `Resume`.
   * A later source's failure may be delayed until it is that source's turn to emit.
   *
   * '''Emits when''' a currently consumed substream has an element available
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes and all consumed substreams complete
   *
   * '''Cancels when''' downstream cancels
   * @since 1.2.0
   */
  def flatMapConcat[T, M](parallelism: Int, f: function.Function[? >: Out, ? <: Graph[? <: SourceShape[? <: T], M]])
      : Source[T, Mat] =
    new Source(delegate.flatMapConcat[T, M](parallelism, (x: Out) => sourceGraph(f(x))))

  /**
   * Transform each input element into a `Source` of output elements that is
   * then flattened into the output stream by merging, where at most `breadth`
   * substreams are being consumed at any given time.
   *
   * If `f` throws a non-fatal exception, [[ActorAttributes.SupervisionStrategy]] applies.
   * The default `Stop` fails the stream, while `Resume` skips that input.
   * A failure signalled by the returned `Source` still fails the stream, even with `Resume`.
   *
   * '''Emits when''' a currently consumed substream has an element available
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes and all consumed substreams complete
   *
   * '''Cancels when''' downstream cancels
   */
  def flatMapMerge[T, M](breadth: Int, f: function.Function[? >: Out, ? <: Graph[? <: SourceShape[? <: T], M]])
      : Source[T, Mat] =
    new Source(delegate.flatMapMerge(breadth, o => sourceGraph(f(o))))

  /**
   * Transforms each input element into a `Source` of output elements that is
   * then flattened into the output stream until a new input element is received
   * at which point the current (now previous) substream is cancelled (which is why
   * this operator is sometimes also called "flatMapLatest").
   *
   * '''Emits when''' the current substream has an element available
   *
   * '''Backpressures when''' never
   *
   * '''Completes when''' upstream completes and the current substream completes
   *
   * '''Cancels when''' downstream cancels
   *
   * @since 1.2.0
   */
  def switchMap[T, M](f: function.Function[? >: Out, ? <: Graph[? <: SourceShape[? <: T], M]]): Source[T, Mat] =
    new Source(delegate.switchMap(o => sourceGraph(f(o))))

  /**
   * If the first element has not passed through this operator before the provided timeout, the stream is failed
   * with a [[org.apache.pekko.stream.InitialTimeoutException]].
   *
   * '''Emits when''' upstream emits an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes or fails if timeout elapses before first element arrives
   *
   * '''Cancels when''' downstream cancels
   */
  def initialTimeout(timeout: java.time.Duration): javadsl.Source[Out, Mat] =
    new Source(delegate.initialTimeout(timeout.toScala))

  /**
   * If the completion of the stream does not happen until the provided timeout, the stream is failed
   * with a [[org.apache.pekko.stream.CompletionTimeoutException]].
   *
   * '''Emits when''' upstream emits an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes or fails if timeout elapses before upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def completionTimeout(timeout: java.time.Duration): javadsl.Source[Out, Mat] =
    new Source(delegate.completionTimeout(timeout.toScala))

  /**
   * If the time between two processed elements exceeds the provided timeout, the stream is failed
   * with a [[org.apache.pekko.stream.StreamIdleTimeoutException]]. Checks run periodically.
   * The timeout sets the threshold, not the check interval; detection can occur after the threshold is reached.
   *
   * '''Emits when''' upstream emits an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes or fails if timeout elapses between two emitted elements
   *
   * '''Cancels when''' downstream cancels
   */
  def idleTimeout(timeout: java.time.Duration): javadsl.Source[Out, Mat] =
    new Source(delegate.idleTimeout(timeout.toScala))

  /**
   * If the time between the emission of an element and the following downstream demand exceeds the provided timeout,
   * the stream is failed with a [[org.apache.pekko.stream.BackpressureTimeoutException]]. Checks run periodically.
   * The timeout sets the threshold, not the check interval; detection can occur after the threshold is reached.
   *
   * '''Emits when''' upstream emits an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes or fails if timeout elapses between element emission and downstream demand.
   *
   * '''Cancels when''' downstream cancels
   */
  def backpressureTimeout(timeout: java.time.Duration): javadsl.Source[Out, Mat] =
    new Source(delegate.backpressureTimeout(timeout.toScala))

  /**
   * Injects additional elements when upstream is idle for `maxIdle`. The idle period restarts when the operator
   * receives an upstream element or injects one, not when it delivers a buffered upstream element downstream.
   * `maxIdle` is not a minimum gap between downstream elements.
   *
   * Available upstream elements take precedence. No keep-alive elements are generated or queued without downstream demand.
   *
   * '''Emits when''' there is downstream demand and either an upstream element is available or the idle period has elapsed
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def keepAlive(maxIdle: java.time.Duration, injectedElem: function.Creator[? <: Out]): javadsl.Source[Out, Mat] =
    new Source(delegate.keepAlive(maxIdle.toScala, () => injectedElem.create()))

  /**
   * Sends elements downstream with speed limited to `elements/per`. In other words, this operator set the maximum rate
   * for emitting messages. This operator works for streams where all elements have the same cost or length.
   *
   * Throttle implements the token bucket model. There is a bucket with a given token capacity (burst size).
   * Tokens drops into the bucket at a given rate and can be `spared` for later use up to bucket capacity
   * to allow some burstiness. Whenever stream wants to send an element, it takes as many
   * tokens from the bucket as element costs. If there isn't any, throttle waits until the
   * bucket accumulates enough tokens. Elements that costs more than the allowed burst will be delayed proportionally
   * to their cost minus available tokens, meeting the target rate. Bucket is full when stream just materialized and
   * started.
   *
   * The burst size is calculated based on the given rate (`cost/per`) as 0.1 * rate, for example:
   * - rate < 20/second => burst size 1
   * - rate 20/second => burst size 2
   * - rate 100/second => burst size 10
   * - rate 200/second => burst size 20
   *
   * The throttle `mode` is [[pekko.stream.ThrottleMode.Shaping]], which makes pauses before emitting messages to
   * meet throttle rate.
   *
   * '''Emits when''' upstream emits an element and configured time per each element elapsed
   *
   * '''Backpressures when''' downstream backpressures or the incoming rate is higher than the speed limit
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def throttle(elements: Int, per: java.time.Duration): javadsl.Source[Out, Mat] =
    new Source(delegate.throttle(elements, per.toScala))

  /**
   * Sends elements downstream with speed limited to `elements/per`. In other words, this operator set the maximum rate
   * for emitting messages. This operator works for streams where all elements have the same cost or length.
   *
   * Throttle implements the token bucket model. There is a bucket with a given token capacity (burst size or maximumBurst).
   * Tokens drops into the bucket at a given rate and can be `spared` for later use up to bucket capacity
   * to allow some burstiness. Whenever stream wants to send an element, it takes as many
   * tokens from the bucket as element costs. If there isn't any, throttle waits until the
   * bucket accumulates enough tokens. Elements that costs more than the allowed burst will be delayed proportionally
   * to their cost minus available tokens, meeting the target rate. Bucket is full when stream just materialized and started.
   *
   * Parameter `mode` manages behavior when upstream is faster than throttle rate:
   *  - [[pekko.stream.ThrottleMode.Shaping]] makes pauses before emitting messages to meet throttle rate
   *  - [[pekko.stream.ThrottleMode.Enforcing]] fails with exception when upstream is faster than throttle rate
   *
   * It is recommended to use non-zero burst sizes as they improve both performance and throttling precision by allowing
   * the implementation to avoid using the scheduler when input rates fall below the enforced limit and to reduce
   * most of the inaccuracy caused by the scheduler resolution (which is in the range of milliseconds).
   *
   *  WARNING: Be aware that throttle is using scheduler to slow down the stream. This scheduler has minimal time of triggering
   *  next push. Consequently it will slow down the stream as it has minimal pause for emitting. This can happen in
   *  case burst is 0 and speed is higher than 30 events per second. You need to increase the `maximumBurst`  if
   *  elements arrive with small interval (30 milliseconds or less). Use the overloaded `throttle` method without
   *  `maximumBurst` parameter to automatically calculate the `maximumBurst` based on the given rate (`cost/per`).
   *  In other words the throttler always enforces the rate limit when `maximumBurst` parameter is given, but in
   *  certain cases (mostly due to limited scheduler resolution) it enforces a tighter bound than what was prescribed.
   *
   * '''Emits when''' upstream emits an element and configured time per each element elapsed
   *
   * '''Backpressures when''' downstream backpressures or the incoming rate is higher than the speed limit
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def throttle(
      elements: Int,
      per: java.time.Duration,
      maximumBurst: Int,
      mode: ThrottleMode): javadsl.Source[Out, Mat] =
    new Source(delegate.throttle(elements, per.toScala, maximumBurst, mode))

  /**
   * Sends elements downstream with speed limited to `cost/per`. Cost is
   * calculating for each element individually by calling `calculateCost` function.
   * This operator works for streams when elements have different cost(length).
   * Streams of `ByteString` for example.
   *
   * Throttle implements the token bucket model. There is a bucket with a given token capacity (burst size).
   * Tokens drops into the bucket at a given rate and can be `spared` for later use up to bucket capacity
   * to allow some burstiness. Whenever stream wants to send an element, it takes as many
   * tokens from the bucket as element costs. If there isn't any, throttle waits until the
   * bucket accumulates enough tokens. Elements that costs more than the allowed burst will be delayed proportionally
   * to their cost minus available tokens, meeting the target rate. Bucket is full when stream just materialized and
   * started.
   *
   * The burst size is calculated based on the given rate (`cost/per`) as 0.1 * rate, for example:
   * - rate < 20/second => burst size 1
   * - rate 20/second => burst size 2
   * - rate 100/second => burst size 10
   * - rate 200/second => burst size 20
   *
   * The throttle `mode` is [[pekko.stream.ThrottleMode.Shaping]], which makes pauses before emitting messages to
   * meet throttle rate.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute. On `Supervision.Resume` the
   * offending element is dropped; `Supervision.Restart` behaves the same as `Supervision.Resume`
   * because throttle keeps no accumulated per-element state.
   *
   * '''Emits when''' upstream emits an element and configured time per each element elapsed
   *
   * '''Backpressures when''' downstream backpressures or the incoming rate is higher than the speed limit
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def throttle(
      cost: Int,
      per: java.time.Duration,
      costCalculation: function.Function[? >: Out, Integer]): javadsl.Source[Out, Mat] =
    new Source(delegate.throttle(cost, per.toScala, costCalculation.apply _))

  /**
   * Sends elements downstream with speed limited to `cost/per`. Cost is
   * calculating for each element individually by calling `calculateCost` function.
   * This operator works for streams when elements have different cost(length).
   * Streams of `ByteString` for example.
   *
   * Throttle implements the token bucket model. There is a bucket with a given token capacity (burst size or maximumBurst).
   * Tokens drops into the bucket at a given rate and can be `spared` for later use up to bucket capacity
   * to allow some burstiness. Whenever stream wants to send an element, it takes as many
   * tokens from the bucket as element costs. If there isn't any, throttle waits until the
   * bucket accumulates enough tokens. Elements that costs more than the allowed burst will be delayed proportionally
   * to their cost minus available tokens, meeting the target rate. Bucket is full when stream just materialized and started.
   *
   * Parameter `mode` manages behavior when upstream is faster than throttle rate:
   *  - [[pekko.stream.ThrottleMode.Shaping]] makes pauses before emitting messages to meet throttle rate
   *  - [[pekko.stream.ThrottleMode.Enforcing]] fails with exception when upstream is faster than throttle rate. Enforcing
   *  cannot emit elements that cost more than the maximumBurst
   *
   * It is recommended to use non-zero burst sizes as they improve both performance and throttling precision by allowing
   * the implementation to avoid using the scheduler when input rates fall below the enforced limit and to reduce
   * most of the inaccuracy caused by the scheduler resolution (which is in the range of milliseconds).
   *
   *  WARNING: Be aware that throttle is using scheduler to slow down the stream. This scheduler has minimal time of triggering
   *  next push. Consequently it will slow down the stream as it has minimal pause for emitting. This can happen in
   *  case burst is 0 and speed is higher than 30 events per second. You need to increase the `maximumBurst`  if
   *  elements arrive with small interval (30 milliseconds or less). Use the overloaded `throttle` method without
   *  `maximumBurst` parameter to automatically calculate the `maximumBurst` based on the given rate (`cost/per`).
   *  In other words the throttler always enforces the rate limit when `maximumBurst` parameter is given, but in
   *  certain cases (mostly due to limited scheduler resolution) it enforces a tighter bound than what was prescribed.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute. On `Supervision.Resume` the
   * offending element is dropped; `Supervision.Restart` behaves the same as `Supervision.Resume`
   * because throttle keeps no accumulated per-element state.
   *
   * '''Emits when''' upstream emits an element and configured time per each element elapsed
   *
   * '''Backpressures when''' downstream backpressures or the incoming rate is higher than the speed limit
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def throttle(
      cost: Int,
      per: java.time.Duration,
      maximumBurst: Int,
      costCalculation: function.Function[? >: Out, Integer],
      mode: ThrottleMode): javadsl.Source[Out, Mat] =
    new Source(delegate.throttle(cost, per.toScala, maximumBurst, costCalculation.apply _, mode))

  /**
   * Detaches upstream demand from downstream demand without detaching the
   * stream rates; in other words acts like a buffer of size 1.
   *
   * '''Emits when''' upstream emits an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def detach: javadsl.Source[Out, Mat] = new Source(delegate.detach)

  /**
   * At materialization, `matF` receives the previous materialized value and a `CompletionStage` that reports
   * termination at this point in the stream. Its return value is the new materialized value.
   * If you only need one value, prefer `Keep.left()` for the previous value or `Keep.right()` for the watch
   * instead of writing a custom combiner.
   *
   * The watch succeeds with `Done` on normal upstream completion or ordinary downstream cancellation.
   * An upstream failure fails the watch with the same error. A downstream cancellation carrying a failure
   * fails the watch with that cause if it reaches the watch before it completes.
   * If the stage stops without observing completion, failure or cancellation, the watch fails with
   * `AbruptStageTerminationException`.
   * Success does not imply that all input was consumed or that the sink finished its cleanup.
   */
  def watchTermination[M](
      matF: function.Function2[? >: Mat, ? >: CompletionStage[Done], ? <: M]): javadsl.Source[Out, M] =
    new Source(delegate.watchTermination((left, right) => matF(left, right.asJava)))

  /**
   * Materializes to `FlowMonitor[Out]` that allows monitoring of the current flow. All events are propagated
   * by the monitor unchanged. Note that the monitor inserts a memory barrier every time it processes an
   * event, and may therefore affect performance.
   * The `combine` function is used to combine the `FlowMonitor` with this flow's materialized value.
   */
  def monitorMat[M](combine: function.Function2[? >: Mat, ? >: FlowMonitor[Out], ? <: M]): javadsl.Source[Out, M] =
    new Source(delegate.monitorMat(combinerToScala(combine)))

  /**
   * Materializes to `Pair<Mat, FlowMonitor<<Out>>`, which is unlike most other operators (!),
   * in which usually the default materialized value keeping semantics is to keep the left value
   * (by passing `Keep.left()` to a `*Mat` version of a method). This operator is an exception from
   * that rule and keeps both values since dropping its sole purpose is to introduce that materialized value.
   *
   * The `FlowMonitor` allows monitoring of the current flow. All events are propagated
   * by the monitor unchanged. Note that the monitor inserts a memory barrier every time it processes an
   * event, and may therefore affect performance.
   */
  def monitor(): Source[Out, Pair[Mat, FlowMonitor[Out]]] =
    monitorMat(Keep.both)

  /**
   * Delays the initial element by the specified duration.
   *
   * '''Emits when''' upstream emits an element if the initial delay is already elapsed
   *
   * '''Backpressures when''' downstream backpressures or initial delay is not yet elapsed
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def initialDelay(delay: java.time.Duration): javadsl.Source[Out, Mat] =
    new Source(delegate.initialDelay(delay.toScala))

  /**
   * Replace the attributes of this [[Source]] with the given ones. If this Source is a composite
   * of multiple graphs, new attributes on the composite will be less specific than attributes
   * set directly on the individual graphs of the composite.
   */
  override def withAttributes(attr: Attributes): javadsl.Source[Out, Mat] =
    new Source(delegate.withAttributes(attr))

  /**
   * Add the given attributes to this [[Source]]. If the specific attribute was already present
   * on this graph this means the added attribute will be more specific than the existing one.
   * If this Source is a composite of multiple graphs, new attributes on the composite will be
   * less specific than attributes set directly on the individual graphs of the composite.
   */
  override def addAttributes(attr: Attributes): javadsl.Source[Out, Mat] =
    new Source(delegate.addAttributes(attr))

  /**
   * Add a ``name`` attribute to this Source.
   */
  override def named(name: String): javadsl.Source[Out, Mat] =
    new Source(delegate.named(name))

  /**
   * Put an asynchronous boundary around this `Source`
   */
  override def async: javadsl.Source[Out, Mat] =
    new Source(delegate.async)

  /**
   * Put an asynchronous boundary around this `Source`
   *
   * @param dispatcher Run the graph on this dispatcher
   */
  override def async(dispatcher: String): javadsl.Source[Out, Mat] =
    new Source(delegate.async(dispatcher))

  /**
   * Put an asynchronous boundary around this `Source`
   *
   * @param dispatcher      Run the graph on this dispatcher
   * @param inputBufferSize Set the input buffer to this size for the graph
   */
  override def async(dispatcher: String, inputBufferSize: Int): javadsl.Source[Out, Mat] =
    new Source(delegate.async(dispatcher, inputBufferSize))

  /**
   * Logs elements flowing through the stream as well as completion and erroring.
   *
   * By default element and completion signals are logged on debug level, and errors are logged on Error level.
   * This can be adjusted according to your needs by providing a custom [[Attributes.LogLevels]] attribute on the given Flow:
   *
   * The `extract` function will be applied to each element before logging, so it is possible to log only those fields
   * of a complex object flowing through this element.
   *
   * Uses the given [[LoggingAdapter]] for logging.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' the mapping function returns an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def log(name: String, extract: function.Function[? >: Out, Any], @Nullable log: LoggingAdapter)
      : javadsl.Source[Out, Mat] =
    new Source(delegate.log(name, e => extract.apply(e))(log))

  /**
   * Logs elements flowing through the stream as well as completion and erroring.
   *
   * By default element and completion signals are logged on debug level, and errors are logged on Error level.
   * This can be adjusted according to your needs by providing a custom [[Attributes.LogLevels]] attribute on the given Flow:
   *
   * The `extract` function will be applied to each element before logging, so it is possible to log only those fields
   * of a complex object flowing through this element.
   *
   * Uses an internally created [[LoggingAdapter]] which uses `org.apache.pekko.stream.Log` as it's source (use this class to configure slf4j loggers).
   *
   * '''Emits when''' the mapping function returns an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def log(name: String, extract: function.Function[? >: Out, Any]): javadsl.Source[Out, Mat] =
    this.log(name, extract, null)

  /**
   * Logs elements flowing through the stream as well as completion and erroring.
   *
   * By default element and completion signals are logged on debug level, and errors are logged on Error level.
   * This can be adjusted according to your needs by providing a custom [[Attributes.LogLevels]] attribute on the given Flow:
   *
   * Uses the given [[LoggingAdapter]] for logging.
   *
   * '''Emits when''' the mapping function returns an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def log(name: String, @Nullable log: LoggingAdapter): javadsl.Source[Out, Mat] =
    this.log(name, ConstantFun.javaIdentityFunction[Out], log)

  /**
   * Logs elements flowing through the stream as well as completion and erroring.
   *
   * By default element and completion signals are logged on debug level, and errors are logged on Error level.
   * This can be adjusted according to your needs by providing a custom [[Attributes.LogLevels]] attribute on the given Flow:
   *
   * Uses an internally created [[LoggingAdapter]] which uses `org.apache.pekko.stream.Log` as it's source (use this class to configure slf4j loggers).
   *
   * '''Emits when''' the mapping function returns an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def log(name: String): javadsl.Source[Out, Mat] =
    this.log(name, ConstantFun.javaIdentityFunction[Out], null)

  /**
   * Logs elements flowing through the stream as well as completion and erroring.
   *
   * By default element and completion signals are logged on debug level, and errors are logged on Error level.
   * This can be adjusted according to your needs by providing a custom [[Attributes.LogLevels]] attribute on the given Flow:
   *
   * The `extract` function will be applied to each element before logging, so it is possible to log only those fields
   * of a complex object flowing through this element.
   *
   * Uses the given [[MarkerLoggingAdapter]] for logging.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Emits when''' the mapping function returns an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def logWithMarker(
      name: String,
      marker: function.Function[? >: Out, ? <: LogMarker],
      extract: function.Function[? >: Out, Any],
      @Nullable log: MarkerLoggingAdapter): javadsl.Source[Out, Mat] =
    new Source(delegate.logWithMarker(name, e => marker.apply(e), e => extract.apply(e))(log))

  /**
   * Logs elements flowing through the stream as well as completion and erroring.
   *
   * By default element and completion signals are logged on debug level, and errors are logged on Error level.
   * This can be adjusted according to your needs by providing a custom [[Attributes.LogLevels]] attribute on the given Flow:
   *
   * The `extract` function will be applied to each element before logging, so it is possible to log only those fields
   * of a complex object flowing through this element.
   *
   * Uses an internally created [[MarkerLoggingAdapter]] which uses `org.apache.pekko.stream.Log` as it's source (use this class to configure slf4j loggers).
   *
   * '''Emits when''' the mapping function returns an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def logWithMarker(
      name: String,
      marker: function.Function[? >: Out, ? <: LogMarker],
      extract: function.Function[? >: Out, Any]): javadsl.Source[Out, Mat] =
    this.logWithMarker(name, marker, extract, null)

  /**
   * Logs elements flowing through the stream as well as completion and erroring.
   *
   * By default element and completion signals are logged on debug level, and errors are logged on Error level.
   * This can be adjusted according to your needs by providing a custom [[Attributes.LogLevels]] attribute on the given Flow:
   *
   * Uses the given [[MarkerLoggingAdapter]] for logging.
   *
   * '''Emits when''' the mapping function returns an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def logWithMarker(
      name: String,
      marker: function.Function[? >: Out, ? <: LogMarker],
      @Nullable log: MarkerLoggingAdapter): javadsl.Source[Out, Mat] =
    this.logWithMarker(name, marker, ConstantFun.javaIdentityFunction[Out], log)

  /**
   * Logs elements flowing through the stream as well as completion and erroring.
   *
   * By default element and completion signals are logged on debug level, and errors are logged on Error level.
   * This can be adjusted according to your needs by providing a custom [[Attributes.LogLevels]] attribute on the given Flow:
   *
   * Uses an internally created [[MarkerLoggingAdapter]] which uses `org.apache.pekko.stream.Log` as it's source (use this class to configure slf4j loggers).
   *
   * '''Emits when''' the mapping function returns an element
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def logWithMarker(name: String, marker: function.Function[? >: Out, ? <: LogMarker]): javadsl.Source[Out, Mat] =
    this.logWithMarker(name, marker, ConstantFun.javaIdentityFunction[Out], null)

  /**
   * Transform this source whose element is ``e`` into a source producing tuple ``(e, f(e))``
   */
  def asSourceWithContext[Ctx](
      extractContext: function.Function[? >: Out, ? <: Ctx]): SourceWithContext[Out, Ctx, Mat] =
    new scaladsl.SourceWithContext(this.asScala.map(x => (x, extractContext.apply(x)))).asJava

  /**
   * Aggregate input elements into an arbitrary data structure that can be completed and emitted downstream
   * when custom condition is met which can be triggered by aggregate or timer.
   * It can be thought of a more general [[groupedWeightedWithin]].
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * If `allocate`, `aggregate`, `harvest`, or timer predicate throws and the supervision decision is
   * [[pekko.stream.Supervision#stop]] the stream fails. If the supervision decision is
   * [[pekko.stream.Supervision#resume]] or [[pekko.stream.Supervision#restart]], the failing element or
   * aggregate is dropped and the stream continues.
   *
   * '''Emits when''' the aggregation function decides the aggregate is complete or the timer function returns true
   *
   * '''Backpressures when''' downstream backpressures and the aggregate is complete
   *
   * '''Completes when''' upstream completes and the last aggregate has been emitted downstream
   *
   * '''Cancels when''' downstream cancels
   *
   * @param allocate    allocate the initial data structure for aggregated elements
   * @param aggregate   update the aggregated elements, return true if ready to emit after update.
   * @param harvest     this is invoked before emit within the current stage/operator
   * @param emitOnTimer decide whether the current aggregated elements can be emitted, the custom function is invoked on every interval
   */
  def aggregateWithBoundary[Agg, Emit](allocate: function.Creator[? <: Agg],
      aggregate: function.Function2[? >: Agg, ? >: Out, ? <: Pair[? <: Agg, Boolean]],
      harvest: function.Function[? >: Agg, ? <: Emit],
      emitOnTimer: Optional[Pair[function.Predicate[Agg], java.time.Duration]]): javadsl.Source[Emit, Mat] = {
    import scala.jdk.OptionConverters._
    new Source(delegate.aggregateWithBoundary(() => allocate.create())(
      aggregate = (agg, out) => aggregate.apply(agg, out).toScala,
      harvest = agg => harvest.apply(agg),
      emitOnTimer = emitOnTimer.toScala.map {
        case Pair(predicate, duration) => (agg => predicate.test(agg), duration.toScala)
      }))
  }

  override def getAttributes: Attributes = delegate.getAttributes

}
