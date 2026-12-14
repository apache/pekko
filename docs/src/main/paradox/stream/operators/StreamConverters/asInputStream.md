<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# StreamConverters.asInputStream

Create a sink that exposes the stream's bytes through a blocking `InputStream`.

@ref[Additional Sink and Source converters](../index.md#additional-sink-and-source-converters)

## Signature

@apidoc[StreamConverters.asInputStream](StreamConverters$) { scala="#asInputStream(readTimeout:scala.concurrent.duration.FiniteDuration):org.apache.pekko.stream.scaladsl.Sink[org.apache.pekko.util.ByteString,java.io.InputStream]" java="#asInputStream()" }


## Description

The sink starts pulling when the stream starts, even before the first read. It can buffer
`ByteString` elements while it has room. Use `Attributes.inputBuffer` to configure this buffer.

A read can block the **calling thread** while waiting for initialization or data. The sink inherits the
stream dispatcher by default. Changing it does not move the call to `read`. Run the stream first,
then read on an application executor suited to blocking work, not in `mapMaterializedValue` or a
callback needed for stream progress.
If a read is interrupted while waiting for the stream, it throws an `IOException` with the interruption as its cause.

A valid zero-length read returns `0` immediately, even for an empty destination array. Invalid destination
ranges throw `IndexOutOfBoundsException` without consuming bytes.

After normal completion, the reader can drain buffered data before seeing end of input.
Closing the `InputStream` cancels the sink if it is still running.

If the upstream stream fails, the read that observes the failure throws an `IOException` with the upstream failure as its
cause. Further non-empty reads return `-1` while the `InputStream` remains open.

## Reactive Streams semantics

@@@div { .callout }
**cancels** when the `InputStream` is closed

**backpressures** when the input buffer has no room for more data
@@@

## Example

Read one byte and then the end-of-input marker on `blockingIo`, an application-managed
@scala[`ExecutionContext`]@java[`ExecutorService`] independent of the stream callbacks.

Scala
:   @@snip [ToFromJavaIOStreams.scala](/docs/src/test/scala/docs/stream/operators/converters/ToFromJavaIOStreams.scala) { #asJavaInputStream }

Java
:   @@snip [ToFromJavaIOStreams.java](/docs/src/test/java/jdocs/stream/operators/converters/ToFromJavaIOStreams.java) { #asJavaInputStream }
