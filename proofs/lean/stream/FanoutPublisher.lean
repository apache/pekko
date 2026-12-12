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
A local model of the fanout publisher bridge. Each Reader represents one
subscription, with an initial onSubscribe attempt at ordinal 1. Ordinals
record attempts, not wall-clock times. Reports do not count as signals.

A zero request represents any invalid demand. The abstract terminal event
is issued only when the caller chooses to end a reader; finish and finalDrain
separate ordinary completion from immediate errors. Gate models the logical
cut of registration, not the separate interleavings in FanoutIngress.tla.
-/
namespace FanoutPublisher

inductive End where
  | done | upstream | wrapped | duplicate | invalid | normal | abrupt
  deriving DecidableEq

inductive Event where
  | request (k : Nat) | dispatch (fault : Bool)
  | terminal (why : End) (fault : Bool) | cancel
  deriving DecidableEq

structure Reader where
  active : Bool
  pending : Nat
  credit : Nat := 0
  subscribeOrdinal : Nat := 1
  sent : Nat := 0
  endOrdinal : Nat := 0
  reason : Option End := none
  reports : Nat := 0
  deriving DecidableEq

def start (pending : Nat) (fault : Bool) : Reader :=
  if fault then {active := false, pending := 0, reports := 1}
  else {active := true, pending := pending}

def release (s : Reader) : Reader := {s with active := false, pending := 0}
def report (s : Reader) (fault : Bool) : Reader :=
  {s with reports := s.reports + (if fault then 1 else 0)}

-- Long.MaxValue bounds the credit a reader can hold.
def cap : Nat := 9223372036854775807
def step (s : Reader) (e : Event) : Reader :=
  if s.active then
    match e with
    | .cancel => release s
    | .request 0 => release {s with reason := some .invalid, endOrdinal := s.sent + 2}
    | .request (k + 1) => {s with credit := min cap (s.credit + k + 1)}
    | .dispatch fault =>
        if s.pending = 0 ∨ s.credit = 0 then s else
        let next := {s with sent := s.sent + 1, pending := s.pending - 1, credit := s.credit - 1}
        if fault then report (release next) true else next
    | .terminal why fault =>
        report (release {s with reason := some why, endOrdinal := s.sent + 2}) fault
  else s

def run (s : Reader) (es : List Event) : Reader := es.foldl step s

theorem stopped_stays_stopped (s : Reader) (h : s.active = false) (events : List Event) :
    run s events = s := by
  induction events with
  | nil => rfl
  | cons e rest ih =>
    have stop : step s e = s := by simp [step, h]
    change run (step s e) rest = s
    rwa [stop]

theorem failed_start_remains_removed (n : Nat) (es : List Event) :
    let r := run (start n true) es
    r.active = false ∧ r.pending = 0 ∧ r.reports = 1 ∧ r.endOrdinal = 0 := by
  rw [stopped_stays_stopped _ rfl]
  exact ⟨rfl, rfl, rfl, rfl⟩

theorem zero_credit_no_attempt (s : Reader) (h : s.credit = 0) (fault : Bool) :
    step s (.dispatch fault) = s := by simp [step, h]

theorem credit_saturates (s : Reader) (h : s.active = true) (k : Nat) :
    (step s (.request (k + 1))).credit ≤ cap ∧
    (step s (.request (k + 1))).credit ≤ s.credit + k + 1 := by
  simp [step, h]
  omega

theorem one_attempt_one_credit (s : Reader) (ha : s.active = true)
    (hp : 0 < s.pending) (hc : 0 < s.credit) (fault : Bool) :
    let r := step s (.dispatch fault)
    r.sent = s.sent + 1 ∧ r.credit + 1 = s.credit := by
  cases fault <;> simp [step, ha, Nat.ne_of_gt hp, Nat.ne_of_gt hc, release, report] <;> omega

theorem lost_reader_not_completed (s : Reader) (ha : s.active = true) (hp : 0 < s.pending)
    (hc : 0 < s.credit) (he : s.endOrdinal = 0) (es : List Event) :
    let r := run (step s (.dispatch true)) es
    r.endOrdinal = 0 ∧ r.reports = s.reports + 1 ∧ r.active = false ∧ r.pending = 0 := by
  have stop : (step s (.dispatch true)).active = false := by
    simp [step, ha, Nat.ne_of_gt hp, Nat.ne_of_gt hc, release, report]
  rw [stopped_stays_stopped _ stop]
  simp [step, ha, Nat.ne_of_gt hp, Nat.ne_of_gt hc, release, report, he]

