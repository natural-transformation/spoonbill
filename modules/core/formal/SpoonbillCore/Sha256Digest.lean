import SpoonbillCore.Prelude

/-!
# SHA-256 digest

Model of `Sha256Digest.scala`, as far as its bytes go: a digest holds exactly
32 bytes, and no caller can change them.

A digest keeps its bytes in an array of its own. The second claim is about
references, so the model has a heap of byte arrays. The constructor copies its
input and `bytes` returns a copy. The proof shows that the digest's own array
is then out of every caller's reach. `ofUtf8` refuses a missing text, and
otherwise builds a digest of the bytes that `MessageDigest` returns.

Not modelled: that `ofUtf8` computes SHA-256, and that `equals` takes the same
time for every pair of digests. Both are properties of the JDK's
`MessageDigest`.
-/

namespace SpoonbillCore.Sha256Digest

/-- `Sha256Digest.Length` -/
def length : Nat := 32

/-- A reference to a byte array on the JVM heap. Notation, so that arithmetic tactics see a `Nat`. -/
local notation "Ref" => Nat

/-- The byte arrays that exist. A new array gets the reference `next`. -/
structure Heap where
  next : Ref
  contents : Ref → List Nat

namespace Heap

/-- A heap without arrays. -/
def empty : Heap := { next := 0, contents := fun _ => [] }

/-- `new Array[Byte]`, or `clone()`: a new array with this content. -/
def allocate (heap : Heap) (content : List Nat) : Heap × Ref :=
  ({ next := heap.next + 1, contents := fun ref => if ref = heap.next then content else heap.contents ref },
    heap.next)

/-- `array(index) = value` -/
def write (heap : Heap) (target : Ref) (index value : Nat) : Heap :=
  { heap with
    contents := fun ref => if ref = target then (heap.contents ref).set index value else heap.contents ref }

end Heap

/-- `Sha256Digest`: the reference of its private array. -/
structure Digest where
  internal : Ref
  deriving DecidableEq, Repr

/-- `DigestError` -/
inductive DigestError where
  | invalidLength
  deriving DecidableEq, Repr

/--
The constructor: `none` when it throws `IllegalArgumentException`, for a
missing array or one that has not 32 bytes. Otherwise it keeps a copy.
-/
def Digest.make (heap : Heap) (input : Option Ref) : Option (Heap × Digest) :=
  match input with
  | none => none
  | some source =>
    if (heap.contents source).length = length then
      some ((heap.allocate (heap.contents source)).1, { internal := (heap.allocate (heap.contents source)).2 })
    else none

/-- `Sha256Digest.fromBytes` -/
def fromBytes (heap : Heap) (value : Option Ref) : Except DigestError (Heap × Digest) :=
  match Digest.make heap value with
  | some built => .ok built
  | none => .error .invalidLength

/--
`Sha256Digest.ofUtf8`: `none` when it throws `IllegalArgumentException` for a
missing text. Otherwise the constructor's digest of `computed`, the bytes that
`MessageDigest` returns in a new array. Which bytes those are is not
modelled: the caller of the model gives them.
-/
def ofUtf8 (heap : Heap) (text : Option Text) (computed : List Nat) : Option (Heap × Digest) :=
  match text with
  | some _ => Digest.make (heap.allocate computed).1 (some (heap.allocate computed).2)
  | none => none

/-- `bytes`: a copy of the digest's array. -/
def Digest.bytes (digest : Digest) (heap : Heap) : Heap × Ref := heap.allocate (heap.contents digest.internal)

/-- `equals`: the same bytes. -/
def Digest.equals (heap : Heap) (first second : Digest) : Bool :=
  decide (heap.contents first.internal = heap.contents second.internal)

/-- What `equals` may be given: a digest, or anything else, which includes a missing reference. -/
inductive Argument where
  | digest (value : Digest)
  | other
  deriving DecidableEq, Repr

/-- `equals` for any argument: a digest equals nothing that is no digest. -/
def Digest.equalsAny (digest : Digest) (heap : Heap) : Argument → Bool
  | .digest value => Digest.equals heap digest value
  | .other => false

/-- `toString` -/
def Digest.render (_ : Digest) : String := "Sha256Digest(<redacted>)"

/-! ## N1: a digest holds exactly 32 bytes -/

/-- What the constructor builds: a new array with the input's bytes, and every other array as it was. -/
theorem make_some_iff {heap result : Heap} {input : Option Ref} {digest : Digest} :
    Digest.make heap input = some (result, digest) ↔
      ∃ source, input = some source ∧ (heap.contents source).length = length ∧
        digest.internal = heap.next ∧ result = (heap.allocate (heap.contents source)).1 := by
  unfold Digest.make
  cases input with
  | none => simp
  | some source =>
    simp only
    split
    · rename_i sized
      constructor
      · intro h
        cases h
        exact ⟨source, rfl, sized, rfl, rfl⟩
      · rintro ⟨other, same, _, internal, rfl⟩
        cases same
        obtain ⟨ref⟩ := digest
        simp only at internal
        subst internal
        rfl
    · rename_i wrong
      constructor
      · intro h; cases h
      · rintro ⟨other, same, sized, _⟩
        cases same
        exact absurd sized wrong

