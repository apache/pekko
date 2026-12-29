<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Sink.collection

@scala[Collect all values emitted from the stream into a collection.]@java[Operator only available in the Scala API. The closest operator in the Java API is @ref[`Sink.seq`](seq.md)].

@ref[Sink operators](../index.md#sink-operators)

@@@div { .group-scala }

## Signature

@apidoc[Sink.collection](Sink$) { scala="#collection[T,That](implicitcbf:scala.collection.Factory[T,Thatwithscala.collection.immutable.Iterable[_]]):org.apache.pekko.stream.scaladsl.Sink[T,scala.concurrent.Future[That]]" }

## Description

Collect values emitted from the stream into an arbitrary collection `That`. The resulting collection is available through a `Future[That]` or when the stream completes. Note that the collection boundaries are those defined in the `scala.collection.Factory` associated with the chosen collection. See [The Architecture of Scala 2.13's Collections](https://docs.scala-lang.org/overviews/core/architecture-of-scala-213-collections.html) for more info. The [`seq`](seq.html) operator is a shorthand for `Sink.collection[T, Vector[T]]`.

![Sink.collection marble diagram](../../../images/operators/Sink/collection.svg)

## Example

This example reads the numbers from a source and stores them in the List collection.

Scala
:   @@snip [Collection.scala](/docs/src/test/scala/docs/stream/operators/sink/Collection.scala) { #collection }

## Reactive Streams semantics

@@@@div { .callout }

**cancels** If too many values are collected

@@@@

@@@
