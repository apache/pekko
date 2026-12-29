<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# splitWhen

Split off elements into a new substream whenever a predicate function returns `true`.

@ref[Nesting and flattening operators](../index.md#nesting-and-flattening-operators)

## Signature

@apidoc[Source.splitWhen](Source) { scala="#splitWhen(p:Out=&gt;Boolean):org.apache.pekko.stream.scaladsl.SubFlow[Out,Mat,FlowOps.this.Repr,FlowOps.this.Closed]" java="#splitWhen(org.apache.pekko.japi.function.Predicate)" }
@apidoc[Flow.splitWhen](Flow) { scala="#splitWhen(p:Out=&gt;Boolean):org.apache.pekko.stream.scaladsl.SubFlow[Out,Mat,FlowOps.this.Repr,FlowOps.this.Closed]" java="#splitWhen(org.apache.pekko.japi.function.Predicate)" }

## Description

Split off elements into a new substream whenever a predicate function returns `true`.

![splitWhen marble diagram](../../../images/operators/splitWhen.svg)

`splitWhen` uses the configured `ActorAttributes.SupervisionStrategy` in two cases:

* If the predicate throws a non-fatal exception while a substream is active, `Resume` drops the element
  and continues in the same substream. `Stop` and `Restart` fail both the active substream and the outer
  stream with that exception.
* If a consumer cancels the active substream normally while upstream and the outer stream are still open,
  `Stop` propagates cancellation upstream. With `Resume` or `Restart`, `splitWhen` skips non-matching
  elements and starts a new substream with the next matching element, if any.

## Example

Given some time series data source we would like to split the stream into sub-streams for each second.
We need to compare the timestamp of the previous and current element to decide when to split. This
decision can be implemented in a `statefulMapConcat` operator preceding the `splitWhen`.  

Scala
:  @@snip [Scan.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/Split.scala) { #splitWhen }

Java
:  @@snip [SourceOrFlow.java](/docs/src/test/java/jdocs/stream/operators/sourceorflow/Split.java) { #splitWhen }

An alternative way of implementing this is shown in @ref:[splitAfter example](splitAfter.md#example).

## Reactive Streams semantics

@@@div { .callout }

**emits** a new substream starting with the first input element, and another substream starting with
each later element for which the predicate returns `true`

**backpressures** when there is an element pending for the next substream, but the previous is not fully consumed yet, or the substream backpressures

**completes** when upstream completes (Until the end of stream it is not possible to know whether new substreams will be needed or not)

@@@

