import SpoonbillCore.Prelude

/-!
# Limits, retention and capacity warnings

Model of `BrowserPersistenceLimits` (`BrowserModels.scala`),
`BrowserRetentionPolicy.scala`, and `BrowserPersistenceUsage`, its warnings and
`BrowserCapacityResource` (`BrowserPersistenceUsage.scala`). Each of the first
two is a record of numbers that its constructor checks. The limits refuse a
missing retention policy; the usage refuses missing limits and a negative
count; a warning refuses a missing resource, a negative use and a limit that
is not above zero. The warnings compare a count with a percentage of its
limit, in `Long` arithmetic. `Capacity/Construction.lean` holds the theorems of
what the constructors build.
-/

namespace SpoonbillCore.Capacity

/-- `Int.MaxValue`: every limit is a Scala `Int`. -/
def maxInt : Int := 2147483647

/-- One year in seconds: the longest retention window. -/
def oneYear : Int := 31536000

/-- `BrowserRetentionPolicy` -/
structure Retention where
  idleBindingSeconds : Int
  idleViewSeconds : Int
  historySeconds : Int
  maxSessionSeconds : Int
  workIntervalSeconds : Int
  deriving DecidableEq, Repr

/-- What the constructor of `BrowserRetentionPolicy` requires. -/
def Retention.Valid (policy : Retention) : Prop :=
  (0 < policy.idleBindingSeconds ∧ policy.idleBindingSeconds ≤ oneYear) ∧
    (0 < policy.idleViewSeconds ∧ policy.idleViewSeconds ≤ oneYear) ∧
    (0 < policy.historySeconds ∧ policy.historySeconds ≤ oneYear) ∧
    (0 < policy.maxSessionSeconds ∧ policy.maxSessionSeconds ≤ oneYear) ∧
    (0 < policy.workIntervalSeconds ∧ policy.workIntervalSeconds ≤ oneYear)

instance (policy : Retention) : Decidable policy.Valid := by unfold Retention.Valid; infer_instance

/-- The `BrowserRetentionPolicy` constructor: `none` when it throws `IllegalArgumentException`. -/
def Retention.make (idleBindingSeconds idleViewSeconds historySeconds maxSessionSeconds
    workIntervalSeconds : Int) : Option Retention :=
  let policy : Retention :=
    { idleBindingSeconds, idleViewSeconds, historySeconds, maxSessionSeconds, workIntervalSeconds }
  if policy.Valid then some policy else none

/-- `BrowserPersistenceLimits`, without its retention policy, which checks itself (L1). -/
structure Limits where
  retainedCeremonies : Int
  ceremoniesPerBinding : Int
  retainedBindings : Int
  retainedViews : Int
  activeViewsPerBinding : Int
  deliveryMaterials : Int
  maxDeliveries : Int
  pendingJobs : Int
  ceremonySeconds : Int
  deliverySeconds : Int
  anonymousBindings : Int
  deriving DecidableEq, Repr

/-- What the constructor of `BrowserPersistenceLimits` requires. -/
def Limits.Valid (limits : Limits) : Prop :=
  0 < limits.retainedCeremonies ∧ 0 < limits.ceremoniesPerBinding ∧ 0 < limits.retainedBindings ∧
    0 < limits.retainedViews ∧ 0 < limits.activeViewsPerBinding ∧ 0 < limits.deliveryMaterials ∧
    0 < limits.maxDeliveries ∧ 0 < limits.pendingJobs ∧ 0 < limits.anonymousBindings ∧
    0 < limits.ceremonySeconds ∧ 0 < limits.deliverySeconds

instance (limits : Limits) : Decidable limits.Valid := by unfold Limits.Valid; infer_instance

/--
The `BrowserPersistenceLimits` constructor: `none` when it throws
`IllegalArgumentException`, which it does for a missing retention policy too.
Limits that exist keep the policy they were given.
-/
def Limits.make (limits : Limits) (retention : Option Retention) : Option (Limits × Retention) :=
  match retention with
  | some policy => if limits.Valid then some (limits, policy) else none
  | none => none

/-- The count at which a resource warns: `(limit * atPercent + 99L) / 100L`, as the JVM computes it. -/
def threshold (limit atPercent : Int) : Int := ldiv (ladd (lmul limit atPercent) 99) 100

/-- The filter of `warnings` for one resource. -/
def warns (used limit atPercent : Int) : Bool := decide (threshold limit atPercent ≤ used)

/-- `BrowserCapacityWarning.exhausted` -/
def exhausted (used limit : Int) : Bool := decide (limit ≤ used)

/-- `BrowserCapacityResource`: a capacity that a warning names. -/
inductive Resource where
  | retainedBindings
  | anonymousBindings
  | retainedViews
  | retainedCeremonies
  | deliveryMaterials
  | activeViewsPerBinding
  | ceremoniesPerBinding
  deriving DecidableEq, Repr

