<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# concatAllLazy

After completion of the original upstream the elements of the given sources will be emitted sequentially.

@ref[Fan-in operators](../index.md#fan-in-operators)

## Signature

@apidoc[Source.concatAllLazy](Source) { scala="#concatAllLazy[U&gt;:Out](those:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[U],_]*):FlowOps.this.Repr[U]" java="#concatAllLazy(org.apache.pekko.stream.Graph*)" }
@apidoc[Flow.concatAllLazy](Flow) { scala="#concatAllLazy[U&gt;:Out](those:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[U],_]*):FlowOps.this.Repr[U]" java="#concatAllLazy(org.apache.pekko.stream.Graph*)" }


## Description

In `sourceA.concatAllLazy(sourceB, sourceC)`, all three sources are materialized together.
The `lazy` part refers to demand: `concatAllLazy` pulls only from the current input, starting with `sourceA`.
When that input completes, the operator moves to the next open input in order.

![concatAllLazy marble diagram](../../../images/operators/concatAllLazy.svg)

To defer creating and materializing each appended source, pass a separate @ref:[`Source.lazySource`](../Source/lazySource.md)
for each one. The wrappers are materialized with `sourceA`, but each wrapper calls its factory only when it receives demand.
If the stream stops before demand reaches a wrapper, its factory is never called.

For many sources, you can instead append a single `Source.lazySource` with @ref:[`concatLazy`](concatLazy.md).
Inside its factory, start with a stream of values such as file names and use @ref:[`flatMapConcat`](flatMapConcat.md)
without a `parallelism` argument to create and consume one source at a time.
This avoids adding a separate input to the concatenation for every file.

## Example
Scala
:   @@snip [FlowConcatSpec.scala](/stream-tests/src/test/scala/org/apache/pekko/stream/scaladsl/FlowConcatAllLazySpec.scala) { #concatAllLazy }

Java
:   @@snip [SourceOrFlow.java](/docs/src/test/java/jdocs/stream/operators/SourceOrFlow.java) { #concatAllLazy }

## Reactive Streams semantics

@@@div { .callout }

**emits** when the current stream has an element available; if the current input completes, it tries the next one

**backpressures** when downstream backpressures

**completes** when all upstreams complete

@@@
