<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# intersperse

Intersperse stream with provided element similar to `List.mkString`.

@ref[Simple operators](../index.md#simple-operators)

## Signature

@apidoc[Source.intersperse](Source) { scala="#intersperse[T&gt;:Out](start:T,inject:T,end:T):FlowOps.this.Repr[T]" java="#intersperse(java.lang.Object,java.lang.Object,java.lang.Object)" }
@apidoc[Flow.intersperse](Flow) {  scala="#intersperse[T&gt;:Out](start:T,inject:T,end:T):FlowOps.this.Repr[T]" java="#intersperse(java.lang.Object,java.lang.Object,java.lang.Object)" }


## Description

Intersperse stream with provided element similar to `List.mkString`. It can inject start and end marker elements to stream.

![intersperse marble diagram](../../../images/operators/intersperse.svg)

## Example

The following takes a stream of integers, converts them to strings and then adds a `[` at the start, `, ` between each
element and a `]` at the end.

Scala
:  @@snip [Intersperse.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/Intersperse.scala) { #intersperse }

Java
:  @@snip [Intersperse.java](/docs/src/test/java/jdocs/stream/operators/sourceorflow/Intersperse.java) { #intersperse }


## Reactive Streams semantics

@@@div { .callout }

**emits** when upstream emits an element or before with the *start* element if provided

**backpressures** when downstream backpressures

**completes** when upstream completes

@@@

