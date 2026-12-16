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

![groupBy marble diagram](../../../images/operators/groupBy.svg)

By default, both active keys and remembered closed keys count towards `maxSubstreams`. Elements for a
remembered closed key are skipped without trying to open a new group. With `allowClosedSubstreamRecreation`
enabled, only active keys count. Once `groupBy` has processed a closure, it can open a new substream for
that key if there is room.

If a new substream would exceed the limit, the supervision decider receives `TooManySubstreamsOpenException`,
even though the grouping function returned a valid key. The default `Stop` fails the stream and its active
substreams. `Resume` drops the element without retrying it or evicting an existing group.

If the stream of substreams is cancelled, substreams that have already been emitted can continue consuming
elements for their keys. The operator does not open new groups, and discards elements that do not belong
to an active substream. When the last active group closes or times out after the stream of substreams
has been cancelled, the operator cancels upstream as well. If an emitted substream is not subscribed to
before the subscription timeout elapses, `groupBy` stops routing new elements to that group; a late
subscriber receives only the elements already buffered for it (at most two) and then completes.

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

### Resume only at the substream limit

With one slot, `A1` opens the group for `A`. The decider skips `B1` because opening a second group
would exceed the limit. The result is `A1`, `A2`. Returning `Stop` for other errors avoids silently
dropping elements if the grouping function fails.

Scala
:   @@snip [FlowErrorDocSpec.scala](/docs/src/test/scala/docs/stream/FlowErrorDocSpec.scala) { #groupBy-limit }

Java
:   @@snip [FlowErrorDocTest.java](/docs/src/test/java/jdocs/stream/FlowErrorDocTest.java) { #groupBy-limit }

## Reactive Streams semantics

@@@div { .callout }

**emits** a new substream when one is opened for a key

**backpressures** when there is an element pending for a group whose substream backpressures

**completes** when upstream completes (Until the end of stream it is not possible to know whether new substreams will be needed or not)

**cancels** upstream when the stream of substreams is cancelled and no emitted substream is still active

@@@

