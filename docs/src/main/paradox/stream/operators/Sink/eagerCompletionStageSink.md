<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  contributor license agreements. See the NOTICE file distributed with
  this work for additional information regarding copyright ownership.
  The ASF licenses this file to You under the Apache License, Version 2.0
  (the "License"); you may not use this file except in compliance with
  the License. You may obtain a copy of the License at

     http://www.apache.org/licenses/LICENSE-2.0

  Unless required by applicable law or agreed to in writing, software
  distributed under the License is distributed on an "AS IS" BASIS,
  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
  See the License for the specific language governing permissions and
  limitations under the License.
-->

# Sink.eagerCompletionStageSink

Materializes the inner sink when the future completes, even if no elements have arrived yet.

@ref[Sink operators](../index.md#sink-operators)


## Description

Turn a `CompletionStage<Sink>` into a Sink that will consume the values of the source when the future completes
successfully. If the `CompletionStage` is completed with a failure the stream is failed.

![Sink.eagerCompletionStageSink marble diagram](../../../images/operators/Sink/eagerCompletionStageSink.svg)

Unlike @ref:[completionStageSink](completionStageSink.md) and @ref:[lazyCompletionStageSink](lazyCompletionStageSink.md), this operator materializes the inner sink as soon as the future
completes, even if no elements have arrived yet. This means empty streams complete normally rather than failing
with `NeverMaterializedException`.

By default the operator requests one element at startup. If upstream then completes with an element buffered,
the inner sink receives that element on demand before completion. Use `Sink.eagerCompletionStageSink(future, 0)`
to request nothing until the selected sink signals demand. A sink that cancels immediately can then cancel
without requesting an element from this operator's upstream. With zero prefetch, a source that detects it is empty
only when pulled will not signal completion until the selected sink requests an element.
This setting does not disable buffers elsewhere in the stream.
Use the default if selecting the sink depends on the first upstream element being produced.
The only supported prefetch values are `0` and `1`; other values throw `IllegalArgumentException`.

The materialized future value is completed with the materialized value of the inner sink once it has been
materialized, or failed if the `CompletionStage` itself fails or if materialization of the inner sink fails.
Upstream failures or downstream cancellations that occur before the inner sink is materialized are propagated
through the inner sink rather than failing the materialized value directly.

See also @ref:[completionStageSink](completionStageSink.md), @ref:[lazyCompletionStageSink](lazyCompletionStageSink.md).

## Reactive Streams semantics

@@@div { .callout }

**cancels** if the future fails or if the created sink cancels 

**backpressures** until the inner sink signals demand, apart from the optional initial pull (one element by default)

@@@

