import SpoonbillCore.Capacity

/-!
# Limits, retention, usage and warnings: valid by construction (L1, L2)

The records `BrowserPersistenceLimits` (`BrowserModels.scala`),
`BrowserRetentionPolicy.scala` and `BrowserPersistenceUsage.scala` exist
exactly when their values are valid, and hold the values they were given.
`Capacity.lean` holds the model and the theorems of the warning thresholds.
-/

namespace SpoonbillCore.Capacity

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
L2: usage exists exactly when its limits are present and none of its eight
counts is negative, and it holds the counts and the limits it was given. So
every warning reads a limit that exists.
-/
theorem Usage.make_some_iff {retainedBindings retainedViews activeViews retainedCeremonies deliveryMaterials
    maxActiveViewsPerBinding maxCeremoniesPerBinding anonymousBindings : Int} {limits : Option Limits}
    {usage : Usage} :
    Usage.make retainedBindings retainedViews activeViews retainedCeremonies deliveryMaterials
        maxActiveViewsPerBinding maxCeremoniesPerBinding anonymousBindings limits = some usage ↔
      limits = some usage.limits ∧
        usage = { retainedBindings, retainedViews, activeViews, retainedCeremonies, deliveryMaterials,
                  maxActiveViewsPerBinding, maxCeremoniesPerBinding, anonymousBindings,
                  limits := usage.limits } ∧
        usage.Valid := by
  cases limits with
  | none => simp [Usage.make]
  | some present =>
    unfold Usage.make
    simp only
    split
    · rename_i valid
      constructor
      · intro h; cases h; exact ⟨rfl, rfl, valid⟩
      · rintro ⟨same, equal, _⟩
        cases same
        rw [equal]
    · rename_i invalid
      constructor
      · intro h; cases h
      · rintro ⟨same, equal, valid⟩
        cases same
        rw [equal] at valid
        exact absurd valid invalid

/-- L2: usage without limits is refused, whatever its counts are. -/
theorem Usage.make_missing {retainedBindings retainedViews activeViews retainedCeremonies deliveryMaterials
    maxActiveViewsPerBinding maxCeremoniesPerBinding anonymousBindings : Int} :
    Usage.make retainedBindings retainedViews activeViews retainedCeremonies deliveryMaterials
      maxActiveViewsPerBinding maxCeremoniesPerBinding anonymousBindings none = none := rfl

/-- L2 in numbers: a usage that exists has no negative count, `activeViews`, which has no limit, included. -/
theorem Usage.counts_of_made {retainedBindings retainedViews activeViews retainedCeremonies deliveryMaterials
    maxActiveViewsPerBinding maxCeremoniesPerBinding anonymousBindings : Int} {limits : Option Limits}
    {usage : Usage}
    (made : Usage.make retainedBindings retainedViews activeViews retainedCeremonies deliveryMaterials
      maxActiveViewsPerBinding maxCeremoniesPerBinding anonymousBindings limits = some usage) :
    0 ≤ retainedBindings ∧ 0 ≤ retainedViews ∧ 0 ≤ activeViews ∧ 0 ≤ retainedCeremonies ∧
      0 ≤ deliveryMaterials ∧ 0 ≤ maxActiveViewsPerBinding ∧ 0 ≤ maxCeremoniesPerBinding ∧
      0 ≤ anonymousBindings := by
  obtain ⟨_, equal, valid⟩ := Usage.make_some_iff.mp made
  rw [equal] at valid
  exact valid

/--
L2: a warning exists exactly when its resource is present, it uses no less
than nothing and its limit is above zero, and it holds what it was given.
-/
theorem Warning.make_some_iff {resource : Option Resource} {used limit : Int} {warning : Warning} :
    Warning.make resource used limit = some warning ↔
      resource = some warning.resource ∧ warning.used = used ∧ warning.limit = limit ∧ 0 ≤ used ∧ 0 < limit := by
  cases resource with
  | none => simp [Warning.make]
  | some present =>
    unfold Warning.make
    simp only
    split
    · rename_i valid
      constructor
      · intro h; cases h; exact ⟨rfl, rfl, rfl, valid⟩
      · rintro ⟨same, sameUsed, sameLimit, _⟩
        cases warning
        simp only [Option.some.injEq] at same sameUsed sameLimit
        subst same sameUsed sameLimit
        rfl
    · rename_i invalid
      constructor
      · intro h; cases h
      · rintro ⟨_, _, _, positive⟩
        exact absurd positive invalid

/-- L2: each resource prints as the name of its count. -/
theorem Resource.name_eq :
    Resource.retainedBindings.name = "retainedBindings" ∧ Resource.anonymousBindings.name = "anonymousBindings" ∧
      Resource.retainedViews.name = "retainedViews" ∧ Resource.retainedCeremonies.name = "retainedCeremonies" ∧
      Resource.deliveryMaterials.name = "deliveryMaterials" ∧
      Resource.activeViewsPerBinding.name = "activeViewsPerBinding" ∧
      Resource.ceremoniesPerBinding.name = "ceremoniesPerBinding" :=
  ⟨rfl, rfl, rfl, rfl, rfl, rfl, rfl⟩

/--
L2: every warning that `warnings` builds for a usage that exists, with valid
limits, is one that the warning's constructor accepts. So the constructor
inside `warnings` never throws there.
-/
theorem warnings_construct {usage : Usage} (valid : usage.Valid) (limits : usage.limits.Valid) :
    ∀ resource ∈ usage.resources, Warning.make (some resource.1) resource.2.1 resource.2.2 =
      some { resource := resource.1, used := resource.2.1, limit := resource.2.2 } := by
  intro resource inside
  obtain ⟨bindings, views, _, ceremonies, materials, perBindingViews, perBindingCeremonies, anonymous⟩ := valid
  obtain ⟨ceremonyLimit, perBindingLimit, bindingLimit, viewLimit, activeLimit, materialLimit, _, _, anonymousLimit,
    _, _⟩ := limits
  simp only [Usage.resources, List.mem_cons, List.mem_nil_iff, or_false] at inside
  rcases inside with rfl | rfl | rfl | rfl | rfl | rfl | rfl <;>
    simp [Warning.make, Warning.Valid, *]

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
