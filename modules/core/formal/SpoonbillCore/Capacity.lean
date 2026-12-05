import SpoonbillCore.Prelude

/-!
# Limits, retention and capacity warnings

Model of `BrowserPersistenceLimits` (`BrowserModels.scala`),
`BrowserRetentionPolicy.scala` and the warnings of `BrowserPersistenceUsage`
(`BrowserPersistenceUsage.scala`). Each of the first two is a record of
numbers that its constructor checks. The limits refuse a missing retention
policy, and the usage refuses missing limits. The warnings compare a count
with a percentage of its limit, in `Long` arithmetic.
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

/-- `BrowserPersistenceUsage`: its seven counts that have a limit. `activeViews` has none. -/
structure Usage where
  retainedBindings : Int
  retainedViews : Int
  retainedCeremonies : Int
  deliveryMaterials : Int
  maxActiveViewsPerBinding : Int
  maxCeremoniesPerBinding : Int
  anonymousBindings : Int
  limits : Limits
  deriving DecidableEq, Repr

/--
The `BrowserPersistenceUsage` constructor, for its seven counts that have a
limit: `none` when it throws `IllegalArgumentException` for missing limits.
-/
def Usage.make (retainedBindings retainedViews retainedCeremonies deliveryMaterials maxActiveViewsPerBinding
    maxCeremoniesPerBinding anonymousBindings : Int) (limits : Option Limits) : Option Usage :=
  match limits with
  | some limits =>
    some { retainedBindings := retainedBindings, retainedViews := retainedViews,
           retainedCeremonies := retainedCeremonies, deliveryMaterials := deliveryMaterials,
           maxActiveViewsPerBinding := maxActiveViewsPerBinding,
           maxCeremoniesPerBinding := maxCeremoniesPerBinding, anonymousBindings := anonymousBindings,
           limits := limits }
  | none => none

/-- Each resource of `warnings`, in its order: the name, the count and the limit. -/
def Usage.resources (usage : Usage) : List (String × Int × Int) :=
  [("retainedBindings", usage.retainedBindings, usage.limits.retainedBindings),
    ("anonymousBindings", usage.anonymousBindings, usage.limits.anonymousBindings),
    ("retainedViews", usage.retainedViews, usage.limits.retainedViews),
    ("retainedCeremonies", usage.retainedCeremonies, usage.limits.retainedCeremonies),
    ("deliveryMaterials", usage.deliveryMaterials, usage.limits.deliveryMaterials),
    ("activeViewsPerBinding", usage.maxActiveViewsPerBinding, usage.limits.activeViewsPerBinding),
    ("ceremoniesPerBinding", usage.maxCeremoniesPerBinding, usage.limits.ceremoniesPerBinding)]

/-- `warnings`: `none` when it throws `IllegalArgumentException` for a percentage outside 1 to 100. -/
def Usage.warnings (usage : Usage) (atPercent : Int) : Option (List (String × Int × Int)) :=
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
theorem warnings_some_iff {usage : Usage} {atPercent : Int} {result : List (String × Int × Int)} :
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

/-! ## L: limits and retention windows are valid by construction -/

theorem Retention.make_some_iff {idleBinding idleView history maxSession workInterval : Int}
    {policy : Retention} :
    Retention.make idleBinding idleView history maxSession workInterval = some policy ↔
      policy = ⟨idleBinding, idleView, history, maxSession, workInterval⟩ ∧ policy.Valid := by
  unfold Retention.make
  simp only
  split
  · rename_i valid
    constructor
    · intro h; cases h; exact ⟨rfl, valid⟩
    · rintro ⟨rfl, _⟩; rfl
  · rename_i invalid
    constructor
    · intro h; cases h
    · rintro ⟨rfl, valid⟩; exact absurd valid invalid

theorem Limits.make_some_iff {limits : Limits} {retention : Option Retention} {result : Limits × Retention} :
    limits.make retention = some result ↔ result.1 = limits ∧ retention = some result.2 ∧ limits.Valid := by
  cases retention with
  | none => simp [Limits.make]
  | some policy =>
    unfold Limits.make
    simp only
    split
    · rename_i valid
      constructor
      · intro h; cases h; exact ⟨rfl, rfl, valid⟩
      · rintro ⟨same, samePolicy, _⟩
        obtain ⟨first, second⟩ := result
        simp only [Option.some.injEq] at same samePolicy
        subst same samePolicy
        rfl
    · rename_i invalid
      constructor
      · intro h; cases h
      · rintro ⟨_, _, valid⟩; exact absurd valid invalid

