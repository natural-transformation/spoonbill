/-!
# When the HTTP writer may complete a response

Two rules determine when the sender may commit success.

* `spoonbill.effect.io.ExactLength` — With a positive Content-Length, the last piece is held until the source
  actually ends. A fresh piece, even after an exact boundary, must not look
  like a successful prefix on the wire. An explicit zero suppresses the body.
* `spoonbill.web.ResponseCommitment` — With neither a length nor chunked
  framing, standalone HTTP/1.0 stages the
  body under two limits. Every piece consumes some budget, including empty
  pieces. Only normal EOF authorizes writing success headers. Failure,
  cancellation and deadline expiry bypass success and go to rejection.

Numbers here count bytes or empty pieces, all nonnegative by construction.
Subtraction occurs only after checking the bound. The proofs cover the
decisions and their histories. Sockets, buffers and clocks are interpreters.
-/

namespace SpoonbillCore.Commitment

/-- Protocol upgrades bypass ordinary final-response construction. An
    adapter may still reject an otherwise valid unregistered status. -/
def isFinal (code : Int) : Bool := decide (200 ≤ code ∧ code ≤ 599)

theorem final_iff (code : Int) :
    isFinal code = true ↔ 200 ≤ code ∧ code < 600 := by
  simp [isFinal]
  omega

inductive Position where
  | reading (left : Nat)
  | checking
  deriving DecidableEq

inductive Step where
  | emit (left : Nat)
  | hold | skip | complete | short | surplus
  deriving DecidableEq

/-- None is source EOF, never cancellation. -/
def fixed : Position → Option Nat → Step
  | .reading _, none => .short
  | .checking, none => .complete
  | _, some 0 => .skip
  | .checking, some _ => .surplus
  | .reading left, some size =>
    if size < left then .emit (left - size)
    else if size = left then .hold
    else .surplus

