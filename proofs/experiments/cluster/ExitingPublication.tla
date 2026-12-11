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

------------------------- MODULE ExitingPublication -------------------------
EXTENDS Naturals, Sequences

CONSTANTS
    \* @type: Bool;
    AwaitPublication,
    \* @type: Bool;
    DeliverPublication,
    \* @type: Bool;
    RecoverTimeout,
    \* @type: Bool;
    AllowExceptionalStop

VARIABLES
    \* @type: Str;
    role,
    \* @type: Str;
    core,
    \* @type: Str;
    published,
    \* @type: Seq(Str);
    pending,
    \* @type: Bool;
    ready,
    \* @type: Bool;
    sentExited,
    \* @type: Str;
    phase,
    \* @type: Str;
    route,
    \* @type: Int;
    ticks,
    \* @type: Bool;
    updateQueued,
    \* @type: Str;
    previous

vars == <<role, core, published, pending, ready, sentExited, phase, route, ticks, updateQueued, previous>>

Init ==
  /\ role \in {"leader", "follower", "unjoined"}
  /\ core = IF role = "unjoined" THEN "absent" ELSE "Leaving"
  /\ published = core
  /\ pending = <<>>
  /\ ready = FALSE
  /\ sentExited = FALSE
  /\ phase = "waiting"
  /\ route = "graceful"
  /\ ticks = 0
  /\ updateQueued = FALSE
  /\ previous = "none"

\* The marked envelope carries the same wait-exiting promise. It is never
\* sent to another node. Removing the guard models the old eager receipt.
EnterExiting ==
  /\ phase = "waiting"
  /\ route = "graceful"
  /\ core = "Leaving"
  /\ core' = "Exiting"
  /\ pending' = Append(pending, IF AwaitPublication THEN "exit-receipt" ELSE "exit")
  /\ ready' = IF AwaitPublication THEN ready ELSE TRUE
  /\ UNCHANGED <<role, published, sentExited, phase, route, ticks, updateQueued, previous>>

LeaderEntersExiting == role = "leader" /\ EnterExiting
FollowerEntersExiting == role = "follower" /\ EnterExiting

\* Bound an additional ordinary update to keep the experiment small.
LaterExitSnapshot ==
  /\ phase # "stopped"
  /\ core = "Exiting"
  /\ ~updateQueued
  /\ updateQueued' = TRUE
  /\ pending' = Append(pending, "exit")
  /\ UNCHANGED <<role, core, published, ready, sentExited, phase, route, ticks, previous>>

ApplyPublication ==
  /\ DeliverPublication
  /\ phase # "stopped"
  /\ Len(pending) > 0
  /\ LET event == Head(pending) IN
       /\ published' = IF event = "down" THEN "Down" ELSE "Exiting"
       /\ sentExited' = (sentExited \/ (event # "down"))
       /\ ready' = (ready \/ (event = "exit-receipt"))
       /\ pending' = Tail(pending)
  /\ UNCHANGED <<role, core, phase, route, ticks, updateQueued, previous>>

FinishNormalPhase ==
  /\ phase = "waiting"
  /\ route = "graceful"
  /\ core = "Exiting"
  /\ ready
  /\ phase' = "stopping"
  /\ UNCHANGED <<role, core, published, pending, ready, sentExited, route, ticks, updateQueued, previous>>

Tick ==
  /\ RecoverTimeout
  /\ phase = "waiting"
  /\ ticks < 2
  /\ ticks' = ticks + 1
  /\ UNCHANGED <<role, core, published, pending, ready, sentExited, phase, route, updateQueued, previous>>

\* Represents recovery at the existing configured phase deadline, not a
\* real-time guarantee or a new scheduler/timeout in the implementation.
TimeoutFallback ==
  /\ RecoverTimeout
  /\ phase = "waiting"
  /\ route = "graceful"
  /\ core # "absent"
  /\ ticks = 2
  /\ phase' = "stopping"
  /\ route' = "timeout"
  /\ UNCHANGED <<role, core, published, pending, ready, sentExited, ticks, updateQueued, previous>>

Down ==
  /\ AllowExceptionalStop
  /\ phase # "stopped"
  /\ route # "down"
  /\ core # "absent"
  /\ core' = "Down"
  /\ phase' = "stopping"
  /\ route' = "down"
  /\ pending' = Append(pending, "down")
  /\ UNCHANGED <<role, published, ready, sentExited, ticks, updateQueued, previous>>

SkipUnjoined ==
  /\ phase = "waiting"
  /\ core = "absent"
  /\ phase' = "stopping"
  /\ route' = "unjoined"
  /\ UNCHANGED <<role, core, published, pending, ready, sentExited, ticks, updateQueued, previous>>

UnplannedStop ==
  /\ AllowExceptionalStop
  /\ phase = "waiting"
  /\ phase' = "stopping"
  /\ route' = "unplanned"
  /\ ready' = TRUE
  /\ UNCHANGED <<role, core, published, pending, sentExited, ticks, updateQueued, previous>>

\* The publisher's postStop diffs its applied snapshot to empty. Unread
\* ordinary messages do not participate in that final diff.
StopPublisher ==
  /\ phase = "stopping"
  /\ phase' = "stopped"
  /\ previous' = IF published = "absent" THEN "none" ELSE published
  /\ pending' = <<>>
  /\ UNCHANGED <<role, core, published, ready, sentExited, route, ticks, updateQueued>>

Done == phase = "stopped" /\ UNCHANGED vars

Next ==
  \/ LeaderEntersExiting \/ FollowerEntersExiting \/ LaterExitSnapshot
  \/ ApplyPublication \/ FinishNormalPhase \/ Tick \/ TimeoutFallback
  \/ Down \/ SkipUnjoined \/ UnplannedStop \/ StopPublisher \/ Done

TypeOK ==
  /\ role \in {"leader", "follower", "unjoined"}
  /\ core \in {"absent", "Leaving", "Exiting", "Down"}
  /\ published \in {"absent", "Leaving", "Exiting", "Down"}
  /\ \A i \in DOMAIN pending: pending[i] \in {"exit", "exit-receipt", "down"}
  /\ phase \in {"waiting", "stopping", "stopped"}
  /\ route \in {"graceful", "timeout", "down", "unjoined", "unplanned"}
  /\ ticks \in 0 .. 2
  /\ previous \in {"none", "Leaving", "Exiting", "Down"}

\* Checked on both versions. The old counterexample has core Exiting but
\* no applied publication when the publisher stops; previous = Leaving.
GracefulRemoval ==
  (route = "graceful" /\ phase = "stopped") => (sentExited /\ previous = "Exiting")

ReceiptReflectsPublication ==
  (route = "graceful" /\ ready) => (sentExited /\ published = "Exiting")

UnjoinedDoesNotInventMember ==
  (route = "unjoined" /\ phase = "stopped") => (previous = "none" /\ ~sentExited)

\* Deliberately false in the stalled-publisher experiment: even a core that
\* reached Exiting can stop via the existing deadline, without a receipt.
NoStalledExitingFallback ==
  ~(route = "timeout" /\ phase = "stopped" /\ core = "Exiting" /\ ~ready /\ previous = "Leaving")
=============================================================================
