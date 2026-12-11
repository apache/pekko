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

\* Reads with FaultHandling.finishRecreate, faultResume and faultRecreate.
\* Start at the entry to a successful live replacement: the dispatcher owns
\* one local suspension and there may be unrelated ancestor suspensions.
\* The control with an ordinary owner matters: clearFailed already clears it.
\* Checkpoints inside finishRecreate are ordered instructions, not points at
\* which other system messages can run. All modeled callbacks return normally.
\* SupervisorSpec exercises the real callbacks; this file checks the model.
\* Run the adjacent .cfg with TLC. For Apalache typecheck this module, then
\* check --init=Init --next=Next --inv=Safety --length=9 (outputs in a temp dir).
VARIABLES
    \* @type: Str;
    phase,
    \* @type: Bool;
    beganFatal,
    \* @type: Str;
    failure,
    \* @type: Int;
    inherited,
    \* @type: Int;
    depth,
    \* @type: Str;
    instance,
    \* @type: Str;
    observation
\* @type: <<Str, Bool, Str, Int, Int, Str, Str>>;
vars == <<phase, beganFatal, failure, inherited, depth, instance, observation>>

Init ==
    /\ phase = "enter" /\ beganFatal \in BOOLEAN
    /\ failure = IF beganFatal THEN "fatal" ELSE "owned"
    /\ inherited \in 0..2 /\ depth = inherited + 1
    /\ instance = "old" /\ observation = "none"

\* resumeNonRecursive releases one hold; clearFailed clears FailedRef, not FailedFatally.
ReleaseLocal ==
    /\ phase = "enter" /\ phase' = "allocate" /\ depth' = depth - 1
    /\ failure' = IF failure = "owned" THEN "clear" ELSE failure
    /\ UNCHANGED <<beganFatal, inherited, instance, observation>>

Install ==
    /\ phase = "allocate" /\ phase' = "postRestart" /\ instance' = "replacement"
    /\ UNCHANGED <<beganFatal, inherited, depth, failure, observation>>

PostRestartReturns ==
    /\ phase = "postRestart" /\ phase' = "checkTimeout"
    /\ UNCHANGED <<beganFatal, inherited, depth, failure, instance, observation>>

\* checkReceiveTimeout has now returned. Retire an old fatal marker before
\* notifying surviving children. The child notification itself is outside this slice.
CommitReplacement ==
    /\ phase = "checkTimeout" /\ phase' = "ready"
    /\ failure' = IF failure = "fatal" THEN "clear" ELSE failure
    /\ UNCHANGED <<beganFatal, inherited, depth, instance, observation>>

ParentResumes ==
    /\ phase = "ready" /\ inherited > 0
    /\ inherited' = inherited - 1 /\ depth' = depth - 1
    /\ UNCHANGED <<phase, beganFatal, failure, instance, observation>>

\* Accept one later, ordinary local supervision decision. At this boundary
\* the local failure has acquired its own hold and setFailed(self) has run.
OrdinaryDecision ==
    /\ phase = "ready" /\ depth = 0 /\ phase' \in {"resume", "restart"}
    /\ depth' = depth + 1 /\ failure' = IF failure = "fatal" THEN failure ELSE "owned"
    /\ UNCHANGED <<beganFatal, inherited, instance, observation>>

\* Observe only the two method-entry decisions for a live instance. We do
\* not simulate either handler to completion or claim a third actor starts.
ObserveDirective ==
    /\ phase \in {"resume", "restart"}
    /\ phase' = IF phase = "resume" THEN "observedResume" ELSE "observedRestart"
    /\ observation' = IF phase = "resume"
                       THEN IF failure = "fatal" THEN "convertResume" ELSE "resumeInPlace"
                       ELSE IF failure = "fatal" THEN "skipPreRestart" ELSE "callPreRestart"
    /\ UNCHANGED <<beganFatal, inherited, depth, failure, instance>>

Advance == ReleaseLocal \/ Install \/ PostRestartReturns \/ CommitReplacement
           \/ ParentResumes \/ OrdinaryDecision \/ ObserveDirective
Observed == phase \in {"observedResume", "observedRestart"}
Next == Advance \/ (Observed /\ UNCHANGED vars)
Spec == Init /\ [][Next]_vars /\ WF_vars(Advance)

\* Depth is checked independently against the ownership of each suspension.
\* In particular, a successful replacement is not equivalent to depth = 0.
Safety ==
    /\ inherited \in 0..2
    /\ depth = inherited + (IF phase \in {"enter", "resume", "restart"} \/ Observed THEN 1 ELSE 0)
    /\ (phase \in {"allocate", "postRestart", "checkTimeout"} =>
        failure = IF beganFatal THEN "fatal" ELSE "clear")
    /\ ((phase \notin {"enter", "allocate"}) => instance = "replacement")
    /\ (phase = "ready" => failure = "clear")
    /\ (phase = "observedResume" => observation = "resumeInPlace")
    /\ (phase = "observedRestart" => observation = "callPreRestart")

\* Conditional model progress only: a held ancestor permits resume and the
\* chosen callbacks return. This is not a theorem about Pekko dispatchers.
EventuallyObserved == <>Observed
=========================================================================
