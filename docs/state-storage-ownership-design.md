# State storage ownership for Spoonbill 15.0.0

**Proposal for review.** Each rendered page gets a unique generation, and
each live view gets a lease. The store checks both before it accepts a
write or deletion. A late cleanup can then release only the state it owns.
This document proposes a breaking change for 15.0.0. It changes no runtime
behavior.

## Outcome and scope

A service may reclaim an unclaimed page, release a retired view, or retry a failed
cleanup without deleting another service's live state. Every state manager must
observe one authoritative state and lose its ability to mutate when ownership
ends. These rules must hold across storage wrappers and processes.

This is a breaking replacement of the lifecycle contract of `StateStorage`, with
a new repository adapter contract. It does not replace session authorization,
browser-auth ownership, typed recovery snapshots, or the delivery protocol.
Persistent state is not evidence that the browser displays that state.

## Existing behavior and the 14.1 dependency

The following observations refer to commit `8d715f97`.

| Area | Existing behavior |
| --- | --- |
| Repository deletion | `StateStorage.fromRepository` remembers its own in-flight deletions. Calls to `exists`, `get`, and `create` wait for that storage instance's deletions. At most 16 calls wait per key. A second storage instance or server is outside that protection. |
| Page expiry | `FreshPageRegistry` holds service-local records and sweeps on renders. Unguarded pages expire only when `localToProcess` is true. Custom-guard pages expire only in the default storage made by their service. A supplied custom-guard storage is left alone. |
| Repository managers | Each manager has a snapshot copy. Overlapping loads or creates, and writes that commit before reporting an error, can leave copies inconsistent with the repository. A missing row can produce an empty manager. |
| Shared default store | A page claimed through service B does not update service A's fresh-page record. A can later remove the page state. Wrappers make service-counting insufficient. |
| Repeated ids | Concurrent unguarded renders can share one reservation. One finalizer can remove another successful render's state. Default session ids do not intentionally repeat. |
| Missing state | An unguarded attach reloads. It never creates state from a bridge URL. A codec result of `None` also reloads. Storage and deserialization exceptions remain errors. |

At that commit, a WebSocket close retires the view. This proposal assumes
the 14.1 resume protocol for unguarded pages. A transport break releases
only that attachment. The view retains its state until its actual retirement.
A page that reconnects within that lifetime must demonstrate which frames
it has applied.

The controlling compatibility rules are in [ADR 0006](adr/0006-legacy-attach-needs-stored-state.md).
The current implementation is in [StateStorage](../modules/spoonbill/src/main/scala/spoonbill/state/StateStorage.scala),
[FreshPageRegistry](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/FreshPageRegistry.scala),
and [LegacySessionLifecycle](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/LegacySessionLifecycle.scala).

## Proposed identities and state transitions

Store each logical `ViewKey` with an opaque, never-reused **generation** identifying
one rendered page, an increasing **revision**, its lifecycle phase, deadlines,
and its node snapshot. Every acquisition of ownership receives a fresh **owner
token**, distinct from the generation and from a socket or poll connection id.
Storage tokens are not authentication credentials. Guarded operations still
require their existing access checks.

### Lifecycle at the store

```text
absent -> rendering -> fresh -> owned -> retained -> absent
              |          |        |
              +----------+--------+-> absent
```

- In `rendering`, the store reserves the key until a setup deadline.
  The service renders the HTML before publication. State plus the `fresh` record are
  committed atomically when the response is ready, before any response bytes
  are released. The fresh deadline starts at that commit, not at render start.
- In `fresh`, the exact state used for that HTML is available for one first claim.
  Claim and expiry are mutually exclusive atomic transitions at the store.
- In `owned`, one view owns the state, including while its transport is detached.
  Construction occurs under this ownership. Setup failure releases this exact
  owner. It never removes by key alone.
- In `retained`, the store keeps the retired view's state for a bounded
  interval. Its previous managers are invalid. Only a reconstruction path allowed
  by the session mode may acquire it, and that receives a new owner token.
