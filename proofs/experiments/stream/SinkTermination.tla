\* Licensed to the Apache Software Foundation (ASF) under one or more
\* contributor license agreements. See the NOTICE file distributed with
\* this work for additional information regarding copyright ownership.
\* The ASF licenses this file to You under the Apache License, Version 2.0
\* (the "License"); you may not use this file except in compliance with
\* the License. You may obtain a copy of the License at
\*
\*    http://www.apache.org/licenses/LICENSE-2.0
\*
\* Unless required by applicable law or agreed to in writing, software
\* distributed under the License is distributed on an "AS IS" BASIS,
\* WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
\* See the License for the specific language governing permissions and
\* limitations under the License.

--------------------------- MODULE SinkTermination --------------------------
EXTENDS Integers

\* Two watched stages share a TerminationTracker. D cancels its inlet; U
\* either absorbs that signal or fails in onDownstreamFinish. A no-failure
\* cancel has the same local result as a clean completion. See the outlet
\* handler and hook tests in SinkWatchTerminationSpec, and the duplicate and
\* callback tests in GraphInterpreterSpec. The Lean companion proves the
\* reporter accounting for any positive stage count.
\* For an accepted two-stage graph, adapted means D is the watched
\* Sink.cancelled adapter. It registers once, cancels without failure and
\* has no user hooks. U can still fail during cleanup. See the gated
\* postStop test in SinkWatchTerminationSpec. The DSL tests, not this
\* model, check the actual island tags, value stack and unsupported sinks.
\*
\* Run in a temporary directory containing the .tla and .cfg:
\*   apalache-mc typecheck SinkTermination.tla
\*   apalache-mc check --config=SinkTermination.cfg --length=8 SinkTermination.tla
\*   java -cp "$TLC_JAR" tlc2.TLC -config SinkTermination.cfg SinkTermination.tla
\* Check each switch separately as TRUE for a counterexample. None
\* replays a scheduler: repeated reports are defensive harness calls only.

CONSTANTS
    \* @type: Bool;
    CountDuplicates,
    \* @type: Bool;
    RecordReceipt,
    \* @type: Bool;
    OmitAdapter

D == 0
U == 1
Stages == {D, U}
Ok == 0
Cancel == 1
Own == 2
Post(i) == 3 + i
Cleanup(i) == 5 + i
First(a, b) == IF a = Ok THEN b ELSE a

VARIABLES
    \* @type: Int -> Int;
    decision,
    \* @type: Bool;
    adapted,
    \* @type: Int -> Int;
    phase,
    \* @type: Int -> Int;
    cause,
    \* @type: Int -> Bool;
    postFailed,
    \* @type: Int -> Bool;
    cleanupFailed,
    \* @type: Int;
    remaining,
    \* @type: Int;
    firstReporter,
    \* @type: Int;
    winner,
    \* @type: Bool;
    published

vars == <<decision, adapted, phase, cause, postFailed, cleanupFailed,
          remaining, firstReporter, winner, published>>

\* Start after the handler decides. Keep the independent decision as a
\* reference: merely delivering a cancellation must not preempt U's error.
Init ==
    /\ decision \in [Stages -> {Ok, Cancel, Own}]
    /\ adapted \in BOOLEAN
    /\ decision[D] \in {Ok, Cancel}
    /\ (adapted => decision[D] = Ok)
    /\ decision[U] \in {Ok, Own}
    /\ phase = [i \in Stages |-> 0]
    /\ cause = [i \in Stages |->
        IF RecordReceipt /\ i = U THEN First(decision[D], decision[U]) ELSE decision[i]]
    /\ postFailed = [i \in Stages |-> FALSE]
    /\ cleanupFailed = [i \in Stages |-> FALSE]
    /\ remaining = IF adapted /\ OmitAdapter THEN 1 ELSE 2
    /\ firstReporter = -1 /\ winner = Ok /\ published = FALSE

\* GraphInterpreter.finalizeStage attempts afterPostStop even on a
\* non-fatal postStop failure. Each stage retains its first local failure.
Hook(i, throws) ==
    /\ phase[i] < 2
    /\ (adapted /\ i = D => ~throws)
    /\ phase' = [phase EXCEPT ![i] = @ + 1]
    /\ LET post == phase[i] = 0
           error == IF post THEN Post(i) ELSE Cleanup(i)
       IN /\ cause' = [cause EXCEPT ![i] = First(@, IF throws THEN error ELSE Ok)]
          /\ postFailed' = IF post THEN [postFailed EXCEPT ![i] = throws] ELSE postFailed
          /\ cleanupFailed' = IF post THEN cleanupFailed ELSE [cleanupFailed EXCEPT ![i] = throws]
    /\ UNCHANGED <<decision, adapted, remaining, firstReporter, winner, published>>

\* Phase 3 means stageStopped accepted the report under the monitor.
\* Ignore time between clearing the field and that acceptance; other
\* stages can still report first. The last reserves, but does not publish.
Report(i) ==
    /\ phase[i] = 2 \/ (CountDuplicates /\ phase[i] = 3)
    /\ phase' = [phase EXCEPT ![i] = 3]
    /\ remaining' = remaining - 1
    /\ firstReporter' = IF remaining = 2 THEN i ELSE firstReporter
    /\ winner' = First(winner, cause[i])
    /\ UNCHANGED <<decision, adapted, cause, postFailed, cleanupFailed, published>>

Publish ==
    /\ remaining = 0 /\ ~published
    /\ published' = TRUE
    /\ UNCHANGED <<decision, adapted, phase, cause, postFailed, cleanupFailed,
                   remaining, firstReporter, winner>>

Next ==
    \/ \E i \in Stages : (\E throws \in BOOLEAN : Hook(i, throws)) \/ Report(i)
    \/ Publish
    \* An already consumed reporter is ignored. This also permits terminal stuttering.
    \/ (phase[D] = 3 \/ phase[U] = 3) /\ UNCHANGED vars

Expected(i) ==
    IF decision[i] # Ok THEN decision[i]
    ELSE IF postFailed[i] THEN Post(i)
    ELSE IF cleanupFailed[i] THEN Cleanup(i)
    ELSE Ok

Reported(i) == IF phase[i] = 3 THEN Expected(i) ELSE Ok
Pending(i) == IF phase[i] = 3 THEN 0 ELSE 1

\* The winner follows report order, not global signal or hook order.
Safe ==
    /\ remaining = Pending(D) + Pending(U)
    /\ (published => remaining = 0)
    /\ \A i \in Stages : phase[i] = 3 => cause[i] = Expected(i)
    /\ winner = IF firstReporter = U THEN First(Reported(U), Reported(D))
                ELSE First(Reported(D), Reported(U))

=============================================================================
