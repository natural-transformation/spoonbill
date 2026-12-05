import SpoonbillCore.InvocationDecision
import SpoonbillCore.OperationAuthorization
import SpoonbillCore.Tables.Codec

/-! # Tables of `InvocationDecisionMachine` and `OperationAuthorization` -/

namespace SpoonbillCore.Tables

open InvocationDecision OperationAuthorization

def policy : ReservationPolicy → String
  | .releaseAfterDefiniteFailure => "ReleaseAfterDefiniteFailure"
  | .consumeOnAttempt => "ConsumeOnAttempt"

def recordState : RecordState → String
  | .missing => "Missing"
  | .inProgress => "InProgress"
  | .unknown => "Unknown"
  | .committed => "Committed"
  | .notCommitted => "NotCommitted"

def rejection : Rejection → String
  | .invalidDefinition => "InvalidDefinition"
  | .invocationConflict => "InvocationConflict"
  | .expired => "Expired"
  | .notPrepared => "NotPrepared"

def invocationDecision : Array String := Id.run do
  let mut out := #[]
  let policies : List (Option ReservationPolicy) :=
    [none, some .releaseAfterDefiniteFailure, some .consumeOnAttempt]
  let states : List (Option RecordState) :=
    [none, some .missing, some .inProgress, some .unknown, some .committed, some .notCommitted]
  let instants : List (Option Int) := [none, some 9, some 10, some 11]
  for intent in [true, false] do
    out := out.push (row ["exact", bool intent, found rejection (exact intent)])
    for value in policies do
      out := out.push (row ["definition", bool intent, nullable policy value,
        found rejection (definition intent value)])
  for expiresAt in instants do
    for now in instants do
      out := out.push (row ["fresh", nullable time expiresAt, nullable time now,
        found rejection (fresh expiresAt now)])
  for state in states do
    out := out.push (row ["executePrepared", nullable recordState state,
      found rejection (executePrepared state)])
    out := out.push (row ["settle", nullable recordState state,
      match settle state with
      | .keepOutcome => "KeepOutcome"
      | .recordNotCommitted => "RecordNotCommitted"])
  return out

def invalidation : Invalidation → String
  | .expired => "Expired"
  | .revoked => "Revoked"
  | .burned => "Burned"

def authorizationError : AuthorizationError → String
  | .bindingMismatch => "BindingMismatch"
  | .expired => "Expired"
  | .revoked => "Revoked"
  | .burned => "Burned"
  | .competingInvocation => "CompetingInvocation"
  | .notReserved => "NotReserved"
  | .alreadyCommitted => "AlreadyCommitted"
  | .reconciliationRequired => "ReconciliationRequired"
  | .missingInvocation => "MissingInvocation"

def decision : Decision → String
  | .acquired => "Acquired"
  | .inProgress => "InProgress"
  | .unknown => "Unknown"
  | .committed => "Committed"

/-- A binding: its six values, comma-separated. -/
def operationBinding (value : Binding) : String :=
  ",".intercalate [nullable uuid value.subjectId, nullable uuid value.realmId, nullable uuid value.sessionId,
    long value.securityGeneration, nullable uuid value.purpose, nullable uuid value.resourceScope]

/-- A state as the JVM passes it: `A`, `R:owner:mark`, `U:owner:mark`, `C:owner` or `I:reason`. -/
def rawGrantState : RawState → String
  | .available => "A"
  | .reserved owner mark => s!"R:{nullable uuid owner}:{rawOption invalidation mark}"
  | .unknown owner mark => s!"U:{nullable uuid owner}:{rawOption invalidation mark}"
  | .committed owner => s!"C:{nullable uuid owner}"
  | .invalidated reason => s!"I:{nullable invalidation reason}"

def grant (value : Grant) : String :=
  "|".intercalate [uuid value.id, operationBinding value.binding, time value.expiresAt, policy value.policy,
    rawGrantState value.state.raw]

def definitionText (value : Definition) : String :=
  "|".intercalate [nullable uuid value.id, nullable operationBinding value.binding,
    nullable time value.expiresAt, nullable policy value.policy]

def baseBinding : Binding :=
  { subjectId := some ⟨1⟩, realmId := some ⟨2⟩, sessionId := some ⟨3⟩, securityGeneration := 0,
    purpose := some ⟨4⟩, resourceScope := some ⟨5⟩ }

/-- A complete binding, each binding that misses one value, and one with a negative generation. -/
def rawBindings : List (Option Binding) :=
  [some baseBinding, none, some { baseBinding with subjectId := none },
    some { baseBinding with realmId := none }, some { baseBinding with sessionId := none },
    some { baseBinding with purpose := none }, some { baseBinding with resourceScope := none },
    some { baseBinding with securityGeneration := -1 },
    some { baseBinding with securityGeneration := maxLong }]