- In `absent`, no payload remains. Delayed commands naming an old generation or
  owner cannot affect a later generation.

The store records the crash-retention policy when ownership is acquired. Lease
expiry atomically applies that policy. The store can enter `retained` with a bounded deadline
or delete the payload. A later recovery cannot claim an expired owner directly.

All deadlines use the store's authoritative time, checked inside the atomic
transition. Equality with a deadline means expired. A memory store uses a
monotonic clock. A repository must provide a consistent expiration authority
across processes and fail closed when it cannot. Caller wall clocks do not
prove expiry. A sweep identifies candidates. The deletion transaction checks
phase, generation, owner where applicable, and the current deadline again.

The owner lease is a crash-recovery mechanism, separate from the view's idle
policy. A live view renews within a configured lease duration even during a short
transport break. Renewal must stop when the view retires. Reconnect traffic alone
must not keep an otherwise idle view alive. Before its conservative local lease
budget expires, a runtime unable to renew stops admitting events and delivery
and closes its manager. At the store, every operation independently checks lease
validity. A lost lease cannot be renewed or silently reacquired by an old manager.
This does not make an already emitted frame retractable or fence arbitrary
application-side external effects.

## API sketch

This Scala sketch omits the result definitions and validation code.
Tokens have checked, opaque constructors. Durations and capacity limits must be
positive and bounded. Ordinary contention is a result value. Backend failures
remain failed effects.

```scala
trait StateStorage[F[_], S] {
  def reserve(key: ViewKey, operation: OperationId): F[ReserveResult]
  def publish(render: RenderToken, state: S,
              freshFor: FiniteDuration, operation: OperationId): F[PublishResult]
  def abort(render: RenderToken, operation: OperationId): F[ReleaseResult]

  def claim(page: PageRef, owner: OwnerId,
            operation: OperationId): F[ClaimResult[F]]
  def recover(page: PageRef, owner: OwnerId,
              operation: OperationId): F[ClaimResult[F]]
  def expire(limit: Int): F[ExpiryResult]
}

// PageRef = (ViewKey, Generation); RenderToken additionally binds the reservation.
// reserve: Reserved(token) | Conflict | Capacity
// publish: Published(PageRef) | Stale | Expired
// claim: Claimed(lease) | Missing | Expired | AlreadyOwned | NotFresh
// recover: Claimed(lease) | Missing | Expired | AlreadyOwned | NotRetained
// release/abort: Released | AlreadyReleased | Stale

trait StateLease[F[_]] {
  def page: PageRef
  def manager: StateManager[F]
  def renew(operation: OperationId): F[RenewResult]
  def release(retention: Retention,
              operation: OperationId): F[ReleaseResult]
}

// Retention = Discard | KeepFor(validatedDuration)
// renew: Renewed(leaseBudget) | Lost
// operation resolution: Pending | Applied(result) | Rejected(reason) | Expired
trait StateRepository[F[_]] {
  def read(check: OwnershipCheck,
           cachedRevision: Option[Revision]): F[ReadResult]
  def transact(command: ConditionalCommand): F[CommandResult]
  def resolve(operation: OperationId): F[OperationResult]
  def expiredCandidates(limit: Int): F[List[ExpiryCandidate]]
}
```

`ConditionalCommand` is a closed command family for reserve, publish, abort,
claim, recover, renew, node write/delete, release, and expire. It includes the
operation id and the expected generation, owner, phase and revision appropriate
to the operation. `transact` checks the precondition and changes metadata and
payload in one repository transaction. A node mutation cannot create a missing
row. `read` atomically validates ownership and returns `Snapshot(revision,
bytes)`, `Unchanged(revision)`, or `Lost`. `Unchanged` is valid only for the exact
revision supplied. No separate `exists` check grants a manager.

