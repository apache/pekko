/-
Licensed to the Apache Software Foundation (ASF) under one or more
contributor license agreements. See the NOTICE file distributed with
this work for additional information regarding copyright ownership.
The ASF licenses this file to You under the Apache License, Version 2.0
(the "License"); you may not use this file except in compliance with
the License. You may obtain a copy of the License at

   http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
-/

/-
Run: lean SinkTermination.lean (Lean 4.20.0, no extra packages).

One TerminationTracker in WatchedSink.scala, with any positive number of
interpreter-confined reporters. Nested watches have separate tracker states.
A reporter supplies its first local failure after GraphInterpreter.finalizeStage
has attempted both hooks. We model the order in which reports take the monitor,
NOT wall-clock failure order. Publication happens after leaving the monitor.

See SinkWatchTerminationSpec (Sink.cancelled, cleanup failures, lazySink) and
GraphInterpreterSpec (nested reporters and callbacks outside the monitor).
The two-stage interleavings are in proofs/experiments/stream/SinkTermination.tla.
This is a safety model, not a proof of Scala equivalence or scheduler progress.
-/

set_option warningAsError true
namespace SinkTermination

-- Natural numbers stand for distinct Throwable identities. A cancellation
-- marker is benign only as cancellation. A thrown marker is an actual error.
abbrev Cause := Option Nat

inductive Stop where
  | complete
  | cancel (failure : Cause)
  | fail (cause : Nat)

def terminal : Stop → Cause
  | .complete => none
  | .cancel cause => cause
  | .fail cause => some cause

-- Receipt alone is not terminal: use the handler's own decision. Keep the
-- first failure, even if postStop and afterPostStop both throw.
def outcome (decision : Stop) (post cleanup : Cause) : Cause :=
  ((terminal decision).or post).or cleanup

theorem failureWins (e : Nat) (post cleanup : Cause) :
    outcome (.fail e) post cleanup = some e := rfl

theorem cleanupAfterCancellation (post cleanup : Cause) :
    outcome (.cancel none) post cleanup = post.or cleanup := rfl

theorem hookOrder (p c : Nat) :
    outcome .complete (some p) (some c) = some p ∧
    outcome .complete none (some c) = some c := ⟨rfl, rfl⟩

structure Tracker where
  -- Ghost state: reporters not yet accepted under the monitor (including
  -- in-flight calls after clearing the field), and accepted reports in order.
  -- Neither list is stored in production.
  pending : List Nat
  reports : List Cause := []
  remaining : Nat
  winner : Cause := none
  published : Bool := false

def start (n : Nat) : Tracker :=
  { pending := List.range (n + 1), remaining := n + 1 }

-- Taking and clearing the reporter's tracker before it invokes callbacks
-- admits at most one synchronized decrement. Repeated reports are no-ops.
def report (s : Tracker) (i : Nat) (cause : Cause) : Tracker :=
  if i ∈ s.pending then
    { s with pending := s.pending.erase i, reports := s.reports ++ [cause],
             remaining := s.remaining - 1, winner := s.winner.or cause }
  else s

-- remaining = 0 reserves a result; completing the Promise is a separate step.
def publish (s : Tracker) : Tracker :=
  if s.remaining = 0 then { s with published := true } else s

def Safe (n : Nat) (s : Tracker) : Prop :=
  s.pending.Nodup ∧ s.remaining = s.pending.length ∧
  s.remaining + s.reports.length = n + 1 ∧
  s.winner = s.reports.findSome? id ∧ (s.published = true → s.pending = [])

theorem once (s : Tracker) (i : Nat) (a b : Cause) (h : s.pending.Nodup) :
    report (report s i a) i b = report s i a := by
  by_cases mem : i ∈ s.pending
  · simp [report, mem, h.not_mem_erase (a := i)]
  · simp [report, mem]

private theorem appendCause (xs : List Cause) (c : Cause) :
    (xs ++ [c]).findSome? id = (xs.findSome? id).or c := by
  induction xs with
  | nil => cases c <;> rfl
  | cons a xs ih => cases a with
    | none => exact ih
    | some => rfl

