import SpoonbillCore.BrowserReplacement
import SpoonbillCore.Tables.Ceremony

/-! # Table of the replacement attempt, its reservation and recovery -/

namespace SpoonbillCore.Tables

open BrowserReplacement
open BrowserCeremony (Record Challenge)

def availability : Availability → String
  | .deliveryAvailable => "DeliveryAvailable"
  | .activationAvailable => "ActivationAvailable"
  | .unavailable => "Unavailable"
  | .alreadyActive => "AlreadyActive"

/-- One part of a scope: `ok` or `bad` for its syntax, and its number. -/
def scopePart (part : ScopePart) : String := if part.wellFormed then s!"ok{part.n}" else s!"bad{part.n}"

def rawScope (scope : RawScope) : String :=
  s!"{nullable scopePart scope.realm}~{nullable scopePart scope.cookieNamespace}"

def host (value : Principal) : String :=
  s!"h:{text value.subject}:{long value.securityVersion}:{long value.policyVersion}:{time value.expiresAt}"

def authority (value : Authority) : String :=
  ";".intercalate [nullable digest value.bindingKey, long value.generation, rawOption uuid value.sessionId,
    rawOption host value.host]

def predecessor (value : Predecessor) : String :=
  "!".intercalate [nullable rawScope value.scope, nullable authority value.authority,
    nullable digest value.credentialHash, bool value.viewFence]

def successor (value : Successor) : String :=
  "!".intercalate [nullable uuid value.sessionId, nullable digest value.credentialHash,
    nullable host value.principal, nullable time value.expiresAt]

/-- A reservation: its ceremony, predecessor, successor and deadline, joined by `&`. -/
def reservation (value : Reservation) : String :=
  "&".intercalate [ceremonyRecord value.ceremony, predecessor value.rawPredecessor,
    successor value.rawSuccessor, time value.expiresAt]

/-- Each value with its position; position 0 is the base value. -/
def indexed {α : Type} (values : List α) : List (Nat × α) :=
  (values.foldl (fun (state : Nat × List (Nat × α)) value => (state.1 + 1, (state.1, value) :: state.2))
    (0, [])).2.reverse

def baseChallenge : Challenge :=
  { subject := ⟨1, 7⟩, credentialVersion := 11, policyVersion := 2, reference := ⟨2, 5⟩ }

/-- The admitted ceremony of the base attempt. -/
def baseCeremony : Record :=
  { id := ⟨⟨4⟩⟩, completionId := ⟨5⟩, bindingKey := ⟨1⟩, generation := 3, purpose := ⟨1, 7⟩,
    expiresAt := 120, challenge := some baseChallenge, phase := .admitted }

def baseHost : Principal :=
  { subject := ⟨1, 7⟩, securityVersion := 7, policyVersion := 2, expiresAt := 600, valid := by decide }

def baseAuthority : Authority :=
  { bindingKey := some ⟨1⟩, generation := 3, sessionId := .some (some ⟨3⟩), host := .some (some baseHost) }

def baseScope : RawScope := { realm := some ⟨1, true⟩, cookieNamespace := some ⟨2, true⟩ }

def basePredecessor : Predecessor :=
  { scope := some baseScope, authority := some baseAuthority, credentialHash := some ⟨2⟩, viewFence := true }

def basePrincipal : Principal := { baseHost with securityVersion := 8, policyVersion := 3, valid := by decide }

def baseSuccessor : Successor :=
  { sessionId := some ⟨6⟩, credentialHash := some ⟨3⟩, principal := some basePrincipal, expiresAt := some 300 }

/-- The base ceremony in `phase`, and each way a ceremony can differ from it. -/
def ceremonyChoices (phase : BrowserCeremony.Phase) : List (Option Record) :=
  let base := { baseCeremony with phase }
  [some base, none, some { base with phase := .begun, challenge := none },
    some { base with phase := .challenged }, some { base with phase := .admitted },
    some { base with phase := .committed }, some { base with phase := .notCommitted },
    some { base with bindingKey := ⟨9⟩ }, some { base with generation := 4 },
    some { base with challenge := none },
    some { base with challenge := some { baseChallenge with subject := ⟨9, 7⟩ } },
    some { base with challenge := some { baseChallenge with policyVersion := 3 } },
    some { base with expiresAt := 30 }, some { base with expiresAt := 0 },
    -- The values that no rule compares, each alone: a factory that kept the first would lose them.
    some { base with id := ⟨⟨54⟩⟩ }, some { base with completionId := ⟨55⟩ },
    some { base with purpose := ⟨2, 7⟩ },
    some { base with challenge := some { baseChallenge with credentialVersion := 12 } },
    some { base with challenge := some { baseChallenge with reference := ⟨4, 5⟩ } }]