The adapter constructs write operation ids
and serializes mutations through each owned manager cell. `StateManager.write`
and `delete` retain effectful signatures. They complete only after commit is
known. `snapshot` returns an immutable copy as of its read. An already returned
snapshot is historical data, not a live ownership handle. Guarded delivery must
continue its own authorization checks.

This replaces the six independent `fromRepository` callbacks. An SQL adapter
can implement the contract with a metadata row and conditional updates inside a
transaction. A multi-row snapshot needs the same transaction or generation-
scoped immutable blobs plus an atomic metadata pointer. A separate read of a
generation followed by an unconditional delete is not an implementation of this
contract. Physical garbage collection deletes only blobs named by the obsolete
generation, never a shared path that a successor can reuse.

### Retry, failure, cancellation, and cache rules

One operation id binds one immutable command. Repeating it returns its original
outcome, not a second mutation. A repository must retain enough outcome history
to resolve ambiguous commits. Its contract must also enforce a maximum command
admission deadline. Retain receipts and cancellation markers until no command
with that identity can still execute. After that deadline, an old command is
rejected, never replayed as new. Do not garbage-collect receipts while their
commands could still arrive. New generations and owner tokens are never reused,
including after payload deletion or restart.

The admission window is fixed by the repository protocol before the first
submission and cannot be extended by a retry. An unknown operation is not proof
that it failed. The adapter must resolve its original command or wait until the
repository can establish its final outcome. Pending receipt capacity is bounded.
At capacity the repository preserves pending outcomes and rejects new work.

If a call times out, is cancelled, or reports an error after it may have committed,
the cell becomes **uncertain**. Block subsequent mutations and authoritative
reads through that cell while resolving the operation. Resolve or retry the
same conditional command. Never repeat it with a new operation id. If outcome
resolution cannot complete, report the failure and retire the handle. Once uncertainty expires with the lease,
the old owner is fenced. A permitted new owner loads from the repository.

On Cats Effect 2 and Monix, running a finalizer
does not prove a repository write has stopped. A delayed write must satisfy its
original generation, owner, revision, and deadline at commit. Release and an
in-flight write can race in the repository. Either the write commits first and
release includes it, or release wins and the write is rejected. Cancellation
must not require making arbitrary application effects globally uncancelable or
moving them to a context-free worker.

Within one storage instance, all handles for the same live ownership refer to
one cell. Reads across wrappers or separate instances validate against the
repository. Local cells alone cannot establish cross-process coherence. A slow
load may answer the historical value at its linearization point, but it cannot
replace a cell already advanced to a newer revision or owner. Publish bytes into
the cell only after acknowledged commit. Failed/ambiguous operations invalidate
its authority, and an absent row never installs an empty live manager. Managers
from a prior generation stay invalid.

## Runtime integration and observable outcomes

The HTML configuration and every first attach carry `PageRef`. The generation
is not an authorization token, but it binds the server-rendered page to its state.
A client from an older protocol that omits it reloads. It must not attach to
whatever happens to occupy the same key. Default ids stay random. If a custom id
generator repeats an occupied key, the second reservation returns `Conflict`.
The service fails the render without changing the existing page. Each finalizer receives its own reservation
token. It cannot cancel a different render, even when keys match.

For shared stores, the store's claim replaces service-local evidence of whether
a page was claimed. Service A may sweep a page that service B rendered or claimed,
but the atomic expiry predicate protects B's owner. Merely loading a snapshot is
not a claim. Repeated claims with the same operation are idempotent. Another
owner gets `AlreadyOwned`. Deployment routing must forward requests
on the wrong server to the existing view or the server must refuse the request or tell the page to reload. This proposal does not
introduce distributed frame replay or live view transfer.

After the planned 14.1 change, both WebSocket and long polling resume the same
live view using their existing frame/cursor rules. Resume does not release or
reclaim storage ownership. If the view is gone, finding a retained snapshot is
insufficient to resume an unguarded browser. Reload under ADR 0006. A guarded
reconstruction uses the application address and its existing authorization and
whole-document protocol. A future unguarded whole-document feature can use
`recover`. It is not implicitly enabled here.

