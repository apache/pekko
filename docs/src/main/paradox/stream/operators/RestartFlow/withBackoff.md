<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# RestartFlow.withBackoff

Wrap the given @apidoc[Flow] with a @apidoc[Flow] that will restart it when it fails or complete using an exponential backoff.

@ref[Error handling](../index.md#error-handling)

## Signature

@apidoc[RestartFlow.withBackoff](RestartFlow$) { scala="#withBackoff[In,Out](settings:org.apache.pekko.stream.RestartSettings)(flowFactory:()=&gt;org.apache.pekko.stream.scaladsl.Flow[In,Out,_]):org.apache.pekko.stream.scaladsl.Flow[In,Out,org.apache.pekko.NotUsed]" java="#withBackoff(org.apache.pekko.stream.RestartSettings,org.apache.pekko.japi.function.Creator)" }

## Description

Wrap the given @apidoc[Flow] with a @apidoc[Flow] that will restart it when it completes or fails using exponential backoff.
The backoff resets back to `minBackoff` if there hasn't been a restart within `maxRestartsWithin`  (which defaults to `minBackoff`).

The wrapped @apidoc[Flow] restarts when the restart settings allow it.
Once a terminal signal has been propagated without a restart, the other end can still finish,
but cannot cause the wrapped flow to restart.
Any termination signal sent to the wrapper is passed to the wrapped flow if it is running, without
restarting it.

When a restart is scheduled, both ends of the old wrapped @apidoc[Flow] are terminated.
In-flight elements may be lost because cancellation and element delivery are not coordinated.
During backoff, the wrapper backpressures.

This uses the same exponential backoff algorithm as @apidoc[BackoffOpts$].

See also: 
 
* @ref:[RestartSource.withBackoff](../RestartSource/withBackoff.md)
* @ref:[RestartSource.onFailuresWithBackoff](../RestartSource/onFailuresWithBackoff.md)
* @ref:[RestartFlow.onFailuresWithBackoff](../RestartFlow/onFailuresWithBackoff.md)
* @ref:[RestartSink.withBackoff](../RestartSink/withBackoff.md)

## Reactive Streams semantics

@@@div { .callout }

**emits** when the wrapped flow emits

**backpressures** during backoff and when the wrapped flow backpressures

**completes** when `maxRestarts` are reached within the given time limit

@@@
