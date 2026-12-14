<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Source.lazyCompletionStageSource

Defers creation of a future source until there is demand.

@ref[Source operators](../index.md#source-operators)

## Description

Invokes the user supplied factory when the first downstream demand arrives. When the returned `CompletionStage` completes 
successfully the source switches over to the new source and emits downstream just like if it had been created up front. If the future or the factory fails the 
stream is failed.

![Source.lazyCompletionStageSource marble diagram](../../../images/operators/Source/lazyCompletionStageSource.svg)

Note that asynchronous boundaries (and other operators) in the stream may do pre-fetching which counter acts
the laziness and will trigger the factory immediately.

See also @ref:[lazySource](lazySource.md).

## Reactive Streams semantics

@@@div { .callout }

**emits** depends on the wrapped `Source`

**completes** depends on the wrapped `Source`

@@@

