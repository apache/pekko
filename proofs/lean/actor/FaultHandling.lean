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

import Lean

/-!
# Classic actor failure handling

Check with Lean 4.20.0 from this proof workspace:
`cd proofs/lean && lean actor/FaultHandling.lean`.
This is opt-in and is not part of sbt or CI.

This is a shared model of Classic actor state, starting with the #4022
initial-creation contract. A generation identifies the instance behind a
stable ActorRef. "Active" describes the control path; it does not by itself
mean the actor is healthy. A failure owner names the actor that caused the
failure. The model tracks self/child failure holds separately from inherited
holds so a fresh retry cannot silently discard a parent's suspension. Pekko's
mailbox stores only the combined count, not these ownership labels.

Source map:
* ActorCell.create and newActor map to creating, assigning a generation, and
  cleaning up failed creation. Only a direct interruption is modeled, not a
  reflective constructor wrapper or a failure supplied by Create(Some(...)).
* FaultHandling.setFailed and isFailed map to the marker. handleInvokeFailure
  plans local suspend and parent-notification effects, with no explicit
  childrenNotToSuspend exclusions on the #4022 path. An owned marker is not a
  receipt for a parent notification.
* FaultHandling.faultRecreate / faultResume with no instance convert the
  supervisor decision to faultCreate. faultCreate requests child stops;
  handleChildTerminated progresses the wait, and finishCreate releases its
  own mailbox hold before entering creation again.
* A later ordinary faultResume leaves the current generation in place.

The effects list only the relevant local actions, not every JVM side effect.
Child suspend and resume effects describe requests, not the children's actual
mailbox counts. The parent has to make an allowed decision, child terminations
must arrive, and local operations must complete normally before a step applies.
The model uses the ordinary constructor entry envelope for before/after
equivalence; a nonempty envelope is not assumed impossible in every path.
The Stop allowance models a finite positive limit without a time window.

ActorLifeCycleSpec separately checks the real interrupted preStart / Restart,
later ordinary Resume, direct constructor interruption / Resume, and watched
Stop after the allowed restart. SupervisorSpec separately exercises ordinary
startup recovery. These executable controls do not prove the model faithful
for every Scala execution.

Open obligations, not results or assertions about reachability:
* #4024: model finishRecreate recovery and show when a successfully initialized
  replacement may become healthy. Active is not enough; clearFailed deliberately models its
  current inability to clear a fatal marker.
* #4025: extend report accounting across repeated or exceptional invocations and
  child/supervisor transitions. A premarked self failure can still need its
  first notification. Count holds by provenance and prove balance only once
  the protocol has progressed to quiescence, not merely after a callback.
* #4026: model handleFailure's envelope lifetime on normal and exceptional
  return. Keep a child envelope available for exceptional attribution as
  needed; do not equate normal cleanup with the exceptional path.

No proof here verifies the Scala code, dispatcher, or behavior of a scheduler
under arbitrary interleavings.
-/

set_option warningAsError true

namespace Pekko.Actor.FaultHandling

structure Ref where
  id : Nat
  deriving DecidableEq

abbrev Generation := Nat
abbrev CauseId := Nat

inductive Phase where
  | creating
  | awaitingFreshRetry
  | waitingForRetryChildren
  | active
  | recreating
  | terminating
  | stopped
  deriving DecidableEq

inductive Owner where
  | self
  | child (ref : Ref)
  deriving DecidableEq

inductive Failure where
  | clear
  | owned (owner : Owner)
  | fatal
  deriving DecidableEq

def Failure.set (owner : Owner) : Failure → Failure
  | .fatal => .fatal
  | _ => .owned owner

def Failure.clearOwned : Failure → Failure
  | .owned _ => .clear
  | marker => marker

def Failure.isFailed : Failure → Bool
  | .owned _ => true
  | _ => false

inductive Envelope where
  | empty
  | userMessage
  | failedChild (ref : Ref)
  deriving DecidableEq

def Envelope.owner : Envelope → Owner
  | .failedChild ref => .child ref
  | _ => .self

def Envelope.failedChildRef : Envelope → Option Ref
  | .failedChild ref => some ref
  | _ => none

structure Holds where
  failures : List Owner
  inherited : Nat

def Holds.total (holds : Holds) : Nat := holds.failures.length + holds.inherited

