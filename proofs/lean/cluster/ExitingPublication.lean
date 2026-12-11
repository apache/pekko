/-
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 -/

set_option warningAsError true

/-!
A local graceful-shutdown observation model. The core and event publisher
keep separate membership snapshots. Marking the core Exiting is not the
same as applying its publication, and stopping the publisher does not
drain its ordinary mailbox.

The old core completed `selfExiting` on the move to Exiting. In the fixed
path the first Exiting envelope carries that promise, and the publisher
releases it only after applying the snapshot and submitting the events.
The leader and follower both have a start transition. Subsequent ordinary
snapshots, timeout recovery, an unjoined stop and downing are distinct
transitions. Scheduler and distributed membership equivalence are out of scope.
-/
namespace ClusterExitingPublication

inductive Status where
  | absent | leaving | exiting | down
  deriving DecidableEq

inductive Role where
  | leader | follower | unjoined
  deriving DecidableEq

inductive Phase where
  | waiting | stopping | stopped
  deriving DecidableEq

inductive Route where
  | graceful | timeout | downed | unjoined | unplanned
  deriving DecidableEq

inductive Envelope where
  | exitSnapshot | exitWithReceipt | downSnapshot
  deriving DecidableEq

structure State where
  role : Role
  core : Status
  published : Status
  pending : List Envelope
  ready : Bool
  sentExited : Bool
  phase : Phase
  route : Route
  ticks : Nat
  previous : Option Status

def initial (role : Role) : State :=
  let prior := if role = .unjoined then Status.absent else Status.leaving
  { role := role, core := prior, published := prior,
    pending := [], ready := false, sentExited := false, phase := .waiting,
    route := .graceful, ticks := 0, previous := none }

def begin (withReceipt : Bool) (s : State) : State :=
  { s with
    core := .exiting
    pending := s.pending ++ [if withReceipt then .exitWithReceipt else .exitSnapshot]
    ready := if withReceipt then s.ready else true }

def previousMember (s : State) : Option Status :=
  if s.published = .absent then none else some s.published

-- Ordinary publication consumes the front of the local FIFO abstraction.
-- A normal actor stop can drop the remaining ordinary envelopes.
inductive Next (withReceipt : Bool) : State → State → Prop where
  | leaderExiting (s : State) :
      s.role = .leader → s.phase = .waiting → s.route = .graceful →
      s.core = .leaving → Next withReceipt s (begin withReceipt s)
  | followerExiting (s : State) :
      s.role = .follower → s.phase = .waiting → s.route = .graceful →
      s.core = .leaving → Next withReceipt s (begin withReceipt s)
  | laterExitSnapshot (s : State) :
      s.phase ≠ .stopped → s.core = .exiting →
      Next withReceipt s { s with pending := s.pending ++ [.exitSnapshot] }
  | publishOrdinaryExit (s : State) (rest : List Envelope) :
      s.phase ≠ .stopped → s.pending = .exitSnapshot :: rest →
      Next withReceipt s { s with pending := rest, published := .exiting, sentExited := true }
  | publishExitWithReceipt (s : State) (rest : List Envelope) :
      s.phase ≠ .stopped → s.pending = .exitWithReceipt :: rest →
      Next withReceipt s { s with pending := rest, published := .exiting, sentExited := true, ready := true }
  | publishDown (s : State) (rest : List Envelope) :
      s.phase ≠ .stopped → s.route = .downed → s.pending = .downSnapshot :: rest →
      Next withReceipt s { s with pending := rest, published := .down }
  | finishNormalPhase (s : State) :
      s.phase = .waiting → s.route = .graceful → s.core = .exiting → s.ready = true →
      Next withReceipt s { s with phase := .stopping }
  | waitTick (s : State) :
      s.phase = .waiting → s.ticks < 2 →
      Next withReceipt s { s with ticks := s.ticks + 1 }
  | recoverTimeout (s : State) :
      s.phase = .waiting → s.route = .graceful → s.core ≠ .absent → s.ticks = 2 →
      Next withReceipt s { s with phase := .stopping, route := .timeout }
  | downed (s : State) :
      s.phase ≠ .stopped → s.core ≠ .absent →
      Next withReceipt s
        { s with
          core := .down
          phase := .stopping
          route := .downed
          pending := s.pending ++ [.downSnapshot] }
  | unjoined (s : State) :
      s.phase = .waiting → s.core = .absent →
      Next withReceipt s { s with phase := .stopping, route := .unjoined }
  | unplanned (s : State) :
      s.phase ≠ .stopped →
      Next withReceipt s { s with phase := .stopping, route := .unplanned, ready := true }
  | stopPublisher (s : State) :
      s.phase = .stopping →
      Next withReceipt s { s with phase := .stopped, pending := [], previous := previousMember s }

inductive Reachable (withReceipt : Bool) : State → Prop where
  | initial (role : Role) : Reachable withReceipt (ClusterExitingPublication.initial role)
  | extend {s t : State} : Reachable withReceipt s → Next withReceipt s t → Reachable withReceipt t

def Invariant (s : State) : Prop :=
  (s.route = .graceful → s.ready = true → s.published = .exiting ∧ s.sentExited = true) ∧
  (s.route = .graceful → s.phase ≠ .waiting → s.ready = true) ∧
  (s.phase = .stopped → s.previous = previousMember s)

