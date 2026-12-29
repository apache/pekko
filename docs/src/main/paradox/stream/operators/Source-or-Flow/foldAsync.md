<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# foldAsync

Just like `fold` but receives a function that results in a @scala[`Future`] @java[`CompletionStage`] to the next value.

@ref[Simple operators](../index.md#simple-operators)

## Signature

@apidoc[Source.foldAsync](Source) { scala="#foldAsync[T](zero:T)(f:(T,Out)=&gt;scala.concurrent.Future[T]):FlowOps.this.Repr[T]" java="#foldAsync(java.lang.Object,org.apache.pekko.japi.function.Function2)" }
@apidoc[Flow.foldAsync](Flow) { scala="#foldAsync[T](zero:T)(f:(T,Out)=&gt;scala.concurrent.Future[T]):FlowOps.this.Repr[T]" java="#foldAsync(java.lang.Object,org.apache.pekko.japi.function.Function2)" }

## Description

Just like `fold` but receives a function that results in a @scala[`Future`] @java[`CompletionStage`] to the next value.

![foldAsync marble diagram](../../../images/operators/foldAsync.svg)

@@@ warning

Note that the `zero` value must be immutable, because otherwise
the same mutable instance would be shared across different threads
when running the stream more than once.

@@@

## Example

`foldAsync` is typically used to 'fold up' the incoming values into an aggregate asynchronously. 
For example, you might want to summarize the incoming values into a histogram:

Scala
:   @@snip [FoldAsync.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/FoldAsync.scala) { #imports #foldAsync }

Java
:   @@snip [FoldAsync.java](/docs/src/test/java/jdocs/stream/operators/SourceOrFlow.java) { #foldAsync }

## Reactive Streams semantics

@@@div { .callout }

**emits** the final accumulator once downstream requests it, upstream has completed and any pending fold step has finished. For an empty stream, this is the `zero` value.

**backpressures** when downstream backpressures

**completes** after emitting the final accumulator

@@@

