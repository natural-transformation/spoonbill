/-! FileOutputMachine. The sink presents a write only with ready bytes,
    or once on successful EOF if no bytes were produced. Begin authorizes
    replacing old content while the writer has exclusive use of the handle. -/
namespace SpoonbillCore.FileOutput

inductive State where
  | unused | opening | fresh | idle | writing | released
  deriving DecidableEq

inductive Event where
  | start | opened | write | written | release
  deriving DecidableEq

inductive Command where
  | proceed | beginWrite | close | refuse | ignore
  deriving DecidableEq

def step : State → Event → State × Command
  | .unused, .start => (.opening, .proceed)
  | .opening, .opened => (.fresh, .proceed)
  | .fresh, .write => (.writing, .beginWrite)
  | .idle, .write => (.writing, .proceed)
  | .writing, .written => (.idle, .proceed)
  | .fresh, .release | .idle, .release => (.released, .close)
  | _, .release => (.released, .ignore)
  | .released, .opened | .released, .written => (.released, .close)
  | s, _ => (s, .refuse)

theorem begin_iff (s : State) (e : Event) :
    (step s e).2 = .beginWrite ↔ s = .fresh ∧ e = .write := by
  cases s <;> cases e <;> decide

theorem close_unused : step .fresh .release = (.released, .close) := rfl

theorem active_write : step .writing .release = (.released, .ignore) ∧
    step .released .written = (.released, .close) := ⟨rfl, rfl⟩

def begins : State → List Event → Nat
  | _, [] => 0
  | s, e :: rest =>
    let (next, command) := step s e
    match command with
    | .beginWrite => begins next rest + 1
    | _ => begins next rest

private def allowance : State → Nat
  | .unused | .opening | .fresh => 1
  | _ => 0

theorem replace_once (s : State) (events : List Event) :
    begins s events ≤ allowance s := by
  induction events generalizing s with
  | nil => exact Nat.zero_le _
  | cons e rest ih =>
    specialize ih (step s e).1
    cases s <;> cases e <;> simp [begins, allowance, step] at * <;> omega

theorem no_late_replacement (events : List Event) : begins .released events = 0 :=
  Nat.eq_zero_of_le_zero (replace_once _ _)

private def state : State → String
  | .unused => "Unused" | .opening => "Opening" | .fresh => "Fresh"
  | .idle => "Idle" | .writing => "Writing" | .released => "Released"

private def event : Event → String
  | .start => "Start" | .opened => "Opened" | .write => "Write"
  | .written => "Written" | .release => "Release"

private def action : Command → String
  | .proceed => "Proceed" | .beginWrite => "Begin" | .close => "Close"
  | .refuse => "Refuse" | .ignore => "Ignore"

def rows : Array String := Id.run do
  let mut result := #[]
  for s in [State.unused, .opening, .fresh, .idle, .writing, .released] do
    for e in [Event.start, .opened, .write, .written, .release] do
      let (next, command) := step s e
      result := result.push ("\t".intercalate ["output", state s, event e, state next, action command])
  return result

end SpoonbillCore.FileOutput
