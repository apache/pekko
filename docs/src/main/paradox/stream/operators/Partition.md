<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Partition

Fan-out the stream to several streams.

@ref[Fan-out operators](index.md#fan-out-operators)

## Signature

@apidoc[Partition]

## Description

Fan-out the stream to several streams. Each upstream element is emitted to one downstream consumer according to the
partitioner function applied to the element.

![Partition marble diagram](../../images/operators/Partition.svg)

## Example

Here is an example of using `Partition` to split a `Source` of integers to one `Sink` for the even numbers and
another `Sink` for the odd numbers. 

Scala
:   @@snip [PartitionDocExample.scala](/docs/src/test/scala/docs/stream/operators/PartitionDocExample.scala) { #partition }

Java
:   @@snip [PartitionDocExample.java](/docs/src/test/java/jdocs/stream/operators/PartitionDocExample.java) { #import #partition }

## Reactive Streams semantics

@@@div { .callout }

**emits** when the chosen output stops backpressuring and there is an input element available

**backpressures** when the chosen output backpressures

**completes** when upstream completes and no output is pending. With `eagerCancel = false`, if upstream completes
normally while the last element is waiting for its outlet, cancelling that outlet lets the other outlets complete normally.

**cancels** depends on the `eagerCancel` flag. If it is true, when any downstream cancels, if false, when all downstreams cancel.

@@@