/-- `BrowserCapacityResource.toString`: the name of its count, as log lines and metric names print it. -/
def Resource.name : Resource → String
  | .retainedBindings => "retainedBindings"
  | .anonymousBindings => "anonymousBindings"
  | .retainedViews => "retainedViews"
  | .retainedCeremonies => "retainedCeremonies"
  | .deliveryMaterials => "deliveryMaterials"
  | .activeViewsPerBinding => "activeViewsPerBinding"
  | .ceremoniesPerBinding => "ceremoniesPerBinding"

/-- `BrowserCapacityWarning`: the capacity it names, what that uses, and its limit. -/
structure Warning where
  resource : Resource
  used : Int
  limit : Int
  deriving DecidableEq, Repr

/-- What the `BrowserCapacityWarning` constructor checks beyond presence: a use and a limit. -/
def Warning.Valid (warning : Warning) : Prop := 0 ≤ warning.used ∧ 0 < warning.limit

instance (warning : Warning) : Decidable warning.Valid := by unfold Warning.Valid; infer_instance

/-- The `BrowserCapacityWarning` constructor: `none` where it throws, for a missing resource too. -/
def Warning.make (resource : Option Resource) (used limit : Int) : Option Warning :=
  match resource with
  | some resource =>
    let warning : Warning := { resource, used, limit }
    if warning.Valid then some warning else none
  | none => none

/--
`BrowserPersistenceUsage`: its eight counts and its limits. `activeViews` has
no limit, so no warning reads it, but the constructor checks it too.
-/
structure Usage where
  retainedBindings : Int
  retainedViews : Int
  activeViews : Int
  retainedCeremonies : Int
  deliveryMaterials : Int
  maxActiveViewsPerBinding : Int
  maxCeremoniesPerBinding : Int
  anonymousBindings : Int
  limits : Limits
  deriving DecidableEq, Repr

/-- What the `BrowserPersistenceUsage` constructor checks of its counts: none is negative. -/
def Usage.Valid (usage : Usage) : Prop :=
  0 ≤ usage.retainedBindings ∧ 0 ≤ usage.retainedViews ∧ 0 ≤ usage.activeViews ∧
    0 ≤ usage.retainedCeremonies ∧ 0 ≤ usage.deliveryMaterials ∧ 0 ≤ usage.maxActiveViewsPerBinding ∧
    0 ≤ usage.maxCeremoniesPerBinding ∧ 0 ≤ usage.anonymousBindings

instance (usage : Usage) : Decidable usage.Valid := by unfold Usage.Valid; infer_instance

/--
The `BrowserPersistenceUsage` constructor: `none` when it throws
`IllegalArgumentException`, for missing limits or a negative count.
-/
def Usage.make (retainedBindings retainedViews activeViews retainedCeremonies deliveryMaterials
    maxActiveViewsPerBinding maxCeremoniesPerBinding anonymousBindings : Int) (limits : Option Limits) :
    Option Usage :=
  match limits with
  | some limits =>
    let usage : Usage :=
      { retainedBindings, retainedViews, activeViews, retainedCeremonies, deliveryMaterials,
        maxActiveViewsPerBinding, maxCeremoniesPerBinding, anonymousBindings, limits }
    if usage.Valid then some usage else none
  | none => none

/-- Each resource of `warnings`, in its order: the resource, the count and the limit. -/
def Usage.resources (usage : Usage) : List (Resource × Int × Int) :=
  [(.retainedBindings, usage.retainedBindings, usage.limits.retainedBindings),
    (.anonymousBindings, usage.anonymousBindings, usage.limits.anonymousBindings),
    (.retainedViews, usage.retainedViews, usage.limits.retainedViews),
    (.retainedCeremonies, usage.retainedCeremonies, usage.limits.retainedCeremonies),
    (.deliveryMaterials, usage.deliveryMaterials, usage.limits.deliveryMaterials),
    (.activeViewsPerBinding, usage.maxActiveViewsPerBinding, usage.limits.activeViewsPerBinding),
    (.ceremoniesPerBinding, usage.maxCeremoniesPerBinding, usage.limits.ceremoniesPerBinding)]

/-- `warnings`: `none` when it throws `IllegalArgumentException` for a percentage outside 1 to 100. -/
def Usage.warnings (usage : Usage) (atPercent : Int) : Option (List (Resource × Int × Int)) :=
  if 0 < atPercent ∧ atPercent ≤ 100 then
    some (usage.resources.filter fun resource => warns resource.2.1 resource.2.2 atPercent)
  else none

/-! ## K1: the threshold never overflows and is the exact ceiling -/

/-- A limit is a positive Scala `Int`, a percentage is 1 to 100. -/
def InRange (limit atPercent : Int) : Prop :=
  0 < limit ∧ limit ≤ maxInt ∧ 0 < atPercent ∧ atPercent ≤ 100

