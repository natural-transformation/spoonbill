import SpoonbillCore.SensitivePresentation.Decisions

/-!
# Sensitive presentation: invariants

What holds for a presentation after every transition and along every history.
-/

namespace SpoonbillCore.SensitivePresentation

open Deadlines
open Presentation

/-! ## Steps and histories -/

/-- One successful transition of a presentation. -/
inductive Step : Presentation → Presentation → Prop where
  | emitted {presentation result : Presentation} (presented : Option Binding) (now : Option Time) :
      presentation.emitted presented now = .ok result → Step presentation result
  | acknowledge {presentation result : Presentation} (presented : Option Binding) (now : Option Time) :
      presentation.acknowledge presented now = .ok result → Step presentation result
  | clear {presentation result : Presentation} (reason : Option ClearReason) :
      presentation.clear reason = some result → Step presentation result
  | expire {presentation result : Presentation} (now : Option Time) :
      presentation.expire now = .ok result → Step presentation result

/-- What the browser may have received so far: the outcome that a close now would record. -/
def disclosure : Phase → DisclosureOutcome
  | .prepared => .notSent
  | .emitted => .uncertain
  | .browserAcknowledged => .browserProcessed
  | .closed _ outcome => outcome

/-- Closing keeps the metadata and what was disclosed; a closed presentation is unchanged. -/
theorem close_spec (presentation : Presentation) (reason : ClearReason) :
    let result := presentation.close reason
    result.binding = presentation.binding ∧ result.purpose = presentation.purpose ∧
      result.issuedAt = presentation.issuedAt ∧ result.expiresAt = presentation.expiresAt ∧
      disclosure result.phase = disclosure presentation.phase ∧
      ((∃ closedReason outcome, presentation.phase = .closed closedReason outcome ∧ result = presentation) ∨
        ((∀ closedReason outcome, presentation.phase ≠ .closed closedReason outcome) ∧
          result.phase = .closed reason (disclosure presentation.phase))) := by
  obtain ⟨binding, purpose, issuedAt, expiresAt, phase⟩ := presentation
  cases phase <;> simp [close, disclosure]

/--
Every step in one statement. The metadata never changes. The phase is kept,
or moves `Prepared → Emitted`, `Emitted → BrowserAcknowledged`, or to
`Closed` with the outcome that records what was disclosed until then.
-/
theorem Step.kinds {presentation result : Presentation} (step : Step presentation result) :
    result.binding = presentation.binding ∧ result.purpose = presentation.purpose ∧
      result.issuedAt = presentation.issuedAt ∧ result.expiresAt = presentation.expiresAt ∧
      (result.phase = presentation.phase ∨
        (presentation.phase = .prepared ∧ result.phase = .emitted) ∨
        (presentation.phase = .emitted ∧ result.phase = .browserAcknowledged) ∨
        ((∀ reason outcome, presentation.phase ≠ .closed reason outcome) ∧
          ∃ reason, result.phase = .closed reason (disclosure presentation.phase))) := by
  cases step with
  | emitted presented now ok =>
    obtain ⟨_, prepared, rfl⟩ := emitted_ok_iff.mp ok
    exact ⟨rfl, rfl, rfl, rfl, .inr (.inl ⟨prepared, rfl⟩)⟩
  | acknowledge presented now ok =>
    obtain ⟨_, ⟨emitted, rfl⟩ | ⟨_, rfl⟩⟩ := acknowledge_ok_iff.mp ok
    · exact ⟨rfl, rfl, rfl, rfl, .inr (.inr (.inl ⟨emitted, rfl⟩))⟩
    · exact ⟨rfl, rfl, rfl, rfl, .inl rfl⟩
  | clear reason ok =>
    cases reason with
    | none => cases ok
    | some reason =>
      simp [Presentation.clear] at ok
      subst ok
      obtain ⟨binding, purpose, issuedAt, expiresAt, _, moved⟩ := close_spec presentation reason
      refine ⟨binding, purpose, issuedAt, expiresAt, ?_⟩
      rcases moved with ⟨_, _, _, same⟩ | ⟨open_, closed⟩
      · exact .inl (by rw [same])
      · exact .inr (.inr (.inr ⟨open_, reason, closed⟩))
  | expire now ok =>
    obtain ⟨_, rfl⟩ := expire_ok_iff.mp ok
    obtain ⟨binding, purpose, issuedAt, expiresAt, _, moved⟩ := close_spec presentation .expired
    refine ⟨binding, purpose, issuedAt, expiresAt, ?_⟩
    rcases moved with ⟨_, _, _, same⟩ | ⟨open_, closed⟩
    · exact .inl (by rw [same])
    · exact .inr (.inr (.inr ⟨open_, .expired, closed⟩))

