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

------------------------ MODULE CompletionReceipts ------------------------
\* Read the model as a small state machine: Prepare and Check can happen in
\* either order; Publish is the observable result. Neither receipt alone is
\* enough to publish.
\*
\* CompletionReceipts.cfg selects the intended Next relation. With --length=4,
\* Apalache checks executions of up to four transitions. A clean run does not
\* prove that a receipt eventually arrives or say anything about ActorCell.
\* See README.md for the commands and the link to the separate Lean model.

VARIABLES
    \* @type: Bool;
    prepared,
    \* @type: Bool;
    checked,
    \* @type: Bool;
    ready

Init == /\ prepared = FALSE /\ checked = FALSE /\ ready = FALSE

Prepare == /\ ~prepared /\ prepared' = TRUE /\ UNCHANGED checked /\ UNCHANGED ready
Check   == /\ ~checked  /\ checked' = TRUE  /\ UNCHANGED prepared /\ UNCHANGED ready

Publish(allow) ==
    /\ allow /\ ~ready /\ ready' = TRUE
    /\ UNCHANGED prepared /\ UNCHANGED checked

\* After successful publication, allow an idle transition so the completed
\* protocol is not treated as a deadlock. No progress or fairness is assumed.
Done ==
    /\ prepared /\ checked /\ ready
    /\ UNCHANGED prepared /\ UNCHANGED checked /\ UNCHANGED ready

Next == Prepare \/ Check \/ Publish(prepared /\ checked) \/ Done

\* Demo.cfg selects this negative control. It should report Prepare followed
\* by Publish with ready = TRUE and checked = FALSE. The weaker guard exists
\* only to demonstrate what an invariant violation looks like.
DemoNext == Prepare \/ Check \/ Publish(prepared) \/ Done

\* Safety condition: every observed publication must have both receipts.
BothReceipts == ready => (prepared /\ checked)
=============================================================================