/-- The product of a limit and a percentage is far inside the range of a `Long`. -/
theorem product_bounds {limit atPercent : Int} (range : InRange limit atPercent) :
    0 < limit * atPercent ∧ limit * atPercent ≤ limit * 100 ∧ limit * atPercent ≤ 214748364700 := by
  obtain ⟨positive, small, percent, atMost⟩ := range
  have lower : 0 < limit * atPercent := Int.mul_pos positive percent
  have upper : limit * atPercent ≤ limit * 100 := Int.mul_le_mul_of_nonneg_left atMost (by omega)
  unfold maxInt at small
  exact ⟨lower, upper, by omega⟩

/-- The JVM computes the threshold exactly: no step wraps, and the division rounds as on integers. -/
theorem threshold_exact {limit atPercent : Int} (range : InRange limit atPercent) :
    threshold limit atPercent = (limit * atPercent + 99) / 100 := by
  obtain ⟨lower, _, upper⟩ := product_bounds range
  unfold threshold ladd lmul ldiv
  have product : wrapLong (limit * atPercent) = limit * atPercent :=
    wrapLong_of_isLong (by unfold IsLong minLong maxLong; omega)
  rw [product]
  have sum : wrapLong (limit * atPercent + 99) = limit * atPercent + 99 :=
    wrapLong_of_isLong (by unfold IsLong minLong maxLong; omega)
  rw [sum, Int.tdiv_eq_ediv_of_nonneg (by omega)]
  exact wrapLong_of_isLong (by unfold IsLong minLong maxLong; omega)

/-- K2: a resource warns exactly when its count has reached the percentage of its limit. -/
theorem warns_iff {used limit atPercent : Int} (range : InRange limit atPercent) :
    warns used limit atPercent = true ↔ limit * atPercent ≤ used * 100 := by
  unfold warns
  rw [threshold_exact range]
  simp only [decide_eq_true_eq]
  generalize limit * atPercent = product
  omega

/-- K3: an exhausted resource warns at every percentage. -/
theorem exhausted_warns {used limit atPercent : Int} (range : InRange limit atPercent)
    (full : exhausted used limit = true) : warns used limit atPercent = true := by
  rw [warns_iff range]
  have upper := (product_bounds range).2.1
  simp only [exhausted, decide_eq_true_eq] at full
  omega

/-- K3: at 100 percent a resource warns exactly when it is exhausted. -/
theorem warns_at_hundred_iff {used limit : Int} (positive : 0 < limit) (small : limit ≤ maxInt) :
    warns used limit 100 = true ↔ exhausted used limit = true := by
  rw [warns_iff ⟨positive, small, by omega, by omega⟩]
  simp only [exhausted, decide_eq_true_eq]
  omega

/-- K4: an unused resource never warns. -/
theorem unused_never_warns {used limit atPercent : Int} (range : InRange limit atPercent)
    (unused : used ≤ 0) : warns used limit atPercent = false := by
  cases warned : warns used limit atPercent with
  | false => rfl
  | true =>
    have reached := (warns_iff range).mp warned
    have lower := (product_bounds range).1
    omega

/-- K4: a higher count keeps a warning. -/
theorem warns_of_more {used more limit atPercent : Int} (range : InRange limit atPercent)
    (warned : warns used limit atPercent = true) (order : used ≤ more) :
    warns more limit atPercent = true := by
  rw [warns_iff range] at warned ⊢
  omega

/-- K4: a lower percentage keeps a warning. -/
theorem warns_of_lower_percent {used limit atPercent lower : Int} (range : InRange limit atPercent)
    (positive : 0 < lower) (order : lower ≤ atPercent) (warned : warns used limit atPercent = true) :
    warns used limit lower = true := by
  have lowerRange : InRange limit lower := ⟨range.1, range.2.1, positive, by have := range.2.2.2; omega⟩
  rw [warns_iff range] at warned
  rw [warns_iff lowerRange]
  have smaller : limit * lower ≤ limit * atPercent :=
    Int.mul_le_mul_of_nonneg_left order (by have := range.1; omega)
  omega

/-- The warnings are a selection of the seven resources, in their order. -/
theorem warnings_some_iff {usage : Usage} {atPercent : Int} {result : List (Resource × Int × Int)} :
    usage.warnings atPercent = some result ↔
      (0 < atPercent ∧ atPercent ≤ 100) ∧
        result = usage.resources.filter fun resource => warns resource.2.1 resource.2.2 atPercent := by
  unfold Usage.warnings
  split
  · rename_i inRange
    constructor
    · intro h; cases h; exact ⟨inRange, rfl⟩
    · rintro ⟨_, rfl⟩; rfl
  · rename_i outside
    constructor
    · intro h; cases h
    · rintro ⟨inRange, _⟩; exact absurd inRange outside

/-- The largest limit is the largest `Int` of Scala. -/
theorem maxInt_eq : maxInt = 2 ^ 31 - 1 := by decide

end SpoonbillCore.Capacity