def authorityChoices : List (Option Authority) :=
  [none, some { baseAuthority with bindingKey := none }, some { baseAuthority with bindingKey := some ⟨9⟩ },
    some { baseAuthority with generation := -1 }, some { baseAuthority with generation := 4 },
    some { baseAuthority with sessionId := .null }, some { baseAuthority with sessionId := .none },
    some { baseAuthority with sessionId := .some none },
    some { baseAuthority with sessionId := .some (some ⟨6⟩) },
    some { baseAuthority with host := .null }, some { baseAuthority with host := .none },
    some { baseAuthority with host := .some none },
    -- The shortest subject. It is accepted with the same subject for the successor and no challenge.
    some { baseAuthority with host := .some (some { baseHost with subject := ⟨1, 1⟩, valid := by decide }) },
    some { baseAuthority with host := .some (some { baseHost with subject := ⟨1, 256⟩, valid := by decide }) },
    some { baseAuthority with host := .some (some { baseHost with subject := ⟨9, 7⟩, valid := by decide }) },
    -- The first version of each kind. A challenge names the policy version, so the second one
    -- is accepted together with the ceremony that has no challenge.
    some { baseAuthority with host := .some (some { baseHost with securityVersion := 0, valid := by decide }) },
    some { baseAuthority with host := .some (some { baseHost with policyVersion := 0, valid := by decide }) },
    -- A policy version above the challenge's: the challenge was issued under an older policy.
    -- The successor's version is no weaker, so only the challenge refuses this one.
    some { baseAuthority with host := .some (some { baseHost with policyVersion := 3, valid := by decide }) },
    some { baseAuthority with host := .some (some { baseHost with expiresAt := 0 }) }]

def predecessorChoices : List (Option Predecessor) :=
  [some basePredecessor, none, some { basePredecessor with scope := none },
    some { basePredecessor with scope := some { baseScope with realm := none } },
    some { basePredecessor with scope := some { baseScope with cookieNamespace := some ⟨2, false⟩ } },
    some { basePredecessor with scope := some { baseScope with realm := some ⟨9, true⟩ } },
    some { basePredecessor with credentialHash := none },
    some { basePredecessor with credentialHash := some ⟨3⟩ },
    some { basePredecessor with viewFence := false }] ++
    authorityChoices.map fun value => some { basePredecessor with authority := value }

def successorChoices : List (Option Successor) :=
  [some baseSuccessor, none, some { baseSuccessor with sessionId := none },
    some { baseSuccessor with sessionId := some ⟨3⟩ }, some { baseSuccessor with credentialHash := none },
    some { baseSuccessor with credentialHash := some ⟨2⟩ }, some { baseSuccessor with principal := none },
    some { baseSuccessor with principal := some { basePrincipal with subject := ⟨9, 7⟩, valid := by decide } },
    -- The subjects at the length bound: the same text as the predecessor's host of that length.
    some { baseSuccessor with principal := some { basePrincipal with subject := ⟨1, 256⟩, valid := by decide } },
    some { baseSuccessor with principal := some { basePrincipal with subject := ⟨1, 1⟩, valid := by decide } },
    some { baseSuccessor with principal := some { basePrincipal with securityVersion := 6, valid := by decide } },
    some { baseSuccessor with principal := some { basePrincipal with securityVersion := 7, valid := by decide } },
    some { baseSuccessor with principal := some { basePrincipal with policyVersion := 1, valid := by decide } },
    some { baseSuccessor with principal := some { basePrincipal with expiresAt := 200 } },
    some { baseSuccessor with expiresAt := none }, some { baseSuccessor with expiresAt := some 0 },
    some { baseSuccessor with expiresAt := some 30 },
    -- The two bounds that hold with equality: the predecessor's policy version, and a principal
    -- that expires together with the session.
    some { baseSuccessor with principal := some { basePrincipal with policyVersion := 2, valid := by decide } },
    some { baseSuccessor with principal := some { basePrincipal with expiresAt := 300 } },
    -- A session that expires exactly at the base deadline of 60.
    some { baseSuccessor with expiresAt := some 60 }]

