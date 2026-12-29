<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# mergeLatest

Merge multiple sources.

@ref[Fan-in operators](../index.md#fan-in-operators)

## Signature

@apidoc[Flow.mergeLatest](Flow) { scala="#mergeLatest[U%3E:Out,M](that:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[U],M],eagerComplete:Boolean):FlowOps.this.Repr[Seq[U]]" java="#mergeLatest(org.apache.pekko.stream.Graph,boolean)" } 

## Description

Until every input has emitted, the operator keeps the latest value from each input.
It then emits one list for each update it accepts, with values in input order.
Updates from different inputs can arrive in either order.

![mergeLatest marble diagram](../../../images/operators/mergeLatest.svg)

If downstream pauses, each input can have at most one list waiting to be emitted.
For example, if two updates arrive after the first list, downstream receives both
lists in the order the operator accepted the updates, not just the most recent list.

## Example

This example takes a stream of prices and quantities and emits the price multiplied by the quantity each time
the price or the quantity changes:

Scala
:   @@snip [MergeLatest.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/MergeLatest.scala) { #mergeLatest }
 
Java
:   @@snip [MergeLatest.java](/docs/src/test/java/jdocs/stream/operators/sourceorflow/MergeLatest.java) { #mergeLatest }
 

## Reactive Streams semantics

@@@div { .callout }

**emits** when element is available from some input and each input emits at least one element from stream start

**backpressures** each input while the list produced by its last update is waiting for downstream demand

**completes** after all upstreams complete (`eagerComplete=false`, the default) or one upstream completes
(`eagerComplete=true`), once any pending lists have been emitted

**cancels** when downstream cancels
@@@

