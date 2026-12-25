<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# zipLatest

Combines elements from each of multiple sources into @scala[tuples] @java[*Pair*] and passes the @scala[tuples] @java[pairs] downstream, picking always the latest element of each.

@ref[Fan-in operators](../index.md#fan-in-operators)

## Signature

@apidoc[Source.zipLatest](Source) { scala="#zipLatest[U](that:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[U],_]):FlowOps.this.Repr[(Out,U)]" java="#zipLatest(org.apache.pekko.stream.Graph)" }
@apidoc[Flow.zipLatest](Flow) { scala="#zipLatest[U](that:org.apache.pekko.stream.Graph[org.apache.pekko.stream.SourceShape[U],_]):FlowOps.this.Repr[(Out,U)]" java="#zipLatest(org.apache.pekko.stream.Graph)" }


## Description

Combines elements from each of multiple sources into @scala[tuples] @java[*Pair*] and passes the @scala[tuples] @java[pairs] downstream, picking always the latest element of each.

![zipLatest marble diagram](../../../images/operators/zipLatest.svg)

No element is emitted until both inputs have supplied a value.

For example, when combining readings with settings, the stage may receive a reading and wait for the first
setting before requesting another reading, even if downstream is ready. The stage uses the latest values
it has received. It does not guarantee continuous consumption of readings while it waits.

## Reactive Streams semantics

@@@div { .callout }

**emits** when downstream has demand, both inputs have supplied a value, and there is a new element to combine

**backpressures** when downstream backpressures. An input that has supplied a value may also be backpressured
                  while the stage waits for the first value from the other input, even with downstream demand.

**completes** when any upstream completes

**cancels** when downstream cancels

@@@