-- Remove one self-owned hold, retaining the order and identities of other holds.
def releaseSelf : List Owner → List Owner
  | [] => []
  | .self :: rest => rest
  | .child ref :: rest => .child ref :: releaseSelf rest

structure Cell where
  self : Ref
  phase : Phase
  currentInstance : Option Generation
  nextGeneration : Generation
  failure : Failure
  envelope : Envelope
  holds : Holds
  children : List Ref
  pendingTermination : List Ref

def newCell (self : Ref) : Cell :=
  { self, phase := .creating, currentInstance := none, nextGeneration := 0,
    failure := .clear, envelope := .empty, holds := ⟨[], 0⟩,
    children := [], pendingTermination := [] }

def assignInstance (cell : Cell) : Cell :=
  { cell with currentInstance := some cell.nextGeneration, nextGeneration := cell.nextGeneration + 1 }

def completePreStart (cell : Cell) : Cell :=
  { cell with phase := .active }

def Healthy (cell : Cell) : Prop :=
  cell.phase = .active ∧ cell.currentInstance.isSome = true ∧ cell.failure = .clear ∧
    cell.holds.total = 0 ∧ cell.pendingTermination = []

inductive ReportedCause where
  | initialization (original : CauseId)
  | liveFailure (original : CauseId)
  deriving DecidableEq

inductive Effect where
  | restoreInterrupt
  | suspendMailbox (owner : Owner)
  | suspendChildrenExcept (except : Option Ref)
  | notifyParentFailed (ref : Ref) (cause : ReportedCause)
  | recreateIntoCreate
  | resumeIntoCreate
  | requestChildStop (ref : Ref)
  | releaseOwnMailboxHold
  | resumeChildren (owner : Owner)
  deriving DecidableEq

structure Step where
  cell : Cell
  effects : List Effect

structure Reporting where
  marker : Failure
  owner : Owner
  exceptChild : Option Ref

def reporting (cell : Cell) : Reporting :=
  match cell.failure with
  | .owned owner => ⟨cell.failure, owner, none⟩
  | marker => ⟨Failure.set cell.envelope.owner marker, cell.envelope.owner, cell.envelope.failedChildRef⟩

-- One successful handleInvokeFailure invocation. An owned marker is not a
-- notification flag: initial creation stamps self before this invocation.
def reportFailure (cell : Cell) (cause : ReportedCause) : Step :=
  let plan := reporting cell
  { cell := { cell with
      failure := plan.marker
      holds := { cell.holds with failures := plan.owner :: cell.holds.failures } }
    effects := [.suspendMailbox plan.owner, .suspendChildrenExcept plan.exceptChild,
      .notifyParentFailed cell.self cause] }

def ownerOf (cell : Cell) (ref : Ref) : Owner :=
  if ref = cell.self then .self else .child ref

def prepareCreation (cell : Cell) (mark : Option Owner) : Cell :=
  { cell with
    phase := .awaitingFreshRetry
    currentInstance := none
    failure := mark.elim cell.failure (fun owner => Failure.set owner cell.failure)
    envelope := if cell.currentInstance.isSome then .empty else cell.envelope }

def prepareCreationFailure (cell : Cell) : Cell :=
  prepareCreation cell (some .self)

def priorOrdinaryPreparation (cell : Cell) (actorSelf : Ref) : Cell :=
  prepareCreation cell
    (if cell.currentInstance.isSome then some (ownerOf cell actorSelf) else none)

-- This is a normal initial or retried call of create(None), not a stopped cell.
def CreationEntry (cell : Cell) : Prop :=
  cell.phase = .creating ∧ cell.failure = .clear ∧ cell.pendingTermination = []

-- A newly created cell starts without a previous failure to clear.
theorem newCellIsCreating (self : Ref) : CreationEntry (newCell self) :=
  ⟨rfl, rfl, rfl⟩

def reportDirectInterruption (cell : Cell) (cause : CauseId) : Step :=
  let result := reportFailure (prepareCreationFailure cell) (.initialization cause)
  { result with effects := .restoreInterrupt :: result.effects }

-- Logical scope plus the two faultCreate assertions. An absent instance alone
-- is not a license to retry (e.g. a stopped cell is also absent).
abbrev FreshRetryGate (cell : Cell) : Prop :=
  cell.phase = .awaitingFreshRetry ∧ cell.currentInstance = none ∧
    cell.failure = .owned .self ∧ cell.holds.total > 0

