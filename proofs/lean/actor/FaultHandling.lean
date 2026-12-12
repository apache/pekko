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
* FaultHandling.finishRecreate releases the old failure hold before constructing
  the replacement. Its fatal marker is retired separately, after both postRestart
  and receive-timeout setup return normally. An inherited hold is not ours to release.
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
Stop after the allowed restart. SupervisorSpec separately checks the first
ordinary Resume or Restart after a successful replacement, including which
generation receives preRestart. These controls do not establish equivalence to Scala.

Open obligations, not results or assertions about reachability:
* #4025: this branch stamps a creation failure before its first report. A
  successful call of handleInvokeFailure still suspends and notifies even if
  already marked. The target is to preserve that first report but not add a
  hold or notification for a cascade or during termination. This model does
  not establish that target or system-wide balance at quiescence.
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

-- The success-only checkpoint does not clear a new ordinary failure owner.
def Failure.clearFatal : Failure → Failure
  | .fatal => .clear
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

-- A self hold can occur behind holds added by children. Even then the total
-- drops by exactly one, and no occurrence of any other owner is removed.
theorem releaseSelfPreservesOtherHolds (xs : List Owner) (held : .self ∈ xs) :
    (releaseSelf xs).length + 1 = xs.length ∧
      ∀ owner, owner ≠ .self → (releaseSelf xs).count owner = xs.count owner := by
  induction xs with
  | nil => cases held
  | cons head rest ih =>
    cases head with
    | self =>
      refine ⟨rfl, ?_⟩
      intro owner other
      exact (List.count_cons_of_ne (Ne.symm other)).symm
    | child ref =>
      obtain ⟨size, counts⟩ := ih (by simpa using held)
      refine ⟨?_, ?_⟩
      · simpa [releaseSelf] using congrArg Nat.succ size
      · intro owner other
        simp only [releaseSelf, List.count_cons, counts owner other]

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
  | postRestart (original : CauseId)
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
  exceptChild : Option Ref

def reporting (cell : Cell) : Reporting :=
  match cell.failure with
  | .owned _ => ⟨cell.failure, none⟩
  | marker => ⟨Failure.set cell.envelope.owner marker, cell.envelope.failedChildRef⟩

