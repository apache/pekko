<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# groupedWithin

Chunk up this stream into groups of elements received within a time window, or limited by the number of the elements, whatever happens first.

@ref[Timer driven operators](../index.md#timer-driven-operators)

## Signature

@apidoc[Source.groupedWithin](Source) { scala="#groupedWithin(n:Int,d:scala.concurrent.duration.FiniteDuration):FlowOps.this.Repr[Seq[Out]]" java="#groupedWithin(int,java.time.Duration)" }
@apidoc[Flow.groupedWithin](Flow) { scala="#groupedWithin(n:Int,d:scala.concurrent.duration.FiniteDuration):FlowOps.this.Repr[Seq[Out]]" java="#groupedWithin(int,java.time.Duration)" }


## Description

Chunk up this stream into groups of elements received within a time window, or limited by the number of the elements,
whatever happens first. Empty groups will not be emitted if no elements are received from upstream.
The last group before end-of-stream will contain the buffered elements since the previously emitted group.

![groupedWithin marble diagram](../../../images/operators/groupedWithin.svg)

See also:

* @ref[grouped](grouped.md) for a variant that groups based on number of elements
* @ref[groupedWeighted](groupedWeighted.md) for a variant that groups based on element weight
* @ref[groupedWeightedWithin](groupedWeightedWithin.md) for a variant that groups based on element weight and a time window

## Grouping with context

Use `via` to batch elements and their contexts in a `SourceWithContext` or `FlowWithContext`.
Group the @scala[tuples]@java[pairs] before splitting each batch into its elements and contexts. Both sequences keep
the same order, so a context stays in the same position as its element, even when values repeat.
Use `via`, not `unsafeDataVia`, because grouping can turn several inputs into one output.
Batches are only emitted when there is downstream demand.

Scala
:  @@snip [groupedWithin with context](/docs/src/test/scala/docs/stream/operators/WithContextSpec.scala) { #groupedWithinWithContext }

Java
:  @@snip [groupedWithin with context](/docs/src/test/java/jdocs/stream/operators/WithContextTest.java) { #groupedWithinWithContext }

## Reactive Streams semantics

@@@div { .callout }

**emits** with downstream demand when the group contains the configured number of elements, including when a buffered
element starts the next group, or when the time window elapses for a non-empty group.

**backpressures** when downstream backpressures, and there are *n+1* buffered elements

**completes** when upstream completes

@@@

