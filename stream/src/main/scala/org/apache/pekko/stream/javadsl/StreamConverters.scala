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

package org.apache.pekko.stream.javadsl

import java.io.{ InputStream, OutputStream }
import java.util.concurrent.CompletionStage
import java.util.stream.Collector

import scala.jdk.DurationConverters._

import org.apache.pekko
import pekko.NotUsed
import pekko.japi.function
import pekko.stream.IOResult
import pekko.stream.scaladsl.SinkToCompletionStage
import pekko.stream.scaladsl.SourceToCompletionStage
import pekko.stream.{ javadsl, scaladsl }
import pekko.util.ByteString

/**
 * Converters for interacting with the blocking `java.io` streams APIs and Java 8 Streams
 */
object StreamConverters {

  /**
   * Sink which writes incoming [[pekko.util.ByteString]]s to an [[OutputStream]] created by the given function.
   *
   * Materializes a [[CompletionStage]] of [[IOResult]] that reports the number of bytes written to the [[OutputStream]] at stream completion,
   * and a possible exception if IO operation was not completed successfully.
   *
   * You can configure the default dispatcher for this [[Sink]] by changing the `pekko.stream.materializer.blocking-io-dispatcher` or
   * set it for a given [[Sink]] by using [[pekko.stream.ActorAttributes]].
   *
   * This method uses no auto flush for the [[java.io.OutputStream]] @see [[#fromOutputStream(function.Creator, Boolean)]] if you want to override it.
   *
   * The [[OutputStream]] will be closed when the stream flowing into this [[Sink]] is completed. The [[Sink]]
   * will cancel the stream when the [[OutputStream]] is no longer writable.
   *
   * @param f A Creator which creates an OutputStream to write to
   */
  def fromOutputStream(f: function.Creator[? <: OutputStream]): javadsl.Sink[ByteString, CompletionStage[IOResult]] =
    fromOutputStream(f, autoFlush = false)

  /**
   * Sink which writes incoming [[pekko.util.ByteString]]s to an [[OutputStream]] created by the given function.
   *
   * Materializes a [[CompletionStage]] of [[IOResult]] that reports the number of bytes written to the [[OutputStream]] at stream completion,
   * and a possible exception if IO operation was not completed successfully.
   *
   * You can configure the default dispatcher for this [[Sink]] by changing the `pekko.stream.materializer.blocking-io-dispatcher` or
   * set it for a given [[Sink]] by using [[pekko.stream.ActorAttributes]].
   *
   * The [[OutputStream]] will be closed when the stream flowing into this [[Sink]] is completed. The [[Sink]]
   * will cancel the stream when the [[OutputStream]] is no longer writable.
   *
   * @param f A Creator which creates an OutputStream to write to
   * @param autoFlush If true the OutputStream will be flushed whenever a byte array is written
   */
  def fromOutputStream(
      f: function.Creator[? <: OutputStream],
      autoFlush: Boolean): javadsl.Sink[ByteString, CompletionStage[IOResult]] =
    new Sink(scaladsl.StreamConverters.fromOutputStream(() => f.create(), autoFlush).toCompletionStage())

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
   * The default read timeout is 5 seconds. Use `asInputStream(Duration)` to change it.
   */
  def asInputStream(): Sink[ByteString, InputStream] = new Sink(scaladsl.StreamConverters.asInputStream())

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
   * @param readTimeout timeout for each wait for initialization or data
   */
  def asInputStream(readTimeout: java.time.Duration): Sink[ByteString, InputStream] =
    new Sink(scaladsl.StreamConverters.asInputStream(readTimeout.toScala))

  /**
   * Creates a Source from a [[java.io.InputStream]] created by the given function.
   * Emitted elements are up to `chunkSize` sized [[pekko.util.ByteString]] elements.
   * The actual size of the emitted elements depends on how much data the underlying
   * [[java.io.InputStream]] returns on each read invocation. Such chunks will
   * never be larger than chunkSize though.
   *
   * You can configure the default dispatcher for this Source by changing the `pekko.stream.materializer.blocking-io-dispatcher` or
   * set it for a given Source by using [[pekko.stream.ActorAttributes]].
   *
   * It materializes a [[CompletionStage]] of [[IOResult]] containing the number of bytes read from the source file upon completion,
   * and a possible exception if IO operation was not completed successfully. Note that bytes having been read by the source does
   * not give any guarantee that the bytes were seen by downstream stages.
   *
   * The created [[InputStream]] will be closed when the [[Source]] is cancelled.
   */
  def fromInputStream(
      in: function.Creator[? <: InputStream],
      chunkSize: Int): javadsl.Source[ByteString, CompletionStage[IOResult]] =
    new Source(scaladsl.StreamConverters.fromInputStream(() => in.create(), chunkSize).toCompletionStage())

