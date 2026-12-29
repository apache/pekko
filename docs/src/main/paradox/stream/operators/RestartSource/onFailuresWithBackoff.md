<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# RestartSource.onFailuresWithBackoff

Wrap the given @apidoc[Source] with a @apidoc[Source] that will restart it when it fails using an exponential backoff. Notice that this @apidoc[Source] will not restart on completion of the wrapped flow.

@ref[Error handling](../index.md#error-handling)

## Signature

@apidoc[RestartSource.onFailuresWithBackoff](RestartSource$) { scala="#onFailuresWithBackoff[T](settings:org.apache.pekko.stream.RestartSettings)(sourceFactory:()=&gt;org.apache.pekko.stream.scaladsl.Source[T,_]):org.apache.pekko.stream.scaladsl.Source[T,org.apache.pekko.NotUsed]" java="#onFailuresWithBackoff(org.apache.pekko.stream.RestartSettings,org.apache.pekko.japi.function.Creator)" }

## Description

Wraps the given @apidoc[Source] with a @apidoc[Source] that will restart it when it fails using exponential backoff.
The backoff resets back to `minBackoff` if there hasn't been a restart within `maxRestartsWithin`  (which defaults to `minBackoff`).
 
This @apidoc[Source] will not emit a failure as long as maxRestarts is not reached.
The failure of the wrapped @apidoc[Source] is handled by restarting it.
However, the wrapped @apidoc[Source] can be cancelled by cancelling this @apidoc[Source].
When that happens, the wrapped @apidoc[Source], if currently running will, be cancelled and not restarted.
This can be triggered by the downstream cancelling, or externally by introducing a @ref[KillSwitch](../../stream-dynamic.md#controlling-stream-completion-with-killswitch) right after this @apidoc[Source] in the graph.

This uses the same exponential backoff algorithm as @apidoc[BackoffOpts$].

See also: 
 
* @ref:[RestartSource.withBackoff](../RestartSource/withBackoff.md)
* @ref:[RestartFlow.onFailuresWithBackoff](../RestartFlow/onFailuresWithBackoff.md)
* @ref:[RestartFlow.withBackoff](../RestartFlow/withBackoff.md)
* @ref:[RestartSink.withBackoff](../RestartSink/withBackoff.md)

## Examples

This shows that a Source is not restarted if it completes, only if it fails. Tick is only printed
three times as the `take(3)` means the inner source completes successfully after emitting the first 3 elements.

Scala
:  @@snip [Restart.scala](/docs/src/test/scala/docs/stream/operators/source/Restart.scala) { #restart-failure-inner-complete }

Java
:  @@snip [Restart.java](/docs/src/test/java/jdocs/stream/operators/source/Restart.java) { #restart-failure-inner-complete }

Here each function stands for a read. The fourth read throws when the `map` inside the source returned by the restart factory invokes it.
With the default stopping supervision, that source fails and `onFailuresWithBackoff` starts another attempt after a backoff.
The sink only logs integers. Moving the read to the sink or to a `map` after `onFailuresWithBackoff` would put the failure outside the restart boundary.
In `runExample`, the sink receives 1, 2 and 3 before the fourth read throws.
If you add a buffer or an asynchronous boundary after `map` inside the wrapped source, a failure can overtake elements still in transit.

Scala
:  @@snip [Restart.scala](/docs/src/test/scala/docs/stream/operators/source/Restart.scala) { #restart-failure-inner-failure }

Java
:  @@snip [Restart.java](/docs/src/test/java/jdocs/stream/operators/source/Restart.java) { #restart-failure-inner-failure }

To stop the stream from outside, use `runWithKillSwitch` instead of `runExample`. Both use the same restarting source.
Keep the returned kill switch and call `shutdown()` when you want to stop. This cancels the restarting source upstream
and signals normal completion downstream. You do not need to wait for a restart.

Scala
:  @@snip [Restart.scala](/docs/src/test/scala/docs/stream/operators/source/Restart.scala) { #restart-failure-inner-complete-kill-switch }

Java
:  @@snip [Restart.java](/docs/src/test/java/jdocs/stream/operators/source/Restart.java) { #restart-failure-inner-complete-kill-switch }

## Reactive Streams semantics

@@@div { .callout }

**emits** when the wrapped source emits

**backpressures** during backoff and when downstream backpressures

**completes** when the wrapped source completes or `maxRestarts` are reached within the given time limit

**cancels** when downstream cancels

@@@