/-! ## J1: the metadata never changes, so a presentation stays valid -/

theorem Step.valid {presentation result : Presentation} (valid : presentation.Valid)
    (step : Step presentation result) : result.Valid := by
  obtain ⟨binding, _, issuedAt, expiresAt, _⟩ := step.kinds
  unfold Presentation.Valid at *
  rw [binding, issuedAt, expiresAt]
  exact valid

theorem history_valid {presentation result : Presentation} (valid : presentation.Valid)
    (history : Star Step presentation result) : result.Valid :=
  history.keeps (fun _ _ step valid => step.valid valid) valid

theorem history_identity {presentation result : Presentation} (history : Star Step presentation result) :
    result.binding = presentation.binding ∧ result.purpose = presentation.purpose ∧
      result.issuedAt = presentation.issuedAt ∧ result.expiresAt = presentation.expiresAt := by
  induction history with
  | refl => exact ⟨rfl, rfl, rfl, rfl⟩
  | tail _ last ih =>
    obtain ⟨binding, purpose, issuedAt, expiresAt, _⟩ := last.kinds
    exact ⟨binding.trans ih.1, purpose.trans ih.2.1, issuedAt.trans ih.2.2.1, expiresAt.trans ih.2.2.2⟩

/-- The longest lifetime is five minutes, counted in nanoseconds as the instants are. -/
theorem maximumLifetime_eq : maximumLifetime = 5 * 60 * 1000000000 := by decide

/-- A presentation lives for at most five minutes. -/
theorem lifetime_bounded {presentation : Presentation} (valid : presentation.Valid) :
    presentation.expiresAt - presentation.issuedAt ≤ maximumLifetime :=
  valid.2.2

/-! ## J2: a presentation only moves forward, and `Closed` is final -/

/-- How far a presentation has come. -/
def rank : Phase → Nat
  | .prepared => 0
  | .emitted => 1
  | .browserAcknowledged => 2
  | .closed _ _ => 3

theorem Step.rank_le {presentation result : Presentation} (step : Step presentation result) :
    rank presentation.phase ≤ rank result.phase := by
  obtain ⟨_, _, _, _, moved⟩ := step.kinds
  rcases moved with same | ⟨from_, to⟩ | ⟨from_, to⟩ | ⟨_, _, to⟩
  · rw [same]; exact Nat.le_refl _
  · rw [from_, to]; decide
  · rw [from_, to]; decide
  · rw [to]; cases presentation.phase <;> simp [rank]

/-- A closed presentation stays closed, with the same reason and the same outcome. -/
theorem Step.closed_final {presentation result : Presentation} {reason : ClearReason}
    {outcome : DisclosureOutcome} (step : Step presentation result)
    (closed : presentation.phase = .closed reason outcome) : result.phase = .closed reason outcome := by
  obtain ⟨_, _, _, _, moved⟩ := step.kinds
  rcases moved with same | ⟨from_, _⟩ | ⟨from_, _⟩ | ⟨open_, _⟩
  · rw [same]; exact closed
  · rw [closed] at from_; cases from_
  · rw [closed] at from_; cases from_
  · exact absurd closed (open_ reason outcome)

theorem history_closed_final {presentation result : Presentation} {reason : ClearReason}
    {outcome : DisclosureOutcome} (history : Star Step presentation result)
    (closed : presentation.phase = .closed reason outcome) : result.phase = .closed reason outcome :=
  history.keeps (P := fun presentation => presentation.phase = .closed reason outcome)
    (fun _ _ step phase => step.closed_final phase) closed

/-- Nothing is emitted or acknowledged on a closed presentation. -/
theorem closed_refuses {presentation result : Presentation} {reason : ClearReason}
    {outcome : DisclosureOutcome} (closed : presentation.phase = .closed reason outcome)
    (presented : Option Binding) (now : Option Time) :
    presentation.emitted presented now ≠ .ok result ∧ presentation.acknowledge presented now ≠ .ok result := by
  constructor
  · intro ok
    exact (check_ok_iff.mp (emitted_ok_iff.mp ok).1).2.1 reason outcome closed
  · intro ok
    exact (check_ok_iff.mp (acknowledge_ok_iff.mp ok).1).2.1 reason outcome closed