-- A direct interruption during creation leaves an owned failure that can be retried.
theorem interruptedCreateReportEnablesFreshRetry (cell : Cell) (cause : CauseId)
    (entry : CreationEntry cell) :
    FreshRetryGate (reportDirectInterruption cell cause).cell := by
  simp [FreshRetryGate, reportDirectInterruption, reportFailure, prepareCreationFailure,
    prepareCreation, reporting, Failure.set, Holds.total, entry.2.1, Nat.succ_add]

-- The local report preserves the original cause and records interrupt restoration.
theorem firstCreateReportUsesOriginalCause (cell : Cell) (cause : CauseId)
    (entry : CreationEntry cell) :
    (reportDirectInterruption cell cause).effects =
      [.restoreInterrupt, .suspendMailbox .self, .suspendChildrenExcept none,
        .notifyParentFailed cell.self (.initialization cause)] := by
  simp [reportDirectInterruption, reportFailure, prepareCreationFailure, prepareCreation,
    reporting, Failure.set, entry.2.1]

-- A premarked self-owned failure still plans one parent notice in this invocation.
theorem stampedSelfStillSendsOneNotice (cell : Cell) (cause : ReportedCause)
    (owned : cell.failure = .owned .self) :
    cell.failure.isFailed = true ∧ (reportFailure cell cause).effects =
      [.suspendMailbox .self, .suspendChildrenExcept none, .notifyParentFailed cell.self cause] := by
  simp [Failure.isFailed, reportFailure, reporting, owned]

-- Ordinary constructor failure keeps the same report when no failed-child message is active.
theorem priorOrdinaryConstructorReportUnchanged (cell : Cell) (cause : ReportedCause)
    (entry : CreationEntry cell) (absent : cell.currentInstance = none)
    (empty : cell.envelope = .empty) :
    reportFailure (priorOrdinaryPreparation cell cell.self) cause =
      reportFailure (prepareCreationFailure cell) cause := by
  simp [priorOrdinaryPreparation, prepareCreationFailure, prepareCreation, reportFailure,
    reporting, Failure.set, Envelope.owner, Envelope.failedChildRef, absent, empty, entry.2.1]

-- With an assigned actor, its ref is the cell's ref; the previous preStart report agrees.
theorem priorOrdinaryPreStartReportUnchanged (cell : Cell) (actorSelf : Ref)
    (cause : ReportedCause) (present : cell.currentInstance.isSome = true)
    (same : actorSelf = cell.self) :
    reportFailure (priorOrdinaryPreparation cell actorSelf) cause =
      reportFailure (prepareCreationFailure cell) cause := by
  simp [priorOrdinaryPreparation, prepareCreationFailure, ownerOf, present, same]

-- The missing instance of a stopped cell is not a failed-creation retry.
theorem actorAbsenceDoesNotMakeStoppedCellRetryable (cell : Cell)
    (stopped : cell.phase = .stopped) : ¬ FreshRetryGate cell := by
  simp [FreshRetryGate, stopped]

-- A fatal marker cannot satisfy faultCreate's self-ownership requirement.
theorem fatalDoesNotMeetFreshCreateGate (cell : Cell)
    (fatal : cell.failure = .fatal) : ¬ FreshRetryGate cell := by
  simp [FreshRetryGate, fatal]

-- A child's failure or an unsuspended mailbox is not the cell's live retry.
theorem otherFailureOrNoHoldPreventsFreshRetry (cell : Cell)
    (outside : (∃ ref, cell.failure = .owned (.child ref)) ∨ cell.holds.total = 0) :
    ¬ FreshRetryGate cell := by
  rcases outside with ⟨ref, child⟩ | unsuspended
  · simp [FreshRetryGate, child]
  · simp [FreshRetryGate, unsuspended]

inductive FreshDirective where
  | restart
  | resume

def beginFreshRetry (cell : Cell) (directive : FreshDirective) : Step :=
  let conversion := match directive with
    | .restart => Effect.recreateIntoCreate
    | .resume => Effect.resumeIntoCreate
  { cell := { cell with phase := .waitingForRetryChildren, pendingTermination := cell.children }
    effects := conversion :: cell.children.map Effect.requestChildStop }

def requestFreshRetry (cell : Cell) (directive : FreshDirective) : Option Step :=
  if FreshRetryGate cell then some (beginFreshRetry cell directive)
  else none

