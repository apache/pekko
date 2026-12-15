<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# scanAsync

Just like @ref[`scan`](./scan.md) but receives a function that results in a @scala[`Future`] @java[`CompletionStage`] to the next value.

@ref[Simple operators](../index.md#simple-operators)

## Signature

@apidoc[Source.scanAsync](Source) { scala="#scanAsync[T](zero:T)(f:(T,Out)=&gt;scala.concurrent.Future[T]):FlowOps.this.Repr[T]" java="#scanAsync(java.lang.Object,org.apache.pekko.japi.function.Function2)" }
@apidoc[Flow.scanAsync](Flow) { scala="#scanAsync[T](zero:T)(f:(T,Out)=&gt;scala.concurrent.Future[T]):FlowOps.this.Repr[T]" java="#scanAsync(java.lang.Object,org.apache.pekko.japi.function.Function2)" }


## Description

Like `scan`, `scanAsync` emits the initial value `zero` on first demand.
If the input completes normally without emitting any elements, the only output is `zero`.
For each input element, the function takes the current value and the element and returns a
@scala[`Future`]@java[`CompletionStage`]. The stream emits the resolved value and uses it as the next accumulator.

![scanAsync marble diagram](../../../images/operators/scanAsync.svg)

@@@ warning

Note that the `zero` value must be immutable, because otherwise
the same mutable instance would be shared across different threads
when running the stream more than once.

@@@

## Example

The example emits `0` first, then the running sums `1`, `3`, `6`, `10` and `15`.

Scala
:  @@snip [ScanAsync.scala](/docs/src/test/scala/docs/stream/operators/sourceorflow/ScanAsync.scala) { #scan-async }

Java
:  @@snip [SourceOrFlow.java](/docs/src/test/java/jdocs/stream/operators/SourceOrFlow.java) { #scan-async }

@@@ warning

In an actual application the future would probably involve some external API that returns a @scala[`Future`]
@java[`CompletionStage`] rather than an immediately completed value.

@@@

## Reactive Streams semantics

@@@div { .callout }

**emits** `zero` on first demand, then each new value when the corresponding @scala[`Future`]@java[`CompletionStage`] completes successfully

**backpressures** when downstream backpressures

**completes** when upstream has completed and the operator has emitted `zero` and any pending result

@@@
