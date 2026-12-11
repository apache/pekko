<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# PubSub.source

A source that will subscribe to a @apidoc[actor.typed.pubsub.Topic$] and stream messages published to the topic. 

@ref[Actor interop operators](../index.md#actor-interop-operators)

Each materialization starts a new subscription. The materialized `NotUsed` value does not acknowledge that the
topic has registered the subscriber. The topic sends live publications to its currently known subscribers.
New subscribers may also receive messages retained in the topic's startup replay buffer.

Note that it is not possible to propagate the backpressure from the running stream to the pub sub topic,
if the stream is backpressuring published messages are buffered up to a limit and if the limit is hit
the configurable `OverflowStrategy` decides what happens. It is not possible to use the `Backpressure`
strategy.


## Dependency

This operator is included in:

@@dependency[sbt,Maven,Gradle] {
bomGroup=org.apache.pekko bomArtifact=pekko-bom_$scala.binary.version$ bomVersionSymbols=PekkoVersion
symbol1=PekkoVersion
value1="$pekko.version$"
group="org.apache.pekko"
artifact="pekko-stream-typed_$scala.binary.version$"
version=PekkoVersion
}

## Signature

@apidoc[PubSub.source](stream.typed.*.PubSub$) { scala="#source[T](topicActor:org.apache.pekko.actor.typed.ActorRef[org.apache.pekko.actor.typed.pubsub.Topic.Command[T]],bufferSize:Int,overflowStrategy:org.apache.pekko.stream.OverflowStrategy):org.apache.pekko.stream.scaladsl.Source[T,org.apache.pekko.NotUsed]" java="#source(org.apache.pekko.actor.typed.ActorRef,int,org.apache.pekko.stream.OverflowStrategy)" }

## Reactive Streams semantics

@@@div { .callout }

**emits** when downstream has demand for a message delivered by the topic

**completes** never on its own; stopping the topic actor does not complete the source

@@@