/-- `fromBytes` accepts exactly the arrays of 32 bytes. -/
theorem fromBytes_ok_iff {heap : Heap} {value : Option Ref} :
    (∃ built, fromBytes heap value = .ok built) ↔
      ∃ source, value = some source ∧ (heap.contents source).length = length := by
  unfold fromBytes
  cases made : Digest.make heap value with
  | none =>
    simp only
    constructor
    · rintro ⟨_, h⟩; cases h
    · rintro ⟨source, same, sized⟩
      rw [same] at made
      simp [Digest.make, sized] at made
  | some built =>
    simp only
    obtain ⟨result, digest⟩ := built
    obtain ⟨source, same, sized, _⟩ := make_some_iff.mp made
    exact ⟨fun _ => ⟨source, same, sized⟩, fun _ => ⟨_, rfl⟩⟩

/-- A new digest has 32 bytes: the bytes of its input. -/
theorem make_content {heap result : Heap} {source : Ref} {digest : Digest}
    (made : Digest.make heap (some source) = some (result, digest)) :
    result.contents digest.internal = heap.contents source ∧
      (result.contents digest.internal).length = length := by
  obtain ⟨other, same, sized, internal, rfl⟩ := make_some_iff.mp made
  cases same
  simp [Heap.allocate, internal, sized]

/-- N6: a missing text is refused, whatever `MessageDigest` would return. -/
theorem ofUtf8_missing (heap : Heap) (computed : List Nat) : ofUtf8 heap none computed = none := rfl

/--
N6: for a text that is present, `ofUtf8` builds a digest exactly when the
bytes it computed are 32, and the digest holds those bytes.
-/
theorem ofUtf8_present {heap : Heap} {text : Text} {computed : List Nat} :
    (∃ built, ofUtf8 heap (some text) computed = some built) ↔ computed.length = length := by
  unfold ofUtf8
  simp only
  constructor
  · rintro ⟨⟨result, digest⟩, made⟩
    obtain ⟨source, same, sized, _⟩ := make_some_iff.mp made
    cases same
    simpa [Heap.allocate] using sized
  · intro sized
    simp [Digest.make, Heap.allocate, sized]

/-- N6: the digest of a present text holds the bytes that `MessageDigest` computed. -/
theorem ofUtf8_content {heap result : Heap} {text : Text} {computed : List Nat} {digest : Digest}
    (made : ofUtf8 heap (some text) computed = some (result, digest)) :
    result.contents digest.internal = computed := by
  unfold ofUtf8 at made
  have content := (make_content made).1
  simpa [Heap.allocate] using content

/-! ## N2 and N3: no caller can change a digest -/

/-- A write through another reference leaves the digest's bytes as they are. -/
theorem write_elsewhere (heap : Heap) (digest : Digest) {target : Ref} (other : target ≠ digest.internal)
    (index value : Nat) :
    (heap.write target index value).contents digest.internal = heap.contents digest.internal := by
  simp [Heap.write, Ne.symm other]

/--
A write does change the array it is aimed at: the byte at its index. So the
claims below are about writes that take effect.
-/
theorem write_target (heap : Heap) (target : Ref) (index value : Nat) :
    (heap.write target index value).contents target = (heap.contents target).set index value := by
  simp [Heap.write]

/-- What a caller holds: a heap, and the references it knows. -/
structure World where
  heap : Heap
  known : List Ref

/--
One action of a caller around a digest: write into an array it knows, ask
the digest for its bytes, or allocate an array of its own.
-/
inductive Act (digest : Digest) : World → World → Prop where
  | write {world : World} (target : Ref) (index value : Nat) :
      target ∈ world.known → Act digest world { world with heap := world.heap.write target index value }
  | bytes (world : World) :
      Act digest world
        { heap := (digest.bytes world.heap).1, known := (digest.bytes world.heap).2 :: world.known }
  | allocate (world : World) (content : List Nat) :
      Act digest world
        { heap := (world.heap.allocate content).1, known := (world.heap.allocate content).2 :: world.known }

/-- The digest's array exists, and the caller knows only other arrays. -/
def Sealed (digest : Digest) (world : World) : Prop :=
  digest.internal < world.heap.next ∧ digest.internal ∉ world.known ∧
    ∀ ref ∈ world.known, ref < world.heap.next

/--
What sealed means, in full: the digest's array exists, no reference of the
caller names it, and every reference of the caller names an array that exists.
-/
theorem sealed_iff (digest : Digest) (world : World) :
    Sealed digest world ↔
      digest.internal < world.heap.next ∧ digest.internal ∉ world.known ∧
        ∀ ref ∈ world.known, ref < world.heap.next :=
  Iff.rfl

