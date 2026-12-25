<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Broadcast

Emit each incoming element to each of `n` outputs.

@ref[Fan-out operators](index.md#fan-out-operators)

## Signature

@apidoc[stream.*.Broadcast]

## Description

Emit each incoming element to each of `n` outputs.

![Broadcast marble diagram](../../images/operators/Broadcast.svg)

## Example

`Broadcast` sends the integers 1 through 10 to three sinks. The first counts the elements, the second
finds the minimum and the third finds the maximum. Because the input is non-empty, the last two sinks
can use `reduce` to start with the first element. Starting the minimum at zero would give a result
that is not in the input.

The graph materializes all three results. When the stream completes, the count is 10, the minimum is 1
and the maximum is 10.

Scala
:   @@snip [BroadcastDocExample.scala](/docs/src/test/scala/docs/stream/operators/BroadcastDocExample.scala) { #broadcast }

Java
:   @@snip [BroadcastDocExample.java](/docs/src/test/java/jdocs/stream/operators/BroadcastDocExample.java) { #import #broadcast }

The next graph uses the same source and sinks with an asynchronous boundary on each branch.
The branches can now run in parallel, but they need not run at the same time. The results are the same.

Scala
:   @@snip [BroadcastDocExample.scala](/docs/src/test/scala/docs/stream/operators/BroadcastDocExample.scala) { #broadcast-async }

Java
:   @@snip [BroadcastDocExample.java](/docs/src/test/java/jdocs/stream/operators/BroadcastDocExample.java) { #broadcast-async }

 

## Reactive Streams semantics

@@@div { .callout }

**emits** when all of the outputs stops backpressuring and there is an input element available

**backpressures** when any of the outputs backpressures

**completes** when upstream completes

**cancels** depends on the `eagerCancel` flag. If it is true, when any downstream cancels, if false, when all downstreams cancel.

@@@