theorem ordered_terminal (s : Reader) (ha : s.active = true)
    (hs : s.subscribeOrdinal = 1) (why : End) (fault : Bool) (es : List Event) :
    let r := run (step s (.terminal why fault)) es
    r.subscribeOrdinal < r.endOrdinal ∧ r.reason = some why ∧
    r.pending = 0 ∧ r.reports = s.reports + (if fault then 1 else 0) := by
  have stop : (step s (.terminal why fault)).active = false := by
    simp [step, ha, release, report]
  rw [stopped_stays_stopped _ stop]
  simp [step, ha, release, report, hs]

theorem duplicate_retires_current (s : Reader) (ha : s.active = true) (es : List Event) :
    let r := run (step s (.terminal .duplicate false)) es
    r.active = false ∧ r.reason = some .duplicate ∧ r.subscribeOrdinal = s.subscribeOrdinal := by
  have h : (step s (.terminal .duplicate false)).active = false := by simp [step, ha, report, release]
  rw [stopped_stays_stopped _ h]
  simp [step, ha, release, report]

theorem late_subscriber_order (why : End) (fault : Bool) :
    let r := step (start 0 false) (.terminal why fault)
    r.subscribeOrdinal = 1 ∧ r.endOrdinal = 2 ∧ r.reason = some why :=
  ⟨rfl, rfl, rfl⟩

-- An ordinary upstream error is unchanged. The boundary classifies a protocol cause once.
def failCause (protocol : Bool) : End := if protocol then .wrapped else .upstream
theorem safe_cause (protocol : Bool) :
    (failCause protocol = .wrapped ↔ protocol = true) ∧
    (failCause protocol = .upstream ↔ protocol = false) := by cases protocol <;> decide

-- At the bridge entry a reader with buffered values is not part of immediate completion.
def finish (r : Reader) : Reader :=
  if r.pending = 0 then step r (.terminal .done false) else r

theorem completion_retains_unread (s : Reader) (h : 0 < s.pending) : finish s = s := by
  simp [finish, Nat.ne_of_gt h]

def finalDrain (n : Nat) : Reader :=
  let slow : Reader := {active := true, pending := 1, credit := 1, sent := n}
  finish (step slow (.dispatch false))

theorem drain_before_end (n : Nat) :
    let r := finalDrain n
    r.sent = n + 1 ∧ r.endOrdinal = n + 3 ∧ r.reason = some .done ∧ r.pending = 0 :=
  ⟨rfl, rfl, rfl, rfl⟩

-- Close is an atomic projection for the *stage owner*; FanoutIngress.tla splits publication,
-- swap and callback release into distinct interleavable steps.
structure Gate where
  first : Option End := none
  pendingRev : List Nat
  detached : List Nat := []
  callback : Bool := true
  slots : Nat
  closes : Nat := 0
  deriving DecidableEq

def close (s : Gate) (why : End) : Gate :=
  match s.first with
  | some _ => s
  | none => {s with first := some why, pendingRev := [], detached := s.pendingRev.reverse,
                    slots := 0, callback := false, closes := s.closes + 1}

theorem once (s : Gate) (h : s.first = none) (why : End) (others : List End) :
    let r := others.foldl close (close s why)
    r.closes = s.closes + 1 ∧ r.first = some why ∧ r.pendingRev = [] ∧
    r.callback = false ∧ r.slots = 0 ∧ r.detached = s.pendingRev.reverse := by
  have stable : ∀ es : List End, es.foldl close (close s why) = close s why := by
    intro es
    induction es with
    | nil => rfl
    | cons alt rest ih =>
        have same : close (close s why) alt = close s why := by simp [close, h]
        rw [List.foldl_cons, same, ih]
  rw [stable]
  simp [close, h]

-- A newcomer either extends the pending reversed list before the cut, or
-- is handled directly after the cut, never both. Detached IDs are ghost observations.
def enqueue (s : Gate) (b : Nat) : Gate × Option End :=
  match s.first with
  | some e => (s, some e)
  | none => ({s with pendingRev := b :: s.pendingRev}, none)

theorem fifo_before_cut (s : Gate) (h : s.first = none) (why : End) (b : Nat) :
    (enqueue s b).2 = none ∧
    (close (enqueue s b).1 why).detached = s.pendingRev.reverse ++ [b] := by
  simp [enqueue, h, close]

theorem late_after_cut (s : Gate) (h : s.first = none) (why : End) (b : Nat) :
    enqueue (close s why) b = (close s why, some why) := by
  simp [close, h, enqueue]

