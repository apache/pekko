/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.stream.scaladsl

import java.io.{ InputStream, OutputStream }
import java.util.Spliterators
import java.util.stream.{ Collector, StreamSupport }

import scala.concurrent.duration.Duration._
import scala.concurrent.duration._
import scala.concurrent.{ Await, Future }

import org.apache.pekko
import pekko.NotUsed
import pekko.stream.impl.Stages.DefaultAttributes
import pekko.stream.impl._
import pekko.stream.impl.io.{ InputStreamSinkStage, InputStreamSource, OutputStreamGraphStage, OutputStreamSourceStage }
import pekko.stream.{ Attributes, IOResult, SinkShape }
import pekko.util.ByteString

/**
 * Converters for interacting with the blocking `java.io` streams APIs and Java 8 Streams
 */
object StreamConverters {

  /**
   * Creates a Source from an [[InputStream]] created by the given function.
   * Emitted elements are up to `chunkSize` sized [[pekko.util.ByteString]] elements.
   * The actual size of the emitted elements depends on how much data the underlying
   * [[java.io.InputStream]] returns on each read invocation. Such chunks will
   * never be larger than chunkSize though.
   *
   * You can configure the default dispatcher for this Source by changing the `pekko.stream.materializer.blocking-io-dispatcher` or
   * set it for a given Source by using [[pekko.stream.ActorAttributes]].
   *
   * It materializes a [[Future]] of [[IOResult]] containing the number of bytes read from the source file upon completion,
   * and a possible exception if IO operation was not completed successfully. Note that bytes having been read by the source does
   * not give any guarantee that the bytes were seen by downstream stages.
   *
   * The created [[InputStream]] will be closed when the [[Source]] is cancelled.
   *
   * @param in a function which creates the InputStream to read from
   * @param chunkSize the size of each read operation, defaults to 8192
   */
  def fromInputStream(in: () => InputStream, chunkSize: Int = 8192): Source[ByteString, Future[IOResult]] = {
    Source.fromGraph(new InputStreamSource(in, chunkSize))
  }

  /**
   * Creates a source that materializes a blocking [[java.io.OutputStream]]. Use `Attributes.inputBuffer`
   * to configure buffering.
   *
   * A write can block the calling thread waiting for buffer space and stage feedback. Closing the output
   * can also wait for the stage. The source inherits the stream dispatcher by default; changing it does not
   * move either call. After materialization, use a separate executor suited to blocking work, not a callback
   * needed for stream progress.
   *
   * A successful write does not confirm downstream processing. Closing the output completes the source
   * after buffered data is emitted. Downstream cancellation stops further writes.
   *
   * @param writeTimeout timeout for each wait for buffer space or stage feedback, default 5 seconds
   */
  def asOutputStream(writeTimeout: FiniteDuration = 5.seconds): Source[ByteString, OutputStream] =
    Source.fromGraph(new OutputStreamSourceStage(writeTimeout))

  /**
   * Creates a Sink which writes incoming [[pekko.util.ByteString]]s to an [[OutputStream]] created by the given function.
   *
   * Materializes a [[Future]] of [[IOResult]] that reports the number of bytes written to the [[OutputStream]] at stream completion,
   * and a possible exception if IO operation was not completed successfully.
   *
   * You can configure the default dispatcher for this [[Sink]] by changing the `pekko.stream.materializer.blocking-io-dispatcher` or
   * set it for a given [[Sink]] by using [[pekko.stream.ActorAttributes]].
   * If `autoFlush` is true the OutputStream will be flushed whenever a byte array is written, defaults to false.
   *
   * The [[OutputStream]] will be closed when the stream flowing into this [[Sink]] is completed. The [[Sink]]
   * will cancel the stream when the [[OutputStream]] is no longer writable.
   */
  def fromOutputStream(out: () => OutputStream, autoFlush: Boolean = false): Sink[ByteString, Future[IOResult]] =
    Sink.fromGraph(new OutputStreamGraphStage(out, autoFlush))

  /**
   * Creates a sink that materializes a blocking [[java.io.InputStream]]. It can pull and buffer data
   * before the first read. Use `Attributes.inputBuffer` to configure buffering.
   *
   * A read can block the calling thread until initialization or data arrives. The sink inherits the stream
   * dispatcher by default; changing it does not move the read. After materialization, use a separate
   * executor suited to blocking work, not a callback needed for stream progress.
   *
   * After normal completion, reads reach end of input once buffered data is drained.
   * Closing the input cancels a running sink.
   *
   * @param readTimeout timeout for each wait for initialization or data, default 5 seconds
   */
  def asInputStream(readTimeout: FiniteDuration = 5.seconds): Sink[ByteString, InputStream] =
    Sink.fromGraph(new InputStreamSinkStage(readTimeout))

