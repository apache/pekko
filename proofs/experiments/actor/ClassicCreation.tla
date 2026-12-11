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

------------------------ MODULE ClassicCreation ------------------------
EXTENDS Naturals

\* Positive slice of Classic initial creation, observed between system-message
\* handlers. One supervisor, one supervised ActorRef, optionally one helper
\* registered by the first attempt. "first"/"fresh" are actor *instances* at
\* that same reference. No JVM, scheduling latency, or mailbox implementation
\* is modeled. A permitted fresh attempt and its preStart are assumed to succeed.

VARIABLES
    \* @type: Str;
    signal,
    \* @type: Str;
    actor,
    \* @type: Str;
    failed,
    \* @type: Int;
    suspendCount,
    \* @type: Int;
    attempts,
    \* @type: Str;
    helper,
    \* @type: Str;
    probe

\* @type: <<Str, Str, Str, Int, Int, Str, Str>>;
vars == <<signal, actor, failed, suspendCount, attempts, helper, probe>>

Init ==
    /\ signal = "Create" /\ actor = "none" /\ failed = "none"
    /\ suspendCount = 0 /\ attempts = 0 /\ helper = "none" /\ probe = "notSent"

\* Normal first create(None): newActor and aroundPreStart both return.
FirstStarts ==
    /\ signal = "Create" /\ signal' = "idle"
    /\ actor' = "first" /\ attempts' = attempts + 1
    /\ UNCHANGED failed /\ UNCHANGED suspendCount /\ UNCHANGED helper /\ UNCHANGED probe

\* ActorCell.create/failActor followed by handleInvokeFailure: the incomplete
\* instance has been discarded, the failure belongs to this cell, one local
\* suspension is acquired, and Failed is submitted to its supervisor.
\* The optional helper represents a child already registered by preStart.
ReportFirstAttempt ==
    /\ signal = "Create" /\ signal' = "Failed"
    /\ actor' = "none" /\ failed' = "self" /\ suspendCount' = suspendCount + 1
    /\ attempts' = attempts + 1 /\ helper' \in {"none", "registered"}
    /\ UNCHANGED probe

CellUnchanged ==
    /\ UNCHANGED actor /\ UNCHANGED failed /\ UNCHANGED suspendCount /\ UNCHANGED attempts

\* Only responses of a matching supervisor granting recovery to this same
\* child enter this slice. With no live instance both directives mean create.
ParentResponds ==
    /\ signal = "Failed" /\ signal' \in {"Recreate", "Resume"}
    /\ CellUnchanged /\ UNCHANGED helper /\ UNCHANGED probe

RetryDirective == signal \in {"Recreate", "Resume"}

\* faultCreate stops children; a pending child defers finishCreate. A request
\* to stop a helper is distinct from receiving its termination notification.
RequestHelperStop ==
    /\ RetryDirective /\ helper = "registered"
    /\ signal' = "awaitHelper" /\ helper' = "stopping"
    /\ CellUnchanged /\ UNCHANGED probe

HelperStops ==
    /\ signal = "awaitHelper" /\ helper = "stopping"
    /\ signal' = "childTerminated" /\ helper' = "retired"
    /\ CellUnchanged /\ UNCHANGED probe

\* faultCreate directly, or handleChildTerminated with reason Creation:
\* finishCreate releases *one* local hold, clears FailedRef, and calls create.
\* This action ends only after the new instance's preStart returned normally.
FreshStarts ==
    /\ ((RetryDirective /\ helper = "none")
       \/ (signal = "childTerminated" /\ helper = "retired"))
    /\ signal' = "idle" /\ actor' = "fresh" /\ failed' = "none"
    /\ suspendCount' = suspendCount - 1 /\ attempts' = attempts + 1
    /\ UNCHANGED helper /\ UNCHANGED probe

\* A public message can arrive irrespective of the system-message phase, but
\* its reply must come from the usable generation after successful creation.
Submit ==
    /\ probe = "notSent" /\ probe' = "queued"
    /\ CellUnchanged /\ UNCHANGED signal /\ UNCHANGED helper

Deliver ==
    /\ probe = "queued" /\ signal = "idle" /\ suspendCount = 0
    /\ probe' = actor
    /\ CellUnchanged /\ UNCHANGED signal /\ UNCHANGED helper

Control == FirstStarts \/ ReportFirstAttempt \/ ParentResponds
           \/ RequestHelperStop \/ HelperStops \/ FreshStarts

\* Only a completed scenario may intentionally stop taking real actions.
Done == signal = "idle" /\ probe \in {"first", "fresh"}
Next == Control \/ Submit \/ Deliver \/ (Done /\ UNCHANGED vars)

Domain ==
    /\ signal \in {"Create", "Failed", "Recreate", "Resume", "awaitHelper", "childTerminated", "idle"}
    /\ actor \in {"none", "first", "fresh"} /\ failed \in {"none", "self"}
    /\ suspendCount \in 0..1 /\ attempts \in 0..2
    /\ helper \in {"none", "registered", "stopping", "retired"}
    /\ probe \in {"notSent", "queued", "first", "fresh"}

\* Check the preconditions at the consuming edge, not just as guards that
\* could hide a bad state from the checker.
RecoveryOwned ==
    (signal \in {"Failed", "Recreate", "Resume", "awaitHelper", "childTerminated"})
        => (actor = "none" /\ failed = "self" /\ suspendCount = 1 /\ attempts = 1)

ReadyBalanced ==
    (signal = "idle") =>
        (failed = "none" /\ suspendCount = 0 /\
            ((actor = "first" /\ attempts = 1) \/ (actor = "fresh" /\ attempts = 2)))

CleanupOrdered ==
    /\ (signal = "awaitHelper" => helper = "stopping")
    /\ (signal = "childTerminated" => helper = "retired")
    /\ (actor = "fresh" => helper \in {"none", "retired"})

ReplyFromReady ==
    (probe \in {"first", "fresh"}) => (signal = "idle" /\ probe = actor)

Safety == Domain /\ RecoveryOwned /\ ReadyBalanced /\ CleanupOrdered /\ ReplyFromReady

\* Fairness is assumed, not a dispatcher guarantee. It applies separately
\* to the whole Control disjunction, Submit, and Deliver; it does not apply
\* to every alternative inside Control individually.
FairSpec == Init /\ [][Next]_vars /\ WF_vars(Control) /\ WF_vars(Submit) /\ WF_vars(Deliver)
EventuallyAnswered == <>Done
=============================================================================
