<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Source.futureSource

Streams the elements of the given future source once it successfully completes.

@ref[Source operators](../index.md#source-operators)

## Signature

@apidoc[Source.futureSource](Source$) { scala="#futureSource[T,M](futureSource:scala.concurrent.Future[org.apache.pekko.stream.scaladsl.Source[T,M]]):org.apache.pekko.stream.scaladsl.Source[T,scala.concurrent.Future[M]]" }


## Description

Streams the elements of the given future source once it successfully completes. 
If the future fails the stream is failed.

![Source.futureSource marble diagram](../../../images/operators/Source/futureSource.svg)

For the corresponding operator for the Java standard library `CompletionStage` see @ref:[completionStageSource](completionStageSource.md).

## Example

Suppose we are accessing a remote service that streams user data over HTTP/2 or a WebSocket. We can model that 
as a @apidoc[Source[User,NotUsed]] but that source will only be available once the connection has been established.

Scala
: @@snip [FutureSource.scala](/docs/src/test/scala/docs/stream/operators/source/FutureSource.scala) { #sourceFutureSource }

## Reactive Streams semantics

@@@div { .callout }

**emits** the next value from the *future* source, once it has completed

**completes** after the *future* source completes

@@@
