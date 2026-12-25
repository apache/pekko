<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# never

Never emit any elements, never complete and never fail.

@ref[Source operators](../index.md#source-operators)

@ref:[`Source.empty`](empty.md), a source which emits nothing and completes immediately.

## Signature

@apidoc[Source.never](Source$) { scala="#never[T]:org.apache.pekko.stream.scaladsl.Source[T,org.apache.pekko.NotUsed]" java="#never()" }

## Description

Create a source which never emits any elements, never completes and never fails. Useful for tests.

![Source.never marble diagram](../../../images/operators/Source/never.svg)

## Reactive Streams semantics

@@@div { .callout }

**emits** never

**completes** never

@@@
