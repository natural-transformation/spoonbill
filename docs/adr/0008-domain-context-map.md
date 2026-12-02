# ADR 0008 — Browser authority and provider boundaries

**Status** — Proposed for 12.0. The domain laws describe the current models. PostgreSQL verification covers the lock-order rules and exceptions below. V8 remains a planned migration.

## Context

A browser slot determines which session is current for a binding. A view has a separate owner that can change while the session stays current. Login and replacement also involve a host transaction, a ceremony and a credential with a bounded delivery window. The shared laws specify which browser-visible guarantees both providers must preserve across expiry, takeover and rollback. [Session and security ownership](0003-session-and-security-ownership.md)

## Decision

Use the pure models for decisions shared by providers. Keep authority checks, atomic writes and rollback with the provider that owns the records. **`spoonbill-auth-testkit` is the formal behavioral contract between providers.** Both built-in providers run its persistence and replacement laws. An adapter may use its own storage API and transaction mechanism. It must satisfy the persistence laws and, if it implements replacement, the replacement laws. [Persistence conformance](../../modules/auth-testkit/src/main/scala/spoonbill/auth/testkit/BrowserPersistenceConformance.scala) · [Replacement conformance](../../modules/auth-testkit/src/main/scala/spoonbill/auth/testkit/BrowserReplacementConformance.scala)

| Context | Owns |
| --- | --- |
| `spoonbill.core.auth` | Browser policy, ceremonies, slot generations and replacement decisions. The caller supplies authoritative state and time. |
| `spoonbill.core.security` | View keys, ownership epochs and fences, operation authorization and digest values. |
| `spoonbill.core.sensitive` | Presentation metadata, lifetime, acknowledgement and clearing decisions. |
| `spoonbill` runtime | Browser authentication and cookie issuance, guarded session lifecycle, UI recovery and sensitive payload effects. HTTP, standalone and effect adapters connect the runtime to their hosts. |
| In-memory provider and `spoonbill-security-jdbc` | Read current authority and commit each decision with its dependent records. Memory stages changes. JDBC joins host work and browser writes in one transaction. |

### BrowserSlot laws

A binding starts anonymous at its nonnegative generation floor. A stored slot has a generation, an optional current session ID and an optional reserved ceremony ID. Reconstitution rejects negative generations, missing option containers or malformed IDs, a current session at generation zero, and a reservation without a current session or at `Long.MaxValue`. The table lists checks in evaluation order. [BrowserSlot](../../modules/core/src/main/scala/spoonbill/core/auth/BrowserSlot.scala) · [Slot tests](../../modules/core/src/test/scala/spoonbill/core/auth/BrowserSlotSpec.scala)

| Operation | Refusal or result |
| --- | --- |
| `holds` | Compare generation and optional session exactly. A reservation retains these values so the handoff can match its predecessor. |
| `activate` | A missing session, pending reservation or stale generation gives `Denied`. A matching slot at the maximum generation gives `Exhausted`. Otherwise advance once and install the session. |
| `reserve` | A missing reservation, existing reservation, wrong predecessor or stale captured generation gives `Denied`. At the maximum return `Exhausted`. Otherwise keep the generation and predecessor and record the ceremony ID. The provider revokes predecessor authority in the same commit. |
| `activateReplacement` | A missing reservation argument gives `Denied`. A missing time or deadline, or a time at or after the deadline, gives `Expired`. A missing successor, a successor identical to the predecessor, or a mismatch on ceremony, predecessor or generation gives `Denied`. Success advances once, installs the successor and clears the reservation. |
| `retire` | Advance once and clear the session and reservation, including for an anonymous slot. At the maximum return `Exhausted`. |

When the current session expires at the last slot generation, the provider keeps the slot as a fence, releases its view owners and continues sweeping other bindings. An older session expiring on the same binding cannot release views owned by a still-current session.

The provider checks the credential and host and answers replays from the active session record. An expired handoff can no longer activate a pending successor. A verified, already-active successor can recover with its cookie after the delivery deadline while its replacement linkage survives. Recovery returns `ActivateExistingCookie` and the pending probe returns false. [Replacement outcomes](../../modules/spoonbill/src/main/scala/spoonbill/auth/BrowserReplacement.scala) · [Replacement laws](../../modules/auth-testkit/src/main/scala/spoonbill/auth/testkit/BrowserReplacementConformance.scala)

### ViewOwnership laws

