<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# RetryFlow.withBackoffAndContext

Wrap the given @apidoc[FlowWithContext] and retry individual elements in that stream with an exponential backoff. While retries remain, a decider can use each result and its context to request another attempt.

@ref[Error handling](../index.md#error-handling)

## Signature

@apidoc[RetryFlow.withBackoffAndContext](RetryFlow$) { scala="#withBackoffAndContext[In,CtxIn,Out,CtxOut,Mat](minBackoff:scala.concurrent.duration.FiniteDuration,maxBackoff:scala.concurrent.duration.FiniteDuration,randomFactor:Double,maxRetries:Int,flow:org.apache.pekko.stream.scaladsl.FlowWithContext[In,CtxIn,Out,CtxOut,Mat])(decideRetry:((In,CtxIn),(Out,CtxOut))=&gt;Option[(In,CtxIn)]):org.apache.pekko.stream.scaladsl.FlowWithContext[In,CtxIn,Out,CtxOut,Mat]" java="#withBackoffAndContext(java.time.Duration,java.time.Duration,double,int,org.apache.pekko.stream.javadsl.FlowWithContext,org.apache.pekko.japi.function.Function2)" }


## Description

While retries remain, `decideRetry` receives two @scala[tuples]@java[`org.apache.pekko.japi.Pair`s]:
the input and context of the current attempt, and the result and context emitted by the wrapped `flow`.
It can return a new input and context to retry after backoff.

The retry backoff is controlled by the `minBackoff`, `maxBackoff` and `randomFactor` parameters.
`maxRetries` limits retries per element after the initial attempt. Use `0` for no retries.
Any negative value lets `decideRetry` request retries without a count limit.

The wrapped `flow` must have **one-in one-out semantics**. It may not filter, nor duplicate elements. The `RetryFlow` fails if the wrapped flow emits more than one response for an input, and waits if the wrapped flow stays open without a response. The wrapped flow only receives one element at a time.

If `decideRetry` returns @scala[`None`]@java[`Optional.empty`], the result and its context go downstream.
Once the retry budget is exhausted, the result and its context go downstream without calling `decideRetry`.
For example, with `maxRetries = 1`, the decider can request a second attempt but does not see its result.

A retry is sent only after the backoff has elapsed and the wrapped flow is ready to receive it.
If the wrapped flow stops accepting input normally, any response from the current attempt is emitted as the final
result. If it completes or stops accepting input before a scheduled retry can be sent, the last received response is
emitted instead. Once a retry has been sent, an earlier response is not replayed if the flow completes without
responding to that attempt. A failure from the wrapped flow is propagated rather than retried.

@@@ note

This API @ref:[may be changed](../../../common/may-change.md) in further patch releases.

@@@

This example wraps a `flow` handling @scala[`Int`s]@java[`Integer`s] with `SomeContext` in context, and retries elements unless the result is 0 or negative, or `maxRetries` is hit.

Scala
:   @@snip [RetryFlowSpec.scala](/stream-tests/src/test/scala/org/apache/pekko/stream/scaladsl/RetryFlowSpec.scala) { #retry-success }

Java
:   @@snip [RetryFlowTest.java](/stream-tests/src/test/java/org/apache/pekko/stream/javadsl/RetryFlowTest.java) { #retry-success }

## Reactive Streams semantics

@@@div { .callout }

**emits** when the wrapped flow emits, and either `maxRetries` is reached or `decideRetry` returns @scala[`None`]@java[`Optional.empty`], or with the last response when the wrapped flow ends normally before its retry can be sent

**backpressures** during backoff, when the wrapped flow backpressures, or when downstream backpressures

**completes** when upstream or the wrapped flow completes

**cancels** when downstream or the wrapped flow cancels

@@@
