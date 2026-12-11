<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# ActorFlow.askWithStatusAndContext

Use the "Ask Pattern" to send each stream element (without the context) as an `ask` to the target actor (of the new actors API), and expect a reply of Type @scala[`StatusReply[T]`]@java[`StatusReply<T>`] where the T will be unwrapped and emitted downstream.

@ref[Actor interop operators](../index.md#actor-interop-operators)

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

@apidoc[ActorFlow.askWithStatusAndContext](ActorFlow$) { scala="#askWithStatusAndContext%5BI,Q,A,Ctx%5D(parallelism:Int)(ref:org.apache.pekko.actor.typed.ActorRef%5BQ%5D)(makeMessage:(I,org.apache.pekko.actor.typed.ActorRef%5Borg.apache.pekko.pattern.StatusReply%5BA%5D%5D)=%3EQ)(implicittimeout:org.apache.pekko.util.Timeout):org.apache.pekko.stream.scaladsl.Flow%5B(I,Ctx),(A,Ctx),org.apache.pekko.NotUsed%5D" java="#askWithStatusAndContext(org.apache.pekko.actor.typed.ActorRef,java.time.Duration,org.apache.pekko.japi.function.Function2)" }

## Description

Use the @ref[Ask pattern](../../../typed/interaction-patterns.md#request-response-with-ask-from-outside-an-actor) to send a request-reply message to the target `ref` actor when you expect the reply to be `org.apache.pekko.pattern.StatusReply`.
The stream context is not sent, instead it is locally recombined to the actor's reply.

With the default supervision strategy, an ask timeout fails the stream with a `java.util.concurrent.TimeoutException`.

The `ask` operator requires

* the actor `ref`,
* a `makeMessage` function to create the message sent to the actor from the incoming element, and the actor ref accepting the actor's reply message 
* a timeout.

### Configure parallelism in Java

The Java `askWithStatusAndContext` method uses a parallelism of two. To choose a different limit for in-flight requests, use
@ref:[`askWithContext`](askWithContext.md) with your limit and unwrap each `StatusReply` afterward. In this example,
`Ask` takes a `String` and an `ActorRef<StatusReply<String>>`; the context is an `Integer`.

Java
:   ```java
    Flow<Pair<String, Integer>, Pair<StatusReply<String>, Integer>, NotUsed> pending =
        ActorFlow.askWithContext(4, actorRef, timeout, Ask::new);
    Flow<Pair<String, Integer>, Pair<String, Integer>, NotUsed> askFlow =
        pending.map(reply -> Pair.create(reply.first().getValue(), reply.second()));
    ```

The flow keeps the original context and emits replies in input order. `getValue()` throws the failure in an error reply.

## Reactive Streams semantics

@@@div { .callout }

**emits** when the futures (in submission order) created by the ask pattern internally are completed

**backpressures** when the number of futures reaches the configured parallelism and the downstream backpressures

**completes** when upstream completes and all futures have been completed and all elements have been emitted

**fails** when the flow receives the target actor's termination notification while it is still watching the actor.
The flow stops watching when it observes upstream completion, but pending asks without replies can still time out.
With the default supervision strategy, an ask timeout or a `StatusReply.error` fails the stream.

**cancels** when downstream cancels

@@@