-- Either allowed supervisor decision enters the same fresh-creation wait.
theorem permittedInitialDirectiveRequestsFreshCreation (cell : Cell) (cause : CauseId)
    (entry : CreationEntry cell) (directive : FreshDirective) :
    let after := (reportDirectInterruption cell cause).cell
    requestFreshRetry after directive = some (beginFreshRetry after directive) := by
  have ready := interruptedCreateReportEnablesFreshRetry cell cause entry
  simp [requestFreshRetry, ready]

-- The conversion reports which supervisor decision entered the wait.
theorem conversionLogsAreSpecificToTheDirective (cell : Cell) :
    (beginFreshRetry cell .restart).effects.head? = some .recreateIntoCreate ∧
      (beginFreshRetry cell .resume).effects.head? = some .resumeIntoCreate :=
  ⟨rfl, rfl⟩

def childTerminated (cell : Cell) (child : Ref) : Cell :=
  { cell with
    children := cell.children.erase child
    pendingTermination := cell.pendingTermination.erase child }

abbrev ReadyToFinishCreate (cell : Cell) : Prop :=
  cell.phase = .waitingForRetryChildren ∧ cell.pendingTermination = [] ∧
    cell.currentInstance = none ∧ cell.failure = .owned .self ∧ .self ∈ cell.holds.failures

def finishCreateState (cell : Cell) : Cell :=
  { cell with
    phase := .creating
    failure := cell.failure.clearOwned
    holds := { cell.holds with failures := releaseSelf cell.holds.failures } }

-- One normal finishCreate step before calling create(None). It is not a claim
-- that a child terminates, that a failure report arrived, or that all holds retire.
def finishCreate (cell : Cell) : Option Step :=
  if ReadyToFinishCreate cell then some ⟨finishCreateState cell, [.releaseOwnMailboxHold]⟩
  else none

-- With no children to stop, the retry can release the hold from its own report.
theorem childlessFreshRetryCanFinish (cell : Cell) (cause : CauseId)
    (entry : CreationEntry cell) (noChildren : cell.children = []) (directive : FreshDirective) :
    let waiting := (beginFreshRetry (reportDirectInterruption cell cause).cell directive).cell
    ReadyToFinishCreate waiting := by
  simp [beginFreshRetry, ReadyToFinishCreate, reportDirectInterruption, reportFailure,
    prepareCreationFailure, prepareCreation, reporting, Failure.set, entry.2.1, noChildren]

-- The retry cannot start a new instance until its outstanding child stops finish.
theorem pendingChildrenPreventFinishingCreate (cell : Cell)
    (pending : cell.pendingTermination ≠ []) : finishCreate cell = none := by
  simp [finishCreate, ReadyToFinishCreate, pending]

-- Finishing creation recovery drops one self hold, without releasing other holds.
theorem finishCreateClearsOnlyItsOwnHold (cell : Cell) (rest : List Owner)
    (ready : ReadyToFinishCreate cell) (owner : cell.holds.failures = .self :: rest) :
    finishCreate cell = some ⟨finishCreateState cell, [.releaseOwnMailboxHold]⟩ ∧
      (finishCreateState cell).failure = .clear ∧
      (finishCreateState cell).holds = ⟨rest, cell.holds.inherited⟩ := by
  rcases ready with ⟨phase, pending, absent, owned, suspended⟩
  simp [finishCreate, ReadyToFinishCreate, finishCreateState, Failure.clearOwned, releaseSelf,
    phase, pending, absent, owned, suspended, owner]

-- Delivery of the last expected child termination removes the final wait.
theorem lastChildTerminationClearsWait (cell : Cell) (child : Ref)
    (last : cell.pendingTermination = [child]) :
    (childTerminated cell child).pendingTermination = [] := by
  simp [childTerminated, last, List.erase]

-- When child cleanup has finished, the next create starts with a clear marker.
theorem finishCreateReentersCleanCreation (cell : Cell) (ready : ReadyToFinishCreate cell) :
    finishCreate cell = some ⟨finishCreateState cell, [.releaseOwnMailboxHold]⟩ ∧
      CreationEntry (finishCreateState cell) := by
  rcases ready with ⟨phase, pending, absent, owned, suspended⟩
  simp [finishCreate, ReadyToFinishCreate, finishCreateState, Failure.clearOwned, CreationEntry,
    phase, pending, absent, owned, suspended]

