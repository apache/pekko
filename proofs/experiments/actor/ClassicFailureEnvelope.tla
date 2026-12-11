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
\* Reads with FaultHandling.handleFailure / handleInvokeFailure and
\* ActorCell.systemInvoke / sender. Follow one system-message dispatch: the
\* sender during a strategy call, then EITHER the sender visible to a later
\* control callback OR the failure identity observed by the outer catcher.
\* Steps within a dispatch represent source order, not concurrent deliveries.
\* This is a model check, not execution of the Scala code. Run the adjacent
\* .cfg with TLC. For Apalache typecheck this module and check with
\* --init=Init --next=Next --inv=Safety --length=9, writing outputs in a temp dir.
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
    observed

\* @type: <<Str, Str, Str, Str, Str, Str, Str>>;
vars == <<phase, child, lookup, envelope, strategySender, result, observed>>
\* ActorCell.sender: a null currentMessage maps to system.deadLetters.
Sender == IF envelope = "none" THEN "deadLetters" ELSE envelope

Init ==
    /\ phase = "entry" /\ child \in {"childA", "childB"}
    /\ lookup \in {"matchingUid", "otherUid", "unknown"}
    /\ envelope = "none" /\ strategySender = "notCalled"
    /\ result = "pending" /\ observed = "none"

InstallEnvelope ==
    /\ phase = "entry" /\ phase' = "lookup" /\ envelope' = child
    /\ UNCHANGED <<child, lookup, strategySender, result, observed>>

CallStrategy ==
    /\ phase = "lookup" /\ lookup = "matchingUid" /\ phase' = "deciding"
    /\ strategySender' = Sender
    /\ UNCHANGED <<child, lookup, envelope, result, observed>>

\* Both a stale UID and an unknown child bypass the strategy and share the
\* same ordinary return, as does a matching strategy that accepts the failure.
NormalReturn ==
    /\ ((phase = "lookup" /\ lookup # "matchingUid") \/ phase = "deciding")
    /\ phase' = "returned" /\ envelope' = "none"
    /\ result' = IF phase = "deciding" THEN "handled" ELSE "ignored"
    /\ UNCHANGED <<child, lookup, strategySender, observed>>

\* Throwing the reported cause or a strategy exception transfers control to
\* systemInvoke's catcher; neither goes through the normal-return cleanup.
ExceptionalExit ==
    /\ phase = "deciding" /\ phase' = "catching" /\ result' \in {"escalated", "strategyThrew"}
    /\ UNCHANGED <<child, lookup, envelope, strategySender, observed>>

Observe ==
    /\ phase \in {"returned", "catching"} /\ phase' = "observed"
    /\ observed' = IF phase = "returned" THEN Sender
                    ELSE IF envelope = "none" THEN "self" ELSE envelope
    /\ UNCHANGED <<child, lookup, envelope, strategySender, result>>

Advance == InstallEnvelope \/ CallStrategy \/ NormalReturn \/ ExceptionalExit \/ Observe
Next == Advance \/ (phase = "observed" /\ UNCHANGED vars)
Spec == Init /\ [][Next]_vars /\ WF_vars(Advance)

\* At the catcher only, assume an initially unowned failure marker: the
\* Failed envelope selects its child rather than this ActorCell. We do not
\* model existing marker owners, mailbox suspension, retries or termination.
Safety ==
    /\ (phase \in {"returned", "catching", "observed"} =>
        result \in IF lookup = "matchingUid" THEN {"handled", "escalated", "strategyThrew"} ELSE {"ignored"})
    /\ (phase = "returned" => result \in {"handled", "ignored"} /\ envelope = "none")
    /\ (phase = "catching" => result \in {"escalated", "strategyThrew"} /\ envelope = child)
    /\ (lookup # "matchingUid" => strategySender = "notCalled")
    /\ (lookup = "matchingUid" /\ phase \notin {"entry", "lookup"} => strategySender = child)
    /\ (phase = "observed" /\ result \in {"handled", "ignored"} => observed = "deadLetters")
    /\ (phase = "observed" /\ result \in {"escalated", "strategyThrew"} => observed = child)

\* Progress of this finite dispatch assuming the selected callback returns
\* or throws. No actor-system-wide safety or scheduler liveness is implied.
EventuallyObserved == <>(phase = "observed")
=========================================================================
