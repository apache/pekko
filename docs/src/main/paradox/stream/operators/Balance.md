<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Balance

Fan out a stream to one or more outputs.

@ref[Fan-out operators](index.md#fan-out-operators)

## Signature

@apidoc[stream.*.Balance]

## Description

Each upstream element is emitted to the first available downstream consumer. At least one output is required.

![Balance marble diagram](../../images/operators/Balance.svg)

The factory overloads that omit `eagerCancel` set it to `false`. To cancel upstream when any downstream cancels,
use `new Balance[Int](2, waitForAllDownstreams = false, eagerCancel = true)` in Scala or
`Balance.create(2, false, true)` in Java.

## Reactive Streams semantics

@@@div { .callout }

**emits** when any of the outputs stops backpressuring; emits the element to the first available output

**backpressures** when all of the outputs backpressure

**completes** when upstream completes

**cancels** depends on the `eagerCancel` flag. If it is true, when any downstream cancels, if false, when all downstreams cancel.

@@@