-- Once the only local failure hold is released and no inherited hold remains, the count is zero.
theorem noMailboxHoldsAtLocalQuiescence (cell : Cell) (ready : ReadyToFinishCreate cell)
    (owned : cell.holds.failures = [.self]) (inherited : cell.holds.inherited = 0) :
    finishCreate cell = some ⟨finishCreateState cell, [.releaseOwnMailboxHold]⟩ ∧
      (finishCreateState cell).holds.total = 0 := by
  have result := finishCreateClearsOnlyItsOwnHold cell [] ready owned
  exact ⟨result.1, by simp [Holds.total, result.2.2, inherited]⟩

-- A successfully constructed replacement gets the next generation, not a new ActorRef.
theorem recoveryUsesNewGenerationBehindSameRef (cell : Cell)
    (ready : ReadyToFinishCreate cell) :
    let fresh := completePreStart (assignInstance (finishCreateState cell))
    finishCreate cell = some ⟨finishCreateState cell, [.releaseOwnMailboxHold]⟩ ∧
      fresh.self = cell.self ∧ fresh.currentInstance = some cell.nextGeneration ∧
      fresh.nextGeneration = cell.nextGeneration + 1 :=
  ⟨(finishCreateReentersCleanCreation cell ready).1, rfl, rfl, rfl⟩

-- If cleanup is finished and the replacement starts successfully, it is healthy
-- provided the failed creation held the only remaining mailbox suspension.
theorem successfulQuiescentRetryIsHealthy (cell : Cell) (ready : ReadyToFinishCreate cell)
    (owned : cell.holds.failures = [.self]) (inherited : cell.holds.inherited = 0) :
    Healthy (completePreStart (assignInstance (finishCreateState cell))) := by
  have entry := (finishCreateReentersCleanCreation cell ready).2
  have zero := (noMailboxHoldsAtLocalQuiescence cell ready owned inherited).2
  simp [Healthy, completePreStart, assignInstance, entry.2.1, entry.2.2, zero]

-- The modeled ordinary Resume case after a recovered instance fails again.
-- The fatal/live-instance conversion is a separate, out-of-scope case.
def resumeLive (cell : Cell) : Option Step :=
  if cell.phase = .active ∧ cell.currentInstance.isSome = true ∧
      cell.failure = .owned .self ∧ .self ∈ cell.holds.failures
  then some
    { cell := { cell with
        failure := cell.failure.clearOwned
        holds := { cell.holds with failures := releaseSelf cell.holds.failures } }
      effects := [.releaseOwnMailboxHold, .resumeChildren .self] }
  else none

-- An ordinary Resume after recovery retains the instance and emits no conversion.
theorem laterOrdinaryResumeRetainsTheInstance (cell : Cell)
    (active : cell.phase = .active) (present : cell.currentInstance.isSome = true)
    (owned : cell.failure = .owned .self) (suspended : .self ∈ cell.holds.failures) :
    ∃ resumed, resumeLive cell = some resumed ∧
      resumed.cell.self = cell.self ∧ resumed.cell.currentInstance = cell.currentInstance ∧
      resumed.cell.failure = .clear ∧
      resumed.effects = [.releaseOwnMailboxHold, .resumeChildren .self] := by
  let next := { cell with
    failure := .clear
    holds := { cell.holds with failures := releaseSelf cell.holds.failures } }
  refine ⟨⟨next, [.releaseOwnMailboxHold, .resumeChildren .self]⟩, ?_, rfl, rfl, rfl, rfl⟩
  simp [resumeLive, Failure.clearOwned, next, active, present, owned, suspended]

-- Current ordinary cleanup does not turn a fatal marker into a clear one.
theorem stickyFatalIsNotClearedByClearOwned : Failure.fatal.clearOwned = .fatal := rfl

-- An active control path with a fatal marker does not meet the healthy-state contract.
theorem activeWithFatalMarkerIsNotHealthy (cell : Cell)
    (fatal : cell.failure = .fatal) : ¬ Healthy cell := by
  simp [Healthy, fatal]

-- Positive finite Restart allowance without a time window. Resume does not
-- use this allowance; matching a supervisor decision is outside this model.
def restartAllowance : Nat → Option Nat
  | 0 => none
  | n + 1 => some n

-- With one restart allowed and no time window, the second decision is Stop.
theorem oneRestartThenStop : restartAllowance 1 = some 0 ∧ restartAllowance 0 = none :=
  ⟨rfl, rfl⟩

end Pekko.Actor.FaultHandling
