/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2015-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.javadsl

import java.util.Optional
import java.util.concurrent.{ CompletableFuture, CompletionStage }
import java.util.stream.Collector

import scala.annotation.unchecked.uncheckedVariance
import scala.concurrent.ExecutionContext
import scala.jdk.FutureConverters._
import scala.jdk.OptionConverters._
import scala.util.Try

import org.jspecify.annotations.Nullable

import org.apache.pekko
import pekko._
import pekko.actor.{ ActorRef, ClassicActorSystemProvider, Status }
import pekko.japi.function
import pekko.japi.function.Creator
import pekko.stream._
import pekko.stream.impl.{ EagerFutureSink, LinearTraversalBuilder }
import pekko.stream.scaladsl.SinkToCompletionStage
import pekko.util.ConstantFun.scalaAnyToUnit

import org.reactivestreams.{ Publisher, Subscriber }

/** Java API */
object Sink {

  /**
   * A `Sink` that will invoke the given function for every received element, giving it its previous
   * output (or the given `zero` value) and the element as input.
   * The returned [[java.util.concurrent.CompletionStage]] will be completed with value of the final
   * function evaluation when the input stream ends, or completed with `Failure`
   * if there is a failure is signaled in the stream.
   */
  def fold[U, In](zero: U, f: function.Function2[? >: U, ? >: In, ? <: U]): javadsl.Sink[In, CompletionStage[U]] =
    new Sink(scaladsl.Sink.fold[U, In](zero)(f.apply).toCompletionStage())

  /**
   * A `Sink` that will invoke the given function for every received element, giving it its previous
   * output (or the given `zero` value) and the element as input.
   * The returned [[java.util.concurrent.CompletionStage]] will be completed with value of the final
   * function evaluation when the input stream ends, predicate `p` returns false, or completed with `Failure`
   * if there is a failure is signaled in the stream.
   *
   * @since 1.1.0
   */
  def foldWhile[U, In](
      zero: U, p: function.Predicate[? >: U], f: function.Function2[? >: U, ? >: In, ? <: U])
      : javadsl.Sink[In, CompletionStage[U]] =
    new Sink(scaladsl.Sink.foldWhile[U, In](zero)(p.test)(f.apply).toCompletionStage())

  /**
   * A `Sink` that will invoke the given asynchronous function for every received element, giving it its previous
   * output (or the given `zero` value) and the element as input.
   * The returned [[java.util.concurrent.CompletionStage]] will be completed with value of the final
   * function evaluation when the input stream ends, or completed with `Failure`
   * if there is a failure is signaled in the stream.
   */
  def foldAsync[U, In](
      zero: U,
      f: function.Function2[? >: U, ? >: In, ? <: CompletionStage[? <: U]]): javadsl.Sink[In, CompletionStage[U]] =
    new Sink(scaladsl.Sink.foldAsync[U, In](zero)((a, b) => stageToScala(f(a, b))).toCompletionStage())

  /**
   * A `Sink` that will test the given predicate `p` for every received element and
   *  1. completes and returns [[java.util.concurrent.CompletionStage]]  of `true` if the predicate is true for all elements;
   *  2. completes and returns [[java.util.concurrent.CompletionStage]] of `true` if the stream is empty (i.e. completes before signalling any elements);
   *  3. completes and returns [[java.util.concurrent.CompletionStage]]  of `false` if the predicate is false for any element.
   *
   * The materialized value [[java.util.concurrent.CompletionStage]]  will be completed with the value `true` or `false`
   * when the input stream ends, or completed with `Failure` if there is a failure signaled in the stream.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Completes when''' upstream completes or the predicate `p` returns `false`
   *
   * '''Backpressures when''' the invocation of predicate `p` has not yet completed
   *
   * '''Cancels when''' predicate `p` returns `false`
   *
   * @since 1.1.0
   */
  def forall[In](p: function.Predicate[? >: In]): javadsl.Sink[In, CompletionStage[java.lang.Boolean]] = {
    import scala.jdk.FutureConverters._
    new Sink(scaladsl.Sink.forall[In](p.test)
      .mapMaterializedValue(_.map(Boolean.box)(ExecutionContext.parasitic).asJava))
  }

