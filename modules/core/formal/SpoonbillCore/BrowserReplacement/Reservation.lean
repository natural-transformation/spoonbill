import SpoonbillCore.BrowserReplacement
import SpoonbillCore.BrowserCeremony.Invariants

/-!
# Session replacement: reservations

Whatever `prepare` and `reconstitute` accept is a valid reservation, and what
every valid reservation guarantees.
-/

namespace SpoonbillCore.BrowserReplacement

open Deadlines
open BrowserSlot (CeremonyId RawCeremonyId Handoff Slot)
open BrowserCeremony (Record Phase Challenge CeremonyError)

/-! ## I1: whatever the checks accept is a valid reservation -/

/-- What `consistent` returns: the ceremony it was given, the deadline, and the checked facts. -/
theorem consistent_some {ceremony : Option Record} {predecessor : Option Predecessor}
    {successor : Option Successor} {expiresAt : Time} {facts : Reservation}
    (ok : consistent ceremony predecessor successor expiresAt = some facts) :
    ceremony = some facts.ceremony ∧ facts.expiresAt = expiresAt ∧ facts.Complete ∧ facts.Consistent ∧
      predecessor = some facts.rawPredecessor ∧ successor = some facts.rawSuccessor := by
  unfold consistent at ok
  split at ok
  · rename_i record captured next
    split at ok
    · rename_i rawScope authority predecessorCredential scopeEq authorityEq credentialEq
      split at ok
      · rename_i scope bindingKey predecessorSession host cleanEq bindingEq sessionEq hostEq
        split at ok
        · rename_i predecessorHost successorSession successorCredential principal successorExpiresAt
            hostPresent successorSessionEq successorCredentialEq principalEq successorExpiresEq
          split at ok
          · rename_i successorPrincipal principalPresent
            simp only at ok
            split at ok
            · rename_i checked
              cases ok
              refine ⟨rfl, rfl, checked.2.1, checked.2.2, ?_, ?_⟩
              · obtain ⟨capturedScope, capturedAuthority, capturedCredential, fence⟩ := captured
                simp only at scopeEq authorityEq credentialEq checked
                subst scopeEq authorityEq credentialEq
                obtain ⟨authorityBinding, authorityGeneration, authoritySession, authorityHost⟩ := authority
                simp only at bindingEq sessionEq hostEq
                subst bindingEq sessionEq hostEq
                obtain ⟨realm, cookieNamespace⟩ := rawScope
                obtain ⟨hostSubject, hostSecurity, hostPolicy, hostExpires⟩ := host
                simp only [RawScope.clean] at cleanEq
                simp only [Host.present] at hostPresent
                cases realm <;> cases cookieNamespace <;> simp at cleanEq
                cases hostSubject <;> cases hostExpires <;> simp at hostPresent
                rename_i realmPart namespacePart subject expires
                obtain ⟨realmN, realmOk⟩ := realmPart
                obtain ⟨namespaceN, namespaceOk⟩ := namespacePart
                simp only at cleanEq
                obtain ⟨⟨rfl, rfl⟩, rfl⟩ := cleanEq
                subst hostPresent
                simp [Reservation.rawPredecessor, Scope.raw, Principal.raw, checked.1]
              · obtain ⟨nextSession, nextCredential, nextPrincipal, nextExpires⟩ := next
                simp only at successorSessionEq successorCredentialEq principalEq successorExpiresEq
                subst successorSessionEq successorCredentialEq principalEq successorExpiresEq
                obtain ⟨subject, security, policy, expires⟩ := principal
                simp only [Host.present] at principalPresent
                cases subject <;> cases expires <;> simp at principalPresent
                subst principalPresent
                simp [Reservation.rawSuccessor, Principal.raw]
            · cases ok
          · cases ok
        · cases ok
      · cases ok
    · cases ok
  · cases ok

/-- The other direction: complete and consistent facts are what `consistent` returns for their raw form. -/
theorem consistent_of_facts (facts : Reservation) (complete : facts.Complete)
    (agrees : facts.Consistent) :
    consistent (some facts.ceremony) (some facts.rawPredecessor) (some facts.rawSuccessor) facts.expiresAt =
      some facts := by
  simp [consistent, Reservation.rawPredecessor, Reservation.rawSuccessor, Scope.raw, Principal.raw,
    RawScope.clean, Host.present, complete, agrees]