-- One successful invocation before #4025, not a deduplication policy.
-- The marker and child exclusion follow the Scala branches. By contrast,
-- the hold label is proof bookkeeping for this event, not the saved marker.
-- Use the envelope only for the invocation it describes. If the failure is
-- known independently (as in direct creation), supply its origin explicitly.
def reportFailure (cell : Cell) (cause : ReportedCause)
    (holdOwner : Owner := cell.envelope.owner) : Step :=
  let plan := reporting cell
  { cell := { cell with
      failure := plan.marker
      holds := { cell.holds with failures := holdOwner :: cell.holds.failures } }
    effects := [.suspendMailbox holdOwner, .suspendChildrenExcept plan.exceptChild,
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
  let result := reportFailure (prepareCreationFailure cell) (.initialization cause) .self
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

-- A previous child may remain the stored perpetrator while a new user/empty
-- envelope incurs a self hold. This describes the current single call only;
-- it does not require duplicate reports to continue after #4025.
theorem pre4025ReportSeparatesMarkerAndHold (cell : Cell) (stored : Owner)
    (cause : ReportedCause) (marked : cell.failure = .owned stored) :
    let step := reportFailure cell cause
    step.cell.failure = .owned stored ∧
      step.cell.holds = ⟨cell.envelope.owner :: cell.holds.failures, cell.holds.inherited⟩ ∧
      step.effects = [.suspendMailbox cell.envelope.owner, .suspendChildrenExcept none,
        .notifyParentFailed cell.self cause] := by
  simp [reportFailure, reporting, marked]

-- Ordinary constructor failure keeps the same report when no failed-child message is active.
theorem priorOrdinaryConstructorReportUnchanged (cell : Cell) (cause : ReportedCause)
    (entry : CreationEntry cell) (absent : cell.currentInstance = none)
    (empty : cell.envelope = .empty) :
    reportFailure (priorOrdinaryPreparation cell cell.self) cause .self =
      reportFailure (prepareCreationFailure cell) cause .self := by
  simp [priorOrdinaryPreparation, prepareCreationFailure, prepareCreation, reportFailure,
    reporting, Failure.set, Envelope.owner, Envelope.failedChildRef, absent, empty, entry.2.1]

-- With an assigned actor, its ref is the cell's ref; the previous preStart report agrees.
theorem priorOrdinaryPreStartReportUnchanged (cell : Cell) (actorSelf : Ref)
    (cause : ReportedCause) (present : cell.currentInstance.isSome = true)
    (same : actorSelf = cell.self) :
    reportFailure (priorOrdinaryPreparation cell actorSelf) cause .self =
      reportFailure (prepareCreationFailure cell) cause .self := by
  congr 1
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

-- Local stop-request setup. With no children, this is not a schedulable wait:
-- NextStep.fresh includes finishCreate and the outcome of create(None) in the same step.
def beginFreshRetry (cell : Cell) (directive : FreshDirective) : Step :=
  let conversion := match directive with
    | .restart => Effect.recreateIntoCreate
    | .resume => Effect.resumeIntoCreate
  { cell := { cell with phase := .waitingForRetryChildren, pendingTermination := cell.children }
    effects := conversion :: cell.children.map Effect.requestChildStop }

def requestFreshRetry (cell : Cell) (directive : FreshDirective) : Option Step :=
  if FreshRetryGate cell then some (beginFreshRetry cell directive)
  else none

-- Either supervisor directive passes the same local fresh-creation gate.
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

-- Every permitted finishCreate drops exactly one local self hold. Parent
-- suspensions and every child's holds survive, regardless of insertion order.
theorem finishCreateClearsOnlyItsOwnHold (cell : Cell) (ready : ReadyToFinishCreate cell) :
    finishCreate cell = some ⟨finishCreateState cell, [.releaseOwnMailboxHold]⟩ ∧
      (finishCreateState cell).failure = .clear ∧
      (finishCreateState cell).holds.total + 1 = cell.holds.total ∧
      (finishCreateState cell).holds.inherited = cell.holds.inherited ∧
      ∀ owner, owner ≠ .self →
        (finishCreateState cell).holds.failures.count owner = cell.holds.failures.count owner := by
  refine ⟨by simp [finishCreate, ready], ?_⟩
  obtain ⟨_, _, _, owned, held⟩ := ready
  obtain ⟨size, counts⟩ := releaseSelfPreservesOtherHolds _ held
  refine ⟨?_, ?_, rfl, counts⟩
  · simp [finishCreateState, owned, Failure.clearOwned]
  · dsimp [finishCreateState, Holds.total]
    omega

-- Local child removal only. NextStep.retryChild also runs finishCreate on the last removal.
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
  have result := finishCreateClearsOnlyItsOwnHold cell ready
  have initial : cell.holds.total = 1 := by simp [Holds.total, owned, inherited]
  have balance := result.2.2.1
  exact ⟨result.1, by omega⟩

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

-- finishRecreate releases its own hold before it runs user code. The old
-- fatal marker survives this ordinary cleanup; construction alone is not recovery.
def prepareOwnedRecreation (cell : Cell) : Cell :=
  { cell with
    failure := cell.failure.clearOwned
    holds := { cell.holds with failures := releaseSelf cell.holds.failures } }

-- These are observations in program order, not a claim about the dispatcher.
inductive RecreateProgress where
  | starting
  | instanceAssigned
  | postRestartReturned
  | receiveTimeoutChecked
  deriving DecidableEq

def completeRecreation (cell : Cell) : Cell :=
  { cell with phase := .active, failure := cell.failure.clearFatal }

def checkpointRecreation (cell : Cell) (progress : RecreateProgress) : Option Cell :=
  if progress = .receiveTimeoutChecked ∧ cell.phase = .recreating ∧ cell.currentInstance.isSome = true
  then some (completeRecreation cell)
  else none

-- An incomplete restart cannot retire its fatal marker through this checkpoint.
theorem noRecreateCheckpointBeforeTimeoutCheck (cell : Cell) (progress : RecreateProgress)
    (incomplete : progress ≠ .receiveTimeoutChecked) : checkpointRecreation cell progress = none := by
  simp [checkpointRecreation, incomplete]

theorem recreateCheckpointPreservesOrdinaryMarker (marker : Failure) (ordinary : marker ≠ .fatal) :
    marker.clearFatal = marker := by
  cases marker <;> simp_all [Failure.clearFatal]

-- Crossing the checkpoint changes neither the new actor's identity nor any
-- outstanding hold. An inherited suspension can still keep the mailbox closed.
theorem successfulRecreationClearsOnlyFatalMarker (cell : Cell)
    (recreating : cell.phase = .recreating) (present : cell.currentInstance.isSome = true) :
    checkpointRecreation cell .receiveTimeoutChecked = some (completeRecreation cell) ∧
      (completeRecreation cell).failure = cell.failure.clearFatal ∧
      (completeRecreation cell).holds = cell.holds ∧
      (completeRecreation cell).currentInstance = cell.currentInstance ∧
      (completeRecreation cell).self = cell.self := by
  simp [checkpointRecreation, completeRecreation, recreating, present]

-- Releasing one self-owned hold is distinct from retiring the old marker:
-- they occur before and after the lifecycle hook, respectively.
theorem ownFatalRecreationBalancesOnlyOwnHold (cell : Cell)
    (recreating : cell.phase = .recreating) (fatal : cell.failure = .fatal)
    (held : .self ∈ cell.holds.failures) :
    let prepared := prepareOwnedRecreation cell
    let replacement := assignInstance prepared
    let recovered := completeRecreation replacement
    prepared.failure = .fatal ∧
      checkpointRecreation replacement .receiveTimeoutChecked = some recovered ∧
      recovered.failure = .clear ∧ recovered.holds.total + 1 = cell.holds.total ∧
      recovered.holds.inherited = cell.holds.inherited ∧
      (∀ owner, owner ≠ .self →
        recovered.holds.failures.count owner = cell.holds.failures.count owner) ∧
      recovered.self = cell.self ∧ recovered.currentInstance = some cell.nextGeneration := by
  obtain ⟨size, counts⟩ := releaseSelfPreservesOtherHolds _ held
  have total : (releaseSelf cell.holds.failures).length + cell.holds.inherited + 1 =
      cell.holds.failures.length + cell.holds.inherited := by omega
  simp [prepareOwnedRecreation, assignInstance, completeRecreation, checkpointRecreation,
    Failure.clearOwned, Failure.clearFatal, Holds.total, recreating, fatal, total]
  exact counts

-- The caller has an allowed Restart and a normal child container. This models
-- only faultRecreate's choice of hook target, not scheduling or execution of user code.
def normalRestartHookTarget (cell : Cell) : Option Generation :=
  if cell.failure = .fatal then none else cell.currentInstance

-- After the successful checkpoint, a subsequent ordinary user failure belongs to
-- the new generation. A normal Restart selects its preRestart, rather than skipping it.
theorem ordinaryRestartTargetsRecoveredGeneration (cell : Cell) (cause : CauseId)
    (recreating : cell.phase = .recreating) (fatal : cell.failure = .fatal) :
    let replacement := assignInstance (prepareOwnedRecreation cell)
    let recovered := completeRecreation replacement
    let nextFailure := reportFailure { recovered with envelope := .userMessage } (.liveFailure cause)
    checkpointRecreation replacement .receiveTimeoutChecked = some recovered ∧
      nextFailure.cell.failure = .owned .self ∧
      normalRestartHookTarget nextFailure.cell = some cell.nextGeneration := by
  simp [checkpointRecreation, completeRecreation, assignInstance, prepareOwnedRecreation,
    Failure.clearOwned, Failure.clearFatal, reportFailure, reporting, Envelope.owner, Failure.set,
    normalRestartHookTarget, recreating, fatal]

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

/-!
## Whole messages in creation and childless live replacement

The functions above also describe *local* points inside a callback. Only
`NextStep` below is a scheduling boundary. In particular, neither an empty
child wait nor the call from `finishCreate` to `create(None)` can be
interleaved with another message. An attempt may create children before its
constructor or `preStart` fails. The snapshot lists the distinct registered
refs, as in `ChildrenContainer`. Parentage (including self-exclusion), name
reservation and ordering are not modeled; the trace uses two actual child refs.

The second component belongs to the supervisor's `ChildRestartStats`, not
the child. We model delivery of a decision for this child with a finite
OneForOne allowance and no time window. No claim is made about delivery,
dispatcher fairness, or arbitrary user hook behavior. For #4024 we model a
childless, normally supervised live actor and the catch in `finishRecreate`.
Each replacement success or caught failure is one message boundary, not an
invitation to interleave other messages halfway through the JVM callback.
During shutdown we track child cleanup, not the detached mailbox.
-/

inductive AttemptResult where
  | started
  | constructorInterrupted (cause : CauseId)
  | preStartInterrupted (cause : CauseId)

structure Attempt where
  result : AttemptResult
  children : List Ref
  distinct : children.Nodup

private def attemptCreate (c : Cell) (a : Attempt) : Cell :=
  let during := { c with children := a.children }
  match a.result with
  | .started => completePreStart (assignInstance during)
  | .constructorInterrupted cause => (reportDirectInterruption during cause).cell
  | .preStartInterrupted cause => (reportDirectInterruption (assignInstance during) cause).cell

-- The result of stopping children in this callback. Only a nonempty wait may escape it.
inductive RetryBoundary (localState : Cell) : Cell → Prop where
  | waiting (remaining : localState.pendingTermination ≠ []) : RetryBoundary localState localState
  | finished (ready : ReadyToFinishCreate localState) (a : Attempt) :
      RetryBoundary localState (attemptCreate (finishCreateState localState) a)

private def stopBoundary (c : Cell) : Cell :=
  if c.children.isEmpty then
    { c with phase := .stopped, currentInstance := none, envelope := .empty, pendingTermination := [] }
  else
    { c with phase := .terminating, pendingTermination := c.children }

structure ProtocolState where
  cell : Cell
  remainingRestarts : Nat

-- A fresh Resume does not consume the supervisor’s restart allowance.
def permission : FreshDirective → Nat → Option Nat
  | .resume, n => some n
  | .restart, n => restartAllowance n

-- A caught allocation failure retains the previous actor slot; a caught hook
-- or timeout failure retains the newly assigned slot. clearActorFields clears
-- the behavior stack and the current envelope, not ActorCell._actor itself.
inductive ReplacementResult where
  | started | allocationFailed | postRestartFailed | timeoutFailed

private def failedReplacement (c : Cell) (cause : CauseId) : Cell :=
  (reportFailure { c with phase := .recreating, failure := .fatal, envelope := .empty }
    (.postRestart cause) .self).cell

private def attemptReplacement (c : Cell) (outcome : ReplacementResult) (cause : CauseId) : Cell :=
  let released := prepareOwnedRecreation { c with phase := .recreating, envelope := .empty }
  match outcome with
  | .allocationFailed => failedReplacement released cause
  | .postRestartFailed | .timeoutFailed => failedReplacement (assignInstance released) cause
  | .started => completeRecreation (assignInstance released)

-- No child termination wait in this live-restart slice. At a message boundary,
-- .recreating means a caught replacement failure awaiting a new decision;
-- intermediate progress inside the callback is described by RecreateProgress.
def LiveRestartEntry (c : Cell) : Prop :=
  ((c.phase = .active ∧ c.failure = .owned .self) ∨ (c.phase = .recreating ∧ c.failure = .fatal)) ∧
  c.currentInstance.isSome = true ∧ c.children = [] ∧ .self ∈ c.holds.failures

inductive Action where
  | create | fresh (directive : FreshDirective) | restartDenied | childStopped (ref : Ref)
  | userFailure | ordinaryResume | liveRestart (outcome : ReplacementResult) (preRestartTarget : Option Generation)

private def failUserMessage (cell : Cell) (cause : CauseId) : Cell :=
  (reportFailure { cell with envelope := .userMessage } (.liveFailure cause)).cell

-- `fresh` and `retryChild` use the *same* boundary: the last ChildTerminated
-- invokes finishCreate before handleChildTerminated returns, just as a
-- childless faultCreate does before faultRecreate/faultResume returns.
inductive NextStep : ProtocolState → Action → ProtocolState → Prop where
  | create (entry : CreationEntry c) (a : Attempt) :
      NextStep ⟨c, n⟩ .create ⟨attemptCreate c a, n⟩
  | fresh (gate : FreshRetryGate c) (allowed : permission d n = some m)
      (boundary : RetryBoundary (beginFreshRetry c d).cell result) :
      NextStep ⟨c, n⟩ (.fresh d) ⟨result, m⟩
  | retryChild (waiting : c.phase = .waitingForRetryChildren) (known : ref ∈ c.pendingTermination)
      (boundary : RetryBoundary (childTerminated c ref) result) :
      NextStep ⟨c, n⟩ (.childStopped ref) ⟨result, n⟩
  | denied (gate : FreshRetryGate c) (spent : restartAllowance n = none) :
      NextStep ⟨c, n⟩ .restartDenied ⟨stopBoundary c, n⟩
  | stopChild (stopping : c.phase = .terminating) (known : ref ∈ c.pendingTermination) :
      NextStep ⟨c, n⟩ (.childStopped ref) ⟨stopBoundary (childTerminated c ref), n⟩
  | userFailure (healthy : Healthy c) (cause : CauseId) :
      NextStep ⟨c, n⟩ .userFailure ⟨failUserMessage c cause, n⟩
  | ordinaryResume (ok : resumeLive c = some resumed) :
      NextStep ⟨c, n⟩ .ordinaryResume ⟨resumed.cell, n⟩

  | liveRestart (entry : LiveRestartEntry c) (allowed : restartAllowance n = some m)
      (result : ReplacementResult) (cause : CauseId) :
      NextStep ⟨c, n⟩ (.liveRestart result (normalRestartHookTarget c)) ⟨attemptReplacement c result cause, m⟩
  | deniedLive (entry : LiveRestartEntry c) (spent : restartAllowance n = none) :
      NextStep ⟨c, n⟩ .restartDenied ⟨stopBoundary c, n⟩

inductive Reachable (self : Ref) (budget : Nat) : ProtocolState → Prop where
  | start : Reachable self budget ⟨newCell self, budget⟩
  | step : Reachable self budget before → NextStep before action next → Reachable self budget next

-- Failure holds are proof labels for the mailbox count, not JVM fields. These
-- exact shapes apply only to NextStep: it has no inherited suspension or
-- overlapping child failure. No balance is claimed for the detached mailbox.
def OwnsCreationHold (c : Cell) : Prop :=
  c.currentInstance = none ∧ c.failure = .owned .self ∧ c.holds = ⟨[.self], 0⟩

def LocalBalance (c : Cell) : Prop :=
  match c.phase with
  | .creating => c.holds = ⟨[], 0⟩
  | .awaitingFreshRetry | .waitingForRetryChildren => OwnsCreationHold c
  | .active => c.currentInstance.isSome = true ∧
      ((c.failure = .clear ∧ c.holds = ⟨[], 0⟩) ∨
       (c.failure = .owned .self ∧ c.holds = ⟨[.self], 0⟩))
  | .recreating => c.currentInstance.isSome = true ∧ c.failure = .fatal ∧ c.holds = ⟨[.self], 0⟩
  | .terminating | .stopped => True

-- These facts hold along every finite trace of this protocol, not for arbitrary Cells.
structure Safe (c : Cell) : Prop where
  -- A caught live restart may be fatal while awaiting a new decision, or at shutdown.
  -- In particular a failed *initial* creation never uses that marker.
  fatalScope : c.failure = .fatal → c.phase = .recreating ∨ c.phase = .terminating ∨ c.phase = .stopped
  distinctChildren : c.children.Nodup
  distinctPending : c.pendingTermination.Nodup
  nonemptyWait : c.phase = .waitingForRetryChildren → c.pendingTermination ≠ []
  balance : LocalBalance c

private theorem attemptSafe (a : Attempt) (clean : c.failure = .clear) (idle : c.pendingTermination = [])
    (free : c.holds = ⟨[], 0⟩) : Safe (attemptCreate c a) := by
  rcases a with ⟨outcome, children, distinct⟩
  cases outcome <;> constructor <;>
    simp [attemptCreate, completePreStart, assignInstance, reportDirectInterruption, reportFailure,
      prepareCreationFailure, prepareCreation, reporting, Failure.set, LocalBalance, OwnsCreationHold,
      clean, idle, free, distinct]

private theorem boundarySafe (boundary : RetryBoundary c result) (wait : c.phase = .waitingForRetryChildren)
    (own : OwnsCreationHold c) (children : c.children.Nodup) (pending : c.pendingTermination.Nodup) :
    Safe result := by
  cases boundary with
  | waiting remains =>
    exact ⟨by simp [own.2.1], children, pending, fun _ => remains, by simpa [LocalBalance, wait] using own⟩
  | finished ready a =>
    have entry := (finishCreateReentersCleanCreation c ready).2
    exact attemptSafe a entry.2.1 entry.2.2 (by simp [finishCreateState, own.2.2, releaseSelf])

private theorem stopSafe (children : c.children.Nodup) :
    Safe (stopBoundary c) := by
  unfold stopBoundary
  split <;> constructor <;> simp [LocalBalance, children]

private theorem replacementSafe (ok : Safe c) (entry : LiveRestartEntry c)
    (outcome : ReplacementResult) (cause : CauseId) : Safe (attemptReplacement c outcome cause) := by
  obtain ⟨origin, present, _, _⟩ := entry
  rcases origin with ⟨active, owned⟩ | ⟨recreating, fatal⟩
  · have held : c.holds = ⟨[.self], 0⟩ := by
      simpa [LocalBalance, active, present, owned] using ok.balance
    cases outcome <;> constructor <;>
      simp [attemptReplacement, failedReplacement, reportFailure, reporting, prepareOwnedRecreation,
        completeRecreation, assignInstance, Failure.clearOwned, Failure.set, Failure.clearFatal,
        releaseSelf, LocalBalance, present, owned, held, ok.distinctChildren, ok.distinctPending]
  · have held : c.holds = ⟨[.self], 0⟩ := by
      simpa [LocalBalance, recreating, present, fatal] using ok.balance
    cases outcome <;> constructor <;>
      simp [attemptReplacement, failedReplacement, reportFailure, reporting, prepareOwnedRecreation,
        completeRecreation, assignInstance, Failure.clearOwned, Failure.set, Failure.clearFatal,
        releaseSelf, LocalBalance, present, fatal, held, ok.distinctChildren, ok.distinctPending]

private theorem safeStep (ok : Safe before.cell) (step : NextStep before action next) : Safe next.cell := by
  cases step with
  | create entry a =>
    exact attemptSafe a entry.2.1 entry.2.2 (by simpa [LocalBalance, entry.1] using ok.balance)
  | fresh gate _ b =>
    exact boundarySafe b rfl (by simpa [LocalBalance, gate.1] using ok.balance)
      ok.distinctChildren ok.distinctChildren
  | retryChild wait _ b =>
    exact boundarySafe b wait (by simpa [LocalBalance, wait] using ok.balance)
      (ok.distinctChildren.erase _) (ok.distinctPending.erase _)
  | denied _ _ => exact stopSafe ok.distinctChildren
  | stopChild _ _ => exact stopSafe (ok.distinctChildren.erase _)
  | @userFailure c _ healthy cause =>
    obtain ⟨active, present, clear, _, _⟩ := healthy
    have free : c.holds = ⟨[], 0⟩ := by
      simpa [LocalBalance, active, clear, present] using ok.balance
    constructor <;> simp [failUserMessage, reportFailure, reporting, clear, Failure.set, Envelope.owner,
      active, present, free, LocalBalance, ok.distinctChildren, ok.distinctPending]
  | @ordinaryResume c resumed _ accepted =>
    unfold resumeLive at accepted
    split at accepted
    next gate =>
      obtain ⟨active, present, owned, _⟩ := gate
      have held : c.holds = ⟨[.self], 0⟩ := by
        simpa [LocalBalance, active, present, owned] using ok.balance
      cases accepted
      constructor <;> simp [active, present, owned, held, releaseSelf, Failure.clearOwned, LocalBalance,
        ok.distinctChildren, ok.distinctPending]
    next => contradiction
  | liveRestart entry _ result cause => exact replacementSafe ok entry result cause
  | deniedLive => exact stopSafe ok.distinctChildren

theorem initialCreationProtocolInvariant (path : Reachable self budget s) : Safe s.cell := by
  induction path with
  | start => constructor <;> simp [newCell, LocalBalance]
  | step _ move ih => exact safeStep ih move

-- The positive count in a reachable retry gate is this actor's own failure
-- hold, not an unrelated child's or parent's suspension.
theorem reachableRetryOwnsCreationHold (path : Reachable self budget s)
    (retry : s.cell.phase = .awaitingFreshRetry ∨ s.cell.phase = .waitingForRetryChildren) :
    OwnsCreationHold s.cell := by
  have balance := (initialCreationProtocolInvariant path).balance
  rcases retry with awaiting | waiting
  · simpa [LocalBalance, awaiting] using balance
  · simpa [LocalBalance, waiting] using balance

-- Clear is a marker check, not an assumption that the mailbox is already balanced.
theorem reachableCleanActiveHasNoHolds (path : Reachable self budget s)
    (active : s.cell.phase = .active) (clear : s.cell.failure = .clear) :
    s.cell.currentInstance.isSome = true ∧ s.cell.holds.total = 0 := by
  have balance := (initialCreationProtocolInvariant path).balance
  simp [LocalBalance, active, clear] at balance
  exact ⟨balance.1, by simp [balance.2, Holds.total]⟩

-- An admitted callback either waits for a nonempty set of children or can finish
-- in this callback. Existence of a successor does not promise message delivery,
-- successful startup or eventual termination. The attempt is a witness of one
-- possible outcome; it is not a promise that the application will start.
private theorem retryBoundaryEnabled (wait : c.phase = .waitingForRetryChildren)
    (own : OwnsCreationHold c) : ∃ result, RetryBoundary c result := by
  by_cases empty : c.pendingTermination = []
  · exact ⟨_, .finished ⟨wait, empty, own.1, own.2.1, by simp [own.2.2]⟩ ⟨.started, [], .nil⟩⟩
  · exact ⟨_, .waiting empty⟩

theorem reachableFreshDecisionHasSuccessor (path : Reachable self budget s)
    (awaiting : s.cell.phase = .awaitingFreshRetry) (allowed : permission d s.remainingRestarts = some m) :
    ∃ next, NextStep s (.fresh d) next := by
  rcases s with ⟨c, n⟩
  have own : OwnsCreationHold c := reachableRetryOwnsCreationHold path (Or.inl awaiting)
  have gate : FreshRetryGate c := ⟨awaiting, own.1, own.2.1, by simp [Holds.total, own.2.2]⟩
  obtain ⟨_, boundary⟩ := retryBoundaryEnabled (c := (beginFreshRetry c d).cell) rfl own
  exact ⟨_, .fresh gate allowed boundary⟩

theorem reachableChildAcknowledgementHasSuccessor (path : Reachable self budget s)
    (waiting : s.cell.phase = .waitingForRetryChildren) (known : child ∈ s.cell.pendingTermination) :
    ∃ next, NextStep s (.childStopped child) next := by
  rcases s with ⟨c, n⟩
  have own : OwnsCreationHold c := reachableRetryOwnsCreationHold path (Or.inr waiting)
  obtain ⟨_, boundary⟩ := retryBoundaryEnabled (c := childTerminated c child) waiting own
  exact ⟨_, .retryChild waiting known boundary⟩

-- This trace derives the ordinary Resume gate from an actual first attempt,
-- not by assuming a manually constructed active cell has an owner or a hold.
theorem retryThenOrdinaryResume (self : Ref) (first later : CauseId) :
    ∃ failed recovered, Reachable self 1 failed ∧ NextStep failed .ordinaryResume recovered ∧
      Reachable self 1 recovered ∧ Healthy recovered.cell ∧
      recovered.cell.currentInstance = failed.cell.currentInstance ∧ recovered.cell.currentInstance = some 1 ∧
      recovered.cell.self = self ∧ recovered.remainingRestarts = 0 := by
  let initial := newCell self
  let failed := attemptCreate initial ⟨.preStartInterrupted first, [], .nil⟩
  let w := (beginFreshRetry failed .restart).cell
  let live := attemptCreate (finishCreateState w) ⟨.started, [], .nil⟩
  let laterFailure := failUserMessage live later
  have firstStep : Reachable self 1 ⟨failed, 1⟩ :=
    .step .start (.create (newCellIsCreating self) _)
  have gate : FreshRetryGate failed :=
    interruptedCreateReportEnablesFreshRetry (assignInstance initial) first ⟨rfl, rfl, rfl⟩
  have ready : ReadyToFinishCreate w := ⟨rfl, rfl, rfl, rfl, .head _⟩
  have retried : Reachable self 1 ⟨live, 0⟩ :=
    .step firstStep (.fresh gate rfl (.finished ready _))
  have liveHealthy : Healthy live := ⟨rfl, rfl, rfl, rfl, rfl⟩
  have reported : Reachable self 1 ⟨laterFailure, 0⟩ := .step retried (.userFailure liveHealthy later)
  let resumed := { laterFailure with failure := .clear, holds := ⟨[], 0⟩ }
  have resume : NextStep ⟨laterFailure, 0⟩ .ordinaryResume ⟨resumed, 0⟩ :=
    .ordinaryResume (resumed := ⟨resumed, [.releaseOwnMailboxHold, .resumeChildren .self]⟩) (by rfl)
  exact ⟨_, _, reported, resume, .step reported resume, liveHealthy, rfl, rfl, rfl, rfl⟩

-- Connect the finite allowance to a real creation trace: the replacement's
-- interruption is a new report. A second Restart is refused; no third attempt runs.
theorem twiceInterruptedStopsWithOneRestart (self : Ref) (first second : CauseId) :
    ∃ stopped, Reachable self 1 stopped ∧ stopped.cell.phase = .stopped ∧ stopped.remainingRestarts = 0 := by
  let failed := attemptCreate (newCell self) ⟨.constructorInterrupted first, [], .nil⟩
  let w := (beginFreshRetry failed .restart).cell
  let failedAgain := attemptCreate (finishCreateState w) ⟨.preStartInterrupted second, [], .nil⟩
  have firstStep : Reachable self 1 ⟨failed, 1⟩ := .step .start (.create (newCellIsCreating self) _)
  have gate : FreshRetryGate failed := interruptedCreateReportEnablesFreshRetry _ first (newCellIsCreating self)
  have ready : ReadyToFinishCreate w := ⟨rfl, rfl, rfl, rfl, .head _⟩
  have again : Reachable self 1 ⟨failedAgain, 0⟩ := .step firstStep (.fresh gate rfl (.finished ready _))
  have gateAgain : FreshRetryGate failedAgain := ⟨rfl, rfl, rfl, Nat.zero_lt_succ _⟩
  exact ⟨_, .step again (.denied gateAgain rfl), rfl, rfl⟩

-- With two children, the first acknowledgement leaves a nonempty wait; the
-- second both removes that child and creates the replacement. Fresh Resume
-- takes this route even with *zero* permitted Restarts.
theorem twoChildrenThenFreshResume (self left right : Ref) (distinct : left ≠ right) (cause : CauseId) :
    ∃ wait one live, Reachable self 0 wait ∧ wait.cell.pendingTermination = [left, right] ∧
      NextStep wait (.childStopped left) one ∧ one.cell.pendingTermination = [right] ∧
      NextStep one (.childStopped right) live ∧ Reachable self 0 live ∧
      Healthy live.cell ∧ live.remainingRestarts = 0 := by
  let attempt : Attempt := ⟨.preStartInterrupted cause, [left, right], by simp [distinct]⟩
  let failed := attemptCreate (newCell self) attempt
  let wait := (beginFreshRetry failed .resume).cell
  let one := childTerminated wait left
  let empty := childTerminated one right
  let live := attemptCreate (finishCreateState empty) ⟨.started, [], .nil⟩
  have bad : Reachable self 0 ⟨failed, 0⟩ := .step .start (.create (newCellIsCreating self) attempt)
  have gate : FreshRetryGate failed := ⟨rfl, rfl, rfl, Nat.zero_lt_succ _⟩
  have w : Reachable self 0 ⟨wait, 0⟩ :=
    .step bad (.fresh gate (d := .resume) rfl (.waiting (List.cons_ne_nil _ _)))
  have remaining : one.pendingTermination = [right] := by
    change [left, right].erase left = [right]
    exact List.erase_cons_head _ _
  have next : NextStep ⟨wait, 0⟩ (.childStopped left) ⟨one, 0⟩ :=
    .retryChild rfl (.head _) (.waiting (by rw [remaining]; exact List.cons_ne_nil _ _))
  have ready : ReadyToFinishCreate empty :=
    ⟨rfl, by change one.pendingTermination.erase right = []; rw [remaining, List.erase_cons_head], rfl, rfl, .head _⟩
  have last : NextStep ⟨one, 0⟩ (.childStopped right) ⟨live, 0⟩ :=
    .retryChild rfl (by rw [remaining]; exact .head _) (.finished ready _)
  exact ⟨_, _, _, w, rfl, next, remaining, last, .step (.step w next) last,
    successfulQuiescentRetryIsHealthy empty ready rfl rfl, rfl⟩

-- The first replacement installs generation 1 but its postRestart fails. The
-- next admitted Restart skips that generation's preRestart. After generation 2
-- commits, a further ordinary failure and permitted Restart invoke its hook.
-- Each Restart consumes exactly one permission; none is assumed implicitly.
theorem failedLiveReplacementThenRecovery (self : Ref) (cause extra : Nat) :
    ∃ first failed recovered later final,
      Reachable self (extra + 3) first ∧
      NextStep first (.liveRestart .postRestartFailed (some 0)) failed ∧
      failed.cell.currentInstance = some 1 ∧ failed.cell.failure = .fatal ∧
      NextStep failed (.liveRestart .started none) recovered ∧
      Reachable self (extra + 3) recovered ∧ Healthy recovered.cell ∧
      NextStep recovered .userFailure later ∧
      NextStep later (.liveRestart .started (some 2)) final ∧
      Reachable self (extra + 3) final ∧ final.remainingRestarts = extra := by
  let started := attemptCreate (newCell self) ⟨.started, [], .nil⟩
  let first := failUserMessage started cause
  let failed := attemptReplacement first .postRestartFailed cause
  let recovered := attemptReplacement failed .started cause
  let later := failUserMessage recovered cause
  have running : Reachable self (extra + 3) ⟨started, extra + 3⟩ :=
    .step .start (.create (newCellIsCreating self) _)
  have reported : Reachable self (extra + 3) ⟨first, extra + 3⟩ :=
    .step running (.userFailure ⟨rfl, rfl, rfl, rfl, rfl⟩ cause)
  have miss : NextStep ⟨first, extra + 3⟩ (.liveRestart .postRestartFailed (some 0)) ⟨failed, extra + 2⟩ :=
    .liveRestart ⟨.inl ⟨rfl, rfl⟩, rfl, rfl, .head _⟩ rfl _ cause
  have hit : NextStep ⟨failed, extra + 2⟩ (.liveRestart .started none) ⟨recovered, extra + 1⟩ :=
    .liveRestart ⟨.inr ⟨rfl, rfl⟩, rfl, rfl, .head _⟩ rfl _ cause
  have healthy : Healthy recovered := ⟨rfl, rfl, rfl, rfl, rfl⟩
  have live := Reachable.step (.step reported miss) hit
  have ordinary : NextStep ⟨recovered, extra + 1⟩ .userFailure ⟨later, extra + 1⟩ :=
    .userFailure healthy cause
  have last : NextStep ⟨later, extra + 1⟩ (.liveRestart .started (some 2)) ⟨_, extra⟩ :=
    .liveRestart ⟨.inl ⟨rfl, rfl⟩, rfl, rfl, .head _⟩ rfl .started cause
  exact ⟨_, _, _, _, _, reported, miss, rfl, rfl, hit, live, healthy, ordinary, last,
    .step (.step live ordinary) last, rfl⟩

end Pekko.Actor.FaultHandling