  /**
   * A `Sink` that will test the given predicate `p` for every received element and
   *  1. completes and returns [[java.util.concurrent.CompletionStage]]  of `true` if the predicate is false for all elements;
   *  2. completes and returns [[java.util.concurrent.CompletionStage]] of `true` if the stream is empty (i.e. completes before signalling any elements);
   *  3. completes and returns [[java.util.concurrent.CompletionStage]]  of `false` if the predicate is true for any element.
   *
   * The materialized value [[java.util.concurrent.CompletionStage]]  will be completed with the value `true` or `false`
   * when the input stream ends, or completed with `Failure` if there is a failure signaled in the stream.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Completes when''' upstream completes or the predicate `p` returns `true`
   *
   * '''Backpressures when''' the invocation of predicate `p` has not yet completed
   *
   * '''Cancels when''' predicate `p` returns `true`
   *
   * @since 1.2.0
   */
  def none[In](p: function.Predicate[? >: In]): javadsl.Sink[In, CompletionStage[java.lang.Boolean]] = {
    import scala.jdk.FutureConverters._
    new Sink(scaladsl.Sink.none[In](p.test)
      .mapMaterializedValue(_.map(Boolean.box)(ExecutionContext.parasitic).asJava))
  }

  /**
   * A `Sink` that will test the given predicate `p` for every received element and
   *  1. completes and returns [[java.util.concurrent.CompletionStage]] of `true` if the predicate is true for any element;
   *  2. completes and returns [[java.util.concurrent.CompletionStage]] of `false` if the stream is empty (i.e. completes before signalling any elements);
   *  3. completes and returns [[java.util.concurrent.CompletionStage]] of `false` if the predicate is false for all elements.
   *
   * The materialized value [[java.util.concurrent.CompletionStage]] will be completed with the value `true` or `false`
   * when the input stream ends, or completed with `Failure` if there is a failure signaled in the stream.
   *
   * Adheres to the [[ActorAttributes.SupervisionStrategy]] attribute.
   *
   * '''Completes when''' upstream completes or the predicate `p` returns `true`
   *
   * '''Backpressures when''' the invocation of predicate `p` has not yet completed
   *
   * '''Cancels when''' predicate `p` returns `true`
   *
   * @since 1.1.0
   */
  def exists[In](p: function.Predicate[? >: In]): javadsl.Sink[In, CompletionStage[java.lang.Boolean]] = {
    import scala.jdk.FutureConverters._
    new Sink(scaladsl.Sink.exists[In](p.test)
      .mapMaterializedValue(_.map(Boolean.box)(ExecutionContext.parasitic).asJava))
  }

  /**
   * Creates a sink which materializes into a ``CompletionStage`` which will be completed with a result of the Java ``Collector``
   * transformation and reduction operations. This allows usage of Java streams transformations for reactive streams.
   * The ``Collector`` will trigger demand downstream. Elements emitted through the stream will be accumulated into a mutable
   * result container, optionally transformed into a final representation after all input elements have been processed.
   * The ``Collector`` can also do reduction at the end. Reduction processing is performed sequentially.
   */
  def collect[U, In](collector: Collector[In, ? <: Any, U]): Sink[In, CompletionStage[U]] =
    StreamConverters.javaCollector(() => collector)

  /**
   * A `Sink` that will invoke the given function for every received element, giving it its previous
   * output (from the second element) and the element as input.
   * The returned [[java.util.concurrent.CompletionStage]] will be completed with value of the final
   * function evaluation when the input stream ends, or completed with `Failure`
   * if there is a failure signaled in the stream.
   *
   * If the stream is empty (i.e. completes before signalling any elements),
   * the reduce operator will fail its downstream with a [[NoSuchElementException]],
   * which is semantically in-line with that Scala's standard library collections
   * do in such situations.
   */
  def reduce[In](f: function.Function2[? >: In, ? >: In, ? <: In]): Sink[In, CompletionStage[In]] =
    new Sink(scaladsl.Sink.reduce[In](f.apply).toCompletionStage())

  /**
   * Helper to create [[Sink]] from `Subscriber`.
   */
  def fromSubscriber[In](subs: Subscriber[In]): Sink[In, NotUsed] =
    new Sink(scaladsl.Sink.fromSubscriber(subs))

  /**
   * A `Sink` that immediately cancels its upstream after materialization.
   */
  def cancelled[T](): Sink[T, NotUsed] =
    new Sink(scaladsl.Sink.cancelled)

  /**
   * A `Sink` that will consume the stream and discard the elements.
   */
  def ignore[T](): Sink[T, CompletionStage[Done]] =
    new Sink(scaladsl.Sink.ignore.toCompletionStage())

  /**
   * A [[Sink]] that will always backpressure never cancel and never consume any elements from the stream.
   */
  def never[T]: Sink[T, CompletionStage[Done]] =
    new Sink(scaladsl.Sink.never.toCompletionStage())

  /**
   * A `Sink` that materializes into a [[org.reactivestreams.Publisher]].
   *
   * If `fanout` is `AsPublisher.WITH_FANOUT`, the materialized `Publisher` will support multiple `Subscriber`s and
   * the size of the `inputBuffer` configured for this operator becomes the maximum number of elements that
   * the fastest [[org.reactivestreams.Subscriber]] can be ahead of the slowest one before slowing
   * the processing down due to back pressure.
   *
   * If `fanout` is `AsPublisher.WITHOUT_FANOUT`, the materialized `Publisher` will only support a single `Subscriber` and
   * reject any additional `Subscriber`s.
   */
  def asPublisher[T](fanout: AsPublisher): Sink[T, Publisher[T]] =
    new Sink(scaladsl.Sink.asPublisher(fanout == AsPublisher.WITH_FANOUT))

