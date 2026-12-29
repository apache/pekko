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

# mapAsyncPartitionedUnordered

Pass incoming elements to a partitioning function that returns a partition result for each element and then to a processing function that returns a @scala[`Future`] @java[`CompletionStage`] result. The resulting Source or Flow will not have ordered elements.

@ref[Asynchronous operators](../index.md#asynchronous-operators)

## Signature

@apidoc[Source.mapAsyncPartitionedUnordered](Source) { scala="#mapAsyncPartitionedUnordered[T,P](parallelism:Int)(partitioner:Out=%3EP)(f:(Out,P)=%3Escala.concurrent.Future[T]):FlowOps.this.Repr[T]" java="#mapAsyncPartitionedUnordered(int,org.apache.pekko.japi.function.Function,org.apache.pekko.japi.function.Function2)" }
@apidoc[Flow.mapAsyncPartitionedUnordered](Flow) { scala="#mapAsyncPartitionedUnordered[T,P](parallelism:Int)(partitioner:Out=%3EP)(f:(Out,P)=%3Escala.concurrent.Future[T]):FlowOps.this.Repr[T]" java="#mapAsyncPartitionedUnordered(int,org.apache.pekko.japi.function.Function,org.apache.pekko.japi.function.Function2)" }

## Description

Like `mapAsyncUnordered` but an intermediate partitioning stage is used.
Up to `parallelism` elements can be processed concurrently for a partition and pushed down the stream regardless of the
order of the partitions that triggered them. In other words, the order of the output elements will be preserved only within a partition.
For use cases where order matters, `mapAsyncPartitioned` can be used.

A synchronous exception from either function is supervised in the same way as a failed
@scala[`Future`] @java[`CompletionStage`], even if the element had to wait for its partition.
The default `Stop` strategy fails the stream; `Resume` and `Restart` drop the element without retrying it.

## Reactive Streams semantics

@@@div { .callout }

**emits** any of the @scala[`Future` s] @java[`CompletionStage` s] returned by the provided function complete

**backpressures** when the number of @scala[`Future` s] @java[`CompletionStage` s] reaches the configured parallelism and the downstream backpressures

**completes** when upstream completes and all @scala[`Future` s] @java[`CompletionStage` s] have been completed and all elements have been emitted

@@@
