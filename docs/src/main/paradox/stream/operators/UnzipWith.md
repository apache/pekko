<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# UnzipWith

Splits each element of input into multiple downstreams using a function

@ref[Fan-out operators](index.md#fan-out-operators)

## Signature

@apidoc[stream.*.UnzipWith$]

## Description

Splits each element of input into multiple downstreams using a function

![UnzipWith marble diagram](../../images/operators/UnzipWith.svg)

If one output cancels, the remaining outputs can still receive their parts of each subsequent element.

## Reactive Streams semantics

@@@div { .callout }

**emits** when an input element is available and every open output has demand

**backpressures** when any open output lacks demand

**completes** when upstream completes

**cancels** upstream when the last open output cancels

@@@