theorem reportSafe {n : Nat} {s : Tracker} (h : Safe n s) (i : Nat) (c : Cause) :
    Safe n (report s i c) := by
  unfold report
  split
  · rename_i mem
    obtain ⟨unique, count, total, winner, published⟩ := h
    have nonempty : s.pending ≠ [] := by intro e; simp [e] at mem
    have pos : 0 < s.pending.length := by
      cases he : s.pending with
      | nil => exact False.elim (nonempty he)
      | cons => simp
    simp only [Safe, List.length_erase_of_mem mem,
      List.length_append, List.length_cons, List.length_nil, appendCause]
    exact ⟨unique.erase i, by omega, by omega, by rw [winner], fun pub => False.elim (nonempty (published pub))⟩
  · exact h

inductive Reachable (n : Nat) : Tracker → Prop where
  | startHere : Reachable n (start n)
  | stopped {s : Tracker} (h : Reachable n s) (i : Nat) (c : Cause) : Reachable n (report s i c)
  | published {s : Tracker} (h : Reachable n s) : Reachable n (publish s)

-- Any finite interleaving, including duplicate reports: no early publication,
-- one decrement per reporter and the first failing report wins.
theorem invariant {n : Nat} {s : Tracker} (h : Reachable n s) : Safe n s := by
  induction h with
  | startHere => simp [Safe, start, List.nodup_range]
  | stopped _ i c ih => exact reportSafe ih i c
  | @published s _ ih =>
    unfold publish
    split
    · rename_i done
      obtain ⟨unique, count, total, winner, _⟩ := ih
      exact ⟨unique, count, total, winner, fun _ => List.length_eq_zero_iff.mp (count.symm.trans done)⟩
    · exact ih

theorem decisionWinsBeforeSender (sender handler : Nat) :
    let first := report (start 1) 1 (outcome (.fail handler) none none)
    let last := report first 0 (outcome (.cancel (some sender)) none none)
    first.published = false ∧ last.published = false ∧
      (publish last).published = true ∧ (publish last).winner = some handler := by
  exact ⟨rfl, rfl, rfl, rfl⟩

-- Project the flattened traversal to its atomic modules. WatchedSink replaces
-- CancelSink with one GraphStage, even under Sink.combine. A foreign module
-- rejects the entire traversal before materialization. Island tags, port
-- wiring and the materialized-value stack are exercised by the DSL tests.
inductive Atom where
  | stage | cancelled | foreign
  deriving DecidableEq

def registrations : List Atom → Option Nat
  | [] => some 0
  | .foreign :: _ => none
  | .stage :: xs | .cancelled :: xs => (registrations xs).map Nat.succ

-- Relate the registration pass to the independent length of the input,
-- not to the number of elements or the number of non-cancelling branches.
theorem registrationCount (xs : List Atom) :
    registrations xs = if .foreign ∈ xs then none else some xs.length := by
  induction xs with
  | nil => rfl
  | cons x xs ih =>
    cases x <;> simp [registrations, ih] <;> split <;> rfl

-- A sink must have at least one reporter. Start the existing monitor model
-- from the accepted count; its invariant now applies to the original graph.
theorem acceptedInvariant {xs : List Atom} {n : Nat} {s : Tracker}
    (accepted : registrations xs = some (n + 1)) (h : Reachable n s) :
    .foreign ∉ xs ∧ Safe n s ∧ s.remaining + s.reports.length = xs.length := by
  rw [registrationCount] at accepted
  split at accepted
  · contradiction
  · rename_i supported
    have safe := invariant h
    exact ⟨supported, safe, safe.2.2.1.trans (Option.some.inj accepted).symm⟩

-- Sink.cancelled initiates ordinary cancellation, not a terminal result
-- for the entire sink. In either report order a late postStop failure from
-- the other watched stage still wins. See the gated cleanup test in Scala.
theorem cancelledWithCleanupFailure (e : Nat) :
    let cancel := outcome (.cancel none) none none
    let cleanup := outcome .complete (some e) none
    let d := report (start 1) 0 cancel
    let u := report (start 1) 1 cleanup
    (publish d).published = false ∧ (publish u).published = false ∧
    (publish (report d 1 cleanup)).winner = some e ∧
    (publish (report u 0 cancel)).winner = some e := by
  exact ⟨rfl, rfl, rfl, rfl⟩

end SinkTermination
