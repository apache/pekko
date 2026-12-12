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

# Fanout publisher bridge: local checks

These standalone models are for `FanoutPublisherBridgeStage` and its
materialized publisher. They do not run as part of sbt.

* [Lean](../../lean/stream/FanoutPublisher.lean) covers one reader, traversal
  past a failed callback, a logical cut of registration and batch credit.
  The credit rule here is `max(previous, min(largestDemand, free))`: removing
  a reader does not revoke a batch already granted.
* [Lifecycle](FanoutLifecycle.tla) checks 96 scripted histories (eight reader
  scenarios, four upstream outcomes, three callback modes). They track at
  most two data ordinals, a peer and a late subscriber. The checks distinguish
  an immediate finish from a slow drain followed by `NormalShutdownReason`.
  Reports are separate from terminal attempts. Abrupt termination is an
  input, not proof that the runtime invokes `postStop`.
* [Ingress](FanoutIngress.tla) interleaves one queued and one arriving
  subscriber, at most one stage take, and shutdown with one retry.
  It separates publishing the reason, closing the queue and clearing the
  publisher callback. A previously captured callback can still be invoked.
  The terminal attempt belongs to the stage, the detached batch or the
  caller that observed a closed queue.

## Reproduce

Use Lean 4.20.0 and Apalache 0.63.0 on `PATH`, with JDK 21. For the optional
TLC checks set `APALACHE_JAR` to the absolute path of `lib/apalache.jar`
from that Apalache distribution. From the repository root, keep generated
files in a temporary directory:

```sh
set -eu
lean proofs/lean/stream/FanoutPublisher.lean
(
  dir=$(mktemp -d)
  cp proofs/experiments/stream/Fanout*.tla proofs/experiments/stream/Fanout*.cfg "$dir/"
  cd "$dir"
  apalache-mc typecheck FanoutLifecycle.tla
  apalache-mc typecheck FanoutIngress.tla
  apalache-mc check --init=Init --next=Next --inv=Safety --length=12 FanoutLifecycle.tla
  apalache-mc check --init=Init --next=Next --inv=Safety --length=8 FanoutIngress.tla
  if [ -n "${APALACHE_JAR:-}" ]; then
    for m in FanoutLifecycle FanoutIngress; do
      java -cp "$APALACHE_JAR" tlc2.TLC -workers 1 -config "$m.cfg" "$m.tla"
    done
  fi
)
```

Lean checked 28 theorems. Both type checks passed; Apalache found no
violation up to the indicated lengths. TLC completed both finite graphs:

| Model | Apalache steps | TLC distinct states | TLC depth including initial state |
| --- | ---: | ---: | ---: |
| Lifecycle | 12 | 1,248 | 13 |
| Ingress | 8 | 2,938 | 14 |

At eight steps only the already-closed path can reach `Done` in Ingress.
The detached and stage-owned paths need at least 10 and 11 steps,
respectively. The 13-step completion bound is checked by TLC. An earlier
13-step Apalache attempt timed out; it is not a pass. The files above
check the intended policy only, not earlier mutation experiments.

Ordinals order attempts for a given reader or batch, not wall-clock time.
Unconsumed slots and the publisher callback represent logical ownership,
not heap reachability through an externally retained subscription.
These checks do not prove the Scala implementation, JVM memory ordering,
arbitrary interleavings, scheduler fairness or liveness. Real stream tests
remain necessary.
