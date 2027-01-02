/-!
# First pull acquisition

The recipe, stream and error are opaque identities. One cell moves the
recipe to the unique opener and the source to the unique releaser.
A read completion here includes a failed read and end of input. The
interpreter routes all three through the same publication decision.

These are safety properties for arbitrary event histories. They do not
assume that an operation eventually returns, or give the inner stream
support for parallel reads. The interpreter must submit an opening result
only for the factory it started, and a release result only for the cleanup
it ran. A finalizer can submit a fallback after the real result.
-/

namespace SpoonbillCore.Acquisition

inductive State (Recipe Source Error : Type) where
  | idle (recipe : Recipe)
  | opening
  | stopping
  | opened (source : Source)
  | failed (cause : Error)
  | releasing
  | closed (failure : Option Error)

inductive Event (Source Error : Type) where
  | pull
  | cancel
  | readFinished
  | acquired (source : Source)
  | refused (cause : Error)
  | released (failure : Option Error)

inductive Command (Recipe Source Error : Type) where
  | start (recipe : Recipe)
  | waitForOpen
  | waitForClose
  | read (source : Source)
  | deliver
  | cancelled
  | fail (cause : Error)
  | release (source : Source)
  | reply (failure : Option Error)
  | notify
  | ignore

variable {R S E : Type}

def step (s : State R S E) (e : Event S E) : State R S E × Command R S E :=
  match s, e with
  | .idle make, .pull => (.opening, .start make)
  | .opening, .pull => (s, .waitForOpen)
  | .opened source, .pull => (s, .read source)
  | .failed cause, .pull => (s, .fail cause)
  | _, .pull => (s, .cancelled)
  | .opened _, .readFinished => (s, .deliver)
  | _, .readFinished => (s, .cancelled)
  | .idle _, .cancel | .failed _, .cancel => (.closed none, .reply none)
  | .opening, .cancel => (.stopping, .waitForClose)
  | .stopping, .cancel | .releasing, .cancel => (s, .waitForClose)
  | .opened source, .cancel => (.releasing, .release source)
  | .closed failure, .cancel => (s, .reply failure)
  | .opening, .acquired source => (.opened source, .read source)
  | .stopping, .acquired source => (.releasing, .release source)
  | .opening, .refused cause => (.failed cause, .fail cause)
  | .stopping, .refused cause => (.closed none, .fail cause)
  | .releasing, .released failure => (.closed failure, .notify)
  | _, _ => (s, .ignore)

/-- A factory is requested only by the first pull, with its own recipe. -/
theorem start_iff (s : State R S E) (e : Event S E) (make : R) :
    (step s e).2 = .start make ↔ s = .idle make ∧ e = .pull := by
  cases s <;> cases e <;> simp [step]

/-- Every release request takes precisely the live source or the late arrival. -/
theorem release_iff (s : State R S E) (e : Event S E) (source : S) :
    (step s e).2 = .release source ↔
      (s = .opened source ∧ e = .cancel) ∨ (s = .stopping ∧ e = .acquired source) := by
  cases s <;> cases e <;> simp [step]

/-- An item, an end or a read failure can win only while the source is held. -/
theorem deliver_iff (s : State R S E) (e : Event S E) :
    (step s e).2 = .deliver ↔ (∃ source, s = .opened source) ∧ e = .readFinished := by
  cases s <;> cases e <;> simp [step]

/-- Failure belongs to the original pull, even if cancellation has won.
    A later pull replays the cause only when there was no cancellation. -/
theorem refused (cause : E) :
    step (State.opening : State R S E) (.refused cause) = (.failed cause, .fail cause) ∧
    step (State.failed cause : State R S E) .pull = (.failed cause, .fail cause) ∧
    step (State.stopping : State R S E) (.refused cause) = (.closed none, .fail cause) := by
  exact ⟨rfl, rfl, rfl⟩

/-- Neither a second cancellation nor a late factory answer can publish a
    successful close while the cleanup is pending. -/
theorem wait_for_release (s : State R S E) :
    (step s .cancel).2 = .waitForClose ↔ s = .opening ∨ s = .stopping ∨ s = .releasing := by
  cases s <;> simp [step]

def run (s : State R S E) (events : List (Event S E)) : State R S E :=
  events.foldl (fun state event => (step state event).1) s

private def stopped : State R S E → Prop
  | .stopping | .releasing | .closed _ => True
  | _ => False

private theorem stays_stopped (s : State R S E) (events : List (Event S E)) (h : stopped s) :
    stopped (run s events) := by
  induction events generalizing s with
  | nil => exact h
  | cons e tail ih =>
    apply ih (step s e).1
    cases s <;> cases e <;> simp_all [step, stopped]