theorem invariantAtStart (role : Role) : Invariant (initial role) := by
  simp [Invariant, initial]

theorem invariantAfterStep {s t : State} (good : Invariant s) (action : Next true s t) :
    Invariant t := by
  rcases good with ⟨receipt, phaseReady, lastStatus⟩
  cases action <;> simp_all [Invariant, begin, previousMember]

theorem invariantForEveryFixedTrace {s : State} (run : Reachable true s) : Invariant s := by
  induction run with
  | initial role => exact invariantAtStart role
  | extend _ action ih => exact invariantAfterStep ih action

/-- Applies to the local publisher after a healthy, normally completed exiting phase. -/
theorem gracefulRemovalUsesExiting {s : State} (run : Reachable true s)
    (route : s.route = .graceful) (stopped : s.phase = .stopped) :
    s.sentExited = true ∧ s.previous = some .exiting := by
  obtain ⟨receipt, phaseReady, lastStatus⟩ := invariantForEveryFixedTrace run
  obtain ⟨observed, event⟩ := receipt route (phaseReady route (by simp [stopped]))
  exact ⟨event, by simpa [previousMember, observed] using lastStatus stopped⟩

private def leader0 := initial .leader
private def leaderOld1 := begin false leader0
private def leaderOld2 := { leaderOld1 with phase := Phase.stopping }
private def leaderOld3 :=
  { leaderOld2 with phase := Phase.stopped, pending := [], previous := previousMember leaderOld2 }

/-- Before the fix the leader can complete the phase while Exiting is still queued. -/
theorem oldHasStaleRemoval :
    Reachable false leaderOld3 ∧ leaderOld3.route = .graceful ∧ leaderOld3.previous = some .leaving := by
  have begun : Reachable false leaderOld1 :=
    .extend (.initial .leader) (.leaderExiting leader0 rfl rfl rfl rfl)
  have stopping : Reachable false leaderOld2 :=
    .extend begun (.finishNormalPhase leaderOld1 rfl rfl rfl rfl)
  exact ⟨.extend stopping (.stopPublisher leaderOld2 rfl), rfl, rfl⟩

private def follower0 := initial .follower
private def follower1 := begin true follower0
private def follower2 := { follower1 with ticks := 1 }
private def follower3 := { follower2 with ticks := 2 }
private def follower4 := { follower3 with phase := Phase.stopping, route := Route.timeout }
private def follower5 :=
  { follower4 with phase := Phase.stopped, pending := [], previous := previousMember follower4 }

/-- Recovered timeout deliberately permits a stop without a publication receipt. -/
theorem fixedTimeoutStillStopsWithoutReceipt :
    Reachable true follower5 ∧ follower5.route = .timeout ∧ follower5.previous = some .leaving := by
  have started : Reachable true follower1 :=
    .extend (.initial .follower) (.followerExiting follower0 rfl rfl rfl rfl)
  have tick1 : Reachable true follower2 :=
    .extend started (.waitTick follower1 rfl (by decide))
  have tick2 : Reachable true follower3 :=
    .extend tick1 (.waitTick follower2 rfl (by decide))
  have stopping : Reachable true follower4 :=
    .extend tick2 (.recoverTimeout follower3 rfl rfl (by decide) rfl)
  exact ⟨.extend stopping (.stopPublisher follower4 rfl), rfl, rfl⟩

/-- Neither role loses the normal, live shutdown path. -/
theorem fixedLeaderAndFollowerCanComplete (role : Role) (member : role = .leader ∨ role = .follower) :
    ∃ s, Reachable true s ∧ s.route = .graceful ∧ s.phase = .stopped ∧ s.previous = some .exiting := by
  let start := initial role
  let entered := begin true start
  let applied := { entered with pending := [], published := Status.exiting, sentExited := true, ready := true }
  let stopping := { applied with phase := Phase.stopping }
  let stopped := { stopping with phase := Phase.stopped, pending := [], previous := previousMember stopping }
  have enter : Next true start entered := by
    rcases member with leader | follower
    · exact .leaderExiting start leader rfl rfl (by simp [start, initial, leader])
    · exact .followerExiting start follower rfl rfl (by simp [start, initial, follower])
  have began : Reachable true entered := .extend (.initial role) enter
  have delivered : Reachable true applied :=
    .extend began (.publishExitWithReceipt entered [] (by simp [entered, begin, start, initial]) rfl)
  have finished : Reachable true stopping :=
    .extend delivered (.finishNormalPhase applied rfl rfl rfl rfl)
  exact ⟨stopped, .extend finished (.stopPublisher stopping rfl), rfl, rfl, rfl⟩

/-- Starting without a membership does not fabricate a removal event to release the phase. -/
theorem unjoinedStillStopsWithoutInventingARemoval :
    ∃ s, Reachable true s ∧ s.route = .unjoined ∧ s.phase = .stopped ∧ s.previous = none := by
  let start := initial .unjoined
  let stopping := { start with phase := Phase.stopping, route := Route.unjoined }
  let stopped := { stopping with phase := Phase.stopped, pending := [], previous := previousMember stopping }
  have stoppingRun : Reachable true stopping :=
    .extend (.initial .unjoined) (.unjoined start rfl rfl)
  exact ⟨stopped, .extend stoppingRun (.stopPublisher stopping rfl), rfl, rfl, rfl⟩

end ClusterExitingPublication
