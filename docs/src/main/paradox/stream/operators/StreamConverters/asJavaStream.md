<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# StreamConverters.asJavaStream

Create a sink that materializes into a blocking Java `Stream`.

@ref[Additional Sink and Source converters](../index.md#additional-sink-and-source-converters)

## Signature

@apidoc[StreamConverters](StreamConverters$) { scala="#asJavaStream[T]():org.apache.pekko.stream.scaladsl.Sink[T,java.util.stream.Stream[T]]" java="#asJavaStream()" }

## Description
Reading the Java `Stream` may block the calling thread while it waits for upstream elements. Wait for materialization to return before traversing the Java stream. Do not traverse it in a `mapMaterializedValue` callback, which runs during materialization.

Do not consume it on a dispatcher that must also run the upstream. The sink stage uses `pekko.stream.materializer.blocking-io-dispatcher` by default; that setting does not move the Java traversal to that dispatcher.

The Java `Stream` ends when the upstream completes, and reading it propagates upstream failures. Always close it, using try-with-resources in Java or `Using.resource` in Scala, even if a terminal operation short-circuits or your code throws. Closing cancels the upstream if it is still active.

This is the same conversion as @ref[Sink.asJavaStream](../Sink/asJavaStream.md).

## Example

Here is an example of a @apidoc[Sink] that materializes into a @javadoc[java.util.stream.Stream](java.util.stream.Stream).

Scala
:   @@snip [StreamConvertersToJava.scala](/docs/src/test/scala/docs/stream/operators/converters/StreamConvertersToJava.scala) { #import #asJavaStream }

Java
:   @@snip [StreamConvertersToJava.java](/docs/src/test/java/jdocs/stream/operators/converters/StreamConvertersToJava.java) { #import #asJavaStream }


## Reactive Streams semantics

@@@div { .callout }
**cancels** when the Java Stream is closed

**backpressures** when the input buffer is full and the Java consumer is not draining it
@@@
