<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# RetryFlow.withBackoff

Wrap the given @apidoc[Flow] and retry individual elements in that stream with an exponential backoff. While retries remain, a decider can use each result to request another attempt.

@ref[Error handling](../index.md#error-handling)

## Signature

@apidoc[RetryFlow.withBackoff](RetryFlow$) { scala="#withBackoff[In,Out,Mat](minBackoff:scala.concurrent.duration.FiniteDuration,maxBackoff:scala.concurrent.duration.FiniteDuration,randomFactor:Double,maxRetries:Int,flow:org.apache.pekko.stream.scaladsl.Flow[In,Out,Mat])(decideRetry:(In,Out)=&gt;Option[In]):org.apache.pekko.stream.scaladsl.Flow[In,Out,Mat]" java="#withBackoff(java.time.Duration,java.time.Duration,double,int,org.apache.pekko.stream.javadsl.Flow,org.apache.pekko.japi.function.Function2)" }

## Description

If retries remain, the `decideRetry` function receives the input and the result emitted by the wrapped `flow`. It may return an element to retry.

The retry backoff is controlled by the `minBackoff`, `maxBackoff` and `randomFactor` parameters.
`maxRetries` limits retries per element after the initial attempt. Use `0` for no retries.
Any negative value lets `decideRetry` request retries without a count limit.

The wrapped `flow` must have **one-in one-out semantics**. It may not filter, nor duplicate elements. The `RetryFlow` fails if the wrapped flow emits more than one response for an input, and waits if the wrapped flow stays open without a response. The wrapped flow only receives one element at a time.

The first argument to `decideRetry` is the input to the current attempt. Suppose the first attempt
uses `A` and `decideRetry` requests a retry with `B`. If `decideRetry` is called for the result of
that retry, it receives `B` as its first argument, not `A`.
When `decideRetry` returns @scala[`None`]@java[`Optional.empty`], no retries will be issued, and the response will be emitted downstream.

A retry is sent only after the backoff has elapsed and the wrapped flow is ready to receive it.
If the wrapped flow stops accepting input normally, any response from the current attempt is emitted as the final
result. If it completes or stops accepting input before a scheduled retry can be sent, the last received response is
emitted instead. Once a retry has been sent, an earlier response is not replayed if the flow completes without
responding to that attempt. A failure from the wrapped flow is propagated rather than retried.

@@@ note

This API @ref:[may be changed](../../../common/may-change.md) in further patch releases.

@@@

This example wraps a `flow` handling @scala[`Int`s]@java[`Integer`s], and retries elements unless the result is 0 or negative, or `maxRetries` is hit.

Scala
:   @@snip [RetryFlowSpec.scala](/stream-tests/src/test/scala/org/apache/pekko/stream/scaladsl/RetryFlowSpec.scala) { #withBackoff-demo }

Java
:   @@snip [RetryFlowTest.java](/stream-tests/src/test/java/org/apache/pekko/stream/javadsl/RetryFlowTest.java) { #withBackoff-demo }

### Retrying a failed asynchronous lookup

Suppose `lookup(key)` is an idempotent read that returns a @scala[`Future[String]`]@java[`CompletionStage<String>`]
with a non-null value on success. We want to retry a `TimeoutException`, but not other failures.

Convert the timeout to a **result element** inside `mapAsync(1)`, before it can fail the stream.
Each success or timeout then produces one result for the key.
@java[Declare the result types inside the enclosing class. The Java example handles a timeout directly or wrapped once in a `CompletionException`.]

Scala
:   @@snip [RetryFlowSpec.scala](/stream-tests/src/test/scala/org/apache/pekko/stream/scaladsl/RetryFlowSpec.scala) { #async-lookup }

Java
:   @@snip [RetryFlowTest.java](/stream-tests/src/test/java/org/apache/pekko/stream/javadsl/RetryFlowTest.java) { #lookup-outcome }

    @@snip [RetryFlowTest.java](/stream-tests/src/test/java/org/apache/pekko/stream/javadsl/RetryFlowTest.java) { #async-lookup }

With `maxRetries = 1`, suppose A times out once and then succeeds, and B succeeds on its first try.
The calls are A, A, B, and the two successes reach downstream in order. If A times out twice,
the second timeout is emitted as
@scala[`Left(timeout)`]@java[`TimedOut(timeout)`] without another retry decision.

An unexpected failure still fails the stream under the default stopping strategy. It is not a
result for `decideRetry`. Dropping an input with resuming or restarting supervision, or returning
a successful `null` from `mapAsync`, does not produce a result either. While the wrapped flow stays
open without replying to A, B must wait. Backoff starts **after** a retry decision; it does not
set a timeout on the lookup.

## Reactive Streams semantics

@@@div { .callout }

**emits** when the wrapped flow emits, and either `maxRetries` is reached or `decideRetry` returns @scala[`None`]@java[`Optional.empty`], or with the last response when the wrapped flow ends normally before its retry can be sent

**backpressures** during backoff, when the wrapped flow backpressures, or when downstream backpressures

**completes** when upstream or the wrapped flow completes

**cancels** when downstream or the wrapped flow cancels

@@@
