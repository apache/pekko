<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# StreamConverters.fromInputStream

Create a source that wraps an `InputStream`.

@ref[Additional Sink and Source converters](../index.md#additional-sink-and-source-converters)

## Signature

@apidoc[StreamConverters.fromInputStream](StreamConverters$) { scala="#fromInputStream(in:()=%3Ejava.io.InputStream,chunkSize:Int):org.apache.pekko.stream.scaladsl.Source[org.apache.pekko.util.ByteString,scala.concurrent.Future[org.apache.pekko.stream.IOResult]]" java="#fromInputStream(org.apache.pekko.japi.function.Creator)" }

## Description

Creates a Source from a `java.io.InputStream` created by the given function.  Emitted elements are up to `chunkSize` 
sized @apidoc[util.ByteString]s elements.  The actual size of the emitted elements depends on how much data the 
underlying `java.io.InputStream` returns on each read invocation. Such chunks will  never be larger 
than `chunkSize` though.

You can configure the default dispatcher for this Source by changing 
the `pekko.stream.materializer.blocking-io-dispatcher` or set it for a given Source by 
using `org.apache.pekko.stream.ActorAttributes`.

It materializes a @java[`CompletionStage`]@scala[`Future`] of `IOResult` containing the number of bytes read from the source file 
upon completion,  and a possible exception if IO operation was not completed successfully. Note that bytes having
been read by the source does not give any guarantee that the bytes were seen by downstream stages.

The source closes its `InputStream` when it handles cancellation. Cancellation does not
guarantee that a blocking open or read returns immediately.

See also @ref:[fromOutputStream](fromOutputStream.md)


## Example

Here is an example using both `fromInputStream` and `fromOutputStream` to read from a `java.io.InputStream`, 
uppercase the read content and write back out into a `java.io.OutputStream`.

Scala
:   @@snip [ToFromJavaIOStreams.scala](/docs/src/test/scala/docs/stream/operators/converters/ToFromJavaIOStreams.scala) { #tofromJavaIOStream }

Java
:   @@snip [ToFromJavaIOStreams.java](/docs/src/test/java/jdocs/stream/operators/converters/ToFromJavaIOStreams.java) { #tofromJavaIOStream }

## Reading a named pipe

A named pipe (FIFO) is a sequential byte stream, not a seekable file. If your file system
provider supports opening a FIFO as an input stream, use `StreamConverters.fromInputStream`
instead of @ref[FileIO.fromPath](../FileIO/fromPath.md). Given the `java.nio.file.Path` of
an existing pipe in `path`, open it **inside** the factory so every materialization gets a
fresh stream:

Scala
:   @@snip [ToFromJavaIOStreams.scala](/docs/src/test/scala/docs/stream/operators/converters/ToFromJavaIOStreams.scala) { #named-pipe }

Java
:   @@snip [ToFromJavaIOStreams.java](/docs/src/test/java/jdocs/stream/operators/converters/ToFromJavaIOStreams.java) { #named-pipe }

Opening the pipe can block while waiting for a writer. Reading can block while a writer
is connected but has not supplied data. Coordinate shutdown with the writer rather than
relying on cancellation to interrupt either operation.
