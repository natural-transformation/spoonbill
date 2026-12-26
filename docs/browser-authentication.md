# Browser authentication

Spoonbill coordinates browser authentication in Scala. Applications supply
account policy and host transactions; `BrowserAuthentication[F, S, P]` connects
that authority to HTTP rendering, physical WebSocket ownership, typed actions,
cookie delivery and presentation storage. The application does not need an
authentication JavaScript plugin.

The executable [example](../examples/browser-auth/src/main/scala/example/browserauth/)
shares one effect-polymorphic UI between native cats-effect IO memory, Future
memory, and Future PostgreSQL implementations. Its accounts,
password parameters, factors and encryption key are public synthetic fixtures,
not deployment defaults.

For multiple live web nodes and rolling handoff, use the explicit
[shared PostgreSQL mode and presentation projection](clustered-browser-authentication.md).
Explicit exclusive mode retains its single-owner deployment contract.
The installation below targets Spoonbill **16.0.0**. Use matching module
versions and recompile. See the [16.0 migration guide](migration-v16.md)
for transitions and the [15.0 migration guide](migration-v15.md) for
service construction. BrowserAuth keeps ownership of its presentation
leases and snapshots. Close the hosting handle before the coordinator.

## Install the coordinator

`F` is the application effect, `S` is ordinary immutable presentation, and `P` is
the application's principal. This helper returns configuration errors to the caller:
each is a `BrowserConfigurationError`, and its `message` says which rule the settings break.

```scala
import spoonbill.auth.*
import spoonbill.core.auth.{BrowserConfiguration, BrowserConfigurationError}
import spoonbill.effect.Effect
import spoonbill.server.{SessionMode, SpoonbillServiceConfig}

def install[F[_]: Effect, S, P, M](
  provider: BrowserPersistence[F, P],
  presentation: BrowserPresentation[S, P],
  base: SpoonbillServiceConfig[F, S, M],
  httpsOrigin: String
): Either[Vector[BrowserConfigurationError], (BrowserAuthentication[F, S, P], SpoonbillServiceConfig[F, S, M])] =
  BrowserConfiguration.parse(provider.scope.realm, provider.scope.cookieNamespace, Set(httpsOrigin)).map {
    configuration =>
      val browser = new BrowserAuthentication[F, S, P](
        provider, presentation, configuration, reporter = base.reporter
      )
      val service = base.copy(sessionMode = SessionMode.BrowserAuth(browser.bundle()))(base.executionContext)
      browser -> service
  }
```

Supply the document, router and state loader in `base`. The coordinator's
bundle supplies session access control, authentication completion and the
presentation store together. Keep the coordinator and run `browser.close()`
on shutdown or if service startup fails. Guarded service startup requires
`webSocketEnabled = true` and `webSocketCompressionEnabled = false`, the
defaults for both settings.

