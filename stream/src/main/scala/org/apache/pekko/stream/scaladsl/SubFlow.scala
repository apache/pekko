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

package org.apache.pekko.stream.scaladsl

import scala.annotation.unchecked.uncheckedVariance

import org.apache.pekko
import pekko.annotation.DoNotInherit
import pekko.stream._

/**
 * A “stream of streams” sub-flow of data elements, e.g. produced by `groupBy`.
 * SubFlows cannot contribute to the super-flow’s materialized value since they
 * are materialized later, during the runtime of the flow graph processing.
 *
 * Not for user extension
 */
@DoNotInherit
trait SubFlow[+Out, +Mat, +F[+_], C] extends FlowOps[Out, Mat] {

  override type Repr[+T] = SubFlow[T, Mat @uncheckedVariance, F @uncheckedVariance, C @uncheckedVariance]
  override type Closed = C

  /**
   * Attach a [[Sink]] to each sub-flow, closing the overall Graph that is being
   * constructed.
   *
   * Note that attributes set on the returned graph, including async boundaries are now for the entire graph and not
   * the `SubFlow`. for example `async` will not have any effect as the returned graph is the entire, closed graph.
   */
  def to[M](sink: Graph[SinkShape[Out], M]): C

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
  def mergeSubstreams: F[Out] = mergeSubstreamsWithParallelism(Int.MaxValue)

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
  def mergeSubstreamsWithParallelism(parallelism: Int): F[Out]

  /**
   * Flatten the sub-flows back into the super-flow by concatenating them.
   * This is usually a bad idea when combined with `groupBy` since it can
   * easily lead to deadlock—the concatenation does not consume from the second
   * substream until the first has finished and the `groupBy` operator will get
   * back-pressure from the second stream.
   *
   * This is identical in effect to `mergeSubstreamsWithParallelism(1)`.
   */
  def concatSubstreams: F[Out] = mergeSubstreamsWithParallelism(1)

  /**
   * Flatten the sub-flows back into the super-flow by concatenating them in substream order
   * while allowing up to `parallelism` substreams to be materialized and run concurrently.
   *
   * Elements from substream `n + 1` are not emitted until substream `n` has completed,
   * preserving strict substream ordering while allowing asynchronous or buffered work
   * inside up to `parallelism` substreams to overlap.
   *
   * WARNING: Like `concatSubstreams`, this is usually a bad idea when combined with `groupBy`
   * because it can still deadlock even when `parallelism >= maxSubstreams` — elements produced
   * by a non-head group are held back until the head group completes, which can back-pressure
   * `groupBy` and stall the head group. Prefer this operator with `splitWhen` or `splitAfter`.
   *
   * When `parallelism == 1`, this is equivalent to `concatSubstreams`.
   *
   * @since 2.1.0
   */
  def concatSubstreams(parallelism: Int): F[Out] =
    throw new UnsupportedOperationException("concatSubstreams(parallelism) is not implemented by this SubFlow")
}
