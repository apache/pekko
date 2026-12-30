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

import java.util.concurrent.CompletionStage
import java.util.{ Comparator, Optional }

import scala.annotation.unchecked.uncheckedVariance
import scala.annotation.varargs
import scala.jdk.CollectionConverters._
import scala.jdk.DurationConverters._
import scala.reflect.ClassTag
import scala.util.control.NonFatal

import org.jspecify.annotations.Nullable

import org.apache.pekko
import pekko.NotUsed
import pekko.event.{ LogMarker, LoggingAdapter, MarkerLoggingAdapter }
import pekko.japi.{ Pair, function }
import pekko.stream._
import pekko.stream.impl.Stages.DefaultAttributes
import pekko.stream.impl.fusing.{ ResourceMapper, StatefulMapConcat, WireTapFunction, ZipWithIndexJava }
import pekko.util.ConstantFun

object SubFlow {

  /**
   * Upcast a stream of elements to a stream of supertypes of that element. Useful in combination with
   * fan-in operators where you do not want to pay the cost of casting each element in a `map`.
   *
   * @tparam SuperOut a supertype to the type of element flowing out of the flow
   * @return A flow that accepts `In` and outputs elements of the super type
   */
  def upcast[In, SuperOut, Out <: SuperOut, M](flow: SubFlow[In, Out, M]): SubFlow[In, SuperOut, M] =
    flow.asInstanceOf[SubFlow[In, SuperOut, M]]
}

/**
 * A “stream of streams” sub-flow of data elements, e.g. produced by `groupBy`.
 * SubFlows cannot contribute to the super-flow’s materialized value since they
 * are materialized later, during the runtime of the flow graph processing.
 */
