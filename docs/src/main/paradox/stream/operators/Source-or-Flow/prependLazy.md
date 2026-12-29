<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# prependLazy

Prepends the given source to the flow, consuming it until completion before the original source is consumed.

@ref[Fan-in operators](../index.md#fan-in-operators)

## Signature

@apidoc[Source.prependLazy](Source) { scala="#prependLazy[U&gt;:Out,Mat2](that:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[U],Mat2]):FlowOps.this.Repr[U]" java="#prependLazy(org.apache.pekko.stream.Graph)" }
@apidoc[Flow.prependLazy](Flow) { scala="#prependLazy[U&gt;:Out,Mat2](that:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[U],Mat2]):FlowOps.this.Repr[U]" java="#prependLazy(org.apache.pekko.stream.Graph)" }


## Description

Prepends the given source to the flow, consuming it until completion before the original source is consumed.

![prependLazy marble diagram](../../../images/operators/prependLazy.svg)

Both streams will be materialized together, however, the original stream will be pulled for the first time only after the prepended upstream was completed. (In contrast, @ref[prepend](prepend.md), introduces single-element buffers after both, original and given sources so that the original source is also pulled once immediately.)

Use `prependLazyMat` to combine the materialized values without changing when the original stream is pulled.

See also @ref[prepend](prepend.md) which is detached.

## Example
Scala
:   @@snip [FlowPrependSpec.scala](/stream-tests/src/test/scala/org/apache/pekko/stream/scaladsl/FlowPrependSpec.scala) { #prependLazy }

Java
:   @@snip [SourceOrFlow.java](/docs/src/test/java/jdocs/stream/operators/SourceOrFlow.java) { #prependLazy }

## Reactive Streams semantics

@@@div { .callout }

**emits** when the given stream has an element available; if the given input completes, it tries the current one

**backpressures** when downstream backpressures

**completes** when all upstreams complete

@@@