A view record has a canonical view key, a binding digest, a nonnegative epoch and a valid optional owner. An owned record requires epoch one or higher. `create` builds an unowned record at its supplied floor, including zero. `reconstitute` rejects records that violate these invariants. [ViewOwnership](../../modules/core/src/main/scala/spoonbill/core/security/ViewOwnership.scala) · [Ownership tests](../../modules/core/src/test/scala/spoonbill/core/security/ViewOwnershipSpec.scala)

| Operation | Refusal or result |
| --- | --- |
| `firstClaim` on an absent view | Check the view, binding, owner and positive floor, in order. The corresponding refusals are `WrongView`, `WrongBinding`, `MissingOwner` and `StaleEpoch`. Success issues the floor itself, including the maximum epoch. |
| `acquire` on an existing view | Check new owner, binding, expected epoch and capacity, in order. The corresponding refusals are `MissingOwner`, `WrongBinding`, `StaleEpoch` and `EpochExhausted`. Success advances once, including a claim by the same owner. |
| `fence` | An unowned record gives `Unowned`. An owned record gives the view key, owner ID and epoch. |
| `validate` | A missing fence or wrong view gives `WrongView`. Next check the epoch (`StaleEpoch`), presence of an owner (`Unowned`), then its identity (`WrongOwner`). A matching fence succeeds. |
| `release` | Validate the fence and clear the owner. Advance once below the maximum. At the maximum keep the epoch, so release can complete and subsequent acquisition gives `EpochExhausted`. |

Admission, output and snapshot writes check the current authoritative record at their own operation boundary. Reclamation must preserve floors above values that a removed row reached. Otherwise recreation could make a previously released fence or a retired generation valid again.

### PostgreSQL lock order

For managed `JdbcBrowserPersistence` domain transactions, the intended order is **realm admission → ceremony → host → slot → view**, followed by delivery material where used. Each operation takes the stages it needs. The provider's `transaction` helper takes exclusive admission for the realm and namespace before checking enrollment. After enrollment, an eligible concurrent check may take shared admission when configured. Such a check can update `last_seen` on locked slot and view rows. A transaction can revisit an exact row it holds. A first lock on another row still has to respect the order. Preserve explicit `FOR UPDATE` reads and generation-conditional writes. [JDBC provider](../../modules/security-jdbc/src/main/scala/spoonbill/security/jdbc/JdbcBrowserPersistence.scala) · [Contention tests](../../modules/security-jdbc/src/test/scala/spoonbill/security/jdbc/JdbcBrowserLockOrderSpec.scala)

Browser session SQL runs inside provider-admitted transactions. The provider keeps the durable enrollment row as the reclamation fence. [Session implementation](../../modules/security-jdbc/src/main/scala/spoonbill/security/jdbc/JdbcBrowserSessions.scala)

| Path | Scope and evidence |
| --- | --- |
| Ordinary and replacement begin | These paths may insert a freshly issued ceremony after locking current authority. The plain insert must use the returned key and finish while a previous ceremony on the same view is locked. The exception depends on the absence of an outgoing foreign key on the ceremony or replacement table. An upsert can lock a conflicting row and needs its own analysis. [Admission tests](../../modules/security-jdbc/src/test/scala/spoonbill/security/jdbc/JdbcBrowserAdmissionLockSpec.scala) · [Fresh-key test](../../modules/security-jdbc/src/test/scala/spoonbill/security/jdbc/JdbcBrowserForeignKeyLockSpec.scala) |
| Due admission sweep | A due sweep takes set-based locks and reclaims children before parents under exclusive realm admission. It may precede the request's own host or slot locks. While the view delete is blocked, an independent shared advisory probe on the same realm and namespace key must fail. After commit the probe must succeed, and the recreated slot generation and first owned view epoch must reflect reclamation. [Retention implementation](../../modules/security-jdbc/src/main/scala/spoonbill/security/jdbc/JdbcBrowserRetention.scala) · [Sweep test](../../modules/security-jdbc/src/test/scala/spoonbill/security/jdbc/JdbcBrowserAdmissionLockSpec.scala) |
| Child inserts | Account for the implicit parent lock on each edge. Session and view reference slot, material references ceremony, completion references session, and snapshot references view. On each parent an independent transaction must be able to take `FOR NO KEY UPDATE`, see a conflict on `FOR UPDATE NOWAIT`, then take `FOR UPDATE` after the child transaction commits. [Foreign-key tests](../../modules/security-jdbc/src/test/scala/spoonbill/security/jdbc/JdbcBrowserForeignKeyLockSpec.scala) |
| Maintenance | Resolve all eligible hosts before deleting delivery material. While maintenance waits on the live host, all four material rows must be independently lockable. After commit, the expired row and both host-denied rows must be gone and the live credential must still be deliverable. The fixture runs between retention sweeps to isolate the cause of deletion. [Maintenance test](../../modules/security-jdbc/src/test/scala/spoonbill/security/jdbc/JdbcBrowserLockOrderSpec.scala) |

