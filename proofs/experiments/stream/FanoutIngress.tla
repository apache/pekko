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

--------------------------- MODULE FanoutIngress ---------------------------
EXTENDS Integers
VARIABLES
  \* @type: Int;
  n,
  \* @type: Int;
  pc,
  \* @type: Int;
  view,
  \* @type: Int;
  queue,
  \* @type: Bool;
  cb,
  \* @type: Bool;
  pin,
  \* @type: Bool;
  wake,
  \* @type: Bool;
  took,
  \* @type: Int;
  owner,
  \* @type: Int;
  aAck,
  \* @type: Int;
  aEnd,
  \* @type: Int;
  bAck,
  \* @type: Int;
  bEnd,
  \* @type: Int;
  attempts,
  \* @type: Int;
  bReason,
  \* @type: Int;
  starts,
  \* @type: Int;
  cuts,
  \* @type: Int;
  phase,
  \* @type: Int;
  cause,
  \* @type: Int;
  published,
  \* @type: Bool;
  retry

\* Publisher registration: A pending, B subscribing; prepend each new entry.
\* queue: 1 A, 3 B::A, 0 empty, 2 B, -1 closed. owner for B:
\* 0 undecided, 1 stage, 2 detached by shutdown, 3 subscriber saw closed.
\* shutdown is stage serialized with Take. First-winner gate can be retried.
\* n is an ordinal, not a time. No assumption that CAS and callback dispatch are atomic.
Actor == <<phase,cause,published,starts,cuts,retry>>
Submit == <<pc,view,pin,wake>>
\* @type: <<Int, Int, Int, Int, Int, Int>>;
Events == <<aAck,aEnd,bAck,bEnd,attempts,bReason>>
vars == <<n,Actor,Submit,Events,queue,cb,took,owner>>
Init ==
  /\ n = 0 /\ pc = 0 /\ view = 0 /\ queue = 1 /\ cb = TRUE /\ pin = FALSE /\ wake = FALSE
  /\ took = FALSE /\ owner = 0 /\ aAck = 0 /\ aEnd = 0 /\ bAck = 0 /\ bEnd = 0
  /\ bReason = 0 /\ attempts = 0 /\ starts = 0 /\ cuts = 0 /\ phase = 0
  /\ cause = 0 /\ published = 0 /\ retry = FALSE

\* A consumer can be accepted by the stage before shutdown, or by the closed queue.
Snapshot ==
  /\ pc = 0 /\ view' = queue
  /\ pc' = (IF queue = -1 THEN 4 ELSE 1)
  /\ owner' = (IF queue = -1 THEN 3 ELSE owner)
  /\ UNCHANGED <<pin,wake,Actor,Events,queue,cb,took>>
Enqueue ==
  /\ pc = 1
  /\ pc' = (IF queue = view THEN 2 ELSE 0)
  /\ queue' = (IF queue = view THEN queue + 2 ELSE queue)
  /\ UNCHANGED <<view,pin,wake,Actor,Events,cb,took,owner>>
Capture ==
  /\ pc = 2 /\ pin' = cb /\ pc' = 3
  /\ UNCHANGED <<view,wake,Actor,Events,queue,cb,took,owner>>
Invoke ==
  /\ pc = 3 /\ wake' = pin /\ pin' = FALSE /\ pc' = 5
  /\ UNCHANGED <<view,Actor,Events,queue,cb,took,owner>>
Late ==
  /\ pc = 4 /\ pc' = 5
  /\ bReason' = published
  /\ bAck' = n+1 /\ bEnd' = n+2 /\ attempts' = attempts+1
  /\ UNCHANGED <<view,wake,pin,Actor,aAck,aEnd,queue,cb,took,owner>>

\* A's earlier wake may collect B before the latter invokes the callback.
Take ==
  /\ phase = 0 /\ ~took /\ queue \in {1,3}
  /\ took' = TRUE /\ queue' = 0 /\ aAck' = n+1
  /\ owner' = (IF queue = 3 THEN 1 ELSE owner)
  /\ bAck' = (IF queue = 3 THEN n+2 ELSE bAck)
  /\ UNCHANGED <<Actor,Submit,cb,aEnd,bEnd,attempts,bReason>>
