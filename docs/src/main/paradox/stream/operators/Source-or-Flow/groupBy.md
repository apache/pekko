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

This operation demultiplexes the incoming stream into separate output streams, one for each element key. The
key is computed for each element using the given function. When a new key is encountered for the first time
a new substream is opened and subsequently fed with all elements belonging to that key.

If the stream of substreams is cancelled, substreams that have already been emitted can continue consuming
elements for their keys. The operator does not open new groups, and discards elements that do not belong
to an active substream. When the last active group times out after the stream of substreams
has been cancelled, the operator cancels upstream as well.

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

**emits** an element for which the grouping function returns a group that has not yet been created. Emits the new group

**backpressures** when there is an element pending for a group whose substream backpressures

**completes** when upstream completes (Until the end of stream it is not possible to know whether new substreams will be needed or not)

**cancels** upstream when the stream of substreams is cancelled and no emitted substream is still active

@@@

