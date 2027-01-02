# Formal verification of the pure core

This directory holds Lean 4 models of decisions in `modules/core` and the response lifetime, and
machine-checked proofs of their invariants. A second check compares the Scala
code with the models, so that the theorems say something about the code that
ships.

Run everything with one command, from any directory of the checkout:

```sh
nix develop .#formal --no-write-lock-file --command bash scripts/verify-core-formal.sh
```

The script does four things and fails if any of them fails.

1. **Proofs.** `lake build` checks every theorem. A warning fails the build.
2. **Audit.** `Audit.lean` checks three things that the build lets through.
   Every theorem rests on Lean's three standard axioms at most: a proof with
   `sorry`, or one that trusts the compiler (`native_decide`), does not pass.
   Every model runs as its definition says: `implemented_by`, `extern`,
   `unsafe`, `partial`, `opaque` and an axiom of the library do not pass. And
   every source file of the library is a module that Lean has read.
3. **Catalogue.** Every row of the tables below names a theorem in backticks,
   and every theorem that a row names exists. Each row between the heading of
   the invariants and the next heading is read, whatever its spacing: one
   that is no invariant with three cells fails the check.
4. **Scala against the models.** `Tables.lean` prints what each model decides
   for a finite set of inputs. `CheckCoreModels` (in the core's test sources)
   calls the Scala code with the same inputs and compares every answer.
   `LifetimeTables.lean` feeds the same check in the owning modules for
   files, acquisition, commitment, connections, listeners, downloads and the ZIO response scope. These
   tables live under `target/core-formal/lifetime`. No dependency from
   the pure core to a runtime or an HTTP adapter is needed.

## What a theorem here means

A model is a pure Lean function that mirrors one Scala decision. Each model
names the Scala member it mirrors in its comment. A theorem is proved for
**every** input of the model: no bound on generations, epochs, ids or time.

A theorem is about the model. Step 4 is what connects it to the Scala code: on
every row of the tables, the Scala code and the model give the same answer. The
tables cover each state shape, each refusal, both sides of every bound (a
counter at `0`, `1`, `Long.MaxValue - 1` and `Long.MaxValue`, a length, a
version, a lifetime, a port), time before, at and after each deadline, and
every way a reference can be missing. They also call each constructor that
Scala marks private the way Java code can call it, through the case-class
mirror or by reflection.

Two things hold of every original core table, and a
[probe](../../../misc/core-formal-probes/README.md) checks them on the printed
rows. Every value of an input stands beside a second one: two rows differ in
that value alone, and the model answers them differently. So code that
ignores the value, or reads a fixed one in its place, fails one of the two
rows. And a rule that is a set of characters is asked about every ASCII
character, in the first and in the last place of a text. Where a model does
not read a value in an operation, or the rule on a text is no set of
characters, a record of the probe says why.

The tables are finite, so this step is a test, not a proof.
[What is not verified](#what-is-not-verified) lists the rest of the gap.

## Models

Each model file holds the Scala decisions as Lean functions. Its theorems are
in the same file, or in the directory of the same name. The model sweep of
the probes changes the files directly in `SpoonbillCore/` and every file
that this map links, so a model in the directory of another one is listed
here.

| Model | Scala source | Decision table |
| --- | --- | --- |
| [Versions](SpoonbillCore/Versions.lean) | `Versions` in [Identifiers.scala](../src/main/scala/spoonbill/core/security/Identifiers.scala) | `versions` |
| [Deadlines](SpoonbillCore/Deadlines.lean) | [Deadlines.scala](../src/main/scala/spoonbill/core/security/Deadlines.scala) | `deadlines` |
| [StorageFence](SpoonbillCore/StorageFence.lean) | [StorageFence.scala](../src/main/scala/spoonbill/core/security/StorageFence.scala) | `storage-fence` |
| [InvocationDecision](SpoonbillCore/InvocationDecision.lean) | [InvocationDecisionMachine.scala](../src/main/scala/spoonbill/core/security/InvocationDecisionMachine.scala) | `invocation-decision` |
| [OperationAuthorization](SpoonbillCore/OperationAuthorization.lean) | [OperationAuthorization.scala](../src/main/scala/spoonbill/core/security/OperationAuthorization.scala) | `operation-authorization` |
| [ViewKey](SpoonbillCore/ViewKey.lean) | [ViewKey.scala](../src/main/scala/spoonbill/core/security/ViewKey.scala) | `view-key` |
| [ViewOwnership](SpoonbillCore/ViewOwnership.lean) | [ViewOwnership.scala](../src/main/scala/spoonbill/core/security/ViewOwnership.scala) | `view-ownership` |
| [Sha256Digest](SpoonbillCore/Sha256Digest.lean) | [Sha256Digest.scala](../src/main/scala/spoonbill/core/security/Sha256Digest.scala) | `sha256-digest` |
| [BrowserSlot](SpoonbillCore/BrowserSlot.lean) | [BrowserSlot.scala](../src/main/scala/spoonbill/core/auth/BrowserSlot.scala) | `browser-slot` |
| [BrowserCeremony](SpoonbillCore/BrowserCeremony.lean) | `BrowserCeremonyRecord` in [BrowserModels.scala](../src/main/scala/spoonbill/core/auth/BrowserModels.scala) | `browser-ceremony` |
| [BrowserReplacement](SpoonbillCore/BrowserReplacement.lean) | [BrowserReplacementModels.scala](../src/main/scala/spoonbill/core/auth/BrowserReplacementModels.scala) | `browser-replacement` |
| [Capacity](SpoonbillCore/Capacity.lean) | [BrowserPersistenceUsage.scala](../src/main/scala/spoonbill/core/auth/BrowserPersistenceUsage.scala), [BrowserRetentionPolicy.scala](../src/main/scala/spoonbill/core/auth/BrowserRetentionPolicy.scala), `BrowserPersistenceLimits` | `capacity` |
| [Records](SpoonbillCore/Records.lean) | `HostPrincipal`, its stamp, and `BrowserChallenge` with its `reconstitute` in [BrowserModels.scala](../src/main/scala/spoonbill/core/auth/BrowserModels.scala) | `capacity` |
| [BrowserOrigin](SpoonbillCore/BrowserOrigin.lean) | [BrowserOrigin.scala](../src/main/scala/spoonbill/core/auth/BrowserOrigin.scala) | `browser-policy` |
| [BrowserPolicy](SpoonbillCore/BrowserPolicy.lean) | [CookieName.scala](../src/main/scala/spoonbill/core/auth/CookieName.scala), [OriginRelativePath.scala](../src/main/scala/spoonbill/core/auth/OriginRelativePath.scala), `BrowserProviderScope` in [BrowserConfiguration.scala](../src/main/scala/spoonbill/core/auth/BrowserConfiguration.scala), `validToken` of [BrowserPolicy.scala](../src/main/scala/spoonbill/core/auth/BrowserPolicy.scala), the names of [SensitivePresentation.scala](../src/main/scala/spoonbill/core/sensitive/SensitivePresentation.scala) | `browser-policy` |
| [BrowserPolicy/Configuration](SpoonbillCore/BrowserPolicy/Configuration.lean) | [BrowserPolicy.scala](../src/main/scala/spoonbill/core/auth/BrowserPolicy.scala), `BrowserConfiguration` in [BrowserConfiguration.scala](../src/main/scala/spoonbill/core/auth/BrowserConfiguration.scala) | `browser-configuration` |
| [SensitivePresentation](SpoonbillCore/SensitivePresentation.lean) | [SensitivePresentation.scala](../src/main/scala/spoonbill/core/sensitive/SensitivePresentation.scala) | `sensitive-presentation` |
| [File selection](SpoonbillCore/FileSelection.lean) | [FileSelection.scala](../../effect/src/main/scala/spoonbill/effect/io/FileSelection.scala), [FileIO.scala](../../effect/src/main/scala/spoonbill/effect/io/FileIO.scala) | `file-selection` |
| [File output](SpoonbillCore/FileOutput.lean) | [FileOutputMachine.scala](../../effect/src/main/scala/spoonbill/effect/io/FileOutputMachine.scala) | `file-selection` |
| [Acquisition](SpoonbillCore/Acquisition.lean) | [AcquisitionMachine.scala](../../effect/src/main/scala/spoonbill/effect/AcquisitionMachine.scala) | `acquisition` |
| [Commitment](SpoonbillCore/Commitment.lean) | [ExactLength.scala](../../effect/src/main/scala/spoonbill/effect/io/ExactLength.scala), [ResponseCommitment.scala](../../web/src/main/scala/spoonbill/web/ResponseCommitment.scala) | `commitment` |
| [Connection](SpoonbillCore/Connection.lean) | [HttpConnection.scala](../../spoonbill/src/main/scala/spoonbill/server/internal/services/HttpConnection.scala) | `connection` |
| [Listener](SpoonbillCore/Listener.lean) | [ListenerMachine.scala](../../spoonbill/src/main/scala/spoonbill/server/internal/services/ListenerMachine.scala) | `listener` |
| [Download](SpoonbillCore/Download.lean) | [DownloadMachine.scala](../../spoonbill/src/main/scala/spoonbill/internal/DownloadMachine.scala) and [DownloadHandoff.scala](../../spoonbill/src/main/scala/spoonbill/internal/DownloadHandoff.scala) | `download` |
| [Response scope](SpoonbillCore/ResponseScope.lean) | [ServerResponseScope.scala](../../../interop/zio-http-runtime/src/main/scala/zio/http/netty/server/ServerResponseScope.scala) | `response-scope` |
| [Handoffs](SpoonbillCore/Lifetime.lean) | Corollaries of the preceding four decisions | Uses the same four tables |

## The invariants

Each row is one invariant and the theorems that prove it. A theorem's full name
starts with `SpoonbillCore.`. A *history* is any sequence of successful
transitions, of any length.

### A. Counters

`SlotGeneration`, `SecurityGeneration`, `ViewOwnershipEpoch` and `ViewRevision`.

| Id | Invariant | Theorems |
| --- | --- | --- |
| A1 | A counter is never negative, and its first value is 0. `fromLong` accepts exactly the longs from 0 and returns them unchanged. | `Versions.fromLong_ok_iff`, `Versions.fromLong_error_iff`, `Versions.fromLong_isCounter`, `Versions.initial_eq`, `Versions.initial_isCounter`, `Versions.next_isCounter` |
| A2 | A counter never wraps. `next` is refused at the last value and nowhere else; otherwise it is the exact successor. | `Versions.next_error_iff`, `Versions.next_ok`, `Versions.next_isCounter` |
| A3 | A counter never repeats. `next` moves strictly up, and two counters with one successor are the same. | `Versions.next_increases`, `Versions.next_injective` |

### B. Deadlines

| Id | Invariant | Theorems |
| --- | --- | --- |
| B1 | A missing time or a missing deadline fails closed: a missing time is before no deadline, and no time is before a missing deadline. | `Deadlines.before_iff`, `Deadlines.before_missing_time`, `Deadlines.before_missing_deadline` |
| B2 | The deadline itself is too late, and expiry is permanent: once a present time is not before the deadline, no later time is. A missing time is not before it either (B1), and that says nothing about a later decision. | `Deadlines.not_before_itself`, `Deadlines.expired_stays_expired`, `Deadlines.before_of_earlier`, `Deadlines.before_of_later_deadline` |

### C. Invocation decisions

| Id | Invariant | Theorems |
| --- | --- | --- |
| C1 | A conditional attempt needs its exact definition: a matching intent, the policy that burns on attempt, and its own identity. | `InvocationDecision.definition_accepts_iff`, `InvocationDecision.exact_accepts_iff` |
| C2 | Only a prepared attempt executes. | `InvocationDecision.executePrepared_accepts_iff` |
| C3 | `settle` keeps a recorded outcome and asks for every other record to be recorded as not committed. The core holds this decision only: a host applies it. For a host that applies it to the record it read, a committed record stays committed, everything else ends as not committed, and settling twice is settling once. | `InvocationDecision.settle_keeps_iff`, `InvocationDecision.settled_is_outcome`, `InvocationDecision.settled_keeps_commit`, `InvocationDecision.settled_idempotent` |
| C4 | An attempt is fresh only strictly before its deadline. A missing time or deadline is expired. | `InvocationDecision.fresh_accepts_iff`, `InvocationDecision.fresh_missing_time`, `InvocationDecision.fresh_missing_deadline` |

### D. Operation authorization

| Id | Invariant | Theorems |
| --- | --- | --- |
| D1 | Every decision on a valid grant gives a valid grant, so the constructor never refuses a value inside a decision. A valid grant has a complete binding: its subject, realm, session, purpose and resource scope are present, and its security generation is not negative. | `OperationAuthorization.Step.valid`, `OperationAuthorization.valid_binding` |
| D2 | A grant keeps its id, binding, expiry and policy for as long as it exists. It matches a definition exactly when the id, binding, expiry and policy are its own, in every state. | `OperationAuthorization.Step.identity`, `OperationAuthorization.history_identity`, `OperationAuthorization.matchesDefinition_iff`, `OperationAuthorization.history_matchesDefinition` |
| D3 | While an invocation holds the grant, a decision keeps that holder or leaves the grant without one: no decision hands a held grant to another invocation. An `Acquired` reservation makes its invocation the holder. | `OperationAuthorization.Step.owner`, `OperationAuthorization.acquired_owner` |
| D4 | A reservation is `Acquired` only for the grant's binding, a present invocation, an available grant and a time strictly before the expiry. | `OperationAuthorization.acquired_iff` |
| D5 | A committed grant stays committed by the same invocation. | `OperationAuthorization.Step.committed_final`, `OperationAuthorization.history_committed_final` |
| D6 | A grant in the state `Invalidated` stays in that state, with the same reason. | `OperationAuthorization.Step.invalidated_final`, `OperationAuthorization.history_invalidated_final` |
| D7 | Revocation is permanent: after a revocation no reservation is ever `Acquired` again. | `OperationAuthorization.revoke_spent`, `OperationAuthorization.Step.spent`, `OperationAuthorization.revoked_never_acquired` |
| D8 | A definite failure never revives an expired or revoked grant: a release or a reconciliation at or after the expiry, or at a missing time, invalidates the grant, and an invalidation mark survives. | `OperationAuthorization.afterDefiniteFailure_state`, `OperationAuthorization.definite_failure_after_expiry`, `OperationAuthorization.definite_failure_keeps_mark`, `OperationAuthorization.release_ok_iff`, `OperationAuthorization.reconcile_ok_iff` |
| D9 | A grant that burns on attempt is acquired at most once in its whole history. | `OperationAuthorization.consume_on_attempt_acquired_once`, `OperationAuthorization.spent_never_acquired` |
| D10 | While an invocation holds the grant, no reservation is `Acquired`. | `OperationAuthorization.held_never_acquired` |
| D11 | While one invocation holds the grant, every decision refuses another invocation. | `OperationAuthorization.non_holder_refused` |
| D12 | Every decision that takes an invocation id refuses a missing one first, whatever the state. | `OperationAuthorization.missing_invocation_refused` |
| D13 | The holder's commit is recorded from `Reserved` and `Unknown`, also when the held grant carries an invalidation mark. | `OperationAuthorization.commit_ok_iff`, `OperationAuthorization.markUnknown_ok_iff` |
| D14 | An unknown outcome is never released: only its holder commits it or reconciles it. | `OperationAuthorization.release_ok_iff`, `OperationAuthorization.reconcile_ok_iff`, `OperationAuthorization.commit_ok_iff` |
| D15 | Every successful reservation that is not `Acquired` is a retry of the holder and changes nothing. | `OperationAuthorization.retry_iff` |
| D16 | A new grant is available and matches its definition. A grant burned before it was prepared is invalidated. Every valid grant reads back. | `OperationAuthorization.create_some`, `OperationAuthorization.burnedConditional_some`, `OperationAuthorization.reconstitute_some_iff`, `OperationAuthorization.reconstitute_of_valid` |

### E. View keys

| Id | Invariant | Theorems |
| --- | --- | --- |
| E1 | A device id has 1 to 128 allowed characters; a session id has 1 to 60 and is neither `.` nor `..`. An allowed character is an ASCII letter, a digit, or one of `.`, `_`, `~` and `-`. So it is printable, and it is none of the characters that separate or escape in a cookie, a URL path or a file name. No id holds a comma, which ends the length of a key. The constructor of each id, as Java code can call it, builds exactly the ids that `fromString` returns and refuses every other text, a missing one too. | `ViewKey.deviceId_some_iff`, `ViewKey.sessionId_some_iff`, `ViewKey.deviceId_shape`, `ViewKey.sessionId_shape`, `ViewKey.allowed_iff`, `ViewKey.allowed_is_plain`, `ViewKey.allowed_ne_comma`, `ViewKey.comma_eq` |
| E2 | A key has at most 192 characters. The key's constructor, as Java code can call it, builds the key of any two ids and refuses a missing one. | `ViewKey.key_length_le`, `ViewKey.maxLength_eq`, `ViewKey.decimal_length_le`, `ViewKey.apply_some_iff` |
| E3 | No two pairs of ids give the same key. | `ViewKey.key_injective`, `ViewKey.decimal_injective`, `ViewKey.append_comma_inj` |
| E4 | `parse` reads back every key that `apply` builds. | `ViewKey.parse_key`, `ViewKey.asciiToInt_readsLengths`, `ViewKey.apply_some_iff` |
| E5 | `parse` accepts only what `apply` builds, and returns the text itself: a view has one stored form. | `ViewKey.parse_closed`, `ViewKey.parse_some_iff`, `ViewKey.parse_idempotent` |
| E6 | Where `parse` builds a key, the two texts it reads are ids, so building the key from them never throws there. | `ViewKey.parse_closed`, `ViewKey.apply_of_valid`, `ViewKey.apply_some_iff` |
| E7 | Two device ids, two session ids or two keys are equal exactly when their texts are, case included. None equals a value of another kind, its own text or a missing reference. | `ViewKey.sameId_iff`, `ViewKey.idEqualsAny_iff` |

### F. View ownership

| Id | Invariant | Theorems |
| --- | --- | --- |
| F1 | Every transition keeps the record valid: an owner holds an epoch of at least 1. The fence of a record is a valid fence, with an epoch from 1 to the last one. A fence exists only for a canonical view, a present owner and an epoch of at least 1, and it holds exactly these. | `ViewOwnership.Step.valid`, `ViewOwnership.create_valid`, `ViewOwnership.firstClaim_valid`, `ViewOwnership.firstClaim_ok_iff`, `ViewOwnership.fence_valid`, `ViewOwnership.fence_epoch`, `ViewOwnership.Fence.make_some_iff` |
| F2 | A record keeps its view and its binding. | `ViewOwnership.history_identity` |
| F3 | The epoch never falls. An acquisition issues an epoch above every epoch the record has had. | `ViewOwnership.Step.epoch_le`, `ViewOwnership.history_epoch_le`, `ViewOwnership.acquire_issues_new_epoch` |
| F4 | At most one fence validates at any time: the record's own. A record has one exactly while it has an owner. | `ViewOwnership.validate_ok_iff`, `ViewOwnership.validates_iff`, `ViewOwnership.fence_ok_iff` |
| F5 | A fence that has stopped validating never validates again. Any acquisition or release ends the current fence. | `ViewOwnership.step_ends_fence`, `ViewOwnership.validates_between`, `ViewOwnership.fence_never_validates_again` |
| F6 | Only the view's binding acquires, only at the epoch it read, and the epoch rises by one. | `ViewOwnership.acquire_ok_iff` |
| F7 | A release needs the current owner's fence and never fails for an exhausted epoch. A record released at the last epoch is final. | `ViewOwnership.release_ok_iff`, `ViewOwnership.release_never_exhausted`, `ViewOwnership.released_last_epoch_is_final` |
| F8 | `reconstitute` accepts exactly the records that the factories and transitions reach. | `ViewOwnership.reconstitute_some_iff`, `ViewOwnership.reconstitute_of_valid`, `ViewOwnership.valid_iff_reachable` |

### G. Browser slot

| Id | Invariant | Theorems |
| --- | --- | --- |
| G1 | Every transition keeps the slot valid. | `BrowserSlot.Step.valid`, `BrowserSlot.history_valid`, `BrowserSlot.initial_valid` |
| G2 | The generation never falls. | `BrowserSlot.Step.generation_le`, `BrowserSlot.history_generation_le` |
| G3 | A change of the current session advances the generation by exactly one. At the same generation the current session is the same. | `BrowserSlot.Step.advances_on_change`, `BrowserSlot.Step.current_of_same_generation`, `BrowserSlot.history_current_of_same_generation` |
| G4 | Captured authority is never regained. If a generation and session hold at two points of a history, they hold at every point between. | `BrowserSlot.holds_between`, `BrowserSlot.holds_never_regained` |
| G5 | A reservation is a terminal fence. While it is pending, no ordinary activation and no second reservation succeeds. The slot keeps the ceremony, the successor and the deadline of its reservation. Only a retirement ends it, or an activation of exactly that reservation: its ceremony, the captured generation, the predecessor and the reserved successor, before the reserved deadline. Whatever a caller presents, the only session that an activation makes current is the reserved successor, and at or after the reserved deadline the reserved handoff is `Expired`. | `BrowserSlot.pending_refuses_activate`, `BrowserSlot.pending_refuses_reserve`, `BrowserSlot.pending_step_is_handoff_or_retire`, `BrowserSlot.reserved_activates_iff`, `BrowserSlot.reserved_fields_activate_iff`, `BrowserSlot.reserved_activates_only_exact_successor`, `BrowserSlot.reserved_uses_own_deadline`, `BrowserSlot.pending_step`, `BrowserSlot.retire_ok_iff` |
| G6 | No transition clears a reservation and keeps the generation. Once a reservation has ended, its predecessor never holds the slot again at the captured generation. The same session id can become current again only by a new activation, at a later generation. A pending reservation can always be retired. | `BrowserSlot.pending_step`, `BrowserSlot.ended_reservation_never_restores`, `BrowserSlot.pending_can_retire` |
| G7 | The generation never wraps. At the last generation no transition succeeds, so the slot stays as a fence. | `BrowserSlot.last_generation_is_final`, `BrowserSlot.history_generation_in_range` |
| G8 | An activation needs the exact generation that its decision read; a replacement also needs the slot's reservation: its ceremony, the current predecessor, its successor and a time before its deadline. The form that takes a reservation needs that reservation's deadline to be the held one too. In both forms a presentation that names anything else is denied before the deadline is read. | `BrowserSlot.activate_ok_iff`, `BrowserSlot.activateReplacementFields_ok_iff`, `BrowserSlot.activateReplacement_ok_iff`, `BrowserSlot.activateReplacementFields_denied_first`, `BrowserSlot.activateReplacement_denied_first`, `BrowserSlot.handOff_ok_iff`, `BrowserSlot.reserve_ok_iff`, `BrowserSlot.retire_ok_iff` |
| G9 | `reconstitute` accepts exactly the slots that some history reaches, and the constructor builds exactly those, from a state without a missing part. A reserved successor is never the current session. A slot reservation is built, by its constructor or by `reconstitute`, exactly when its ceremony, successor and deadline are present. A ceremony id is built exactly when its id is present, and a stored one is read back exactly where the constructor builds one. | `BrowserSlot.reconstitute_some_iff`, `BrowserSlot.reconstitute_of_valid`, `BrowserSlot.construct_some_iff`, `BrowserSlot.valid_iff_reachable`, `BrowserSlot.makeReservation_some_iff`, `BrowserSlot.CeremonyId.make_some_iff`, `BrowserSlot.CeremonyId.reconstitute_eq_make` |

### H. Browser ceremony

| Id | Invariant | Theorems |
| --- | --- | --- |
| H1 | Every transition keeps the record valid. A valid record has a generation from 0 to the last one and a purpose of 1 to 96 characters; a begun ceremony has no challenge, a challenged one has one. | `BrowserCeremony.Step.valid`, `BrowserCeremony.history_valid`, `BrowserCeremony.begin_some`, `BrowserCeremony.valid_fields` |
| H2 | A ceremony only moves forward, and both ends are final: committed stays committed, not committed stays not committed. | `BrowserCeremony.Step.rank_le`, `BrowserCeremony.history_rank_le`, `BrowserCeremony.history_committed_final`, `BrowserCeremony.history_notCommitted_final` |
| H3 | Only an admitted ceremony commits, and each move happens at most once: one challenge, one admission, one commit. | `BrowserCeremony.committed_ok_iff`, `BrowserCeremony.admit_ok_iff`, `BrowserCeremony.bind_once`, `BrowserCeremony.admit_once`, `BrowserCeremony.commit_once`, `BrowserCeremony.bind_ok_iff` |
| H4 | A challenge is bound only to a begun ceremony that has none, and never changes afterwards. | `BrowserCeremony.bind_ok_iff`, `BrowserCeremony.history_challenge_kept`, `BrowserCeremony.Step.challenge_after_admission` |
| H5 | Reconciling keeps a commit and ends everything else as not committed. Doing it twice changes nothing more. | `BrowserCeremony.reconciled_phase`, `BrowserCeremony.reconciled_idempotent`, `BrowserCeremony.Step.notCommitted_final` |
| H6 | A ceremony keeps the facts it captured: id, completion id, binding, generation, purpose and deadline. | `BrowserCeremony.history_identity` |
| H7 | A ceremony validates only for its binding, generation and purpose, strictly before its deadline. A mismatch is denied before the deadline is read. | `BrowserCeremony.validate_ok_iff`, `BrowserCeremony.validate_denied_first` |
| H8 | `reconstitute` accepts exactly the records that a ceremony reaches. | `BrowserCeremony.reconstitute_some_iff`, `BrowserCeremony.reconstitute_of_valid`, `BrowserCeremony.valid_iff_reachable` |

### I. Session replacement

| Id | Invariant | Theorems |
| --- | --- | --- |
| I1 | Whatever `prepare` and `reconstitute` accept is a valid reservation, so the constructor never refuses it. `reconstitute` rebuilds what `prepare` built. A scope checks its own parts (M5), so the predecessor's scope is asked only to be present. | `BrowserReplacement.prepare_ok`, `BrowserReplacement.reconstitute_some`, `BrowserReplacement.reconstitute_of_valid`, `BrowserReplacement.reconstitute_of_prepare`, `BrowserReplacement.consistent_some`, `BrowserReplacement.consistent_of_facts` |
| I2 | `prepare` succeeds only for an admitted ceremony, a predecessor whose principal is live and no longer authorized, and deadlines that are all still ahead. The ceremony is then committed, and a committed ceremony prepares no second reservation. In the other direction, `prepare` accepts every admitted attempt that leads to a valid reservation, at every time at which the predecessor's principal is live and the deadline is ahead: a deadline at the ceremony's own, or at the end of the successor's session, is accepted. | `BrowserReplacement.prepare_ok`, `BrowserReplacement.prepare_once`, `BrowserReplacement.prepare_of_valid`, `BrowserReplacement.deadline_bounds`, `Deadlines.before_of_later_deadline` |
| I3 | The handoff deadline never outlives the ceremony, the successor session or the successor's principal. The successor's session never outlives its principal; it may end at the same instant. | `BrowserReplacement.deadline_bounds`, `BrowserReplacement.successor_session_within_principal` |
| I4 | The successor is another session of the same subject, with another credential and no weaker versions. The ceremony was begun for the captured binding and generation. A challenge of the ceremony names the predecessor's subject and its policy version: one for another subject, or one issued under another policy version, belongs to no reservation. The captured predecessor has a generation that is not negative, a subject of 1 to 256 characters and versions that are not negative, and so has the successor's principal. | `BrowserReplacement.successor_differs`, `BrowserReplacement.ceremony_matches`, `BrowserReplacement.challenge_names_predecessor`, `BrowserReplacement.predecessor_complete`, `BrowserReplacement.successor_principal_complete` |
| I5 | A missing ceremony, predecessor, successor, deadline or time never prepares a reservation. A ceremony that is not admitted is `Used` before anything else is read. | `BrowserReplacement.prepare_needs_every_input`, `BrowserReplacement.prepare_used_first` |
| I6 | Recovery refuses only as `Denied`, and exactly for a foreign scope or binding, an unknown credential or a missing observation. Anything but `Unavailable` needs the successor's live principal. At a time that is not before the reservation's deadline, recovery answers `Unavailable` or `AlreadyActive`: it offers neither activation nor delivery. A missing time makes nothing available. `AlreadyActive` reads a valid slot one generation above the captured one: at the last captured generation the next one would wrap, and no valid slot holds it. | `BrowserReplacement.recover_denied_iff`, `BrowserReplacement.unrelated_credential_denied`, `BrowserReplacement.recover_ok`, `BrowserReplacement.pending_ends_at_deadline`, `BrowserReplacement.recover_missing_time`, `BrowserReplacement.active_generation`, `BrowserReplacement.alreadyActive_generation`, `BrowserReplacement.recover_refusal_is_denied` |
| I7 | A reservation and its slot agree. Reserving a slot with a reservation leaves what its recovery reads as pending: the predecessor current at the captured generation, and the reservation's ceremony, successor and deadline held. Activating the slot with the same reservation leaves what it reads as active. The successor's credential is then answered `AlreadyActive` while the slot stays so, the current principal is the successor's own, and the time is before the expiry of the successor's session and of its principal. The handoff deadline does not count for this answer. | `BrowserReplacement.reserve_gives_pending`, `BrowserReplacement.activation_gives_active`, `BrowserReplacement.recover_while_pending`, `BrowserReplacement.recover_after_activation`, `BrowserReplacement.handoff_sessions_differ`, `BrowserReplacement.handoff_held` |

### J. Sensitive presentation

| Id | Invariant | Theorems |
| --- | --- | --- |
| J1 | The metadata never changes, so a presentation stays valid. A valid presentation has a complete binding: its connection, region, presentation id and audience are present. Its deadline is after its issue time, and at most five minutes after it. | `SensitivePresentation.Step.valid`, `SensitivePresentation.history_identity`, `SensitivePresentation.valid_fields`, `SensitivePresentation.lifetime_bounded`, `SensitivePresentation.maximumLifetime_eq` |
| J2 | A presentation only moves forward, and `Closed` is final: the reason and the outcome never change, and nothing is emitted or acknowledged afterwards. | `SensitivePresentation.Step.rank_le`, `SensitivePresentation.history_closed_final`, `SensitivePresentation.closed_refuses` |
| J3 | The recorded outcome is never less than what was disclosed. Clearing and expiring never change it; a presentation closed as `NotSent` was never emitted; an acknowledged one is never recorded as less than processed. | `SensitivePresentation.close_keeps_disclosure`, `SensitivePresentation.history_disclosure_le`, `SensitivePresentation.emitted_disclosure`, `SensitivePresentation.not_sent_means_never_emitted`, `SensitivePresentation.acknowledged_stays_processed` |
| J4 | Nothing is sent outside the window: an emission or an acknowledgement needs the presentation's binding and a time from the issue time up to, not at, the deadline. | `SensitivePresentation.check_ok_iff`, `SensitivePresentation.sent_inside_window`, `SensitivePresentation.sent_within_lifetime`, `SensitivePresentation.emitted_ok_iff` |
| J5 | At a present time `expire` succeeds only at or after the deadline. At a missing time it succeeds too (J7). `clear` is another transition: it reads no time and records the reason it is given, also `Expired`. So a record closed as `Expired` does not show that the deadline had passed. | `SensitivePresentation.expire_ok_iff` |
| J6 | An acknowledgement needs an emitted presentation; a second one changes nothing. | `SensitivePresentation.acknowledge_ok_iff` |
| J7 | A missing time fails closed: nothing is emitted or acknowledged at it, and an expiry at it clears the presentation. | `SensitivePresentation.missing_time_refused`, `SensitivePresentation.expire_missing_time` |
| J8 | A presentation is prepared only for a complete binding, a purpose and a lifetime of at most five minutes. The constructor asks the same, and a phase with no missing part. The model holds the region id and the purpose as ids; M5 says which texts they can be. | `SensitivePresentation.prepare_ok_iff`, `SensitivePresentation.construct_some_iff` |

### K. Capacity warnings

In this section a limit is from 1 to `Int.MaxValue` and a percentage is from
1 to 100. `warnings` gives no answer for another percentage
(`Capacity.warnings_some_iff`). L2 says where the bound of a limit comes from,
and that usage always has its limits, so every warning reads a limit that
exists.

| Id | Invariant | Theorems |
| --- | --- | --- |
| K1 | The warning threshold never overflows and is the exact ceiling of the percentage of the limit. | `Capacity.product_bounds`, `Capacity.threshold_exact` |
| K2 | A resource warns exactly when its count has reached the percentage of its limit. | `Capacity.warns_iff`, `Capacity.warnings_some_iff` |
| K3 | An exhausted resource warns at every percentage from 1 to 100; at 100 percent a resource warns exactly when it is exhausted. | `Capacity.exhausted_warns`, `Capacity.warns_at_hundred_iff` |
| K4 | An unused resource never warns. A higher count keeps a warning, and so does a lower percentage, down to 1. | `Capacity.unused_never_warns`, `Capacity.warns_of_more`, `Capacity.warns_of_lower_percent` |

### L. Records that check their fields

| Id | Invariant | Theorems |
| --- | --- | --- |
| L1 | A retention policy that exists holds the five windows it was given, each from 1 second to 31536000 seconds, which is one year. | `Capacity.Retention.make_some_iff`, `Capacity.Retention.windows_of_made` |
| L2 | Persistence limits that exist are the ones that were given, with the retention policy that was given, and each of the eleven is positive. Limits without a retention policy are refused. Usage exists exactly when its limits are present and none of its eight counts is negative, `activeViews` included, which has no limit; it holds the counts and the limits that it was given. A warning exists exactly when its resource is present, it uses no less than nothing and its limit is above zero, and every warning that `warnings` builds for a usage that exists is one that the warning's constructor accepts. Each resource prints as the name of its count. A limit that a warning reads is a Scala `Int`, so it is at most `Int.MaxValue`, which is 2^31 - 1; the model takes that bound as a hypothesis. For such limits and a percentage from 1 to 100, every warning threshold is in range. | `Capacity.Limits.make_some_iff`, `Capacity.Limits.make_missing`, `Capacity.Limits.positive_of_made`, `Capacity.Usage.make_some_iff`, `Capacity.Usage.make_missing`, `Capacity.Usage.counts_of_made`, `Capacity.Warning.make_some_iff`, `Capacity.warnings_construct`, `Capacity.Resource.name_eq`, `Capacity.Limits.resources_in_range`, `Capacity.maxInt_eq` |
| L3 | A host principal stamp exists exactly when its subject and its expiry are present, its subject has 1 to 256 characters and its versions are not negative, and it holds the values it was given; so every stamp that exists, however it was built, has such a subject and such versions. A stored stamp is read back exactly where the constructor builds one. A principal is its stamp: it exists exactly when its stamp does, and a missing stamp is refused. A challenge exists exactly when its subject and its reference are present and have 1 to 256 characters and its versions are not negative, and it holds the values it was given. A missing subject, reference or expiry is refused whatever the other values are. A stored challenge is read back exactly where the constructor builds one. | `Records.Stamp.make_some_iff`, `Records.Stamp.make_none_iff`, `Records.Stamp.make_missing`, `Records.Stamp.bounds`, `Records.Stamp.reconstitute_eq_make`, `Records.HostPrincipal.make_some_iff`, `Records.HostPrincipal.ofStamp_eq`, `Records.Challenge.make_some_iff`, `Records.Challenge.make_missing`, `Records.Challenge.fields_of_made`, `Records.Challenge.reconstitute_eq_make` |

### M. Browser policy and configuration

| Id | Invariant | Theorems |
| --- | --- | --- |
| M1 | A policy and a configuration exist only when every rule holds: `create`, `parse` and the constructors refuse every other one. `create` and `parse` then return the list that the model builds: it holds the error of a rule exactly when that rule is broken, the errors come in the order of the error type, each at most once, and the list is empty exactly when every rule holds. `parse` of a configuration never reports a missing policy or a missing redirect: a missing or invalid redirect text is the policy's `InvalidLogoutRedirect`. `parse` reads the two cookie names as texts, so two equal texts break the rule of distinct names also when neither is a cookie name. What `parse` builds from texts that break no rule is a policy and a configuration that `create` accepts, so the constructors that `parse` calls never throw. A configuration holds a policy that the policy's constructor accepted, so it exists only when the policy's rules hold too. | `BrowserPolicy.Policy.errors_nil_iff`, `BrowserPolicy.Policy.parse_ok_iff`, `BrowserPolicy.Policy.parse_error_iff`, `BrowserPolicy.Settings.errors_nil_iff`, `BrowserPolicy.Settings.create_ok_iff`, `BrowserPolicy.Settings.create_error_iff`, `BrowserPolicy.Policy.settings_valid`, `BrowserPolicy.Configuration.errors_nil_iff`, `BrowserPolicy.Configuration.create_ok_iff`, `BrowserPolicy.Configuration.create_error_iff`, `BrowserPolicy.ConfigurationText.errors_nil_iff`, `BrowserPolicy.ConfigurationText.parse_ok_iff`, `BrowserPolicy.ConfigurationText.parse_error_iff`, `BrowserPolicy.ConfigurationText.made_valid`, `BrowserPolicy.Policy.parse_of_valid`, `BrowserPolicy.PolicyValue.settings_valid`, `BrowserPolicy.Configuration.create_ok_valid`, `BrowserPolicy.Policy.mem_errors_iff`, `BrowserPolicy.Policy.errors_sublist`, `BrowserPolicy.Settings.mem_errors_iff`, `BrowserPolicy.Settings.errors_sublist`, `BrowserPolicy.Configuration.mem_errors_iff`, `BrowserPolicy.Configuration.errors_sublist`, `BrowserPolicy.ConfigurationText.mem_errors_iff`, `BrowserPolicy.ConfigurationText.errors_sublist` |
| M2 | With secure cookies every allowed origin is an HTTPS origin as a browser writes it. The text is exactly `https://`, a host and an optional port, nothing else, and `parse` accepts every text of this form. The host is a domain name: labels of 1 to 63 lower-case letters, digits and hyphens, not starting or ending with a hyphen, at most 253 characters in all, whose last label is neither digits nor `0x` and hex digits; or an IPv4 address of four octets from 0 to 255 without leading zeros; or an IPv6 address in square brackets. An IPv6 address represents eight 16-bit groups. In the URL Standard's form, explicit groups use 1 to 4 lower-case hex digits without leading zeros, with a single colon between adjacent groups. The writer uses `::` at most once, replacing the longest run of two or more zero groups if one exists. Ties go to the first run. The port is 1 to 5 digits without a leading zero, at most 65535, and not the scheme's default (443 for `https`, 80 for `http`). Every origin that a policy holds is one that `parse` accepts as its own text. An `Origin` header is allowed exactly when it is the text of one of the policy's origins: no other spelling of the same origin is. | `BrowserPolicy.origin_iff`, `BrowserPolicy.secure_origins_are_https`, `BrowserPolicy.Settings.secure_origins_are_https`, `BrowserPolicy.allowedOrigin_of_isOrigin`, `BrowserPolicy.Settings.allowsOrigin_iff`, `BrowserPolicy.PolicyOrigin.is_exact`, `BrowserPolicy.origin_is_exact`, `BrowserOrigin.parse_ok`, `BrowserOrigin.parse_ok_iff`, `BrowserOrigin.authority_closed`, `BrowserOrigin.ipv6Groups_length`, `BrowserOrigin.httpsPrefix_eq`, `BrowserOrigin.httpPrefix_eq`, `BrowserOrigin.validHost_iff`, `BrowserOrigin.label_iff`, `BrowserOrigin.domain_iff`, `BrowserOrigin.endsInNumber_iff`, `BrowserOrigin.octet_iff`, `BrowserOrigin.ipv4_iff`, `BrowserOrigin.decimal_some_iff`, `BrowserOrigin.hexGroup_some_iff`, `BrowserOrigin.ipv6_iff`, `BrowserOrigin.hexGroups_some_iff`, `BrowserOrigin.ipv6Groups_some_iff`, `BrowserOrigin.ipv6Groups_lt`, `BrowserOrigin.hexText_form`, `BrowserOrigin.hexText_no_leading_zero`, `BrowserOrigin.canonical_form`, `BrowserOrigin.ipv6_form`, `BrowserOrigin.zeroRuns_eq`, `BrowserOrigin.longestRun_spec`, `BrowserOrigin.canonical_compression`, `BrowserOrigin.portOf_some_ok_iff`, `BrowserOrigin.defaultPort_eq` |
| M3 | Insecure cookies are allowed only when every origin is on a loopback host (`localhost`, `127.0.0.1` or `[::1]`), with the scheme `http` or `https`, and never with a cookie whose name starts with `__Host-`. | `BrowserPolicy.insecure_only_on_loopback`, `BrowserPolicy.Settings.insecure_only_on_loopback`, `BrowserPolicy.origin_iff`, `BrowserOrigin.allowedWith_iff`, `BrowserOrigin.loopbackHosts_eq`, `BrowserPolicy.hasHostPrefix_iff`, `BrowserPolicy.hostPrefix_eq` |
| M4 | A valid policy has at least one origin, two different cookie names and a lifetime of at most a year. The rule on its logout redirect accepts exactly an empty option, as the completion transport has none, and an option that holds a path that the rule on paths accepts. A valid configuration always holds a redirect. A redirect is a path that the rule accepts: one leading slash and no second one after it, at most one `#`, and otherwise letters, digits, `-._~!$&'()*+,;=:@/?` and `%`. So it holds no backslash, no bracket, no space, no control character, no DELETE and nothing beyond ASCII. Each `%` starts an escape of two hex digits, `0` to `9`, `a` to `f` or `A` to `F`. In the other direction the rule accepts every text of those characters that starts with one slash, has no second one after it, holds at most one `#` and no `%`; and the rule on the characters accepts an escape of two hex digits, or an allowed character other than `%`, before any text that it accepts. | `BrowserPolicy.valid_policy_basics`, `BrowserPolicy.Settings.valid_basics`, `BrowserPolicy.valid_policy_redirect`, `BrowserPolicy.Policy.redirectOk_iff`, `BrowserPolicy.Settings.redirectOk_iff`, `BrowserPolicy.redirect_is_relative_path`, `BrowserPolicy.pathCharacters_units`, `BrowserPolicy.pathChar_visible`, `BrowserPolicy.pathChar_iff`, `BrowserPolicy.hexChar_iff`, `BrowserPolicy.pathCharacters_escape`, `BrowserPolicy.relative_path_escapes`, `BrowserPolicy.pathCharacters_of_units`, `BrowserPolicy.pathCharacters_escape_iff`, `BrowserPolicy.pathCharacters_unit_iff`, `BrowserPolicy.relative_path_of_units`, `BrowserPolicy.Configuration.redirect_is_relative_path`, `BrowserPolicy.ConfigurationText.redirect_is_relative_path` |
| M5 | A token has exactly 43 characters, each an ASCII letter, a digit, `_` or `-`. A cookie name has 1 to 80 of these, so it holds no semicolon, no equals sign, no comma and no space. A scope is present, and each of its two parts has 1 to 96 of these characters or full stops. `parse` and the constructor of a cookie name, of a path and of a scope build one exactly from texts that its rule accepts and keep them, and refuse every other text, a missing one too. Two cookie names, or two paths, are equal exactly when their texts are, and neither equals its own text or a missing reference. A region id or a purpose has 1 to 64 characters: a lower-case letter, then lower-case letters, digits, `_`, `.` and `-`. `parse` returns the text itself, and refuses every other text with `InvalidName`. The constructor of each, as Java code can call it, builds exactly the names that `parse` returns and throws for every other text, a missing one too. Two region ids, or two purposes, are equal exactly when their names are, and a name equals nothing that is no name of its kind: not a name of the other kind, its own text or a missing reference. | `BrowserPolicy.token_length`, `BrowserPolicy.token_iff`, `BrowserPolicy.tokenChar_iff`, `BrowserPolicy.cookieName_iff`, `BrowserPolicy.cookieName_has_no_separator`, `BrowserPolicy.scope_iff`, `BrowserPolicy.CookieName.parse_some_iff`, `BrowserPolicy.CookieName.parse_none_iff`, `BrowserPolicy.CookieName.parse_text`, `BrowserPolicy.RelativePath.parse_some_iff`, `BrowserPolicy.RelativePath.parse_none_iff`, `BrowserPolicy.Scope.parse_some_iff`, `BrowserPolicy.Scope.parse_none_iff`, `BrowserPolicy.name_iff`, `BrowserPolicy.name_length`, `BrowserPolicy.parseName_ok_iff`, `BrowserPolicy.parseName_error_iff`, `BrowserPolicy.constructName_some_iff`, `BrowserPolicy.constructName_none_iff`, `BrowserPolicy.sameName_iff`, `BrowserPolicy.CookieName.eq_iff`, `BrowserPolicy.RelativePath.eq_iff`, `BrowserPolicy.nameEqualsAny_iff` |
| M6 | An origin's parts are computed as the rules say, shown on examples: an IPv6 host ends at its closing bracket and any other host at its first colon; a text splits into its parts between separators, empty ones included; a port and a group are read as decimal and hex numbers; `::` stands for the zero groups that are missing, and a text that reads as more or fewer than eight groups is none. The IPv6 writer leaves an isolated zero as `0` and writes the first longest run of two or more zero groups as `::`. The constructor builds exactly what `parse` accepts, and an origin equals exactly the origins with its text. | `BrowserOrigin.splitOn_examples`, `BrowserOrigin.authority_examples`, `BrowserOrigin.indexOf_examples`, `BrowserOrigin.digitsValue_examples`, `BrowserOrigin.hexValue_examples`, `BrowserOrigin.ipv6Groups_examples`, `BrowserOrigin.canonical_examples`, `BrowserOrigin.construct_some_iff`, `BrowserOrigin.equalsAny_iff` |
| M7 | `parse` says which part of a text is wrong. A missing text is `Missing`. A text that starts with neither `https://` nor `http://` is `Scheme`, and no other text is. A text that is a scheme, a valid host as M2 states one and a colon, followed by no port as M2 states one, is `Port`, and no other text is. Every other text with a scheme is `Host`: no valid host follows its scheme, with nothing or a colon after it. | `BrowserOrigin.parse_none`, `BrowserOrigin.parse_scheme_iff`, `BrowserOrigin.parse_port_iff`, `BrowserOrigin.parse_host_iff`, `BrowserOrigin.portOf_none`, `BrowserOrigin.portOf_some_error_iff`, `BrowserOrigin.authority_error`, `BrowserOrigin.portOf_error` |

### N. SHA-256 digest

| Id | Invariant | Theorems |
| --- | --- | --- |
| N1 | A digest holds exactly 32 bytes: the bytes of its input. | `Sha256Digest.make_some_iff`, `Sha256Digest.fromBytes_ok_iff`, `Sha256Digest.make_content` |
| N2 | The constructor keeps a copy. A caller's references name arrays that existed before the construction, so right after it none of them names the digest's array. | `Sha256Digest.make_sealed` |
| N3 | No caller can change a digest. Whatever a caller writes, allocates or asks for, in any order, the digest keeps its bytes; `bytes` returns another array. A write does change the array it is aimed at, so the claim is about writes that take effect. | `Sha256Digest.Act.keeps`, `Sha256Digest.bytes_never_change`, `Sha256Digest.bytes_is_a_copy`, `Sha256Digest.write_elsewhere`, `Sha256Digest.write_target`, `Sha256Digest.sealed_iff` |
| N4 | Two digests are equal exactly when their bytes are, whichever arrays they came from. A digest equals nothing that is no digest, which includes a missing reference. | `Sha256Digest.equals_iff`, `Sha256Digest.equal_of_same_bytes`, `Sha256Digest.equalsAny_iff` |
| N5 | The text of a digest is the same for every digest: it shows none of the bytes. | `Sha256Digest.render_constant` |
| N6 | `ofUtf8` refuses a missing text, whatever `MessageDigest` would return. For a text that is present it builds a digest exactly when the bytes that `MessageDigest` returned are 32, and the digest holds those bytes. | `Sha256Digest.ofUtf8_missing`, `Sha256Digest.ofUtf8_present`, `Sha256Digest.ofUtf8_content` |

### O. Fresh page storage

| Id | Invariant | Theorems |
| --- | --- | --- |
| O1 | Both decisions require the same positive generation, a nonnegative store time and a positive deadline. A stale generation can neither claim nor expire a page. | `StorageFence.claim_iff`, `StorageFence.expire_iff`, `StorageFence.stale_generation` |
| O2 | At one store time, an eligible fresh page admits exactly one decision. Claim succeeds before the deadline. Expiry succeeds at the deadline and stays possible at every later time while the row remains fresh and unchanged. | `StorageFence.claim_iff`, `StorageFence.expire_iff`, `StorageFence.exclusive`, `StorageFence.exhaustive`, `StorageFence.at_deadline`, `StorageFence.expiry_persists` |

### P. File selection and first pull

| Id | Invariant | Theorems |
| --- | --- | --- |
| P1 | A changed key or changed sample refuses a regular file. Growth needs a known matching key and nondecreasing observed sizes. Devices have a separate rule. | `FileSelection.accepts_iff`, `FileSelection.growing`, `FileSelection.replacement`, `FileSelection.device` |
| P2 | Capture succeeds exactly within its budget. Only retained bytes supply a length. Later path contents cannot change those bytes. | `FileSelection.capture_iff`, `FileSelection.exact_iff`, `FileSelection.exact_is_stable` |
| P3 | First pull starts one recipe at most. Only cancellation claims release, including a late acquisition. | `Acquisition.start_iff`, `Acquisition.release_iff`, `Acquisition.at_most_once`, `Acquisition.late_acquisition` |
| P4 | Only a held source publishes a read. No publication after cancellation. Opening failure reaches the initiating pull. | `Acquisition.deliver_iff`, `Acquisition.after_cancel`, `Acquisition.refused` |
| P5 | Cancellation waits during opening and release. A completed release result is permanent. | `Acquisition.wait_for_release`, `Acquisition.replay_release` |
| P6 | Replacement starts at most once and cannot start after release. Closing an unused destination preserves its old content. | `FileOutput.begin_iff`, `FileOutput.close_unused`, `FileOutput.active_write`, `FileOutput.replace_once`, `FileOutput.no_late_replacement` |

### Q. Response commitment and shutdown

| Id | Invariant | Theorems |
| --- | --- | --- |
| Q1 | A fixed positive body emits only incomplete prefixes before EOF. A successful end releases exactly the promised size. | `Commitment.valid_piece`, `Commitment.hold_exactly`, `Commitment.emit_exact_balance`, `Commitment.surplus_after_boundary`, `Commitment.complete_iff`, `Commitment.prefix_incomplete`, `Commitment.completion_is_exact` |
| Q2 | Standalone HTTP/1.0 staging consumes bounded space and pieces. Only EOF permits success. | `Commitment.commit_iff`, `Commitment.stage_data`, `Commitment.stage_empty`, `Commitment.append_consumes_budget`, `Commitment.buffer_bounded` |
| Q3 | Each response slot transfers to a subscriber or starts release at most once. Disconnect preserves work and leaves no unclaimed offers. | `Connection.claim_iff`, `Connection.release_iff`, `Connection.single_owner`, `Connection.disconnect_claimed`, `Connection.no_offers_after_close`, `Connection.disconnect_keeps_work` |
| Q4 | Shutdown stops admission and protects uploads, active calls and upgrades. Completion requires actual close and no busy slots. | `Connection.no_admission_after_stop`, `Connection.end_input_iff`, `Connection.drained_iff` |
| Q5 | A queued offer survives until claim or disconnect. Sweeping a pipeline releases exactly its offers. An unclaimed first-pull recipe never opens after release. | `Lifetime.offer_survives`, `Lifetime.close_sweep`, `Lifetime.unclaimed` |
| Q6 | A canceled read cannot supply success. A successful positive-length snapshot transfer matches the retained bytes in length. | `Lifetime.stop_blocks_publication`, `Lifetime.snapshot_commit` |
| Q7 | Only live sockets consume capacity. Drain accounts for all admitted peers, including disconnected peers awaiting late work. | `Listener.admission_iff`, `Listener.wait_iff`, `Listener.shutdown`, `Listener.finished_iff`, `Listener.bounded`, `Listener.all_settled` |
| Q8 | Ordinary final HTTP responses have codes from 200 through 599. | `Commitment.final_iff` |
| Q9 | The page initiates cleanup without waiting. The writer joins the existing release. Both together trigger at most one release and none after EOF. | `Download.single_release`, `Download.writer_waits`, `Download.page_never_waits`, `Download.eof_owns_end` |
| Q10 | An interrupted request withdraws its page claim. Only the matching response can take it, at most once. | `Download.withdraw_claim`, `Download.publish_claim`, `Download.handoff_exclusive` |
| Q11 | The driver runs each owed release once. Late offers stay with their originator and late obligations run immediately. | `ResponseScope.late_offer`, `ResponseScope.late_debt`, `ResponseScope.no_cleanup_during_write`, `ResponseScope.finish_detaches`, `ResponseScope.history_balance`, `ResponseScope.drain_exactly_once` |
| Q12 | A request requires space in the connection. Uploads count even after the response slot retires. | `Connection.permit_iff`, `Connection.upload_still_counts` |
| Q13 | A failed accept retries only while listening. Repeated failures request a delay. | `Listener.retry_iff` |
| Q14 | Positive socket progress renews the idle deadline. The deadline covers the last write. Closure is permanent. | `Listener.progress`, `Listener.timeout_iff`, `Listener.live_before_limit`, `Listener.stays_closed` |
| Q15 | Unsized HTTP/1.0 staging cannot exceed its listener budget. Credit survives sealing and is returned once. | `Commitment.reserve_iff`, `Commitment.allocation_balance`, `Commitment.sealed_lease`, `Commitment.released_lease`, `Commitment.pool_balance`, `Commitment.pool_bounded` |
| Q16 | A duplicate offer leaves the original owner untouched. A stop abandons an unfinished handshake and keeps a verified transport eligible for drain. | `Connection.refuse_iff`, `Connection.refusal_preserves_owner`, `Connection.unverified_stop`, `Connection.verified_drain` |

## What is not verified

- **Response interpreters.** The models cover pure decisions and their
  composition. They assume the adapter supplies genuine events, uses
  fresh slots, serializes reads, honors the release actions and publishes
  only winning reads. They do not prove filesystem identity, runtime
  scheduling, finalizer progress, TLS, socket behavior or receipt by a
  client. The seven lifetime tables cover all slot and acquisition event
  shapes plus representative byte and budget boundaries. The Scala
  core-only mutation probes do not inspect adapter sources.
  See the [response lifetime guide](../../../docs/response-lifetime-review-guide.md).


- **The Scala code itself.** Lean proves the models. The Scala code is compared
  with them on the rows of the tables, which is a test. A difference outside
  the tables would not be seen. The tables are large. A row stands at every
  bound of the Scala sources, and a row depends on every condition of them,
  as far as an input can reach the bound or the condition alone: the
  [probes](../../../misc/core-formal-probes/README.md) sweep both. Planted
  defects show what else the tables catch
  ([ADR 0009](../../../docs/adr/0009-formal-verification-of-the-core.md)).
  Every part of an input decides a row, or a record says why the model does
  not read it there: a probe reads the tables for that. They are still
  finite: which answer a branch gives is checked by the rows as they are
  chosen, not by a sweep. And a value that the model does not read in an
  operation is shown to change no answer in the rows that hold it, not in
  every state.
- **The tables themselves.** A table is printed by a Lean function that calls
  the model and writes down its answer, and Lean's interpreter runs it.
  Nothing proves that a table says what its model decides. The audit refuses
  the ways to make a model run other code than its definition; that each
  table calls its model, and writes the answer as it is, is read in review.
- **What no theorem states.** The theorems are the catalogue, and a rule of a
  model that no theorem depends on would be a rule without an invariant. A
  probe drops every condition of the models and moves every bound, and each
  such change must break a proof
  ([model-sweep](../../../misc/core-formal-probes/README.md)). It does not
  exchange the answers of a branch: the listed defects do that for some.
- **Atomicity and concurrency.** The core decides on one record at a time. A
  provider must read, decide and write atomically, as the Scala sources say.
  No model here has two writers. O1 and O2 assume the repository selected
  the fresh row for the requested key. They do not prove generation
  allocation, lease handling or transaction isolation.
- **The clock.** Every time is the caller's, and no model assumes that it moves
  forward. A later time stays expired (B2). A caller whose clock goes back is
  answered as before the deadline again: an available grant, a ceremony, a
  pending handoff or a presentation is not marked when a decision finds it
  expired.
- **What a browser does with a logout redirect.** M4 states what the rule
  accepts as a text. How a browser resolves that text is not modelled.
- **The JDK and the Scala library.** The models take these as given:
  `UUID` and `Sha256Digest` equality, the order of `Instant`, exact `Long`
  arithmetic where the theorems show it does not wrap, `String.matches` for the
  character rules, and `String.toIntOption` for the decimal text of a length.
  The tables test each of them on samples. `ViewKey.parse_closed` holds
  whatever `toIntOption` answers.
- **Cryptography and timing.** That `Sha256Digest.ofUtf8` computes SHA-256, and
  that comparing two digests takes constant time, are properties of
  `MessageDigest`.
- **Casts around an opaque type.** A cast can forge a counter or an id that
  is an opaque type over a number or a UUID. The records check their fields in
  the constructor for that reason, and the models cover those checks. A device
  id, a session id, a view key, a region id and a purpose are classes, not
  opaque types: a cast cannot make one from a text. The constructors of the
  ids and of the names check the text (E1, M5), and the key's constructor
  takes two such ids and refuses a missing one (E2). So a key is built from
  two ids without reading them again, and the records that hold a key or a
  name ask only that it is present. The models hold these values as ids,
  which is how the Scala code compares them. Nothing here covers code that
  reads a forged value without building a record.
- **Values read back from a stream.** A device id, a session id, a view key,
  a region id and a purpose are `Serializable`, so that a state can hold
  them. Java serialization builds one without its constructor, and
  `readResolve` then builds it again through `fromString` or `parse`. No
  model and no table covers that step: no row writes or reads a stream.
  `ViewKeySpec` and `SensitivePresentationSpec` test it. The records are not
  built again: a `ViewFence` or a `ViewOwnership` read back from a stream
  runs no check. Java serialization cannot write a `ViewOwnership` that was
  built, since its `Sha256Digest` is not `Serializable`, but a stream with
  the digest left out reads back.
- **What a browser sends.** M2 states the rule in numbers and characters, and
  M6 the computing parts on examples. No model here is a model of the URL
  Standard: that a browser sends every accepted text as it is written is
  tested, not proved. `misc/core-formal-probes/origin-soundness.mjs` asks the
  URL engine of Node for every origin that the printed table accepts. A label
  that starts with `xn--` is checked as ASCII only: its Punycode is not
  decoded, so the rule accepts some such labels that no engine sends
  ([origin-exceptions.json](../../../misc/core-formal-probes/origin-exceptions.json)).
  The rule refuses on purpose some origins that a browser does send: a host
  with an underscore or a last full stop, a label that starts or ends with a
  hyphen, a label of more than 63 characters and a host of more than 253.
  How a provider compares an allowed origin with the origin of a
  request is not part of the core.
- **The epoch floor of a new view.** A new view takes its first owner at the
  floor that the provider passes in. That the floor is above every epoch the
  provider has reaped is the provider's rule. F3 and F5 speak of the history
  of one record.
- **Records without a model.** `BrowserOwnedView`, `BrowserOwnedViewPage`,
  `BrowserProviderCapabilities`, `BrowserContinuation` and
  `BrowserAuthorityStamp` are plain data without a decision of their own.
  `HostPrincipalStamp` checks itself (L3), and so does
  `BrowserCapacityWarning` (L2), whose one decision, `exhausted`, the model of
  the warnings holds (K3).
- **The text of a record.** `BrowserAuthorityStamp`, `SensitivePresentation`
  and the owned views print a fixed text for themselves, so that a log shows
  none of their values. Only the text of a digest is modelled (N5).

## When the Scala code changes

1. Change the model the same way. Each model names the Scala member it mirrors.
2. Run `lake build` in this directory (inside the formal shell). Lean names
   every theorem that no longer holds. Either the change broke an invariant, or
   the invariant changed and its theorem needs a new statement.
3. Run the script. Step 4 fails until the model and the code agree again.
4. For a new invariant, add its theorem, and its row to the tables above.
5. Run the [probes](../../../misc/core-formal-probes/README.md). They move
   every bound and drop every condition, one at a time, of the Scala sources
   and of the models. A change of the Scala sources that the tables miss
   needs a row. A change of a model that breaks no proof needs a theorem.
   Either one may instead need a record that says why nothing can tell the
   change from the code as it is. A new field of a record needs a second
   value in the rows of each operation that takes the record, or a record of
   the probe that says why the operation does not read it.

A change that step 4 of the script does not see is a hole in the tables: add
rows for it in `SpoonbillCore/Tables`. The probes look for such holes.

## Layout

| Path | Content |
| --- | --- |
| `SpoonbillCore/Prelude.lean` | The shared vocabulary: missing values, JVM `Long` arithmetic, ids, time, histories. |
| `SpoonbillCore/*.lean` | One model per file: the Scala decisions as Lean functions. |
| `SpoonbillCore/<Model>/*.lean` | The theorems of a model: what each decision does (`Decisions`), and what holds along every history (`Invariants` and its neighbours). A short model keeps its theorems in its own file. A model of a neighbouring decision may sit here too, as `BrowserPolicy/Configuration.lean` does; the model map lists it. |
| `SpoonbillCore/Tables/*.lean` | The decision tables of each model, and their text form. |
| `Tables.lean` | Writes the tables into a directory. |
| `Audit.lean` | Checks the axioms of every theorem, that every model runs as its definition says, and that Lean has read every source file. Lists the theorems. |
| `../src/test/scala/spoonbill/core/formal` | `CheckCoreModels`: the Scala code against the tables. |
| `../../../misc/core-formal-probes` | The probes of the table check and of the theorems: a sweep of every bound and of every condition, of the Scala sources and of the models, planted defects, a check of what the tables ask, and faults for the script. |