  /**
   * A `Sink` that materializes this `Sink` itself as a `Source`.
   * The returned `Source` is a "live view" onto the `Sink` and only supports a single `Subscriber`.
   *
   * Use [[BroadcastHub#sink]] if you need a `Source` that allows multiple subscribers.
   *
   * Note: even if the `Source` is directly connected to the `Sink`, there is still an asynchronous boundary
   * between them; performance may be improved in the future.
   *
   * @since 1.3.0
   */
  def source[T](): Sink[T, Source[T, NotUsed]] = new Sink(scaladsl.Sink.source[T])
    .mapMaterializedValue(src => src.asJava)

  /**
   * A `Sink` that will invoke the given procedure for each received element. The sink is materialized
   * into a [[java.util.concurrent.CompletionStage]] which will be completed with `Success` when reaching the
   * normal end of the stream, or completed with `Failure` if there is a failure signaled in
   * the stream.
   */
  def foreach[T](f: function.Procedure[T]): Sink[T, CompletionStage[Done]] =
    new Sink(scaladsl.Sink.foreach(f.apply).toCompletionStage())

  /**
   * A `Sink` that will invoke the given procedure asynchronously for each received element. The sink is materialized
   * into a [[java.util.concurrent.CompletionStage]] which will be completed with `Success` when reaching the
   * normal end of the stream, or completed with `Failure` if there is a failure signaled in
   * the stream.
   */
  def foreachAsync[T](parallelism: Int,
      f: function.Function[? >: T, ? <: CompletionStage[Void]]): Sink[T, CompletionStage[Done]] =
    new Sink(
      scaladsl.Sink
        .foreachAsync(parallelism)((x: T) => f(x).asScala.map(scalaAnyToUnit)(ExecutionContext.parasitic))
        .toCompletionStage())

  /**
   * A `Sink` that when the flow is completed, either through a failure or normal
   * completion, apply the provided function with [[scala.util.Success]]
   * or [[scala.util.Failure]].
   */
  def onComplete[In](callback: function.Procedure[Try[Done]]): Sink[In, NotUsed] =
    new Sink(scaladsl.Sink.onComplete[In](x => callback.apply(x)))

  /**
   * A `Sink` that materializes into a `CompletionStage` of the first value received.
   * If the stream completes before signaling at least a single element, the CompletionStage will be failed with a [[NoSuchElementException]].
   * If the stream signals an error before signaling at least a single element, the CompletionStage will be failed with the streams exception.
   *
   * See also [[headOption]].
   */
  def head[In](): Sink[In, CompletionStage[In]] =
    new Sink(scaladsl.Sink.head[In].toCompletionStage())

  /**
   * A `Sink` that materializes into a `CompletionStage` of the optional first value received.
   * If the stream completes before signaling at least a single element, the value of the CompletionStage will be an empty [[java.util.Optional]].
   * If the stream signals an error errors before signaling at least a single element, the CompletionStage will be failed with the streams exception.
   *
   * See also [[head]].
   */
  def headOption[In](): Sink[In, CompletionStage[Optional[In]]] =
    new Sink(scaladsl.Sink.headOption[In].mapMaterializedValue(_.map(_.toJava)(ExecutionContext.parasitic).asJava))

  /**
   * A `Sink` that materializes into a `CompletionStage` of the last value received.
   * If the stream completes before signaling at least a single element, the CompletionStage will be failed with a [[NoSuchElementException]].
   * If the stream signals an error errors before signaling at least a single element, the CompletionStage will be failed with the streams exception.
   *
   * See also [[lastOption]], [[takeLast]].
   */
  def last[In](): Sink[In, CompletionStage[In]] =
    new Sink(scaladsl.Sink.last[In].toCompletionStage())

  /**
   * A `Sink` that materializes into a `CompletionStage` of the optional last value received.
   * If the stream completes before signaling at least a single element, the value of the CompletionStage will be an empty [[java.util.Optional]].
   * If the stream signals an error errors before signaling at least a single element, the CompletionStage will be failed with the streams exception.
   *
   * See also [[head]], [[takeLast]].
   */
  def lastOption[In](): Sink[In, CompletionStage[Optional[In]]] =
    new Sink(scaladsl.Sink.lastOption[In].mapMaterializedValue(_.map(_.toJava)(ExecutionContext.parasitic).asJava))