/-- Each binding that differs from `baseBinding` in exactly one value. -/
def otherBindings : List Binding :=
  [{ baseBinding with subjectId := some ⟨31⟩ }, { baseBinding with realmId := some ⟨32⟩ },
    { baseBinding with sessionId := some ⟨33⟩ }, { baseBinding with securityGeneration := 1 },
    { baseBinding with purpose := some ⟨34⟩ }, { baseBinding with resourceScope := some ⟨35⟩ }]

/-- The definition that a grant was issued from. -/
def ownDefinition (value : Grant) : Definition :=
  { id := some value.id, binding := some value.binding, expiresAt := some value.expiresAt,
    policy := some value.policy }

/--
No definition, the grant's own, and each definition that differs from its own
in exactly one value: a comparison that skipped one value would match it.
-/
def definitionsNear (value : Grant) : List (Option Definition) :=
  let own := ownDefinition value
  let otherPolicy : ReservationPolicy :=
    match value.policy with
    | .releaseAfterDefiniteFailure => .consumeOnAttempt
    | .consumeOnAttempt => .releaseAfterDefiniteFailure
  [none, some own, some { own with id := none }, some { own with id := some ⟨value.id.n + 1⟩ },
    some { own with binding := none }, some { own with binding := some { value.binding with purpose := none } },
    some { own with expiresAt := none }, some { own with expiresAt := some (value.expiresAt + 1) },
    some { own with policy := none }, some { own with policy := some otherPolicy }] ++
    otherBindings.map fun binding => some { own with binding := some binding }

/-- The state with another owner, where a state has one. -/
def otherOwner : State → State
  | .reserved _ mark => .reserved ⟨8⟩ mark
  | .unknown _ mark => .unknown ⟨8⟩ mark
  | .committed _ => .committed ⟨8⟩
  | state => state

/--
Each way a grant differs from itself in one value alone: its id, one value of
its binding, its expiry and its owner. The second expiry and the second owner
are values that the rows present, so a changed grant is also accepted once.
-/
def grantChanges : List (Grant → Grant) :=
  [fun value => { value with id := ⟨19⟩ }, fun value => { value with expiresAt := 11 },
    fun value => { value with state := otherOwner value.state }] ++
    otherBindings.map fun binding value => { value with binding }

