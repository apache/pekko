<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# concatLazy

After completion of the original upstream the elements of the given source will be emitted.

@ref[Fan-in operators](../index.md#fan-in-operators)

## Signature

@apidoc[Source.concatLazy](Source) { scala="#concatLazy[U&gt;:Out,Mat2](that:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[U],Mat2]):FlowOps.this.Repr[U]" java="#concatLazy(org.apache.pekko.stream.Graph)" }
@apidoc[Flow.concatLazy](Flow) { scala="#concatLazy[U&gt;:Out,Mat2](that:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[U],Mat2]):FlowOps.this.Repr[U]" java="#concatLazy(org.apache.pekko.stream.Graph)" }


## Description

After completion of the original upstream the elements of the given source will be emitted.

![concatLazy marble diagram](../../../images/operators/concatLazy.svg)

Both streams will be materialized together, however, the given stream will be pulled for the first time only after the original upstream was completed. (In contrast, @ref:[`concat`](concat.md), introduces single-element buffers after both, original and given sources so that the given source is also pulled once immediately.)

To defer the materialization of the given source (or to completely avoid its materialization if the original upstream fails or cancels), wrap it into @ref:[`Source.lazySource`](../Source/lazySource.md).

Use `concatLazyMat` to combine the materialized values without changing when the second source is pulled.

When the second source is a directly appended @ref:[`Source.fromJavaStream`](../Source/fromJavaStream.md),
its factory runs at materialization, not on the first pull. The optimized `concatLazy` path calls
`spliterator()` rather than `iterator()`, a difference custom `BaseStream` implementations can observe.

After the first source completes, this path advances the spliterator only on demand at `concatLazy`.
Downstream buffers can request elements in advance. With an exact initial size, the stage can complete
with the last element, or at handover for an empty stream. Otherwise it may need another pull to detect the end.

## Example
Scala
:   @@snip [FlowConcatSpec.scala](/stream-tests/src/test/scala/org/apache/pekko/stream/scaladsl/FlowConcatSpec.scala) { #concatLazy }

Java
:   @@snip [SourceOrFlow.java](/docs/src/test/java/jdocs/stream/operators/SourceOrFlow.java) { #concatLazy }

## Reactive Streams semantics

@@@div { .callout }

**emits** when the current stream has an element available; if the current input completes, it tries the next one

**backpressures** when downstream backpressures

**completes** when all upstreams complete

@@@