/-- `reconstitute` returns valid reservations only. -/
theorem reconstitute_some {attempt : Option Attempt} {successor : Option Successor}
    {expiresAt : Option Time} {reservation : Reservation}
    (ok : reconstitute attempt successor expiresAt = some reservation) :
    reservation.Valid ∧ expiresAt = some reservation.expiresAt ∧
      attempt = some { ceremony := some reservation.ceremony, predecessor := some reservation.rawPredecessor } ∧
      successor = some reservation.rawSuccessor := by
  unfold reconstitute at ok
  split at ok
  · rename_i given deadline
    split at ok
    · rename_i facts checked
      split at ok
      · rename_i bounds
        cases ok
        obtain ⟨ceremony, deadlineEq, complete, agrees, predecessor, next⟩ := consistent_some checked
        refine ⟨⟨complete, agrees, bounds.1, by rw [deadlineEq]; exact bounds.2.1,
          by rw [deadlineEq]; exact bounds.2.2⟩, by rw [deadlineEq], ?_, next⟩
        obtain ⟨givenCeremony, givenPredecessor⟩ := given
        simp only at ceremony predecessor
        rw [ceremony, predecessor]
      · cases ok
    · cases ok
  · cases ok

/-- Every valid reservation reads back as itself. -/
theorem reconstitute_of_valid {reservation : Reservation} (valid : reservation.Valid) :
    reconstitute (some { ceremony := some reservation.ceremony, predecessor := some reservation.rawPredecessor })
      (some reservation.rawSuccessor) (some reservation.expiresAt) = some reservation := by
  unfold reconstitute
  simp only
  rw [consistent_of_facts reservation valid.1 valid.2.1]
  simp only
  rw [if_pos ⟨valid.2.2.1, valid.2.2.2.1, valid.2.2.2.2⟩]

/--
I1 and I2: what a successful `prepare` has checked. The reservation is valid,
so its constructor never refuses it. It holds the attempt's ceremony, now
committed, and the attempt was admitted, its predecessor's principal live, and
every deadline still ahead.
-/
theorem prepare_ok {attempt : Attempt} {successor : Option Successor} {authorized : Bool}
    {expiresAt now : Option Time} {reservation : Reservation}
    (ok : prepare attempt successor authorized expiresAt now = .ok reservation) :
    reservation.Valid ∧ authorized = false ∧
      (∃ admitted, attempt.ceremony = some admitted ∧ admitted.phase = .admitted ∧
        reservation.ceremony = { admitted with phase := .committed }) ∧
      attempt.predecessor = some reservation.rawPredecessor ∧
      successor = some reservation.rawSuccessor ∧ expiresAt = some reservation.expiresAt ∧
      before now (some reservation.predecessorHost.expiresAt) = true ∧
      before now (some reservation.expiresAt) = true := by
  unfold prepare at ok
  split at ok
  · cases ok
  · rename_i notUsed
    split at ok
    · cases ok
    · rename_i deadline
      split at ok
      · cases ok
      · rename_i facts checked
        split at ok
        · cases ok
        · rename_i allowed
          split at ok
          · cases ok
          · rename_i ahead
            split at ok
            · cases ok
            · rename_i committed commit
              cases ok
              obtain ⟨ceremony, deadlineEq, complete, agrees, predecessor, next⟩ := consistent_some checked
              obtain ⟨admitted, committedEq⟩ := BrowserCeremony.committed_ok_iff.mp commit
              subst committedEq
              have hostLive : before now (some facts.predecessorHost.expiresAt) = true := by
                cases live : before now (some facts.predecessorHost.expiresAt) with
                | true => rfl
                | false => exact absurd (.inl live) allowed
              have unauthorized : authorized = false := by
                cases flag : authorized with
                | false => rfl
                | true => exact absurd (.inr flag) allowed
              have deadlineLive : before now (some deadline) = true := by
                cases live : before now (some deadline) with
                | true => rfl
                | false => exact absurd (.inr (.inr (.inl live))) ahead
              have ceremonyBound : deadline ≤ facts.ceremony.expiresAt := by
                apply Classical.byContradiction
                intro late
                exact ahead (.inr (.inr (.inr (.inl (by omega)))))
              have successorBound : deadline ≤ facts.successorExpiresAt := by
                apply Classical.byContradiction
                intro late
                exact ahead (.inr (.inr (.inr (.inr (by omega)))))
              refine ⟨⟨complete, agrees, rfl, ?_, ?_⟩, unauthorized, ⟨facts.ceremony, ceremony, admitted, rfl⟩,
                predecessor, next, by rw [deadlineEq], hostLive, by rw [deadlineEq]; exact deadlineLive⟩
              · show facts.expiresAt ≤ facts.ceremony.expiresAt
                rw [deadlineEq]; exact ceremonyBound
              · show facts.expiresAt ≤ facts.successorExpiresAt
                rw [deadlineEq]; exact successorBound