On `c6f6f6fc`, all 193 cases in the four lock suites and JDBC browser persistence suite passed against disposable PostgreSQL. The fresh-insert exception covers ordinary and replacement begin under the tested foreign-key layout. The due-sweep exception applies while exclusive realm admission is held. During mixed-material maintenance, independent transactions could lock all four material rows while maintenance waited for the live host. [PostgreSQL CI run](https://github.com/natural-transformation/spoonbill/actions/runs/46729919941/job/142938132749#step:4:1)

### Planned V8 schema

| Existing column | V8 column | Tables |
| --- | --- | --- |
| `cookie_namespace` | `namespace` | `spoonbill_browser_slot`, `spoonbill_browser_session`, `spoonbill_browser_completion`, `spoonbill_browser_view`, `spoonbill_view_snapshot`, `spoonbill_snapshot_reference`, `spoonbill_snapshot_read_pin` |
| `attempt` | `completion_id` | `spoonbill_auth_ceremony`, `spoonbill_auth_material` |

Keep V4–V7 immutable. V8 must align five foreign-key names and four unique-constraint names, including their backing unique indexes, with a freshly initialized catalog. Drain old readers and writers before migration. For rollback, drain 12.0 instances before reversing the renames. Fresh initialization should create V8 directly and direct an unmigrated 11.x installation to the migration. Any key rewrite must preserve the immediate snapshot-to-view foreign key in both directions. [Existing migrations](../../modules/security-jdbc/src/main/resources/spoonbill/migrations/postgresql) · [Schema export](../../scripts/export-browser-auth-schema.mjs)

Before any V8 changes, decode the 11.x `view_id` in each of `spoonbill_browser_view`, `spoonbill_view_snapshot`, `spoonbill_browser_replacement`, `spoonbill_snapshot_reference` and `spoonbill_snapshot_read_pin`. Validate both components against the 12.0 device and session rules, whichever separator 12.0 adopts. If a key cannot be decoded or either component is invalid, stop with the 11.x schema and data intact. Report the affected scope, table and failed rule. The V8 upgrade instructions must explain how operators can locate the affected records, keep serving on 11.x, and retry after supported remediation of the view and its dependent state. [Identifier rules](../../modules/core/src/main/scala/spoonbill/core/security/ViewKey.scala) · [Transport parser](../../modules/spoonbill/src/main/scala/spoonbill/server/internal/SpoonbillServiceImpl.scala)

Test a populated 11.x scope with a valid live view and a second view whose one-character device ID and 61-character ASCII session ID fit the old combined-key limit. Give both views snapshots and references. The first upgrade attempt must report the incompatible session and leave both views and their data readable on 11.x. After resolving the incompatible records, retry the upgrade. Compare the catalog with fresh V8, use the surviving session to open its view on 12.0, and read its snapshot and references. Repeat the reads on 11.x after rollback.

## Consequences

A change to browser-visible authority or recovery behavior belongs in the shared conformance laws and both provider suites. JDBC-specific guarantees also need a database test at the relevant transaction boundary. `SessionMode.BrowserAuth` installs the coordinator's session access control, authentication completion and presentation store together. [Session modes](../../modules/spoonbill/src/main/scala/spoonbill/server/SessionMode.scala)

`JdbcOwnershipMode` selects the JDBC host contract and check concurrency. Providers can use the shared `CredentialVault` for credential custody. The external provider consumer runs the published auth conformance kit. [JDBC ownership modes](../../modules/security-jdbc/src/main/scala/spoonbill/security/jdbc/JdbcOwnershipMode.scala) · [Credential vault](../../modules/spoonbill/src/main/scala/spoonbill/security/CredentialVault.scala) · [External consumer](../../misc/auth-provider-consumer/consumer.sbt)
