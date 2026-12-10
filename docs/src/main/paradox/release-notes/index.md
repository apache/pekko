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

# Release Notes

## Unreleased

* Streams: @ref:[`Sink.eagerFutureSink`](../stream/operators/Sink/eagerFutureSink.md) and
  @ref:[`Sink.eagerCompletionStageSink`](../stream/operators/Sink/eagerCompletionStageSink.md) now accept
  an explicit prefetch of `0` to wait for demand from the selected sink. The one-argument methods still prefetch one element.
  A Scala method value without an expected type may now be ambiguous: for example, `Sink.eagerFutureSink[Int, Int]`
  in Scala 3 or `Sink.eagerFutureSink[Int, Int] _` in Scala 2.13. Give it a function type or use a one-argument lambda.

@@toc { depth=1 }

@@@ index

* [2.0 Milestone Releases](releases-2.0.md)
* [1.7 Releases](releases-1.7.md)
* [1.6 Releases](releases-1.6.md)
* [1.5 Releases](releases-1.5.md)
* [1.4 Releases](releases-1.4.md)
* [1.3 Releases](releases-1.3.md)
* [1.2 Releases](releases-1.2.md)
* [1.1 Releases](releases-1.1.md)
* [1.0 Releases](releases-1.0.md)

@@@
