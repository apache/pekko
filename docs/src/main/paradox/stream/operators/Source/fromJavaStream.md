<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# fromJavaStream

Stream the values from a Java 8 `Stream`, requesting the next value when there is demand.

@ref[Source operators](../index.md#source-operators)

## Signature

@apidoc[StreamConverters.fromJavaStream](StreamConverters$) { scala="#fromJavaStream[T,S&lt;:java.util.stream.BaseStream[T,S]](stream:()=&gt;java.util.stream.BaseStream[T,S]):org.apache.pekko.stream.scaladsl.Source[T,org.apache.pekko.NotUsed]" java="#fromJavaStream(org.apache.pekko.japi.function.Creator)" }


## Description

Stream the values from a Java `Stream`, requesting the next value when there is demand. The Java stream is created anew for
each materialization, so the @scala[`method`] @java[`factory`] takes a @scala[`function`] @java[`Creator`] rather than a `Stream`.

This source also advances only on demand when appended using @ref:[`concatLazy`](../Source-or-Flow/concatLazy.md).
An initially empty stream can complete without demand if it reports a known size of zero. For a stream of unknown size,
the next pull after the last element can be needed to discover that the stream has ended.

You can use `Source.async` to create asynchronous boundaries between synchronous java stream and the rest of flow.

## Example
 
Scala
:   @@snip [From.scala](/docs/src/test/scala/docs/stream/operators/source/From.scala) { #from-javaStream }

Java
:   @@snip [From.java](/docs/src/test/java/jdocs/stream/operators/source/From.java) { #from-javaStream }


## Reactive Streams semantics

@@@div { .callout }

**emits** the next value from the Java stream

**completes** when the end of the Java stream is discovered

@@@