def operationAuthorization : Array String := Id.run do
  let mut out := #[]
  let marks : List (Option Invalidation) := [none, some .expired, some .revoked, some .burned]
  let states : List State :=
    [.available] ++ marks.map (State.reserved ⟨7⟩) ++ marks.map (State.unknown ⟨7⟩) ++
      [.committed ⟨7⟩, .invalidated .expired, .invalidated .revoked, .invalidated .burned]
  let policies : List ReservationPolicy := [.releaseAfterDefiniteFailure, .consumeOnAttempt]
  -- The first grant in each state and with each policy, and beside it each grant that differs
  -- from it in one value alone. So no row holds a value that every other row holds too.
  -- Each grant comes with the first one that it stands beside.
  let grants : List (Grant × Grant) :=
    policies.flatMap fun grantPolicy =>
      states.flatMap fun state =>
        let first : Grant := { id := ⟨9⟩, binding := baseBinding, expiresAt := 10, policy := grantPolicy, state }
        (first :: (grantChanges.map (· first)).filter (· ≠ first)).map fun value => (first, value)
  let presented : List (Option Binding) :=
    [some baseBinding, none, some { baseBinding with purpose := none }] ++ otherBindings.map some
  let invocations : List (Option Uuid) := [none, some ⟨7⟩, some ⟨8⟩]
  let instants : List (Option Int) := [none, some 9, some 10, some 11]
  let definitions : List (Option Definition) :=
    none :: ((([some ⟨9⟩, none, some ⟨10⟩] : List (Option Uuid)).flatMap fun id =>
      rawBindings.flatMap fun binding =>
        ([some 10, none, some 11] : List (Option Int)).flatMap fun expiresAt =>
          ([none, some .releaseAfterDefiniteFailure, some .consumeOnAttempt] :
            List (Option ReservationPolicy)).map fun grantPolicy =>
              some ({ id, binding, expiresAt, policy := grantPolicy } : Definition)))
  let rawMarks : List (RawOption Invalidation) := [.null, .none, .some none, .some (some .revoked)]
  let rawStates : List (Option RawState) :=
    [none, some .available, some (.committed none), some (.committed (some ⟨7⟩)),
      some (.invalidated none), some (.invalidated (some .burned))] ++
      (([none, some ⟨7⟩] : List (Option Uuid)).flatMap fun owner =>
        rawMarks.flatMap fun mark => [some (.reserved owner mark), some (.unknown owner mark)]) ++
      -- Another owner, another reason and another mark, each alone.
      [some (.committed (some ⟨8⟩)), some (.invalidated (some .expired)),
        some (.reserved (some ⟨8⟩) (.some (some .revoked))), some (.unknown (some ⟨8⟩) (.some (some .revoked))),
        some (.reserved (some ⟨7⟩) (.some (some .expired))), some (.unknown (some ⟨7⟩) (.some (some .expired)))]
  -- A definition with each binding that differs from the first in one value alone, under each
  -- policy: only a grant that is consumed on its attempt has a burned form.
  let nearDefinitions : List (Option Definition) :=
    otherBindings.flatMap fun other =>
      policies.map fun grantPolicy =>
        some { id := some ⟨9⟩, binding := some other, expiresAt := some 10, policy := some grantPolicy }
  for definition in definitions ++ nearDefinitions do
    out := out.push (row ["create", nullable definitionText definition, orThrows grant (create definition)])
    out := out.push (row ["burnedConditional", nullable definitionText definition,
      found grant (burnedConditional definition)])
  for id in ([some ⟨9⟩, none] : List (Option Uuid)) do
    for binding in rawBindings do
      for expiresAt in ([some 10, none] : List (Option Int)) do
        for grantPolicy in ([some .consumeOnAttempt, none] : List (Option ReservationPolicy)) do
          for state in rawStates do
            out := out.push (row ["reconstitute", nullable uuid id, nullable operationBinding binding,
              nullable time expiresAt, nullable policy grantPolicy, nullable rawGrantState state,
              found grant (reconstitute id binding expiresAt grantPolicy state)])
            -- The constructor, as the case-class mirror calls it: it refuses what `reconstitute` refuses.
            out := out.push (row ["construct", nullable uuid id, nullable operationBinding binding,
              nullable time expiresAt, nullable policy grantPolicy, nullable rawGrantState state,
              orThrows grant (reconstitute id binding expiresAt grantPolicy state)])
  -- One value alone. The id, the expiry, the policy and each value of the binding take a
  -- second value here, beside the first values of the others, for a grant that is available.
  for (id, binding, expiresAt, grantPolicy) in
      ([(some ⟨19⟩, some baseBinding, some 10, some .consumeOnAttempt),
        (some ⟨9⟩, some baseBinding, some 11, some .consumeOnAttempt),
        (some ⟨9⟩, some baseBinding, some 10, some .releaseAfterDefiniteFailure)] ++
        otherBindings.map fun binding => (some ⟨9⟩, some binding, some 10, some .consumeOnAttempt) :
        List (Option Uuid × Option Binding × Option Int × Option ReservationPolicy)) do
    out := out.push (row ["reconstitute", nullable uuid id, nullable operationBinding binding,
      nullable time expiresAt, nullable policy grantPolicy, nullable rawGrantState (some .available),
      found grant (reconstitute id binding expiresAt grantPolicy (some .available))])
    out := out.push (row ["construct", nullable uuid id, nullable operationBinding binding,
      nullable time expiresAt, nullable policy grantPolicy, nullable rawGrantState (some .available),
      orThrows grant (reconstitute id binding expiresAt grantPolicy (some .available))])
  for (first, value) in grants do
    out := out.push (row ["revoke", grant value, grant value.revoke])
    -- A changed grant is also asked about the definition of the first one, which it no longer matches.
    for definition in definitionsNear value ++ (if value = first then [] else [some (ownDefinition first)]) do
      out := out.push (row ["matchesDefinition", grant value, nullable definitionText definition,
        bool (value.matchesDefinition definition)])
    for invocation in invocations do
      out := out.push (row ["commit", grant value, nullable uuid invocation,
        except authorizationError grant (value.commit invocation)])
      out := out.push (row ["markUnknown", grant value, nullable uuid invocation,
        except authorizationError grant (value.markUnknown invocation)])
      for now in instants do
        out := out.push (row ["release", grant value, nullable uuid invocation, nullable time now,
          except authorizationError grant (value.release invocation now)])
        out := out.push (row ["reconcileNotCommitted", grant value, nullable uuid invocation,
          nullable time now, except authorizationError grant (value.reconcileNotCommitted invocation now)])
        for binding in presented do
          out := out.push (row ["reserve", grant value, nullable operationBinding binding,
            nullable uuid invocation, nullable time now,
            except authorizationError (fun result => s!"{grant result.1}#{decision result.2}")
              (value.reserve binding invocation now)])
  return out

end SpoonbillCore.Tables
