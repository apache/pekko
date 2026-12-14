<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Sink.cancelled

Immediately cancel the stream

@ref[Sink operators](../index.md#sink-operators)

## Signature

@apidoc[Sink.cancelled](Sink$) { scala="#cancelled[T]:org.apache.pekko.stream.scaladsl.Sink[T,org.apache.pekko.NotUsed]" java="#cancelled()" }


## Description

Immediately cancel the stream

![Sink.cancelled marble diagram](../../../images/operators/Sink/cancelled.svg)

## Example

In this example, we have a source that generates numbers from 1 to 5 but as we have used cancelled we get `NotUsed` as materialized value and stream cancels.

Scala
:   @@snip [Cancelled.scala](/docs/src/test/scala/docs/stream/operators/sink/Cancelled.scala) { #cancelled }

Java
:   @@snip [SinkDocExamples.java](/docs/src/test/java/jdocs/stream/operators/SinkDocExamples.java) { #cancelled }

## Reactive Streams semantics

@@@div { .callout }

**cancels** immediately

@@@