/-- L2: limits without a retention policy are refused, whatever the limits are. -/
theorem Limits.make_missing (limits : Limits) : limits.make none = none := rfl

/--
L2: usage exists exactly when its limits are present, and it holds the counts
and the limits it was given. So every warning reads a limit that exists.
-/
theorem Usage.make_some_iff {retainedBindings retainedViews retainedCeremonies deliveryMaterials
    maxActiveViewsPerBinding maxCeremoniesPerBinding anonymousBindings : Int} {limits : Option Limits}
    {usage : Usage} :
    Usage.make retainedBindings retainedViews retainedCeremonies deliveryMaterials maxActiveViewsPerBinding
        maxCeremoniesPerBinding anonymousBindings limits = some usage ↔
      limits = some usage.limits ∧
        usage = { retainedBindings := retainedBindings, retainedViews := retainedViews,
                  retainedCeremonies := retainedCeremonies, deliveryMaterials := deliveryMaterials,
                  maxActiveViewsPerBinding := maxActiveViewsPerBinding,
                  maxCeremoniesPerBinding := maxCeremoniesPerBinding, anonymousBindings := anonymousBindings,
                  limits := usage.limits } := by
  cases limits with
  | none => simp [Usage.make]
  | some present =>
    simp only [Usage.make, Option.some.injEq]
    constructor
    · rintro rfl; exact ⟨rfl, rfl⟩
    · rintro ⟨rfl, same⟩; exact same.symm

/-- L2: usage without limits is refused, whatever its counts are. -/
theorem Usage.make_missing {retainedBindings retainedViews retainedCeremonies deliveryMaterials
    maxActiveViewsPerBinding maxCeremoniesPerBinding anonymousBindings : Int} :
    Usage.make retainedBindings retainedViews retainedCeremonies deliveryMaterials maxActiveViewsPerBinding
      maxCeremoniesPerBinding anonymousBindings none = none := rfl

/--
L1 in numbers: a retention policy that exists holds the five windows it was
given, each from 1 second to 31536000 seconds, which is one year.
-/
theorem Retention.windows_of_made {idleBinding idleView history maxSession workInterval : Int}
    {policy : Retention}
    (made : Retention.make idleBinding idleView history maxSession workInterval = some policy) :
    policy = ⟨idleBinding, idleView, history, maxSession, workInterval⟩ ∧
      (0 < idleBinding ∧ idleBinding ≤ 31536000) ∧ (0 < idleView ∧ idleView ≤ 31536000) ∧
      (0 < history ∧ history ≤ 31536000) ∧ (0 < maxSession ∧ maxSession ≤ 31536000) ∧
      (0 < workInterval ∧ workInterval ≤ 31536000) := by
  obtain ⟨rfl, valid⟩ := Retention.make_some_iff.mp made
  exact ⟨rfl, valid⟩

/--
L2 in the limits' own terms: limits that exist are the ones that were given,
with the retention policy that was given, and each of the eleven is positive.
-/
theorem Limits.positive_of_made {limits : Limits} {retention : Option Retention} {result : Limits × Retention}
    (made : limits.make retention = some result) :
    result.1 = limits ∧ retention = some result.2 ∧ 0 < limits.retainedCeremonies ∧ 0 < limits.ceremoniesPerBinding ∧
      0 < limits.retainedBindings ∧ 0 < limits.retainedViews ∧ 0 < limits.activeViewsPerBinding ∧
      0 < limits.deliveryMaterials ∧ 0 < limits.maxDeliveries ∧ 0 < limits.pendingJobs ∧
      0 < limits.anonymousBindings ∧ 0 < limits.ceremonySeconds ∧ 0 < limits.deliverySeconds :=
  Limits.make_some_iff.mp made

/-- Every limit that the warnings read is positive, so each threshold is in range. -/
theorem Limits.resources_in_range {usage : Usage} {atPercent : Int} (valid : usage.limits.Valid)
    (ints : ∀ resource ∈ usage.resources, resource.2.2 ≤ maxInt) (percent : 0 < atPercent ∧ atPercent ≤ 100) :
    ∀ resource ∈ usage.resources, InRange resource.2.2 atPercent := by
  intro resource inside
  refine ⟨?_, ints resource inside, percent.1, percent.2⟩
  obtain ⟨ceremonies, perBinding, bindings, views, activeViews, materials, _, _, anonymous, _, _⟩ := valid
  simp only [Usage.resources, List.mem_cons, List.mem_nil_iff, or_false] at inside
  rcases inside with rfl | rfl | rfl | rfl | rfl | rfl | rfl <;> assumption

end SpoonbillCore.Capacity
