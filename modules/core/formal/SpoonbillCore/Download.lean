/-!
# Download release between the page and the HTTP writer

The registry orders claim, EOF and both kinds of stop. A page may need
the writer to close the transport before cleanup can finish. It dispatches
cleanup and never joins it. The writer either owns that cleanup or joins
the existing receipt. Only the release owner can complete the receipt.
-/
namespace SpoonbillCore.Download

inductive State (Source Receipt : Type) where
  | available (source : Source)
  | serving (source : Source)
  | exhausted
  | canceled (completion : Receipt)

inductive Event (Receipt : Type) where
  | claim
  | eof
  | stop (completion : Receipt)
  | cancel (completion : Receipt)

inductive Command (Source Receipt : Type) where
  | claimed
  | retire
  | dispatch (source : Source)
  | release (source : Source)
  | join (completion : Receipt)
  | ignore

variable {S R : Type}

def step (s : State S R) (event : Event R) : State S R × Command S R :=
  match s, event with
  | .available source, .claim => (.serving source, .claimed)
  | .serving _, .eof => (.exhausted, .retire)
  | .available source, .stop r | .serving source, .stop r => (.canceled r, .dispatch source)
  | .available source, .cancel r | .serving source, .cancel r => (.canceled r, .release source)
  | .canceled r, .cancel _ => (s, .join r)
  | _, _ => (s, .ignore)

def releases (s : State S R) : List (Event R) → Nat
  | [] => 0
  | event :: tail =>
    let (next, command) := step s event
    match command with
    | .dispatch _ | .release _ => releases next tail + 1
    | _ => releases next tail

private def held : State S R → Nat
  | .available _ | .serving _ => 1
  | .exhausted | .canceled _ => 0

/-- Neither a second writer nor a repeated page close can release again. -/
theorem single_release (s : State S R) (events : List (Event R)) :
    releases s events ≤ held s := by
  induction events generalizing s with
  | nil => exact Nat.zero_le _
  | cons event tail ih =>
    specialize ih (step s event).1
    cases s <;> cases event <;> simp [step, releases, held] at * <;> omega

/-- After either owner takes the source, a later writer always joins the
    first receipt, even with other events between the two requests. -/
theorem writer_waits (source : S) (first next : R) (events : List (Event R)) :
    step (.serving source) (.cancel first) = (.canceled first, .release source) ∧
    step (.serving source) (.stop first) = (.canceled first, .dispatch source) ∧
    step (events.foldl (fun s e => (step s e).1) (.canceled first : State S R)) (.cancel next)
      = (.canceled first, .join first) := by
  refine ⟨rfl, rfl, ?_⟩
  induction events with
  | nil => rfl
  | cons event tail ih => cases event <;> exact ih

theorem page_never_waits (s : State S R) (r : R) :
    (step s (.stop r)).2 = .ignore ∨
      ∃ source, step s (.stop r) = (.canceled r, .dispatch source) := by
  cases s <;> simp [step]

theorem eof_owns_end (source : S) (events : List (Event R)) :
    step (.serving source : State S R) .eof = (.exhausted, .retire) ∧
    releases (.exhausted : State S R) events = 0 := by
  exact ⟨rfl, Nat.eq_zero_of_le_zero (single_release .exhausted events)⟩

/-! The handoff belongs to one interruptible request. The page registers
    the stop action during the GET claim. The writer either receives that
    exact stream, or the abandoned claim must be withdrawn. -/

inductive Handoff (Offer : Type) where
  | ready
  | held (offer : Offer)
  | done

inductive Request (Offer : Type) where
  | register (offer : Offer)
  | finish (sameBody : Bool)

inductive Decision (Offer : Type) where
  | accept
  | transfer
  | stop (offer : Offer)
  | ignore

variable {A : Type}

def handoff (s : Handoff A) (request : Request A) : Handoff A × Decision A :=
  match s, request with
  | .ready, .register offer => (.held offer, .accept)
  | .held _, .finish true => (.done, .transfer)
  | .held offer, .finish false => (.done, .stop offer)
  | _, .finish _ => (.done, .ignore)
  | _, .register _ => (s, .ignore)

/-- A different body or failed request returns the claimed stop action. -/
theorem withdraw_claim (offer : A) :
    handoff .ready (.register offer) = (.held offer, .accept) ∧
    handoff (.held offer) (.finish false) = (.done, .stop offer) := ⟨rfl, rfl⟩

/-- Only the same body can inherit the obligation. -/
theorem publish_claim (s : Handoff A) (request : Request A) :
    (handoff s request).2 = .transfer ↔ (∃ offer, s = .held offer) ∧ request = .finish true := by
  cases request with
  | register _ => cases s <;> simp [handoff]
  | finish same => cases s <;> cases same <;> simp [handoff]

def decisions (s : Handoff A) : List (Request A) → Nat
  | [] => 0
  | event :: tail =>
    let (next, command) := handoff s event
    match command with
    | .transfer | .stop _ => decisions next tail + 1
    | _ => decisions next tail

/-- The same request cannot both publish and withdraw, even if a cleanup
    is retried or a late registration sees an already ended request. -/
theorem handoff_exclusive (s : Handoff A) (events : List (Request A)) :
    decisions s events ≤ (match s with | .done => 0 | _ => 1) := by
  induction events generalizing s with
  | nil => exact Nat.zero_le _
  | cons event tail ih =>
    specialize ih (handoff s event).1
    cases event with
    | register _ => cases s <;> exact ih
    | finish same => cases s <;> cases same <;> simp [handoff, decisions] at * <;> omega

private def handoffLabel : Handoff String → String
  | .ready => "ready"
  | .held offer => "held " ++ offer
  | .done => "done"

private def decisionLabel : Decision String → String
  | .accept => "accept"
  | .transfer => "transfer"
  | .stop offer => "stop " ++ offer
  | .ignore => "ignore"

private def stateLabel : State String String → String
  | .available source => "available " ++ source
  | .serving source => "serving " ++ source
  | .exhausted => "exhausted"
  | .canceled r => "canceled " ++ r

private def commandLabel : Command String String → String
  | .claimed => "claimed"
  | .retire => "retire"
  | .dispatch source => "dispatch " ++ source
  | .release source => "release " ++ source
  | .join r => "join " ++ r
  | .ignore => "ignore"

def rows : Array String := Id.run do
  let states : List (State String String) :=
    [.available "file", .serving "file", .exhausted, .canceled "first"]
  let events : List (String × Event String) :=
    [("claim", .claim), ("eof", .eof), ("stop", .stop "next"), ("cancel", .cancel "next")]
  let mut result := #[]
  for state in states do
    for (name, event) in events do
      let (next, command) := step state event
      result := result.push (String.intercalate "\t"
        [stateLabel state, name, stateLabel next, commandLabel command])
  let claims : List (Handoff String) := [.ready, .held "original", .done]
  let replies : List (String × Request String) :=
    [("register", .register "next"), ("same", .finish true), ("abandoned", .finish false)]
  for state in claims do
    for (name, request) in replies do
      let (next, command) := handoff state request
      result := result.push (String.intercalate "\t"
        [handoffLabel state, name, handoffLabel next, decisionLabel command])
  return result

end SpoonbillCore.Download