final class SubFlow[In, Out, Mat](
    delegate: scaladsl.SubFlow[Out, Mat, scaladsl.Flow[In, Out, Mat]#Repr, scaladsl.Sink[In, Mat]]) {

  /** Converts this Flow to its Scala DSL counterpart */
  def asScala: scaladsl.SubFlow[Out, Mat, scaladsl.Flow[In, Out, Mat]#Repr, scaladsl.Sink[In, Mat]] @uncheckedVariance =
    delegate

  /**
   * Flatten the sub-flows back into the super-flow by performing a merge
   * without parallelism limit (i.e. having an unbounded number of sub-flows
   * active concurrently).
   *
   * Elements from concurrent substreams are emitted as they become available;
   * ordering across substreams is not preserved. When flattening substreams
   * produced by `splitWhen` or `splitAfter` whose output order matters
   * (especially with async boundaries or custom dispatchers inside the
   * substream), use [[#concatSubstreams]] instead.
   *
   * This is identical in effect to `mergeSubstreamsWithParallelism(Integer.MAX_VALUE)`.
   */
  def mergeSubstreams(): Flow[In, Out, Mat] =
    new Flow(delegate.mergeSubstreams)

  /**
   * Flatten the sub-flows back into the super-flow by performing a merge
   * with the given parallelism limit. This means that only up to `parallelism`
   * substreams will be executed at any given time. Substreams that are not
   * yet executed are also not materialized, meaning that back-pressure will
   * be exerted at the operator that creates the substreams when the parallelism
   * limit is reached.
   *
   * Elements from concurrent substreams are emitted as they become available;
   * ordering across substreams is not preserved when `parallelism > 1`. When
   * flattening substreams produced by `splitWhen` or `splitAfter` whose output
   * order matters (especially with async boundaries or custom dispatchers inside
   * the substream), use [[#concatSubstreams]] instead.
   */
  def mergeSubstreamsWithParallelism(parallelism: Int): Flow[In, Out, Mat] =
    new Flow(delegate.mergeSubstreamsWithParallelism(parallelism))

  /**
   * Flatten the sub-flows back into the super-flow by concatenating them.
   * This is usually a bad idea when combined with `groupBy` since it can
   * easily lead to deadlock—the concatenation does not consume from the second
   * substream until the first has finished and the `groupBy` operator will get
   * back-pressure from the second stream.
   *
   * This is identical in effect to `mergeSubstreamsWithParallelism(1)`.
   */
  def concatSubstreams(): Flow[In, Out, Mat] =
    new Flow(delegate.concatSubstreams)

  /**
   * Transform this [[Flow]] by appending the given processing steps.
   *
   * {{{
   *     +----------------------------+
   *     | Resulting Flow             |
   *     |                            |
   *     |  +------+        +------+  |
   *     |  |      |        |      |  |
   * In ~~> | this | ~Out~> | flow | ~~> T
   *     |  |      |        |      |  |
   *     |  +------+        +------+  |
   *     +----------------------------+
   * }}}
   *
   * The materialized value of the combined [[Flow]] will be the materialized
   * value of the current flow (ignoring the other Flow’s value), use
   * [[Flow#viaMat viaMat]] if a different strategy is needed.
   */
  def via[T, M](flow: Graph[? <: FlowShape[? >: Out, ? <: T], M]): SubFlow[In, T, Mat] =
    new SubFlow(delegate.via(flowGraph(flow)))

  /**
   * Connect this [[SubFlow]] to a [[Sink]], concatenating the processing steps of both.
   * This means that all sub-flows that result from the previous sub-stream operator
   * will be attached to the given sink.
   * {{{
   *     +----------------------------+
   *     | Resulting Sink             |
   *     |                            |
   *     |  +------+        +------+  |
   *     |  |      |        |      |  |
   * In ~~> | flow | ~Out~> | sink |  |
   *     |  |      |        |      |  |
   *     |  +------+        +------+  |
   *     +----------------------------+
   * }}}
   *
   * Note that attributes set on the returned graph, including async boundaries are now for the entire graph and not
   * the `SubFlow`. for example `async` will not have any effect as the returned graph is the entire, closed graph.
   */
  def to(sink: Graph[? <: SinkShape[? >: Out], ?]): Sink[In, Mat] =
    new Sink(delegate.to(sinkGraph(sink)))

  /**
   * Transform this stream by applying the given function to each of the elements
   * as they pass through this processing step.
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
  def map[T](f: function.Function[? >: Out, ? <: T]): SubFlow[In, T, Mat] =
    new SubFlow(delegate.map(f.apply))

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
  def mapOption[T](f: function.Function[? >: Out, ? <: Optional[? <: T]]): SubFlow[In, T, Mat] =
    new SubFlow(delegate.map(f(_)).collect {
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
   * along with appropriate `ActorAttributes.logLevels`.
   *
   * '''Emits when''' an element is available and the main output has demand
   *
   * '''Backpressures when''' the main output backpressures
   *
   * '''Completes when''' upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def wireTap(f: function.Procedure[Out]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.via(WireTapFunction(f)))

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
  def mapConcat[T](f: function.Function[? >: Out, ? <: java.lang.Iterable[? <: T]]): SubFlow[In, T, Mat] =
    new SubFlow(delegate.mapConcat { elem =>
      iterableToScala(f(elem))
    })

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
      onComplete: function.Function[? >: S, ? <: Optional[? <: T]]): javadsl.SubFlow[In, T, Mat] =
    new SubFlow(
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
      close: function.Function[? >: R, ? <: Optional[? <: T]]): javadsl.SubFlow[In, T, Mat] =
    new SubFlow(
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
      f: function.Function2[? >: R, ? >: Out, ? <: T]): javadsl.SubFlow[In, T, Mat] =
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
  def gather[T](create: function.Creator[? <: javadsl.Gatherer[Out, T]]): javadsl.SubFlow[In, T, Mat] =
    new SubFlow(delegate.gather(Gatherers.toScala(create)))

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
      f: function.Creator[? <: function.Function[Out, ? <: java.lang.Iterable[? <: T]]]): SubFlow[In, T, Mat] = {
    import scaladsl.StatefulMapConcatAccumulatorFactory._
    // cast drops the wildcards so Scala 3 can resolve `asFactory`; erasure is unchanged
    new SubFlow(delegate.via(new StatefulMapConcat(f.asInstanceOf[function.Creator[function.Function[Out,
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
  def mapAsync[T](parallelism: Int, f: function.Function[? >: Out, ? <: CompletionStage[? <: T]]): SubFlow[In, T, Mat] =
    new SubFlow(delegate.mapAsync(parallelism)(x => stageToScala(f(x))))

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
   * '''Completes when''' upstream completes and all CompletionStages have been completed and all elements has been emitted
   *
   * '''Cancels when''' downstream cancels
   *
   * @see [[#mapAsync]]
   */
  def mapAsyncUnordered[T](parallelism: Int, f: function.Function[? >: Out, ? <: CompletionStage[? <: T]])
      : SubFlow[In, T, Mat] =
    new SubFlow(delegate.mapAsyncUnordered(parallelism)(x => stageToScala(f(x))))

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
      f: function.Function2[? >: Out, ? >: P, ? <: CompletionStage[? <: T]]): SubFlow[In, T, Mat] =
    new SubFlow(delegate.mapAsyncPartitioned(parallelism)(partitioner(_))((a, b) => stageToScala(f(a, b))))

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
      f: function.Function2[? >: Out, ? >: P, ? <: CompletionStage[? <: T]]): SubFlow[In, T, Mat] =
    new SubFlow(delegate.mapAsyncPartitionedUnordered(parallelism)(partitioner(_))((a, b) => stageToScala(f(a, b))))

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
  def filter(p: function.Predicate[? >: Out]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.filter(p.test))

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
  def filterNot(p: function.Predicate[? >: Out]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.filterNot(p.test))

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
  def doOnFirst(f: function.Procedure[Out]): SubFlow[In, Out, Mat] = new javadsl.SubFlow(delegate.doOnFirst(f(_)))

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
  def doOnCancel(f: function.Procedure2[? >: Throwable, java.lang.Boolean]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.doOnCancel((ex: Throwable, wasCancelledNormally: Boolean) => f(ex, wasCancelledNormally)))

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
  def dropRepeated(): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.dropRepeated())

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
  def dropRepeated(p: function.Function2[? >: Out, ? >: Out, Boolean]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.dropRepeated(p.apply))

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
  def collect[T](pf: PartialFunction[Out, T]): SubFlow[In, T, Mat] =
    new SubFlow(delegate.collect(pf))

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
  def collectFirst[T](pf: PartialFunction[Out, T]): SubFlow[In, T, Mat] =
    new SubFlow(delegate.collectFirst(pf))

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
  def collectWhile[T](pf: PartialFunction[Out, T]): SubFlow[In, T, Mat] =
    new SubFlow(delegate.collectWhile(pf))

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
  def collectType[T](clazz: Class[T]): javadsl.SubFlow[In, T, Mat] =
    new SubFlow(delegate.collectType[T](ClassTag[T](clazz)))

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
  def grouped(n: Int): SubFlow[In, java.util.List[Out @uncheckedVariance], Mat] =
    new SubFlow(delegate.grouped(n).map(_.asJava)) // TODO optimize to one step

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
  def groupedWeighted(minWeight: Long,
      costFn: function.Function[? >: Out, java.lang.Long]): SubFlow[In, java.util.List[Out @uncheckedVariance], Mat] =
    new SubFlow(delegate.groupedWeighted(minWeight)(costFn.apply).map(_.asJava)) // TODO optimize to one step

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
      f: function.Function[? >: Out, ? <: R]): SubFlow[In, java.util.List[Out @uncheckedVariance], Mat] =
    new SubFlow(delegate.groupedAdjacentBy(f.apply).map(_.asJava))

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
      : SubFlow[In, java.util.List[Out @uncheckedVariance], Mat] =
    new SubFlow(delegate.groupedAdjacentByWeighted(f.apply, maxWeight)(costFn.apply).map(_.asJava))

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
  def limit(n: Long): javadsl.SubFlow[In, Out, Mat] = new SubFlow(delegate.limit(n))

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
  def limitWeighted(n: Long, costFn: function.Function[? >: Out, java.lang.Long]): javadsl.SubFlow[In, Out, Mat] = {
    new SubFlow(delegate.limitWeighted(n)(costFn.apply))
  }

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
  def sliding(n: Int, step: Int = 1): SubFlow[In, java.util.List[Out @uncheckedVariance], Mat] =
    new SubFlow(delegate.sliding(n, step).map(_.asJava)) // TODO optimize to one step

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
  def scan[T](zero: T, f: function.Function2[? >: T, ? >: Out, ? <: T]): SubFlow[In, T, Mat] =
    new SubFlow(delegate.scan(zero)(f.apply))

  /**
   * Each materialized substream emits `zero` on first demand, even if it
   * completes normally without an input element. For each input element,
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
   * See also [[#scan]]
   */
  def scanAsync[T](zero: T, f: function.Function2[? >: T, ? >: Out, ? <: CompletionStage[? <: T]])
      : SubFlow[In, T, Mat] =
    new SubFlow(delegate.scanAsync(zero) { (out, in) =>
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
  def fold[T](zero: T, f: function.Function2[? >: T, ? >: Out, ? <: T]): SubFlow[In, T, Mat] =
    new SubFlow(delegate.fold(zero)(f.apply))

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
   *
   * @since 1.1.0
   */
  def foldWhile[T](zero: T, p: function.Predicate[? >: T], f: function.Function2[? >: T, ? >: Out, ? <: T])
      : SubFlow[In, T, Mat] =
    new SubFlow(delegate.foldWhile(zero)(p.test)(f.apply))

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
      : SubFlow[In, T, Mat] =
    new SubFlow(delegate.foldAsync(zero) { (out, in) =>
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
  def reduce(f: function.Function2[? >: Out, ? >: Out, ? <: Out @uncheckedVariance]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.reduce(f.apply))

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
   * Source.single(">> ").concat(flow.intersperse(","))
   * flow.intersperse(",").concat(Source.single("END"))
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
  def intersperse(start: Out, inject: Out, end: Out): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.intersperse(start, inject, end))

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
  def intersperse(inject: Out): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.intersperse(inject))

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
      duration: java.time.Duration): SubFlow[In, java.util.List[Out @uncheckedVariance], Mat] =
    new SubFlow(delegate.groupedWithin(maxNumber, duration.toScala).map(_.asJava)) // TODO optimize to one step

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
      duration: java.time.Duration): javadsl.SubFlow[In, java.util.List[Out @uncheckedVariance], Mat] =
    new SubFlow(delegate.groupedWeightedWithin(maxWeight, duration.toScala)(costFn.apply).map(_.asJava))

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
      duration: java.time.Duration): javadsl.SubFlow[In, java.util.List[Out @uncheckedVariance], Mat] =
    new SubFlow(delegate.groupedWeightedWithin(maxWeight, maxNumber, duration.toScala)(costFn.apply).map(_.asJava))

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
  def delay(of: java.time.Duration, strategy: DelayOverflowStrategy): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.delay(of.toScala, strategy))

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
      overFlowStrategy: DelayOverflowStrategy): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.delayWith(() => DelayStrategy.asScala(delayStrategyCreator.create()), overFlowStrategy))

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
  def drop(n: Long): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.drop(n))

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
  def dropWithin(duration: java.time.Duration): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.dropWithin(duration.toScala))

  /**
   * Emit elements while `p` returns `true`. Complete without emitting the first element for which
   * `p` returns `false`. If this is the first element, the result is empty.
   *
   * The stopping condition applies separately to each substream.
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
   * See also [[#limit limit]], [[#limitWeighted limitWeighted]], [[#takeUntil takeUntil]]
   */
  def takeWhile(p: function.Predicate[? >: Out]): SubFlow[In, Out, Mat] = takeWhile(p, inclusive = false)

  /**
   * Emit elements while `p` returns `true`. When `p` first returns `false`, emit that element
   * only if `inclusive` is `true`, then complete without waiting for another element.
   * This also applies to the first element.
   *
   * The stopping condition applies separately to each substream.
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
   */
  def takeWhile(p: function.Predicate[? >: Out], inclusive: Boolean): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.takeWhile(p.test, inclusive))

  /**
   * Emit elements up to and including the first element for which `p` returns `true`, then complete.
   * If the first element matches, emit just that element.
   *
   * The stopping condition applies separately to each substream.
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
   * See also [[#limit limit]], [[#limitWeighted limitWeighted]], `SubFlow.takeWhile`
   * @since 1.2.0
   */
  def takeUntil(p: function.Predicate[? >: Out]): SubFlow[In, Out, Mat] = new SubFlow(delegate.takeUntil(p.test))

  /**
   * Discard elements at the beginning of the stream while predicate is true.
   * All elements will be taken after predicate returns false first time.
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
   */
  def dropWhile(p: function.Predicate[? >: Out]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.dropWhile(p.test))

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
  def recover(pf: PartialFunction[Throwable, Out]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.recover(pf))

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
  def recover(clazz: Class[? <: Throwable], creator: function.Creator[? <: Out]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.recover {
      case elem if clazz.isInstance(elem) => creator.create()
    })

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
  def recover(clazz: Class[? <: Throwable], fallbackValue: Out): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.recover {
      case elem if clazz.isInstance(elem) => fallbackValue
    })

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
  def recover(p: function.Predicate[? >: Throwable], creator: function.Creator[? <: Out]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.recover {
      case elem if p.test(elem) => creator.create()
    })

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
  def recover(p: function.Predicate[? >: Throwable], fallbackValue: Out): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.recover {
      case elem if p.test(elem) => fallbackValue
    })

  /**
   * RecoverWith allows to switch to alternative Source on flow failure. It will stay in effect after
   * a failure has been recovered so that each time there is a failure it is fed into the `pf` and a new
   * Source may be materialized.
   *
   * Since the underlying failure signal onError arrives out-of-band, it might jump over existing elements.
   * This operator can recover the failure signal, but not the skipped elements, which will be dropped.
   *
   * Throwing an exception inside ``recoverWith`` _will_ be logged on ERROR level automatically.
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
  def recoverWith(
      pf: PartialFunction[Throwable, ? <: Graph[? <: SourceShape[? <: Out], NotUsed]])
      : SubFlow[In, Out, Mat @uncheckedVariance] =
    new SubFlow(delegate.recoverWith(pf.asInstanceOf[PartialFunction[Throwable, Graph[SourceShape[Out], NotUsed]]]))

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
      pf: PartialFunction[Throwable, ? <: Graph[? <: SourceShape[? <: Out], NotUsed]]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.recoverWithRetries(attempts,
      pf.asInstanceOf[PartialFunction[Throwable, Graph[SourceShape[Out], NotUsed]]]))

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
  def onErrorComplete(): SubFlow[In, Out, Mat] = onErrorComplete(classOf[Throwable])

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
  def onErrorComplete(clazz: Class[? <: Throwable]): SubFlow[In, Out, Mat] = onErrorComplete(ex => clazz.isInstance(ex))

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
  def onErrorComplete(predicate: function.Predicate[? >: Throwable]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.onErrorComplete {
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
  def onErrorContinue(errorConsumer: function.Procedure[? >: Throwable]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.onErrorContinue[Throwable](errorConsumer.apply))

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
  def onErrorContinue[T <: Throwable](clazz: Class[T],
      errorConsumer: function.Procedure[? >: Throwable]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.onErrorContinue(clazz.isInstance)(errorConsumer.apply))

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
      errorConsumer: function.Procedure[? >: Throwable]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.onErrorContinue(p.test)(errorConsumer.apply))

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
      fallback: function.Function[? >: Throwable, ? <: Graph[? <: SourceShape[? <: T], NotUsed]]): SubFlow[In, T, Mat] =
    new SubFlow(delegate.recoverWith {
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
  def onErrorResume[T >: Out](clazz: Class[? <: Throwable],
      fallback: function.Function[? >: Throwable, ? <: Graph[? <: SourceShape[? <: T], NotUsed]]): SubFlow[In, T, Mat] =
    new SubFlow(delegate.recoverWith {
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
      fallback: function.Function[? >: Throwable, ? <: Graph[? <: SourceShape[? <: T], NotUsed]]): SubFlow[In, T, Mat] =
    new SubFlow(delegate.recoverWith {
      case NonFatal(ex) if predicate.test(ex) => sourceGraph(fallback(ex))
    })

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
  def mapError(pf: PartialFunction[Throwable, Throwable]): SubFlow[In, Out, Mat @uncheckedVariance] =
    new SubFlow(delegate.mapError(pf))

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
  def mapError[E <: Throwable](
      clazz: Class[E],
      f: function.Function[? >: E, ? <: Throwable]): javadsl.SubFlow[In, Out, Mat @uncheckedVariance] =
    mapError {
      case err if clazz.isInstance(err) => f(clazz.cast(err))
    }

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
  def take(n: Long): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.take(n))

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
  def takeWithin(duration: java.time.Duration): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.takeWithin(duration.toScala))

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
   * see also [[SubFlow.conflate]] [[SubFlow.batch]] [[SubFlow.batchWeighted]]
   *
   * @param seed Provides the first state for a conflated value using the first unconsumed element as a start
   * @param aggregate Takes the currently aggregated value and the current pending element to produce a new aggregate
   */
  def conflateWithSeed[S](
      seed: function.Function[? >: Out, ? <: S],
      aggregate: function.Function2[? >: S, ? >: Out, ? <: S]): SubFlow[In, S, Mat] =
    new SubFlow(delegate.conflateWithSeed(seed.apply)(aggregate.apply))

  /**
   * Allows a faster upstream to progress independently of a slower subscriber by conflating elements into a summary
   * until the subscriber is ready to accept them. For example a conflate step might average incoming numbers if the
   * upstream publisher is faster.
   *
   * This version of conflate does not change the output type of the stream. See [[SubFlow.conflateWithSeed]] for a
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
   * see also [[SubFlow.conflateWithSeed]] [[SubFlow.batch]] [[SubFlow.batchWeighted]]
   *
   * @param aggregate Takes the currently aggregated value and the current pending element to produce a new aggregate
   */
  def conflate(aggregate: function.Function2[? >: Out, ? >: Out, ? <: Out]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.conflate(aggregate.apply))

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
   * See also [[SubFlow.conflate]], [[SubFlow.batchWeighted]]
   *
   * @param max maximum number of elements to batch before backpressuring upstream (must be positive non-zero)
   * @param seed Provides the first state for a batched value using the first unconsumed element as a start
   * @param aggregate Takes the currently batched value and the current pending element to produce a new aggregate
   */
  def batch[S](
      max: Long,
      seed: function.Function[? >: Out, ? <: S],
      aggregate: function.Function2[? >: S, ? >: Out, ? <: S]): SubFlow[In, S, Mat] =
    new SubFlow(delegate.batch(max, seed.apply)(aggregate.apply))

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
   * See also [[SubFlow.conflate]], [[SubFlow.batch]]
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
      aggregate: function.Function2[? >: S, ? >: Out, ? <: S]): SubFlow[In, S, Mat] =
    new SubFlow(delegate.batchWeighted(max, costFn.apply, seed.apply)(aggregate.apply))

  /**
   * Allows a faster downstream to progress independently of a slower upstream by extrapolating elements from an older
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
   * @see [[#extrapolate]] for a version that always preserves the original element and allows for an initial "startup"
   *                       element.
   */
  def expand[U](expander: function.Function[? >: Out, ? <: java.util.Iterator[U]]): SubFlow[In, U, Mat] =
    new SubFlow(delegate.expand(in => expander(in).asScala))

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
   *                    on the original, to be emitted in case downstream signals demand.
   * @see [[#expand]]
   */
  def extrapolate(
      extrapolator: function.Function[? >: Out @uncheckedVariance, ? <: java.util.Iterator[Out @uncheckedVariance]])
      : SubFlow[In, Out, Mat] =
    new SubFlow(delegate.extrapolate(in => extrapolator(in).asScala))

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
   *                    on the original, to be emitted in case downstream signals demand.
   * @param initial the initial element to be emitted, in case upstream is able to stall the entire stream.
   * @see [[#expand]]
   */
  def extrapolate(
      extrapolator: function.Function[? >: Out @uncheckedVariance, ? <: java.util.Iterator[Out @uncheckedVariance]],
      initial: Out @uncheckedVariance): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.extrapolate(in => extrapolator(in).asScala, Some(initial)))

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
  def buffer(size: Int, overflowStrategy: OverflowStrategy): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.buffer(size, overflowStrategy))

  /**
   * Within each substream, this operator emits one pair: a prefix of up to `n` elements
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
  def prefixAndTail(n: Int): SubFlow[
    In,
    pekko.japi.Pair[java.util.List[Out @uncheckedVariance], javadsl.Source[Out @uncheckedVariance, NotUsed]], Mat] =
    new SubFlow(delegate.prefixAndTail(n).map { case (taken, tail) => pekko.japi.Pair(taken.asJava, tail.asJava) })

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
      f: function.Function[? >: java.util.List[Out], ? <: javadsl.Flow[Out, Out2, Mat2]]): SubFlow[In, Out2, Mat] = {
    val newDelegate = delegate.flatMapPrefix(n)(seq => f(seq.asJava).asScala)
    new javadsl.SubFlow(newDelegate)
  }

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
  def flatMapConcat[T, M](
      f: function.Function[? >: Out, ? <: Graph[? <: SourceShape[? <: T], M]]): SubFlow[In, T, Mat] =
    new SubFlow(delegate.flatMapConcat(x => sourceGraph(f(x))))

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
  def flatMapConcat[T, M](
      parallelism: Int,
      f: function.Function[? >: Out, ? <: Graph[? <: SourceShape[? <: T], M]]): SubFlow[In, T, Mat] =
    new SubFlow(delegate.flatMapConcat(parallelism, x => sourceGraph(f(x))))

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
      : SubFlow[In, T, Mat] =
    new SubFlow(delegate.flatMapMerge(breadth, o => sourceGraph(f(o))))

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
  def switchMap[T, M](f: function.Function[? >: Out, ? <: Graph[? <: SourceShape[? <: T], M]]): SubFlow[In, T, Mat] =
    new SubFlow(delegate.switchMap(o => sourceGraph(f(o))))

  /**
   * Concatenate the given [[Source]] to this [[Flow]], meaning that once this
   * Flow’s input is exhausted and all result elements have been generated,
   * the Source’s elements will be produced.
   *
   * Note that the [[Source]] is materialized together with this Flow and is "detached" meaning it will
   * in effect behave as a one element buffer in front of both the sources, that eagerly demands an element on start
   * (so it can not be combined with `Source.lazy` to defer materialization of `that`).
   *
   * The second source is then kept from producing elements by asserting back-pressure until its time comes.
   *
   * When needing a concat operator that is not detached use [[#concatLazy]]
   *
   * '''Emits when''' element is available from current stream or from the given [[Source]] when current is completed
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' given [[Source]] completes
   *
   * '''Cancels when''' downstream cancels
   */
  def concat[M](that: Graph[? <: SourceShape[? <: Out], M]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.concat(sourceGraph(that)))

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
   * If this [[Flow]] gets upstream error - no elements from the given [[Source]] will be pulled.
   *
   * '''Emits when''' element is available from current stream or from the given [[Source]] when current is completed
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' given [[Source]] completes
   *
   * '''Cancels when''' downstream cancels
   */
  def concatLazy[M](that: Graph[? <: SourceShape[? <: Out], M]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.concatLazy(sourceGraph(that)))

  /**
   * Concatenate the given [[Source]]s to this [[Flow]], meaning that once this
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
   * If this [[Flow]] gets upstream error - no elements from the given [[Source]]s will be pulled.
   *
   * '''Emits when''' element is available from current stream or from the given [[Source]]s when current is completed
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' given all those [[Source]]s completes
   *
   * '''Cancels when''' downstream cancels
   */
  @varargs
  @SafeVarargs
  def concatAllLazy(those: Graph[? <: SourceShape[? <: Out], ?]*): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.concatAllLazy(those.map(sourceGraph(_)): _*))

  /**
   * Prepend the given [[Source]] to this [[Flow]], meaning that before elements
   * are generated from this Flow, the Source's elements will be produced until it
   * is exhausted, at which point Flow elements will start being produced.
   *
   * Note that the [[Source]] is materialized together with this Flow and is "detached" meaning
   * in effect behave as a one element buffer in front of both the sources, that eagerly demands an element on start
   * (so it can not be combined with `Source.lazy` to defer materialization of `that`).
   *
   * This flow will then be kept from producing elements by asserting back-pressure until its time comes.
   *
   * When needing a prepend operator that is not detached use [[#prependLazy]]
   *
   * '''Emits when''' element is available from the given [[Source]] or from current stream when the [[Source]] is completed
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' this [[Flow]] completes
   *
   * '''Cancels when''' downstream cancels
   */
  def prepend[M](that: Graph[? <: SourceShape[? <: Out], M]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.prepend(sourceGraph(that)))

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
  def prependLazy[M](that: Graph[? <: SourceShape[? <: Out], M]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.prependLazy(sourceGraph(that)))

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
  def orElse[M](secondary: Graph[? <: SourceShape[? <: Out], M]): javadsl.SubFlow[In, Out, Mat] =
    new SubFlow(delegate.orElse(sourceGraph(secondary)))

  /**
   * Attaches the given [[Sink]] to this [[Flow]], meaning that elements that passes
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
  def alsoTo(that: Graph[? <: SinkShape[? >: Out], ?]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.alsoTo(sinkGraph(that)))

  /**
   * Attaches the given [[Sink]] to this [[Flow]], meaning that elements that pass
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
  def alsoTo(that: Graph[? <: SinkShape[? >: Out], ?], propagateCancellation: Boolean): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.alsoTo(sinkGraph(that), propagateCancellation))

  /**
   * Attaches the given [[Sink]]s to this [[Flow]], meaning that elements that passes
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
  def alsoToAll(those: Graph[? <: SinkShape[? >: Out], ?]*): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.alsoToAll(those.map(sinkGraph(_)): _*))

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
  def divertTo(that: Graph[? <: SinkShape[? >: Out], ?], when: function.Predicate[? >: Out]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.divertTo(sinkGraph(that), when.test))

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
  def wireTap(that: Graph[? <: SinkShape[? >: Out], ?]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.wireTap(sinkGraph(that)))

  /**
   * Merge the given [[Source]] to this [[Flow]], emitting available elements from the inputs.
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
  def merge(that: Graph[? <: SourceShape[? <: Out], ?]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.merge(sourceGraph(that)))

  /**
   * Merge the given [[Source]]s to this [[Flow]], emitting available elements from the inputs.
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
      eagerComplete: Boolean): SubFlow[In, Out, Mat] = {
    import pekko.util.Collections._
    val seq = if (those ne null) those.collectToImmutableSeq {
      case source: Source[Out @unchecked, ?] => source.asScala
      case other                             => other
    }
    else Seq()
    new SubFlow(delegate.mergeAll(seq.map(sourceGraph(_)), eagerComplete))
  }

  /**
   * Interleave is a deterministic merge of the given [[Source]] with elements of this [[Flow]].
   * It first emits `segmentSize` number of elements from this flow to downstream, then - same amount for `that`
   * source, then repeat process.
   *
   * Example:
   * {{{
   * Source(List(1, 2, 3)).interleave(List(4, 5, 6, 7), 2) // 1, 2, 4, 5, 3, 6, 7
   * }}}
   *
   * After one of upstreams is complete than all the rest elements will be emitted from the second one
   *
   * If it gets error from one of upstreams - stream completes with failure.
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
  def interleave(that: Graph[? <: SourceShape[? <: Out], ?], segmentSize: Int): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.interleave(sourceGraph(that), segmentSize))

  /**
   * Interleave is a deterministic merge of the given [[Source]]s with elements of this [[Flow]].
   * It first emits `segmentSize` number of elements from this flow to downstream, then - same amount for `that`
   * source, then repeat process.
   *
   * If eagerClose is false and one of the upstreams complete the elements from the other upstream will continue passing
   * through the interleave operator. If eagerClose is true and one of the upstream complete interleave will cancel the
   * other upstream and complete itself.
   *
   * If it gets error from one of upstreams - stream completes with failure.
   *
   * '''Emits when''' element is available from the currently consumed upstream
   *
   * '''Backpressures when''' downstream backpressures. Signal to current
   * upstream, switch to next upstream when received `segmentSize` elements
   *
   * '''Completes when''' all upstreams complete if `eagerClose` is `false`, otherwise when any completes.
   *
   * '''Cancels when''' downstream cancels
   */
  def interleaveAll(
      @Nullable those: java.lang.Iterable[? <: Graph[? <: SourceShape[? <: Out], ? <: Any]],
      segmentSize: Int,
      eagerClose: Boolean): SubFlow[In, Out, Mat] = {
    import pekko.util.Collections._
    val seq = if (those ne null) those.collectToImmutableSeq {
      case source: Source[Out @unchecked, ?] => source.asScala
      case other                             => other
    }
    else Seq()
    new SubFlow(delegate.interleaveAll(seq.map(sourceGraph(_)), segmentSize, eagerClose))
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
      eagerComplete: Boolean): javadsl.SubFlow[In, java.util.List[Out], Mat] =
    new SubFlow(delegate.mergeLatest(sourceGraph(that), eagerComplete).map(_.asJava))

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
      eagerComplete: Boolean): javadsl.SubFlow[In, Out, Mat] =
    new SubFlow(delegate.mergePreferred(sourceGraph(that), preferred, eagerComplete))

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
      eagerComplete: Boolean): javadsl.SubFlow[In, Out, Mat] =
    new SubFlow(delegate.mergePrioritized(sourceGraph(that), leftPriority, rightPriority, eagerComplete))

  /**
   * Merge the given [[Source]] to this [[Flow]], taking elements as they arrive from input streams,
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
  def mergeSorted[M](that: Graph[? <: SourceShape[? <: Out], M], comp: Comparator[Out]): javadsl.SubFlow[In, Out, Mat] =
    new SubFlow(delegate.mergeSorted(sourceGraph(that))(Ordering.comparatorToOrdering(comp)))

  /**
   * Combine the elements of current [[Flow]] and the given [[Source]] into a stream of tuples.
   *
   * '''Emits when''' all of the inputs has an element available
   *
   * '''Backpressures when''' downstream backpressures
   *
   * '''Completes when''' any upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def zip[T](source: Graph[? <: SourceShape[? <: T], ?]): SubFlow[In, pekko.japi.Pair[Out @uncheckedVariance, T], Mat] =
    new SubFlow(delegate.zip(sourceGraph(source)).map { case (o, t) => pekko.japi.Pair.create(o, t) })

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
  def zipAll[U, A >: Out](
      that: Graph[? <: SourceShape[? <: U], ?],
      thisElem: A,
      thatElem: U): SubFlow[In, pekko.japi.Pair[A, U], Mat] =
    new SubFlow(delegate.zipAll(sourceGraph(that), thisElem, thatElem).map { case (a, u) => Pair.create(a, u) })

  /**
   * Combine the elements of current [[Flow]] and the given [[Source]] into a stream of tuples, picking always the latest element of each.
   *
   * '''Emits when''' all of the inputs have at least an element available, and then each time an element becomes
   *                  available on either of the inputs
   *
   * '''Backpressures when''' downstream backpressures. Even with downstream demand, the stage may stop pulling
   * an input that has supplied a value while it waits for another input's first value.
   *
   * '''Completes when''' any upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def zipLatest[T](
      source: Graph[? <: SourceShape[? <: T], ?]): SubFlow[In, pekko.japi.Pair[Out @uncheckedVariance, T], Mat] =
    new SubFlow(delegate.zipLatest(sourceGraph(source)).map { case (o, t) => pekko.japi.Pair.create(o, t) })

  /**
   * Put together the elements of current [[Flow]] and the given [[Source]]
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
      combine: function.Function2[? >: Out, ? >: Out2, ? <: Out3]): SubFlow[In, Out3, Mat] =
    new SubFlow(delegate.zipWith[Out2, Out3](sourceGraph(that))(combinerToScala(combine)))

  /**
   * Put together the elements of current [[Flow]] and the given [[Source]]
   * into a stream of combined elements using a combiner function, picking always the latest element of each.
   *
   * '''Emits when''' all of the inputs have at least an element available, and then each time an element becomes
   *                  available on either of the inputs
   *
   * '''Backpressures when''' downstream backpressures. Even with downstream demand, the stage may stop pulling
   * an input that has supplied a value while it waits for another input's first value.
   *
   * '''Completes when''' any upstream completes
   *
   * '''Cancels when''' downstream cancels
   */
  def zipLatestWith[Out2, Out3](
      that: Graph[? <: SourceShape[? <: Out2], ?],
      combine: function.Function2[? >: Out, ? >: Out2, ? <: Out3]): SubFlow[In, Out3, Mat] =
    new SubFlow(delegate.zipLatestWith[Out2, Out3](sourceGraph(that))(combinerToScala(combine)))

  /**
   * Combine the elements of current [[Flow]] into a stream of tuples consisting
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
  def zipWithIndex: SubFlow[In, pekko.japi.Pair[Out @uncheckedVariance, java.lang.Long], Mat] =
    new SubFlow(delegate.via(
      ZipWithIndexJava.asInstanceOf[Graph[FlowShape[Out, Pair[Out, java.lang.Long]], NotUsed]]))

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
  def initialTimeout(timeout: java.time.Duration): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.initialTimeout(timeout.toScala))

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
  def completionTimeout(timeout: java.time.Duration): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.completionTimeout(timeout.toScala))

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
  def idleTimeout(timeout: java.time.Duration): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.idleTimeout(timeout.toScala))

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
  def backpressureTimeout(timeout: java.time.Duration): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.backpressureTimeout(timeout.toScala))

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
  def keepAlive(maxIdle: java.time.Duration, injectedElem: function.Creator[? <: Out]): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.keepAlive(maxIdle.toScala, () => injectedElem.create()))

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
  def throttle(elements: Int, per: java.time.Duration): javadsl.SubFlow[In, Out, Mat] =
    new SubFlow(delegate.throttle(elements, per.toScala))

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
      mode: ThrottleMode): javadsl.SubFlow[In, Out, Mat] =
    new SubFlow(delegate.throttle(elements, per.toScala, maximumBurst, mode))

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
      costCalculation: function.Function[? >: Out, Integer]): javadsl.SubFlow[In, Out, Mat] =
    new SubFlow(delegate.throttle(cost, per.toScala, costCalculation.apply))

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
      mode: ThrottleMode): javadsl.SubFlow[In, Out, Mat] =
    new SubFlow(delegate.throttle(cost, per.toScala, maximumBurst, costCalculation.apply, mode))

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
  def detach: javadsl.SubFlow[In, Out, Mat] = new SubFlow(delegate.detach)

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
  def initialDelay(delay: java.time.Duration): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.initialDelay(delay.toScala))

  /**
   * Change the attributes of this [[Source]] to the given ones and seal the list
   * of attributes. This means that further calls will not be able to remove these
   * attributes, but instead add new ones. Note that this
   * operation has no effect on an empty Flow (because the attributes apply
   * only to the contained processing operators).
   */
  def withAttributes(attr: Attributes): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.withAttributes(attr))

  /**
   * Add the given attributes to this Source. Further calls to `withAttributes`
   * will not remove these attributes. Note that this
   * operation has no effect on an empty Flow (because the attributes apply
   * only to the contained processing operators).
   */
  def addAttributes(attr: Attributes): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.addAttributes(attr))

  /**
   * Add a ``name`` attribute to this Flow.
   */
  def named(name: String): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.named(name))

  /**
   * Put an asynchronous boundary around this `SubFlow`
   */
  def async: SubFlow[In, Out, Mat] =
    new SubFlow(delegate.async)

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
      : SubFlow[In, Out, Mat] =
    new SubFlow(delegate.log(name, e => extract.apply(e))(log))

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
  def log(name: String, extract: function.Function[? >: Out, Any]): SubFlow[In, Out, Mat] =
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
  def log(name: String, @Nullable log: LoggingAdapter): SubFlow[In, Out, Mat] =
    this.log(name, ConstantFun.javaIdentityFunction[Out], log)

  /**
   * Logs elements flowing through the stream as well as completion and erroring.
   *
   * By default element and completion signals are logged on debug level, and errors are logged on Error level.
   * This can be adjusted according to your needs by providing a custom [[Attributes.LogLevels]] attribute on the given Flow.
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
  def log(name: String): SubFlow[In, Out, Mat] =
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
      @Nullable log: MarkerLoggingAdapter): SubFlow[In, Out, Mat] =
    new SubFlow(delegate.logWithMarker(name, e => marker.apply(e), e => extract.apply(e))(log))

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
      extract: function.Function[? >: Out, Any]): SubFlow[In, Out, Mat] =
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
      @Nullable log: MarkerLoggingAdapter): SubFlow[In, Out, Mat] =
    this.logWithMarker(name, marker, ConstantFun.javaIdentityFunction[Out], log)

  /**
   * Logs elements flowing through the stream as well as completion and erroring.
   *
   * By default element and completion signals are logged on debug level, and errors are logged on Error level.
   * This can be adjusted according to your needs by providing a custom [[Attributes.LogLevels]] attribute on the given Flow.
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
  def logWithMarker(name: String, marker: function.Function[? >: Out, ? <: LogMarker]): SubFlow[In, Out, Mat] =
    this.logWithMarker(name, marker, ConstantFun.javaIdentityFunction[Out], null)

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
      emitOnTimer: Optional[Pair[function.Predicate[Agg], java.time.Duration]])
      : javadsl.SubFlow[In, Emit, Mat] = {
    import scala.jdk.OptionConverters._
    new SubFlow(delegate.aggregateWithBoundary(() => allocate.create())(
      aggregate = (agg, out) => aggregate.apply(agg, out).toScala,
      harvest = agg => harvest.apply(agg),
      emitOnTimer = emitOnTimer.toScala.map {
        case Pair(predicate, duration) => (agg => predicate.test(agg), duration.toScala)
      }))
  }

}
