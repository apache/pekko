<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# StreamConverters.fromJavaStream

Create a source that wraps a Java 8 `java.util.stream.Stream`.

@ref[Additional Sink and Source converters](../index.md#additional-sink-and-source-converters)

## Signature

@apidoc[StreamConverters](StreamConverters$) { scala="#fromJavaStream%5BT,S%3C:java.util.stream.BaseStream[T,S]](stream:()=%3Ejava.util.stream.BaseStream[T,S]):org.apache.pekko.stream.scaladsl.Source[T,org.apache.pekko.NotUsed]" java="#fromJavaStream(org.apache.pekko.japi.function.Creator)" }

## Description

Pass a supplier that returns a fresh Java stream when called. When this source runs as its own stage,
it advances the stream on demand at that stage. Other operators or asynchronous boundaries may prefetch.

In the optimized Java-stream path of @ref[flatMapConcat](../Source-or-Flow/flatMapConcat.md)
and @ref[flatMapMerge](../Source-or-Flow/flatMapMerge.md), an exact initial size lets the operator
detect exhaustion after the last value without reading another one. This path may still read ahead
when the size is unknown.

The optimized path uses `spliterator()` rather than `iterator()`, including for streams with unknown
sizes. Custom `BaseStream` implementations can observe which method is called.

## Example

Here is an example of a @apidoc[Source] created from a @javadoc[java.util.stream.Stream](java.util.stream.Stream).

Scala
:   @@snip [StreamConvertersToJava.scala](/docs/src/test/scala/docs/stream/operators/converters/StreamConvertersToJava.scala) { #import #fromJavaStream }

Java
:   @@snip [StreamConvertersToJava.java](/docs/src/test/java/jdocs/stream/operators/converters/StreamConvertersToJava.java) { #import #fromJavaStream }