  /**
   * Creates a Source from a [[java.io.InputStream]] created by the given function.
   * Emitted elements are up to 8192 bytes sized [[pekko.util.ByteString]] elements.
   * The actual size of the emitted elements depends on how much data the underlying
   * [[java.io.InputStream]] returns on each read invocation. Such chunks will
   * never be larger than chunkSize though.
   *
   * You can configure the default dispatcher for this Source by changing the `pekko.stream.materializer.blocking-io-dispatcher` or
   * set it for a given Source by using [[pekko.stream.ActorAttributes]].
   *
   * It materializes a [[CompletionStage]] of [[IOResult]] containing the number of bytes read from the source file upon completion,
   * and a possible exception if IO operation was not completed successfully.
   *
   * The created [[InputStream]] will be closed when the [[Source]] is cancelled.
   */
  def fromInputStream(in: function.Creator[? <: InputStream]): javadsl.Source[ByteString, CompletionStage[IOResult]] =
    fromInputStream(in, 8192)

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
   * @param writeTimeout timeout for each wait for buffer space or stage feedback
   */
  def asOutputStream(writeTimeout: java.time.Duration): javadsl.Source[ByteString, OutputStream] =
    new Source(scaladsl.StreamConverters.asOutputStream(writeTimeout.toScala))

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
   * The default write timeout is 5 seconds. Use `asOutputStream(Duration)` to change it.
   */
  def asOutputStream(): javadsl.Source[ByteString, OutputStream] =
    new Source(scaladsl.StreamConverters.asOutputStream())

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
   * try-with-resources, even after a short-circuit or an exception in the Java stream. Closing
   * cancels the upstream if it is still active.
   */
  def asJavaStream[T](): Sink[T, java.util.stream.Stream[T]] = new Sink(scaladsl.StreamConverters.asJavaStream())

  /**
   * Creates a source that wraps a Java stream. Pass a supplier that returns a fresh stream when called.
   * When this source runs as its own stage, it advances the Java stream on demand at that stage.
   * Other operators or asynchronous boundaries may prefetch.
   *
   * Example usage: `Source.fromJavaStream(() -> IntStream.rangeClosed(1, 10))`
   *
   * You can use [[Source.async]] to create asynchronous boundaries between synchronous java stream
   * and the rest of flow.
   */
  def fromJavaStream[O, S <: java.util.stream.BaseStream[O, S]](
      stream: function.Creator[? <: java.util.stream.BaseStream[O, S]]): javadsl.Source[O, NotUsed] =
    new Source(scaladsl.StreamConverters.fromJavaStream(stream.create _))

  /**
   * Creates a sink which materializes into a ``CompletionStage`` which will be completed with a result of the Java 8 ``Collector``
   * transformation and reduction operations. This allows usage of Java 8 streams transformations for reactive streams.
   * The Collector`` will trigger demand downstream. Elements emitted through the stream will be accumulated into a mutable
   * result container, optionally transformed into a final representation after all input elements have been processed.
   * The ``Collector`` can also do reduction at the end. Reduction processing is performed sequentially
   *
   * Note that a flow can be materialized multiple times, so the function producing the ``Collector`` must be able
   * to handle multiple invocations.
   */
  def javaCollector[T, R](collector: function.Creator[? <: Collector[T, ? <: Any, R]]): Sink[T, CompletionStage[R]] =
    new Sink(scaladsl.StreamConverters.javaCollector[T, R](() => collector.create()).toCompletionStage())

  /**
   * Creates a sink which materializes into a ``CompletionStage`` which will be completed with a result of the Java 8 ``Collector``
   * transformation and reduction operations. This allows usage of Java 8 streams transformations for reactive streams.
   * The ``Collector`` will trigger demand downstream. Elements emitted through the stream will be accumulated into a mutable
   * result container, optionally transformed into a final representation after all input elements have been processed.
   * ``Collector`` can also do reduction at the end. Reduction processing is performed in parallel based on graph ``Balance``.
   *
   * Note that a flow can be materialized multiple times, so the function producing the ``Collector`` must be able
   * to handle multiple invocations.
   */
  def javaCollectorParallelUnordered[T, R](parallelism: Int,
      collector: function.Creator[? <: Collector[T, ? <: Any, R]]): Sink[T, CompletionStage[R]] =
    new Sink(
      scaladsl.StreamConverters
        .javaCollectorParallelUnordered[T, R](parallelism)(() => collector.create())
        .toCompletionStage())

}
