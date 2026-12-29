<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# groupedWeighted

Accumulate incoming events until the combined weight of elements is greater than or equal to the minimum weight and then pass the collection of elements downstream.

@ref[Simple operators](../index.md#simple-operators)

## Signature

@apidoc[Source.groupedWeighted](Source) { scala="#groupedWeighted(minWeight:Long)(costFn:Out=&gt;Long):FlowOps.this.Repr[Seq[Out]]" java="#groupedWeighted(long,org.apache.pekko.japi.function.Function)" }
@apidoc[Flow.groupedWeighted](Flow) { scala="#groupedWeighted(minWeight:Long)(costFn:Out=&gt;Long):FlowOps.this.Repr[Seq[Out]]" java="#groupedWeighted(long,org.apache.pekko.japi.function.Function)" }


## Description

The stage waits for downstream demand before pulling the first element of each group. It then pulls
until the cumulative weight reaches or exceeds `minWeight`. With a minimum of `5`, weights `2, 3`
fill one group, as do `2, 4`. The element that crosses the threshold belongs to that group.

![groupedWeighted marble diagram](../../../images/operators/groupedWeighted.svg)

The stage does not start collecting the next group without demand for it. An asynchronous boundary
may prefetch independently.

See also:

* @ref[grouped](grouped.md) for a variant that groups based on number of elements
* @ref[groupedWithin](groupedWithin.md) for a variant that groups based on number of elements and a time window
* @ref[groupedWeightedWithin](groupedWeightedWithin.md) for a variant that groups based on element weight and a time window

## Examples

The below example demonstrates how `groupedWeighted` groups the accumulated elements into @scala[`Seq`] @java[`List`]
and maps with other operation.

Scala
:  @@snip [groupedWeighted.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/GroupedWeighted.scala) { #groupedWeighted }

Java
:  @@snip [SourceOrFlow.java](/docs/src/test/java/jdocs/stream/operators/SourceOrFlow.java) { #groupedWeighted }

## Reactive Streams semantics

@@@div { .callout }

**emits** when the cumulative weight reaches or exceeds `minWeight`, or when upstream completes normally
          with a nonempty partial group

**backpressures** before the first group and between groups if downstream has no demand

**completes** when upstream completes

@@@


