<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# RestartSourceWithContext.onFailuresWithBackoff

Wrap the given @apidoc[SourceWithContext] with a @apidoc[SourceWithContext] that will restart it when it fails using an exponential backoff. Notice that this @apidoc[SourceWithContext] will not restart on completion of the wrapped source.

@ref[Error handling](../index.md#error-handling)

## Signature

@apidoc[RestartSourceWithContext.onFailuresWithBackoff](RestartSourceWithContext$) { scala="#onFailuresWithBackoff[T,C](settings:org.apache.pekko.stream.RestartSettings)(sourceFactory:()=&gt;org.apache.pekko.stream.scaladsl.SourceWithContext[T,C,_]):org.apache.pekko.stream.scaladsl.SourceWithContext[T,C,org.apache.pekko.NotUsed]" java="#onFailuresWithBackoff(org.apache.pekko.stream.RestartSettings,org.apache.pekko.japi.function.Creator)" }

## Description

Wraps the given @apidoc[SourceWithContext] with a @apidoc[SourceWithContext] that will restart it when it fails using exponential backoff.
The backoff resets back to `minBackoff` if there hasn't been a restart within `maxRestartsWithin` (which defaults to `minBackoff`).

This is @ref[RestartSource.onFailuresWithBackoff](../RestartSource/onFailuresWithBackoff.md) for a source that carries a context with each element,
see @ref[Context Propagation](../../stream-context.md) for a general overview of context propagation.

This @apidoc[SourceWithContext] will not emit a failure as long as maxRestarts is not reached.
The failure of the wrapped @apidoc[SourceWithContext] is handled by restarting it.
However, the wrapped @apidoc[SourceWithContext] can be cancelled by cancelling this @apidoc[SourceWithContext].
When that happens, the wrapped @apidoc[SourceWithContext], if currently running, will be cancelled and not restarted.

A restart starts a new source from the factory. Elements, and their contexts, that the failed source had not emitted yet are lost,
and the new source decides where it continues from. If the context is an offset used for at-least-once processing,
let the factory continue from the last offset that was processed downstream.

This uses the same exponential backoff algorithm as @apidoc[BackoffOpts$].

See also:

* @ref:[RestartSourceWithContext.withBackoff](../RestartSourceWithContext/withBackoff.md)
* @ref:[RestartSource.onFailuresWithBackoff](../RestartSource/onFailuresWithBackoff.md)
* @ref:[RestartSource.withBackoff](../RestartSource/withBackoff.md)

## Example

The first source created by the factory fails when it reads the third record. `onFailuresWithBackoff` calls the factory
again after a backoff. The second source reads from the start again, so the first two records are emitted twice,
and the stream completes when the second source completes.

Scala
:  @@snip [snip](/docs/src/test/scala/docs/stream/operators/WithContextSpec.scala) { #restartSourceWithContextOnFailuresWithBackoff }

Java
:  @@snip [snip](/docs/src/test/java/jdocs/stream/operators/WithContextTest.java) { #imports #restartImports #restartSourceWithContextOnFailuresWithBackoff }

## Reactive Streams semantics

@@@div { .callout }

**emits** when the wrapped source emits

**backpressures** during backoff and when downstream backpressures

**completes** when the wrapped source completes or `maxRestarts` are reached within the given time limit

**cancels** when downstream cancels

@@@
