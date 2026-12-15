<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Flow.flattenOptional

Collect the value of `Optional` from all the elements passing through this flow , empty `Optional` is filtered out.

@ref[Simple operators](../index.md#simple-operators)

## Signature

@apidoc[Flow.flattenOptional](Flow$) { java="#flattenOptional()" }


## Description

Creates a `Flow` that emits the value of each present @javadoc[Optional](java.util.Optional) element passing through it,
while empty `Optional` elements are filtered out (dropped).

![Flow.flattenOptional marble diagram](../../../images/operators/Flow/flattenOptional.svg)

## Reactive Streams semantics

@@@div { .callout }

**Emits when** the current @javadoc[Optional](java.util.Optional)'s value is present.

**Backpressures when** the value of the current @javadoc[Optional](java.util.Optional) is present and downstream backpressures.

**Completes when** upstream completes.

**Cancels when** downstream cancels.
@@@

