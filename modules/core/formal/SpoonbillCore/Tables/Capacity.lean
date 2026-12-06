import SpoonbillCore.Capacity
import SpoonbillCore.Records
import SpoonbillCore.Tables.Codec

/-! # Tables of the limits, the retention policy and the capacity warnings -/

namespace SpoonbillCore.Tables

open Capacity

/-- The defaults of `BrowserPersistenceLimits`. -/
def defaultLimits : Limits :=
  { retainedCeremonies := 32768, ceremoniesPerBinding := 16, retainedBindings := 32768,
    retainedViews := 131072, activeViewsPerBinding := 16, deliveryMaterials := 1024, maxDeliveries := 3,
    pendingJobs := 256, ceremonySeconds := 120, deliverySeconds := 60, anonymousBindings := 1024 }

def limitsText (limits : Limits) : List String :=
  [long limits.retainedCeremonies, long limits.ceremoniesPerBinding, long limits.retainedBindings,
    long limits.retainedViews, long limits.activeViewsPerBinding, long limits.deliveryMaterials,
    long limits.maxDeliveries, long limits.pendingJobs, long limits.ceremonySeconds,
    long limits.deliverySeconds, long limits.anonymousBindings]

/-- The five windows of a retention policy, comma-separated. -/
def retentionText (retention : Retention) : String :=
  ",".intercalate [long retention.idleBindingSeconds, long retention.idleViewSeconds,
    long retention.historySeconds, long retention.maxSessionSeconds, long retention.workIntervalSeconds]

/-- The defaults of `BrowserRetentionPolicy`. -/
def defaultRetention : Retention :=
  { idleBindingSeconds := 600, idleViewSeconds := 3600, historySeconds := 120, maxSessionSeconds := 86400,
    workIntervalSeconds := 30 }

/-- `limits`: the eleven limits and the retention policy, then what the constructor built. -/
def limitsRow (limits : Limits) (retention : Option Retention) : String :=
  row (["limits"] ++ limitsText limits ++ [nullable retentionText retention,
    orThrows (fun made => ",".intercalate (limitsText made.1) ++ "/" ++ retentionText made.2)
      (limits.make retention)])

/-- The eight counts of a usage, in the order of its constructor. -/
def usageCounts (usage : Usage) : List Int :=
  [usage.retainedBindings, usage.retainedViews, usage.activeViews, usage.retainedCeremonies,
    usage.deliveryMaterials, usage.maxActiveViewsPerBinding, usage.maxCeremoniesPerBinding, usage.anonymousBindings]

/-- The `BrowserPersistenceUsage` constructor of eight counts, in its order, and the limits. -/
def usageOf (counts : List Int) (limits : Option Limits) : Option Usage :=
  Usage.make (counts.getD 0 0) (counts.getD 1 0) (counts.getD 2 0) (counts.getD 3 0) (counts.getD 4 0)
    (counts.getD 5 0) (counts.getD 6 0) (counts.getD 7 0) limits

/-- `usage`: the eight counts and the limits, then what the constructor built. -/
def usageRow (counts : List Int) (limits : Option Limits) : String :=
  row (["usage"] ++ counts.map long ++ [nullable (fun present => ",".intercalate (limitsText present)) limits,
    orThrows (fun (made : Usage) =>
        ",".intercalate ((usageCounts made).map long) ++ "/" ++ ",".intercalate (limitsText made.limits))
      (usageOf counts limits)])

/-- A resource as the decoder names it: the name of its case. -/
def resourceCase : Resource → String
  | .retainedBindings => "RetainedBindings"
  | .anonymousBindings => "AnonymousBindings"
  | .retainedViews => "RetainedViews"
  | .retainedCeremonies => "RetainedCeremonies"
  | .deliveryMaterials => "DeliveryMaterials"
  | .activeViewsPerBinding => "ActiveViewsPerBinding"
  | .ceremoniesPerBinding => "CeremoniesPerBinding"

/-- Every resource, in the order of the enumeration. -/
def resourcesInOrder : List Resource :=
  [.retainedBindings, .anonymousBindings, .retainedViews, .retainedCeremonies, .deliveryMaterials,
    .activeViewsPerBinding, .ceremoniesPerBinding]

/-- A warning: `name:used:limit:exhausted`. -/
def warningText (warning : Warning) : String :=
  s!"{warning.resource.name}:{long warning.used}:{long warning.limit}:{bool (exhausted warning.used warning.limit)}"

