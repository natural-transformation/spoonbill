# State storage ownership for Spoonbill 15.0.0

**Implementation status.** The [repository contract](#repository-contract)
has [in-memory](#in-memory-repository) and [PostgreSQL](#postgresql-repository)
implementations. Spoonbill 15 exposes the adapter API,
the PostgreSQL implementation and a [conformance testkit](#qualifying-a-page-storage-adapter).
Both stores [check the render lease](#render-reservations)
at reservation and publication. A private [remote renderer](#remote-render-supervision)
supervises those operations and sweeps expired rows.
A private [remote state manager](#remote-state-manager)
handles uncertain node edits. A [remote lease](#remote-lease-supervision)
can fence all its managers together. The store [reserves receipt capacity](#receipt-capacity)
for renewal and release. The [remote ownership supervisor](#remote-acquisition-and-release)
tracks claims and releases even after cancellation and supervises
[component cleanup](#remote-component-cleanup). The in-memory path has owner-bound state managers,
[local lease supervision](#local-lease-supervision)
and a [page store](#local-page-lifecycle) that replaces lost leases.
The [unguarded service](#unguarded-service-integration) uses
the [browser reference](#render-reference-on-the-wire) from render to
retirement with either local storage or a [remote service](#remote-page-service).
Both repositories enforce [guarded acquisition and retention](#guarded-repository-commands).
The [custom guard path](#guarded-retirement) supports local and
[remote storage](#remote-guarded-service). It releases
the exact owner while local writes drain. It supports retained state,
[reconstruction](#guarded-reconstruction) and a separate namespace for
[projected snapshots](#projected-snapshots). The default service and
standard adapters use [managed services](#managed-service-construction).
BrowserAuth keeps its coordinator-owned storage. Applications moving
from key-only storage should read the [migration guide](migration-v15.md).
PostgreSQL page stores require the [15.0 schema](#provisioning).

**Contract.** Give each rendered page a unique generation and
each view a distinct owner token. Renew one lease per service instance
using the store. At commit the store checks the instance lease and the
specific view's ownership. A late cleanup can release only its own state.
This is a breaking design for 15.0.0.

## Outcome and scope

A service may reclaim an unclaimed page, release a retired view, or retry a failed
cleanup without deleting another service's live state. Every state manager must
observe one authoritative state and lose its ability to mutate when ownership
ends. These rules must hold across storage wrappers and processes.

This is a breaking replacement of the lifecycle contract of `StateStorage`, with
a new repository adapter contract. It does not replace session authorization,
browser-auth ownership, typed recovery snapshots, or the delivery protocol.
Persistent state is not evidence that the browser displays that state.

## Existing behavior and WebSocket resume

The following table describes the 14.x implementation and the problems
addressed by the 15.0 storage contract.

The following observations refer to commit `8d715f97`.

| Area | Existing behavior |
| --- | --- |
| Repository deletion | `StateStorage.fromRepository` remembers its own in-flight deletions. Calls to `exists`, `get`, and `create` wait for that storage instance's deletions. At most 16 calls wait per key. A second storage instance or server is outside that protection. |
| Page expiry | `FreshPageRegistry` holds service-local records and sweeps on renders. Unguarded pages expire only when `localToProcess` is true. Custom-guard pages expire only in the default storage made by their service. A supplied custom-guard storage is left alone. |
| Repository managers | Each manager has a snapshot copy. Overlapping loads or creates, and writes that commit before reporting an error, can leave copies inconsistent with the repository. A missing row can produce an empty manager. |
| Shared default store | A page claimed through service B does not update service A's fresh-page record. A can later remove the page state. Wrappers make service-counting insufficient. |
| Repeated ids | When a custom `IdGenerator` repeats a key, one unguarded render's finalizer can remove another successful render's state. See the local report *Two renders of one unguarded page id at once can leave no state* (2026-12-11). In 15.0 the first render gets its own reservation token and a competing `reserve` returns `Conflict` without a token. |
| Missing state | An unguarded attach reloads. It never creates state from a bridge URL. A codec result of `None` also reloads. Storage and deserialization exceptions remain errors. |

At that commit, a WebSocket close retires the view. The
[WebSocket resume protocol](websocket-resume-design.md) merged in
`007fafba` changes that for newly rendered unguarded pages. As with long
polling, the first attach requires a fresh render on that service. A break
releases only the transport attachment. A reconnect must reach the live
view and demonstrate which frames it has applied.

The controlling compatibility rules are in [ADR 0006](adr/0006-legacy-attach-needs-stored-state.md).
The internal key-only test fixtures exercise [StateStorage](../modules/spoonbill/src/main/scala/spoonbill/state/StateStorage.scala),
[FreshPageRegistry](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/FreshPageRegistry.scala),
and [LegacySessionLifecycle](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/LegacySessionLifecycle.scala).

## Proposed identities and state transitions

Store each logical `ViewKey` with an opaque, never-reused **generation**
identifying one rendered page, an increasing **revision**, its lifecycle
phase, deadlines and its node snapshot. A service instance registers with
the store for a lease identified by `(InstanceId, Epoch)`. The store issues
a new, never-reused epoch on each successful registration. It refuses to
replace a live epoch for the same instance id.

Every page reference, lease and operation id includes a `StoreId`. Two
independent stores may both issue generation 1 for the same key. A tab
from one must never claim the other's page. Persist the store id together
with its counters. A new empty store or a restore that cannot preserve
the counters must use a new namespace and invalidate the old handles.

By default each service generates a fresh random `InstanceId` at startup,
even if it shares a process with another service. A restart can register
immediately, subject to store availability and capacity. It gains no rights
over the previous instance's views. Their tokens remain tied to the old
epoch until release or expiry.

An operator who needs to exclude overlapping registrations of a named service
can configure a stable id. While its previous epoch is live, registration
returns `AlreadyActive` and the replacement cannot claim views. After a
crash, the wait is the remainder of the lease measured by the store from
the last successful registration or renewal. No sweep is required. If the
old service keeps renewing, the wait can be indefinite. Resolve a lost
registration reply with the same operation id. After a definitive
`AlreadyActive`, a later registration attempt uses a new operation id.

Each new claim or recovery gets a fresh **owner token** binding that
instance and epoch to a unique acquisition id. Even a second acquisition
of the same generation by the same instance needs a different token. A
socket or poll borrows the view's ownership. Storage tokens grant no
application access. Guarded operations still require authorization.

### Lifecycle at the store

```text
absent    -> rendering    reserve
rendering -> fresh        publish
fresh     -> owned        first claim
owned     -> retained     release or instance expiry with retention
retained  -> owned        recover, only where the session mode allows it
retained  -> absent       retention deadline
owned     -> absent       release or instance expiry with discard
rendering -> absent       abort or setup deadline
fresh     -> absent       fresh deadline
```

- In `rendering`, the store reserves the key until a setup deadline.
  The reservation supplies the generation for the HTML. When the response
  is ready, the service atomically publishes the state and `fresh` record
  before releasing any response bytes. The fresh deadline starts at that
  commit.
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

The store records the crash-retention policy when ownership is acquired.
Instance expiry invalidates all its owners immediately. The store can
apply the policy to individual rows lazily in bounded batches. Each
transition rechecks the exact generation, owner, revision and expired
epoch. A retained deadline runs from epoch expiry, even if the sweep is
late. Keep the expiry evidence until all referencing rows are settled.
Recovery can take only a still-retained row, never an expired owner directly.

Store deadlines use the store's authoritative time, checked inside the atomic
transition. Equality with a deadline means expired. A memory store uses a
monotonic clock. A repository must provide a consistent expiration authority
across processes and fail closed when it cannot. Caller wall clocks do not
prove expiry. A sweep identifies candidates. The deletion transaction checks
phase, generation, owner where applicable, and the current deadline again.

### Renewal and retirement

The service renews its epoch while running, including during transport
breaks. Renewal extends the instance deadline without advancing page
revisions. Neither renewal nor a transport reconnect alone resets a
view's idle timer. An idle view releases its own token while the
instance continues serving other views.

Renewal must serialize with expiry and can extend only the current,
unexpired epoch. Measure the conservative local budget from the first
submission of each registration or renewal, accounting for clock drift.
Neither retry nor reply restarts the budget. Before it runs out, stop
admission and delivery and invalidate all managers of that epoch unless
a valid renewal has been confirmed. Check the budget before resuming
after a process pause. A late reply cannot revive a stopped instance.
On shutdown stop new claims, initiate view retirement and stop renewal
within a bounded time even if application teardown is still running.

A healthy instance could otherwise keep an abandoned view owned forever.
Before submitting a claim or recovery, the service records the operation
and reserves capacity to finish or undo it. Refuse new acquisitions if
that capacity is full. Track each obligation independently of its request
through setup, live use and confirmed release or loss of ownership.

### What can stop renewal

The service supervises two storage operations with finite, configured
time budgets on a local monotonic clock.

- **Acquisition** reserves capacity and starts its deadline before dispatch.
  Until the first commit can run, expiry refuses only this request.
  From submission until the outcome is known, even after cancellation,
  an unresolved deadline stops the epoch. Release a known token immediately
  on cancellation or expiry before handoff. Once handed off, retire the
  view if application setup fails or exceeds its own time limit.
- **Release** starts at the decision to retire an owned view, before
  any teardown effects. Close admission to new writes and delivery.
  Start `release` independently of the manager's write queue, outstanding
  write replies, the local drain and application callbacks. Finish when
  the store confirms release or establishes that this exact token has
  lost ownership. A lost release reply still requires resolution.

Retries never extend either budget. If storage ownership is unresolved
at either deadline, stop serving and renewing the epoch. Check deadlines
before accepting replies, renewing or resuming after a pause. A late
reply cannot restart the epoch. Other views on it lose service and the store
applies their crash policies at expiry. For example, a stuck database
transaction may block the release itself. An application callback that
outlasts a confirmed storage release cannot stop renewal.

These checks cannot retract a frame already sent or prevent arbitrary
external effects started by the application.

## Alternatives and when each is needed

**Lease per service instance or per view.** Prefer one lease per
independently supervised service using a given store, usually one per
process. Two services in one JVM that can stop separately need separate
leases. With 1,000 live views on one instance and a renewal every 10 seconds,
per-view renewal requires 100 logical updates per second on average.
Instance renewal requires 0.1 updates per second. This example excludes ordinary writes,
receipts and cleanup. It sets no production default. The shared approach
adds an epoch check on each owned operation and can concentrate contention
on the instance record. Losing the lease can disconnect all those pages.
Choose per-view renewal if a blocked storage release must affect only
its own view, or if views need independent transfer between processes.

**Storage release or whole teardown.** Bound the storage operation alone.
Waiting for all admitted writes before release would let a hung write
stop the entire instance at the deadline. Waiting indefinitely could
keep an abandoned row owned forever. Independent release lets other
views continue, but a retiring view can lose its last uncommitted edit.

**Generation in the page or only in the store.** Keep `PageRef` in the
HTML and first attach. If key K is reused, an old tab presenting only K
could claim the new render's fresh record. Checking the current generation
in the store cannot distinguish those tabs. A key-only client is safe
only if keys cannot be reused while any old request could arrive, or an
existing binding already identifies the exact generation. With custom id
generators we cannot assume that. Older pages reaching 15.0 reload.

**New namespace or in-place conversion.** Prefer a new namespace so
14.x writers cannot modify 15.0 rows. Old tabs can finish on a draining
14.x service. On switching to 15.0 they reload and may lose unsaved work.
If preserving eligible presentation data matters, an offline conversion
can first exclude every old writer, validate the snapshots, then assign
fresh generations and bounded `retained` deadlines with no owner. Only an
authorized 15.0 reconstruction can use those rows. Old tabs still reload
because the snapshots lack their frame history.

**Receipts or conditional updates alone.** Keep bounded operation receipts
where callers must learn the original outcome. After a lost write reply,
a later revision or deletion can make success and failure indistinguishable.
Retrying a conditional update prevents a second write but cannot tell the
user whether the first edit was saved. Omit a separate receipt if the row
itself proves the outcome for the full retry window, or if all possible
outcomes are equivalent to the caller. For example, a sweep only needs to
know that the obsolete generation is gone. It can safely recheck that fact.

**Reserve then publish or publish once.** Prefer two store operations so the
renderer gets a stable generation for the HTML and exclusive use of the
key before work begins. An occupied key fails early. This adds a transaction
on the response path for a remote store. A single conditional insert
is sufficient if rendering can finish privately with a unique generation
and no external work relies on the reservation. It must atomically check
absence and capacity and install the exact snapshot and fresh deadline.
A conflict discards the buffered response. The user may then wait through
a full render before seeing the failure.

## Managed service construction

`spoonbillService(config)` returns a `ManagedSpoonbillService`. Open it once,
lend `handle.service` to listeners and close it when the application stops.
The standard adapters handle this for their application lifetimes. See
[host shutdown](#host-shutdown) and the [wire rollout](#render-reference-on-the-wire).

The default for unguarded sessions and custom guards is a fresh in-memory
namespace per application. The handle owns a daemon maintenance thread.
It renews a 60-second lease and sweeps up to 512 rows every five seconds.
Each render has 30 seconds. A published fresh page has the configured
session idle timeout to attach. Retirement discards the page. The limits
are 5,000 unclaimed pages, 5,000 views, 65,536 operation receipts and
4,096 nodes and 16 MiB of serialized state per page. Receipt timing uses
a five-second commit window and ten-second retry window. Configure
[PageStorage](../modules/spoonbill/src/main/scala/spoonbill/server/PageStorage.scala)
explicitly for different limits, recovery, projected snapshots or shared pages.
BrowserAuth uses its own coordinator and needs no page maintenance thread.

An in-memory store belongs to one application, state codec and authority.
Reuse the same value to share pages within one process. Calling
`PageStorage.inMemory` again creates a different namespace. The numbers
below illustrate the units and capacity bounds. Size them for the
application's page sizes and traffic.

```scala
import java.util.concurrent.ScheduledExecutorService
import scala.concurrent.Future
import spoonbill.server.*
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.StorageProtocol.*

val limits = Limits(
  leaseFor = Millis(60000), renderFor = Millis(30000),
  commitWithin = Millis(5000), retryFor = Millis(10000),
  instances = 2, unclaimed = 100, views = 100, operations = 2000,
  nodesPerPage = 128, bytesPerPage = 1048576
)
val pages = PageStorage.inMemory[Future, Int](limits, period = Millis(5000), sweepLimit = 32)

def open(config: SpoonbillServiceConfig[Future, Int, Unit], timer: ScheduledExecutorService)
    : ManagedSpoonbillService[Future] = pages.open(config, timer)
```

| Namespace in the store limits | Configuration without a separate storage override | Contents |
| --- | --- | --- |
| `Unguarded` | `SessionMode.Legacy()` | Full state, discarded on retirement |
| `Guarded` | `SessionMode.CustomGuard` with a completion policy | Full state, with optional guarded recovery |
| `Projected` | Same custom guard configuration, with a snapshot session on each guard | An empty marker, with presentation data in the snapshot provider |

A custom guard needs an origin policy and uncompressed WebSocket support.
Choose `Retention.KeepFor(duration)` explicitly to allow recovery. The
default is `Retention.Discard`. A successful `prepareHttp` does not extend
the deadline for a fresh page. BrowserAuth owns its presentation store
and must keep using its coordinator. `PageStorage.open` rejects BrowserAuth.
Session modes no longer accept a separate `StateStorage`.

Size `views` for the peak number of owned **and retained** pages,
including pages left behind by a refresh during `KeepFor`. Allow room
for rows awaiting an expiry sweep. A remote host also has its own
`maxViews`. Reaching either limit can make a new guarded tab reload.
Each new render takes an `unclaimed` slot. An unattached page occupies
it for `sessionIdleTimeout` and until cleanup runs. Repeated reloads can
exhaust this separate pool and prevent other visitors from loading pages.
`isReady` checks the lease and does not measure spare capacity.

The in-memory factory uses the full `operations` budget for ordinary
receipts. It ignores the remote `renewals` and `releases` reservations
because it performs both operations directly under the store lock.

For [remote deployment](#remote-page-service), provision the store first.
Pass [RemoteStorage](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/RemoteStorage.scala)
clients, workers and settings to `PageStorage.remote`. The clients supply
the namespace policy and must all report the same store id and limits.
The acquisition client for a protected store must implement `GuardedRepository`.
The [PostgreSQL example in the integration suite](../modules/security-jdbc/src/test/scala/spoonbill/state/ownership/jdbc/PostgresGuardedPageServiceSpec.scala)
connects two application hosts to one store.

1. Open once per application host. Keep the handle and install cleanup
   **before** waiting on `started`. Close it even if registration, binding
   or application startup fails. Memory registration is synchronous.
   Remote registration runs on the control worker and can be stopped while
   queued or waiting on a reply. Each open generates a new instance id
   unless a remote host supplied a [stable identity](#proposed-identities-and-state-transitions).
2. Wait for `started`, then check `isReady` before advertising the borrowed
   `service`. Registration records a past decision and can succeed after
   shutdown. Readiness checks current lease time, including between ticks.
   Each operation checks ownership again. A local host can regain readiness
   after replacing an expired lease. A stopped remote host needs a new handle.
3. Observe `termination` and stop routing on either success or failure.
   On normal shutdown stop dispatching requests and call `close()` on the
   handle. Page retirement fences storage access. Static files, custom HTTP
   routes and authentication callbacks have their own lifetimes.
   A local close settles owned pages immediately. A remote close stops
   renewal and fences the local managers before requesting
   [store retirement](#graceful-remote-shutdown) where supported.
4. Keep the maintenance executor, effect runtime and remote workers and
   clients available through [shutdown](#host-shutdown). The handle cancels
   its task and never shuts down a borrowed pool. `termination` reports a
   terminal lease or shutdown failure to the host. It can complete while
   application finalizers and outstanding storage calls are still draining.
   For a rolling restart with PostgreSQL, wait for successful termination
   of the registered handle before reusing its stable id. Allow room for
   overlapping registrations and retained pages.

### Graceful remote shutdown

The synchronous control client can implement
[`LeaseRetirement`](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/StateRepository.scala).
The public factory uses this capability on normal shutdown after a confirmed
registration. PostgreSQL implements it. Wrappers must expose it explicitly.
Keep the timer and the control worker running until `termination` completes.

The store ends the exact instance epoch under the same lock as renewal,
acquisition and mutation. It drops unfinished renders, provisional owners
and pages marked for discard. It preserves fresh published pages and
settles confirmed owners with their stored retention policy. The retention
window starts at the earlier of shutdown in the store and lease expiry.
A peer can then recover a retained root through the usual guard checks.
Replaying the stop after a lost reply cannot extend the window or affect
a replacement. Historical operation receipts remain available for replay.

[`RemoteRetirement`](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/RemoteRetirement.scala)
uses the control worker and one `releaseWithin` budget for dispatch and
at most one retry of the same epoch. A final retirement failure, including
a timeout, fails `termination` and is reported once to the service reporter.
An already submitted request can still commit. Size the store for a transaction
that can touch all pages and nodes still attached to that epoch.

With an unsupported control client, an unconfirmed registration or a
failed stop, the store can keep the registration until its last committed
lease expires. During that interval the stable id can be refused and
the host counts against `instances`. Abandoned owners require an expiry
sweep before a peer can recover them. The
retention window still runs from expiry even if the sweep is late.

For example, the host may close after a port bind fails while registration
is still in flight. Local shutdown can succeed before the store replies.
The store may have committed the registration even if the reply arrives
later or is lost. After this kind of startup failure, allow for
`AlreadyActive` on a restart with the same stable id until the lease expires.

For remote guarded or projected pages using this capability and `KeepFor`,
the HTTP document carries a retry budget. A peer may refuse a replacement
socket while the store is settling the old owner. After a ready view's
socket closes, the browser reconnects with the same render and session,
fresh credentials and the current URL. If refused before a new baseline,
it waits 200 ms and doubles each subsequent delay up to the remaining budget.

The window starts when the browser observes the live socket close.
A browser that first notices the loss on waking can spend the full window
retrying an expired page. The window lasts at most `releaseWithin`, capped
at three seconds. A server shutdown can interrupt the close handshake, so
clean and abrupt closes get the same window. Time spent disconnected after
the close event counts. An attempt can finish after the window,
but a refusal then reloads immediately. Only renewed application readiness
restores the budget. Late replies from the retired view are dropped.

Refusals reveal no ownership information. A permanent refusal can therefore
use the whole window and an unusually slow handoff can lose the old view.
Reconnects after successful sign-in skip the extra retries. First attachment,
live reloads and guards with authentication replacement enabled keep their
existing behavior. Recovery still requires the retained state to be
available and authorized. Provide a resume hook and a fresh guard epoch,
and allow time in `KeepFor` for the next retry and handshake.

## Repository contract

The [repository API and command types](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/StateRepository.scala)
are public in `spoonbill.state.ownership`. Adapter authors can implement
and test a repository and supply it to `PageStorage.remote`. The
[pure Scala model](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/StorageMachine.scala)
defines the observable outcomes. For example, when a write and a release
overlap, the order in which the store commits them decides whether the
retained snapshot includes that write. The order of replies has no effect.

1. `admit(command)` reserves a bounded slot, binds the immutable command
   to an operation id and fixes its commit deadline. A lost admission
   reply can leave a pending slot, but no page change. Only the holder
   of the id submits the commit. The admission sequence also supplies
   the unique epoch for a registration or acquisition id for a view.
2. `commit(id)` applies a pending command at most once. The result and
   all lease, page and payload changes commit together. At the deadline
   a still pending command becomes `Rejected(Expired)`. A `cancel(id)`
   that wins first records `Rejected(Cancelled)`. If commit wins, cancel
   returns its result and the caller remains responsible for cleanup.
3. `resolve(id)` reports a pending or final result. The store keeps the
   outcome through the commit window and the following retry window.
   At the end of that time all three operations return `Unknown`. A
   forgotten id can never admit a second command.

Separate admission and commit can add a round trip. The store can drop
the pending bytes as soon as the outcome is final. All clients share the
same limits. Rendering and fresh pages share one capacity, owned and
retained views share another, so retaining a view never needs a new slot.
Live instances count toward the instance limit. At registration each
store keeps the evidence needed to settle unswept owners and reservations.
Limits are explicit inputs. Measure the costs of each implementation
before choosing deployment defaults.

At commit, the store checks the preconditions and changes metadata and
payload in one repository transaction. Claim and recovery require a live
instance epoch. Owned writes, deletes and releases must also match the
exact owner token and generation. Reading a lease and later updating a
page without rechecking the epoch at commit is unsafe. Expiring an owned
row requires evidence of loss for that exact epoch. A node mutation cannot
create a missing row. `read` atomically validates the live epoch and view
ownership and returns `Snapshot(revision, bytes)`, `Unchanged(revision)`
or `Lost`. `Unchanged` is valid only for the exact revision supplied.
No separate `exists` check grants a manager.

Recovery binds the retained revision at admission. Recovery advances
that revision even without an edit, so a delayed second recovery cannot
acquire a later retirement of the same generation. Renewal leaves
page revisions unchanged.

The recovery command also fixes which nodes the new owner receives.
`AllNodes` preserves the retained snapshot. `RootOnly` keeps only
`Id.TopLevel` and frees the previous children's node and byte allowances.
Select the nodes in the same transaction that checks the retained revision
and installs the new owner. A refused, cancelled or replayed recovery
cannot remove a later owner's nodes. The lower-level repository defaults
to `AllNodes`. The [guarded service](#component-state-on-recovery) requests
`RootOnly` when it rebuilds a document.

The adapter records write operation ids and serializes node mutations
through each owned manager cell. `StateManager.write` and `delete` retain
effectful signatures. They report success only after commit is known.
`snapshot` returns an immutable copy as of its read. An already returned
snapshot is historical data, not a live ownership handle. Guarded delivery must
continue its own authorization checks.

This replaces the six independent `fromRepository` callbacks. An SQL adapter
must serialize the lease check and conditional page update with changes
to the instance record. A multi-row snapshot needs the same transaction or generation-
scoped immutable blobs plus an atomic metadata pointer. A separate read of a
generation followed by an unconditional delete is not an implementation of this
contract. Physical garbage collection deletes only blobs named by the obsolete
generation, never a shared path that a successor can reuse.

### Qualifying a page storage adapter

Use the same Spoonbill version for the runtime and the testkit. To test
a development checkout, [publish the snapshots locally](../misc/storage-adapter-consumer/README.md)
and use the snapshot version in both places.

```scala
val spoonbillVersion = "16.0.0"
libraryDependencies ++= Seq(
  "com.natural-transformation" %% "spoonbill"                 % spoonbillVersion,
  "com.natural-transformation" %% "spoonbill-storage-testkit" % spoonbillVersion % Test
)
```

Implement `StateRepository[F]` for page operations. For synchronous
control calls, `RenderRepository` adds a check on the reservation or
published page. `GuardedRepository` extends it with a read-only source
observation. Use the values in `StorageProtocol` to encode commands and
decode replies. Every client must agree on `limits`. Return the provisioned
`storeId` on all clients. The low-level unguarded protocol allows an
omitted id. `PageStorage.remote` requires it for every namespace.

The store allocates increasing operation ids. The registration id becomes
the lease epoch, the reserve id identifies the reservation, and the
acquisition id identifies the owner. Constructors validate the shape of
these values. The store still has to check current authority on every
operation. Check `command.valid` and `command.payloadRejection(limits)`
before sending or retaining a payload and enforce the same policy at the
receiver.

Use `StateRepository.CallFailure` to distinguish a transient failure before
submission from loss of trust in the store's clock or identity. If a
worker can outlive its caller, override `supervised` to bind a fresh client
to the supplied invalidation callback. Signal loss of authority on that
worker before delivering the failure, even if the caller cancelled.
Report `StateRepository.DispatchRejected` only when the executor proves
that the task never started and cannot run later. A lost commit reply
requires [reconciliation](#retry-failure-cancellation-and-cache-rules).

Extend [`spoonbill.state.testkit.StorageConformance`](../modules/storage-testkit/src/main/scala/spoonbill/state/testkit/StorageConformance.scala)
in a ScalaTest suite. Implement `open(limits)` with a fresh empty store,
two independent `GuardedRepository` clients and a shared clock that
starts at zero. `at(millis)` sets absolute store time. A test can keep
multiple stores open, so give each a distinct id. Release all resources
in `withFixture`. Keep clock controls confined to disposable test stores.

If the control client implements [`LeaseRetirement`](#graceful-remote-shutdown),
return a `StorageConformance.RetiringStore` from `open`. Supply the control
client for the same store and clock through `control`, then call
`checkLeaseRetirement(open)` in the suite body. These optional laws cover
exact epoch matching, pending commands, unfinished and published renders,
retention deadlines, guarded and projected recovery, and repeated calls
after a replacement registers. Test reply loss and races with real
transactions separately.

The laws see the replies of the clients you supply. They cannot tell
which layer refused a projected payload. Verify that the client sends no
forbidden bytes and that the receiver independently refuses such requests
with `Stale` before storing them. The laws cannot reach the revision limit.
Seed a retained page at `Long.MaxValue - 1`, recover and release it, then
check that `observe` returns `None` and recovery returns `Rejected(Capacity)`.
See the [PostgreSQL transaction tests](../modules/security-jdbc/src/test/scala/spoonbill/state/ownership/jdbc/PostgresStateTransactionSpec.scala)
for both checks. If page traffic uses a separate effectful client, also
check its `storeId` and `limits` against the synchronous clients and
exercise its operations through the fixture.

The [external adapter](../misc/storage-adapter-consumer/src/main/scala/ExternalStorageAdapter.scala)
compiles against the runtime alone. Its [fixture](../misc/storage-adapter-consumer/src/test/scala/ExternalStorageSpec.scala)
uses the PostgreSQL receiver to run the laws and checks supervision with
a delayed reply. For another backend, exercise its own transaction and
clock implementation. Add concurrency, restart and response-loss tests
at that backend's actual commit boundary.

### Receipt capacity

The store keeps one operation id sequence and a hard limit of `operations`
receipts. Each admission occupies a place for `commitWithin + retryFor`,
including a command that fails at commit, is cancelled or expires. A
refused admission takes no place. Replaying a receipt does not change
when the store forgets it.

The remote service requires three independent limits within that total.
All hosts share the same counts. Ordinary work includes registration,
rendering, claims, recovery, reconstruction confirmation, edits, aborts
and expiry sweeps.

| Commands | Places | Example with 64 receipts |
| --- | --- | --- |
| Renew | `renewals` | 40 |
| Release | `releases` | 8 |
| Ordinary | `operations - renewals - releases` | 16 |

These are separate counts. In the example, two hosts renewing every
five seconds keep 36 renewal receipts in a 90-second window. They can
still use all 16 ordinary places. If page requests fill those places,
each running host can still renew and release views. A full ordinary
window can delay sweeps, refuse a new page or prevent a click from
changing state. It also refuses registration with `Capacity`, which
stops that handle. Starting a host or replacing a stopped handle then
requires a new registration once an ordinary place is free. Keeping
registration ordinary prevents repeated restarts from spending the
renewal receipts of running hosts.

Allow at least `instances × (ceil((commitWithin + retryFor) / period) + 1)`
renewal receipts. Each host checks this minimum for its own period before
starting registration. It covers regular ticks and a renewal already in
flight at the start of the window. Leave additional space for lost
admissions, replacement epochs and clock drift.

Before registration each host requires at least `2 × maxViews` release
receipts. This minimum covers one host at its view limit in an otherwise
empty store. It does not reserve those places for that host.

At claim and recovery commit the store checks that two release receipts
would fit for every owned row, including the new one. This covers one
lost admission reply per owner. Rows awaiting an expiry sweep count,
retained rows do not. Existing release receipts count until forgotten,
even for a view that has already gone away. Rapid turnover can therefore
return `Capacity` on acquisition before the view limit is reached.
Size `releases` for twice the peak number of simultaneous owners across
all hosts plus the release receipts still held from the same window.

The quotas isolate ordinary traffic. Repeated failures of control calls,
exhausted workers and lock contention can still prevent a timely renewal
or release. The [existing deadlines](#ownership-deadlines) still apply.
The low-level shared mode with both quotas zero is available to the
local service, which renews and releases without allocating receipts.

### Guarded repository commands

Choose `Unguarded`, `Guarded` or `Projected` when provisioning a remote
namespace. Check this policy on all six clients, including the path used
to render the first HTTP response. All six clients must identify the
same store. Only unguarded stores accept `Claim` and `Recover`.
The guard remains responsible for authorization. The repository enforces
ordering and ownership among trusted servers.

The local service uses ordinary claims even for guarded pages. It
isolates them in a private store with the default `Unguarded` policy.
Local leases reject the two remote guard policies before registration.

1. Before opening the guard, `observe(lease, page)` checks the epoch,
   generation, deadlines, view limit and receipt capacity. It returns
   `Initial` or `Recovery(revision)` for an eligible row and `None` without
   a reason otherwise. It neither copies application bytes nor reserves
   a receipt.
2. After authorization, `AcquireGuarded` names that exact observation.
   The store checks it at commit. A later retirement of the same generation
   has a different revision even if the application never edited it.
   Recovery advances the revision and clears the old children atomically.
   A stale observation cannot take the new baseline.
3. When the application reconstructs state, acquire provisionally. The
   store records the requested crash policy, but release and expiry
   discard the whole generation until `Confirm(owner)` commits. This
   includes an earlier retained root. Confirm after authorization and
   acknowledgement. Confirmation checks the live acquisition and leaves
   the page revision unchanged. Retry a lost reply using the same operation
   id. A replay returns history and cannot confirm the next owner.
   If the ordinary quota prevents confirmation, the protected release
   can still discard the provisional state.

When the store evaluates a pending command before its
[commit deadline](#repository-contract), the first matching condition
determines the refusal.

| Command | Condition in check order | Refusal |
| --- | --- | --- |
| `AcquireGuarded` | Unguarded store, or a non-provisional acquisition in a projected store | `Stale` |
| | The lease is no longer live | `Lost` |
| | The page is missing, rendering, owned or expired, or its generation or source differs | `Stale` |
| | A fresh page has no view slot, the release reserve is insufficient or a retained revision cannot advance | `Capacity` |
| `Confirm` | Unguarded store | `Stale` |
| | The named owner is no longer the live owner of that page | `Lost` |
| | The live owner is not provisional | `Stale` |

Projected stores require a provisional acquisition even for a retained
application. They accept only empty markers at publication. The adapter
and receiver reject full-state writes, deletes and nonempty publications
before allocating a receipt. The projection provider owns its own data
and must independently fence access.

### Render reservations

`Reserve(lease, key)` checks the lease at commit before allocating a
generation. The resulting token binds that page and reservation id to the
exact instance epoch. Only the page reference goes into the HTML.
The reservation has its own setup deadline and can outlive the receipt
that created it. Replaying a successful receipt grants no extra time.

`Publish` checks the token's lease at commit, then the whole reservation
and its deadline. Lease loss gives `Lost` even if the request entered the
store before expiry. Substituting another live lease gives `Stale`, including
after a restart with the same instance id. Renewing the original epoch
preserves the reservation and its original deadline. Publication removes
the binding so a peer can claim the fresh page after the renderer stops.

An exact `Abort` can still remove a rendering row after lease loss. If
cleanup never arrives, a sweep can remove it at the setup deadline. Both
paths match the original token, including its epoch. Neither can remove
a published page or a later reservation at the same key. The in-memory
service uses the same decisions directly so local publication and abort
still work when no receipt slots remain.

The [remote renderer](#remote-render-supervision) checks current eligibility
around application work.

### Retry, failure, cancellation, and cache rules

One operation id binds one immutable command. A retry within its window
returns the original outcome or establishes the same postcondition for
an idempotent sweep. A past success conveys no current authority. Check
the epoch and token again before using a resolved claim or recovery.

The repository fixes the commit deadline at admission. Expire commands
still pending at that deadline even if work began earlier. Retain
receipts and cancellation markers for the full retry window and at least
until the command can no longer commit. At capacity, preserve pending
outcomes and refuse new work. Never reuse generations, epochs or owner
tokens, even after payload deletion or restart.

An `Unknown` result leaves the outcome unresolved. A receipt that says
`Rejected(Expired)` or `Rejected(Cancelled)` proves the command never
applied. Cancelling the caller alone gives no such guarantee. If a node
mutation ends without a definitive answer after submission, including
after any bounded retry, the cell becomes **uncertain**. Block further
node mutations and authoritative reads through that cell. The service
can still release the owner directly at the store. Resolve or retry the
same conditional command. Never repeat it with a new operation id. If outcome
resolution cannot complete, report the failure, retire the handle and
keep its cleanup obligation until release or epoch loss. A permitted
new owner loads from the repository.

On Cats Effect 2 and Monix, running a finalizer does not prove a repository
write has stopped. A delayed write must satisfy its original generation,
owner, live epoch, revision and deadline at commit. Release checks the
exact generation, owned phase, token and live epoch, then acts on the
store's current revision in the same transaction. It needs no revision
from the draining manager. If a write committed first, `KeepFor` includes
that edit even if the reply was lost. If release commits first, the store
rejects the late write and the retained state omits that edit. This
ordering requires no global cancellation mask on application effects or
move to a context-free worker.

Within one storage instance, all handles for the same live ownership refer to
one cell. Reads across wrappers or separate instances validate against the
repository. Local cells alone cannot establish cross-process coherence. A slow
load may answer the historical value at its linearization point, but it cannot
replace a cell already advanced to a newer revision or owner. Publish bytes into
the cell only after acknowledged commit. Failed/ambiguous operations invalidate
its authority, and an absent row never installs an empty live manager. Managers
from a prior generation stay invalid.

## Remote state manager

The internal [RemoteStateManager](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/RemoteStateManager.scala)
adapts a `StateRepository` and a successful claim or recovery to the
`StateManager` interface. Construct one cell for the lifetime of an
acquisition. The supervisor must reuse it when a receipt is replayed.
Constructing another cell from that receipt would bypass the queue and
any pending uncertainty. Only the ownership package can construct the
cell. Use the cell from `RemoteOwnership.View` for an application.
Direct construction with just a lease or with no supervision is for
testing the cell in isolation.

The bootstrap and attached handles share the owner, revision, immutable
bytes and write queue. The attached handle requires a readable root.
Both use the same [decoding rules](#in-memory-repository) as local
managers. Every read validates the owner at the repository. A cache hit
must name the exact revision sent with that read. A delayed reply may
answer its original caller from that revision, but cannot move the cache
backwards. A previously returned snapshot remains usable after retirement.

[StateEditMachine](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/StateEditMachine.scala)
decides admission, turn order, retry, cache updates, reconciliation and
retirement. The manager publishes each decision under the same lock as
its callback registrations. It runs callbacks, application codecs and
repository calls outside the lock.

One edit at a time validates the current revision, prepares its command,
and waits for the commit response. Up to `maxQueued` further edits can
wait in arrival order. A full queue returns `Capacity`. Only the grant
crosses the queue, so the caller's effect runs the edit with its original
context. A cancelled waiter gives up its slot. Dispatching the next grant
asynchronously keeps a slow serializer off the completing writer's thread.

A failed `read` or `admit` gets one retry when the backend marks the
failure as transient. Each attempt checks local access and, for an edit,
the exact turn. A read takes a fresh revision hint each time. Admission
reuses the encoded command. A lost admission reply can occupy an extra
receipt slot through the retry window, so the second admission can
return `Capacity`.
Only the id actually received can reach `commit`. Application codecs
run outside these retries.

Before calling `commit`, the manager records the exact operation id and
expected revision. If the call throws or fails its effect, the same turn
can retry `commit` once with that id and deadline. This retrieves the
receipt if the first attempt applied. If both calls fail, `Uncertain`
keeps the second cause and suppresses the first distinct failure. Across
the three stages a writer and its queue can wait through six calls.
A definitive rejection, an unexpected result or a cancelled turn never
replays that commit. [Component cleanup](#remote-component-cleanup) can
request a new admission after specific refusals. If the JDBC executor refuses the **first** commit
before its worker can start, the manager returns `Capacity` and gives
the next writer its turn. The unused admission can occupy a receipt slot
until expiry. Only the submitting executor can establish this refusal.
A failure in JDBC or during delivery could follow a successful commit.
A refused retry also leaves the earlier attempt uncertain.

A confirmed change advances the revision once. If neither attempt gives
a definitive answer, the caller is interrupted after submission, or the
reply has the wrong revision, the manager clears its cache and exposes
the operation id through `uncertain`. Both handles stop issuing new
requests. An early finalizer prevents late admission or retry.
The repository still fences an attempt that was already submitted.

An isolated cell fails its queue and requires an explicit `reconcile(id)`.
In a supervised view the finalizer installs a completion signal for the
submitting turn and starts reconciliation even when the caller was cancelled.
Only the supervisor can request that lookup. The repository's atomic `cancel`
returns the original result if commit won, or cancels an outstanding command
before it can change the page. A failed or interrupted lookup leaves that
id available for another attempt. A definitive answer allows the next
operation to validate the owner again. A forgotten receipt or ownership
loss permanently retires the cell. A late reply cannot clear a different
edit's uncertainty.

On supervised handles, queued writers keep their positions and new
ones may join up to the usual limit. Only the original writer can use
a receipt as confirmation of its edit. The next writer takes a fresh
revision and submits its own command. A snapshot blocked by reconciliation
waits and reads again, preserving the original render and navigation
callbacks. A read that already decoded a historical value waits for access
without running its decoder again. If a cancelled writer's edit committed,
request a fresh snapshot through the application's render queue. Never
repeat the transition or announce an extra write to extensions.

`retire()` closes local access immediately. A late commit reply can then
give the caller `Rejected(Lost)` even if the edit was stored. Local loss
of access says nothing about whether an earlier submission applied.
The supervisor must submit `Release` directly for the exact owner and
retain that obligation through confirmation or lease loss. This path
must proceed independently of a codec, queued edit, commit reply or
reconciliation.

## Remote lease supervision

[RemoteLease.start](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/RemoteLease.scala)
installs a periodic timer before dispatching registration. The caller owns
the handle immediately and can close it even while registration is blocked.
`registration` reports the original outcome. Check `current` before using
the epoch, including after a pause. A stopped handle stays stopped.
`termination` reports normal shutdown or the cause of failure. Start a new
handle for a replacement, subject to the [instance id policy](#proposed-identities-and-state-transitions).

[RemoteLeaseMachine](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/RemoteLeaseMachine.scala)
allows one outstanding request. Its local budget is `leaseFor - margin`
from the first dispatch, including worker queue time. Set the positive
margin to cover store clock resolution and the maximum relative clock
drift over a lease. Require `2 × period < leaseFor - margin` to allow a
second tick after a missed attempt. Leave further time for scheduling,
admission, commit and retries. A long registration or blocked renewal can
still consume several ticks. The local monotonic clock must advance
during pauses. An unbounded store clock jump or a suspended local clock
can exceed that assumption. The store independently checks authority at
each read and commit.

A transient admission failure gets one retry. A failed commit gets one
retry with the same id. Registration must return the lease for that id,
store and requested instance. Renewal requires a new id in the same store
and a confirmed `Renewed` before the **previous** budget runs out. An
admission refused for capacity or an expired renewal command leaves the old
deadline in force. A refused worker dispatch, a failed admission or two
failed commit calls also leave an existing grant usable until its deadline.
On the next tick start a fresh renewal with a higher id than any previously
admitted renewal, even one whose replies were both lost. This prevents
an old receipt from acquiring a new budget. A query cancellation
(`57014`) gets no immediate admission retry.

Registration has no previous grant to fall back on. The supervisor stops
when a control call reports an invalid reply, lost epoch, invalid store
clock or missing namespace. A local clock failure or elapsed budget also
stops the handle. No timer tick, receipt replay or delayed reply can restore it.
Expiry reports the most recent failure as its cause and retains up to
one earlier distinct failure. A confirmed renewal clears those diagnostics.

Pass the handle to every remote manager for this epoch. Each cell checks
local authority on admission and resumption. Shutdown or loss retires
both handles of every tracked cell and wakes queued writers even when
an earlier commit is blocked. Call `retire()` when releasing each owner
so the lease can drop the cell and its cached page. An already dispatched
transaction can still commit. A pending renewal can prolong the store's exclusion
of a named replacement. Local shutdown never waits for that transaction.

The host supplies a synchronous control repository, a dedicated worker
and an independent timer. Reserve database connections for control work
apart from ordinary page traffic, using the same store id. Keep the
timer and executors available through shutdown. Separate workers cannot
avoid contention for the store row lock or a full renewal quota.

## Remote render supervision

Install one [RemoteRender](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/RemoteRender.scala)
per remote lease. The render worker uses a synchronous `RenderRepository`.
Give cleanup a separate worker and client of the same namespace. Both need
bounded asynchronous executors and available connections independent of
renewal, view acquisition and release. A worker must enqueue or explicitly
refuse a task. Keep the cleanup worker available while stopping the lease,
then drain outstanding calls before closing the pools.

`renderLoaded` reserves the key before invoking the loader. It checks
the exact token with the store before loading, before encoding and before
building the document. Application work stays on the caller's effect.
The codec's output is copied before the builder runs. Use immutable state
and buffer the response. Publication checks the lease and token at commit.
Even a successful receipt may arrive after expiry or another host's claim,
so the worker also checks that the exact generation is still fresh and the
renderer still has a live lease. Only then can the caller receive the
response. A later expiry can still require a reload at attach.

With PostgreSQL, a successful render without retries uses eight statements
on the render worker. Reservation and publication each take an admission
and a commit. The other four statements check eligibility before the
loader, codec and builder and after publication. All eight lock the store
row and sample the clock. Include network latency and contention with
renewal when measuring page load time before choosing deployment defaults.

The [render state machine](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/RemoteRenderMachine.scala)
records each submission before the worker calls commit. A transient read
or admission can retry once. A failed commit or cancellation can retry
once with its original id. These retries never repeat application work.
After a second commit failure or an unresolved receipt, the request fails
and cleanup runs independently. No unconfirmed response is returned.

| Phase when cancellation, timeout or shutdown wins | Cleanup on the independent worker |
| --- | --- |
| Before submitting the reservation | No page change is possible. Any pending admission expires. |
| Waiting for the reservation result | Cancel that id. If commit won, verify the returned reservation identity and abort that token. |
| Holding a reservation, including during load, encode and build | Abort the exact token. |
| Waiting for the publication result | Cancel that id. Preserve a confirmed publication. If cancellation fails, still attempt an exact abort, which is stale after publication. |
| Publication confirmed | Leave the fresh page available for claim or expiry. |

`maxRenders` bounds active renders and each worker queue, including stale
tasks waiting to run. The monotonic `renderWithin` budget starts before
queueing and must fit within `commitWithin + retryFor`. Every lease check
and maintenance tick expires overdue slots, wakes storage waiters and
revokes further work. A callback already running may outlive that budget.
The host remains responsible for cancelling a stuck application effect.
An ordinary render timeout leaves other views live because both rendering
and fresh rows expire independently of renewal. Even a late receipt that
proves lease loss stops the epoch.

Closing a render frees its active slot immediately, even while its abort
is queued. A burst of cancellations can fill the cleanup queue. If an
abort cannot be queued, the reservation can occupy one of the store's
`unclaimed` places until a sweep after its setup deadline. Allow for
that backlog when sizing `maxRenders` and `unclaimed`.

On each lease tick, schedule at most one sweep of up to `sweepLimit`
due rows. A queued or running sweep skips subsequent ticks. Allow one
additional queue place on the cleanup executor for this task. Stop taking
new hints on shutdown. Each expiry commit rechecks the exact candidate.
An unavailable worker or full receipt window can delay cleanup. Report
failures and let a later sweep on this or another instance reclaim the
expired row. For progress, keep at least one healthy sweeper running and
allow enough receipt capacity for sweeps and renewal.

## Remote acquisition and release

Install one [RemoteOwnership](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/RemoteOwnership.scala)
per remote lease. Use clients of the same namespace for renewal,
acquisition, release and ordinary page traffic. Give each its own bounded
workers and available connections. Executors must enqueue asynchronously
or reject. A release must be able to run even when a claim, a renewal
and an application write are all blocked. The database can still serialize
these operations behind a common lock. Keep the timer and workers alive
until shutdown and drain outstanding calls before closing the pools.

The supervisor reserves one of `maxViews` slots before dispatch. It
refuses a second request for the same page while the slot is occupied.
Each worker queue also holds at most `maxViews` waiting tasks, including
those left behind when callers cancel. Running tasks are bounded by the
host's worker pools. Before submission an abandoned slot can be freed
locally. After submission the slot stays occupied through setup and live
use until the repository proves rejection, release or loss. The supervisor
never reuses a manager for a *different* acquisition.

The [decision model](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/RemoteOwnershipMachine.scala)
keeps each submission tied to its command and operation id. A transient
claim admission failure gets one retry. A failed recovery admission goes
back to the caller because a second admission could bind a later retained
revision. A failed commit gets one immediate retry on its running worker
with the original id. Further attempts wait for a timer tick. As with
renewal, the repository must issue a fresh id for every admission.

If both commit calls fail or the store returns `Pending` or `Unknown`,
the next tick replays the claim or recovery with the same id through
the cleanup worker and its repository client. This bypasses the queue of
new claims. A tick cannot duplicate a call still in flight. The original
acquisition deadline stays in force. A claimed owner must match the
requested page, epoch and acquisition id. Once that owner is known, send
verification back to the acquisition worker. Recheck the token and
revision at the store before delivering the manager to the caller's effect.
Retry a transient verification failure once. If verification fails,
retire the exact token. A replayed receipt alone cannot open another view.

The `claim` and `recover` callbacks cover the logical view lifetime.
Cancellation before submission prevents a late admission from committing.
After submission the release worker races `cancel(id)` against the
original claim or recovery. Either answer can establish the outcome.
If the acquisition succeeded, release that owner immediately with the
chosen crash policy. A late reply cannot touch a successor.

Returning, failing or cancelling starts retirement with that same policy.
The view can call `release(retention)` earlier, before local teardown. The
first policy wins and repeated calls share the same completion signal.
This closes both manager handles and starts cleanup without waiting for
an edit, its reply, reconciliation or an application callback. Scope
completion does not wait for storage. Await the release signal for proof
of release or loss of the exact owner. A stopped lease fails outstanding
signals with `Lost` and leaves the store to apply its crash policies.

When the cleanup executor refuses a release, cancellation or replay, a
returning cleanup worker takes waiting work in order, up to `maxViews`
requests per pass. Even a superseded cancellation can free the last queue
permit. The timer also retries work that still awaits dispatch. A refused
verification waits for the next tick on the acquisition worker. Store
capacity refusals during release and `Pending` or `Unknown` replies wait
for a later tick. Only a definitive refusal to apply a submitted release
allows a fresh admission for that owner. An uncertain result keeps its
original id and deadline.

### Ownership deadlines

The supervisor requires `2 × period < budget ≤ commitWithin + retryFor`
for both budgets. The lower bound allows two scheduled ticks. Leave
additional time for scheduling delays and clock drift. The receipt window
starts at store admission, so a late reply never starts a fresh budget.

The `acquireWithin` clock starts before dispatch, including queue time.
Before the first commit the supervisor requires more than one period
remaining for a retry. With at most one period left it returns `Capacity`
without submitting the id. A held admission can leave a bounded receipt
but cannot change ownership.

| State when the acquisition deadline is observed | Action |
| --- | --- |
| Queued, awaiting admission or admitted without submission | Return `Capacity` and ignore any late admission. |
| Commit or cancellation submitted, outcome still unknown | Stop the epoch, even if a reply is the first observation of expiry. |
| Exact owner known, checking the token or waiting for handoff | Return `Expired`, close the offer and start an independent release with the crash policy. A late check or continuation cannot enter setup. |

The service cannot infer that a page is gone from either result alone.
The store can also report `Capacity` for a resource limit. A new attempt
must check the page again because another owner or expiry can intervene.

| Why a claim or recovery ended | Result | Effect on the page |
| --- | --- | --- |
| The request ran out of time before submission | `Capacity` | This attempt left the page untouched. |
| The store rejected the command at its commit deadline | `Expired` | The command did not apply. An eligible page can still be claimed or recovered. |
| The page's own freshness or retention deadline passed | `Expired` | The page is no longer eligible, even if a sweep has yet to remove it. |
| The owner was known but verification or handoff ran out of time | `Expired` | Release starts with the crash policy. It discards the page or retains it for recovery. |

The `releaseWithin` clock starts at the retirement decision. Size the
cleanup queue for `maxViews` waiting tasks and allow at least one period
plus the time to drain a full burst of releases. Each release normally
requires admission and commit. Reserve enough workers and connections for
replay alongside releases and cancellations. A stalled replay can otherwise
occupy the only cleanup worker. Account for contention for the store lock.
A confirmed release ends the deadline even if the local callback never
returns. An unresolved release stops the epoch.

Clock checks, changes of phase and renewal decisions share one lock.
Inspect all acquisitions due at the same sample so a queued claim cannot
hide a submitted one. Dispatch cleanup outside the lock and check again
before resuming work. Storage calls and application callbacks also run
outside the lock. A timeout reports the phase and the last observed cause
when available. Diagnostics for malformed replies name only the operation
and reply kind, without printing stored bytes or page identifiers.

### Remote component cleanup

A render can remove more children than the edit queue holds. Even a
child with no stored state has an address. The
[component registry](../modules/spoonbill/src/main/scala/spoonbill/internal/ComponentOwnership.scala)
keeps that address closed to a successor until earlier writes and
notifications drain and deletion succeeds. Every delete validates the
current owner and revision, including when a cached snapshot lacks the node.

Each supervised view has a [bounded FIFO](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/RemoteEdits.scala)
for deletes and initial baseline writes. A child with a fixed initial
value can render at a fresh address without writing it. A generated
initial state needs a write. A child waiting for its predecessor renders
a placeholder, then loads from the reopened address. If that address is
empty, it writes its initial state. Reopening many addresses can therefore
produce a second burst of writes.

Only the head can request an edit turn. It has one reserved place behind
existing writers, even with `maxQueued = 0`. Regular transitions and
updates to established components still use the application queue.

| What happens | Effect on the page |
| --- | --- |
| Admission returns `Capacity`, the first commit dispatch is refused, or a store result proves `Expired` or `Cancelled` | Keep the head and the address gate. On the next lease tick recheck the guard and current revision and request a new admission. A child may show its placeholder for longer. |
| A commit may have reached the store | Resolve the original id first. A committed edit takes effect once. An unresolved edit at its deadline retires the view. |
| A delete cannot enter the component queue, fails permanently or reaches its deadline | Retire the view. The page can reload from its initial state and lose unsaved input. |
| A baseline cannot enter the queue, fails definitively or reaches its deadline while waiting to retry | Fail that load. Its placeholder can remain until another render retries it. A running job still outstanding at the deadline retires the view. |

Baseline retries reuse the first encoding. A newer write at that address
wins and the render reads its value. A codec error, local cancellation or
an exhausted page size limit cannot authorize another admission. Store
receipts for a failed lookup stay bound to the same id across ticks.

Retirement on a cleanup failure releases the exact owner with `Discard`.
This includes a guard denying a delete, even when the view requested
`KeepFor`. Retrying after a denial would ask again for permission that
the guard withheld. Keeping the old child could let a successor load
its bytes. Discarding the page sacrifices the root as well. An earlier
explicit release still keeps its selected policy.
The release gets a separate deadline. Other views can continue while it
settles. Losing the epoch stops all of them.

Guarded and resumable frontends close on retirement. A plain socket
keeps its output open for the reload frame. Retirement and DOM publication
share a monitor. Drop the old page's output backlog before sending the
reload. Late renders fail and a protected frame whose check finishes
after retirement is also dropped. A socket
that has already closed cannot carry the reload. The application reports
a failed send. The [remote page service](#remote-page-service) admits
only resumable sockets and long polling. Both check the exact owner even
before the asynchronous failure callback runs. If a socket closes during
that interval, its reconnect gets a finite reload response.

**Sizing.** `maxComponentEdits` defaults to 1,024 including the head.
Allow for the largest overlapping burst of removals and baseline writes.
Even a healthy store can hit this limit when a single render drops a
large list. Count components without stored nodes too.

One `releaseWithin` interval covers each head from before dispatch,
including the wait for a turn and all retries. Start with time for
`maxQueued + 2` slow edits (one running, the queued writers and the head)
and allow extra time for the guard, scheduling, retry ticks and receipt
lookups. A lookup has its own interval from the transition to uncertainty.
It can outlast a waiting head's budget. Neither interval extends a store
deadline. If the [ownership deadlines](#ownership-deadlines) leave too
little room, reduce queue depth or adjust the store receipt window.
The whole queue can take as many intervals as there are jobs.

## PostgreSQL repository

The [JDBC adapter](../modules/security-jdbc/src/main/scala/spoonbill/state/ownership/jdbc/PostgresStateRepository.scala)
in `spoonbill-security-jdbc` exposes
`spoonbill.state.ownership.jdbc.PostgresStateRepository`. It implements
`GuardedRepository`. Supply the PostgreSQL driver with the application. Use the
synchronous adapter on the reserved control worker. For page traffic,
`client[F](blockingContext, serviceContext)` runs JDBC on a dedicated
pool and dispatches both success and failure to the service executor.
This keeps inline continuations on Future and Cats Effect 2 off the JDBC
workers. Supply distinct asynchronous executors that explicitly reject
excess work. Avoid policies that silently drop tasks or run them on the
submitting thread. If the service executor rejects delivery, the global
executor delivers the original outcome. Supply the clients to
[`PageStorage.remote`](#managed-service-construction) to serve pages
from this store.

Cats Effect 3 and ZIO now run JDBC on the supplied pool instead of the
runtime's blocking pool. Cancelling the asynchronous wait can finish
while JDBC work is still queued or a connection is in use. The command
can still commit. During shutdown stop new work and drain outstanding
JDBC calls before closing their connection pool or reply executor.
Fiber cancellation alone gives no evidence that a connection is free.

### Provisioning

Install the [PostgreSQL schema](../modules/security-jdbc/src/main/resources/spoonbill/state/postgresql/ownership.sql)
once with `PostgresStateRepository.initialize(connection)` in a fresh,
dedicated schema. This explicit installation stays separate from the
browser authentication migrations. Use a trusted, fixed search path for
installation and all clients. Use a writable primary and a data source
that supplies clean autocommit connections. Only certify a pool with
`JdbcIsolation.readCommittedOnCheckout` if every checkout establishes
read committed isolation. Set finite pool, lock, statement and network
timeouts. PostgreSQL applies [lock and statement timeouts](https://www.postgresql.org/docs/14/runtime-config-client.html#GUC-LOCK-TIMEOUT)
per lock acquisition and per SQL statement respectively. A cold read uses
two statements. Budget for pool checkout, scheduling, network transfer and
reply delivery as well. A statement timeout alone cannot reliably interrupt
a server blocked sending results to a stalled client.

The internal schema requires an epoch on rendering rows, the
`spoonbill_state_render_v1` eligibility function, the
`spoonbill_state_source_v1` observation function, the
`spoonbill_state_retire_v1` exact-epoch retirement function and the
`spoonbill_state_admit_v3` admission function. For an
earlier development installation, drain the old clients and provision a
fresh schema and store id. There is no in-place upgrade for that prototype.
The adapter sends `ReserveFor` and `PublishFor` so an older receiver
cannot silently accept either command without checking the lease.

`open` resolves the versioned function signatures in the same statement
that loads the limits. An incompatible receiver fails before registration.
If the function disappears at runtime (`42883`), the store reports an
invalid clock or command (`P0001`), or the namespace disappears (`P0002`),
the render supervisor stops the epoch. This can disconnect other views.
The two `P0001` cases share a code, so interpreting that code as a failure
of one render could leave the service relying on an invalid clock.

Size `commitWithin` from the store's admission decision through delivery
of the id and both possible commit attempts, with margin for contention.
After that window a pending command expires. A completed command can
still return its recorded result during `retryFor`. Allow time there for
reconciliation before the store forgets the receipt and returns `Unknown`.
Neither window extends the local lease or cleanup budget.

Call `create(source, limits)` once per namespace and persist the returned
`StoreId`. Each process calls `open(source, store)` to read those same
limits. If creation loses its reply, the exception carries the proposed
store id for reconciliation. A successful lookup with no committed row
raises `Missing`. If creation might still be running, reconcile that same
id after the attempt settles. A failed lookup is a separate `Failure`.
The tables assume trusted writers using the adapter. Keep application
permissions and browser authority separate from storage ownership.

Preserve acknowledged commits and fence the old primary on failover.
An asynchronous standby can be missing the latest operations. With
`synchronous_commit = off`, even a primary crash can lose acknowledged
commits. A stale restore or promotion can then reuse an operation id,
epoch or generation and return an unrelated receipt. If continuity
cannot be established, provision a fresh store id and invalidate the old
handles before serving requests. Never reset a live namespace's counters.

### Ordering and reply loss

PostgreSQL takes the store row lock before sampling `clock_timestamp()`.
This sample fixes the decision time inside the transaction, including for
a request that waited past a deadline. Reads also advance the persisted
clock floor. A forward jump can expire leases and receipts immediately.
If the clock is corrected backwards, time-dependent operations fail until
it reaches that floor again. To resume sooner, retire the namespace and
start a new store with fresh registrations and pages.

Each mutation runs in one autocommitted statement. The store lock lasts
through the statement, so a large result blocked on the network could
hold up other instances' renewals. A read first checks the owner and
returns only its revision under the lock. A lost owner or an exact cache
hit ends the read. Otherwise a second statement on the same connection
reads the revision and nodes in one committed snapshot without taking
the store row lock. It rechecks the full owner and lease against the
persisted clock floor. It can observe a newer edit, but a release,
reacquisition or observed expiry gives `Lost`. Expiry discovery likewise
advances the floor before a separate query returns the bounded hints.
Keep batches small to limit client memory and transfer time.

Admission stores the pending command, including the retained revision for
recovery. Settlement takes only the operation id and the requested action.
The database checks the generation, exact owner, epoch and revision as
the command requires. Changes to the page, its nodes and the receipt commit
together. Page deletion cascades to its nodes in the same transaction.
There is no separate blob collector. Expiry uses the original lease
deadline to calculate retention, even after a replacement registration.

The rendering row references its epoch until publication, abort or expiry.
The foreign key preserves the instance identity for cleanup even when a
replacement has registered. Only owned rows use the epoch's deadline.
Rendering and fresh rows remain ordered by their own deadline and generation.

Before submission the manager can retry lock contention, serialization
conflicts, deadlocks and transient connection failures. The adapter checks
[PostgreSQL error codes](https://www.postgresql.org/docs/14/errcodes-appendix.html)
and excludes query cancellation, schema errors and clock regression.
The adapter keeps the cause on `Failure`. A recognized PostgreSQL refusal
during execution, such as a lock timeout or a backwards clock, leaves the
session reusable. A transport, decoding or cleanup failure can follow a
successful commit. Discard the uncertain connection and check the receipt.
After an uncertain commit, use a fresh connection to resolve, cancel or
retry the same operation id. A replay returns the recorded outcome without
applying the command again. A result of `Unknown` leaves the outcome
unresolved. Renewing a lease changes one epoch deadline and leaves all
page revisions intact.

The store lock serializes decisions across keys in one namespace.
Independent stores have separate locks. Candidate discovery bounds its
output but can scan the store's pages. Admission checks counters on the
locked store row. Inserting a receipt charges its class and forgetting
it returns the place in the same transaction. A rollback undoes both.
Other capacity checks count records within a store or nodes within a
page. Measure contention and sweep cost before choosing production limits.

Long-lived snapshots in the same database can slow every operation by
preventing PostgreSQL from reclaiming old versions of the store row.
Keep long-running reports off this database where possible. Set
`idle_in_transaction_session_timeout` to limit how long an idle session
can hold a transaction open. Include a transaction holding an old snapshot
in load tests when measuring read and admission latency.

## In-memory repository

Each [in-memory repository](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/InMemoryStateRepository.scala)
creates its own store id and monotonic clock. Services sharing that repository
obtain separate clients. One monitor protects the clock sample, ownership
checks, changes to the immutable rows and indexes, and operation receipts.
It serializes decisions across keys. Different stores have independent
monitors. An expired lease loses access immediately, even before a sweep.

All manager handles for an owner use the same row. A read takes an immutable
snapshot under the monitor, then gives the decoder a fresh array. The snapshot
remains readable after retirement. A manager must still have a live owner
to take another one. Writes check ownership before calling the serializer
and check it again when committing the resulting bytes. A stalled codec
cannot block release. After recovery its late write fails with `Lost`.

A missing child has no bytes and may run its initializer. If a stored
child's decoder returns `None`, direct reads and snapshot lookups fail
with `UnreadableComponentState`. Falling back to an initial value would
hide the edit. A loader that writes another unreadable value could trigger
itself on every subsequent render. The failed read leaves the bytes alone,
so a compatible decoder can still read them. Exceptions from the decoder
keep their original type. For the root, `None` on the first read still
selects reload for an unguarded page or denial for a guarded view.
After a successful bootstrap, the unguarded application uses a manager
on the same owner and row that requires a readable root. An unreadable
edit fails the render and subsequent reads instead of silently restoring
the initial value. The write may already have committed. If the codec can
read those bytes again, the edit is still there.

The local manager admits an edit when the bytes are ready. It reads the
current revision and commits the edit in one synchronous step. Overlapping
edits take effect in commit order, so a slower serializer may finish last.
The manager has no additional cache or independently retryable command.
A repository client that previously queued a write against the old revision
gets `Stale`. The two-step receipt protocol still applies to every command
submitted through `StateRepository`.

Rendering, fresh and retained rows have individual deadline entries. Owned
rows share one deadline entry per lease. Renewing a lease moves that entry
once and leaves the page revisions unchanged. A local `sweep(limit)` processes
at most that many due pages and can run even when all receipt slots are
occupied. It returns the number of rows retired or removed. Receipt deadlines
advance separately in admission order. After a long pause the next operation
may process all elapsed receipts, bounded by the configured receipt capacity.
Registration still examines the bounded epoch records.

### Local lease supervision

[InMemoryLease](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/InMemoryLease.scala)
owns one registration. When opened directly it schedules its own periodic
task. A timer installation failure releases the registration. A handle
returned after shutdown is cancelled immediately. When the page store
manages the lease, the store schedules one task for its entire lifetime.
The host supplies the timer and closes the owner of the task before
shutting down its executor. Both entry points require a reporter. The
managed service passes its protected session reporter.

Each successful tick renews the lease and sweeps up to `sweepLimit` due
pages, even if no new page renders. The period must be shorter than the
lease lifetime. At the deadline the store refuses renewal and all manager
access. If renewal or timer installation discovers expiry, the lease
closes and issues one warning without session or instance identifiers.
Explicit shutdown is silent. Both paths settle the remaining owners of
that epoch under the store monitor, bounded by the view limit, and cancel
any task owned by that lease. Other epochs remain live.
Retention starts at the earlier of shutdown or lease expiry. If even the
shutdown clock sample fails, the last good sample supplies the start.

Local registration, reservation, claim and recovery allocate an identity
and its receipt in one store transaction. Renewal, publication, abort and
release need no new identity, so a full receipt window cannot prevent
completion of an admitted render or cleanup. These operations have no
separate network reply. Remote supervision still needs the independent
[operation budgets](#what-can-stop-renewal) and receipt resolution.

The `claim` and `recover` callbacks must cover the lifetime of the **view**.
One transport can disconnect and reconnect within that scope. Each effect
evaluation tracks the exact owner it acquired and checks it again before
entering setup. Returning, failing or cancelling releases the owner using
the selected crash policy unless `view.release` has already settled it.
Retirement can explicitly release storage while an admitted write or
application callback is still pending. The old manager can no longer
commit. The local attachment still waits for teardown under
[ADR 0003](adr/0003-session-and-security-ownership.md).

### Local page lifecycle

[InMemoryPageStore](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/InMemoryPageStore.scala)
belongs to one service. It validates its arguments before scheduling a
task or sampling the store clock. It then installs its fixed-delay task
before registering, so executor rejection leaves the registration available.
An early tick has nothing to renew. If registration throws, the caller
receives that error with any nonfatal cancellation failure suppressed.
An initial refusal also cancels the task. The instance id is generated
once at startup unless supplied by the host.

On lease loss the old epoch stays closed. Until replacement, renders,
claims and recoveries return `Lost`. Each evaluation selects its lease
once. An in-flight operation never changes epochs. The tick that detects
loss attempts one registration on the same store with the same instance
id. Only one tick may run at a time. Requests cannot start a retry.
After a refusal or exception, the [retry schedule](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/LeaseRetryMachine.scala)
waits one period, then two, then four, doubling up to the number of whole
periods in a lease lifetime. A successful replacement resets this delay.
The task installs a new epoch only if the lost lease is still current.
Closing the page store removes the current lease, stops it and cancels
the task. A registration that finishes after shutdown closes its own
result. It cannot reopen the service.

For each render the store reserves the key under a live epoch before
loading or routing application state. It copies the encoded state outside
the store monitor. The renderer gets the exact
`PageRef` for the HTML. It must use the same immutable state and buffer
the response. The store checks the epoch, reservation and setup deadline
before entering the codec, before calling the renderer and when publishing.
Only a successful publication returns the response. The page is then
fresh for its full configured interval and any service sharing the store
may claim it. If the request fails or is cancelled before publication,
cleanup aborts only its own reservation. Cancellation after publication
leaves the fresh page subject to its ordinary expiry.

The new epoch cannot revive a manager from the lost epoch. Delivery must
check the original view's `live` status. Unguarded views that lost their
live state reload under [ADR 0006](adr/0006-legacy-attach-needs-stored-state.md).
Guarded recovery still requires fresh authorization.

### Render reference on the wire

The [page renderer](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/PageService.scala)
can write a reserved page's reference into `window['kfg'].render` in the
initial document and in a reset of the same view. For example, the string
`34b15d4d-a152-44b2-a0db-be6b4b1f0042.9223372036854775807` contains a
lowercase store UUID, a dot and a positive decimal generation. JavaScript
keeps the generation as text to preserve every bit. The device cookie
and session path supply the two parts of the view key. The server checks
that key against the reservation before writing the reference.

The [connection](../modules/spoonbill/src/main/es6/connection.js) captures
the field once. It sends one `__spoonbill_render` query parameter on each
WebSocket handshake, poll, publish and [form or file request](../modules/spoonbill/src/main/es6/spoonbill.js).
The reference stays fixed through a reconnect or transport change.
The browser's random `page` UUID, replay cursor `seen`, socket attempt
`resume` and guarded application location have separate meanings.
A guarded route can itself contain a parameter of the same name inside
`__spoonbill_location`. Authentication endpoints keep their own protocol.

The [decoder](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/RenderReference.scala)
distinguishes an omitted field from an invalid one. Empty, repeated,
noncanonical and out-of-range values are invalid. The ZIO HTTP adapter
preserves repeated values for this bridge field. The store must validate
the full decoded reference at first claim. Each later request needs the
same reference as the live view. A reference grants no access on its own.

**Rollout.** BrowserAuth continues to use its coordinator's own binding.
The default and explicit page stores require exactly one valid reference. A
protocol mismatch causes a reload on socket or poll and HTTP 410 on
publish or transfer. Existing guard and origin checks still run first.
Keep pre-upgrade servers that ignore the field out of the route for new
documents.

## Runtime integration and observable outcomes

The HTML configuration and every first attach carry `PageRef`. The generation
is not an authorization token, but it binds the server-rendered page to its state.
A client from an older protocol that omits it reloads. It must not attach to
whatever happens to occupy the same key. Default ids stay random. If a custom id
generator repeats an occupied key, the second reservation returns `Conflict`.
The service fails the render without changing the existing page. Only the
successful reservation supplies a token to its finalizer. An abort must
match that token and the `rendering` phase, even when keys match.

For shared stores, the store's claim replaces service-local evidence of whether
a page was claimed. Service A may sweep a page that service B rendered or claimed,
but the atomic expiry predicate protects B's owner. Merely loading a snapshot is
not a claim. Repeated claims with the same operation are idempotent. Another
owner gets `AlreadyOwned`. Route reconnects to the existing view.
If the receiving server cannot reach that view, it refuses the request
or tells the page to reload. Distributed replay and live view transfer
are outside this proposal.

With resumable delivery, both WebSocket and long polling resume the same
live view using their existing frame/cursor rules. Resume does not release or
reclaim storage ownership. If the view is gone, finding a retained snapshot is
insufficient to resume an unguarded browser. Reload under ADR 0006. A guarded
reconstruction uses the application address and its existing authorization and
whole-document protocol. A future unguarded whole-document feature can use
`recover`. It is not implicitly enabled here.

### Unguarded service integration

The private [service builder](../modules/spoonbill/src/main/scala/spoonbill/server/package.scala)
accepts a page store owned by the host. This path requires an unguarded
service with no separately configured storage. In [development mode](#development-mode-and-serialized-state)
it uses the same configured page store, including for the public default.

[SessionsService](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/SessionsService.scala)
uses the configured session idle timeout for the fresh page lifetime.
The store's render deadline covers loading, routing, encoding and
building the response. A competing render fails before calling the
loader. A response started before lease loss cannot publish on the
replacement epoch.

The first poll or resumable socket starts a
[view lifetime](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/LegacySessionLifecycle.scala)
in a child of the attach effect. A plain socket cannot enter this path.
The service arms its existing ten-second setup deadline before submitting
the child. A queued child that misses the deadline cannot claim a page.
After a claim, the deadline can release the exact owner and tell the page
to reload even while setup is blocked. Only a successful setup can publish
the view. The [setup decisions](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/LegacySessionMachine.scala)
prevent an already-dispatched timeout from retiring that published owner.

The request waits for readiness. The child keeps the claim until the
logical input ends or the view goes idle. Losing one poll or one physical
socket leaves the view alive. Failed setup, unreadable state and final
retirement discard that acquisition. There is no restore by key.
Release precedes application and extension teardown, so an old callback
can finish after the next generation has started.

The owner fiber, component cleanup and bounded extension calls use the
application executor. If it rejects a task during shutdown, the owned
view runs that task on the submitting thread via `ExecutionContext.parasitic`.
This lets cleanup reach `onDestroy` even if resuming the owner or draining
components would otherwise stall. The extension runtime retains its own
dispatch and rejection handling. A failed child start settles the wait
and cancels its deadline. The host should still close the store before
shutting down its executors.

The transport and application registries distinguish generations of
the same key. Requests check the original owner's liveness on input,
replay, and after waiting for a frame. Socket delivery checks the attempt
again after encoding. A poll whose headers were already selected fails
the body pull if the view has since expired. Form and file requests use
the same live view, including checks after reading a body or producing a
download chunk. A failed owner check closes the frontend and ends its
output. Ordinary retirement can still deliver a final reload frame.
A replacement lease never revives an earlier view.

The service checks the owner before each extension state or message
delivery. If the owner has gone, the queued delivery stops without an
extension error. A remote epoch failure still produces one service error.
Failures from the extension's own callbacks keep their usual reporting,
even when the callback encounters a lost owner during shutdown.

The store can fence a view before its shutdown notification arrives.
Queued transitions, renders, timers, component loads and unguarded browser
input can reach the owner check during that interval. For these operations
the runtime skips the extra error report when the view's own check or
state manager refuses the work with `Lost`. A remote view's component
edit queue can refuse a late load before the state manager sees it, so
both identify refusals from the same owner.

Failed input still closes a resumable view, and `transitionForce` still
returns the refusal to its caller. An application throwing
`StateRepository.Rejected(Lost)`, a refusal from another view and a
capacity failure still produce their usual reports. Component cleanup
failures keep their own reporting rules.

A guarded view checks its page owner before accepting each incoming
message. If ownership has ended or the view has stopped, it drops the
message and disconnects as on transport EOF. Failures of the check,
transport or idle timer still propagate. The guarded input loop reports
a malformed frame or a full queue once. DOM and history readers receive
the original error, and the private client message loop stops quietly.

### Remote page service

The private `ManagedPageService.openRemote` factory builds one
[RemotePageStore](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/RemotePageStore.scala)
per application instance. The [page store interface](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/PageStore.scala)
shares rendering, fresh attachment and shutdown with the in-memory service.
The unguarded factory refuses guarded and projected namespaces before
registration. Use the [guarded factory](#remote-guarded-service) for those stores.

Supply six clients of one namespace. With PostgreSQL, open each with the
same store id. Use synchronous clients for renewal, render, render cleanup,
acquisition and release, each with a separate bounded worker and reserved
connections. Use `client[F]` for page reads and edits with its own blocking
pool and service reply executor. The service checks that the limits agree.
The host must also verify the namespace and actual resource separation.
Wrapping one executor in several execution contexts cannot provide that
separation.

Configure [receipt capacity](#receipt-capacity) before opening a remote
host. A claim for a missing page uses the ordinary quota. It cannot
consume the places reserved for renewal and release.

The factory installs the timer, supervisors and routes before starting
registration. Keep the handle immediately and wait for `started`, then
check `isReady`. Page operations during registration fail closed.
Close can stop a queued or blocked registration. The timer, worker pools
and connection pools belong to the host. Keep them available for shutdown
and drain outstanding calls before closing them.

One epoch covers the whole handle. `termination` reports normal shutdown
or the reason the lease stopped. It can complete before application
teardown. On either outcome the service stops renewing, revokes managers
and signals all pending and published views independently. Start a new
handle to replace a stopped service. An in-flight command can still commit.
On [graceful shutdown](#graceful-remote-shutdown), the store can settle
the whole epoch. On expiry it applies the stored crash policy to each
abandoned owner. Unguarded views use `Discard`.
Fresh published pages keep their own deadlines and can reach another host.

The ten-second setup timer takes a cancellation action before remote
admission. If it fires while the claim is queued, a later worker cannot
submit it. After submission the [ownership supervisor](#remote-acquisition-and-release)
resolves the original id independently and discards any owner obtained.
A blocked bootstrap read cannot delay the reload. Successful publication
disarms this cancellation. A normal idle timeout revokes the owner and
starts release before application teardown. Neither timeout waits for a
database reply. The acquisition and release budgets remain in force.

If one view loses its owner, the service cancels its logical input even
between polls or sockets. This wakes retirement without waiting for the
next client request. A transport checks that view's manager before using
cached output and after encoding. A retry of the original reference can
only reach the same live view or receive a reload.

A repository failure that invalidates the namespace or clock stops the
entire epoch, including other views with cached frames. The JDBC worker
reports this failure before handing the result back to a possibly
cancelled effect. Each client binding targets only its original epoch.
An exception from application code or a codec cannot revoke a sibling
view by imitating a repository failure.

### Remote guarded service

`ManagedPageService.openRemoteGuarded` requires a custom guard without
separate bootstrap storage. The store's namespace fixes the projection
policy before the HTTP render. All six clients must name the same store
and limits. The acquisition client must support
[guarded observation](#guarded-repository-commands).

The service bounds observation before it opens a guard. A late observation
cannot open a guard. If observation fails, the service cancels the input
and returns the original error even if cancellation also fails.

The normal setup deadline covers authorization,
acquisition, initialization, confirmation, the initial render and the
browser-ready frame. Loss of the owner or host wakes the current setup
wait. So does a disconnect once the frontend is reading input. The service
reserves the pending callback before releasing the exact claim so a reply
triggered by release cannot change the outcome. Release precedes the drain
of admitted writes, even with a database call outstanding.

A cancelled claim or loss of ownership during setup fails the attachment
with `SessionAccessDenied`. A stale page or a capacity refusal during live
setup still asks the browser to reload. Each recovery requires the guard's
own authorization and a checked application address.

Observation and confirmation share the acquisition worker. Each epoch
allows up to `maxViews` waiters for these calls combined. A database call
can outlive its waiter. Bound the worker pool as well. An acquisition retry
keeps the original source. After confirmation the supervisor verifies
the owner again before setup proceeds. A missing rejection reason or a
revision below the acquired revision stops the epoch. If the reply was lost, retry
the same id. When release races confirmation, the store decides which
committed first. A committed confirmation can therefore permit retention
even if the original caller never received the reply.

For projected stores the [local state manager](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/ProjectedStateManager.scala)
starts empty on each acquisition. It checks the marker at the store
without decoding it and then checks the exact manager under the lease
lock before accessing local objects. The provider owns projection
persistence. A delayed save cannot publish into a released view. A
queued component baseline initializes only an empty address. A newer
transition at that address wins.

### Host shutdown

The internal [ManagedPageService](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/ManagedPageService.scala)
opens one page store and lends its service to the host's listeners.
If construction fails after registration, it closes the store and keeps
the construction error primary. The host owns the repository and timer
executor. It closes the handle once it stops serving that application,
before taking down the executors or effect runtime. Stopping an individual
listener need not mean that the application is stopping.

When a managed page store cannot serve a new render, a long poll that
would order a reload gets HTTP 503. The document keeps its retry loop
and can reach a replacement host. This includes the interval between a
local lease expiring and maintenance replacing it. The usual reload
rules apply again when the service is ready. Losing a single view on a
ready service still triggers a reload.

Each unguarded first attach registers a shutdown callback before dispatch, including
while it is waiting to claim a page. A failed or timed-out attach drops the
callback. A published view keeps it across transport breaks until retirement.
The registry spans lease replacements so that old local views also get the
signal. A close refuses new registrations, fences managers and stops renewal
before submitting the callbacks independently on `ExecutionContext.global`.
Close is idempotent and can return while application cleanup is still running.
The host must keep its runtime available for that work. A fresh, unclaimed
page remains available to other hosts until its normal deadline.

Shutdown cancels the logical input and uses the existing setup decision to
refuse a queued or suspended attach. A published view follows its usual
retirement path. The idle watch drops its progress stream and cancels even a
timer handle that arrives after shutdown. Owned views borrow the runtime
scheduler so each service replacement need not leave a timer thread behind.
The [Cats Effect 2 adapter](../interop/ce2/src/main/scala/spoonbill/cats/package.scala)
resolves each context shift on the supplied executor. Caching shifts by
executor kept a reference to every retired service and could route work to
an earlier host with an equal executor.

The [standalone browser fixture](../modules/standalone/src/test/scala/spoonbill/standalone/RendererAcceptanceBrowserFixture.scala)
closes the old handle on replacement and the final one on shutdown.

The [standalone application](../modules/standalone/src/main/scala/spoonbill/standalone/SpoonbillApp.scala)
uses `spoonbillService(config)` by default. Override `openPages` to transfer
a fresh managed service to each run. For example, in a
`SpoonbillApp[Future, Array[Byte], Int, Unit]` with a
`PageStorage[Future, Int]` named `storage` and a host-supplied
`ScheduledExecutorService` named `timer`, use

```scala
override protected def openPages(cfg: SpoonbillServiceConfig[Future, Int, Unit]) =
  Some(storage.open(cfg, timer))
```

The host registers cleanup before waiting for `started`. Registration
must succeed and the handle must be ready before binding. Readiness is
checked again before announcing startup. A terminal storage failure
stops the listener and fails the run. A temporary loss of readiness
during local lease replacement returns HTTP 503 to new requests while
the server remains running.

Use `runServer()` to obtain the server effect with its JVM shutdown
hook. Cancelling a cancelable run releases the listener and closes the
handle, including while registration is pending. Keep the timer and
remote workers available until the run ends. On Cats Effect 2 and Monix,
cancellation can return before a pending acquisition finishes releasing
its resources. Keep the borrowed pools available through that cleanup. See
[graceful remote shutdown](#graceful-remote-shutdown) for the limits of
closing during registration.

To share one service across listeners, open it outside the app, await
startup and check readiness. A call to
[`buildServer`](../modules/standalone/src/main/scala/spoonbill/standalone/standalone.scala)
only borrows a service, so stopping one listener leaves other listeners
free to use the same service. The owner closes the handle and awaits
`termination` after stopping dispatch on all listeners.

The [standalone host](../modules/standalone/src/main/scala/spoonbill/standalone/StandaloneHost.scala)
owns the handle, listener and JVM hook for one run. A failed start or
cancelled run releases what it acquired in reverse order. A resource
that arrives after cancellation releases itself, including on Cats
Effect 2 and Monix where cancellation can race a masked acquisition.
The hook and the application share one stop. A managed run lets admitted
requests finish. If shutdown has begun when the host returns an HTTP
response, it sends `Connection: close` and closes after the body. It
does not dispatch buffered requests after that response. On a connection
still waiting for a request, a new request or upgrade gets HTTP 503 and
the connection closes. Both callers wait for page service termination
before waiting for the graceful drain.
If the accept loop fails first, the application still stops renewal while
requests drain. If a failed connection also interrupts the drain, the
failure that triggered shutdown remains primary.
An idle connection with no pending request can still wait for the header
timeout. An active response stream can also delay shutdown.

`SpoonbillApp.main` owns the JVM. After a failed start or run, including
terminal page loss, it shuts down its default channel group, reports the
error and exits with status 1. This allows a supervisor to restart the
process even when an application worker is still running. A graceful
drain can delay exit. The JVM can exit before a view even starts
`onDestroy`. To give views time, register a JVM shutdown hook that waits
for application cleanup signals up to a deadline. Keep the executors
needed for cleanup available during that wait.

In a shared JVM use `runServer()` and handle its result in the caller's
effect. This also applies to tests and in-process launchers. Each evaluation
keeps one non-daemon thread alive until the run succeeds, fails or is
cancelled. A caller of `buildServer` owns the process lifetime and should
wait for the listener's `awaitShutdown()` before returning from `main`.
Close the channel group after the last run. The default group has its own thread
pool so closing it leaves the application executor available for pending
view cleanup. The host owns any supplied channel group, maintenance timer,
storage workers and effect runtime. Shut down dedicated executors when
their work finishes and leave shared pools available to other users.

### Akka HTTP and Pekko HTTP

Use [`managedAkkaHttpService`](../interop/akka/src/main/scala/spoonbill/akka/package.scala)
or [`managedPekkoHttpService`](../interop/pekko/src/main/scala/spoonbill/pekko/package.scala)
to open one [managed handle](../modules/spoonbill/src/main/scala/spoonbill/server/ManagedHttpRoutes.scala)
per application. Pass the supplied configuration to `PageStorage.open`.
The adapters preserve its executor and replace only the default reporter
with actor logging. The `akkaHttpService` and `pekkoHttpService` factories
return the same kind of handle with the default store. BrowserAuth owns
its own storage.

In a [simple Akka app](../interop/akka/src/main/scala/spoonbill/akka/SimpleAkkaHttpSpoonbillApp.scala)
return a fresh handle from `service`. This example assumes the state
codecs are in scope and uses a configuration `cfg` with a matching
`PageStorage` named `storage`. This run owns
`timer` (a `ScheduledExecutorService`) and `workerPools` (a
`Seq[ExecutorService]` of storage workers, empty for local storage).

```scala
import scala.concurrent.ExecutionContext
import spoonbill.akka.{AkkaHttpService, managedAkkaHttpService}
import spoonbill.server.ManagedHttpRoutes

private given ExecutionContext = actorSystem.dispatcher

def service: ManagedHttpRoutes[AkkaHttpService] = {
  def stopExecutors(): Unit = {
    timer.shutdown()
    workerPools.foreach(_.shutdown())
  }
  val pages = try managedAkkaHttpService(cfg)(storage.open(_, timer))
  catch {
    case scala.util.control.NonFatal(error) =>
      stopExecutors()
      throw error
  }
  pages.termination.onComplete(_ => stopExecutors())(ExecutionContext.global)
  pages
}
```

In a [simple Pekko app](../interop/pekko/src/main/scala/spoonbill/pekko/SimplePekkoHttpSpoonbillApp.scala)
use `managedPekkoHttpService` and `ManagedHttpRoutes[PekkoHttpService]`.
Use `main` or the protected `bind(host, port)` to give the app ownership
of that run. Calling `service` again can open another registration.

For the default storage, use
`def service: ManagedHttpRoutes[AkkaHttpService] = akkaHttpService(cfg)`
or `def service: ManagedHttpRoutes[PekkoHttpService] = pekkoHttpService(cfg)`.
The simple app can still borrow a service from a separate owner.
An embedding host should retain the handle, use
`handle.routes.bind(host, port, httpConfig)` for each HTTP/1.x listener,
and close the handle once the listeners have drained. A native route
obtained with `handle.routes(httpConfig)` relies on the host for connection
lifetime. See [the listener migration guide](migration-v17.md).

The [host](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/ManagedHttpService.scala)
installs shutdown before waiting for registration. It checks readiness
before binding and before returning the listener. Failed startup waits
for page retirement and preserves the startup error. Shutdown can
interrupt pending registration and terminates any late listener.
Terminal page loss stops the listener and the app's default actor
system. A supplied system stays up. The example uses an executor
independent of the actor system to start graceful shutdown of the
dedicated pools. Leave shared pools to their owner until all users finish.

Spoonbill's scheduler uses daemon threads. A pending timer alone cannot
keep the JVM alive. A storage worker waiting for a database reply can
still outlive shutdown. Set database timeouts and monitor the listener.

For a supervised JVM dedicated to one simple app **using its default
actor system**, you can have coordinated shutdown exit the JVM with a
failure status. Put the following in `application.conf`. For Pekko use
`pekko.coordinated-shutdown` instead.

```hocon
akka.coordinated-shutdown {
  exit-jvm = on
  exit-code = 1
}
```

With these settings, terminal page loss, a failed start and even a
programmatic stop can trigger a supervisor restart. Leave `exit-jvm`
off for in-process tests, shared JVMs and apps that supply an actor
system. A simple app with a supplied system terminates its unused
default system during startup. Enabling JVM exit there can end the
process before the listener binds.

During coordinated shutdown the service unbind task starts page retirement
and asks the HTTP binding to terminate within `shutdownTimeout`
(three seconds by default). Page retirement can revoke a page-owned
download. Retire pages first for normal shutdown. If downloads must
survive a planned restart, drain the binding first and retire pages
even on timeout. A WebSocket held by a live page or a route that never
answers can keep the drain pending until its deadline. The unbind task
also waits for retirement and attached WebSocket streams. An earlier page loss remains visible on `termination` and
does not fail a later unbind task. The task reports new retirement or
drain failures. The actor system's phase timeout still applies. If coordinated
shutdown is disabled, system termination only initiates cleanup. Keep
the timer and workers available through the handle's `termination` and
the effect runtime available for any remaining application finalizers.
After SIGTERM or a configured JVM exit, the process can end before a
view runs `onDestroy`. To give views time to finish, register a task
in `before-actor-system-terminate` that waits for the application's own
cleanup signals up to a deadline. A blocked storage call can outlast
that wait. Avoid relying on `onDestroy` for guaranteed cleanup.
The [limits on closing during registration](#graceful-remote-shutdown) apply.

An embedding host can open the same handle directly. Install cleanup
before waiting for `started`, check `isReady`, observe `termination` and
bind each listener with `handle.routes.bind(host, port, httpConfig)`. Unbinding one listener
leaves the registration and live views available to the others. Close
the handle when the application stops. While registration is pending,
during a temporary loss of readiness or after close, the routes return
HTTP 503 for new requests and WebSocket upgrades. A late handoff
releases its prepared response.

### ZIO HTTP

The public [ZioHttpSpoonbill.managedService](../interop/zio-http/src/main/scala/spoonbill/zio/http/ZioHttpSpoonbill.scala)
opens one page service per evaluation. Acquire it once in the application
scope and share `handle.routes` across listeners. A listener with a shorter
lifetime can borrow the routes without closing the application.

For example, given a ZIO 2 `Task` application with an implicit
`Zio2Effect[Any, Throwable]`, a configuration, a `PageStorage` and a timer,
keep the server layer outside the application scope. That way the pages
start retiring before the server drains.

```scala
import spoonbill.zio.http.ZioHttpSpoonbill
import zio.ZIO
import zio.http.Server

ZIO.scoped[Server] {
  new ZioHttpSpoonbill[Any].managedService(config)(storage.open(_, timer)).flatMap { handle =>
    Server.serve(handle.routes).raceFirst(handle.awaitTermination)
  }
}.provide(Server.defaultWithPort(8080))
```

`raceFirst` ends the serving effect on either success or failure of
`awaitTermination`. This lets the caller observe terminal lease loss even
when the listener is still healthy. An application sharing a server can
observe the same effect independently. Check `handle.isReady` before
advertising readiness. A temporary local lease replacement can clear
readiness and return HTTP 503 without ending the application.

Validation runs before registration. The adapter installs cleanup before
the interruptible wait for registration. A failed or interrupted startup
releases the handle even if the caller recovers inside the same scope.
A failed bind or interruption that ends the application scope also releases
the handle. Scope cleanup waits for page retirement. Keep the borrowed
timer, workers and runtime available until it finishes. The host still
owns these resources. A custom wrapper must complete `termination` on
shutdown, even if `close()` throws. `service(config)` returns the same
scoped handle using the default store. Browser authentication providers
keep their separate lifetime.

Closing the scope signals shutdown and closes the page service. Terminal
service loss also signals the sockets while the scope is open. Requests
that reach the installed routes after shutdown receive HTTP 503. ZIO HTTP
keeps installed routes, so replacing an application at the same path needs
a fresh server or a dispatcher that the host can switch. A pending
[WebSocket setup](../interop/zio-http/src/main/scala/spoonbill/zio/http/WebSocketSetup.scala)
waits for shutdown or the deadline even when middleware masks interruption.
The wait remains cancellable so attachment can stop it immediately.
If the application has stopped when the service returns an upgrade, the
adapter releases it and returns HTTP 503. A handler that takes ownership
checks the shutdown signal before starting and while running, even for
a terminal reload that ignores input cancellation. Keep the runtime
available for socket cleanup and view finalizers, which can finish after
scope exit.

### Guarded retirement

The internal [ManagedPageService.GuardedRepository](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/ManagedPageService.scala)
creates a separate storage namespace. Share one such object only between
hosts of the same application, codec and authority. An unguarded service
cannot open a client on it. The host chooses `Discard` or a bounded
`KeepFor` at construction. This path accepts a custom guard with no
separate bootstrap storage. It never uses development files. The host
selects the [projected snapshot policy](#projected-snapshots) before
rendering any page in the namespace.

The HTTP service reserves before loading state, checks the application
path and HTTP authority, runs any registration hook and rechecks access
around rendering. Only a published page can attach. Guarded connections
still require an allowed origin and an uncompressed WebSocket. A poll,
an unguarded replay attempt or a missing render reference cannot claim
the page.

Before calling a guard, the store checks the exact render, expiry, capacity
and service lease. The resulting [attachment handle](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/GuardedPage.scala)
has no payload. For a fresh render the service takes the local attachment
and calls `open`. For a retained page it checks the reported application
address and calls `resume`. Recovery requires a fresh guard with an
ownership epoch to reset the whole document. Without the hook or epoch
the page reloads. A refused opening never takes the stored state.
The store rechecks the original lease, page and phase at acquisition.
For recovery it also matches the observed revision. An intervening
recovery changes that revision even if the other view made no edit.
No failed claim falls back to a lookup by session id.

[GuardedSessionLifecycle](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/GuardedSessionLifecycle.scala)
registers shutdown and arms a ten-second setup deadline before dispatch.
The guard must authorize the initial state before the application starts.
Storage liveness and guard authority are checked independently throughout
the view. Cancellation or timeout seals the acquisition slot, including
when the manager wrapper never reached the caller. A guard returned to
an abandoned waiter is closed by the existing late-guard protocol.

Under [ADR 0003](adr/0003-session-and-security-ownership.md), retirement
stops extension and component admission and denies access before releasing
the store owner. The release does not wait for frontend cancellation,
admitted writes or application callbacks. A write committed before release
can survive in the retained row even if its reply is still pending. A
later commit fails. The local drain still has no timeout. Its ten-second
warning is diagnostic. Neither release nor lease loss frees the local
attachment before teardown finishes.

The storage transaction governs only this store. It cannot undo a
separate snapshot save or an external effect that already ran.

`BrowserAuth` already has provider ownership and `BoundedPresentationStore`
leases. Its coordinator must still check provider authority independently
of storage. A renewed instance lease cannot extend that authority. See
[BoundedPresentationStore](../modules/spoonbill/src/main/scala/spoonbill/state/BoundedPresentationStore.scala)
and [GuardedStateManager](../modules/spoonbill/src/main/scala/spoonbill/state/GuardedStateManager.scala).

### Guarded reconstruction

A custom guard without snapshots can select `ApplicationStateInitialization.Reconstructed`
on the first attachment or on recovery. Even the first attachment requires
a guard epoch because the freshly loaded document can differ from the
HTTP render. A first guard without that epoch is denied. A recovery without
one reloads as for retained state. Neither failure consumes the page.

The bridge request must report the current application location. A missing
location reloads and an invalid one is denied. The service validates it
before calling `resume` on recovery, or before claiming a fresh page for
reconstruction. The loader receives this path and query with the current
handshake headers and cookies. The router runs against the loaded state.
The guard connects and authorizes that result. No previous root or child
is used to build the new document.

The store initially claims the exact page with `Discard` for both release
and lease loss. The service writes the new root, reads it back and obtains
authorization for the decoded value before calling the guard's
acknowledgement. Only after that succeeds can the same live owner enable
the configured retention policy. Confirmation changes the policy without
changing the payload or its revision. Publication still requires a live
owner and current guard authority.

This order trades retry for safety. Once the provisional claim succeeds,
a failed load, cancellation, timeout or lost host before confirmation
discards the entire generation, including any earlier retained state.
The browser must reload. A late acknowledgement cannot revive it.
A callback already running outside the store can still have external
effects. A remote adapter must check the same owner and lease at the
receiver when it enables retention.

### Projected snapshots

The HTTP response precedes the guard's decision to supply a
[snapshot session](../modules/spoonbill/src/main/scala/spoonbill/snapshot/ViewSnapshotSession.scala).
For this reason the local `ManagedPageService.GuardedRepository` takes
`projected = true` at construction. The remote service reads the policy
from `Namespace.Projected`. All hosts using that repository share the policy. The
default remains full serialized state. Opening a guard with the wrong
policy fails before the service claims the page or initializes a snapshot.
Use separate repositories for the two policies.

The HTTP service renders the authorized state and publishes a zero-byte
marker under the exact generation. The marker carries the ordinary page
lifetime and ownership checks. It holds no application or component bytes.
Even the first attachment needs a checked application location and a full
document reset. The snapshot session supplied by the guard provides the
reset epoch. If the guard also supplies an explicit epoch, they must agree.
Recovery still requires the guard's independent `resume` decision.

Both `Retained` and `Reconstructed` start with the current request, load
and route a fresh root, call `connected` and authorize the result. The
snapshot session can then restore selected presentation fields. For example,
the fixture restores a click count while taking the route from the current
browser location. The guard checks the restored state before the service
acknowledges reconstruction or starts the application. Only
`Reconstructed` has an acknowledgement callback. The marker remains
provisional until all required checks and callbacks succeed.

Each attachment gets a new in-memory manager. Its root and child values
stay local. The in-memory store checks the exact owner and lease in the same
step as each read or mutation. The remote service first checks the marker
at the store, then checks local ownership under the lease lock while
accessing the map. Historical snapshots keep the values they
captured. The application must treat those values as immutable. The
configured node count bounds the local map. The byte limit applies to
the marker and cannot bound the heap occupied by live application objects
or the size of the external projection.

Authorized root edits wait for the provider's save before local publication.
Retirement can release the marker while a save is pending. Local teardown
still drains the admitted write. A late reply cannot publish into a retired
or replacement view. The provider must check its own owner and revision
when saving. An external save that committed before cancellation can be
visible on a later recovery. Dropping the marker never deletes the provider's
snapshot. A custom guard using projected state must select the projected
namespace explicitly. BrowserAuth continues to own its snapshot policy.

### Component state on recovery

A parent edit can commit just before a view retires. The next render
would have replaced a child and removed its state, but it never ran.
The retained snapshot now contains the new parent and the previous child.
For example, the new parent might put a search box where an editor was.
Both components can use the same address and both can decode a string.
The search box must never receive the editor's text.

With full state, the managed guarded service restores the committed root
for `Retained` or builds a fresh one for `Reconstructed`. With a projection
it always builds a fresh root. All modes start **every child** from its
initial value or loader when acquiring a retained page.
The stored node address carries no component identity
across view lifetimes. This also resets edits held only in a child that
appears unchanged. Keep values that must survive this recovery in the
authorized root or in application storage. A failed guard opening leaves
the retained snapshot intact. Once storage recovery commits, a later
setup failure cannot bring back the discarded children.

This rule applies to a new guarded owner. A short unguarded transport
break keeps the live component tree and its state. BrowserAuth snapshot
policies remain unchanged.

## Invariants and representative model traces

The following properties must hold for arbitrary interleavings.

1. A published generation holds the snapshot rendered for its page, or
   only an ownership marker in a projected namespace. No attach synthesizes
   an unguarded initial state from a bridge request.
2. A generation has at most one valid owner, whose instance epoch must
   be live. Claim and unclaimed expiry cannot both succeed. A detached
   transport leaves ownership intact.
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

Use a pure transition model with two services, two storage instances,
two views on one instance, successive epochs, generations, owners,
revisions, deadlines and queued commands whose commit and reply are
separate events. Include cancellation before commit and
reply loss after commit. Compare the Scala transition decisions with generated
tables. Prove stale-generation exclusion and claim/expiry exclusivity over
unbounded identities, not just the bounded traces below.

| Trace (arrows are ordered events) | Required result |
| --- | --- |
| A publishes G → B claims G → A expires its old candidate | B's state survives. Expiry is stale. |
| Publish G → expiry commits → claim G | Claim is expired/missing. Page reloads. Reverse the last two events and expiry cannot delete. |
| Reserve A at key K → reserve B at K → B's cleanup runs | B conflicts and has no token capable of changing A. A can publish and attach. |
| Reserve under E1 → E1 expires → register E2 → publish with E1 or substitute E2 | The first attempt returns `Lost` and the second returns `Stale`. The original token still permits abort. |
| G1 expires → G2 publishes at the same key → an old tab tries to claim G1 | The tab reloads. G2 stays fresh for its own page. |
| Release G1 starts → G1 becomes absent → publish G2 → delayed physical delete of G1 | G2 remains. Both logical and physical deletes are generation-scoped. |
| Instance A crashes → replacement starts with fresh id B while A's epoch is live | B can register and claim new pages immediately. It cannot take A's owned views. |
| Restart with stable id A before E1 expires → register again at expiry | The first attempt returns `AlreadyActive`. A new registration can obtain E2 at expiry without waiting for a sweep. |
| Epoch E1 expires with two owned views → E2 registers under the same instance id → late E1 renewal and write before sweep | Both commands fail. E2 cannot revive either E1 owner. Each row follows its recorded crash policy. |
| E1 expires → G becomes retained → authorized recovery under E2 → late E1 release or sweep | G keeps its new owner. Neither the old token nor the old expiry candidate can remove it. |
| Release O1 to retained → recover as O2 within the same epoch → late O1 write | The epoch is valid but the acquisition id differs. The write fails. |
| Parent replaces child → parent commits → view retires before render → guarded recovery on a peer | The peer keeps the new root and initializes the replacement without reading the old child at the same address. |
| Renewal commits → reply is lost → local budget runs out → retry returns the original success | The service stays stopped. The late reply cannot restore its managers. |
| One view retires → its instance renews → another view writes | The retired token stays invalid. The second view can write with its original owner token and expected page revision. |
| Claim commits → caller cancels before reply → other views continue working | The service resolves the claim and releases that token without waiting for another attach. |
| Guarded view retires with an admitted write stalled → drain warning fires → `KeepFor` release is confirmed within budget → write attempts commit | The store rejects the write. The retained state excludes it. The epoch keeps renewing and other views continue. |
| Write commits → reply stalls → `KeepFor` release commits | The retained state includes the committed edit. Its late reply cannot reopen the manager. |
| Application destruction hangs → storage release is confirmed → release deadline passes | Local cleanup still holds the attachment. Another view on the same epoch can write and the instance can renew. |
| Claim or release outcome stays unknown at its storage deadline → success reply arrives late | The service has stopped serving and renewing the epoch. Late success cannot revive it. |
| Read revision 1 starts → write revision 2 commits → read reply 1 arrives | The reply cannot downgrade the cell. Subsequent reads see revision 2 or later. |
| Write commits → reply fails/caller cancels → operation resolves | No old value is served as authoritative. Resolution records the committed revision exactly once. |
| Publish is cancelled while pending → abort wins → late publish | Publish is rejected. If publish and claim won first, abort cannot delete the owner. |
| Socket closes → instance renews → socket resumes with cursor | Same owner, generation and page revision. Replay rules apply. No storage release. |
| View retires → unguarded reconnect finds retained state | Reload, even though storage can read the state. |

The existing [formal verification guide](../modules/core/formal/README.md)
does not currently prove these distributed interleavings. New proofs cover the
pure decisions. Adapter conformance tests must establish atomicity, clock and
crash/retry behavior of actual repositories.

## Retention and migration

Set explicit limits for rendering reservations, fresh pages, instance
epochs, outstanding cleanup, active ownership, retained payloads and
retry receipts, plus maximum node count and bytes. A periodic service
job sweeps bounded batches even when no new pages arrive. Shared
repositories must have a documented maintenance owner. Multiple sweepers are
safe. Stop the job with the service. Repository TTL alone is not safe unless it
checks the same phase and ownership predicates atomically.

The default memory store can retain retired payloads for reconnect/recovery as
configured, but no stale manager becomes valid again. Unclaimed pages do not
consume the retained-view allowance.

### Development mode and serialized state

Managed pages keep using their configured store even when `spoonbill.dev=true`.
The flag still refreshes stylesheets on attachment. A saved render indexed
by session cannot identify a store, generation or acknowledged browser
revision. Using that render could install handlers for a different document.
An owned view therefore never reads, quarantines or writes a session render
file. [ApplicationInstance](../modules/spoonbill/src/main/scala/spoonbill/internal/ApplicationInstance.scala)
makes that choice once per view, independently of later changes to the JVM
flag. Guarded views also skip the file lookup entirely.

Leave the old `sessions` and `render-contexts` directories, including
`.invalid` markers, to the 14.x service. There is no automatic conversion.
With a new in-memory repository, old tabs reload and unsaved edits may be
lost. With the same repository, recovery still requires the live replay
window or the [guarded recovery protocol](#guarded-retirement). Any future
file-backed store must publish the payload and generation metadata atomically
and check ownership on every change.

The page store serializes the root before returning HTML and serializes
each node update before commit in both modes. Applications moving from the
14.x in-memory default should test the round trip of populated state,
including child components and fields filled only after a user action.
Keep live request objects, streams and mutable buffers out of page state.
The [form example](../examples/form-data/src/main/scala/FormDataExample.scala)
copies the names and text it displays into an immutable vector. Its
[round-trip test](../examples/form-data/src/test/scala/FormDataExampleSpec.scala)
checks repeated field names, UTF-8 text and changes to the original buffer.

### Migrating a deployment

1. Upgrade all modules together and follow the [15.0 migration guide](migration-v15.md).
   Update service construction so local and supplied stores use the same
   ownership operations.
2. Replace any `StateStorage` implementation or callback-based repository
   builder that fails to compile. Enforce ownership in the repository
   transaction. A process-local lock cannot fence a delayed write on a
   different host.
3. Put 15.0 rows in a new namespace/schema with generation, owner, revision,
   phase, deadlines, instance epochs and operation receipts. Exclude 14.x
   writers. Drain old views or let them age out on the old deployment.
   Serve 15.0 pages and clients together. Old pages that reach 15.0 reload.
4. Do not infer ownership for old rows. Default migration discards old ephemeral
   session state after old writers stop. Applications needing durable recovery
   must explicitly convert permitted presentation data through their established
   recovery path. Retain application authority in its existing provider.
5. Generate a fresh id on every service start by default. If operators
   configure a stable id, budget for the previous lease's remaining
   lifetime before the replacement can accept claims. A prior instance
   that keeps renewing will block that restart.
6. Document repeated-id conflicts, bounded retention, lost-owner errors, lease
   renewal/outage behavior, and the remaining cross-server routing requirement.
   Publish storage metrics for expiration, stale operations, uncertain outcomes,
   renewal failure, capacity refusal, and pending owner releases without session ids or
   serialized state.

## Verification and delivery plan

The [repository conformance cases](../modules/storage-testkit/src/main/scala/spoonbill/state/testkit/StorageConformance.scala)
use two clients and a controlled store clock. They check eligibility on
both sides of publication, after key reuse and at the setup, freshness
and lease deadlines. They run against
the [reference interpreter](../modules/spoonbill/src/test/scala/spoonbill/state/ownership/StorageMachineSpec.scala),
[in-memory clients](../modules/spoonbill/src/test/scala/spoonbill/state/ownership/InMemoryStateRepositorySpec.scala)
and [PostgreSQL clients](../modules/security-jdbc/src/test/scala/spoonbill/state/ownership/jdbc/PostgresStateRepositorySpec.scala).
The [transaction tests](../modules/security-jdbc/src/test/scala/spoonbill/state/ownership/jdbc/PostgresStateTransactionSpec.scala)
hold reservation and publication behind a database lock through lease
expiry, lose replies, force a receipt update
to fail and race two edits. They also interleave edits, expiry and recovery
between the two read statements, and hold the store lock on another
connection while the client fetches the data. The [failure tests](../modules/security-jdbc/src/test/scala/spoonbill/state/ownership/jdbc/PostgresStateFailureSpec.scala)
distinguish missing stores from failed lookups, exercise pool reuse after
refusals and check isolation certification.
The [two-process test](../modules/security-jdbc/src/test/scala/spoonbill/state/ownership/jdbc/PostgresStateProcessSpec.scala)
recovers a committed edit through its receipt and checks that the original
writer loses access after another acquisition.
The [lease histories](../modules/spoonbill/src/test/scala/spoonbill/state/ownership/RemoteLeaseMachineSpec.scala)
check identity, timing and replay. The [supervisor tests](../modules/spoonbill/src/test/scala/spoonbill/state/ownership/RemoteLeaseSpec.scala)
hold registration and renewal replies, stop the clock or timer and check
the effects on queued writers and other views. The [PostgreSQL lease test](../modules/security-jdbc/src/test/scala/spoonbill/state/ownership/jdbc/PostgresRemoteLeaseSpec.scala)
blocks a serializer and an ordinary connection checkout together. It
checks the owned row beyond its original deadline and releases the exact
owner before unblocking either worker.

The [render histories](../modules/spoonbill/src/test/scala/spoonbill/state/ownership/RemoteRenderMachineSpec.scala)
check the cleanup obligation at each phase. The [worker tests](../modules/spoonbill/src/test/scala/spoonbill/state/ownership/RemoteRenderSpec.scala)
hold application callbacks, replay refused tasks and advance time on
either side of a storage decision. The [PostgreSQL render tests](../modules/security-jdbc/src/test/scala/spoonbill/state/ownership/jdbc/PostgresRemoteRenderSpec.scala)
lose both reservation and publication replies, check a peer's exact root
bytes and suppress delivery after expiry. The transaction tests also
remove the eligibility function and check both new and open clients.

The [ownership histories](../modules/spoonbill/src/test/scala/spoonbill/state/ownership/RemoteOwnershipMachineSpec.scala)
exercise competing commit and cancellation answers. The [worker tests](../modules/spoonbill/src/test/scala/spoonbill/state/ownership/RemoteOwnershipSpec.scala)
check refusal, receipt replay, capacity and deadline boundaries.
The [cancellation cases](../misc/remote-state-manager-tests/RemoteOwnershipCancellationChecks.scala)
interrupt renders during loading and building, with a reservation reply
blocked and on either side of publication. They also cancel views
before dispatch, with a claim reply blocked, with cancellation or replay
holding the last cleanup permit and during setup on Cats Effect 2 and 3, Monix
and ZIO 2. They also interrupt a writer after commit while leaving the
view open. The [component tests](../modules/spoonbill/src/test/scala/spoonbill/internal/RemoteComponentCleanupSpec.scala)
remove and immediately restore 40 children with a single application
queue place. They cover lost replies, cancelled deletes and baseline
writes, and temporary and sustained admission pressure. The
[reload tests](../modules/spoonbill/src/test/scala/spoonbill/internal/RemoteReloadSpec.scala)
hold a render and a frame release check across storage retirement.
The [PostgreSQL ownership tests](../modules/security-jdbc/src/test/scala/spoonbill/state/ownership/jdbc/PostgresRemoteOwnershipSpec.scala)
verify a delete receipt and the next child's deletion through a peer and
hold an edit on either side of commit through release and recovery. They
replay a lost claim through a second client while fresh claims are queued
and verify that a stalled ownership check allows recovery while a peer stays
live. They also withhold a committed release reply until its deadline and verify
that a second view expires at the store after its last valid renewal.

The [edit machine tests](../modules/spoonbill/src/test/scala/spoonbill/state/ownership/StateEditMachineSpec.scala)
check turn ownership, the retry limit, queue wakeups and revision ordering
without an executor. The [remote manager tests](../modules/spoonbill/src/test/scala/spoonbill/state/ownership/RemoteStateManagerSpec.scala)
hold admission, commit and read replies independently. They verify
bounded edit ordering, stale replies, immutable snapshots and release
on both sides of a commit. The JDBC cases force a lock timeout at each
of read, admission and commit, lose one or both commit replies, and verify
the resulting revision from a peer. They also distinguish a refused first
dispatch from a refused retry after a lost reply. The
[JDBC cancellation tests](../modules/security-jdbc/src/test/scala/spoonbill/state/ownership/jdbc/PostgresClientCancellationSpec.scala)
interrupt Cats Effect 3 and ZIO 2 callers while a connection is checked
out, then verify the connection returns and the original receipt settles.
[Cats Effect 2 and Monix](../misc/remote-state-manager-tests/RemoteStateManagerCancellationChecks.scala)
exercise late commits that outlive their cancellation finalizers.
[Cats Effect 3 cancellation](../interop/ce3/src/test/scala/spoonbill/state/ownership/RemoteStateManagerCancellationSpec.scala)
and [ZIO interruption](../interop/zio2/src/test/scala/spoonbill/state/ownership/RemoteStateManagerInterruptionSpec.scala)
cover cancelled waiters, early finalization, replay and interrupted
reconciliation with caller-local context.

The [index tests](../modules/spoonbill/src/test/scala/spoonbill/state/ownership/StorageIndexSpec.scala)
compare expiry results with full scans and receipt history. The
[manager tests](../modules/spoonbill/src/test/scala/spoonbill/state/ownership/InMemoryStateManagerSpec.scala)
cover a blocked serializer, immutable reads, ownership loss and cleanup.
The [Cats Effect test](../interop/ce3/src/test/scala/spoonbill/state/ownership/InMemoryStateRepositoryIOSpec.scala)
shares receipts with a Future client and checks a deferred edit at expiry.
The [lease tests](../modules/spoonbill/src/test/scala/spoonbill/state/ownership/InMemoryLeaseSpec.scala)
exercise timer installation, a full receipt window, restart, shutdown and
a guarded write still draining after release. The
[page store tests](../modules/spoonbill/src/test/scala/spoonbill/state/ownership/InMemoryPageStoreSpec.scala)
cover competing renders, expiry during serialization, shared first claim,
late finalizers, retry timing and shutdown during replacement. The
[Cats Effect cancellation](../interop/ce3/src/test/scala/spoonbill/state/ownership/InMemoryLeaseCancellationSpec.scala)
and [ZIO interruption](../interop/zio2/src/test/scala/spoonbill/state/ownership/InMemoryLeaseInterruptionSpec.scala)
cases check render cancellation, immediate recovery and request context.
The [Lean proofs](../modules/core/formal/SpoonbillCore/StorageFence.lean)
cover generation and deadline decisions for a fresh row within the selected
store and key. The generated tables check the matching Scala predicates.
These proofs do not establish database isolation, host shutdown or
behavior on a network failure.

The [render reference tests](../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/RenderReferenceSpec.scala)
carry a reservation through HTML and decoding to a second store client.
Separate browser tests check the request URLs. The key-only service tests
verify that a reference cannot steal a fresh page or join an existing view.

The [public API tests](../modules/spoonbill/src/test/scala/sessionconsumer/PageStorageSpec.scala)
open two hosts from an application's package, check the namespace and
codec policy, and verify that shutdown leaves the borrowed timer usable.
The [unguarded service cases](../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/PageStoreServiceSpec.scala)
exercise two servers, setup timeout, blocked teardown, lease replacement,
reuse of one session key and shutdown during setup and delivery.
The [remote service tests](../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/RemotePageServiceSpec.scala)
hold startup, claim and bootstrap on either side of setup cancellation.
The [transport tests](../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/RemoteTransportRetirementSpec.scala)
revoke an owner while disconnected, during encoding and after selecting a
poll response. The [two-host PostgreSQL test](../modules/security-jdbc/src/test/scala/spoonbill/state/ownership/jdbc/PostgresRemotePageServiceSpec.scala)
checks cross-host first attach, a persisted edit during a socket break,
wrong-host reload, same-host replay and shutdown. The native cancellation
cases also cancel a pending poll and check release on idle while extension
teardown is still outstanding.
The [Cats Effect service cases](../interop/ce3/src/test/scala/spoonbill/server/internal/services/PageStoreCancellationSpec.scala)
check request context, poll cancellation and teardown after executor rejection.
The [browser cases](../misc/long-polling-native-tests.cjs) require replay
after a dropped DOM frame. Replacing the service with a poll waiting or
a socket open must reload the current route once with a new render reference
and a working click handler.

The [standalone cases](../modules/standalone/src/test/scala/spoonbill/standalone/StandaloneHostSpec.scala)
cover delayed startup and retirement, failure before and after bind,
shutdown during hook installation, a waiting poll and persistent connections.
The [HTTP framing cases](../modules/http/src/test/scala/spoonbill/http/HttpServerBodyFramingSpec.scala)
check that a response with a close token finishes before disconnection
and that no buffered request runs after it.
The [external application](../modules/standalone/src/test/scala/sessionconsumer/StandalonePageStorageSpec.scala)
reuses the only registration after a failed bind and shares one service
across two listeners.
The [cancellation case](../modules/standalone/src/test/scala/spoonbill/standalone/StandaloneHostCancellationSpec.scala)
cancels pending registration, runs one Cats Effect program twice and
rebinds its port after each stop.
The [listener tests](../modules/http/src/test/scala/spoonbill/http/io/ServerSocketLifecycleSpec.scala)
check failed bind cleanup, a rejected accept loop and graceful handler drain.

The [actor HTTP contract](../misc/reactive-streams-tests/ActorHttpHostContract.scala)
renders a page on one listener, stops it, and attaches on the other by
long polling or WebSocket. Both runtimes must retire the live view during
shutdown, reject requests on stopped routes and release a registration
on bind failure. The [Akka](../interop/akka/src/test/scala/AkkaHttpHostSpec.scala)
and [Pekko](../interop/pekko/src/test/scala/PekkoHttpHostSpec.scala) applications
also exercise public storage with a shared actor system. The [binding tests](../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/ManagedHttpServiceSpec.scala)
control registration, stale readiness, delayed retirement, terminal loss
and concurrent shutdown, including a listener returned by a cleanup callback.

The [ZIO HTTP listener tests](../interop/zio-http/src/test/scala/spoonbill/zio/http/ZioHttpPageHostSpec.scala)
share a registration across two loopback listeners for each transport.
They close the application while one listener is still running and check
view retirement, socket shutdown and rejection of late requests.
The [scope tests](../interop/zio-http/src/test/scala/spoonbill/zio/http/ZioHttpManagedServiceSpec.scala)
cover interruption during acquisition and registration, delayed retirement,
terminal failure, readiness changes, route construction failure and an occupied port.
An [external application](../interop/zio-http/src/test/scala/sessionconsumer/ZioHttpPageStorageSpec.scala)
reuses the only registration slot and the same timer in two successive scopes.
The [setup](../interop/zio-http/src/test/scala/spoonbill/zio/http/WebSocketSetupSpec.scala)
and [handler tests](../interop/zio-http/src/test/scala/spoonbill/zio/http/ZioHttpSocketOwnershipSpec.scala)
check masked startup, deadline expiry and independent or concurrent
cancellation signals. The [upgrade tests](../interop/zio-http/src/test/scala/spoonbill/zio/http/ZioHttpUpgradeShutdownSpec.scala)
drive the route and its returned handler with a stalled terminal response.
They verify a single release on either side of handoff and distinguish
shutdown from an ordinary setup timeout.

The [guarded service cases](../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/GuardedPageServiceSpec.scala)
exercise authorization, peer recovery, routed reconstruction, shutdown,
a delayed guard opening and expiry during acknowledgement.
The [remote deadline cases](../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/RemoteGuardedDeadlineSpec.scala)
hold observation, guard opening, ownership and setup replies separately.
The [PostgreSQL guarded tests](../modules/security-jdbc/src/test/scala/spoonbill/state/ownership/jdbc/PostgresGuardedPageServiceSpec.scala)
exercise two hosts, including delayed guard authorization, rejected
acknowledgement and projected recovery with throwing full-state codecs.
[Projection tests](../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/ProjectedPageServiceSpec.scala)
reject any use of full-state codecs. They exercise policy and epoch
disagreement, failure of either authorization check and a late provider
reply after another host has acquired the marker.
[Native cancellation cases](../interop/ce3/src/test/scala/spoonbill/server/internal/services/GuardedOpenCancellationSpec.scala)
cancel before acquisition, during the first state check, during snapshot
initialization and while the guard acknowledges a provisional root. The
[guarded browser tests](../misc/guarded-navigation-native-tests.cjs)
recover a committed route, reconstruct a different route with a fresh
cookie and restore a projected click count. All three recovery cases
check that an edited RGB child resets and accepts another
edit under the new guard epoch. The
[component loader test](../modules/spoonbill/src/test/scala/spoonbill/internal/ComponentBaselineSpec.scala)
rejects an unreadable child without starting a second load.

[Development-mode tests](../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/OwnedDevelopmentModeSpec.scala)
check legacy file isolation before attach and during edits, repeated keys
and a fresh repository after restart. Qualify serialized state and
application codecs before deploying 15.0. Use only adapters that enforce
receiver-side conditional mutations.

Extend the existing repository ordering/copy/deletion specs and unclaimed-page
specs with every trace above. Test both direct sharing and wrapper sharing, two
independent adapters over one backend, response loss after commit, a crash between
logical deletion and blob collection, deadline boundaries, unchanged page
revisions on renewal, and receipt expiry. Existing missing/unreadable-state behavior must stay
covered. Use controllable promises/clocks, not wall-clock sleeps. Run real adapter
transactions from two processes. An in-memory fake alone cannot prove fencing.

[SessionLifetimeSpec](../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/SessionLifetimeSpec.scala)
holds a write before commit or withholds its reply after commit. It also
stalls guard close and extension destruction independently. It checks the
retained snapshot, the local attachment and a second view's ability to
write across renewal. Exercise
both restart id policies at the lease boundary.

Run cancellation cases on Cats Effect 2, Cats Effect 3, Monix, and ZIO 2, including
request context preservation. The [browser cases](browser-tests.md#long-polling-that-resumes-against-the-scala-service)
exercise long polling and WebSocket in Chromium and WebKit. The
[two-host fixture](../modules/standalone/src/test/scala/spoonbill/state/ownership/OwnedBrowserHosts.scala)
checks first attach, expiry, generation reuse, idle retirement and a
wrong-host reconnect. Separate cases cover short reconnect replay and
restart. A disconnect must leave the owner in place. Final retirement
must release ownership or let it lapse through epoch expiry.

The [storage measurements](#storage-measurements) vary view and host counts
independently. They cover render latency, renewal rate under concurrent
writes, reclamation after expiry and queue delay when a commit needs a
second attempt. The benchmark counts owner checks, cold snapshot transfers,
admissions and commit attempts separately.

### Storage measurements

The [benchmark](../modules/security-jdbc/src/test/scala/spoonbill/state/ownership/jdbc/PageStorageBenchmark.scala)
uses a disposable loopback PostgreSQL instance and a local repository.
Run it from the repository root.

```sh
nix develop --no-write-lock-file --command bash scripts/with-test-postgres.sh \
  sbt --batch --supershell=false 'securityJdbc/Test/runMain spoonbill.state.ownership.jdbc.PageStorageBenchmark'
```

In a development run on 2026-12-20, each combination used three warmups
and 20 timed renders of a serialized integer with an empty document builder.
Times include dispatch and unpooled PostgreSQL connections. They exclude
HTTP and application work. Each configuration has just one drain sample.
Use the operation counts to check the protocol and repeat the timings
on the target deployment before choosing limits.

| Hosts | Live views | Local render p50 / p95 (ms) | PostgreSQL render p50 / p95 (ms) | Renewal p50 quiet / busy (ms) | Expired views / drain (ms) |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 2 | 0.191 / 0.462 | 118.0 / 142.2 | 30.1 / 74.8 | 2 / 261.9 |
| 1 | 8 | 0.218 / 0.451 | 103.9 / 205.1 | 31.3 / 80.0 | 8 / 219.8 |
| 2 | 2 | 0.125 / 0.312 | 94.6 / 118.1 | 34.8 / 47.3 | 1 / 44.3 |
| 2 | 8 | 0.056 / 0.080 | 93.0 / 120.3 | 32.4 / 108.9 | 4 / 141.2 |

Twelve five-second ticks on a controlled clock produced exactly twelve
renewals per host at either view count. Busy ticks overlapped one edit
per live view. A queued writer waited a median 0.23–0.43 ms for its first
read in the ordinary case and 11.65–14.30 ms when the preceding commit's
first reply was lost. In each configuration all five retries reused the
original id.

| Hosts | Views | Admissions | Commit attempts | Render checks | Owner checks | Snapshot transfers |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 2 | 99 | 104 | 100 | 48 | 2 |
| 1 | 8 | 159 | 164 | 124 | 102 | 8 |
| 2 | 2 | 112 | 117 | 100 | 49 | 2 |
| 2 | 8 | 169 | 174 | 124 | 106 | 8 |

Counts include setup, warmup and expiry. Only the cold reads transferred
snapshots. Drain time covers discovery and reclamation when the first
host expires. The benchmark drains up to four rows per batch without
waiting for scheduled ticks. Eight expired views took two batches.
The service schedules at most one batch per tick. All surviving views
remained readable. Production sizing must also account for payload size,
network and pool waits, contention and the [receipt quotas](#receipt-capacity).

### Operating metrics

[`Metrics.storage`](../modules/spoonbill/src/main/scala/spoonbill/Metrics.scala)
reports page storage activity across this JVM without recording page
ids, keys or state. Read the five [counters and one gauge](../modules/spoonbill/src/main/scala/spoonbill/state/ownership/StorageMetrics.scala)
independently. Retries can contribute multiple observations.

| Metric | What it measures |
| --- | --- |
| `expirations` | Confirmed sweep transitions, including an expired owner moving to retention |
| `staleOperations` | Operations refused as `Stale` or `Lost`, excluding successful cleanup of an already absent row or owner |
| `uncertainOutcomes` | Indeterminate control calls and edits entering receipt reconciliation, even when a retry succeeds |
| `renewalFailures` | Failed renewal attempts after retries and missed lease deadlines |
| `capacityRefusals` | Explicit `Capacity` refusals, including receipt, worker queue and payload limits |
| `pendingReleases` | Outstanding owner releases in this process until settlement or shutdown |

The worker or store counts a refusal even if a render has timed out or
the writer has cancelled. When a commit and its cancellation both read
the same refusal, the first reader counts it once. Delivering the receipt
to a waiting writer adds no second refusal. A retry with a new operation
id can record a separate refusal. Retiring a view with an unresolved
edit counts one lost receipt.

Ending an epoch with live views or renders adds no stale operations by
itself. A later request to the closed store does. An owner release that
finds the owner gone, an abort after a sweep and a sweep that loses a race
to another host all finish successfully. Only the winning sweep records
the expiration. A cancellation that recovers a refused render's original
receipt can still report a lost lease.

`Expired`, `Missing`, `AlreadyOwned`, `NotFresh`, `NotRetained`, `Conflict`,
`AlreadyActive` and `Cancelled` increment neither refusal counter. A
reconnect to the wrong host can return `AlreadyOwned`, so use routing
telemetry to check whether reconnects reach the host with the live view.

The release gauge excludes render cancellations, aborts and rows waiting
for a sweep. A local release leaves the gauge when its synchronous call
returns. A rising gauge can indicate pressure on cleanup workers or
connections. It can also drop when a host stops and the store must reclaim
its views on expiry. Use the store's receipt to determine the outcome of
a particular operation.

### Implementation validation in the repository Nix shell

Run the PostgreSQL repository tests against a disposable loopback database.

```sh
nix develop --no-write-lock-file --command bash scripts/with-test-postgres.sh \
  sbt --batch --supershell=false 'securityJdbc/testOnly spoonbill.state.ownership.jdbc.*'
```

For broader validation, include the shared storage and service suites,
the model checks and the full project.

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
