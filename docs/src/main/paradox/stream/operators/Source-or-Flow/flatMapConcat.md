<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# flatMapConcat

Transform each input element into a `Source` whose elements are then flattened into the output stream through concatenation.

@ref[Nesting and flattening operators](../index.md#nesting-and-flattening-operators)


## Signature

@apidoc[Source.flatMapConcat](Source) { scala="#flatMapConcat[T,M](f:Out=%3Eorg.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[T],M]):FlowOps.this.Repr[T]" java="#flatMapConcat(org.apache.pekko.japi.function.Function)" }
@apidoc[Source.flatMapConcat](Source) { scala="#flatMapConcat[T,M](parallelism:Int,f:Out=%3Eorg.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[T],M]):FlowOps.this.Repr[T]" java="#flatMapConcat(int,org.apache.pekko.japi.function.Function)" }
@apidoc[Flow.flatMapConcat](Flow) { scala="#flatMapConcat[T,M](f:Out=%3Eorg.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[T],M]):FlowOps.this.Repr[T]" java="#flatMapConcat(org.apache.pekko.japi.function.Function)" } 
@apidoc[Flow.flatMapConcat](Flow) { scala="#flatMapConcat[T,M](parallelism:Int,f:Out=%3Eorg.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[T],M]):FlowOps.this.Repr[T]" java="#flatMapConcat(int,org.apache.pekko.japi.function.Function)" }

## Description

Transform each input element into a `Source` whose elements are then flattened into the output stream through
concatenation. This means each source is fully consumed before consumption of the next source starts. 

![flatMapConcat marble diagram](../../../images/operators/flatMapConcat.svg)

Since 1.2.0, an overload accepting a `parallelism` parameter can be used to configure the maximum number of in-flight
sources that are materialized at the same time. The elements are still emitted in order, one source after the other.

If the mapping function throws a non-fatal exception before returning a `Source`, the
@ref:[supervision strategy](../../stream-error.md#supervision-strategies) applies. The default `Stop` fails
the stream. With `Resume`, the operator skips that input and continues.

In the example below, configuring `Resume` would skip a customer if `lookupCustomerEvents` throws.
If the returned `Source` instead signals a failure to `flatMapConcat`, the stream fails even with `Resume`.
With `parallelism` greater than one, a later source's failure may surface only when its turn to emit arrives.

To keep processing other customers, handle expected failures inside the returned `Source`.
This does not undo events already delivered.

With `parallelism` greater than one, one element is requested from each source that waits for its turn, so side effects
of a later source can run while the current one is still emitting.

With `parallelism` greater than one, `Source.fromJavaStream` can open a Java stream before its turn to emit.
If the current substream signals a failure, `flatMapConcat` closes the Java streams it has already opened for later sources.

See also: @ref:[flatMapMerge](flatMapMerge.md), @ref:[mapConcat](mapConcat.md)

## Example

In the following example `flatMapConcat` is used to create a `Source` for each incoming customerId. This could be, for example,
 a calculation or a query to a database. Each customer is then passed to `lookupCustomerEvents` which returns
a `Source`. All the events for a customer are delivered before moving to the next customer. 

Scala
:   @@snip [FlatMapConcat.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/FlatMapConcat.scala) { #flatmap-concat}

Java
:   @@snip [FlatMapConcat.java](/docs/src/test/java/jdocs/stream/operators/sourceorflow/FlatMapConcat.java) { #flatmap-concat }




## Reactive Streams semantics

@@@div { .callout }

**emits** when the current consumed substream has an element available

**backpressures** when downstream backpressures

**completes** when upstream completes and all consumed substreams complete

@@@

