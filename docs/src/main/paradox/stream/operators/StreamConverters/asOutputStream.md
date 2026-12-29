<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# StreamConverters.asOutputStream

Create a source that materializes into an `OutputStream`.

@ref[Additional Sink and Source converters](../index.md#additional-sink-and-source-converters)

## Signature

@apidoc[StreamConverters.asOutputStream](StreamConverters$) { scala="#asOutputStream(writeTimeout:scala.concurrent.duration.FiniteDuration):org.apache.pekko.stream.scaladsl.Source[org.apache.pekko.util.ByteString,java.io.OutputStream]" java="#asOutputStream(java.time.Duration)" }

## Description

Writes to the materialized `OutputStream` feed bytes into the source. A write can block the
**calling thread** waiting for buffer space and for the stage to process the write. Closing the
output can also wait for the stage. Use `Attributes.inputBuffer` to configure buffering.

The source inherits the stream dispatcher by default. Changing it does not move calls made on the
`OutputStream`. Run the stream first, then write and close on an application executor suited to
blocking work, not in `mapMaterializedValue` or a callback needed for stream progress.

A successful write does not mean downstream has processed the bytes. Closing the output completes the
source after buffered data is emitted. The output is no longer writable after downstream cancellation.

## Reactive Streams semantics

@@@div { .callout }
**emits** written bytes when there is downstream demand

**completes** after the `OutputStream` is closed and buffered data has been emitted
@@@

## Example

Write and close on `blockingIo`, an application-managed @scala[`ExecutionContext`]@java[`ExecutorService`]
independent of the stream callbacks. Use the separate result of `Sink.fold` to observe the collected bytes.

Scala
:   @@snip [ToFromJavaIOStreams.scala](/docs/src/test/scala/docs/stream/operators/converters/ToFromJavaIOStreams.scala) { #asJavaOutputStream }

Java
:   @@snip [ToFromJavaIOStreams.java](/docs/src/test/java/jdocs/stream/operators/converters/ToFromJavaIOStreams.java) { #asJavaOutputStream }
