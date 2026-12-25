<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# splitAfter

End the current substream whenever a predicate returns `true`, starting a new substream for the next element.

@ref[Nesting and flattening operators](../index.md#nesting-and-flattening-operators)

## Signature

@apidoc[Source.splitAfter](Source) { scala="#splitAfter(p:Out=&gt;Boolean):org.apache.pekko.stream.scaladsl.SubFlow[Out,Mat,FlowOps.this.Repr,FlowOps.this.Closed]" java="#splitAfter(org.apache.pekko.japi.function.Predicate)" }
@apidoc[Flow.splitAfter](Flow) { scala="#splitAfter(p:Out=&gt;Boolean):org.apache.pekko.stream.scaladsl.SubFlow[Out,Mat,FlowOps.this.Repr,FlowOps.this.Closed]" java="#splitAfter(org.apache.pekko.japi.function.Predicate)" }

`splitAfter` uses the configured `ActorAttributes.SupervisionStrategy` in two cases:

* If the predicate throws a non-fatal exception, `Resume` drops that element without treating it as a split point.
  `Stop` and `Restart` fail the stream, whether or not a substream has already started.
* If downstream cancels the current substream before it reaches a split, `Stop` propagates the cancellation
  to the outer stream. `Resume` and `Restart` drain the rest of that substream, including the element that
  ends it, and continue with the next substream, if any.

## Description

End the current substream whenever a predicate returns `true`, starting a new substream for the next element.

![splitAfter marble diagram](../../../images/operators/splitAfter.svg)

## Example

Given some time series data source we would like to split the stream into sub-streams for each second.
By using `sliding` we can compare the timestamp of the current and next element to decide when to split.

Scala
:  @@snip [Scan.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/Split.scala) { #splitAfter }

Java
:  @@snip [SourceOrFlow.java](/docs/src/test/java/jdocs/stream/operators/sourceorflow/Split.java) { #splitAfter }

An alternative way of implementing this is shown in @ref:[splitWhen example](splitWhen.md#example).

## Reactive Streams semantics

@@@div { .callout }

**emits** when an element passes through. When the provided predicate is true it emits the element and opens a new substream for subsequent element

**backpressures** when there is an element pending for the next substream, but the previous is not fully consumed yet, or the substream backpressures

**completes** when upstream completes (Until the end of stream it is not possible to know whether new substreams will be needed or not)

@@@