-- Two reader steps share no mutable state in this projection.
theorem untouched_peer (bad good : Reader) (h : good.active = true)
    (hp : 0 < good.pending) (hc : 0 < good.credit) (fault : Bool) :
    let pair := (step bad (.dispatch fault), step good (.dispatch false))
    pair.2.sent = good.sent + 1 ∧ pair.2.reports = good.reports ∧ pair.2.active = true := by
  simp [step, h, Nat.ne_of_gt hp, Nat.ne_of_gt hc]

def afterLastReader (wasDraining : Bool) : End := if wasDraining then .normal else .done

theorem known_late_distinction (n : Nat) :
    (finalDrain n).reason = some .done ∧
    (close {pendingRev := [], slots := 0} (afterLastReader true)).first = some .normal ∧
    (close {pendingRev := [], slots := 0} (afterLastReader false)).first = some .done :=
  ⟨rfl, rfl, rfl⟩

-- Signed Long arithmetic is modeled by one subtraction of 2^64, valid on
-- nonnegative initial demand and one strictly positive, representable request.
def signedSum (a b : Nat) : Int :=
  if a + b ≤ cap then (a : Int) + b else (a : Int) + b - 18446744073709551616

def guardedSum (a b : Nat) : Nat :=
  if signedSum a b < 0 then cap else (signedSum a b).toNat

theorem signed_saturation (a b : Nat) (h₁ : a ≤ cap) (h₂ : b ≤ cap) (h₃ : b > 0) :
    guardedSum a b = min cap (a + b) := by
  unfold guardedSum signedSum
  unfold cap at *
  split <;> split <;> omega

-- The guarded callback outcome is local; traversing the whole subscription
-- list, not just the prefix before that outcome, is part of the algorithm.
def notifyAll (why : End) : List (Reader × Bool) → List Reader
  | [] => []
  | (r, fault) :: rest => step r (.terminal why fault) :: notifyAll why rest

theorem complete_all_lengths (why : End) (xs : List (Reader × Bool)) :
    (notifyAll why xs).length = xs.length := by
  induction xs with
  | nil => rfl
  | cons x xs ih => rcases x with ⟨r, b⟩; simp [notifyAll, ih]

theorem terminal_fault_preserves_suffix (why : End) (beforeList rest : List (Reader × Bool)) (r : Reader) :
    (notifyAll why (beforeList ++ ((r, true) :: rest))).drop (beforeList.length + 1) = notifyAll why rest := by
  induction beforeList with
  | nil => rfl
  | cons x xs ih => rcases x with ⟨u, b⟩; simp [notifyAll, ih]

-- No extra upstream credit is issued for the current push after all survivors
-- have debited that ordinal, even if the first reader retired during dispatch.
def requestGap (largest free pending : Nat) := min largest free - pending

theorem last_ordinal_no_repull (free pending : Nat) :
    requestGap (1 - 1) free pending = 0 := by simp [requestGap]

theorem covered_demand_no_repull (remaining free pending : Nat) (h : remaining ≤ pending) :
    requestGap remaining free pending = 0 := by unfold requestGap; omega

theorem early_scan_distinguishes :
    requestGap 1 1 0 = 1 ∧ requestGap (1 - 1) 1 0 = 0 := ⟨rfl, rfl⟩

-- The bridge has one outstanding counter. Under the ring capacity precondition,
-- increasing to the larger of prior credit and the target is equivalent to adding
-- a positive request gap. A cancellation does not revoke previously granted units.
def committed (old demand free : Nat) := max old (min demand free)

theorem fold_counter (old demand free : Nat) :
    old + requestGap demand free old = committed old demand free := by
  unfold committed requestGap
  omega

theorem capacity (old demand free : Nat) (h : old ≤ free) :
    old ≤ committed old demand free ∧ committed old demand free ≤ free := by
  unfold committed
  omega

theorem survivor_lost_all_demand (old free : Nat) :
    committed old 0 free = old := by simp [committed]

theorem next_push_fits (old demand free freed : Nat)
    (h : old ≤ free) (pos : 0 < committed old demand free) :
    free > 0 ∧ committed old demand free - 1 ≤ free - 1 + freed := by
  have limit := (capacity old demand free h).2
  omega

theorem exhausted_and_empty (demand free : Nat) :
    committed 0 demand free = 0 ↔ demand = 0 ∨ free = 0 := by
  unfold committed
  omega

end FanoutPublisher
