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

With one operation per key:

@apidoc[Source.mapAsyncPartitioned](Source) { scala="#mapAsyncPartitioned[T,P](parallelism:Int)(partitioner:Out=%3EP)(f:(Out,P)=%3Escala.concurrent.Future[T]):FlowOps.this.Repr[T]" java="#mapAsyncPartitioned(int,org.apache.pekko.japi.function.Function,org.apache.pekko.japi.function.Function2)" }
@apidoc[Flow.mapAsyncPartitioned](Flow) { scala="#mapAsyncPartitioned[T,P](parallelism:Int)(partitioner:Out=%3EP)(f:(Out,P)=%3Escala.concurrent.Future[T]):FlowOps.this.Repr[T]" java="#mapAsyncPartitioned(int,org.apache.pekko.japi.function.Function,org.apache.pekko.japi.function.Function2)" }

With an explicit limit per key:

@apidoc[Source.mapAsyncPartitioned](Source) { scala="#mapAsyncPartitioned[T,P](parallelism:Int,perPartitionConcurrency:Int)(partitioner:Out=%3EP)(f:(Out,P)=%3Escala.concurrent.Future[T]):FlowOps.this.Repr[T]" java="#mapAsyncPartitioned(int,int,org.apache.pekko.japi.function.Function,org.apache.pekko.japi.function.Function2)" }
@apidoc[Flow.mapAsyncPartitioned](Flow) { scala="#mapAsyncPartitioned[T,P](parallelism:Int,perPartitionConcurrency:Int)(partitioner:Out=%3EP)(f:(Out,P)=%3Escala.concurrent.Future[T]):FlowOps.this.Repr[T]" java="#mapAsyncPartitioned(int,int,org.apache.pekko.japi.function.Function,org.apache.pekko.japi.function.Function2)" }

## Description

Like `mapAsync` but an intermediate partitioning stage is used.
Up to `parallelism` elements can be processed concurrently, but regardless of their completion time the incoming
order will be kept when results complete. For use cases where order does not matter, `mapAsyncPartitionedUnordered` can be used.

By default only one operation is in flight per key. When independent work for the same key may
overlap, set `perPartitionConcurrency`. For example, to run at most two lookups per customer with a window of eight:

@scala[`mapAsyncPartitioned(parallelism = 8, perPartitionConcurrency = 2)(request => request.customerId)(lookup)`]
@java[`mapAsyncPartitioned(8, 2, request -> request.customerId(), lookup)`]

Calls for a key start in input order, but their side effects may finish out of order. Use keys
with stable equality and hash codes. With an explicit `perPartitionConcurrency` limit, completing an operation
lets the next waiting request for that key start even if an earlier result still blocks emission.
Waiting inputs, running operations and completed results all count towards `parallelism`.
A busy key can fill this window.
Both limits must be positive and `perPartitionConcurrency` must not exceed `parallelism`.
When the two limits are equal, a single key can use the entire window.

A successful null result is dropped by `Source` and `Flow`. With `SourceWithContext` or `FlowWithContext`,
both overloads emit a non-null pair containing the null result and the original context.
A synchronous exception from either function is supervised in the same way as a failed
@scala[`Future`] @java[`CompletionStage`], even if the element had to wait for its partition.
The default `Stop` strategy fails the stream; `Resume` and `Restart` drop the element without retrying it.

## Reactive Streams semantics

@@@div { .callout }

**emits** the next retained result in input order when downstream has demand

**backpressures** when the input window reaches `parallelism`

**completes** when upstream completes and every admitted element has been emitted or dropped

**cancels** when downstream cancels; operations already started may continue independently

@@@
