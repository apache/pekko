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

--------------------------- MODULE FanoutLifecycle ---------------------------
EXTENDS Integers
VARIABLES
  \* @type: Int;
  k,
  \* @type: Int;
  edge,
  \* @type: Int;
  fault,
  \* @type: Int;
  n,
  \* @type: Int;
  alive,
  \* @type: Int;
  requested,
  \* @type: Int;
  sent,
  \* @type: Int;
  held,
  \* @type: Int;
  rAck,
  \* @type: Int;
  rEnd,
  \* @type: Int;
  rWhy,
  \* @type: Int;
  logs,
  \* @type: Int;
  badAt,
  \* @type: Int;
  fAck,
  \* @type: Int;
  fEnd,
  \* @type: Int;
  fWhy,
  \* @type: Int;
  peer,
  \* @type: Int;
  closing,
  \* @type: Int;
  gate,
  \* @type: Int;
  callback,
  \* @type: Int;
  cAck,
  \* @type: Int;
  cEnd,
  \* @type: Int;
  cWhy

\* FanoutPublisherBridgeStage histories: two data ordinals, witness reader with credit 2,
\* an observed reader R and a late subscriber C. Count onNext attempts, not successes.
\* k: 0 live, 1 read one while open then drain, 2 drain all after upstream,
\* 3 non-positive demand, 4 duplicate, 5 duplicate while draining, 6 cancellation,
\* 7 during first registration R fails and second subscriber F is in the same batch.
\* edge: 1 complete 2 ordinary failure 3 wrapped cause 4 abrupt.
\* fault: 0 normal, 1 observed data callback fails, 2 observed terminal callback fails.
\* outcomes: 1..4 as above, 5 invalid, 6 duplicate, 7 NormalShutdownReason.
\* Reports are attempts independent of external terminal signals. F denotes the peer.
\* held counts unread slots, not object reachability. callback is the publisher link.
\* @type: <<Int, Int, Int>>;
Cfg == <<k,edge,fault>>
\* @type: <<Int, Int, Int, Int, Int, Int, Int, Int, Int>>;
R == <<alive,requested,sent,held,rAck,rEnd,rWhy,logs,badAt>>
\* @type: <<Int, Int, Int, Int>>;
F == <<fAck,fEnd,fWhy,peer>>
\* @type: <<Int, Int, Int>>;
G == <<closing,gate,callback>>
\* @type: <<Int, Int, Int>>;
C == <<cAck,cEnd,cWhy>>
vars == <<Cfg,n,R,F,G,C>>
Init ==
  /\ k \in 0..7 /\ edge \in 1..4 /\ fault \in 0..2
  /\ n = 0 /\ alive = 0 /\ requested = 0 /\ sent = 0 /\ held = 0
  /\ rAck = 0 /\ rEnd = 0 /\ rWhy = 0 /\ logs = 0 /\ badAt = 0
  /\ fAck = 0 /\ fEnd = 0 /\ fWhy = 0 /\ peer = 0
  /\ closing = 0 /\ gate = 0 /\ callback = 1
  /\ cAck = 0 /\ cEnd = 0 /\ cWhy = 0

\* @type: (Int) => Bool;
Shut(reason) ==
  /\ closing' = closing + 1 /\ gate' = reason /\ callback' = 0
\* @type: (Int) => Bool;
EndReader(reason) ==
  /\ rEnd' = n+1 /\ rWhy' = reason /\ alive' = 0
  /\ held' = 0
  /\ logs' = (IF fault = 2 THEN logs+1 ELSE logs)
  /\ UNCHANGED <<rAck,requested,sent,badAt>>
Drop ==
  /\ alive' = 0 /\ held' = 0
  /\ UNCHANGED <<rAck,requested,sent,rEnd,rWhy,logs,badAt>>
\* Record one actual credit consumption. Depending on the path, increment the
\* buffered count first (live frame) or take one from owned backlog (drain).
\* @type: (Int, Int) => Bool;
Attempt(backlog,granted) ==
  /\ sent' = sent+1 /\ requested' = requested+granted
  /\ alive' = (IF fault = 1 THEN 0 ELSE 1)
  /\ held' = (IF fault = 1 THEN 0 ELSE backlog - 1)
  /\ logs' = (IF fault = 1 THEN logs+1 ELSE logs)
  /\ badAt' = (IF fault = 1 THEN n+1 ELSE badAt)
  /\ UNCHANGED <<rAck,rEnd,rWhy>>

Register ==
  /\ n = 0 /\ rAck' = 1 /\ requested' = (IF k = 0 THEN 2 ELSE 0)
  /\ alive' = (IF k = 7 THEN 0 ELSE 1)
  /\ logs' = (IF k = 7 THEN 1 ELSE 0)
  /\ (IF k = 7 THEN Shut(7) ELSE UNCHANGED G)
  /\ UNCHANGED <<sent,held,rEnd,rWhy,badAt,F,C>>
RegisterPeer ==
  /\ n = 1 /\ fAck' = 2
  /\ UNCHANGED <<R,G,C,fEnd,fWhy,peer>>
