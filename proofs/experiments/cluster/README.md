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

# Local graceful-exit publication ordering

The cluster core can reach `Exiting` before the event publisher consumes the
corresponding update. Before this change the core released the shutdown
phase at that earlier point. If the publisher stopped first, its final
diff could report `MemberRemoved(previousStatus = Leaving)`.

## Code mapping

| Model | Production |
| --- | --- |
| `LeaderEntersExiting` and `FollowerEntersExiting` | `ClusterCoreDaemon.leaderActionsOnConvergence` and `receiveGossip` mark the first installed local `Exiting` snapshot. |
| `LaterExitSnapshot`, `pending` | `ClusterCoreDaemon.publishMembershipState` submits ordinary updates to the local publisher. Only the first installed `Exiting` snapshot carries `selfExiting`. |
| `ApplyPublication`, `published`, `ready` | `ClusterDomainEventPublisher` applies `PublishChangesAndCompleteExiting`, updates `membershipState`, submits the `publishDiff` events, then completes the existing promise. |
| `FinishNormalPhase`, `TimeoutFallback` | Coordinated Shutdown's `wait-exiting` gates ordinary completion; the existing deadline and optional recovery still apply. `exiting-completed` can then proceed. |
| `StopPublisher`, `previous` | The publisher's `postStop` diffs its last applied snapshot to empty; `ClusterEvent.diffMemberEvents` supplies the prior status used by `MemberRemoved`. |

The [Lean model](../../lean/cluster/ExitingPublication.lean) proves by
induction over the abstract transitions that every normally completed
fixed trace uses the already published `Exiting` status. It also
constructs the historical failure, healthy completion for both roles,
and completion with no receipt on the recovered-timeout path.

`ExitingPublication.tla` checks the same ordering with one local core,
one publisher and an abstract shutdown coordinator. This bounded
experiment starts with a `Leaving` member or no membership, explores both
roles, one optional later snapshot and two abstract deadline ticks; it
includes direct downing, unjoined and unplanned stop routes. The old
configuration deliberately removes the receipt gate. The stalled-publisher
configuration deliberately prevents ordinary publication to check that
the timeout fallback remains reachable and is not mistaken for graceful
completion.

## Run locally

Use Lean 4.20.0 and [Apalache 0.63.0](https://github.com/apalache-mc/apalache/releases/tag/v0.63.0).
Run these commands from the repository root. Output and the checker's temporary
files stay outside the checkout. No sbt or CI integration is required.

```sh
lean proofs/lean/cluster/ExitingPublication.lean
run_dir=$(mktemp -d "${TMPDIR:-/tmp}/pekko-exiting.XXXXXXXX")
mkdir "$run_dir/tmp"
export TMPDIR="$run_dir/tmp"
m=proofs/experiments/cluster/ExitingPublication
invariants=TypeOK,GracefulRemoval,ReceiptReflectsPublication,UnjoinedDoesNotInventMember
printf 'Verification output: %s\n' "$run_dir"
apalache-mc --out-dir="$run_dir/types" typecheck "$m.tla"
apalache-mc --out-dir="$run_dir/fixed" check --config="${m}Fixed.cfg" --length=8 --inv="$invariants" "$m.tla"
apalache-mc --out-dir="$run_dir/timeout" check --config="${m}Timeout.cfg" --length=8 --inv="$invariants" "$m.tla"
# Both witness checks should report an invariant violation (exit 12).
expect_counterexample() {
  rc=0
  "$@" || rc=$?
  test "$rc" -eq 12
}
expect_counterexample apalache-mc --out-dir="$run_dir/old" check \
  --config="${m}Old.cfg" --length=8 --inv=GracefulRemoval "$m.tla"
expect_counterexample apalache-mc --out-dir="$run_dir/witness" check \
  --config="${m}Timeout.cfg" --length=8 --inv=NoStalledExitingFallback "$m.tla"
```

These checks are **not** a proof about the real mailbox or scheduler, peer
gossip delivery, all subscriber consumption, or wall-clock deadlines.
Publication here means submitting events to the local event bus, not
downstream acknowledgement. The model assumes ordinary FIFO publication
and covers the normal route only when `cluster-exiting` is enabled, is not
skipped by this run, and `wait-exiting` succeeds. Disabling the phase or
starting after it bypasses the gate; with `recover = off` a timeout fails
rather than taking the modeled fallback. Independent actor-system
termination is outside the ordering guarantee. Real `ClusterSpec`
coverage is separate from both models.
