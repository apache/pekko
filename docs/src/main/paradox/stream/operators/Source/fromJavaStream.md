<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# fromJavaStream

Create a source that wraps a Java stream.

@ref[Source operators](../index.md#source-operators)

## Signature

@apidoc[StreamConverters.fromJavaStream](StreamConverters$) { scala="#fromJavaStream[T,S&lt;:java.util.stream.BaseStream[T,S]](stream:()=&gt;java.util.stream.BaseStream[T,S]):org.apache.pekko.stream.scaladsl.Source[T,org.apache.pekko.NotUsed]" java="#fromJavaStream(org.apache.pekko.japi.function.Creator)" }


## Description

Pass a @scala[`function`] @java[`Creator`] that returns a fresh Java stream for each materialization.
When running as its own stage, this source traverses the Java stream on demand at that stage.
For the optimized case of appending this source directly, see @ref:[`concatLazy`](../Source-or-Flow/concatLazy.md).

You can use `Source.async` to create asynchronous boundaries between synchronous java stream and the rest of flow.

## Example
 
Scala
:   @@snip [From.scala](/docs/src/test/scala/docs/stream/operators/source/From.scala) { #from-javaStream }

Java
:   @@snip [From.java](/docs/src/test/java/jdocs/stream/operators/source/From.java) { #from-javaStream }


## Reactive Streams semantics

@@@div { .callout }

**emits** the next element of the Java stream

**completes** when it detects that the Java stream is exhausted

@@@