Storage acquisition during guarded setup is registered for cleanup immediately,
before another cancellation boundary or authorization failure can abandon it.
`GuardedStateManager` still closes admission and drains admitted writes. Cleanup
releases its exact lease even if the outer guard wrapper was never constructed.
This covers the existing gap where restoring a manager can promote state before
the lifecycle remembers that acquisition. An unsuccessful guarded setup does not
restore a prior state by an unfenced key-only write.

`BrowserAuth` already has provider ownership and `BoundedPresentationStore`
leases. Provider authority remains mandatory. A
storage lease does not substitute for it. Adapt its coordinator explicitly to
any common interface change. Do not stack an independent lease that can outlive
provider authority. See [BoundedPresentationStore](../modules/spoonbill/src/main/scala/spoonbill/state/BoundedPresentationStore.scala)
and [GuardedStateManager](../modules/spoonbill/src/main/scala/spoonbill/state/GuardedStateManager.scala).

## Invariants and representative model traces

The following properties must hold for arbitrary interleavings.

1. A published generation has exactly the snapshot rendered for its page. No
   attach synthesizes an unguarded initial state from a bridge request.
2. A generation has at most one valid owner. Claim and unclaimed expiry cannot
   both succeed, and detached transport does not imply absent ownership.
3. An operation on generation G or owner O cannot mutate another generation or
   owner. Every deletion, node write, restore, abort, and cleanup retry is covered.
4. A failed, cancelled, or stale operation cannot publish an authoritative stale
   cache entry. A new read after an acknowledged mutation observes its revision
   or a later one, or returns loss/error.
5. Missing state is distinct from an empty snapshot. Codec absence is distinct
   from backend failure. No successful attach is built from either absence.
6. Expiration and retry metadata are bounded by explicit capacities and safe
   admission deadlines. Capacity refusal never evicts a live owner's payload.
7. Under a functioning store and a fairly scheduled sweeper, unclaimed and
   abandoned generations eventually lose their payload after their deadlines.
   Availability during a store outage is not promised.

Use a pure transition model with two services, two storage instances, at least
two generations, two owners, revisions, deadlines, and queued commands whose
commit and reply are separate events. Include cancellation before commit and
reply loss after commit. Compare the Scala transition decisions with generated
tables. Prove stale-generation exclusion and claim/expiry exclusivity over
unbounded identities, not just the bounded traces below.

| Trace (arrows are ordered events) | Required result |
| --- | --- |
| A publishes G → B claims G → A expires its old candidate | B's state survives. Expiry is stale. |
| Publish G → expiry commits → claim G | Claim is expired/missing. Page reloads. Reverse the last two events and expiry cannot delete. |
| Reserve A at key K → reserve B at K → B's cleanup runs | B conflicts and has no token capable of changing A. A can publish and attach. |
| Release G1 starts → G1 becomes absent → publish G2 → delayed physical delete of G1 | G2 remains. Both logical and physical deletes are generation-scoped. |
| Owner O1 expires → O2 recovers retained G → late write/release/renew from O1 | All old-owner operations are rejected. O2 remains current. |
| Read revision 1 starts → write revision 2 commits → read reply 1 arrives | The reply cannot downgrade the cell. Subsequent reads see revision 2 or later. |
| Write commits → reply fails/caller cancels → operation resolves | No old value is served as authoritative. Resolution records the committed revision exactly once. |
| Publish is cancelled while pending → abort wins → late publish | Publish is rejected. If publish and claim won first, abort cannot delete the owner. |
| Socket closes → same view renews → socket resumes with cursor | Same owner and generation. Replay rules apply. No storage release. |
| View retires → unguarded reconnect finds retained state | Reload, even though storage can read the state. |

