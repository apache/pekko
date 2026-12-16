<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# limit

Limit number of elements from upstream to given `max` number.

@ref[Simple operators](../index.md#simple-operators)

## Signature

@apidoc[Source.limit](Source) { scala="#limit(max:Long):FlowOps.this.Repr[Out]" java="#limit(long)" }
@apidoc[Flow.limit](Flow) { scala="#limit(max:Long):FlowOps.this.Repr[Out]" java="#limit(long)" }

## Description

Limits the number of elements from upstream to a given `max` number, if the limit is passed the operator fails the stream with a @apidoc[StreamLimitReachedException](StreamLimitReachedException).

![limit marble diagram](../../../images/operators/limit.svg)

@java[`Source`, `SubSource`, and `SourceWithContext` accept a `long` limit. The old `int` overloads are deprecated but remain available.
When passing a `source::limit` method reference to another overloaded method, an explicit `IntFunction` or `LongFunction`
target may be necessary. Assign the reference to a variable of that type or cast it at the call site.]

See also @ref:[limitWeighted](limitWeighted.md) which can choose a weight for each element counting to a total max limit weight. @ref:[take](take.md) is also closely related but completes the stream instead of failing it after a certain number of elements.

## Example

`limit` can protect a stream coming from an untrusted source into an in-memory aggregate that grows with the number of elements from filling the heap and causing an out-of-memory error.
In this sample we take at most 10 000 of the untrusted source elements into the aggregated sequence of elements, if the untrusted source emits more elements the stream and the materialized @scala[`Future[Seq[String]]`]@java[`CompletionStage<List<String>>`] will be failed:

Scala
:   @@snip [Limit.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/Limit.scala) { #simple }

Java
:   @@snip [Limit.java](/docs/src/test/java/jdocs/stream/operators/sourceorflow/Limit.java) { #simple }


## Reactive Streams semantics

@@@div { .callout }

**emits** when upstream emits and the number of emitted elements has not reached max

**backpressures** when downstream backpressures

**completes** when upstream completes without exceeding the limit

**fails** when upstream emits more than `max` elements

@@@
