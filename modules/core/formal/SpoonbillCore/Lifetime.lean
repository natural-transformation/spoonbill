import SpoonbillCore.FileSelection
import SpoonbillCore.Acquisition
import SpoonbillCore.Commitment
import SpoonbillCore.Connection

/-!
# Safety at the handoffs

These corollaries compose the per-owner models. They state the premises
at each boundary explicitly. A writer may consume only a published result.
A successful pull returns a piece or EOF, a failed pull supplies neither.
Only a connection close sweeps all slots. No timing assumption about the
HTTP implementation, other requests or the order of callbacks is needed.
-/

namespace SpoonbillCore.Lifetime

/-- A host may wait for a predecessor (even a strict reply), apply
    backpressure, see an input FIN or start draining during this history.
    None of these is a claim or a disconnect on the queued offer. -/
theorem offer_survives (events : List (Connection.Phase × Connection.Event))
    (quiet : ∀ event ∈ events, event.2 ≠ .disconnect ∧ event.2 ≠ .claim) :
    events.foldl (fun s input => (Connection.step input.1 s input.2).1)
        Connection.Slot.offered = .offered ∧
    Connection.countCommands .offered events = 0 := by
  induction events with
  | nil => exact ⟨rfl, rfl⟩
  | cons pair tail ih =>
    obtain ⟨p, e⟩ := pair
    have rest := ih (fun event h => quiet event (List.mem_cons_of_mem _ h))
    have current := quiet (p, e) (by simp)
    cases e <;> simp [Connection.countCommands, Connection.step] at current rest ⊢ <;> exact rest

/-- Closing a connection creates precisely one unclaimed cleanup obligation
    per outstanding offer, preserving the other slots even in a mixed pipeline. -/
theorem close_sweep (slots : List Connection.Slot) :
    ((slots.map (fun s => (Connection.step .closed s .disconnect).2)).count .release =
      slots.count .offered) ∧
    ((slots.map (fun s => (Connection.step .closed s .disconnect).1)).count .done =
      slots.count .done) := by
  induction slots with
  | nil => exact ⟨rfl, rfl⟩
  | cons s tail ih =>
    simp only [List.map_cons, List.count_cons, ih.1, ih.2]
    cases s <;> constructor <;> rfl

variable {R S E : Type}

/-- If an unclaimed recipe is released by disconnect or by a late offer,
    cancel it before any pull. No later schedule can start its factory. -/
theorem unclaimed (p : Connection.Phase) (slot : Connection.Slot) (event : Connection.Event)
    (release : (Connection.step p slot event).2 = .release)
    (make : R) (rest : List (Acquisition.Event S E)) :
    (Connection.step p slot event).1 = .releasing ∧
    Acquisition.counts (.idle make) (.cancel :: rest) = (0, 0) := by
  constructor
  · rcases (Connection.release_iff p slot event).mp release with
      ⟨rfl, rfl⟩ | ⟨rfl, rfl, rfl⟩ <;> rfl
  · change Acquisition.counts (.closed none : Acquisition.State R S E) rest = _
    induction rest with
    | nil => rfl
    | cons e tail ih => cases e <;> exact ih

/-- An application stop that won before publication cannot furnish the
    successful EOF needed by either HTTP writer. This includes late reads
    ending because a descriptor was closed during a blocking operation. -/
theorem stop_blocks_publication (s : Acquisition.State R S E)
    (rest : List (Acquisition.Event S E)) :
    let stopped := Acquisition.run (Acquisition.step s .cancel).1 rest
    (Acquisition.step stopped .readFinished).2 ≠ .deliver := by
  have blocked := (Acquisition.after_cancel s rest).2
  simp [blocked]

/-- At the final handoff of a positive sized file the only successful
    result is source EOF and exactly the retained size, even if the current
    path has a different size. -/
theorem snapshot_commit {d : FileSelection.Download} {n sent held : Nat}
    (exact : FileSelection.length d = some n) (now : List UInt8)
    {p : Commitment.Position} {input : Option Nat}
    (history : Commitment.Pending n p sent held)
    (completed : Commitment.fixed p input = .complete) :
    input = none ∧ sent + held = (FileSelection.body now d).length := by
  obtain ⟨eof, size⟩ := Commitment.completion_is_exact history completed
  exact ⟨eof, size.trans (FileSelection.exact_is_stable d n exact [] now).2.symm⟩

end SpoonbillCore.Lifetime
