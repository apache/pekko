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

----------------------- MODULE ClassicReplacement -----------------------
EXTENDS Naturals

\* One live cell, already suspended on its first ordinary failure. A supervisor
\* can admit up to two replacement attempts. The first can thus fail inside
\* finishRecreate before a real retry succeeds (or fails again). "exhausted"
\* means the supervisor declines another retry; stop/teardown is out of scope.
\* allocate, postRestart and checkTimeout are ordered checkpoints of ONE call,
\* not mailbox delivery points. Only exceptions caught by finishRecreate are
\* modeled. ActorLifeCycleSpec/SupervisorSpec exercise the actual Scala hooks.
MaxAttempts == 2
Checkpoints == {"allocate", "postRestart", "checkTimeout"}
VARIABLES
    \* @type: Str;
    phase,
    \* @type: Int;
    attempts,
    \* @type: Str;
    failure,
    \* @type: Int;
    inherited,
    \* @type: Int;
    depth,
    \* @type: Int;
    generation,
    \* @type: Str;
    lastFailure,
    \* @type: Str;
    entryHook,
    \* @type: Str;
    observation
\* @type: <<Str, Int, Str, Int, Int, Int, Str, Str, Str>>;
vars == <<phase, attempts, failure, inherited, depth, generation, lastFailure, entryHook, observation>>

Init ==
    /\ phase = "enter" /\ attempts = 0 /\ generation = 0 /\ failure = "owned"
    /\ inherited \in 0..2 /\ depth = inherited + 1
    /\ lastFailure = "none" /\ entryHook = "none" /\ observation = "none"

\* faultRecreate chooses whether to call preRestart on the instance still in
\* the slot. finishRecreate then releases one local hold; clearFailed clears
\* FailedRef but deliberately leaves FailedFatally in place during this try.
BeginReplacement ==
    /\ phase = "enter" /\ attempts < MaxAttempts /\ phase' = "allocate"
    /\ attempts' = attempts + 1 /\ depth' = depth - 1
    /\ entryHook' = IF failure = "fatal" THEN "skipPreRestart" ELSE "callPreRestart"
    /\ failure' = IF failure = "owned" THEN "clear" ELSE failure
    /\ UNCHANGED <<inherited, generation, lastFailure, observation>>

Install ==
    /\ phase = "allocate" /\ phase' = "postRestart" /\ generation' = attempts
    /\ UNCHANGED <<attempts, failure, inherited, depth, lastFailure, entryHook, observation>>

PostRestartReturns ==
    /\ phase = "postRestart" /\ phase' = "checkTimeout"
    /\ UNCHANGED <<attempts, failure, inherited, depth, generation, lastFailure, entryHook, observation>>

\* A caught exception marks the replacement fatal and handleInvokeFailure
\* reacquires the released local hold while reporting PostRestartException.
\* newActor has not assigned the slot at "allocate"; at either later failure
\* it HAS assigned it. clearActorFields does not make a live slot null.
ReplacementFails ==
    /\ phase \in Checkpoints /\ phase' = "enter" /\ failure' = "fatal"
    /\ depth' = depth + 1 /\ lastFailure' = phase
    /\ UNCHANGED <<attempts, inherited, generation, entryHook, observation>>

DeclineRetry ==
    /\ phase = "enter" /\ attempts = MaxAttempts /\ phase' = "exhausted"
    /\ UNCHANGED <<attempts, failure, inherited, depth, generation, lastFailure, entryHook, observation>>

\* Successful receive-timeout setup commits the live replacement. Notification
\* of any surviving children is after this checkpoint and outside the model.
CommitReplacement ==
    /\ phase = "checkTimeout" /\ phase' = "ready"
    /\ failure' = IF failure = "fatal" THEN "clear" ELSE failure
    /\ UNCHANGED <<attempts, inherited, depth, generation, lastFailure, entryHook, observation>>

ParentResumes ==
    /\ phase = "ready" /\ inherited > 0
    /\ inherited' = inherited - 1 /\ depth' = depth - 1
    /\ UNCHANGED <<phase, attempts, failure, generation, lastFailure, entryHook, observation>>

\* A later ordinary failure after recovery is a separate supervision episode.
\* Inspect an allowed directive at method entry (not another full replacement).
OrdinaryDecision ==
    /\ phase = "ready" /\ depth = 0 /\ phase' \in {"resume", "restart"}
    /\ depth' = depth + 1 /\ failure' = IF failure = "fatal" THEN failure ELSE "owned"
    /\ UNCHANGED <<attempts, inherited, generation, lastFailure, entryHook, observation>>

ObserveDirective ==
    /\ phase \in {"resume", "restart"}
    /\ phase' = IF phase = "resume" THEN "observedResume" ELSE "observedRestart"
    /\ observation' = IF phase = "resume"
                       THEN IF failure = "fatal" THEN "convertResume" ELSE "resumeInPlace"
                       ELSE IF failure = "fatal" THEN "skipPreRestart" ELSE "callPreRestart"
    /\ UNCHANGED <<attempts, failure, inherited, depth, generation, lastFailure, entryHook>>

Observed == phase \in {"observedResume", "observedRestart"}
Finished == Observed \/ phase = "exhausted"
Advance == BeginReplacement \/ Install \/ PostRestartReturns \/ ReplacementFails \/ DeclineRetry
           \/ CommitReplacement \/ ParentResumes \/ OrdinaryDecision \/ ObserveDirective
Next == Advance \/ (Finished /\ UNCHANGED vars)
Spec == Init /\ [][Next]_vars /\ WF_vars(Advance)

\* The old slot can remain occupied after a failed allocation; occupancy
\* is not readiness. Only successful completion consumes the fatal marker.
Safety ==
    /\ attempts \in 0..MaxAttempts /\ generation \in 0..attempts /\ inherited \in 0..2
    /\ depth = inherited + (IF phase \in {"enter", "exhausted", "resume", "restart"} \/ Observed THEN 1 ELSE 0)
    /\ (phase \in {"enter", "exhausted"} =>
        /\ failure = IF attempts = 0 THEN "owned" ELSE "fatal"
        /\ (lastFailure = "allocate" => generation < attempts)
        /\ (lastFailure \in {"postRestart", "checkTimeout"} => generation = attempts))
    /\ (phase \in Checkpoints => failure = IF attempts = 1 THEN "clear" ELSE "fatal")
    /\ (attempts > 0 => entryHook = IF attempts = 1 THEN "callPreRestart" ELSE "skipPreRestart")
    /\ (phase = "allocate" => generation < attempts)
    /\ (phase \notin {"enter", "allocate", "exhausted"} => generation = attempts)
    /\ (phase = "exhausted" => attempts = MaxAttempts /\ lastFailure \in Checkpoints)
    /\ (phase = "ready" => failure = "clear")
    /\ (phase = "observedResume" => observation = "resumeInPlace")
    /\ (phase = "observedRestart" => observation = "callPreRestart")

\* The bounded budget admits repeated failure, not guaranteed recovery.
\* Weak fairness excludes indefinite stuttering while Advance is enabled.
EventuallyFinished == <>Finished
ReadyLeadsToObserved == (phase = "ready") ~> Observed
=========================================================================