/-- `reconstitute` rebuilds what `prepare` built. -/
theorem reconstitute_of_prepare {attempt : Attempt} {successor : Option Successor} {authorized : Bool}
    {expiresAt now : Option Time} {reservation : Reservation}
    (ok : prepare attempt successor authorized expiresAt now = .ok reservation) :
    reconstitute (some { ceremony := some reservation.ceremony, predecessor := attempt.predecessor })
      successor expiresAt = some reservation := by
  obtain ⟨valid, _, _, predecessor, next, deadline, _⟩ := prepare_ok ok
  rw [predecessor, next, deadline]
  exact reconstitute_of_valid valid

/-- I5: a ceremony that is present and not admitted is `Used`, before anything else is read. -/
theorem prepare_used_first {attempt : Attempt} {ceremony : Record} (present : attempt.ceremony = some ceremony)
    (other : ceremony.phase ≠ .admitted) (successor : Option Successor) (authorized : Bool)
    (expiresAt now : Option Time) : prepare attempt successor authorized expiresAt now = .error .used := by
  unfold prepare
  rw [if_pos ⟨ceremony, present, other⟩]

/--
I2: a ceremony prepares at most one reservation. `prepare` commits the
ceremony, and whatever the committed record becomes, `prepare` answers `Used`.
So a provider that stores the committed record with the reservation never
holds two reservations for one ceremony.
-/
theorem prepare_once {attempt : Attempt} {successor : Option Successor} {authorized : Bool}
    {expiresAt now : Option Time} {reservation : Reservation}
    (ok : prepare attempt successor authorized expiresAt now = .ok reservation) {later : Record}
    (history : Star BrowserCeremony.Step reservation.ceremony later) (predecessor : Option Predecessor)
    (next : Option Successor) (nextAuthorized : Bool) (nextExpiresAt nextNow : Option Time) :
    prepare ⟨some later, predecessor⟩ next nextAuthorized nextExpiresAt nextNow = .error .used := by
  have committed := BrowserCeremony.history_committed_final history (prepare_ok ok).1.2.2.1
  exact prepare_used_first rfl (by rw [committed]; decide) _ _ _ _

/-- I5: a missing ceremony, predecessor, successor, deadline or time never prepares a reservation. -/
theorem prepare_needs_every_input {attempt : Attempt} {successor : Option Successor} {authorized : Bool}
    {expiresAt now : Option Time} {reservation : Reservation}
    (ok : prepare attempt successor authorized expiresAt now = .ok reservation) :
    attempt.ceremony ≠ none ∧ attempt.predecessor ≠ none ∧ successor ≠ none ∧ expiresAt ≠ none ∧
      now ≠ none := by
  obtain ⟨_, _, ⟨_, ceremony, _⟩, predecessor, next, deadline, _, live⟩ := prepare_ok ok
  refine ⟨by simp [ceremony], by simp [predecessor], by simp [next], by simp [deadline], ?_⟩
  intro missing
  rw [missing] at live
  simp at live

/-! ## I3 and I4: what every reservation guarantees -/

/-- The handoff deadline never outlives the ceremony, the successor session or the successor's principal. -/
theorem deadline_bounds {reservation : Reservation} (valid : reservation.Valid) :
    reservation.expiresAt ≤ reservation.ceremony.expiresAt ∧
      reservation.expiresAt ≤ reservation.successorExpiresAt ∧
      reservation.expiresAt ≤ reservation.successorPrincipal.expiresAt := by
  have principal := valid.2.1.2.2.2.2.2.2.2.2
  exact ⟨valid.2.2.2.1, valid.2.2.2.2, by have := valid.2.2.2.2; omega⟩

/-- The successor is another session of the same subject, with another credential and no weaker versions. -/
theorem successor_differs {reservation : Reservation} (valid : reservation.Valid) :
    reservation.successorSession ≠ reservation.predecessorSession ∧
      reservation.successorCredential ≠ reservation.predecessorCredential ∧
      reservation.successorPrincipal.subject = reservation.predecessorHost.subject ∧
      reservation.predecessorHost.securityVersion ≤ reservation.successorPrincipal.securityVersion ∧
      reservation.predecessorHost.policyVersion ≤ reservation.successorPrincipal.policyVersion := by
  obtain ⟨_, _, _, subject, session, credential, security, policy, _⟩ := valid.2.1
  exact ⟨session, credential, subject, security, policy⟩

