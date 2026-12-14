<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Source.future

Send the single value of the `Future` when it completes and there is demand.

@ref[Source operators](../index.md#source-operators)

## Signature

@apidoc[Source.future](Source$) { scala="#future[T](futureElement:scala.concurrent.Future[T]):org.apache.pekko.stream.scaladsl.Source[T,org.apache.pekko.NotUsed]" }

## Description

Send the single value of the `Future` when it completes and there is demand.
If the future fails the stream is failed with that exception.

![Source.future marble diagram](../../../images/operators/Source/future.svg)

For the corresponding operator for the Java standard library `CompletionStage` see @ref:[completionStage](completionStage.md).

## Example

Scala
:  @@snip [SourceFromFuture.scala](/docs/src/test/scala/docs/stream/operators/SourceOperators.scala) { #sourceFromFuture }

## Reactive Streams semantics

@@@div { .callout }

**emits** the future completes

**completes** after the future has completed

@@@