/-! ## J3: the recorded outcome is exactly what was disclosed -/

/-- The order of disclosure: nothing, then possibly sent, then processed by the browser. -/
def level : DisclosureOutcome → Nat
  | .notSent => 0
  | .uncertain => 1
  | .browserProcessed => 2

/-- Disclosure never goes back: no step lowers what the browser may have received. -/
theorem Step.disclosure_le {presentation result : Presentation} (step : Step presentation result) :
    level (disclosure presentation.phase) ≤ level (disclosure result.phase) := by
  obtain ⟨_, _, _, _, moved⟩ := step.kinds
  rcases moved with same | ⟨from_, to⟩ | ⟨from_, to⟩ | ⟨_, _, to⟩
  · rw [same]; exact Nat.le_refl _
  · rw [from_, to]; decide
  · rw [from_, to]; decide
  · rw [to]; exact Nat.le_refl _

theorem history_disclosure_le {presentation result : Presentation}
    (history : Star Step presentation result) :
    level (disclosure presentation.phase) ≤ level (disclosure result.phase) := by
  induction history with
  | refl => exact Nat.le_refl _
  | tail _ last ih => exact Nat.le_trans ih last.disclosure_le

/-- Clearing and expiring record what was disclosed; they never change it. -/
theorem close_keeps_disclosure (presentation : Presentation) (reason : ClearReason) :
    disclosure (presentation.close reason).phase = disclosure presentation.phase :=
  (close_spec presentation reason).2.2.2.2.1

/-- Only a successful emission moves the disclosure from nothing to possibly sent. -/
theorem emitted_disclosure {presentation result : Presentation} {presented : Option Binding}
    {now : Option Time} (ok : presentation.emitted presented now = .ok result) :
    disclosure presentation.phase = .notSent ∧ disclosure result.phase = .uncertain := by
  obtain ⟨_, prepared, rfl⟩ := emitted_ok_iff.mp ok
  simp [disclosure, prepared]

/--
A presentation that is closed as `NotSent` was never emitted: no emission
succeeded at any earlier point of its history. Clearing cannot undo a
possible disclosure.
-/
theorem not_sent_means_never_emitted {earlier emitted later : Presentation} {reason : ClearReason}
    {presented : Option Binding} {now : Option Time}
    (ok : earlier.emitted presented now = .ok emitted) (history : Star Step emitted later) :
    later.phase ≠ .closed reason .notSent := by
  intro closed
  have sent := (emitted_disclosure ok).2
  have kept := history_disclosure_le history
  rw [sent, closed] at kept
  simp [disclosure, level] at kept

/-- A presentation that the browser acknowledged is never recorded as less than processed. -/
theorem acknowledged_stays_processed {acknowledged later : Presentation}
    (processed : acknowledged.phase = .browserAcknowledged) (history : Star Step acknowledged later) :
    disclosure later.phase = .browserProcessed := by
  have kept := history_disclosure_le history
  rw [processed] at kept
  cases outcome : disclosure later.phase <;> rw [outcome] at kept <;> simp [disclosure, level] at kept

/-! ## J4: nothing is sent outside the window -/

/-- An emission or an acknowledgement succeeds only from the issue time up to, not at, the deadline. -/
theorem sent_inside_window {presentation result : Presentation} {presented : Option Binding}
    {now : Option Time}
    (ok : presentation.emitted presented now = .ok result ∨
      presentation.acknowledge presented now = .ok result) :
    presented = some presentation.binding ∧
      ∃ time, now = some time ∧ presentation.issuedAt ≤ time ∧ time < presentation.expiresAt := by
  have checked : presentation.check presented now = .ok () := by
    rcases ok with ok | ok
    · exact (emitted_ok_iff.mp ok).1
    · exact (acknowledge_ok_iff.mp ok).1
  obtain ⟨same, _, window⟩ := check_ok_iff.mp checked
  exact ⟨same, window⟩

/-- So every emission happens within five minutes of the issue time. -/
theorem sent_within_lifetime {presentation result : Presentation} {presented : Option Binding}
    {time : Int} (valid : presentation.Valid)
    (ok : presentation.emitted presented (some time) = .ok result) :
    time - presentation.issuedAt < maximumLifetime := by
  obtain ⟨_, other, same, _, expires⟩ := sent_inside_window (.inl ok)
  cases same
  have := valid.2.2
  omega

end SpoonbillCore.SensitivePresentation
