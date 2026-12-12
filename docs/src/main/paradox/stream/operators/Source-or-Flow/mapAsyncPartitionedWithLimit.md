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

# mapAsyncPartitionedWithLimit

Process several elements for the same key concurrently, with separate per-key and global limits, and emit results in input order.

@ref[Asynchronous operators](../index.md#asynchronous-operators)

## Signature

@apidoc[Source.mapAsyncPartitionedWithLimit](Source) { scala="#mapAsyncPartitionedWithLimit[T,P](parallelism:Int,perPartition:Int)(partitioner:Out=%3EP)(f:(Out,P)=%3Escala.concurrent.Future[T]):FlowOps.this.Repr[T]" java="#mapAsyncPartitionedWithLimit(int,int,org.apache.pekko.japi.function.Function,org.apache.pekko.japi.function.Function2)" }
@apidoc[Flow.mapAsyncPartitionedWithLimit](Flow) { scala="#mapAsyncPartitionedWithLimit[T,P](parallelism:Int,perPartition:Int)(partitioner:Out=%3EP)(f:(Out,P)=%3Escala.concurrent.Future[T]):FlowOps.this.Repr[T]" java="#mapAsyncPartitionedWithLimit(int,int,org.apache.pekko.japi.function.Function,org.apache.pekko.japi.function.Function2)" }

## Description

Use this operator when independent work for one key may overlap. For example, a stream of
read-only lookups can run at most two requests per customer with a window of eight elements:

@scala[`mapAsyncPartitionedWithLimit(8, 2)(request => request.customerId)(lookup)`]
@java[`mapAsyncPartitionedWithLimit(8, 2, request -> request.customerId(), lookup)`]

The partitioner sees inputs in order. The lookup receives each request and its key.
Calls for a key start in input order, but their side effects may finish out of order.
For strictly serial work per key, use @ref[mapAsyncPartitioned](mapAsyncPartitioned.md).
Use keys with stable equality and hash codes.

When an operation finishes, the next waiting request for that key can start, even if an
earlier result still blocks emission. Waiting inputs, running operations and completed
results all count towards `parallelism`. A busy key can fill this window; the operator
does not look ahead beyond it. Both limits must be positive and `perPartition` must be
less than `parallelism`, except for the serial case (1, 1).

A successful null result is dropped. A synchronous exception in either function is
supervised like a failed @scala[`Future`] @java[`CompletionStage`].
The default `Stop` strategy fails the stream; `Resume` and `Restart` drop the element without retrying it.

## Reactive Streams semantics

@@@div { .callout }

**emits** the next non-null result in input order when downstream has demand

**backpressures** when the input window reaches `parallelism`

**completes** when upstream completes and every admitted element has been emitted or dropped

**cancels** when downstream cancels; operations already started may continue independently

@@@
