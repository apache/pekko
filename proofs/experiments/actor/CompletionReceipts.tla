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
\* This tool demonstration is not an ActorCell model. Two independent steps
\* each issue a receipt. A visible success must have both receipts.
\* Readiness alone says nothing about when either step will be scheduled.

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

\* Stutter only when the positive protocol has completed.
Done ==
    /\ prepared /\ checked /\ ready
    /\ UNCHANGED prepared /\ UNCHANGED checked /\ UNCHANGED ready

Next == Prepare \/ Check \/ Publish(prepared /\ checked) \/ Done

\* Deliberately wrong guard, used only as a sensitivity check of this model.
DemoNext == Prepare \/ Check \/ Publish(prepared) \/ Done

BothReceipts == ready => (prepared /\ checked)
=============================================================================
