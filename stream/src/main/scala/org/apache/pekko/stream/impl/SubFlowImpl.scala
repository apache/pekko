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

package org.apache.pekko.stream.impl

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.stream._
import pekko.stream.scaladsl._

/**
 * INTERNAL API
 */
@InternalApi private[pekko] object SubFlowImpl {
  trait MergeBack[In, F[+_]] {
    def apply[T](f: Flow[In, T, NotUsed], breadth: Int): F[T]
  }

  trait ConcatBack[In, F[+_]] {
    def apply[T](f: Flow[In, T, NotUsed], parallelism: Int): F[T]
  }
}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] class SubFlowImpl[In, Out, Mat, F[+_], C](
    val subFlow: Flow[In, Out, NotUsed],
    mergeBackFunction: SubFlowImpl.MergeBack[In, F],
    finishFunction: Sink[In, NotUsed] => C,
    concatBackFunction: SubFlowImpl.ConcatBack[In, F])
    extends SubFlow[Out, Mat, F, C] {

  def this(
      subFlow: Flow[In, Out, NotUsed],
      mergeBackFunction: SubFlowImpl.MergeBack[In, F],
      finishFunction: Sink[In, NotUsed] => C) =
    this(
      subFlow,
      mergeBackFunction,
      finishFunction,
      new SubFlowImpl.ConcatBack[In, F] {
        override def apply[T](f: Flow[In, T, NotUsed], parallelism: Int): F[T] =
          throw new UnsupportedOperationException("concatSubstreams(parallelism) requires a ConcatBack implementation")
      })

  override def via[T, Mat2](flow: Graph[FlowShape[Out, T], Mat2]): Repr[T] =
    new SubFlowImpl[In, T, Mat, F, C](subFlow.via(flow), mergeBackFunction, finishFunction, concatBackFunction)

  override def withAttributes(attr: Attributes): SubFlow[Out, Mat, F, C] =
    new SubFlowImpl[In, Out, Mat, F, C](
      subFlow.withAttributes(attr),
      mergeBackFunction,
      finishFunction,
      concatBackFunction)

  override def addAttributes(attr: Attributes): SubFlow[Out, Mat, F, C] =
    new SubFlowImpl[In, Out, Mat, F, C](
      subFlow.addAttributes(attr),
      mergeBackFunction,
      finishFunction,
      concatBackFunction)

  override def named(name: String): SubFlow[Out, Mat, F, C] =
    new SubFlowImpl[In, Out, Mat, F, C](subFlow.named(name), mergeBackFunction, finishFunction, concatBackFunction)

  override def async: Repr[Out] =
    new SubFlowImpl[In, Out, Mat, F, C](subFlow.async, mergeBackFunction, finishFunction, concatBackFunction)

  override def mergeSubstreamsWithParallelism(breadth: Int): F[Out] = mergeBackFunction(subFlow, breadth)

  override def concatSubstreams(parallelism: Int): F[Out] = {
    require(parallelism >= 1, "parallelism must be >= 1")
    if (parallelism == 1) concatSubstreams else concatBackFunction(subFlow, parallelism)
  }

  def to[M](sink: Graph[SinkShape[Out], M]): C = finishFunction(subFlow.to(sink))
}