  /**
   * A `Sink` that collects the last `n` elements in stream order, or all elements if fewer than `n` arrive.
   *
   * The materialized `CompletionStage` remains pending while the stream runs and yields a `List` on normal completion.
   * If upstream fails, the result fails with the same cause. If the stage stops abruptly before receiving
   * an upstream completion or failure, the result fails with `AbruptStageTerminationException`.
   */
  def takeLast[In](n: Int): Sink[In, CompletionStage[java.util.List[In]]] = {
    import scala.jdk.CollectionConverters._
    new Sink(
      scaladsl.Sink
        .takeLast[In](n)
        .mapMaterializedValue(fut => fut.map(sq => sq.asJava)(ExecutionContext.parasitic).asJava))
  }

  /**
   * A `Sink` that keeps on collecting incoming elements until upstream terminates.
   * As upstream may be unbounded, `Flow[T].take` or the stricter `Flow[T].limit` (and their variants)
   * may be used to ensure boundedness.
   * Materializes into a `CompletionStage` of `Seq[T]` containing all the collected elements.
   * `List` is limited to `Integer.MAX_VALUE` elements, this Sink will cancel the stream
   * after having received that many elements.
   *
   * See also [[Flow.limit]], [[Flow.limitWeighted]], [[Flow.take]], [[Flow.takeWithin]], [[Flow.takeWhile]]
   */
  def seq[In]: Sink[In, CompletionStage[java.util.List[In]]] = {
    import scala.jdk.CollectionConverters._
    new Sink(
      scaladsl.Sink.seq[In].mapMaterializedValue(fut => fut.map(sq => sq.asJava)(ExecutionContext.parasitic).asJava))
  }

  /**
   * A `Sink` that counts all incoming elements until upstream terminates.
   *
   * Since upstream may be unbounded, consider using `Flow[T].take` or the stricter `Flow[T].limit`
   * (and their variants) to ensure boundedness. The sink materializes into a `CompletionStage` of `Long`
   * containing the total count of elements that passed through.
   *
   * '''Completes when''' upstream completes
   *
   * '''Backpressures when''' never (counting is a lightweight operation)
   *
   * '''Cancels when''' never
   *
   * @return a `Sink` that materializes to a `CompletionStage[Long]` with the element count
   * @since 2.0.0
   *
   * See also [[Flow.limit]], [[Flow.limitWeighted]], [[Flow.take]], [[Flow.takeWithin]], [[Flow.takeWhile]]
   */
  def count[In]: Sink[In, CompletionStage[java.lang.Long]] = new Sink(
    scaladsl.Sink.count[In].mapMaterializedValue(_.asJava.asInstanceOf[CompletionStage[java.lang.Long]]))

  /**
   * Sends the elements of the stream to the given `ActorRef`.
   * If the target actor terminates the stream will be canceled.
   * When the stream is completed successfully the given `onCompleteMessage`
   * will be sent to the destination actor.
   * When the stream is completed with failure a [[pekko.actor.Status.Failure]]
   * message will be sent to the destination actor.
   *
   * It will request at most `maxInputBufferSize` number of elements from
   * upstream, but there is no back-pressure signal from the destination actor,
   * i.e. if the actor is not consuming the messages fast enough the mailbox
   * of the actor will grow. For potentially slow consumer actors it is recommended
   * to use a bounded mailbox with zero `mailbox-push-timeout-time` or use a rate
   * limiting operator in front of this `Sink`.
   */
  def actorRef[In](ref: ActorRef, onCompleteMessage: Any): Sink[In, NotUsed] =
    new Sink(scaladsl.Sink.actorRef[In](ref, onCompleteMessage, (t: Throwable) => Status.Failure(t)))

  /**
   * Sends the elements of the stream to the given `ActorRef` that sends back back-pressure signal.
   * First element is always `onInitMessage`, then stream is waiting for acknowledgement message
   * `ackMessage` from the given actor which means that it is ready to process
   * elements. It also requires `ackMessage` message after each stream element
   * to make backpressure work.
   *
   * If the target actor terminates the stream will be canceled.
   * When the stream is completed successfully the given `onCompleteMessage`
   * will be sent to the destination actor.
   * When the stream is completed with failure - result of `onFailureMessage(throwable)`
   * message will be sent to the destination actor.
   */
  def actorRefWithBackpressure[In](
      ref: ActorRef,
      onInitMessage: Any,
      ackMessage: Any,
      onCompleteMessage: Any,
      onFailureMessage: function.Function[? >: Throwable, ?]): Sink[In, NotUsed] =
    new Sink(
      scaladsl.Sink
        .actorRefWithBackpressure[In](ref, onInitMessage, ackMessage, onCompleteMessage, t => onFailureMessage(t)))

