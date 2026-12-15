<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Source.single

Stream a single object once.

@ref[Source operators](../index.md#source-operators)

## Signature

@apidoc[Source.single](Source$) { scala="#single[T](element:T):org.apache.pekko.stream.scaladsl.Source[T,org.apache.pekko.NotUsed]" java="#single(T)" }

## Description

Stream a single object once and complete thereafter.

![Source.single marble diagram](../../../images/operators/Source/single.svg)

See also:

* @ref:[`repeat`](repeat.md) Stream a single object repeatedly.
* @ref:[`tick`](tick.md) A periodical repetition of an arbitrary object.
* @ref:[`cycle`](cycle.md) Stream iterator in cycled manner.

## Examples

Scala
:  @@snip [source.scala](/stream-tests/src/test/scala/org/apache/pekko/stream/scaladsl/SourceSpec.scala) { #imports #source-single }

Java
:   @@snip [source.java](/stream-tests/src/test/java/org/apache/pekko/stream/javadsl/SourceTest.java) { #imports #source-single }

## Reactive Streams semantics

@@@div { .callout }

**emits** the value once

**completes** when the single value has been emitted

@@@
