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

# Checking Classic actor fault handling

## Initial creation and fresh retry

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

### Run the creation checks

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

### Creation model scope

This is not a JVM mailbox or scheduler model. The creation model allows one permitted retry
and does not model exhausted retry budgets, inherited suspensions, arbitrary
termination, a `currentMessage` lifetime, or #4024–#4026. For the source
mapping and proof obligations, see [the Lean model](../../lean/actor/FaultHandling.lean).
`ActorLifeCycleSpec` separately exercises the production implementation.
None of the model checking commands is part of sbt or CI.

## Live replacement and retry

`ClassicReplacement.tla` follows an already live cell with one local failure
hold and zero to two inherited holds. An allowed replacement can fail while
allocating, running `postRestart`, or checking the receive timeout. Allocation
failure retains the previous slot; a later failure retains the attempted
instance. Neither is a successful recovery. The caught failure reacquires one
local hold and sets the fatal marker. The next admitted restart skips the
incomplete instance's `preRestart`; only a successful checkpoint clears that
marker. After recovery, an ordinary Resume keeps the recovered instance and
an ordinary Restart calls its `preRestart`. `SupervisorSpec` checks those
decisions on real actors.

This model admits at most two replacement attempts. TLC checks both balanced
holds and the directive selected after recovery. With weak fairness for
`Advance`, the model either observes a later directive or exhausts its budget;
it does **not** promise eventual recovery when callbacks keep failing.
Exhaustion is the supervisor's refusal, not the teardown that follows it.
Checkpoints inside one call are not opportunities for mailbox interleaving.

Run from this directory with the tools above:

```sh
run_dir=$(mktemp -d "${TMPDIR:-/tmp}/pekko-replacement.XXXXXXXX")
printf 'Verification output: %s\n' "$run_dir"
apalache-mc --out-dir="$run_dir/types" typecheck ClassicReplacement.tla
java -cp "$TLC_JAR" tlc2.TLC -workers 1 -metadir "$run_dir/tlc" -config ClassicReplacement.cfg ClassicReplacement.tla
apalache-mc --out-dir="$run_dir/bmc" check --init=Init --next=Next --inv=Safety --length=12 ClassicReplacement.tla
```

TLC explored 100 distinct states with both progress properties. Apalache
typechecked the model and checked safety through 12 transitions. These
results concern this finite model, not the full actor scheduler.

## Child-failure envelopes (`ClassicFailureEnvelope.tla`)

A child's `Failed` message supplies the sender seen by the supervisor's
strategy. On a normal return, including an ignored notification, the next
control callback must see `deadLetters`. On escalation, the catcher must
first identify the actual child. If the grandparent then sends a local
`Resume(cause)`, handling that message retires the envelope. A separate
inherited `Resume(null)` may arrive before or after it; the inherited resume
only releases its own suspension.

Run from this directory with the JDK and tools above:

```sh
run_dir=$(mktemp -d "${TMPDIR:-/tmp}/pekko-envelope.XXXXXXXX")
apalache-mc --out-dir="$run_dir/types" typecheck ClassicFailureEnvelope.tla
java -cp "$TLC_JAR" tlc2.TLC -workers 1 -metadir "$run_dir/tlc" -config ClassicFailureEnvelope.cfg ClassicFailureEnvelope.tla
apalache-mc --out-dir="$run_dir/safety" check --init=Init --next=Next --inv=Safety --length=10 ClassicFailureEnvelope.tla
```

TLC checked 78 distinct states, including both orders of the two resumes,
and eventual observation under the model's weak fairness. Apalache
typechecked the module and found no safety violation through 10 transitions.
The model follows one live, nonfatally failed supervisor and at most one
overlapping inherited suspension. It does not model a general message
queue, direct Stop or Restart after escalation, or scheduler liveness.
`SupervisorMiscSpec` separately exercises sender attribution on the real
actors.
