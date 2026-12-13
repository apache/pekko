<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# groupBy

Demultiplex the incoming stream into separate output streams.

@ref[Nesting and flattening operators](../index.md#nesting-and-flattening-operators)

## Signature

@apidoc[Source.groupBy](Source) { scala="#groupBy[K](maxSubstreams:Int,f:Out=&gt;K):org.apache.pekko.stream.scaladsl.SubFlow[Out,Mat,FlowOps.this.Repr,FlowOps.this.Closed]" java="#groupBy(int,org.apache.pekko.japi.function.Function,boolean)" }
@apidoc[Flow.groupBy](Flow) { scala="#groupBy[K](maxSubstreams:Int,f:Out=&gt;K):org.apache.pekko.stream.scaladsl.SubFlow[Out,Mat,FlowOps.this.Repr,FlowOps.this.Closed]" java="#groupBy(int,org.apache.pekko.japi.function.Function,boolean)" }


## Description

The grouping function computes a key for each element. A new key opens a substream if there is room.
Elements for an active key go to its existing substream, even at the `maxSubstreams` limit.

By default, both active keys and remembered closed keys count towards `maxSubstreams`. Elements for a
remembered closed key are skipped without trying to open a new group. With `allowClosedSubstreamRecreation`
enabled, only active keys count. Once `groupBy` has processed a closure, it can open a new substream for
that key if there is room.

If a new substream would exceed the limit, the supervision decider receives `TooManySubstreamsOpenException`,
even though the grouping function returned a valid key. The default `Stop` fails the stream and its active
substreams. `Resume` drops the element without retrying it or evicting an existing group.

For example, with a limit of one and the first letter as the key, suppose `A1` opens a substream that
stays active. To skip `B1` and deliver `A2` to that same substream, return `Resume` only for
`TooManySubstreamsOpenException` and `Stop` for other errors. An unconditional resuming decider would
also drop elements on non-fatal errors in the grouping function.

Note: If `allowClosedSubstreamRecreation` is set to `true` substream completion and incoming
elements are subject to race-conditions. If elements arrive for a stream that is in the process
of closing these elements might get lost.

@@@ warning

If `allowClosedSubstreamRecreation` is set to `false` (default behavior) the operator keeps track of all
keys of streams that have already been closed. If you expect an infinite number of keys this can cause
memory issues. Elements belonging to those keys are drained directly and not sent to the substream.

@@@

## Example

Scala
:   @@snip [GroupBy.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/GroupBy.scala) { #groupBy }

Java
:   @@snip [GroupBy.java](/docs/src/test/java/jdocs/stream/operators/SourceOrFlow.java) { #groupBy }

## Reactive Streams semantics

@@@div { .callout }

**emits** a new substream when one is opened for a key

**backpressures** when there is an element pending for a group whose substream backpressures

**completes** when upstream completes (Until the end of stream it is not possible to know whether new substreams will be needed or not)

@@@