The existing [formal verification guide](../modules/core/formal/README.md)
does not currently prove these distributed interleavings. New proofs cover the
pure decisions. Adapter conformance tests must establish atomicity, clock and
crash/retry behavior of actual repositories.

## Retention and migration

Replace implicit retention with explicit limits for rendering reservations,
fresh pages, active ownership, retained payloads, and retry receipts, plus maximum
node count and bytes. Use bounded sweep batches and a service-owned periodic
maintenance job so cleanup also progresses when no new pages arrive. Shared
repositories must have a documented maintenance owner. Multiple sweepers are
safe. Stop the job with the service. Repository TTL alone is not safe unless it
checks the same phase and ownership predicates atomically.

The default memory store can retain retired payloads for reconnect/recovery as
configured, but no stale manager becomes valid again. Unclaimed pages do not
consume the retained-view allowance. Development-mode files need generation
metadata and atomic publication too. Legacy files are not ownership records.

### Migrating a deployment

1. Ship the new trait, local implementation, repository contract, conformance
   suite, and migration examples together in 15.0. Update service construction
   so local and supplied stores use the same ownership operations.
2. Make old `StateStorage` implementations and the callback-based repository
   builder fail at compile time with migration guidance. Do not provide a
   shared-store adapter that fabricates fencing from local locks. An explicitly
   isolated compatibility facility would need its own reviewed contract.
3. Put 15.0 rows in a new namespace/schema with generation, owner, revision,
   lifecycle/deadline, and operation-receipt metadata. Do not share that namespace
   with 14.x writers. Drain old views or let them age out on the old deployment.
   Serve 15.0 pages and clients together. Old pages that reach 15.0 reload.
4. Do not infer ownership for old rows. Default migration discards old ephemeral
   session state after old writers stop. Applications needing durable recovery
   must explicitly convert permitted presentation data through their established
   recovery path. Retain application authority in its existing provider.
5. Document repeated-id conflicts, bounded retention, lost-owner errors, lease
   renewal/outage behavior, and the remaining cross-server routing requirement.
   Publish storage metrics for expiration, stale operations, uncertain outcomes,
   renewal failure, capacity refusal, and pending cleanup without session ids or
   serialized state.

## Verification and delivery plan

First implement the pure model, API and conformance suite. Then integrate
the default store with the service lifecycle. Follow with the repository
adapter, then client generation binding and migration examples. Do not publish a 15.0 runtime with
an adapter that lacks receiver-side conditional mutations.

Extend the existing repository ordering/copy/deletion specs and unclaimed-page
specs with every trace above. Test both direct sharing and wrapper sharing, two
independent adapters over one backend, response loss after commit, a crash between
logical deletion and blob collection, deadline boundaries, revision changes on
renewal, and receipt expiry. Existing missing/unreadable-state behavior must stay
covered. Use controllable promises/clocks, not wall-clock sleeps. Run real adapter
transactions from two processes. An in-memory fake alone cannot prove fencing.

Run cancellation cases on Cats Effect 2, Cats Effect 3, Monix, and ZIO 2, including
request context preservation. In Chromium and WebKit, test both transports for
first claim, expired page reload, conflicting generation, short reconnect replay,
idle retirement, restart, and a wrong-server attach. A disconnect must not call
release. A final retirement must eventually do so. Measure added store round trips
and lease-renewal load before selecting production defaults.

### Implementation validation in the repository Nix shell

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  'spoonbill/testOnly spoonbill.state.* spoonbill.server.internal.services.*'
nix develop .#formal --no-write-lock-file --command bash scripts/verify-core-formal.sh
nix develop --no-write-lock-file --command bash scripts/with-test-postgres.sh \
  sbt --batch --supershell=false \
  'set Global / concurrentRestrictions += Tags.limit(Tags.Test, 1)' \
  compile 'Test / compile' testFull
```

Run the native-browser and adapter/runtime checks defined in
[the CI workflow](../.github/workflows/scala.yml) on the final integrated tree.
These tests and proofs are acceptance criteria for implementation.