/-- One row of `recover`: a stored reservation, what was observed, and the model's answer. -/
def recoverRow (value : Reservation) (scope : Option RawScope) (bindingKey : Option Digest)
    (observed : Option BrowserSlot.Slot) (current : RawOption Principal)
    (supplied : RawOption Digest) (material : Bool) (deliveries : Int) (now : Option Int) : String :=
  row (["recover", ceremonyRecord value.ceremony, predecessor value.rawPredecessor, successor value.rawSuccessor,
    time value.expiresAt, nullable rawScope scope, nullable digest bindingKey, nullable slot observed,
    rawOption host current, rawOption digest supplied, bool material, long deliveries, nullable time now,
    except ceremonyError availability
      (value.recover scope bindingKey observed current supplied material deliveries now)])

/--
The slots that recovery may observe for a reservation: at the captured
generation, one below, one and two above, and at zero; with nobody current,
the predecessor, the successor or another session; and with no reservation,
this one, or one that differs from it in its ceremony, its successor or its
deadline. Only valid slots: Scala reads them back with `reconstitute`.
-/
def observedSlots (value : Reservation) : List BrowserSlot.Slot :=
  let held := value.held
  let reservations : List (Option BrowserSlot.SlotReservation) :=
    [none, some held, some { held with ceremony := ⟨⟨99⟩⟩ }, some { held with successor := ⟨99⟩ },
      some { held with expiresAt := held.expiresAt + 1 }]
  (([value.generation, value.generation - 1, ladd value.generation 1, ladd value.generation 2, 0] : List Int).flatMap
    fun generation =>
      ([none, some value.predecessorSession, some value.successorSession, some ⟨99⟩] : List (Option Uuid)).flatMap
        fun current => reservations.map fun reservation =>
          ({ generation, current, reservation } : BrowserSlot.Slot)).filter fun observed => decide observed.Valid