  /**
   * Sends the elements of the stream to the given `ActorRef` that sends back back-pressure signal.
   * First element is always `onInitMessage`, then stream is waiting for acknowledgement message
   * from the given actor which means that it is ready to process
   * elements. It also requires an ack message after each stream element
   * to make backpressure work. This variant will consider any message as ack message.
   *
   * If the target actor terminates the stream will be canceled.
   * When the stream is completed successfully the given `onCompleteMessage`
   * will be sent to the destination actor.
   * When the stream is completed with failure - result of `onFailureMessage(throwable)`
   * message will be sent to the destination actor.
   */
  def actorRefWithBackpressure[In](
      ref: ActorRef,
      onInitMessage: Any,
      onCompleteMessage: Any,
      onFailureMessage: function.Function[? >: Throwable, ?]): Sink[In, NotUsed] =
    new Sink(
      scaladsl.Sink.actorRefWithBackpressure[In](ref, onInitMessage, onCompleteMessage, t => onFailureMessage(t)))

  /**
   * A graph with the shape of a sink logically is a sink, this method makes
   * it so also in type.
   */
  def fromGraph[T, M](g: Graph[? <: SinkShape[? >: T], M]): Sink[T, M] =
    g match {
      case s: Sink[T, M] @unchecked => s
      case other                    => new Sink(scaladsl.Sink.fromGraph(sinkGraph(other)))
    }

  /**
   * Defers the creation of a [[Sink]] until materialization. The `factory` function
   * exposes [[Materializer]] which is going to be used during materialization and
   * [[Attributes]] of the [[Sink]] returned by this method.
   */
  def fromMaterializer[T, M](
      factory: function.Function2[? >: Materializer, ? >: Attributes, ? <: Graph[? <: SinkShape[? >: T], M]])
      : Sink[T, CompletionStage[M]] =
    scaladsl.Sink
      .fromMaterializer((mat, attr) => scaladsl.Sink.fromGraph(sinkGraph(factory(mat, attr))))
      .mapMaterializedValue(_.asJava)
      .asJava

  /**
   * Combines two or more sinks using the given fan-out strategy and discards their materialized values.
   */
  def combine[T, U](
      output1: Sink[U, ?],
      output2: Sink[U, ?],
      @Nullable rest: java.lang.Iterable[? <: Graph[? <: SinkShape[? >: U], ?]],
      fanOutStrategy: function.Function[? >: java.lang.Integer, ? <: Graph[UniformFanOutShape[T, U], NotUsed]])
      : Sink[T, NotUsed] = {
    import scala.jdk.CollectionConverters._
    val seq = if (rest ne null) rest.asScala.map(g => scaladsl.Sink.fromGraph(sinkGraph(g))).toSeq else Seq()
    new Sink(scaladsl.Sink.combine(output1.asScala, output2.asScala, seq: _*)(num => fanOutStrategy.apply(num)))
  }

  /**
   * Connects the two outlets of the fan-out junction to `first` and `second`.
   * The combined sink has one inlet and no outlets. At materialization, `matF` receives
   * the two sinks' materialized values in argument order. Use `Keep.both()` to keep both.
   * @since 1.1.0
   */
  def combineMat[T, U, M1, M2, M](
      first: Sink[U, M1],
      second: Sink[U, M2],
      fanOutStrategy: function.Function[? >: java.lang.Integer, ? <: Graph[UniformFanOutShape[T, U], NotUsed]],
      matF: function.Function2[? >: M1, ? >: M2, ? <: M]): Sink[T, M] = {
    new Sink(
      scaladsl.Sink.combineMat(first.asScala, second.asScala)(size => fanOutStrategy(size))(combinerToScala(matF)))
  }

  /**
   * Combines sinks and keeps their materialized values in iteration order.
   * The fan-out junction must have one outlet per sink.
   * @since 1.1.0
   */
  def combine[T, U, M](
      @Nullable sinks: java.lang.Iterable[? <: Graph[? <: SinkShape[? >: U], M]],
      fanOutStrategy: function.Function[? >: java.lang.Integer, ? <: Graph[UniformFanOutShape[T, U], NotUsed]])
      : Sink[T, java.util.List[M]] = {
    import pekko.util.Collections._
    val seq = if (sinks ne null) sinks.collectToImmutableSeq {
      case sink: Sink[U @unchecked, M @unchecked] => sink.asScala
      case other                                  => sinkGraph(other)
    }
    else Seq()
    import scala.jdk.CollectionConverters._
    new Sink(scaladsl.Sink.combine(seq)(size => fanOutStrategy(size)).mapMaterializedValue(_.asJava))
  }