  /**
   * Creates a sink which materializes into a ``Future`` which will be completed with result of the Java 8 ``Collector`` transformation
   * and reduction operations. This allows usage of Java 8 streams transformations for reactive streams. The ``Collector`` will trigger
   * demand downstream. Elements emitted through the stream will be accumulated into a mutable result container, optionally transformed
   * into a final representation after all input elements have been processed. The ``Collector`` can also do reduction
   * at the end. Reduction processing is performed sequentially
   *
   * Note that a flow can be materialized multiple times, so the function producing the ``Collector`` must be able
   * to handle multiple invocations.
   */
  def javaCollector[T, R](collectorFactory: () => java.util.stream.Collector[T, ? <: Any, R]): Sink[T, Future[R]] =
    Flow[T]
      .fold {
        new FirstCollectorState[T,
          R](collectorFactory.asInstanceOf[() => java.util.stream.Collector[T, Any, R]]): CollectorState[
          T, R]
      } { (state, elem) =>
        state.update(elem)
      }
      .map(state => state.finish())
      .toMat(Sink.head)(Keep.right)
      .withAttributes(DefaultAttributes.javaCollector)

  /**
   * Creates a sink which materializes into a ``Future`` which will be completed with result of the Java 8 ``Collector`` transformation
   * and reduction operations. This allows usage of Java 8 streams transformations for reactive streams. The ``Collector`` will trigger demand
   * downstream. Elements emitted through the stream will be accumulated into a mutable result container, optionally transformed
   * into a final representation after all input elements have been processed. The ``Collector`` can also do reduction
   * at the end. Reduction processing is performed in parallel based on graph ``Balance``.
   *
   * Note that a flow can be materialized multiple times, so the function producing the ``Collector`` must be able
   * to handle multiple invocations.
   */
  def javaCollectorParallelUnordered[T, R](parallelism: Int)(
      collectorFactory: () => java.util.stream.Collector[T, ? <: Any, R]): Sink[T, Future[R]] = {
    if (parallelism == 1) javaCollector[T, R](collectorFactory)
    else {
      Sink
        .fromGraph(GraphDSL.createGraph(Sink.head[R]) { implicit b => sink =>
          import GraphDSL.Implicits._
          val factory = collectorFactory.asInstanceOf[() => Collector[T, Any, R]]
          val balance = b.add(Balance[T](parallelism))
          val merge = b.add(Merge[CollectorState[T, R]](parallelism))

          for (i <- 0 until parallelism) {
            val worker = Flow[T]
              .fold(new FirstCollectorState(factory): CollectorState[T, R]) { (state, elem) =>
                state.update(elem)
              }
              .async

            balance.out(i) ~> worker ~> merge.in(i)
          }

          merge.out
            .fold(new FirstReducerState(factory): ReducerState[T, R]) { (state, elem) =>
              state.update(elem.accumulated())
            }
            .map(state => state.finish()) ~> sink.in

          SinkShape(balance.in)
        })
        .withAttributes(DefaultAttributes.javaCollectorParallelUnordered)
    }
  }

  /**
   * Creates a sink that materializes into a sequential Java [[java.util.stream.Stream]].
   *
   * Traversing the Java stream may block the calling thread while waiting for elements from upstream.
   * Wait for materialization to return before traversing the Java stream. Do not traverse it in a
   * `mapMaterializedValue` callback, which runs during materialization.
   * Do not consume it on a dispatcher that must also run the upstream. The sink stage uses the dispatcher
   * configured by `pekko.stream.materializer.blocking-io-dispatcher` by default, but this does not move
   * Java stream traversal to that dispatcher.
   *
   * An upstream failure is propagated to the Java consumer. Always close the Java stream, for example with
   * `scala.util.Using.resource`, even after a short-circuit or an exception in the Java stream. Closing
   * cancels the upstream if it is still active.
   */
  def asJavaStream[T](): Sink[T, java.util.stream.Stream[T]] = {
    // TODO removing the QueueSink name, see issue #22523
    Sink
      .fromGraph(new QueueSink[T](1).withAttributes(Attributes.none))
      .mapMaterializedValue(queue =>
        StreamSupport
          .stream(
            Spliterators.spliteratorUnknownSize(
              new java.util.Iterator[T] {
                var nextElementFuture: Future[Option[T]] = queue.pull()
                var nextElement: Option[T] = _

                override def hasNext: Boolean = {
                  nextElement = Await.result(nextElementFuture, Inf)
                  nextElement.isDefined
                }

                override def next(): T = {
                  val next = nextElement.get
                  nextElementFuture = queue.pull()
                  next
                }
              },
              0),
            false)
          .onClose(() => queue.cancel()))
      .withAttributes(DefaultAttributes.asJavaStream)
  }

  /**
   * Creates a source that wraps a Java stream. Pass a supplier that returns a fresh stream when called.
   * When this source runs as its own stage, it advances the Java stream on demand at that stage.
   * Other operators or asynchronous boundaries may prefetch.
   *
   * Example usage: `StreamConverters.fromJavaStream(() => IntStream.rangeClosed(1, 10))`
   *
   * You can use [[Source.async]] to create asynchronous boundaries between synchronous Java ``Stream``
   * and the rest of flow.
   */
  def fromJavaStream[T, S <: java.util.stream.BaseStream[T, S]](
      stream: () => java.util.stream.BaseStream[T, S]): Source[T, NotUsed] =
    Source.fromGraph(new JavaStreamSource[T, S](stream)).withAttributes(DefaultAttributes.fromJavaStream)
}
