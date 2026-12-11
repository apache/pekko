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

# Checking Classic actor creation and fresh retry

`ClassicCreation.tla` is a small model of the **fixed** #4022 lifecycle at
system-message boundaries. It follows one supervisor, its child ActorRef, and
at most one helper that the child's first `preStart` registered. The initial
attempt can succeed or report a local creation failure. An allowed Restart or
Resume starts fresh immediately if no helper is pending; otherwise the
termination notification must arrive first. A normal probe can be queued at
any phase but must be answered by a usable instance.

The safety checks cover ownership of the local failure, the corresponding
suspend count, helper retirement before fresh creation, and delivery only when
the instance is ready. TLC also checks that the probe eventually gets an
answer **assuming** weak fairness for control, submission, and delivery and
that the permitted fresh attempt succeeds. These are assumptions of this
finite model, not promises about arbitrary dispatcher schedules.

## Run the checks

Use JDK 21, [TLA+ tools 1.7.4](https://github.com/tlaplus/tlaplus/releases/tag/v1.7.4)
and [Apalache 0.63.0](https://github.com/apalache-mc/apalache/releases/tag/v0.63.0).
Run from this directory. Set `TLC_JAR` to the absolute path to
`tla2tools.jar` and put `apalache-mc` on your PATH. The commands leave the
checkout clean; the printed directory contains any logs and traces.

```sh
run_dir=$(mktemp -d "${TMPDIR:-/tmp}/pekko-verification.XXXXXXXX")
printf 'Verification output: %s\n' "$run_dir"

apalache-mc --out-dir="$run_dir/apalache-types" typecheck ClassicCreation.tla
java -cp "$TLC_JAR" tlc2.TLC -workers 1 -metadir "$run_dir/tlc" -config ClassicCreation.cfg ClassicCreation.tla
apalache-mc --out-dir="$run_dir/apalache-bmc" check --init=Init --next=Next --inv=Safety --length=8 ClassicCreation.tla
```

TLC checked 27 distinct reachable states and the stated progress property.
Apalache typechecked the annotations and found no safety violation through
8 transitions. Ordinary bounded checking is not an unbounded proof. To check
a separate inductive invariant, prove initialization, preservation by one
arbitrary step, and implication of the safety property.
See [Apalache's induction guide](https://apalache-mc.org/docs/apalache/running.html#15-checking-an-inductive-invariant).

## Scope

This is not a JVM mailbox or scheduler model. It allows one permitted retry
and does not model exhausted retry budgets, inherited suspensions, arbitrary
termination, a `currentMessage` lifetime, or #4024–#4026. For the source
mapping and proof obligations, see [the Lean model](../../lean/actor/FaultHandling.lean).
`ActorLifeCycleSpec` separately exercises the production implementation.
None of the model checking commands is part of sbt or CI.
