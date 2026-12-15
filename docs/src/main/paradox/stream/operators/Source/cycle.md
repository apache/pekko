<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Source.cycle

Emit the elements of successive iterators in order.

@ref[Source operators](../index.md#source-operators)

## Signature

@apidoc[Source.cycle](Source$) { scala="#cycle[T](f:()=&gt;Iterator[T]):org.apache.pekko.stream.scaladsl.Source[T,org.apache.pekko.NotUsed]" java="#cycle(org.apache.pekko.japi.function.Creator)" }


## Description

Each materialization starts independently. Supply a fresh, non-empty iterator on every
call. The source calls the factory on its first pull and again when the current iterator
runs out. It can check for exhaustion immediately after emitting an element, so the
next iterator may be created before another downstream request arrives.

![Source.cycle marble diagram](../../../images/operators/Source/cycle.svg)

With the default supervision strategy, an empty iterator fails the stream with
`IllegalArgumentException`, even after a successful cycle.

## Examples

Scala
:  @@snip [cycle.scala](/stream-tests/src/test/scala/org/apache/pekko/stream/scaladsl/SourceSpec.scala) { #cycle }

Java
:  @@snip [cycle.java](/stream-tests/src/test/java/org/apache/pekko/stream/javadsl/SourceTest.java) { #cycle }


Example of an empty iterator:

Scala
:  @@snip [cycleError.scala](/stream-tests/src/test/scala/org/apache/pekko/stream/scaladsl/SourceSpec.scala) { #cycle-error }

Java
:  @@snip [cycle.java](/stream-tests/src/test/java/org/apache/pekko/stream/javadsl/SourceTest.java) { #cycle-error }

## Reactive Streams semantics

@@@div { .callout }

**emits** the next element of the current iterator

**completes** never

@@@
