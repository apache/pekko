<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# grouped

Accumulate incoming events until the specified number of elements have been accumulated and then pass the collection of elements downstream.

@ref[Simple operators](../index.md#simple-operators)

## Signature

@apidoc[Source.grouped](Source) { scala="#grouped(n:Int):FlowOps.this.Repr[Seq[Out]]" java="#grouped(int)" }
@apidoc[Flow.grouped](Flow) { scala="#grouped(n:Int):FlowOps.this.Repr[Seq[Out]]" java="#grouped(int)" }


## Description

The stage waits for downstream demand before pulling the first element of each group. For example,
if downstream requests one group from `grouped(3)`, the stage pulls up to three elements to fill it.
It does not start collecting the next group without demand for it. An asynchronous boundary may
prefetch independently.

![grouped marble diagram](../../../images/operators/grouped.svg)

See also:

* @ref[groupedWeighted](groupedWeighted.md) for a variant that groups based on element weight
* @ref[groupedWithin](groupedWithin.md) for a variant that groups based on number of elements and a time window
* @ref[groupedWeightedWithin](groupedWeightedWithin.md) for a variant that groups based on element weight and a time window

## Examples

The below example demonstrates how `grouped` groups the accumulated elements into @scala[`Seq`] @java[`List`]
and maps with other operation.

Scala
:  @@snip [Grouped.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/Grouped.scala) { #grouped }

Java
:  @@snip [SourceOrFlow.java](/docs/src/test/java/jdocs/stream/operators/SourceOrFlow.java) { #grouped }

## Reactive Streams semantics

@@@div { .callout }

**emits** when the group contains `n` elements, or when upstream completes normally
          with a nonempty partial group

**backpressures** before the first group and between groups if downstream has no demand

**completes** when upstream completes

@@@