  /**
   * Materializes a [[org.apache.pekko.stream.javadsl.SinkQueueWithCancel]] for pulling elements from the stream.
   * Each `pull()` returns a `CompletionStage` that completes with an `Optional` containing the next element.
   * After any buffered elements, a pull yields `Optional.empty()` on normal completion
   * or completes exceptionally on upstream failure. Stop pulling after receiving `Optional.empty()`.
   * The sink stays active until a pull receives the completion marker or the upstream failure.
   * If you stop pulling early, call `cancel()` on the materialized `SinkQueueWithCancel`.
   *
   * `maxConcurrentPulls` must be positive. If that many pulls are already waiting for elements,
   * another pull completes exceptionally with `IllegalStateException` without failing the stream.
   * The input buffer limits the number of buffered elements, not pending pulls. Configure its size
   * with `withAttributes` and `Attributes.inputBuffer`.
   * The sink backpressures upstream when the buffer is full.
   */
  def queue[T](maxConcurrentPulls: Int): Sink[T, SinkQueueWithCancel[T]] =
    new Sink(scaladsl.Sink.queue[T](maxConcurrentPulls).mapMaterializedValue(_.asJava))

  /**
   * Materializes a [[org.apache.pekko.stream.javadsl.SinkQueueWithCancel]] with at most one pending pull.
   * Each `pull()` returns a `CompletionStage` that completes with an `Optional` containing the next element.
   * After any buffered elements, a pull yields `Optional.empty()` on normal completion
   * or completes exceptionally on upstream failure. Stop pulling after receiving `Optional.empty()`.
   * The sink stays active until a pull receives the completion marker or the upstream failure.
   * If you stop pulling early, call `cancel()` on the materialized `SinkQueueWithCancel`.
   *
   * If a pull is already waiting for an element, another pull completes exceptionally with
   * `IllegalStateException` without failing the stream. The sink backpressures upstream when its input
   * buffer is full. To allow more pending pulls, use `queue(maxConcurrentPulls)` rather than a larger buffer.
   */
  def queue[T](): Sink[T, SinkQueueWithCancel[T]] = queue(1)

  /**
   * Turn a `Future[Sink]` into a Sink that will consume the values of the source when the future completes successfully.
   * If the `Future` is completed with a failure the stream is failed.
   *
   * The materialized future value is completed with the materialized value of the future sink or failed with a
   * [[NeverMaterializedException]] if upstream fails or downstream cancels before the future has completed.
   */
  def completionStageSink[T, M](
      future: CompletionStage[? <: Graph[? <: SinkShape[? >: T], M]]): Sink[T, CompletionStage[M]] =
    lazyCompletionStageSink[T, M](() => future.thenApply[Sink[T, M]](g => Sink.fromGraph(g)))

  /**
   * Turn a `CompletionStage[Sink]` into a Sink that will consume the values of the source when the future completes
   * successfully. If the `CompletionStage` is completed with a failure the stream is failed.
   *
   * Unlike [[completionStageSink]] and [[lazyCompletionStageSink]], this operator materializes the inner sink as
   * soon as the future completes, even if no elements have arrived yet. This means empty streams complete normally
   * rather than failing with [[NeverMaterializedException]]. At most one element is prefetched before the inner sink
   * requests it. If upstream completes with an element buffered, that element is delivered on demand before completion.
   *
   * The materialized future value is completed with the materialized value of the inner sink once it has been
   * materialized, or failed if the `CompletionStage` itself fails or if materialization of the inner sink fails.
   * Upstream failures or downstream cancellations that occur before the inner sink is materialized are propagated
   * through the inner sink rather than failing the materialized value directly.
   *
   * @since 1.5.0
   */
  def eagerCompletionStageSink[T, M](
      future: CompletionStage[? <: Graph[? <: SinkShape[? >: T], M]]): Sink[T, CompletionStage[M]] =
    eagerCompletionStageSinkImpl[T, M](future, prefetchFirstElement = true)

  /**
   * Materializes the inner sink as soon as the completion stage completes, without waiting for an element from upstream.
   * With `prefetch` set to 0, this operator requests its first element only when the inner sink requests it.
   * With `prefetch` set to 1, it requests one element at startup, as in the one-argument overload.
   * No other values are supported. The prefetch setting does not affect buffering in other operators.
   *
   * @since 2.1.0
   */
  def eagerCompletionStageSink[T, M](
      future: CompletionStage[? <: Graph[? <: SinkShape[? >: T], M]],
      prefetch: Int): Sink[T, CompletionStage[M]] =
    eagerCompletionStageSinkImpl[T, M](future, EagerFutureSink.prefetchFirstElement(prefetch))

  private def eagerCompletionStageSinkImpl[T, M](
      future: CompletionStage[? <: Graph[? <: SinkShape[? >: T], M]],
      prefetchFirstElement: Boolean): Sink[T, CompletionStage[M]] = {
    val inner = future.asScala.map(g => scaladsl.Sink.fromGraph(sinkGraph[T, M](g)))(ExecutionContext.parasitic)
    new Sink(scaladsl.Sink.fromGraph(new EagerFutureSink(inner, prefetchFirstElement))).mapMaterializedValue(_.asJava)
  }