/--
Each stored reservation that differs from the first one in one value alone.
Only what `reconstitute` accepts is kept: a reservation is consistent, so some
of its values cannot differ alone. Those differ together, in every place that
holds them.
-/
def nearReservations : List Reservation :=
  let committed : Record := { baseCeremony with phase := .committed }
  let ceremonies : List Record :=
    [{ committed with id := ⟨⟨54⟩⟩ }, { committed with completionId := ⟨55⟩ }, { committed with bindingKey := ⟨9⟩ },
      { committed with generation := 4 }, { committed with purpose := ⟨2, 7⟩ }, { committed with expiresAt := 130 },
      { committed with challenge := some { baseChallenge with subject := ⟨9, 7⟩ } },
      { committed with challenge := some { baseChallenge with credentialVersion := 12 } },
      { committed with challenge := some { baseChallenge with policyVersion := 3 } },
      { committed with challenge := some { baseChallenge with reference := ⟨4, 5⟩ } }]
  let hosts : List Principal :=
    [{ baseHost with subject := ⟨9, 7⟩, valid := by decide }, { baseHost with securityVersion := 6, valid := by decide },
      { baseHost with policyVersion := 1, valid := by decide }, { baseHost with expiresAt := 700 }]
  let withHost (changed : Principal) : Predecessor :=
    { basePredecessor with authority := some { baseAuthority with host := .some (some changed) } }
  let predecessors : List Predecessor :=
    [{ basePredecessor with scope := some { baseScope with realm := some ⟨9, true⟩ } },
      { basePredecessor with scope := some { baseScope with cookieNamespace := some ⟨9, true⟩ } },
      { basePredecessor with credentialHash := some ⟨9⟩ }, { basePredecessor with viewFence := false },
      { basePredecessor with authority := some { baseAuthority with bindingKey := some ⟨9⟩ } },
      { basePredecessor with authority := some { baseAuthority with generation := 4 } },
      { basePredecessor with authority := some { baseAuthority with sessionId := .some (some ⟨9⟩) } }] ++
      hosts.map withHost
  let principals : List Principal :=
    [{ basePrincipal with subject := ⟨9, 7⟩, valid := by decide }, { basePrincipal with securityVersion := 9, valid := by decide },
      { basePrincipal with policyVersion := 4, valid := by decide }, { basePrincipal with expiresAt := 700 }]
  let successors : List Successor :=
    [{ baseSuccessor with sessionId := some ⟨9⟩ }, { baseSuccessor with credentialHash := some ⟨9⟩ },
      { baseSuccessor with expiresAt := some 310 }] ++
      principals.map fun changed => { baseSuccessor with principal := some changed }
  let stored (ceremony : Record) (captured : Predecessor) (next : Successor) (expiresAt : Int) :=
    reconstitute (some ⟨some ceremony, some captured⟩) (some next) (some expiresAt)
  -- Values that a reservation holds in two or three places, changed in all of them: the binding
  -- key, the generation, the subject, and the policy version that the challenge names.
  let together : List (Option Reservation) :=
    [stored { committed with bindingKey := ⟨9⟩ }
        { basePredecessor with authority := some { baseAuthority with bindingKey := some ⟨9⟩ } } baseSuccessor 60,
      stored { committed with generation := 4 }
        { basePredecessor with authority := some { baseAuthority with generation := 4 } } baseSuccessor 60,
      stored { committed with challenge := some { baseChallenge with subject := ⟨9, 7⟩ } }
        (withHost { baseHost with subject := ⟨9, 7⟩, valid := by decide })
        { baseSuccessor with principal := some { basePrincipal with subject := ⟨9, 7⟩, valid := by decide } } 60,
      stored { committed with challenge := some { baseChallenge with policyVersion := 3 } }
        (withHost { baseHost with policyVersion := 3, valid := by decide }) baseSuccessor 60]
  (ceremonies.map (stored · basePredecessor baseSuccessor 60) ++
    predecessors.map (stored committed · baseSuccessor 60) ++
    successors.map (stored committed basePredecessor · 60) ++
    [stored committed basePredecessor baseSuccessor 59] ++ together).filterMap id

