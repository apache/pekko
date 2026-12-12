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

# mapAsyncPartitioned

Pass incoming elements to a partitioning function that returns a partition result for each element and then to a processing function that returns a @scala[`Future`] @java[`CompletionStage`] result. The resulting Source or Flow will have elements that retain the order of the original Source or Flow.

@ref[Asynchronous operators](../index.md#asynchronous-operators)

## Signature

@apidoc[Source.mapAsyncPartitioned](Source) { scala="#mapAsyncPartitioned[T,P](parallelism:Int)(partitioner:Out=%3EP)(f:(Out,P)=%3Escala.concurrent.Future[T]):FlowOps.this.Repr[T]" java="#mapAsyncPartitioned(int,org.apache.pekko.japi.function.Function,org.apache.pekko.japi.function.Function2)" }
@apidoc[Flow.mapAsyncPartitioned](Flow) { scala="#mapAsyncPartitioned[T,P](parallelism:Int)(partitioner:Out=%3EP)(f:(Out,P)=%3Escala.concurrent.Future[T]):FlowOps.this.Repr[T]" java="#mapAsyncPartitioned(int,org.apache.pekko.japi.function.Function,org.apache.pekko.japi.function.Function2)" }

## Description

Like `mapAsync` but an intermediate partitioning stage is used.
Up to `parallelism` elements can be processed concurrently, but regardless of their completion time the incoming
order will be kept when results complete. For use cases where order does not matter, `mapAsyncPartitionedUnordered` can be used.

Each key has at most one operation in flight. To allow concurrent operations for a key,
use @ref[mapAsyncPartitionedWithLimit](mapAsyncPartitionedWithLimit.md).

A synchronous exception from either function is supervised in the same way as a failed
@scala[`Future`] @java[`CompletionStage`], even if the element had to wait for its partition.
The default `Stop` strategy fails the stream; `Resume` and `Restart` drop the element without retrying it.

## Reactive Streams semantics

@@@div { .callout }

**emits** when the next in order @scala[`Future`] @java[`CompletionStage`] returned by the provided function completes successfully

**backpressures** when downstream backpressures and completed and incomplete @scala[`Future`] @java[`CompletionStage`] has reached the configured `parallelism`

**completes** when upstream completes and all @scala[Futures] @java[CompletionStages] have completed and all results have been emitted

@@@
