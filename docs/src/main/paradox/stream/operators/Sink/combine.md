<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Sink.combine

Combine several sinks into one using a user specified strategy

@ref[Sink operators](../index.md#sink-operators)

## Signature

* Discard the materialized values: @apidoc[Sink.combine](Sink$) { scala="#combine[T,U](first:org.apache.pekko.stream.scaladsl.Sink[U,_],second:org.apache.pekko.stream.scaladsl.Sink[U,_],rest:org.apache.pekko.stream.scaladsl.Sink[U,_]*)(fanOutStrategy:Int=&gt;org.apache.pekko.stream.Graph[org.apache.pekko.stream.UniformFanOutShape[T,U],org.apache.pekko.NotUsed]):org.apache.pekko.stream.scaladsl.Sink[T,org.apache.pekko.NotUsed]" java="#combine(org.apache.pekko.stream.javadsl.Sink,org.apache.pekko.stream.javadsl.Sink,java.lang.Iterable,org.apache.pekko.japi.function.Function)" }
* Combine two materialized values: @apidoc[Sink.combineMat](Sink$) { scala="#combineMat[T,U,M1,M2,M](first:org.apache.pekko.stream.scaladsl.Sink[U,M1],second:org.apache.pekko.stream.scaladsl.Sink[U,M2])(fanOutStrategy:Int=&gt;org.apache.pekko.stream.Graph[org.apache.pekko.stream.UniformFanOutShape[T,U],org.apache.pekko.NotUsed])(matF:(M1,M2)=&gt;M):org.apache.pekko.stream.scaladsl.Sink[T,M]" java="#combineMat(org.apache.pekko.stream.javadsl.Sink,org.apache.pekko.stream.javadsl.Sink,org.apache.pekko.japi.function.Function,org.apache.pekko.japi.function.Function2)" }
* Collect materialized values: @apidoc[Sink.combine](Sink$) { scala="#combine[T,U,M](sinks:Seq[org.apache.pekko.stream.Graph[org.apache.pekko.stream.SinkShape[U],M]])(fanOutStrategy:Int=&gt;org.apache.pekko.stream.Graph[org.apache.pekko.stream.UniformFanOutShape[T,U],org.apache.pekko.NotUsed]):org.apache.pekko.stream.scaladsl.Sink[T,Seq[M]]" java="#combine(java.lang.Iterable,org.apache.pekko.japi.function.Function)" }

## Description

The combined sink has one inlet and no outlets. The fan-out strategy determines which elements
each sink receives. For example, @ref[Broadcast](../Broadcast.md) sends each element to all sinks,
whereas @ref[Balance](../Balance.md) sends it to one available sink.

![Sink.combine marble diagram](../../../images/operators/Sink/combine.svg)

The overload determines which materialized values you get back.

## Examples

### Discard the materialized values

Pass two sinks to `Sink.combine`, followed by any additional sinks. The result is a
@scala[`Sink[T, NotUsed]`]@java[`Sink<T, NotUsed>`], so the caller does not get the completion signal from `localProcessing`.
@java[Pass an empty `Iterable` for `rest` if there are no additional sinks.]

Scala
:   @@snip [StreamPartialGraphDSLDocSpec.scala](/docs/src/test/scala/docs/stream/StreamPartialGraphDSLDocSpec.scala) {#sink-combine }

Java
:   @@snip [StreamPartialGraphDSLDocTest.java](/docs/src/test/java/jdocs/stream/StreamPartialGraphDSLDocTest.java) { #sink-combine }

### Keep two different results

`Sink.combineMat` takes exactly two sinks. Its last argument combines their materialized values in
argument order, even when the types differ. Here @scala[`Keep.both` returns a tuple of futures]@java[`Keep.both()` returns a `Pair` of completion stages].

Scala
:   @@snip [StreamPartialGraphDSLDocSpec.scala](/docs/src/test/scala/docs/stream/StreamPartialGraphDSLDocSpec.scala) {#keep-both-sink-results }

Java
:   @@snip [StreamPartialGraphDSLDocTest.java](/docs/src/test/java/jdocs/stream/StreamPartialGraphDSLDocTest.java) { #keep-both-sink-results }

The first result is the sum, `6`, and the second is the sequence `1, 2, 3`. Keeping both handles
does not wait for either result. Observing one completion does not tell you that the other sink has finished.

### Collect results of the same type

Pass a collection of sinks with materialized type `M` to `Sink.combine` to keep a
@scala[`Seq[M]`]@java[`java.util.List<M>`] in the order of the supplied sinks, not completion order.

Scala
:   @@snip [StreamPartialGraphDSLDocSpec.scala](/docs/src/test/scala/docs/stream/StreamPartialGraphDSLDocSpec.scala) {#collect-sink-results }

Java
:   @@snip [StreamPartialGraphDSLDocTest.java](/docs/src/test/java/jdocs/stream/StreamPartialGraphDSLDocTest.java) { #collect-sink-results }

The first handle yields the sum, `6`, and the second yields the count, `3`. The result is a
@scala[sequence of futures, not a future of a sequence]@java[list of completion stages, not a completion stage of a list].

## Reactive Streams semantics

@@@div { .callout }

**cancels** depends on the strategy

**backpressures** depends on the strategy

@@@