/-- Right after construction the digest is sealed: its array is new, so no caller reference names it. -/
theorem make_sealed {heap result : Heap} {source : Ref} {digest : Digest} {known : List Ref}
    (allocated : ∀ ref ∈ known, ref < heap.next)
    (made : Digest.make heap (some source) = some (result, digest)) :
    Sealed digest { heap := result, known := known } := by
  obtain ⟨other, same, _, internal, rfl⟩ := make_some_iff.mp made
  refine ⟨by simp [Heap.allocate, internal], ?_, ?_⟩
  · intro inside
    have := allocated _ inside
    omega
  · intro ref inside
    have := allocated ref inside
    simp only [Heap.allocate]
    omega

/-- No action unseals a digest or changes its bytes. `bytes` hands out a new array, never the digest's own. -/
theorem Act.keeps {digest : Digest} {world result : World} (sealed : Sealed digest world)
    (act : Act digest world result) :
    Sealed digest result ∧ result.heap.contents digest.internal = world.heap.contents digest.internal := by
  obtain ⟨exists_, unknown, allocated⟩ := sealed
  cases act with
  | write target index value inside =>
    have other : target ≠ digest.internal := fun same => unknown (same ▸ inside)
    exact ⟨⟨exists_, unknown, allocated⟩, write_elsewhere _ _ other _ _⟩
  | bytes =>
    refine ⟨⟨by simp only [Digest.bytes, Heap.allocate]; omega, ?_, ?_⟩, ?_⟩
    · simp only [Digest.bytes, Heap.allocate, List.mem_cons, not_or]
      exact ⟨by omega, unknown⟩
    · intro ref inside
      simp only [Digest.bytes, Heap.allocate, List.mem_cons] at inside ⊢
      rcases inside with rfl | inside
      · omega
      · have := allocated ref inside; omega
    · simp only [Digest.bytes, Heap.allocate]
      rw [if_neg (by omega)]
  | allocate content =>
    refine ⟨⟨by simp only [Heap.allocate]; omega, ?_, ?_⟩, ?_⟩
    · simp only [Heap.allocate, List.mem_cons, not_or]
      exact ⟨by omega, unknown⟩
    · intro ref inside
      simp only [Heap.allocate, List.mem_cons] at inside ⊢
      rcases inside with rfl | inside
      · omega
      · have := allocated ref inside; omega
    · simp only [Heap.allocate]
      rw [if_neg (by omega)]

/-- Whatever a caller does, in any order, the digest keeps the bytes it was built with. -/
theorem bytes_never_change {digest : Digest} {world later : World} (sealed : Sealed digest world)
    (history : Star (Act digest) world later) :
    later.heap.contents digest.internal = world.heap.contents digest.internal := by
  have both : Sealed digest later ∧
      later.heap.contents digest.internal = world.heap.contents digest.internal := by
    induction history with
    | refl => exact ⟨sealed, rfl⟩
    | tail _ last ih =>
      obtain ⟨stillSealed, same⟩ := last.keeps ih.1
      exact ⟨stillSealed, same.trans ih.2⟩
  exact both.2

/-- The copy that `bytes` returns has the digest's bytes and is another array. -/
theorem bytes_is_a_copy (digest : Digest) (heap : Heap) (exists_ : digest.internal < heap.next) :
    (digest.bytes heap).2 ≠ digest.internal ∧
      (digest.bytes heap).1.contents (digest.bytes heap).2 = heap.contents digest.internal := by
  simp only [Digest.bytes, Heap.allocate]
  exact ⟨by omega, by simp⟩

/-! ## N4: equality is equality of the bytes, N5: the text shows none of them -/

theorem equals_iff (heap : Heap) (first second : Digest) :
    Digest.equals heap first second = true ↔ heap.contents first.internal = heap.contents second.internal := by
  simp [Digest.equals]

/-- Two digests built from the same bytes are equal, whichever arrays they came from. -/
theorem equal_of_same_bytes {heap middle result : Heap} {source other : Ref} {first second : Digest}
    (one : Digest.make heap (some source) = some (middle, first))
    (two : Digest.make middle (some other) = some (result, second))
    (same : heap.contents source = middle.contents other) : Digest.equals result first second = true := by
  rw [equals_iff]
  obtain ⟨_, sameSource, _, firstInternal, rfl⟩ := make_some_iff.mp one
  cases sameSource
  obtain ⟨_, sameOther, _, secondInternal, rfl⟩ := make_some_iff.mp two
  cases sameOther
  rw [firstInternal, secondInternal]
  simp only [Heap.allocate] at same ⊢
  simp
  intro differs
  rw [if_neg differs] at same
  exact same

/-- A digest equals an argument only when that is a digest with the same bytes. -/
theorem equalsAny_iff (digest : Digest) (heap : Heap) (argument : Argument) :
    digest.equalsAny heap argument = true ↔
      ∃ value, argument = .digest value ∧ heap.contents digest.internal = heap.contents value.internal := by
  cases argument with
  | digest value => simp [Digest.equalsAny, equals_iff]
  | other => simp [Digest.equalsAny]

/-- The text of a digest is the same for every digest: it shows nothing of the bytes. -/
theorem render_constant (first second : Digest) : first.render = second.render := rfl

end SpoonbillCore.Sha256Digest