/-- A text: `s`, its number, `x`, its length. -/
def subjectText (value : Text) : String := s!"s{value.n}x{value.length}"

/-- A stamp: its subject, its two versions and its expiry, separated by `:`. -/
def stampText (stamp : Records.Stamp) : String :=
  ":".intercalate [subjectText stamp.subject, long stamp.securityVersion, long stamp.policyVersion,
    time stamp.expiresAt]

def challengeText (challenge : Records.Challenge) : String :=
  ":".intercalate [subjectText challenge.subject, long challenge.credentialVersion,
    long challenge.policyVersion, subjectText challenge.reference]

/-- The warnings: `name:used:limit:exhausted` for each, comma-separated. -/
def warningsText (warnings : List (Resource × Int × Int)) : String :=
  ",".intercalate (warnings.map fun warning =>
    s!"{warning.1.name}:{long warning.2.1}:{long warning.2.2}:{bool (exhausted warning.2.1 warning.2.2)}")

def capacity : Array String := Id.run do
  let mut out := #[]
  let percents : List Int := [-1, 0, 1, 50, 80, 99, 100, 101]
  -- One count for all eight counts and one limit for all seven resources. A negative count is
  -- refused by the constructor, before any warning.
  for limit in ([1, 2, 3, 7, 16, 100, 1024, 32768, maxInt] : List Int) do
    let limits : Limits :=
      { defaultLimits with
        retainedCeremonies := limit, ceremoniesPerBinding := limit, retainedBindings := limit,
        retainedViews := limit, activeViewsPerBinding := limit, deliveryMaterials := limit,
        anonymousBindings := limit }
    for atPercent in percents do
      let warnAt := threshold limit atPercent
      for used in ([minLong, -1, 0, 1, warnAt - 1, warnAt, warnAt + 1, limit - 1, limit, limit + 1,
          maxLong] : List Int) do
        out := out.push (row ["warnings", long used, long limit, long atPercent,
          orThrows warningsText ((usageOf (List.replicate 8 used) (some limits)).bind (·.warnings atPercent))])
  -- A count of its own for each resource, against the default limits: the names and their order.
  -- The active views have no limit: none of their counts warns, and a negative one is refused.
  let eachRow (counts : List Int) : String :=
    row (["warningsEach"] ++ counts.map long ++
      [orThrows warningsText ((usageOf counts (some defaultLimits)).bind (·.warnings 80))])
  for step in ([0, 1, 2, 3, 4, 5, 6, 7] : List Nat) do
    let pick (index : Nat) (limit : Int) : Int := if index = step then limit else 0
    out := out.push (eachRow [pick 0 32768, pick 1 131072, 0, pick 2 32768, pick 3 1024, pick 4 16, pick 5 16,
      pick 6 1024])
  for active in ([maxLong, -1] : List Int) do
    out := out.push (eachRow [0, 0, active, 0, 0, 0, 0, 0])
  -- A negative count in each place alone is refused.
  for place in List.range 8 do
    out := out.push (eachRow ((List.replicate 8 0).set place (-1)))
  -- A limit of its own for each resource. One resource at a time stands just below its threshold
  -- and at it, so a warning that read another resource's limit would start at another count.
  let distinct : Limits :=
    { defaultLimits with
      retainedCeremonies := 10, ceremoniesPerBinding := 20, retainedBindings := 30, retainedViews := 40,
      activeViewsPerBinding := 50, deliveryMaterials := 60, anonymousBindings := 70 }
  let distinctRow (counts : List Int) (limits : Limits) (atPercent : Int) : String :=
    row (["warningsDistinct"] ++ counts.map long ++ limitsText limits ++
      [long atPercent, orThrows warningsText ((usageOf counts (some limits)).bind (·.warnings atPercent))])
  for atPercent in ([50, 80, 100] : List Int) do
    for step in ([0, 1, 2, 3, 4, 5, 6] : List Nat) do
      for offset in ([-1, 0] : List Int) do
        let pick (index : Nat) (limit : Int) : Int :=
          if index = step then threshold limit atPercent + offset else 0
        out := out.push (distinctRow
          [pick 0 30, pick 1 40, 0, pick 2 10, pick 3 60, pick 4 50, pick 5 20, pick 6 70] distinct atPercent)
  -- One limit alone, and the percentage alone. Each limit takes a second value beside the
  -- same counts: a warning that read the first limit would still start at the first threshold.
  -- A limit without a count changes no warning. At the threshold of 80 percent, a warning at
  -- 100 percent has not started.
  -- The counts of the rows above: one resource at its threshold under `distinct`, the others at zero.
  let atThreshold (step : Nat) (atPercent : Int) : List Int :=
    let pick (index : Nat) (limit : Int) : Int := if index = step then threshold limit atPercent else 0
    [pick 0 30, pick 1 40, 0, pick 2 10, pick 3 60, pick 4 50, pick 5 20, pick 6 70]
  for limits in ([
      { distinct with retainedCeremonies := 110 }, { distinct with ceremoniesPerBinding := 120 },
      { distinct with retainedBindings := 130 }, { distinct with retainedViews := 140 },
      { distinct with activeViewsPerBinding := 150 }, { distinct with deliveryMaterials := 160 },
      { distinct with maxDeliveries := distinct.maxDeliveries + 1 },
      { distinct with pendingJobs := distinct.pendingJobs + 1 },
      { distinct with ceremonySeconds := distinct.ceremonySeconds + 1 },
      { distinct with deliverySeconds := distinct.deliverySeconds + 1 },
      { distinct with anonymousBindings := 170 }] : List Limits) do
    for atPercent in ([50, 80, 100] : List Int) do
      for step in ([0, 1, 2, 3, 4, 5, 6] : List Nat) do
        out := out.push (distinctRow (atThreshold step atPercent) limits atPercent)
  for step in ([0, 1, 2, 3, 4, 5, 6] : List Nat) do
    out := out.push (distinctRow (atThreshold step 80) distinct 100)
  -- The active views have no limit: their count decides only by its sign, which the constructor checks.
  out := out.push (distinctRow ((atThreshold 0 80).set 2 (-1)) distinct 80)
  -- A warning by its constructor: each resource, and a missing one; a use at and below zero; a
  -- limit at, below and above zero.
  for resource in (none :: resourcesInOrder.map some : List (Option Resource)) do
    for used in ([-1, 0, 1, maxLong] : List Int) do
      for limit in ([-1, 0, 1, maxInt] : List Int) do
        out := out.push (row ["capacityWarning", nullable resourceCase resource, long used, long limit,
          orThrows warningText (Warning.make resource used limit)])
  -- Each resource prints the name of its count.
  for resource in resourcesInOrder do
    out := out.push (row ["resourceName", resourceCase resource, resource.name])
  -- Each limit at zero, at one and negative, the others at their default.
  for value in ([0, 1, -1] : List Int) do
    for limits in ([
        { defaultLimits with retainedCeremonies := value }, { defaultLimits with ceremoniesPerBinding := value },
        { defaultLimits with retainedBindings := value }, { defaultLimits with retainedViews := value },
        { defaultLimits with activeViewsPerBinding := value }, { defaultLimits with deliveryMaterials := value },
        { defaultLimits with maxDeliveries := value }, { defaultLimits with pendingJobs := value },
        { defaultLimits with ceremonySeconds := value }, { defaultLimits with deliverySeconds := value },
        { defaultLimits with anonymousBindings := value }] : List Limits) do
      -- The limits that exist are the ones that were given, each in its own place.
      out := out.push (limitsRow limits (some defaultRetention))
  -- The retention policy that the limits keep: each window alone takes a second value, and a
  -- missing policy is refused.
  out := out.push (limitsRow defaultLimits (some defaultRetention))
  for index in ([0, 1, 2, 3, 4] : List Nat) do
    let pick (position : Nat) (standard : Int) : Int := if position = index then standard + 1 else standard
    out := out.push (limitsRow defaultLimits
      (some ⟨pick 0 600, pick 1 3600, pick 2 120, pick 3 86400, pick 4 30⟩))
  out := out.push (limitsRow defaultLimits none)
  -- The usage that exists holds its counts and its limits, each in its own place; missing limits
  -- are refused. Each count and each limit alone takes a second value.
  let counts : List Int := [1, 2, 3, 4, 5, 6, 7, 8]
  out := out.push (usageRow counts (some defaultLimits))
  for index in List.range 8 do
    out := out.push (usageRow (counts.set index (counts[index]! + 10)) (some defaultLimits))
    -- A negative count in each place alone is refused, with the limits present.
    out := out.push (usageRow (counts.set index (-1)) (some defaultLimits))
  for limits in ([
      { defaultLimits with retainedCeremonies := 32769 }, { defaultLimits with ceremoniesPerBinding := 17 },
      { defaultLimits with retainedBindings := 32769 }, { defaultLimits with retainedViews := 131073 },
      { defaultLimits with activeViewsPerBinding := 17 }, { defaultLimits with deliveryMaterials := 1025 },
      { defaultLimits with maxDeliveries := 4 }, { defaultLimits with pendingJobs := 257 },
      { defaultLimits with ceremonySeconds := 121 }, { defaultLimits with deliverySeconds := 61 },
      { defaultLimits with anonymousBindings := 1025 }] : List Limits) do
    out := out.push (usageRow counts (some limits))
  out := out.push (usageRow counts none)
  -- Each retention window at its bounds, the others at their default.
  for value in ([0, 1, oneYear, oneYear + 1, -1] : List Int) do
    for index in ([0, 1, 2, 3, 4] : List Nat) do
      let pick (position : Nat) (standard : Int) : Int := if position = index then value else standard
      let windows : List Int := [pick 0 600, pick 1 3600, pick 2 120, pick 3 86400, pick 4 30]
      out := out.push (row (["retention"] ++ windows.map long ++
        [orThrows retentionText
          (Retention.make (pick 0 600) (pick 1 3600) (pick 2 120) (pick 3 86400) (pick 4 30))]))
  -- The two records of `BrowserModels.scala` that check a subject, a reference and versions. A
  -- text may be missing.
  let texts : List (Option Text) := [some ⟨1, 7⟩, none, some ⟨0, 0⟩, some ⟨1, 1⟩, some ⟨1, 256⟩, some ⟨1, 257⟩]
  let versions : List Int := [0, -1, 7, maxLong]
  for subject in texts do
    for first in versions do
      for second in versions do
        -- A principal that exists gives its stamp: the two versions differ in most rows, so a
        -- stamp that exchanged them would show. A missing expiry is refused.
        for expiresAt in ([some 600, none, some 601] : List (Option Int)) do
          out := out.push (row ["hostPrincipal", nullable subjectText subject, long first, long second,
            nullable time expiresAt,
            orThrows stampText ((Records.HostPrincipal.make subject first second expiresAt).map (·.stamp))])
          -- The stamp checks itself: its constructor, and a stored stamp read back where the
          -- constructor builds one.
          out := out.push (row ["hostPrincipalStamp", nullable subjectText subject, long first, long second,
            nullable time expiresAt, orThrows stampText (Records.Stamp.make subject first second expiresAt)])
          out := out.push (row ["reconstituteStamp", nullable subjectText subject, long first, long second,
            nullable time expiresAt, found stampText (Records.Stamp.reconstitute subject first second expiresAt)])
        for reference in texts do
          out := out.push (row ["browserChallenge", nullable subjectText subject, long first,
            long second, nullable subjectText reference,
            orThrows challengeText (Records.Challenge.make subject first second reference)])
          -- A stored challenge is read back where the constructor builds one, and is none elsewhere.
          out := out.push (row ["reconstituteChallenge", nullable subjectText subject, long first,
            long second, nullable subjectText reference,
            found challengeText (Records.Challenge.reconstitute subject first second reference)])
  -- A principal of a stamp: a missing stamp is refused, a present one is kept. A stamp, and one
  -- that differs from it in each value alone, so a principal that kept another value would show.
  for stamp in ([none, Records.Stamp.make (some ⟨1, 7⟩) 0 1 (some 600), Records.Stamp.make (some ⟨2, 9⟩) 0 1 (some 600),
      Records.Stamp.make (some ⟨1, 7⟩) 3 1 (some 600), Records.Stamp.make (some ⟨1, 7⟩) 0 4 (some 600),
      Records.Stamp.make (some ⟨1, 7⟩) 0 1 (some 601)] : List (Option Records.Stamp)) do
    out := out.push (row ["principalOfStamp", nullable stampText stamp,
      orThrows (fun (made : Records.HostPrincipal) => stampText made.stamp) (Records.HostPrincipal.ofStamp stamp)])
  return out

end SpoonbillCore.Tables
