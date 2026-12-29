<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# RestartSink.withBackoff

Wrap a @apidoc[Sink] so that it can restart after it cancels its input, using exponential backoff.

@ref[Error handling](../index.md#error-handling)

## Signature

@apidoc[RestartSink.withBackoff](RestartSink$) { scala="#withBackoff[T](settings:org.apache.pekko.stream.RestartSettings)(sinkFactory:()=&gt;org.apache.pekko.stream.scaladsl.Sink[T,_]):org.apache.pekko.stream.scaladsl.Sink[T,org.apache.pekko.NotUsed]"  java="#withBackoff(org.apache.pekko.stream.RestartSettings,org.apache.pekko.japi.function.Creator)" }

## Description

When the wrapped sink cancels its input, `RestartSink` restarts it if its restart limit allows it and the cancellation cause
passes `RestartSettings.withRestartOn`. By default, both normal cancellations and cancellations with a failure cause can
trigger a restart. If the predicate rejects the cause or the restart limit has been reached, the wrapper cancels upstream
with that cause. The backoff resets to `minBackoff` if there hasn't been a restart within `maxRestartsWithin`
(which defaults to `minBackoff`).

To restart only on failures reported through cancellation, reject `NonFailureCancellation`. The following examples use
existing `settings` and a `sinkFactory`. Include any other restart conditions in the same predicate.

Scala
:   ```scala
    val failuresOnly = settings.withRestartOn(cause =>
      !cause.isInstanceOf[org.apache.pekko.stream.SubscriptionWithCancelException.NonFailureCancellation])
    val restarted = RestartSink.withBackoff(failuresOnly)(sinkFactory)
    ```

Java
:   ```java
    RestartSettings failuresOnly =
        settings.withRestartOn(
            cause -> !(cause instanceof org.apache.pekko.stream.SubscriptionWithCancelException.NonFailureCancellation));
    Sink<String, NotUsed> restarted = RestartSink.withBackoff(failuresOnly, sinkFactory);
    ```

This only checks causes delivered to the wrapper. Plain Reactive Streams `Subscription.cancel()` does not carry a failure
cause, and `RestartSink` does not watch the wrapped sink's materialized value.

If upstream completes or fails, the currently running sink receives that signal and is not restarted. A
@ref[KillSwitch](../../stream-dynamic.md#controlling-stream-completion-with-killswitch) immediately upstream can send
either signal.

The restart process is inherently lossy, since there is no coordination between cancelling and the sending of
messages. When the wrapped @apidoc[Sink] does cancel, this @apidoc[Sink] will backpressure, however any elements already
sent may have been lost.

This uses the same exponential backoff algorithm as @apidoc[BackoffOpts$].

See also: 
 
* @ref:[RestartSource.withBackoff](../RestartSource/withBackoff.md)
* @ref:[RestartSource.onFailuresWithBackoff](../RestartSource/onFailuresWithBackoff.md)
* @ref:[RestartFlow.onFailuresWithBackoff](../RestartFlow/onFailuresWithBackoff.md)
* @ref:[RestartFlow.withBackoff](../RestartFlow/withBackoff.md)

## Reactive Streams semantics

@@@div { .callout }

**backpressures** during backoff and when the wrapped sink backpressures

**terminates** when upstream completes or fails

**cancels upstream** when the wrapped sink cancels and either its cause is rejected by the predicate or the restart limit has been reached

@@@
