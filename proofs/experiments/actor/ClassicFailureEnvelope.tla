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

--------------------- MODULE ClassicFailureEnvelope ---------------------
\* How long does a Failed system message provide the actor's sender? A
\* normal handleFailure forgets it. On escalation, systemInvoke first needs
\* it to identify the child; only the later local Resume retires it. An
\* unrelated Resume(null) must not acknowledge that still-pending failure.
\* Source: FaultHandling.{handleFailure,handleInvokeFailure,faultResume}
\* and ActorCell.{systemInvoke,sender}. Only a live, nonfatal actor with no
\* pre-existing owner is modeled. States within a dispatch show source
\* order; controls from outside can interleave only after the report.
VARIABLES
    \* @type: Str;
    phase,
    \* @type: Str;
    child,
    \* @type: Str;
    lookup,
    \* @type: Str;
    envelope,
    \* @type: Str;
    strategySender,
    \* @type: Str;
    result,
    \* @type: Str;
    catcherOwner,
    \* @type: Str;
    inherited,
    \* @type: Str;
    observed

\* @type: <<Str, Str, Str, Str, Str, Str, Str, Str, Str>>;
vars == <<phase, child, lookup, envelope, strategySender, result, catcherOwner, inherited, observed>>

\* ActorCell.sender: a null currentMessage maps to system.deadLetters.
Sender == IF envelope = "none" THEN "deadLetters" ELSE envelope
Escaping == result \in {"escalated", "strategyThrew"}

Init ==
    /\ phase = "entry" /\ child \in {"childA", "childB"}
    /\ lookup \in {"matchingUid", "otherUid", "unknown"}
    /\ envelope = "none" /\ strategySender = "notCalled" /\ result = "pending"
    /\ catcherOwner = "none" /\ inherited = "unused" /\ observed = "none"

InstallEnvelope ==
    /\ phase = "entry" /\ phase' = "lookup" /\ envelope' = child
    /\ UNCHANGED <<child, lookup, strategySender, result, catcherOwner, inherited, observed>>

CallStrategy ==
    /\ phase = "lookup" /\ lookup = "matchingUid" /\ phase' = "deciding"
    /\ strategySender' = Sender
    /\ UNCHANGED <<child, lookup, envelope, result, catcherOwner, inherited, observed>>

\* A stale UID or unknown child bypasses the strategy. All normal exits
\* share the same cleanup, including a strategy that handles the failure.
NormalReturn ==
    /\ ((phase = "lookup" /\ lookup # "matchingUid") \/ phase = "deciding")
    /\ phase' = "returned" /\ envelope' = "none"
    /\ result' = IF phase = "deciding" THEN "handled" ELSE "ignored"
    /\ UNCHANGED <<child, lookup, strategySender, catcherOwner, inherited, observed>>

ExceptionalExit ==
    /\ phase = "deciding" /\ phase' = "catching" /\ result' \in {"escalated", "strategyThrew"}
    /\ UNCHANGED <<child, lookup, envelope, strategySender, catcherOwner, inherited, observed>>

\* The catcher chooses the perpetrator from currentMessage before it sends
\* Failed to its own supervisor. Keep that observation distinct from the
\* later callback's sender; one must be the child and the other deadLetters.
ReportFailure ==
    /\ phase = "catching" /\ phase' = "reported"
    /\ catcherOwner' = IF envelope = "none" THEN "self" ELSE envelope
    /\ UNCHANGED <<child, lookup, envelope, strategySender, result, inherited, observed>>

\* One optional, separate inherited suspension can overlap the local one.
\* Its null-cause Resume can arrive either before or after the local response.
SuspendInherited ==
    /\ phase = "reported" /\ inherited = "unused" /\ inherited' = "held"
    /\ UNCHANGED <<phase, child, lookup, envelope, strategySender, result, catcherOwner, observed>>

ResumeInherited ==
    /\ phase \in {"reported", "resumeQueued", "resumed"} /\ inherited = "held" /\ inherited' = "released"
    /\ UNCHANGED <<phase, child, lookup, envelope, strategySender, result, catcherOwner, observed>>

\* Sending a decision and processing the Resume system message in the cell
\* are different events. The fixed live faultResume handles a non-null cause.
QueueLocalResume ==
    /\ phase = "reported" /\ phase' = "resumeQueued"
    /\ UNCHANGED <<child, lookup, envelope, strategySender, result, catcherOwner, inherited, observed>>

DeliverLocalResume ==
    /\ phase = "resumeQueued" /\ phase' = "resumed" /\ envelope' = "none"
    /\ UNCHANGED <<child, lookup, strategySender, result, catcherOwner, inherited, observed>>

\* A later control callback reads sender() without a user message first
\* overwriting currentMessage. Termination itself is outside this slice.
Observe ==
    /\ phase \in {"returned", "resumed"} /\ phase' = "observed" /\ observed' = Sender
    /\ UNCHANGED <<child, lookup, envelope, strategySender, result, catcherOwner, inherited>>

Advance == InstallEnvelope \/ CallStrategy \/ NormalReturn \/ ExceptionalExit \/ ReportFailure
           \/ SuspendInherited \/ ResumeInherited \/ QueueLocalResume \/ DeliverLocalResume \/ Observe
Next == Advance \/ (phase = "observed" /\ UNCHANGED vars)
Spec == Init /\ [][Next]_vars /\ WF_vars(Advance)

Safety ==
    /\ (phase \notin {"entry", "lookup", "deciding"} =>
          result \in IF lookup = "matchingUid" THEN {"handled", "escalated", "strategyThrew"} ELSE {"ignored"})
    /\ (lookup # "matchingUid" => strategySender = "notCalled")
    /\ (lookup = "matchingUid" /\ phase \notin {"entry", "lookup"} => strategySender = child)
    /\ (phase \in {"catching", "reported", "resumeQueued"} => Escaping /\ envelope = child)
    /\ (phase \in {"reported", "resumeQueued", "resumed"} \/ (phase = "observed" /\ Escaping) => catcherOwner = child)
    /\ (phase = "returned" => result \in {"handled", "ignored"})
    /\ (phase \in {"returned", "resumed", "observed"} => envelope = "none")
    /\ (phase = "observed" => observed = "deadLetters")

\* Finite, conditional protocol progress only: the strategy returns or
\* throws, and the selected local Resume is issued and delivered fairly.
EventuallyObserved == <>(phase = "observed")
=========================================================================
