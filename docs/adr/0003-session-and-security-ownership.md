# ADR 0003 — Session and security ownership

Status: adopted in the runtime and persistence providers.

## Context

A browser connection, application, component, local presentation and durable
browser view do not share a lifetime. A replacement may acquire authority while
an old owner is draining; a provider release may fail after local access has
already been revoked. Treating these situations as one `closed` flag permits
stale publication, premature resource release or accidental revival.

## Decision

Model lifecycle and admission decisions explicitly, but keep resource handles,
callbacks, credentials, plaintext and effect execution in their interpreters.
Pure transitions receive observations made at the existing effect boundaries.
Committing a transition does not itself prove that cleanup or durable release
has completed. Preserve independent state when it has a different owner,
publication boundary or failure contract.

### Session teardown has an owner and an ordered drain

Guarded retirement stops extension delivery and component admission before
denying session access. It then closes the frontend, drains admitted writes,
destroys the application, closes the guard, destroys extensions, and removes
storage/application ownership before releasing the attachment. An unfinished
write drain holds its stage and attachment; a timeout must not turn it into
permission to release resources. Repeat cleanup requests do not join the
current owner. An unisolated teardown failure is terminal for that cleanup.

The [Spoonbill 15 local lease](../state-storage-ownership-design.md#local-lease-supervision)
allows one exception for storage that checks ownership at commit. Once
retirement closes admission, it may release that exact owner independently
of the write drain and application callbacks. A write that committed first
can be retained. A write that arrives later fails the ownership check.
Neither storage release nor lease loss completes a drain, frees the local
attachment or authorizes another connection.
The [guarded page path](../state-storage-ownership-design.md#guarded-retirement)
implements this exception. A fresh page needs a successful guard opening
before claim. Recovery of a retained page needs an independent resume
decision and a guard epoch for the full document reset.
The guard can adopt the committed root or request
[reconstruction](../state-storage-ownership-design.md#guarded-reconstruction)
from the checked application route under current authority. A reconstructed
root requires an epoch even on first attachment. Its owner must authorize
the committed root and obtain the guard's acknowledgement before enabling
retention on release or host loss. Both modes initialize children afresh.
The address of a child cannot identify its replacement after a parent edit
commits ahead of rendering. See [component state on recovery](../state-storage-ownership-design.md#component-state-on-recovery)
for the effect on edits held only in a child.

With [projected snapshots](../state-storage-ownership-design.md#projected-snapshots)
the host commits to the projection policy before HTTP rendering. A marker
owns the page generation. The snapshot provider owns the projection and
its epoch. The service authorizes a fresh root and the result of restoring
the projection on every attachment. A save that outlives the page remains
part of the local write drain. Only the provider can prevent a stale commit
to its own storage.

Legacy retirement remains a separate protocol: disconnection is not retirement,
and rollback and disconnected-watcher retirement have different restoration
work. Both session paths close the frontend before destroying the application.
The frontend owns browser consumers; the application owns its state queue and
components. See [session stages](../../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/GuardedSessionMachine.scala),
[their interpreter](../../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/SessionsService.scala)
and [lifetime tests](../../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/SessionLifetimeSpec.scala).

A guard acquired by a detached operation registers ownership before publishing
its result. Teardown takes or seals that ownership slot. A guard arriving after
the slot is sealed is closed, even if its original waiter was canceled. This
belongs to the resource-owning caller, not a generic timeout helper; see
[native cancellation tests](../../interop/ce3/src/test/scala/spoonbill/server/internal/services/GuardedOpenCancellationSpec.scala).

### Historical key-only behavior through 14.x

The following describes the old contract, retained in internal tests.
In 15.0, a published page has a generation. Reusing an id cannot grant
an earlier tab access to a later render. See the [migration guide](../migration-v15.md).

On the 14.x custom guard path, the default in-memory store can move a
retired manager out of its bounded cache during restoration. Promotion and
registration for cleanup share one synchronous step with respect to the
start of teardown. Cancelling just after that step returns the manager to
the bounded cache. A repository read can fail without acquiring a manager.
Register removal only after a successful read, since removal can delete
the row. See the [restore cancellation tests](../../interop/ce3/src/test/scala/spoonbill/server/internal/services/GuardedRestoreCancellationSpec.scala).

Session registry release checks the exact attachment owner. A failed storage
removal survives attachment release and must be retried under the next
attachment fence before restoration. Application handles and asynchronous
publication stay in `AsyncTable`, outside the
[metadata registry](../../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/SessionRegistryMachine.scala).

The server keeps a record of a rendered page until an attach takes it. When a
record expires, the state of its page is removed, if the storage is local to the
process. With a custom guard the service keeps records only if it made the
storage itself: a storage that the application brings can have other users, and
one of them can have the view of the page. With browser authentication it keeps
none. An attach takes the record before it looks into the storage, so no state
is removed under an attach of its page.

The attach of a custom guard holds the record instead of taking it. If it ends
with the state, the record ends. If it ends without, the record waits again: a
guard may refuse a page now and open it a moment later. A record belongs to the
newest page under its id. For a guarded page subject to expiry, the service
waits until the HTTP response is ready before storing the state and starting
the timeout. Neither rendering nor access checks hold the expiry lock. The
service writes the state and its record in one synchronous step under that
lock. A pending attach of an earlier page under the id then holds nothing.
If a custom `IdGenerator` gives two pages the same id, the pages can still
mix, as in 14.0. The earlier page can read the newer page's state, and
that state can expire during the attach.

A page whose state was removed is told to reload. Its guard is not asked to
resume it: the guard may never have opened the page and refuse it, and the page
would then connect again for ever. The server remembers the newest 5000 such
pages, and treats an older one as after a restart. If the guard offers no
`resume`, the service returns a reload directly so the application's error
mapping cannot hide it. A page that the host has registered in `prepareHttp`
has no record, since its view can be on another server. See
[page tests](../../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/GuardedUnclaimedPageSpec.scala)
and [tests of pages whose view is elsewhere](../../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/GuardedPageElsewhereSpec.scala).

### Application startup and component replacement use different retry rules

Application startup has one owner and a shared completion observed by that owner
and its joiners. Failed startup is not retried on the same partially initialized
instance. Destruction rejects new startup and fences delayed publication;
canceling a joining caller cannot settle another caller's startup. Already
admitted effects may overlap destruction; application effects do not run under
a lifecycle lock. See [startup implementation](../../modules/spoonbill/src/main/scala/spoonbill/internal/ApplicationInstance.scala)
and [startup tests](../../modules/spoonbill/src/test/scala/spoonbill/internal/ApplicationLifecycleSpec.scala).

Components instead permit a failed loader to retry while its owner remains open.
Only one initial loader is admitted; placeholders do not advance the parameters
of the actual rendered baseline. A ready baseline may coexist with an in-flight
refresh. Component incarnation and lease checks reject late writes and preserve
predecessor failure through replacement. An accepted render remains the next
diff baseline even if subsequent obsolete-binding cleanup fails. These are
separate contracts, not additional application-startup states; see
[component ownership](../../modules/spoonbill/src/main/scala/spoonbill/internal/ComponentOwnership.scala),
[loader tests](../../modules/spoonbill/src/test/scala/spoonbill/internal/ComponentBaselineSpec.scala)
and [render tests](../../modules/spoonbill/src/test/scala/spoonbill/internal/RenderLifecycleSpec.scala).

### Frontend publication is fenced before cleanup is claimed

Every frontend close publishes its output fence before checking the once-only
cleanup claim, including a competing or recursive close. The owner attempts all
ordered cleanup steps after nonfatal failures and returns the first failure;
repeat callers do not join it. Download cancellation is launched without joining
finalizers that may await their consumers.

Publication keeps authority checks and queue offers at their existing boundaries.
An inline consumer may close or publish recursively during an offer, so acceptance
updates the latest connection state rather than restoring a captured state.
Navigation/departure fences remain independent of the publication monitor.
See [frontend implementation](../../modules/spoonbill/src/main/scala/spoonbill/internal/Frontend.scala),
[close tests](../../modules/spoonbill/src/test/scala/spoonbill/internal/FrontendCloseSpec.scala)
and [publication reentry tests](../../modules/spoonbill/src/test/scala/spoonbill/internal/FrontendPublicationReentrySpec.scala).

Sensitive presentation metadata follows the same separation: plaintext and
cancellation handles remain interpreter-owned. Retirement detaches them before
callbacks; browser clear is queued before outcome notification. A model transition
or CAS retry must never invoke a cancellation or completion callback. See
[sensitive runtime](../../modules/spoonbill/src/main/scala/spoonbill/internal/SensitiveRuntime.scala)
and [concurrency tests](../../modules/spoonbill/src/test/scala/spoonbill/internal/SensitiveRuntimeConcurrencySpec.scala).

Each render snapshots the active permits and runs their checks outside
the monitor. Publication requires all checks, including any revocation
clears, to succeed. A failure can still stop the render immediately.
For the built-in Future family, [joining checks](../ready-render-checks-review-guide.md)
that have all succeeded can finish immediately. This prevents a ready
render from waiting behind a handler's own parasitic batch. It confers no
authority on a later render. Pending or failed checks and custom effects
retain their usual sequencing. Without active permits there is nothing to
join, for any effect.

The core module defines sensitive presentation metadata and error types in
`spoonbill.core.sensitive`. The runtime owns the plaintext payload in
`spoonbill.sensitive`. Machines may import the core package; the purity guard
refuses the runtime package. No two modules that can be installed together
share a package, and CI checks the published JARs for it. Consumers
assembling JARs directly need matching core and runtime versions. [Metadata definition](../../modules/core/src/main/scala/spoonbill/core/sensitive/SensitivePresentation.scala) ·
[Classpath boundary test](../../modules/core/src/test/scala/spoonbill/core/security/CoreBoundarySpec.scala) ·
[Split-package check](../../scripts/check-split-packages.mjs)

On the client, navigation and departure have independent barriers. A completion
for one cannot reopen the other, and a late readiness event cannot reopen a
recovering view. Bridge installs its history handler before the sensitive guard.
Changing listener order can change which history event reaches the server.
The model owns the counters and consumed presentation IDs. The interpreter
owns DOM roots, clear operations and acknowledgement frames.
[Bridge decisions](../../modules/spoonbill/src/main/es6/bridge-machine.js) ·
[Browser behavior tests](../../misc/sensitive-client-tests.mjs)

### Local retirement precedes acknowledged provider release

Browser views distinguish Claimed, Prepared, Live, RetiringAttached,
RetiringDetached and Released. Initialization acknowledgement and the execution
claim for guard close are separate axes: initialization controls presentation
retention, not authority. Failed guard close permits a cleanup retry without
undoing retirement or restoring discarded presentation.

Origin validation precedes provider acquisition. Claims are indexed before local
preparation can fail; fresh authorization and `sameAuthority` precede local lease
publication. Retirement removes local attachment and releases or invalidates the
local lease before provider release. Ownership remains indexed until that release
is acknowledged. A read-turn denial fences new observations immediately and owes
a write-turn detach under cancellation protection. Retiring attached predecessors
cannot donate presentation to a reconnect.

These boundaries are implemented in [BrowserAuthentication](../../modules/spoonbill/src/main/scala/spoonbill/auth/BrowserAuthentication.scala)
and [BrowserViewMachine](../../modules/spoonbill/src/main/scala/spoonbill/auth/BrowserViewMachine.scala),
with [failure tests](../../modules/spoonbill/src/test/scala/spoonbill/auth/BrowserAuthenticationFailureSpec.scala)
and [native cancellation coverage](../../interop/ce3/src/test/scala/spoonbill/auth/BrowserAuthenticationIOSpec.scala).

### Store transitions preserve security checkpoints

Authority checks, host callbacks, clock reads, capability issuance and SQL
transactions stay in their original order. They are not converted into deferred
commands or eagerly sampled inputs: rejected paths must not gain clock reads,
and publication already performed before a later failure must remain visible.

In-memory host transactions may roll back staged records without rolling back
observed time. Reclamation publishes removed records and advances fence floors
before invoking listeners. Record publication preserves frontiers advanced since
the host snapshot was staged. See [memory provider](../../modules/spoonbill/src/main/scala/spoonbill/auth/InMemoryBrowserPersistence.scala)
and [checkpoint tests](../../modules/spoonbill/src/test/scala/spoonbill/auth/InMemoryBrowserCheckpointSpec.scala).

The JDBC clock keeps observation and acknowledged durable coverage separate.
Sampling may advance observation even when persistence fails; only acknowledged
coverage permits reuse. Combining these frontiers would change failure and
restart semantics. Clock sampling, renewal locking, persistence and acknowledgement
remain interpreter checkpoints; see [JDBC clock](../../modules/security-jdbc/src/main/scala/spoonbill/security/jdbc/JdbcBrowserClock.scala)
and [clock tests](../../modules/security-jdbc/src/test/scala/spoonbill/security/jdbc/JdbcBrowserClockSpec.scala).

Operation admission is also distinct from durable outcome. Exact-intent checks
and consume-on-attempt authority precede transaction dispatch; cancellation or
storage failure does not prove a durable negative result. Recovery preserves
committed positive and negative outcomes and must fence earlier execution before
recording `NotCommitted`. It cannot turn a negative outcome into permission to
execute again. See [transaction contracts](../../modules/spoonbill/src/main/scala/spoonbill/security/transaction/OperationTransactions.scala)
and [durable outcome tests](../../modules/security-jdbc/src/test/scala/spoonbill/security/jdbc/JdbcOperationOutcomesSpec.scala).

Presentation and snapshot cleanup also require ownership checks, not merely a
matching key. A stale presentation token cannot purge its successor; a read pin
is removed only for its matching owner and epoch. Snapshot deletion has an
explicit cleanup claim with retry/replay rules, separate from publication.
See [presentation store](../../modules/spoonbill/src/main/scala/spoonbill/state/BoundedPresentationStore.scala),
[reference model](../../modules/spoonbill/src/main/scala/spoonbill/recovery/SnapshotReferenceMachine.scala)
and [reference tests](../../modules/spoonbill/src/test/scala/spoonbill/recovery/ReferenceSnapshotStoreSpec.scala).

## Alternatives and consequences

A universal close state or completion latch would erase the distinction between
nonjoining teardown, drain completion and retryable provider release. One large
state record containing every resource would also conflate publication boundaries
and make credentials or callbacks available to pure transitions. Neither is used.

Existing serialized render state, asynchronous publication tables and one-use
lease guards remain where they already express the required protocol. Adding a
machine wrapper alone would not strengthen their guarantees. Conversely, failure
must not reopen retired ownership merely to make retries convenient.

Future changes must preserve both transition legality and effect order. Pure laws
can check stale-owner rejection and lifecycle edges; interpreter tests must also
exercise reentry, delayed completion, native cancellation and partial failure.
Changing a close operation's joining or retry behavior is a contract change,
not an interchangeable implementation detail.