  /**
   * Calls `create` when the first element arrives. If the nested sink is materialized, the outer
   * `CompletionStage<M>` supplies its materialized value `M`, without waiting for the nested sink to complete.
   *
   * If upstream ends before the first element, `create` is not called. The outer stage completes exceptionally
   * with [[NeverMaterializedException]] on normal completion, or with the upstream error on failure.
   *
   * If `create` throws a non-fatal exception, the outer stage completes exceptionally with that exception.
   * Even after `create` returns a sink, an upstream failure can prevent it from being materialized.
   * In that case, the outer stage completes exceptionally with the upstream error.
   */
  def lazySink[T, M](create: Creator[? <: Sink[T, M]]): Sink[T, CompletionStage[M]] =
    lazyCompletionStageSink(() => CompletableFuture.completedFuture(create.create()))

  /**
   * Calls `create` when the first element arrives. If the nested sink is materialized, the outer
   * `CompletionStage<M>` supplies its materialized value `M`, without waiting for the nested sink to complete.
   *
   * If upstream ends before the first element, `create` is not called. The outer stage completes exceptionally
   * with [[NeverMaterializedException]] on normal completion, or with the upstream error on failure.
   *
   * If `create` throws a non-fatal exception or the stage it returns completes exceptionally,
   * the outer stage reports the factory error unless it has already failed. An upstream failure
   * can still fail the outer stage before the factory result is processed.
   */
  def lazyCompletionStageSink[T, M](
      create: Creator[? <: CompletionStage[? <: Sink[T, M]]]): Sink[T, CompletionStage[M]] =
    new Sink(scaladsl.Sink.lazyFutureSink { () =>
      stageToScala(create.create()).map(_.asScala)(ExecutionContext.parasitic)
    }).mapMaterializedValue(_.asJava)
}

/**
 * Java API
 *
 * A `Sink` is a set of stream processing steps that has one open input.
 * Can be used as a `Subscriber`
 */
final class Sink[In, Mat](delegate: scaladsl.Sink[In, Mat]) extends Graph[SinkShape[In], Mat] {

  override def shape: SinkShape[In] = delegate.shape
  override def traversalBuilder: LinearTraversalBuilder = delegate.traversalBuilder

  override def toString: String = delegate.toString

  /**
   * Converts this Sink to its Scala DSL counterpart.
   */
  def asScala: scaladsl.Sink[In, Mat] = delegate

  /**
   * Connect this `Sink` to a `Source` and run it.
   *
   * Note that the `ActorSystem` can be used as the `systemProvider` parameter.
   */
  def runWith[M](source: Graph[? <: SourceShape[? <: In], M], systemProvider: ClassicActorSystemProvider): M =
    asScala.runWith(sourceGraph(source))(SystemMaterializer(systemProvider.classicSystem).materializer)

  /**
   * Connect this `Sink` to a `Source` and run it.
   */
  def runWith[M](source: Graph[? <: SourceShape[? <: In], M], materializer: Materializer): M =
    asScala.runWith(sourceGraph(source))(materializer)

  /**
   * Transform this Sink by applying a function to each *incoming* upstream element before
   * it is passed to the [[Sink]]
   *
   * '''Backpressures when''' original [[Sink]] backpressures
   *
   * '''Cancels when''' original [[Sink]] cancels
   * @since 1.1.0
   */
  def contramap[In2](f: function.Function[? >: In2, ? <: In]): Sink[In2, Mat] =
    javadsl.Flow.fromFunction[In2, In](f).toMat(this, Keep.right[NotUsed, Mat])

  /**
   * Transform only the materialized value of this Sink, leaving all other properties as they were.
   */
  def mapMaterializedValue[Mat2](f: function.Function[? >: Mat, ? <: Mat2]): Sink[In, Mat2] =
    new Sink(delegate.mapMaterializedValue(f.apply _))

  /**
   * Materializes this Sink, immediately returning (1) its materialized value, and (2) a new Sink
   * that can be consume elements 'into' the pre-materialized one.
   *
   * Useful for when you need a materialized value of a Sink when handing it out to someone to materialize it for you.
   *
   * Note that the `ActorSystem` can be used as the `systemProvider` parameter.
   *
   * Note that `preMaterialize` is implemented through a reactive streams `Subscriber` which means that a buffer is
   * introduced and that errors are not propagated upstream but are turned into cancellations without error details.
   */
  def preMaterialize(systemProvider: ClassicActorSystemProvider)
      : japi.Pair[Mat @uncheckedVariance, Sink[In @uncheckedVariance, NotUsed]] = {
    val (mat, sink) = delegate.preMaterialize()(SystemMaterializer(systemProvider.classicSystem).materializer)
    pekko.japi.Pair(mat, sink.asJava)
  }

