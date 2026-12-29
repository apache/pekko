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

# Source.items

Create a `Source` from the given items.

@ref[Source operators](../index.md#source-operators)

## Signature

@apidoc[Source.items](Source$) { scala="#items[T](items:T*):org.apache.pekko.stream.scaladsl.Source[T,org.apache.pekko.NotUsed]" java="#items(java.lang.Object...)" }


## Description

`Source.items(1, 2, 3)` emits three integers in order. To emit the list as one element instead,
use @scala[`Source.single(List(1, 2, 3))`]@java[`Source.single(List.of(1, 2, 3))`].

![Source.items marble diagram](../../../images/operators/Source/items.svg)

## Reactive Streams semantics

@@@div { .callout }

**emits** the items one by one

**completes** when the last item has been emitted

@@@
