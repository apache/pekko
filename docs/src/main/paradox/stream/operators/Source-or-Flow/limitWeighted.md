<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# limitWeighted

Limit the total weight of incoming elements

@ref[Simple operators](../index.md#simple-operators)

## Signature

@apidoc[Flow.limitWeighted](Flow) { scala="#limitWeighted[T](max:Long)(costFn:Out=&gt;Long):FlowOps.this.Repr[Out]" java="#limitWeighted(long,org.apache.pekko.japi.function.Function)" } 

## Description

The cost function assigns a weight to each element. If an element would put the total weight over
`max`, the stream fails with a @apidoc[StreamLimitReachedException](StreamLimitReachedException)
instead of emitting that element.

![limitWeighted marble diagram](../../../images/operators/limitWeighted.svg)

Reaching `max` does not complete the stream. For example, with a limit of 3 and string length as
the cost, `["ab", "c", ""]` passes through unchanged. The first two strings use all three units,
but the empty string costs nothing.

See also @ref:[limit](limit.md) which puts a limit on the number of elements instead (the same as always returning `1` from the weight function).

## Examples

To cap the number of bytes collected in memory from an untrusted source, put `limitWeighted` before `runReduce`.
Here the cost of each `ByteString` is its length in bytes. The limit is 10,000 bytes, not 10,000 chunks.
The source keeps emitting nonempty chunks, so it eventually exceeds the byte limit and the
materialized @scala[`Future[ByteString]`]@java[`CompletionStage<ByteString>`] fails:

Scala
:   @@snip [LimitWeighted.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/LimitWeighted.scala) { #simple }

Java
:   @@snip [LimitWeighted.java](/docs/src/test/java/jdocs/stream/operators/sourceorflow/LimitWeighted.java) { #simple }


## Reactive Streams semantics

@@@div { .callout }

**emits** when upstream emits and the total cost including that element is at most `max`

**backpressures** when downstream backpressures

**completes** when upstream completes normally, even if the total cost equals `max`

@@@