  /**
   * Materializes this Sink, immediately returning (1) its materialized value, and (2) a new Sink
   * that can be consume elements 'into' the pre-materialized one.
   *
   * Useful for when you need a materialized value of a Sink when handing it out to someone to materialize it for you.
   *
   * Prefer the method taking an ActorSystem unless you have special requirements.
   *
   * Note that `preMaterialize` is implemented through a reactive streams `Subscriber` which means that a buffer is
   * introduced and that errors are not propagated upstream but are turned into cancellations without error details.
   */
  def preMaterialize(
      materializer: Materializer): japi.Pair[Mat @uncheckedVariance, Sink[In @uncheckedVariance, NotUsed]] = {
    val (mat, sink) = delegate.preMaterialize()(materializer)
    pekko.japi.Pair(mat, sink.asJava)
  }

  /**
   * Wraps this sink so that in addition to the original materialized value a `CompletionStage<Done>` is
   * materialized that completes when this sink has fully terminated: it completes with success after this sink's
   * `postStop` lifecycle hook and internal cleanup run, or fails if a stage in the wrapped sink fails. Unlike
   * [[Flow#watchTermination]], which only observes termination before the sink, this allows waiting for any
   * cleanup or final commits performed by the sink itself.
   *
   * Supports sinks built from GraphStages and `Sink.cancelled`, including `Sink.foreach`, `Sink.fold`,
   * `Sink.combine` (even with an empty collection) and GraphDSL graphs of supported stages.
   * Waits for all their stages to stop. A watched `Sink.cancelled` requests cancellation on startup
   * according to the stream's cancellation strategy; the watch does not wait for upstream stages
   * outside the sink to observe it.
   * Sinks containing other module types throw an [[IllegalArgumentException]]. These include
   * `Sink.fromSubscriber`, the sink returned by `preMaterialize`, and `Sink.asPublisher(AsPublisher.WITHOUT_FANOUT)`.
   *
   * The termination future fails if a stage fails, including failures in `postStop`, or if the stream
   * is abruptly terminated. An upstream failure handled by the wrapped sink does not fail this future.
   * Cancellation with a non-failure cause completes it successfully; cancellation with a failure cause fails it.
   * The original materialized value remains the way to observe results and errors handled by the sink itself.
   *
   * It observes only stages already present in this sink's graph. Sinks created later by `Sink.lazySink`,
   * `Sink.fromMaterializer`, or substream operators are not observed, even when they run in the same actor.
   * Apply `watchTermination` inside the factory to observe a dynamically created sink. Independently
   * materialized streams and asynchronous work that outlives a stage's lifecycle hooks are not awaited.
   *
   * Use `Keep.right` for termination alone or `Keep.both` to retain the sink's result as well.
   *
   * @since 2.1.0
   */
  def watchTermination[M](
      matF: function.Function2[? >: Mat, ? >: CompletionStage[Done], ? <: M]): Sink[In, M] =
    new Sink(delegate.watchTermination((left, right) => matF(left, right.asJava)))

  /**
   * Replace the attributes of this [[Sink]] with the given ones. If this Sink is a composite
   * of multiple graphs, new attributes on the composite will be less specific than attributes
   * set directly on the individual graphs of the composite.
   */
  override def withAttributes(attr: Attributes): javadsl.Sink[In, Mat] =
    new Sink(delegate.withAttributes(attr))

  /**
   * Add the given attributes to this [[Sink]]. If the specific attribute was already present
   * on this graph this means the added attribute will be more specific than the existing one.
   * If this Sink is a composite of multiple graphs, new attributes on the composite will be
   * less specific than attributes set directly on the individual graphs of the composite.
   */
  override def addAttributes(attr: Attributes): javadsl.Sink[In, Mat] =
    new Sink(delegate.addAttributes(attr))

  /**
   * Add a ``name`` attribute to this Sink.
   */
  override def named(name: String): javadsl.Sink[In, Mat] =
    new Sink(delegate.named(name))

  /**
   * Put an asynchronous boundary around this `Sink`
   */
  override def async: javadsl.Sink[In, Mat] =
    new Sink(delegate.async)

  /**
   * Put an asynchronous boundary around this `Sink`
   *
   * @param dispatcher Run the graph on this dispatcher
   */
  override def async(dispatcher: String): javadsl.Sink[In, Mat] =
    new Sink(delegate.async(dispatcher))

  /**
   * Put an asynchronous boundary around this `Sink`
   *
   * @param dispatcher      Run the graph on this dispatcher
   * @param inputBufferSize Set the input buffer to this size for the graph
   */
  override def async(dispatcher: String, inputBufferSize: Int): javadsl.Sink[In, Mat] =
    new Sink(delegate.async(dispatcher, inputBufferSize))

  override def getAttributes: Attributes = delegate.getAttributes

}