Live ==
  /\ n \in {2,3}
  /\ (IF gate # 0 THEN
       /\ fEnd' = (IF fEnd = 0 THEN n+1 ELSE fEnd) /\ fWhy' = gate
       /\ UNCHANGED <<R,peer>>
      ELSE
       /\ peer' = peer+1
       /\ UNCHANGED <<fEnd,fWhy>>
       /\ (IF alive = 0 THEN UNCHANGED R
           ELSE IF requested > sent THEN Attempt(held+1,0)
           ELSE /\ held' = held+1
                /\ UNCHANGED <<rAck,alive,requested,sent,rEnd,rWhy,logs,badAt>>))
  /\ UNCHANGED <<fAck,G,C>>
PreEnd ==
  /\ n = 4
  /\ (IF alive = 0 THEN UNCHANGED R
      ELSE CASE k = 1 -> Attempt(held,1)
             [] k = 3 -> EndReader(5)
             [] k = 4 -> EndReader(6)
             [] k = 6 -> Drop
             [] OTHER -> UNCHANGED R)
  /\ UNCHANGED <<F,G,C>>
Upstream ==
  /\ n = 5
  /\ (IF gate # 0 THEN UNCHANGED <<R,F,G>>
      ELSE
       /\ fEnd' = n+1 /\ fWhy' = edge
       /\ UNCHANGED <<fAck,peer>>
       /\ (IF alive = 1 /\ held > 0 /\ edge = 1 THEN UNCHANGED <<R,G>>
           ELSE /\ (IF alive = 1 THEN EndReader(edge) ELSE UNCHANGED R)
                /\ Shut(edge)))
  /\ UNCHANGED C
Drain ==
  /\ n \in {6,7} /\ UNCHANGED <<F,C>>
  /\ (IF gate # 0 THEN UNCHANGED <<R,G>>
      ELSE IF k = 5 THEN
        /\ EndReader(6)
        /\ Shut(7)
      ELSE IF alive = 1 /\ held > 0 THEN
        /\ Attempt(held,1) /\ UNCHANGED G
      ELSE UNCHANGED <<R,G>>)
FinishDrain ==
  /\ n = 8 /\ UNCHANGED <<F,C>>
  /\ (IF gate # 0 THEN UNCHANGED <<R,G>>
      ELSE /\ (IF alive = 1 THEN EndReader(1) ELSE UNCHANGED R)
           /\ Shut(7))
Fallback ==
  /\ n = 9 /\ UNCHANGED <<R,F,C>>
  /\ (IF gate = 0 THEN Shut(4) ELSE UNCHANGED G)
Late ==
  /\ n = 10 /\ cAck' = n+1 /\ UNCHANGED <<R,F,G,cWhy,cEnd>>
LateEnd ==
  /\ n = 11 /\ cEnd' = n+1 /\ cWhy' = gate /\ UNCHANGED <<R,F,G,cAck>>
Done == n = 12
Next ==
  \/ /\ Done /\ UNCHANGED vars
  \/ /\ ~Done /\ n' = n+1 /\ UNCHANGED Cfg
     /\ (Register \/ RegisterPeer \/ Live \/ PreEnd \/ Upstream \/ Drain \/ FinishDrain \/
         Fallback \/ Late \/ LateEnd)
\* Expected outcomes depend only on the initial choices, not on the resulting state.
DebtAtFinish == k \in {2,5} \/ (k = 1 /\ fault # 1)
LatePolicy == IF k = 7 \/ (edge = 1 /\ DebtAtFinish) THEN 7 ELSE edge
BadNext == fault = 1 /\ (k \in {0,1} \/ (k = 2 /\ edge = 1))
Observed ==
  IF k \in {6,7} \/ BadNext THEN 0
  ELSE IF k = 3 THEN 5
  ELSE IF k = 4 \/ (k = 5 /\ edge = 1) THEN 6 ELSE edge
ExpectedReports == IF BadNext \/ k = 7 \/ (fault = 2 /\ Observed # 0) THEN 1 ELSE 0
Safety ==
  /\ sent <= requested /\ sent <= 2 /\ held \in 0..2
  /\ (n > 0 => rAck = 1)
  /\ (rEnd # 0 => rAck > 0 /\ rEnd > rAck /\ alive = 0)
  /\ (fEnd # 0 => fAck > 0 /\ fEnd > fAck)
  /\ (cEnd # 0 => cAck > 0 /\ cEnd > cAck)
  /\ (badAt > 0 => alive = 0 /\ rEnd = 0 /\ held = 0)
  /\ closing <= 1 /\ (gate # 0 => held = 0 /\ callback = 0 /\ alive = 0)
  /\ (n = 6 /\ edge = 1 /\ DebtAtFinish => gate = 0 /\ held > 0 /\ callback = 1)
  /\ (n >= 9 => closing = 1 /\ gate = LatePolicy)
  /\ (Done => logs = ExpectedReports /\ rWhy = Observed /\
          ((rEnd = 0) = (Observed = 0)) /\ cWhy = LatePolicy /\ cEnd > cAck /\ cAck # 0 /\
          fWhy = (IF k = 7 THEN 7 ELSE edge) /\ peer = (IF k = 7 THEN 0 ELSE 2) /\ fEnd > 0)
  /\ (Done /\ k \in {0,1,2} /\ edge = 1 /\ fault # 1 => sent = 2 /\ rWhy = 1)
=============================================================================
