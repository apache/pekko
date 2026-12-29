<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Unzip

Takes a stream of two element tuples and unzips the two elements into two different downstreams.

@ref[Fan-out operators](index.md#fan-out-operators)

## Signature

@apidoc[stream.*.Unzip$]

## Description

Takes a stream of two element tuples and unzips the two elements into two different downstreams.

![Unzip marble diagram](../../images/operators/Unzip.svg)

If one output cancels, the other can still receive its part of each subsequent pair.

## Reactive Streams semantics

@@@div { .callout }

**emits** when an input element is available and every open output has demand

**backpressures** when any open output lacks demand

**completes** when upstream completes

**cancels** upstream when the last open output cancels

@@@

