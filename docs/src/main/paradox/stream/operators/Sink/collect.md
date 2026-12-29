<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Sink.collect

Collect all input elements using a Java @javadoc[Collector](java.util.stream.Collector).

@ref[Sink operators](../index.md#sink-operators)

## Signature

@apidoc[Sink.collect](Sink$) { java="#collect(java.util.stream.Collector)" }

## Description

A @javadoc[Sink](pekko.stream.javadsl.Sink) which materializes into a @javadoc[CompletionStage](java.util.concurrent.CompletionStage) 
which will be completed with a result of the Java @javadoc[Collector](java.util.stream.Collector) transformation and reduction operations.

![Sink.collect marble diagram](../../../images/operators/Sink/collect.svg)

## Example

Given a stream of numbers we can collect the numbers into a `List` with the `collect` operator and `Collectors.toList()`

Java
:   @@snip [SinkTest.java](/stream-tests/src/test/java/org/apache/pekko/stream/javadsl/SinkTest.java) { #collect-to-list }


## Reactive Streams semantics

@@@div { .callout }

**cancels** when the @javadoc[Collector](java.util.stream.Collector) throws an exception 

**backpressures** when the @javadoc[Collector](java.util.stream.Collector)'s previous accumulation is still in progress

@@@