theorem complete_iff (p : Position) (input : Option Nat) :
    fixed p input = .complete ↔ p = .checking ∧ input = none := by
  cases p <;> cases input with
  | none => simp [fixed]
  | some n => cases n <;> simp [fixed] <;> (repeat' split) <;> simp

theorem surplus_after_boundary (n : Nat) :
    fixed .checking (some (n + 1)) = .surplus := rfl

theorem emit_exact_balance {p : Position} {n remaining : Nat}
    (h : fixed p (some n) = .emit remaining) :
    p = .reading (remaining + n) ∧ remaining > 0 := by
  cases p <;> cases n <;> simp [fixed] at h
  split at h
  · simp at h
    constructor
    · congr 1; omega
    · omega
  · split at h <;> simp at h

theorem hold_exactly {p : Position} {n : Nat}
    (h : fixed p (some n) = .hold) : p = .reading n ∧ n > 0 := by
  cases p <;> cases n <;> simp [fixed] at h
  split at h
  · contradiction
  · split at h
    · simp_all; omega
    · contradiction

/-- `sent` counts bytes released to the writer, excluding a held piece.
    No successor exists after success, failure, cancellation or rejection. -/
inductive Pending (length : Nat) : Position → Nat → Nat → Prop where
  | start : 0 < length → Pending length (.reading length) 0 0
  | emit {p sent held n left} : Pending length p sent held →
      fixed p (some n) = .emit left → Pending length (.reading left) (sent + n) held
  | hold {p sent held n} : Pending length p sent held →
      fixed p (some n) = .hold → Pending length .checking sent n
  | skip {p sent held n} : Pending length p sent held →
      fixed p (some n) = .skip → Pending length p sent held

/-- In particular, even a failure right after reading the exact declared
    length leaves the receiver strictly short of a full response. -/
theorem prefix_incomplete {length sent held : Nat} {p : Position}
    (history : Pending length p sent held) :
    sent < length ∧ match p with
      | .reading left => sent + left = length ∧ held = 0
      | .checking => sent + held = length := by
  induction history with
  | start h => simp [h]
  | emit _ decision ih =>
    obtain ⟨rfl, _⟩ := emit_exact_balance decision
    simp at ih ⊢
    omega
  | hold _ decision ih =>
    obtain ⟨rfl, _⟩ := hold_exactly decision
    exact ⟨ih.1, ih.2.1⟩
  | skip _ _ ih => exact ih

theorem completion_is_exact {length sent held : Nat} {p : Position} {input : Option Nat}
    (history : Pending length p sent held) (done : fixed p input = .complete) :
    input = none ∧ sent + held = length := by
  obtain ⟨rfl, rfl⟩ := (complete_iff p input).mp done
  exact ⟨rfl, (prefix_incomplete history).2⟩

structure Budget where
  bytes : Nat
  empty : Nat
  deriving DecidableEq

inductive Staging where
  | append (next : Budget)
  | commit | tooLarge | tooManyEmpty
  deriving DecidableEq

def stage (budget : Budget) : Option Nat → Staging
  | none => .commit
  | some n =>
    if n > budget.bytes then .tooLarge
    else if n = 0 then
      if budget.empty = 0 then .tooManyEmpty else .append ⟨budget.bytes, budget.empty - 1⟩
    else .append ⟨budget.bytes - n, budget.empty⟩

theorem commit_iff (b : Budget) (input : Option Nat) :
    stage b input = .commit ↔ input = none := by
  cases input <;> simp [stage]
  (repeat' split) <;> simp

theorem append_consumes_budget {b next : Budget} {n : Nat}
    (h : stage b (some n) = .append next) :
    next.bytes + n = b.bytes ∧ next.bytes + next.empty < b.bytes + b.empty := by
  simp [stage] at h
  split at h
  · contradiction
  · split at h
    · split at h
      · contradiction
      · cases h; simp; omega
    · cases h; simp; omega

/-- A bound for the whole staging history, including arbitrary interleavings
    of empty pieces and data while waiting for the end of the source. -/
inductive Buffered (initial : Budget) : Budget → Nat → Nat → Prop where
  | start : Buffered initial initial 0 0
  | append {b n size count next} : Buffered initial b size count →
      stage b (some n) = .append next → Buffered initial next (size + n) (count + 1)

theorem buffer_bounded {initial b : Budget} {size count : Nat}
    (history : Buffered initial b size count) :
    size + b.bytes = initial.bytes ∧ count + b.bytes + b.empty ≤ initial.bytes + initial.empty := by
  induction history with
  | start => simp
  | append _ decision ih =>
    have := append_consumes_budget decision
    omega

/-- The progress direction matters too. Refusing every valid response
    would satisfy all the bounds on the successful cases. -/
theorem valid_piece (left n : Nat) (positive : n > 0) :
    fixed (.reading left) (some n) =
      if n < left then .emit (left - n) else if n = left then .hold else .surplus := by
  cases n with
  | zero => omega
  | succ n => rfl

theorem stage_data (b : Budget) (n : Nat) (positive : n > 0) :
    stage b (some n) =
      if n ≤ b.bytes then .append ⟨b.bytes - n, b.empty⟩ else .tooLarge := by
  simp [stage, Nat.ne_of_gt positive]
  split <;> split <;> first | rfl | omega

theorem stage_empty (b : Budget) :
    stage b (some 0) =
      if b.empty = 0 then .tooManyEmpty else .append ⟨b.bytes, b.empty - 1⟩ := by
  simp [stage]

/-! ## One staging pool per listener

An allocation is charged at its array capacity before allocation. The final
partial-page copy is charged too. The writer holds the same lease through
the write. All transitions run under the listener's accounting lock.
The interpreter erases a released buffer's pages before returning credit. -/

inductive Lease where
  | filling (bytes : Nat)
  | writing (bytes : Nat)
  | released
  deriving DecidableEq

inductive Operation where
  | reserve (bytes : Nat)
  | seal | release
  deriving DecidableEq

inductive Decision where
  | allow | full | closed
  deriving DecidableEq

def held : Lease → Nat
  | .filling n | .writing n => n
  | .released => 0

def allocate (free : Nat) : Lease → Operation → Nat × Lease × Decision
  | .filling n, .reserve bytes =>
    if bytes ≤ free then (free - bytes, .filling (n + bytes), .allow)
    else (free, .filling n, .full)
  | .filling n, .seal => (free, .writing n, .allow)
  | lease, .release => (free + held lease, .released, .allow)
  | lease, _ => (free, lease, .closed)

theorem reserve_iff (free bytes : Nat) (lease : Lease) :
    (allocate free lease (.reserve bytes)).2.2 = .allow ↔
      (∃ n, lease = .filling n) ∧ bytes ≤ free := by
  cases lease <;> simp [allocate]
  split <;> simp_all

theorem allocation_balance (free : Nat) (lease : Lease) (op : Operation) :
    let next := allocate free lease op
    next.1 + held next.2.1 = free + held lease := by
  cases lease <;> cases op <;> simp [allocate, held]
  split <;> simp <;> omega

/-- Sealing keeps all credit and prevents any further allocation. -/
theorem sealed_lease (free n more : Nat) :
    allocate free (.filling n) .seal = (free, .writing n, .allow) ∧
    allocate free (.writing n) (.reserve more) = (free, .writing n, .closed) := ⟨rfl, rfl⟩

/-- A late reader cannot take, or return, any credit after timeout. -/
theorem released_lease (free n : Nat) (op : Operation) :
    allocate free .released (.reserve n) = (free, .released, .closed) ∧
    (allocate free .released op).1 = free ∧ (allocate free .released op).2.1 = .released := by
  cases op <;> exact ⟨rfl, rfl, rfl⟩

/-- A transition updates any one lease in an arbitrary collection. -/
inductive Pool (capacity : Nat) : Nat → List Lease → Prop where
  | start : Pool capacity capacity []
  | create {free leases} : Pool capacity free leases → Pool capacity free (.filling 0 :: leases)
  | change {free left right lease op nextFree nextLease answer} :
      Pool capacity free (left ++ lease :: right) →
      allocate free lease op = (nextFree, nextLease, answer) →
      Pool capacity nextFree (left ++ nextLease :: right)

theorem pool_balance {capacity free : Nat} {leases : List Lease}
    (history : Pool capacity free leases) :
    free + (leases.map held).sum = capacity := by
  induction history with
  | start => simp
  | create _ ih => simpa [held] using ih
  | @change free left right lease op nextFree nextLease answer _ change ih =>
    have h := allocation_balance free lease op
    rw [change] at h
    simp at h ih ⊢
    omega

theorem pool_bounded {capacity free : Nat} {leases : List Lease}
    (history : Pool capacity free leases) : (leases.map held).sum ≤ capacity := by
  have := pool_balance history
  omega

end SpoonbillCore.Commitment
