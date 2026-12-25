<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# MergeSequence

Merge a linear sequence partitioned across multiple sources.

@ref[Fan-in operators](index.md#fan-in-operators)

## Signature

@apidoc[MergeSequence]

## Description

Merge a linear sequence partitioned across multiple sources. Each element from upstream must have a defined index,
starting from 0. There must be no gaps in the sequence, nor may there be any duplicates. Each upstream source must be
ordered by the sequence.

![MergeSequence marble diagram](../../images/operators/MergeSequence.svg)

## Example

`MergeSequence` is most useful when used in combination with `Partition`, to merge the partitioned stream back into
a single stream, while maintaining the order of the original elements. `zipWithIndex` can be used before partitioning
the stream to generate the index.

The example below shows partitioning a stream of messages into one stream for elements that must be processed by a
given processing flow, and another stream for elements for which no processing will be done, and then merges them
back together so that the messages can be acknowledged in order.

Scala
:   @@snip [MergeSequenceDocExample.scala](/docs/src/test/scala/docs/stream/operators/MergeSequenceDocExample.scala) { #merge-sequence }

Java
:   The Java example processes only `order-` messages. Both branches keep the original index so that
    `MergeSequence` can restore the input order. For this finite example, `Sink.seq()` collects the messages
    in the order they would be acknowledged.

    @@snip [MergeSequenceDocExample.java](/docs/src/test/java/jdocs/stream/operators/MergeSequenceDocExample.java) { #import #merge-sequence }

## Reactive Streams semantics

@@@div { .callout }

**emits** when one of the upstreams has the next expected element in the sequence available.

**backpressures** when downstream backpressures

**completes** when all upstreams complete

**cancels** downstream cancels

@@@

