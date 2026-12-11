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

# Checking a small state machine with TLC and Apalache

This optional experiment demonstrates how to tell whether a verification check
can distinguish correct and incorrect behavior. It uses a synthetic receipt
protocol: preparation and checking can finish in either order, but publication
must wait for both. The checked condition is `ready => prepared && checked`.
The intentionally broken input is confined to the example and is never used
by Pekko.

## What this says about #4022

The connection is a modeling technique, not a code equivalence claim: distinguish
an intermediate milestone from the condition that makes a later action legal.
For the actual Classic actor scope and source mapping, start in
[`FaultHandling.lean`](../../lean/actor/FaultHandling.lean). The Pekko
`ActorLifeCycleSpec` exercises the real code; this example does not invoke it.
This experiment does not model mailboxes, supervision decisions or scheduler
fairness, and does not show that any listed actor property was violated or fixed.

## Run the experiment

Use JDK 21 and these standalone, opt-in tools. Nothing is added to sbt or CI.

- [TLA+ tools 1.7.4 (TLC)](https://github.com/tlaplus/tlaplus/releases/tag/v1.7.4)
- [Apalache 0.63.0](https://github.com/apalache-mc/apalache/releases/tag/v0.63.0)

Run from this directory after setting `TLC_JAR` to the absolute path of
`tla2tools.jar` and putting `apalache-mc` on your PATH:

The commands keep generated files outside the checkout. The first command prints
where to find logs and traces for this run.

```sh
run_dir=$(mktemp -d "${TMPDIR:-/tmp}/pekko-verification.XXXXXXXX")
printf 'Verification output: %s\n' "$run_dir"

# Check the annotated model's types before exploring its behavior.
apalache-mc --out-dir="$run_dir/apalache-types" typecheck CompletionReceipts.tla

# Positive baseline: both commands should complete without an invariant error.
java -cp "$TLC_JAR" tlc2.TLC -workers 1 -metadir "$run_dir/tlc-baseline" -config CompletionReceipts.cfg CompletionReceipts.tla
apalache-mc --out-dir="$run_dir/apalache-baseline" check --config=CompletionReceipts.cfg --length=4 CompletionReceipts.tla

# Negative control: both commands should report that BothReceipts was violated.
java -cp "$TLC_JAR" tlc2.TLC -workers 1 -metadir "$run_dir/tlc-demo" -config Demo.cfg CompletionReceipts.tla
apalache-mc --out-dir="$run_dir/apalache-demo" check --config=Demo.cfg --length=4 CompletionReceipts.tla
```

`Demo.cfg` selects a deliberately weaker publication guard in the example.
The counterexample is a publication with preparation recorded but no check
recorded. A nonzero exit on its own is not evidence: check that the tool reports
an invariant violation rather than a parser, type, or configuration error.

## Recorded local result

TLC completed the baseline with 5 distinct states; Apalache found no violation
through 4 transitions. Both rejected the weakened guard in 2 transitions.

## How to interpret the result

- **TLC** enumerates reachable states of this finite model. A failed invariant
  returns a sequence of model actions; a clean run covers the declared finite
  model, not unmodeled states.
- **Apalache** checks the same specification symbolically. With `--length=4`,
  a clean bounded run excludes violations up to four transitions, not in an
  arbitrary execution. The negative control confirms that this bound is enough
  to exercise the check.

For a small finite Actor or Stream model, use TLC to explore interleavings,
deadlocks, and any explicitly stated liveness property under documented
fairness assumptions. This example does not state a liveness property.

Use Apalache for bounded symbolic checks when explicit enumeration becomes
expensive, for example with large numeric parameters. For a safety result
without a step limit, check that the initial state satisfies an inductive
invariant, that one arbitrary transition preserves it, and that it implies
the desired safety property. A bounded run alone is not that proof.
See [Apalache's induction guide](https://apalache-mc.org/docs/apalache/running.html#15-checking-an-inductive-invariant).
Keep these model checks distinct from Lean proofs and executable regression tests.