`BrowserPresentation` supplies `fresh`, `allowed`, and `connected`. `allowed`
decides which ordinary state may be rendered for the current optional principal.
`connected` receives optional continuation metadata for an interrupted challenge
or preparation. A display field such as `page.account` is never authentication
evidence. Sensitive regions require the separate `SensitiveAccess` policy;
authentication does not enable them automatically. Since 6.0.0, custom
`SessionGuard` implementations must also select their
[application-state initialization contract](clustered-browser-authentication.md#custom-session-guard-initialization).
The coordinator supplies that contract for its own guards.

Use exact HTTPS origins and secure cookies for deployments. Write each origin
as a browser sends it in the `Origin` header, since a request's header is
compared with it as a text: `https://app.example`, not
`https://app.example:443`, `https://APP.example` or `https://app.example/`.
The configuration refuses every other spelling (`BrowserOrigin` states the
rule). It also refuses some that browsers do send: a host with an underscore
or a last full stop, a label that starts or ends with a hyphen, and a label of
more than 63 characters or a host of more than 253, lengths that no DNS name
has. A label that starts with `xn--` is checked as ASCII only, so write an
internationalized name in its Punycode form. The configuration permits
insecure HTTP only for loopback origins (`localhost`, `127.0.0.1` or `[::1]`).
Scope must match the
provider's realm and cookie namespace. Cookie names, origins, WebSocket settings
and provider capabilities are checked before serving requests.

The logout redirect is a path on the page's own origin: one leading `/`, no
second one right after it, and only the ASCII characters of a path, a query
and a fragment as RFC 3986 writes them, with at most one `#`. Escape every
other character: `/caf%C3%A9` for `/café`, and `%5B` and `%5D` for brackets.

`BrowserConfiguration.parse` reads these settings as texts. The cookie names,
the origins, the cookie lifetime and the logout redirect make up a
`BrowserPolicy`, which a configuration holds as `configuration.policy`. A
custom guard gives its `AuthenticationCompletionConfig` a policy too, built
with `BrowserPolicy.parse` or `BrowserPolicy.create`, so the completion
transport checks the same rules as browser authentication. Its policy may hold
no logout redirect; logout then answers `204 No Content`.

Ordinary HTTP forms opt into native browser submission through
`ActionForms.nativeSubmit`. For example, the shared `Application[F]` signs out
with an ordinary POST:

```scala
form(
  spoonbill.ActionForms.nativeSubmit[F, Page, Any],
  method := "post",
  action := "/auth/logout",
  button("Sign out")
)
```

The HTTP endpoint must still validate origin/CSRF, cookies and current policy.
The marker supplies browser submission behavior without application JavaScript.
Typed `ActionForms.onSubmit` takes precedence if both markers are present.
Existing departure and sensitive-region cleanup still applies.

## Account actions and preparation

### Typed outcomes and rejection

Since 7.0.0, ordinary actions return `F[UiOutcome[S]]` using `UiOutcome.modify`
for a pure state transformation or `UiOutcome.noUpdate` when no state work is
needed. Both `ActionForms.onSubmit` overloads require a rejection callback of type
`ActionRejection => StateUpdate[S]`:

```scala
import spoonbill.ActionForms
import spoonbill.action.*
import spoonbill.effect.Effect

case class ActionPage(message: String)

def saved[F[_]: Effect]: F[UiOutcome[ActionPage]] =
  Effect[F].pure(UiOutcome.modify[ActionPage](_.copy(message = "Saved.")))

def noChange[F[_]: Effect]: F[UiOutcome[ActionPage]] =
  Effect[F].pure(UiOutcome.noUpdate[ActionPage])

val onRejected: ActionRejection => StateUpdate[ActionPage] =
  _ => StateUpdate.Modify(_.copy(message = "The request was rejected."))

def submit[F[_]: Effect](action: PublicAction[F, ActionPage, Unit]) =
  ActionForms.onSubmit[F, ActionPage, Unit, Unit](action, onRejected)
```

To ignore rejection without a render, return `StateUpdate.noUpdate[ActionPage]`.
`StateUpdate.Modify[ActionPage](identity)` intentionally requests a transition and
render even when state is equal. The reducer is applied later on the existing
transition queue; composing or zooming updates does not evaluate it. The
[7.0 migration guide](migration-v7.md) lists removed constructors and helpers.

Completion and rejection callbacks execute through `Effect.delay`; a thrown
callback exception fails the effect without requesting a transition. In ZIO,
ordinary callback exceptions are typed failures rather than defects. Reducer
failures retain their existing queued reporting behavior.

### Sign-in ceremony

The shared example's [Application](../examples/browser-auth/src/main/scala/example/browserauth/Application.scala)
shows the complete typed forms and outcomes:

1. `browser.begin(context, "sign-in")` captures a live ceremony before proof
   verification. Store only its `CeremonyId` in ordinary presentation.
2. `browser.resume(context, id, "sign-in")` resolves that lookup under the current
   physical connection. A decoded UUID cannot construct a `BrowserCeremony`.
3. The host rate-limits and computes expensive password proofs outside the
   transaction. `ceremony.browserKey` is a non-bearer rate-policy lookup key.
4. For a second factor, `provider.bindChallenge` registers immutable subject,
   credential/policy version and challenge-reference metadata. Final proof
   validation must check that association against current host records.
5. `provider.prepare(ceremony)` consumes proof, creates the host session and
   writes the host audit together with browser preparation. It returns a
   `CommittedAuthentication` only after acknowledged outer commit.
6. Return `browser.complete(receipt)` from the typed action. The HTTP completion
   endpoint delivers an HttpOnly credential, and a fresh handshake activates it.
   A receipt from another or closed provider is rejected.

`HostSessionPrepared` carries the host session ID, host acknowledgment ID,
session expiry and transport-only `BrowserSessionToken`. The provider assigns
the browser completion identity separately. Generate a fresh token through
`BrowserCredentials.generate[F]` before entering the transaction, or retain an
existing host issuer with the required entropy and encoding. In 8.0.0, built-in
providers derive the delivered browser cookie from this preparation material;
`HostSessionPrepared.credential` is not itself the delivered cookie. Integrations
must use the actual provider-delivered cookie and respect the configured maximum
session lifetime. See the [issuance and retention contract](request-admission-lifecycle.md).
Keep credentials,
transaction handles, live ceremonies and view capabilities out of UI state,
snapshots and logs. `Secret.withValue` is an explicit trusted-code boundary;
JVM strings cannot promise secure erasure.

The provider-specific examples are executable references for the transaction
callback: [JdbcAccounts](../examples/browser-auth/src/main/scala/example/browserauth/JdbcAccounts.scala)
uses `tx.connection` and `tx.now`; [MemoryAccounts](../examples/browser-auth/src/main/scala/example/browserauth/MemoryAccounts.scala)
uses `tx.hostState`, `tx.modify` and `tx.now`. Each provider's `Tx` is an
instance-dependent type. Handles also reject access after their callback ends
or from another thread.

Throw `OperationProtocolException` to reject transaction work. Returning an
ordinary `Left` from a host callback is a successful callback value, not an
instruction to roll back. Host callbacks must not commit, roll back, close,
detach work, wait on asynchronous work or call external services.

For protected domain writes, obtain the captured view through
`browser.currentView(context)`, then use the concrete provider's
`transact(view)` operation. It reauthorizes that view in the transaction that
executes the host write. The application still checks operation-specific
permissions. This convenience does not replace the one-use operation protocol
when a business operation requires an independently retained idempotency key.

## Authenticated session replacement

Use the explicit replacement API for factor enrollment, factor replacement,
disabling, or recovery-code regeneration that revokes the current host session.
Ordinary `prepare` does not acquire that permission from its purpose string.
For anonymous sign-in, use `browser.begin`, `browser.resume`, `browser.recover`
and `provider.prepare`. For authenticated replacement, use
`beginReplacement`, `resumeReplacement` and `recoverReplacementOutcome`.
Version 12 removes the deprecated authenticated-context overloads of
`begin`, `resume` and `recover`.
An existing authenticated flow must migrate its ceremony and transaction
callback together. Changing only the purpose string or completion call does not
grant replacement authority.
Both built-in providers implement `ReplacementBrowserPersistence`; a third-party
provider must implement this extension explicitly. The coordinator discovers its
transport operations through `BrowserPersistence.replacement` (`Option[BrowserReplacementCapability[F, P]]`,
with no default so decorators explicitly choose whether to expose, wrap or hide it)
and does not fall back to ordinary preparation.

The [shared application](../examples/browser-auth/src/main/scala/example/browserauth/Application.scala)
demonstrates the public sequence inside an authenticated action:

1. Call `browser.beginReplacement(context, purpose)` before verifying the proof.
2. Capture `browser.replacementInvocation(context)` for the action that will
   prepare the replacement. It is distinct from the ceremony's earlier begin or
   challenge invocation. Public IDs cannot reconstruct this association. This
   method also marks replacement intent so a suppressed or failed observer can
   retire its transport and discover the stored outcome.
3. Bind the original proof metadata with `provider.bindReplacementChallenge`.
   Check the proof and its captured account versions again in the transaction.
4. Call `provider.prepareReplacement(ceremony, invocation)`. On its supplied
   transaction, consume proof, change the host credentials, revoke the exact
   predecessor, create a fresh same-subject session, and store audit/outbox work.
   Return `HostSessionPrepared` for that successor. Security/policy versions may
   advance but cannot decrease. External notifications belong in an outbox.
5. Return `browser.completeReplacement(handoff)` only for the acknowledged
   committed result. Its fixed completion command carries no application update,
   sensitive result, callback or reusable ordinary authority.

For an unresolved preparation result, return
`browser.recoverReplacementOutcome(ceremony.id)`. It requests the checked HTTP
recovery operation without replaying the action. This matters when an unknown
commit actually rolled back and the predecessor is still current: recovery must
still fence that attempt negative. If the predecessor was revoked, ordinary
output stays suppressed and the marked replacement invocation retires its
transport so binding-based recovery can discover the committed successor.

The provider atomically reserves the browser slot for the successor while
retaining the captured generation. The predecessor is revoked immediately.
Pending successor cookies cannot render an anonymous or authenticated app;
activation advances the generation once. An expired reservation remains a fence
against competing older completions. Logout is the explicit reset boundary.
First replacement activation also retires obsolete logical view owners on that
binding, retaining their epochs and history, so a fresh page can attach even
when a crashed predecessor occupied the configured view capacity.

There are two checked HTTP delivery paths. The live fixed command uses
`POST /auth/complete` with the provider completion UUID and HttpOnly binding
cookie. The provider recognizes replacement material and rechecks the stored
reservation, successor, generation, deadline and delivery budget. Recovery uses
`POST /auth/recover`; its `BrowserReplacementDelivery` is bound to that exact
validated HTTP request before delivery. Both paths consume the same stored
delivery budget and enforce origin/input/cookie checks. The live path does not
consume the recovery request's capability wrapper. Restricted output refers to
the predecessor socket's fixed-frame exception, not to a single HTTP channel.

The framework's checked `POST /auth/recover` uses the HttpOnly binding and an
optional ceremony lookup. It can discover the unique pending replacement after
a lost command, without loading the application or rerunning proof. A fresh
page receives only a minimal recovery bootstrap while replacement is pending.
That page uses a fresh `/auth/activate` WebSocket handshake before ordinary
application loading. If the browser already holds the valid successor cookie,
activation does not require another delivery or remaining delivery budget.
The original completion deadline still applies. With exhausted delivery and no
successor cookie, fresh authentication/reset is required; the committed security
change is never undone or automatically repeated.

For a one-use result, capture `browser.currentInvocation(context)` in the
disclosure action. Unlike `replacementInvocation`, this captures identity
without marking replacement intent. It proves neither activated-successor
status nor permission to disclose. Call the concrete provider's
`withSuccessorCompletion(view)` under the freshly activated successor. It
provides the verified **host** completion ID inside the same transaction as the
host callback; do not equate it with the provider completion ID. The examples
atomically delete an encrypted, expiring host result and expose only a one-shot
ciphertext holder after known commit. The holder checks the exact successor and
actual disclosure invocation, rejects copied public invocation IDs, and checks
expiry again before decryption. Decryption transfers directly into
`context.presentSensitive` and the existing invocation-owned disclosure runtime.
Snapshots and ordinary presentation never contain the recovery codes.

The completion callback returns `StateUpdate[S]`, so it can update ordinary
presentation or explicitly request no update. For an action using `ActionPage`
from the typed-outcome example above:

```scala
import scala.concurrent.duration.*
import spoonbill.core.sensitive.*
import spoonbill.sensitive.*

def disclose(
  context: PublicActionContext,
  region: RegionId,
  purpose: Purpose,
  payload: SensitivePayload
): UiOutcome[ActionPage] =
  context.presentSensitive[ActionPage](region, purpose, payload, 30.seconds) {
    case DisclosureOutcome.BrowserProcessed => StateUpdate.noUpdate[ActionPage]
    case _ => StateUpdate.Modify(_.copy(message = "Delivery could not be confirmed."))
  }
```

Call this from the admitted typed handler; an authenticated context also supports
this method. Render the matching `SensitiveRegion` and configure the separate
sensitive-access policy. `BrowserProcessed` is a browser acknowledgement, not
proof of human receipt. Returning `NoUpdate` avoids an acknowledgement-triggered
transition and view publication while preserving acknowledgement and resource
cleanup. A genuine later publication still makes an earlier browser revision
stale; no-update outcomes do not bypass authority or ownership checks. The
[recovery-result example](../examples/browser-auth/src/main/scala/example/browserauth/RecoveryResults.scala)
chooses `Modify` instead because it displays a completion message.

This guarantees at-most-once **consumption**, not human receipt. Lost output or
unknown consumption commit can leave the codes unavailable. Regenerate through
a new authorized ceremony instead of replaying disclosure. The memory example's
encryption key and results are process-local. The JDBC example keeps encrypted
results in host tables and uses deployment-owned vault keys. Applications must
bound and expire their own results; the reference `Accounts.maintenance` does so.

Upgrading from 13.x needs no schema change, and the JDBC tables stay as they
are. Follow the [14.0 migration guide](migration-v14.md) for the browser
policy and the allowed origins. Before 14.0 starts, remove some of the page
states that 13.x stored with Java serialization:
[States that 13.x stored](migration-v14.md#states-that-13x-stored) says which.

Spoonbill 12.0 uses PostgreSQL schema V8. An existing JDBC installation
applies V8 once, after draining and stopping every older reader, writer and
retention or payload-cleanup worker; `initialize` refuses existing tables that
have not been migrated to V8. A fresh database can call
`JdbcBrowserPersistence.initialize`. The [12.0 migration guide](migration-v12.md#postgresql-browser-authentication)
gives the upgrade and rollback procedure.
For upgrades from before 10.0, first complete the V7 migration after V4–V6 for
every JDBC deployment, including inline-only deployments. Drain older serving,
writing and retention binaries before starting the upgraded provider.
[10.0 migration guide](migration-v10.md)
Upgrading from 10.0.0 to 10.0.1 needed no database migration; see the
[10.0.1 patch notes](migration-v10.md#upgrading-from-1000-to-1001).
Deploy compatible serving binaries and refresh browser pages onto their client
bundle. When upgrading an installation that predates authenticated replacement,
follow the [V5 schema and deployment upgrade](browser-auth-v4-deployment.md#upgrade-an-existing-browser-authentication-deployment)
before enabling that feature. The fixed recovery procedure has been part of the
client bundle since 5.1.0; older live tabs need not understand it, and there is no
wire-version negotiation. Existing ordinary procedure numbers remain unchanged.
The [historical replacement implementation and validation record](authenticated-session-replacement-plan.md)
and [performance protocol](authenticated-session-replacement-performance.md)
retain their original evidence and limits.

## Providers and transaction ownership

| Provider | Atomic domain | Restart behavior |
| --- | --- | --- |
| `InMemoryBrowserPersistence[F, H, P]` | Immutable host `H` and browser records publish under one process monitor; callbacks use `Direct`. | Authority is lost; old cookies and capabilities require fresh login. |
| `JdbcBrowserPersistence[F, P]` | Host SQL, browser session, ceremony outcome and encrypted delivery share one PostgreSQL transaction. | Durable records allow the original attempt to be recovered after process loss. |

The memory host implements pure `Host.resolve` and `Host.acknowledge` over `H`.
Its optional pure `Host.maintenance` expires host-owned material in the same
immutable publication as browser maintenance.
It must not hide mutable references or external effects inside that state.
`JdbcHostSessions[P]` resolves a fresh immutable `HostPrincipal[P]` and
acknowledges activation using the supplied connection. Resolve host account
locks before session locks; preserve host → slot → view ordering. Subject and
session identity must remain immutable, and policy changes must advance their
versions. The application owns password/factor algorithms, proof replay rules,
rate limiting, account revocation and domain audit policy.

JDBC defaults to `JdbcTransactionExecutor[F]` on the supplied blocking executor.
An `existingRunner` must implement the same actual outermost settlement contract;
it is not permission to nest an independently committing transaction. Both
concrete providers use `Direct` transaction callbacks. The portable
`TransactionalBrowserPersistence[F, G, P]` interface separates application effect
from transaction program without claiming that these providers execute arbitrary
asynchronous `G` programs.

The JDBC constructor takes a `JdbcOwnershipMode[P]` containing the host session adapter. Selecting
`JdbcOwnershipMode.Exclusive(host)` is an
explicit deployment promise that authority changes and presentation ownership
are coordinated through the owning integration; it is not automatic distributed
cache invalidation. Realm-level transaction advisory locking serializes provider
admission and retained-capacity checks; with the
[concurrent-checks opt-in](#concurrent-authority-checks), authority checks hold
that lock in shared mode and exclude only writers. Raw authority writes outside
that contract are unsupported.

Select `JdbcOwnershipMode.Shared(host)` or `JdbcOwnershipMode.SharedHeld(heldHost)` for overlapping web nodes using the
supported shared PostgreSQL integration. It revalidates shared authority and
fences ownership per view; the [clustered guide](clustered-browser-authentication.md)
describes publication, recovery and explicit presentation projections.

### Concurrent authority checks

By default every coordinator operation, including every authority check, takes
one exclusive coordinator turn and one exclusive realm lock, so the guarded
clicks of one realm serialize on their checks. An `ExclusiveScope` JDBC
deployment can opt in to concurrent checks by passing
`JdbcOwnershipMode.Exclusive(host, Some(JdbcConcurrentChecks(clockSource, maxConcurrentChecks)))`
to `JdbcBrowserPersistence`.

- The coordinator runs checks in read turns keyed by the browser binding: at
  most `maxConcurrentChecks` at once plus one for maintenance revalidation, one
  at a time per binding, and never beside a write turn. Turns are granted first
  come, first served, so a waiting writer blocks later checks and cannot
  starve. Over the cap a check waits in the coordinator's queue;
  `maxPendingOperations` stays the only rejection point.
- The provider takes the realm lock in shared mode for checks once the realm is
  enrolled. Writers keep the exclusive lock, so logout, takeover, replacement
  and reclamation still wait for running checks and block new ones. The lock is
  realm-wide: a writer on any node pauses checks on every node. Checks have
  their own admission budget, the cap plus one, so they cannot make host
  business writes fail with capacity errors.
- A check denied in a read turn is final at once: every later operation on that
  view is denied on entry, and the view is detached right after. A check
  aborted by a database deadlock is retried once; any other failure fails
  closed. Every check is still a fresh transaction, and nothing is cached.
- Host `resolve` runs concurrently. It must be safe for concurrent calls and
  lock host rows in one global order, account before session as the example
  does. A host that locks inconsistently can deadlock two checks, which the
  database resolves by aborting one. Checks that take host rows `FOR UPDATE`
  serialize on a hot account; prefer `FOR SHARE` where `resolve` only verifies.
- A provider-owned daemon thread renews the clock lease ahead of its expiry
  while observations happen, so checks perform no clock I/O inside their
  transactions in the normal case. A lease that expired anyway is still renewed
  by the caller inside its transaction. `close()` stops the thread.

Size the main pool for the cap plus one, plus one exclusive writer, and reserve
`clockSource` with bounded pool, statement, lock and socket timeouts: a stalled
checkpoint otherwise keeps its caller's realm lock. Any failed check, including
a coordinator rejection or the ten-second bound on a guard call, closes the
session, and the reconnect is an exclusive turn with exclusive provider
transactions. The queue bound is therefore an overload limit, not a load
shedder: size the cap so that rejections stay rare. Without the setting
nothing changes. The [design](concurrent-authorization-design.md) records the
reasoning and the measurements.

For shared views, pass `JdbcOwnershipMode.SharedHeld(heldHost, Some(checks))` with
a `JdbcHeldHostSessions[P]` and a `JdbcConcurrentChecks` setting.

- Only an eligible check takes the realm lock in shared mode, once the realm
  is enrolled: `authorize`, output admission or the guarded write observation
  of a view captured as authenticated. Each resolves the held host once and
  takes one short row-locked clock checkpoint on the reserved `clockSource`;
  there is no background clock renewal. Enrollment, every other check and
  every writer, including takeover, logout, snapshot saves and host
  transactions, keep the exclusive realm lock, so nodes without the opt-in
  stay ordered against these checks during a rolling upgrade.
- A check aborted by a PostgreSQL deadlock is retried once only while the
  host's `onAcceptedAt` hook has not started; an uncertain clock or provider
  settlement fails closed without a retry.
- Checks of different bindings run beside each other until the clock row,
  which orders their checkpoints. The host must be safe for concurrent calls
  and lock its rows in one global order. A host that takes one cluster-wide
  policy lock in `lockResolution` serializes its checks there, so measure the
  gain for such a host before enabling the opt-in.

Size the main pool and the blocking executor for the cap plus maintenance and
one writer, give the reserved clock source capacity of its own, and bound
connection acquisition, statement, lock and socket waits on both.

The coordinator reads `checkConcurrency` from the provider it is given. A
provider decorator, such as one that adds a logout audit, keeps concurrent
checks only by forwarding the inner provider's value:
`override def checkConcurrency = inner.checkConcurrency`. Forward it only when
the decorator's own calls are safe to run concurrently. Only Spoonbill's
providers create a `BrowserCheckConcurrency`, so a decorator cannot opt in on
its own; `guardedWriteObservations` is forwarded the same way.

## JDBC deployment and credential custody

The [deployment guide](browser-auth-v4-deployment.md) includes the explicit
PostgreSQL migration, writer ownership, pool sizing and upgrade/restore contract.

Call `provider.initialize(connection)` in an explicit deployment transaction,
alongside the application's schema initialization. Requests never create tables.
It creates the framework browser tables plus `spoonbill_auth_ceremony`,
`spoonbill_auth_material` and `spoonbill_auth_clock`. The example adds separate
`example_*` host tables. Preserve durable ceremony outcomes and generation/view
fences; expired authority is not permission to delete replay history.

Supply a `spoonbill.security.CredentialVault`. `CredentialVault.aesGcm(key)` provides an
explicit single-key adapter; there is no default key. A deployment can supply a
key-ID envelope and rotation policy through the interface. Keep the necessary
keys across restart for the delivery retention period. Ciphertext authenticates
the provider scope, browser binding and completion identity. Delivery checks
current host authority and expiry before decrypting, and activation, logout or
maintenance retires unusable material.

`JdbcBrowserClock` durably checkpoints observed time independently of domain
rollback. A new instance reads the checkpoint before using its clock. Under the
provider's exclusive writer contract, observations reuse only a locally
acknowledged checkpoint. After the first exact checkpoint, each new checkpoint
is committed one second ahead of the observation it returns, so later
observations within that second need no transaction. Concurrent observations
share one checkpoint, so an exclusive writer uses at most one clock connection
at a time. A caller that waits for another caller's checkpoint samples time
again afterwards; it waits at most five seconds and then fails closed, as does
a caller whose awaited checkpoint failed. Every returned time stays
at or below an acknowledged checkpoint. After a quick restart, observed time can
therefore run up to one second ahead of the system clock, which expires
authority slightly early rather than late. Shared
clock writers without that opt-in consult storage on every observation. An earlier
clock after restart therefore cannot revive already observed expiry. A domain transaction may
hold its connection while that checkpoint runs: provide a reserved `clockSource`
or enough pool capacity for domain transactions plus a clock connection. These
are real additional transactions, not a free or implicit clock guarantee. With
[concurrent checks](#concurrent-authority-checks), the provider renews the lease
ahead of its expiry from its own thread while observations happen, and the
reserved `clockSource` is required.

Every Spoonbill JDBC transaction runs at `READ COMMITTED`. By default each one
sets that level first, and the PostgreSQL driver sends a `SET` for the call even
when the session already has the level. A pool that establishes `READ COMMITTED`
on every checkout can be certified instead: pass
`JdbcIsolation.readCommittedOnCheckout(pool)` where the pool was passed.
Transactions on the certified source then neither set nor read the level, which
saves one round trip per transaction, clock checkpoints included. The pool must
establish the level on new and replaced physical connections and on reuse after
another borrower changed it. HikariCP restores a level that a borrower changed
through `Connection.setTransactionIsolation` when the connection returns, but
not one changed by a SQL `SET` statement. A startup query cannot establish how a
pool treats reused connections, so Spoonbill does not verify the claim; verify
the pool's behavior before certifying it. Certify the work source and a separate
`clockSource` independently, and pass each certified source to Spoonbill
directly: another wrapper around it hides the certification, and the ordinary
path then sets the level as before. A caller-supplied `existingRunner` keeps its
own transaction setup.

With `JdbcOwnershipMode.Shared(host)`, the check of an authenticated view
normally resolves the host twice and commits a clock checkpoint for each of its
five time samples. Selecting `JdbcOwnershipMode.SharedHeld(heldHost)` lets that
check resolve the host once and decide at one checkpoint for `authorize`, output
admission, the guarded write observation and the check of `transact`, which
also covers snapshot saves. For these the provider calls
`lockResolution(connection, sessionId)` inside its transaction, after the
browser token row and before the slot and view locks. The host acquires its
locks there and returns the principal and an exclusive cutoff,
`validUntilExclusive`, without deciding by time, or `None` for a stable denial,
which the provider then refuses without taking the slot and view locks.
The provider then takes one checkpoint in its own transaction on the clock
source: it locks the scope's clock row, samples the wall clock after the lock,
and commits the latest of the stored floor, its own floor and that sample. That
instant decides session expiry, the principal's expiry, the host cutoff and the
idle view lease, each failing at equality, and both `last_seen` renewals use
it. The host's `onAcceptedAt(now)` runs last, in the same transaction, after
every check passed; it may stage a conditional idle refresh on the rows it
locked, and the provider never replays a check once it has started. Keep the
stable absolute expiry in `HostPrincipal.expiresAt`, since it is part of the
captured authority. When migrating a `SharedViews` provider that used a
`JdbcHeldHostSessions` host, select `SharedHeld` to preserve this hook and its
idle refresh. `Shared` and `Exclusive` use ordinary host resolution and never
call `onAcceptedAt`. In `SharedHeld`, sign-in ceremonies, pending continuations,
replacement and successor-completion flows, activation, anonymous views and
explicit `tx.now` also use the ordinary clock and skip the accepted hook.

## Recovery and release

Keep the original ceremony ID when preparation reports `CommitUnknown` or an
uncertain storage failure. Call `browser.recover(context, id)` without submitting
the password or factor again. Recovery excludes an earlier writer using the
durable ceremony fence. It returns either `Committed(receipt)` for authorized
delivery or a safely established `NotCommitted`; absence alone is not rollback.
Recovery never recreates executable business-operation authority.

Offer recovery while the original ceremony remains in presentation, including
after a successful commit whose WebSocket completion command was lost. New
connections receive matching `BrowserContinuation` metadata from the provider.
Expiry, revocation and logout can deny delivery without changing the earlier
transaction's committed disposition.

`BrowserPersistenceLimits`, coordinator admission and
`BoundedPresentationStore.Limits` bound their respective resources. Exhaustion
fails closed; security history is not silently evicted. Schedule
`browser.maintenance()` with one owned, nonoverlapping timer on every coordinator;
construction starts no scheduler, and provider-only maintenance is insufficient.
A sweep takes one short coordinator turn per owned view, so clicks do not wait
for a whole sweep. With default retention windows, start with a 30-second
interval and monitor failed or delayed ticks. Review the [lease, reclamation, and capacity contract](request-admission-lifecycle.md#required-application-maintenance-and-observability)
when changing these windows. Stop new work and
the timer, drain application proof work, then await `browser.close()` before
shutting down its worker pool. JDBC close waits for admitted work and
conditionally releases its own view owners, preserving successor owners and
durable tombstones.

## Run the synthetic application

Start the native lazy IO example from the repository's Nix environment:

```sh
env -u JAVA_HOME SBT_NATIVE_CLIENT=false \
  nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  'browserAuthExample/runMain example.browserauth.LazyMain 8080'
```

`LazyMain` uses `Application[IO]` and `MemoryAccounts[IO]`, including the same
password/factor, recovery, protected-action and logout forms. Proof admission and
the host workflow stay in IO. `Resource` owns the actor system, worker executor,
server binding and browser release. The maintenance loop is sequential IO work;
there is no detached authentication fiber or Future-based account implementation
hidden behind IO. Only Pekko's transport lifecycle APIs cross a Future boundary.
`Effect.blocking` uses the effect's blocking execution policy: the Future path
uses its supplied worker executor, while IO uses its runtime's blocking pool.

The Future memory variant uses the same implementation:

```sh
env -u JAVA_HOME SBT_NATIVE_CLIENT=false SPOONBILL_AUTH_PROVIDER=memory \
  nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  'browserAuthExample/runMain example.browserauth.Main 8080'
```

For the Future PostgreSQL variant, use an owned disposable database and
initialize a new synthetic schema explicitly:

```sh
env -u JAVA_HOME SBT_NATIVE_CLIENT=false SPOONBILL_AUTH_PROVIDER=jdbc \
  nix develop --no-write-lock-file --command bash scripts/with-test-postgres.sh \
  sbt --batch --supershell=false \
  'browserAuthExample/runMain example.browserauth.Main 8080 --initialize'
```

For a restart experiment, keep that database running, retain
`SPOONBILL_AUTH_SCHEMA`, and omit `--initialize`. The example uses independent
connections and a public test vault key; it binds to loopback and is unsuitable
for real account data. The source's synthetic workload and correctness tests do
not establish a performance improvement or a completed release benchmark gate.