\* Only one stage take is modeled. Active readers terminate before publication.
\* The three causes are distinct tokens; only publication and identity matter.
Choose ==
  /\ phase = 0 /\ phase' = 1 /\ cause' \in 1..3 /\ starts' = starts+1
  /\ bReason' = (IF owner = 1 THEN cause' ELSE bReason)
  /\ aEnd' = (IF took THEN n+2 ELSE aEnd)
  /\ bEnd' = (IF owner = 1 THEN n+2 ELSE bEnd)
  /\ attempts' = (IF owner = 1 THEN attempts+1 ELSE attempts)
  /\ UNCHANGED <<Submit,published,cuts,retry,aAck,bAck,queue,cb,took,owner>>
Publish ==
  /\ phase = 1 /\ phase' = 2 /\ published' = cause
  /\ UNCHANGED <<Submit,Events,cause,starts,cuts,retry,queue,cb,took,owner>>
Cut ==
  /\ phase = 2 /\ phase' = 3 /\ cuts' = cuts+1 /\ queue' = -1
  /\ owner' = (IF queue \in {2,3} THEN 2 ELSE owner)
  /\ UNCHANGED <<Submit,Events,cause,starts,published,retry,cb,took>>
Release ==
  /\ phase = 3 /\ phase' = 4 /\ cb' = FALSE
  /\ UNCHANGED <<Submit,Events,cause,starts,cuts,published,retry,queue,took,owner>>
Notify ==
  /\ phase = 4 /\ phase' = 5
  /\ bReason' = (IF owner = 2 THEN published ELSE bReason)
  /\ aAck' = (IF took THEN aAck ELSE n+1)
  /\ aEnd' = (IF took THEN aEnd ELSE n+2)
  /\ bAck' = (IF owner = 2 THEN n+3 ELSE bAck)
  /\ bEnd' = (IF owner = 2 THEN n+4 ELSE bEnd)
  /\ attempts' = (IF owner = 2 THEN attempts+1 ELSE attempts)
  /\ UNCHANGED <<Submit,cause,starts,cuts,published,retry,queue,cb,took,owner>>
Retry ==
  /\ phase > 0 /\ ~retry /\ retry' = TRUE
  /\ UNCHANGED <<Submit,Events,cause,starts,phase,published,cuts,queue,cb,took,owner>>
Done == phase = 5 /\ pc = 5 /\ retry
Next ==
  \/ /\ Done /\ UNCHANGED vars
  \/ /\ ~Done /\ n' = n+1
     /\ (Snapshot \/ Enqueue \/ Capture \/ Invoke \/ Late \/ Take \/
         Choose \/ Publish \/ Cut \/ Release \/ Notify \/ Retry)
\* Ordinals within an atomic action only order the same reader and same batch.
Safety ==
  /\ starts <= 1 /\ cuts <= starts /\ attempts <= 1
  /\ ((queue = -1) = (phase >= 3))
  /\ (~cb => queue = -1)
  /\ (phase >= 4 => ~cb)
  /\ (phase >= 2 => published = cause /\ cause # 0)
  /\ (aEnd # 0 => aAck > 0 /\ aAck < aEnd)
  /\ (bEnd # 0 => bAck > 0 /\ bAck < bEnd /\ attempts = 1 /\ bReason = cause)
  /\ ((~took /\ owner = 2 /\ phase = 5) => aEnd < bAck)
  /\ (pc = 5 /\ ~wake => queue = -1)
  /\ (owner = 3 => published # 0)
  /\ (n >= 13 => Done)
  /\ (Done => starts = 1 /\ cuts = 1 /\ attempts = 1 /\ ~cb /\ ~pin /\
      owner \in 1..3 /\ aEnd # 0 /\ bEnd # 0 /\ queue = -1)
=============================================================================