/-- The ceremony of a reservation was begun for the captured binding and generation. -/
theorem ceremony_matches {reservation : Reservation} (valid : reservation.Valid) :
    reservation.ceremony.bindingKey = reservation.bindingKey ∧
      reservation.ceremony.generation = reservation.generation ∧
      reservation.ceremony.phase = .committed :=
  ⟨valid.2.1.1, valid.2.1.2.1, valid.2.2.1⟩

/--
A challenge of the ceremony names the captured predecessor: its subject and
its policy version. A challenge for another subject, or one that was issued
under another policy version, belongs to no reservation.
-/
theorem challenge_names_predecessor {reservation : Reservation} (valid : reservation.Valid)
    {challenge : Challenge} (bound : reservation.ceremony.challenge = some challenge) :
    challenge.subject = reservation.predecessorHost.subject ∧
      challenge.policyVersion = reservation.predecessorHost.policyVersion := by
  have agrees := valid.2.1.2.2.1
  unfold challengeAgrees at agrees
  rw [bound] at agrees
  exact agrees

/--
The captured predecessor is complete: a generation that is not negative, a
subject of 1 to 256 characters, and versions that are not negative.
-/
theorem predecessor_complete {reservation : Reservation} (valid : reservation.Valid) :
    0 ≤ reservation.generation ∧ 0 < reservation.predecessorHost.subject.length ∧
      reservation.predecessorHost.subject.length ≤ 256 ∧
      0 ≤ reservation.predecessorHost.securityVersion ∧ 0 ≤ reservation.predecessorHost.policyVersion :=
  valid.1

/--
So is the successor's principal, though no check reads its subject or its
versions alone: the subject is the predecessor's, and no version is weaker.
-/
theorem successor_principal_complete {reservation : Reservation} (valid : reservation.Valid) :
    0 < reservation.successorPrincipal.subject.length ∧ reservation.successorPrincipal.subject.length ≤ 256 ∧
      0 ≤ reservation.successorPrincipal.securityVersion ∧ 0 ≤ reservation.successorPrincipal.policyVersion := by
  obtain ⟨_, nonEmpty, short, security, policy⟩ := valid.1
  obtain ⟨_, _, _, subject, _, _, stronger, newer, _⟩ := valid.2.1
  rw [subject]
  exact ⟨nonEmpty, short, by omega, by omega⟩

/-- The successor's session never outlives its principal. It may end at the same instant. -/
theorem successor_session_within_principal {reservation : Reservation} (valid : reservation.Valid) :
    reservation.successorExpiresAt ≤ reservation.successorPrincipal.expiresAt :=
  valid.2.1.2.2.2.2.2.2.2.2

/--
I2, the other direction: `prepare` accepts every attempt that leads to a valid
reservation, at every time at which the predecessor's principal is live and
the reservation's deadline is ahead. So a deadline at the ceremony's own, or
at the end of the successor's session, is accepted.
-/
theorem prepare_of_valid {reservation : Reservation} (valid : reservation.Valid) {now : Option Time}
    (hostLive : before now (some reservation.predecessorHost.expiresAt) = true)
    (ahead : before now (some reservation.expiresAt) = true) :
    prepare ⟨some { reservation.ceremony with phase := .admitted }, some reservation.rawPredecessor⟩
      (some reservation.rawSuccessor) false (some reservation.expiresAt) now = .ok reservation := by
  obtain ⟨complete, agrees, committed, ceremonyBound, successorBound⟩ := valid
  have facts :
      consistent (some { reservation.ceremony with phase := .admitted }) (some reservation.rawPredecessor)
        (some reservation.rawSuccessor) reservation.expiresAt =
        some { reservation with ceremony := { reservation.ceremony with phase := .admitted } } :=
    consistent_of_facts { reservation with ceremony := { reservation.ceremony with phase := .admitted } }
      complete agrees
  have ceremonyLive : before now (some reservation.ceremony.expiresAt) = true :=
    before_of_later_deadline ahead ceremonyBound
  have successorLive : before now (some reservation.successorExpiresAt) = true :=
    before_of_later_deadline ahead successorBound
  have restored :
      ({ reservation with ceremony := { reservation.ceremony with phase := .committed } } : Reservation) =
        reservation := by
    obtain ⟨ceremony, _⟩ := reservation
    obtain ⟨_, _, _, _, _, _, _, phase⟩ := ceremony
    simp only at committed
    subst committed
    rfl
  unfold prepare
  rw [if_neg (by rintro ⟨ceremony, same, other⟩; cases same; exact other rfl)]
  simp only [facts]
  rw [if_neg (by simp [hostLive]), if_neg (by simp [ceremonyLive, successorLive, ahead]; omega)]
  simp [Record.committed, restored]

end SpoonbillCore.BrowserReplacement
