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

# Release Notes (2.1.x)

## Unreleased

* Streams: @ref:[`Sink.eagerFutureSink`](../stream/operators/Sink/eagerFutureSink.md) and
  @ref:[`Sink.eagerCompletionStageSink`](../stream/operators/Sink/eagerCompletionStageSink.md) now accept
  an explicit prefetch of `0` to wait for demand from the selected sink. The one-argument methods still prefetch one element.
  A Scala method value without an expected type may now be ambiguous: for example, `Sink.eagerFutureSink[Int, Int]`
  in Scala 3 or `Sink.eagerFutureSink[Int, Int] _` in Scala 2.13. Give it a function type or use a one-argument lambda.