def browserReplacement : Array String := Id.run do
  let mut out := #[]
  let deadlines : List (Option Int) := [some 60, none, some 0, some 120, some 121, some 300, some 301]
  let instants : List (Option Int) := [some 0, none, some 59, some 60, some 120, some 600]
  -- `prepare`: the base attempt and every input that differs from it in at most two places.
  for (ceremonyAt, ceremony) in indexed (ceremonyChoices .admitted) do
    for (predecessorAt, captured) in indexed predecessorChoices do
      for (successorAt, next) in indexed successorChoices do
        for (flagAt, authorized) in indexed [false, true] do
          for (deadlineAt, expiresAt) in indexed deadlines do
            for (nowAt, now) in indexed instants do
              let changed := [ceremonyAt, predecessorAt, successorAt, flagAt, deadlineAt, nowAt].filter (· ≠ 0)
              if changed.length ≤ 2 then
                out := out.push (row ["prepare", nullable ceremonyRecord ceremony,
                  nullable predecessor captured, nullable successor next, bool authorized,
                  nullable time expiresAt, nullable time now,
                  except ceremonyError reservation
                    (prepare { ceremony, predecessor := captured } next authorized expiresAt now)])
  -- The subject stands in three places: the challenge, the captured host and the successor.
  -- Another subject is accepted only when all three name it, which no row above does. Each
  -- subject comes with no challenge, and with a challenge of its own where a challenge can
  -- hold it.
  -- A subject that no stamp accepts stands in no host: the stamp refuses it itself, as the rows of
  -- `hostPrincipalStamp` show.
  for subject in ([⟨1, 1⟩, ⟨1, 256⟩, ⟨9, 7⟩] : List Text) do
    let own : List (Option Challenge) :=
      if 0 < subject.length ∧ subject.length ≤ 256 then [some { baseChallenge with subject }] else []
    let host := Records.Stamp.make (some subject) baseHost.securityVersion baseHost.policyVersion (some baseHost.expiresAt)
    let principal := Records.Stamp.make (some subject) basePrincipal.securityVersion basePrincipal.policyVersion
      (some basePrincipal.expiresAt)
    for bound in none :: own do
      let ceremony : Option Record := some { baseCeremony with challenge := bound }
      let captured : Option Predecessor :=
        some { basePredecessor with authority := some { baseAuthority with host := .some host } }
      let next : Option Successor := some { baseSuccessor with principal }
      out := out.push (row ["prepare", nullable ceremonyRecord ceremony, nullable predecessor captured,
        nullable successor next, bool false, nullable time (some 60), nullable time (some 0),
        except ceremonyError reservation
          (prepare { ceremony, predecessor := captured } next false (some 60) (some 0))])
  -- `reconstitute`: every stored ceremony, predecessor, successor and deadline.
  out := out.push (row ["reconstituteMissingAttempt", nullable successor (some baseSuccessor),
    nullable time (some 60), found reservation (reconstitute none (some baseSuccessor) (some 60))])
  for ceremony in ceremonyChoices .committed do
    for captured in predecessorChoices do
      for next in successorChoices do
        for expiresAt in deadlines do
          out := out.push (row ["reconstitute", nullable ceremonyRecord ceremony,
            nullable predecessor captured, nullable successor next, nullable time expiresAt,
            found reservation (reconstitute (some { ceremony, predecessor := captured }) next expiresAt)])
  -- The constructor, as the case-class mirror calls it: it refuses what `reconstitute` refuses.
  -- Each part differs alone from a reservation that both accept.
  let committed : Option Record := some { baseCeremony with phase := .committed }
  let constructed (ceremony : Option Record) (captured : Option Predecessor) (next : Option Successor)
      (expiresAt : Option Int) : String :=
    row ["construct", nullable ceremonyRecord ceremony, nullable predecessor captured, nullable successor next,
      nullable time expiresAt,
      orThrows reservation (reconstitute (some { ceremony, predecessor := captured }) next expiresAt)]
  out := out.push (row ["constructMissingAttempt", nullable successor (some baseSuccessor),
    nullable time (some 60), orThrows reservation (reconstitute none (some baseSuccessor) (some 60))])
  for ceremony in ceremonyChoices .committed do
    out := out.push (constructed ceremony (some basePredecessor) (some baseSuccessor) (some 60))
  for captured in predecessorChoices do
    out := out.push (constructed committed captured (some baseSuccessor) (some 60))
  for next in successorChoices do
    out := out.push (constructed committed (some basePredecessor) next (some 60))
  for expiresAt in deadlines do
    out := out.push (constructed committed (some basePredecessor) (some baseSuccessor) expiresAt)
  -- `recover`: one reservation in the middle of the generations, one at the last generation, and
  -- one just before it, whose successor is active at the last generation. And the first with a
  -- deadline of 30, so that the times between 30 and 60 tell the stored deadline from another.
  let middle : Attempt :=
    ⟨some { baseCeremony with phase := .committed }, some basePredecessor⟩
  let stored : List (Option Reservation) :=
    reconstitute (some middle) (some baseSuccessor) (some 60) ::
      reconstitute (some middle) (some baseSuccessor) (some 30) ::
      ([maxLong - 1, maxLong] : List Int).map fun generation =>
        reconstitute
          (some ⟨some { baseCeremony with phase := .committed, generation },
            some { basePredecessor with authority := some { baseAuthority with generation } }⟩)
          (some baseSuccessor) (some 60)
  -- One value alone. Each reservation that differs from the first in one value is asked with
  -- what was observed for the first: the slot that the first reserved and the one its activation
  -- left, the predecessor current without a reservation, each credential, and the times around
  -- the two deadlines. A decision that read the first reservation's value in place of the stored
  -- one would answer as for the first.
  for first in (stored.take 1).filterMap id do
    let firstSlots : List BrowserSlot.Slot :=
      [⟨first.generation, some first.predecessorSession, some first.held⟩,
        ⟨ladd first.generation 1, some first.successorSession, none⟩,
        ⟨first.generation, some first.predecessorSession, none⟩]
    for value in nearReservations do
      for observed in firstSlots do
        for current in ([.none, .some (some first.successorPrincipal)] : List (RawOption Principal)) do
          for supplied in ([.none, .some (some first.predecessorCredential),
              .some (some first.successorCredential)] : List (RawOption Digest)) do
            for now in ([some 0, some 59, some 60, some 299, some 300] : List (Option Int)) do
              out := out.push (recoverRow value (some first.scope.raw) (some first.bindingKey) (some observed)
                current supplied true 1 now)
  for value in stored.filterMap id do
    -- The slot that this reservation holds. A reservation at the last generation holds none, as no
    -- slot is reserved there; its rows observe the anonymous slot at that generation instead. The
    -- refusals that these rows ask about come before the slot is read.
    let reserved : BrowserSlot.Slot := ⟨value.generation, some value.predecessorSession, some value.held⟩
    let pending : BrowserSlot.Slot := if decide reserved.Valid then reserved else ⟨value.generation, none, none⟩
    let sameScope := some value.scope.raw
    let sameBinding := some value.bindingKey
    let recovered := recoverRow value
    let credentials : List (RawOption Digest) :=
      [.none, .some (some value.predecessorCredential), .some (some value.successorCredential)]
    -- Who is refused: the scope, the binding and the supplied credential.
    for scope in ([sameScope, none, some { value.scope.raw with realm := some ⟨9, true⟩ },
        some { value.scope.raw with cookieNamespace := some ⟨9, true⟩ },
        some { value.scope.raw with realm := none },
        some { value.scope.raw with cookieNamespace := some ⟨value.scope.cookieNamespace, false⟩ }] :
        List (Option RawScope)) do
      for bindingKey in ([sameBinding, none, some ⟨9⟩] : List (Option Digest)) do
        for supplied in credentials ++ ([.null, .some none, .some (some ⟨9⟩)] : List (RawOption Digest)) do
          out := out.push (recovered scope bindingKey (some pending) (.some (some value.successorPrincipal))
            supplied true 1 (some 0))
    -- Observations that are missing or hold a missing value.
    for observed in ([none, some pending] : List (Option BrowserSlot.Slot)) do
      for current in ([.null, .none, .some none, .some (some value.successorPrincipal)] :
          List (RawOption Principal)) do
        for supplied in credentials do
          for deliveries in ([1, 0, -1, 2147483647] : List Int) do
            out := out.push (recovered sameScope sameBinding observed current supplied true deliveries (some 0))
    -- The current principal, with each of its values changed alone: it is then not the successor's.
    -- Each is a stamp that its constructor builds.
    let principal := value.successorPrincipal
    let changed (subject : Text) (securityVersion policyVersion : Int) : Option Principal :=
      Records.Stamp.make (some subject) securityVersion policyVersion (some principal.expiresAt)
    for current in ([changed ⟨9, 7⟩ principal.securityVersion principal.policyVersion,
        changed principal.subject (principal.securityVersion + 1) principal.policyVersion,
        changed principal.subject principal.securityVersion (principal.policyVersion + 1),
        some { principal with expiresAt := value.successorPrincipal.expiresAt + 1 }] : List (Option Principal)) do
      for supplied in credentials do
        out := out.push (recovered sameScope sameBinding (some pending) (.some current) supplied true 1
          (some 0))
    -- What is available: the slot as observed, the credential, the material and the time.
    for observed in observedSlots value do
      for current in ([.none, .some (some value.successorPrincipal),
          .some (Records.Stamp.make (some value.successorPrincipal.subject) value.successorPrincipal.securityVersion 4
            (some value.successorPrincipal.expiresAt))] :
          List (RawOption Principal)) do
        for supplied in credentials do
          for material in [true, false] do
            for deliveries in ([1, 0] : List Int) do
              for now in ([some 0, some 59, some 60, some 299, some 300, none] : List (Option Int)) do
                out := out.push (recovered sameScope sameBinding (some observed) current
                  supplied material deliveries now)
  return out

end SpoonbillCore.Tables