/-- No history after a stop can publish another read or allow a new one. -/
theorem after_cancel (s : State R S E) (events : List (Event S E)) :
    let last := run (step s .cancel).1 events
    (step last .pull).2 = .cancelled ∧ (step last .readFinished).2 = .cancelled := by
  have h := stays_stopped (step s .cancel).1 events (by cases s <;> trivial)
  generalize run (step s .cancel).1 events = last at *
  cases last <;> simp_all [stopped, step]

/-- A completed release cannot be overwritten by a fallback or any later
    event. Every later cancellation sees exactly that outcome. -/
theorem replay_release (failure : Option E) (events : List (Event S E)) :
    let closed := (step (State.releasing : State R S E) (.released failure)).1
    step (run closed events) .cancel = (.closed failure, .reply failure) := by
  change step (run (.closed failure : State R S E) events) .cancel = _
  induction events with
  | nil => rfl
  | cons e tail ih => cases e <;> exact ih

/-- Counts of starts and releases emitted by an arbitrary trace. -/
def counts (s : State R S E) : List (Event S E) → Nat × Nat
  | [] => (0, 0)
  | e :: tail =>
    let (next, command) := step s e
    let (starts, releases) := counts next tail
    match command with
    | .start _ => (starts + 1, releases)
    | .release _ => (starts, releases + 1)
    | _ => (starts, releases)

private def allowance : State R S E → Nat × Nat
  | .idle _ => (1, 1)
  | .opening | .stopping | .opened _ => (0, 1)
  | .failed _ | .releasing | .closed _ => (0, 0)

private theorem bounded (s : State R S E) (events : List (Event S E)) :
    (counts s events).1 ≤ (allowance s).1 ∧
    (counts s events).2 ≤ (counts s events).1 + ((allowance s).2 - (allowance s).1) := by
  induction events generalizing s with
  | nil => simp [counts]
  | cons e tail ih =>
    specialize ih (step s e).1
    cases s <;> cases e <;> simp [counts, step, allowance] at * <;> omega

/-- Over any number of pulls, cancels and completions, there is at most
    one factory call and never more releases than factory calls. -/
theorem at_most_once (make : R) (events : List (Event S E)) :
    let result := counts (.idle make) events
    result.2 ≤ result.1 ∧ result.1 ≤ 1 := by
  have h := bounded (.idle make) events
  exact ⟨h.2, h.1⟩

/-- If cancellation won during opening, intervening calls cannot
    consume the claim. The first successful acquisition goes directly to
    release, without a read. -/
theorem late_acquisition (source : S) (requests : List (Event S E))
    (pending : ∀ e ∈ requests, e = .pull ∨ e = .cancel) :
    let cancelledOpening := (step (State.opening : State R S E) .cancel).1
    step (run cancelledOpening requests) (.acquired source) = (.releasing, .release source) := by
  change step (run (.stopping : State R S E) requests) (.acquired source) = _
  induction requests with
  | nil => rfl
  | cons e tail ih =>
    have rest := ih (fun event h => pending event (List.mem_cons_of_mem _ h))
    rcases pending e (by simp) with rfl | rfl <;> exact rest

/-! Every pair of constructors, using distinct recipes, sources and errors
    to detect mixing old and incoming values. Both release outcomes appear.
    CheckAcquisition.scala compares the entire table generated by Lean. -/

private def resultLabel : Option String → String
  | none => "ok"
  | some failure => failure

private def stateLabel : State String String String → String
  | .idle make => "idle " ++ make
  | .opening => "opening"
  | .stopping => "stopping"
  | .opened source => "open " ++ source
  | .failed cause => "failed " ++ cause
  | .releasing => "releasing"
  | .closed failure => "closed " ++ resultLabel failure

private def eventLabel : Event String String → String
  | .pull => "pull"
  | .cancel => "cancel"
  | .readFinished => "read finished"
  | .acquired source => "acquired " ++ source
  | .refused cause => "refused " ++ cause
  | .released failure => "released " ++ resultLabel failure

private def commandLabel : Command String String String → String
  | .start make => "start " ++ make
  | .waitForOpen => "wait for open"
  | .waitForClose => "wait for close"
  | .read source => "read " ++ source
  | .deliver => "deliver"
  | .cancelled => "cancelled"
  | .fail cause => "fail " ++ cause
  | .release source => "release " ++ source
  | .reply failure => "reply " ++ resultLabel failure
  | .notify => "notify"
  | .ignore => "ignore"

def rows : Array String := Id.run do
  let states : List (State String String String) :=
    [.idle "recipe", .opening, .stopping, .opened "held", .failed "known", .releasing,
     .closed none, .closed (some "previous")]
  let events : List (Event String String) :=
    [.pull, .cancel, .readFinished, .acquired "incoming", .refused "fault",
     .released none, .released (some "cleanup")]
  let mut result := #[]
  for state in states do
    for event in events do
      let (next, command) := step state event
      result := result.push (String.intercalate "\t"
        [stateLabel state, eventLabel event, stateLabel next, commandLabel command])
  return result

end SpoonbillCore.Acquisition
