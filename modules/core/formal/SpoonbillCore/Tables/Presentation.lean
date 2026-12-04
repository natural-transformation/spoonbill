import SpoonbillCore.SensitivePresentation
import SpoonbillCore.Tables.Codec

/-! # Table of `SensitivePresentation` -/

namespace SpoonbillCore.Tables

open SensitivePresentation

def sensitiveError : SensitiveError → String
  | .invalidName => "InvalidName"
  | .invalidDeadline => "InvalidDeadline"
  | .wrongBinding => "WrongBinding"
  | .deadlineExceeded => "DeadlineExceeded"
  | .notExpired => "NotExpired"
  | .invalidTransition => "InvalidTransition"
  | .closed => "Closed"

def clearReason : ClearReason → String
  | .requested => "Requested"
  | .replaced => "Replaced"
  | .navigation => "Navigation"
  | .expired => "Expired"
  | .disconnected => "Disconnected"
  | .revoked => "Revoked"
  | .deliveryFailed => "DeliveryFailed"

def disclosureOutcome : DisclosureOutcome → String
  | .notSent => "NotSent"
  | .uncertain => "Uncertain"
  | .browserProcessed => "BrowserProcessed"

def presentationPhase : SensitivePresentation.Phase → String
  | .prepared => "Prepared"
  | .emitted => "Emitted"
  | .browserAcknowledged => "BrowserAcknowledged"
  | .closed reason outcome => s!"Closed:{clearReason reason}:{disclosureOutcome outcome}"

/-- A phase as the JVM passes it: `null`, or a closed phase with `null` for a missing part. -/
def rawPresentationPhase : RawPhase → String
  | .missing => "null"
  | .prepared => "Prepared"
  | .emitted => "Emitted"
  | .browserAcknowledged => "BrowserAcknowledged"
  | .closed reason outcome => s!"Closed:{nullable clearReason reason}:{nullable disclosureOutcome outcome}"

/-- A presentation binding: its four ids, comma-separated. -/
def presentationBinding (value : SensitivePresentation.Binding) : String :=
  ",".intercalate [nullable uuid value.connectionId, nullable uuid value.regionId,
    nullable uuid value.presentationId, nullable uuid value.audience]

def presentation (value : Presentation) : String :=
  "|".intercalate [presentationBinding value.binding, uuid value.purpose, time value.issuedAt,
    time value.expiresAt, presentationPhase value.phase]

def firstPresentationBinding : SensitivePresentation.Binding :=
  { connectionId := some ⟨1⟩, regionId := some ⟨2⟩, presentationId := some ⟨3⟩, audience := some ⟨4⟩ }

def sensitivePresentation : Array String := Id.run do
  let mut out := #[]
  let reasons : List ClearReason :=
    [.requested, .replaced, .navigation, .expired, .disconnected, .revoked, .deliveryFailed]
  let outcomes : List DisclosureOutcome := [.notSent, .uncertain, .browserProcessed]
  let phases : List SensitivePresentation.Phase :=
    [.prepared, .emitted, .browserAcknowledged] ++
      (([.requested, .expired] : List ClearReason).flatMap fun reason => outcomes.map (.closed reason))
  let presentations : List Presentation :=
    phases.map fun presentationPhase' =>
      ({ binding := firstPresentationBinding, purpose := ⟨5⟩, issuedAt := 100, expiresAt := 200,
          phase := presentationPhase' } : Presentation)
  let bindings : List (Option SensitivePresentation.Binding) :=
    [some firstPresentationBinding, none, some { firstPresentationBinding with connectionId := none },
      some { firstPresentationBinding with regionId := none },
      some { firstPresentationBinding with presentationId := none },
      some { firstPresentationBinding with audience := none },
      some { firstPresentationBinding with audience := some ⟨44⟩ }]
  let instants : List (Option Int) := [none, some 99, some 100, some 150, some 199, some 200, some 201]
  -- A lifetime of exactly five minutes is allowed; one nanosecond more is not.
  let deadlines : List (Option Int) :=
    [none, some 99, some 100, some 101, some (100 + maximumLifetime), some (101 + maximumLifetime)]
  for binding in bindings do
    for purpose in ([some ⟨5⟩, none] : List (Option Uuid)) do
      for issuedAt in ([some 100, none] : List (Option Int)) do
        for expiresAt in deadlines do
          out := out.push (row ["prepare", nullable presentationBinding binding, nullable uuid purpose,
            nullable time issuedAt, nullable time expiresAt,
            except sensitiveError presentation (prepare binding purpose issuedAt expiresAt)])
  -- The constructor, as Java code can call it: it refuses what `prepare` refuses, and a phase
  -- with a missing part.
  let rawPhases : List RawPhase :=
    [.prepared, .emitted, .browserAcknowledged, .closed (some .requested) (some .notSent), .missing,
      .closed none (some .notSent), .closed (some .requested) none]
  for binding in bindings do
    for purpose in ([some ⟨5⟩, none] : List (Option Uuid)) do
      for issuedAt in ([some 100, none] : List (Option Int)) do
        for expiresAt in deadlines do
          for rawPhase in rawPhases do
            out := out.push (row ["construct", nullable presentationBinding binding, nullable uuid purpose,
              nullable time issuedAt, nullable time expiresAt, rawPresentationPhase rawPhase,
              orThrows presentation (construct binding purpose issuedAt expiresAt rawPhase)])
  for value in presentations do
    for reason in none :: reasons.map some do
      out := out.push (row ["clear", presentation value, nullable clearReason reason,
        orThrows presentation (value.clear reason)])
    for now in instants do
      out := out.push (row ["expire", presentation value, nullable time now,
        except sensitiveError presentation (value.expire now)])
      for binding in bindings do
        out := out.push (row ["emitted", presentation value, nullable presentationBinding binding,
          nullable time now, except sensitiveError presentation (value.emitted binding now)])
        out := out.push (row ["acknowledge", presentation value, nullable presentationBinding binding,
          nullable time now, except sensitiveError presentation (value.acknowledge binding now)])
  return out

end SpoonbillCore.Tables
