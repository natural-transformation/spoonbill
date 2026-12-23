# Migrating to Spoonbill 15.0

Upgrade every Spoonbill artifact to `15.0.0` together and recompile the
application, adapters and tests. From before 14.x, first follow the
[14.0 migration guide](migration-v14.md). Deploy the matching browser
client with the server.

**Open one service per application and close it on shutdown.** For
unguarded applications and custom guards the default service owns a
bounded in-memory page store. A tab can
attach only to the generation that produced its HTML. Old tabs reaching
this store reload and can lose unsaved edits. Browser authentication keeps
its coordinator and its own presentation protocol.

## Change service construction

| If you used this in 14.x | Change for 15.0 |
| --- | --- |
| `SpoonbillApp` with a `config` | Keep the configuration. Each run opens and closes its own service. Check that populated state can be serialized. |
| `spoonbillService(config).http(...)` or `.ws(...)` | Keep the returned `ManagedSpoonbillService[F]` for the application lifetime. Use `handle.service.http(...)` or `handle.service.ws(...)`. |
| `standalone.buildServer(service, ...)` | Pass `handle.service`. The listener borrows it. The caller still owns the handle. |
| `akkaHttpService(config)` or `pekkoHttpService(config)` as a route function | Keep the returned `ManagedHttpRoutes` and lend `handle.routes(httpConfig)` to listeners. |
| `new ZioHttpSpoonbill[R].service(config)` as a route value | Acquire the effect in an application scope and use `handle.routes`. |
| `SessionMode.Legacy(storage)` | Use `SessionMode.Legacy()` or omit `sessionMode`. Select an explicit store at service construction if needed. |
| `SessionMode.CustomGuard(access, completion, bootstrapStorage)` | Use `SessionMode.CustomGuard(access, Some(completionConfig))`. Select the [guard policy](#custom-guards-and-snapshots) before rendering. |
| `SessionMode.BrowserAuth(browser.bundle())` | Keep the bundle. Close the service and separately run `browser.close()` on shutdown or failed startup. |

Update constructor calls, pattern matches and `copy` calls. The old
`StateStorage` type, `apply`, `ephemeral` and `fromRepository` are internal.
There is no public compatibility wrapper for callbacks that read or
remove state by key. A delayed write or deletion from a previous owner
could otherwise affect a newer page using the same key.

If the Scala compiler says `StateStorage` is inaccessible, replace the
old implementation or `fromRepository` call with a
[page storage adapter](#remote-stores). If it rejects `storage` or
`bootstrapStorage` on a session mode, move the store choice to the
service opener. Recompiling against 15.0 alone cannot migrate those calls.

### Standalone and custom hosts

Prefer `SpoonbillApp` when it owns the listener. Override `openPages(cfg)`
to return `Some(storage.open(cfg, timer))` for a specific store. The default
`None` selects the managed default. Return a fresh handle per run.
`main` exits the JVM with status 1 on failure. In a shared JVM use
`runServer()`, handle its result and shut down the channel group after
the last run. `channelGroup` is now a method backed by a lazy default.
An `override val` still works. For a stable path bind it to a local `val`.

For a synchronous test of the default service, this helper keeps the
handle alive through the check. Finish all requests and consume or cancel
their bodies inside `check`. Run blocking waits on the test thread.

```scala
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import spoonbill.server.*
import spoonbill.state.javaSerialization.*

def checkService(config: SpoonbillServiceConfig[Future, Int, Unit])(
  check: SpoonbillService[Future] => Unit
)(using ExecutionContext): Unit = {
  val handle = spoonbillService(config)
  try {
    Await.result(handle.started, 5.seconds)
    require(handle.isReady)
    check(handle.service)
  } finally {
    handle.close()
    Await.result(handle.termination, 5.seconds)
  }
}
```

A long-running host needs to supervise the handle as well.

1. Open once per independently stopped application. Install cleanup before
   waiting for `started`, including on a failed or cancelled start. A remote
   registration can complete after shutdown. Check `isReady` before binding
   or advertising readiness. Share one borrowed service across listeners.
2. Watch `termination` during startup and serving. Stop accepting requests
   on success or failure. A temporary loss of local readiness can recover
   with a new lease. Earlier views stay invalid. A terminal loss requires
   a new handle.
3. On shutdown, stop dispatch on every listener, including requests on
   existing connections. Call the idempotent `close()` and await
   `termination`. Propagate a failed result. Keep supplied timers, workers
   and clients available through retirement. Allow outstanding calls and
   application finalizers to drain before closing their resources.
4. With `buildServer`, `stopServingRequests()` stops new connections.
   Existing connections can still submit requests to the borrowed
   service. Gate dispatch yourself before stopping the listener.
   `awaitShutdown()` waits for the accept loop and, only with graceful
   shutdown enabled, for active connections. Await it before returning
   from `main`. Spoonbill's scheduler threads are daemons. Await any
   delayed work that must finish.

Give the connection drain a deadline in the hosting process or supervisor.
With graceful standalone shutdown, a live BrowserAuth WebSocket can keep
the drain waiting indefinitely. Closing the service handle leaves the
coordinator under application control. Keep its dependencies available
until the connections are finished and the coordinator closes.

See [standalone shutdown](state-storage-ownership-design.md#host-shutdown)
for cancellation, connection drain and the limits of `onDestroy`.

### Akka HTTP and Pekko HTTP

In a simple app use a method that opens a fresh handle. This definition
assumes the usual Akka imports, configuration and codecs are in scope.

```scala
def service: ManagedHttpRoutes[AkkaHttpService] = akkaHttpService(config)
```

The [Akka example](../examples/akka-http/src/main/scala/AkkaHttpExample.scala)
and [Pekko example](../examples/pekko-http/src/main/scala/PekkoHttpExample.scala)
show the imports. The simple app takes ownership on bind, including on
startup failure. A supplied actor system remains the caller's responsibility.
To use explicit storage, return
`managedAkkaHttpService(config)(storage.open(_, timer))` or
`managedPekkoHttpService(config)(storage.open(_, timer))`.

A simple app can still return a borrowed route function. Give it the
explicit type `AkkaHttpService` or `PekkoHttpService` if callers apply it
directly. Keep its owner elsewhere. Returning only `.routes` from a newly
opened handle loses the means to close it. An embedding host follows the
same startup and shutdown order as a [custom host](#standalone-and-custom-hosts).

### ZIO HTTP

With a compatible `Zio2Effect[Any, Throwable]`, codecs and `Task` configuration
in scope, keep the server layer outside the application scope.

```scala
import spoonbill.zio.http.ZioHttpSpoonbill
import zio.ZIO
import zio.http.Server

ZIO.scoped[Server] {
  new ZioHttpSpoonbill[Any].service(config).flatMap { handle =>
    Server.serve(handle.routes).raceFirst(handle.awaitTermination)
  }
}.provide(Server.defaultWithPort(8080))
```

Each evaluation opens a registration. Acquire once, then share the routes.
`raceFirst` surfaces terminal loss even while the server is healthy.
Scope exit closes the service and waits for retirement. To select a store
replace `.service(config)` with
`.managedService(config)(storage.open(_, timer))`. See the
[complete application](../examples/zio-http/src/main/scala/ZioHttpExample.scala).

## Choose storage and check serialization

Each default service gets a fresh namespace, one 60-second lease and its
own maintenance timer. It renews every five seconds and sweeps up to 512
entries per tick. The default limits are 5,000 unclaimed pages, 5,000 views,
65,536 operation receipts, 4,096 nodes and 16 MiB of serialized state per
page. Rendering has 30 seconds. Once published, a page has
`sessionIdleTimeout` (60 seconds by default) for its first attachment.
A failed attempt or `prepareHttp` does not restart this interval.
Retirement discards the page by default.

Full-state stores serialize the root before returning HTML and each changed
node before committing the edit, including in memory and outside development
mode. Test the round trip of populated state with your actual codecs. Test
child components and fields set only after submitting a form. With
`spoonbill.state.javaSerialization.*` the reachable values must be Java
serializable. Copy out immutable values instead of keeping request buffers,
streams or live resources. See the [form example](../examples/form-data/src/main/scala/FormDataExample.scala).

`spoonbill.dev=true` still refreshes stylesheets on attachment. It no longer
selects a file-backed page store. Leave old `sessions`, `render-contexts` and
`.invalid` files to the old deployment. They carry no usable generation or
replay history. There is no automatic conversion.

Use [PageStorage](../modules/spoonbill/src/main/scala/spoonbill/server/PageStorage.scala)
to change limits or share a namespace. For example, these illustrative limits
allow two registrations within one JVM.

```scala
import scala.concurrent.Future
import spoonbill.server.PageStorage
import spoonbill.state.ownership.StorageProtocol.*

val limits = Limits(
  leaseFor = Millis(60000), renderFor = Millis(30000),
  commitWithin = Millis(5000), retryFor = Millis(10000),
  instances = 2, unclaimed = 100, views = 100, operations = 2000,
  nodesPerPage = 128, bytesPerPage = 1048576
)
val storage = PageStorage.inMemory[Future, Int](
  limits, period = Millis(5000), sweepLimit = 32
)
```

Reuse this value only within the same application, codec and authority.
Each call to `PageStorage.inMemory` creates another namespace.
`storage.open(config, timer)` borrows a `ScheduledExecutorService` and
returns a managed handle. The host owns the supplied timer. The default
service manages its own timer.

### Custom guards and snapshots

Supply `AuthenticationCompletionConfig` with the exact allowed browser
origins, enable WebSockets and disable WebSocket compression. A missing
completion policy now fails service construction. Guarded pages use
uncompressed sockets. The origin and authority checks still apply.

* **Full state.** The default custom guard uses `Namespace.Guarded`.
  For an explicit store set `limits.copy(namespace = Namespace.Guarded)`.
  Use this only when storing the whole presentation is appropriate.
* **Selected fields.** If the guard supplies `viewSnapshots`, choose
  `Namespace.Projected` before the first HTTP render. Every guard in that
  namespace must supply a snapshot session. The page store holds a marker.
  The provider enforces ownership and revision on its own saves. Bound
  provider payloads and local state separately. The snapshot epoch must
  agree with any explicit guard epoch.
* **BrowserAuth.** Keep using `browser.bundle()` with the default service.
  `PageStorage.open` rejects this mode. The coordinator owns its presentation
  leases and snapshot policy. Install its cleanup before opening the service
  and keep it available until the application has stopped using it.

For example, to allow up to two minutes for custom guard recovery, set
`retention = Retention.KeepFor(Millis(120000))` on an explicit guarded or
projected store. Budget `views` for live and retained pages together. The
store checks the exact page before calling `open` for a fresh render or
`resume` for an eligible retained page. A missing reference cannot invoke
`resume`. Recovery needs the current application location, fresh authority
and an ownership epoch for the full document reset. A reconstructed root
needs an epoch even on first attachment. Projected views start from fresh
authorized state, overlay the permitted fields and authorize again.
Recovery initializes all child components afresh. See
[guarded retirement](state-storage-ownership-design.md#guarded-retirement).

## Roll out the new protocol

1. **Isolate old writers.** Drain 14.x views on the old deployment or
   allow them to expire there. Start 15.0 with a fresh namespace. Discard
   old ephemeral state after its writers stop. Migrate only explicitly
   permitted presentation through your recovery path. Never infer ownership
   from old rows or move provider authority into page state.
2. **Deploy matching assets and routes.** Keep 14.x servers away from
   15.0 documents. For unguarded and custom guard pages the client copies
   `window['kfg'].render` as one `__spoonbill_render` query parameter on
   bridge requests. Preserve it through proxies. On an otherwise admissible
   request a missing or invalid reference causes a socket or poll reload,
   or HTTP 410 on publish or transfer. Guarded HTTP bridge routes remain
   disabled. A custom id generator that repeats an occupied key gets a
   render conflict. The existing page is unchanged.
3. **Route reconnects to the live owner.** A peer sharing the store may
   claim a fresh page. Once attached, an unguarded page resumes over its
   original transport on the host with its replay history. A short socket
   disconnect can replay missed frames. A restart, expired view or wrong
   host can force reload even with shared storage.
4. **Exercise failure paths.** Check bind failure, shutdown, expiry and
   capacity under realistic load. A stale owner cannot write after lease
   loss. Storage can report `StateRepository.Rejected` with
   `Rejection.Lost`. Stop using the old manager. A service can be ready and
   still lack capacity. Monitor [`Metrics.storage`](state-storage-ownership-design.md#operating-metrics)
   and measure your workload. The [benchmark](state-storage-ownership-design.md#storage-measurements)
   measures repository costs with a serialized integer and excludes HTTP.

### Remote stores

Replace callback repositories with an implementation of the
[repository contract](state-storage-ownership-design.md#repository-contract).
The store must check generation, owner, lease and revision atomically
where it applies each change. A process-local lock cannot protect against
a late operation at the receiver. Qualify custom adapters with
[`spoonbill-storage-testkit`](state-storage-ownership-design.md#qualifying-a-page-storage-adapter).

For PostgreSQL follow [provisioning](state-storage-ownership-design.md#provisioning)
in a fresh, dedicated schema. This installation is separate from browser
authentication migrations. Drain earlier development clients and create
a new store id even for a prototype schema. Supply the same store id and
limits to all clients of `PageStorage.remote`. Reserve independent workers
and connection capacity for each role, including renewal and release.

Prefer a fresh instance id on every start. Reusing a stable id can block
registration until the old lease expires. A still-renewing instance can
block it indefinitely. A confirmed PostgreSQL registration supports
[acknowledged retirement](state-storage-ownership-design.md#graceful-remote-shutdown)
on normal close. Wait for successful termination before reusing its id.
A close during pending registration, a failed retirement or an adapter
without this capability can leave ownership until expiry and sweep.
An unresolved ownership operation or a missed lease deadline can stop
the entire remote service. Reopen after addressing the failure.

## Other source and rendering changes

* `SpoonbillServiceConfig` adds `contentSecurityPolicy` at the end, defaulting
  to `None`. Update 23-field patterns and arity checks to 24. Constructor,
  `apply` and `copy` signatures changed. Recompile any direct users of the
  internal `ApplicationInstance` constructor too. See
  [Content Security Policy](user-guide.adoc#content-security-policy)
  before enforcing a policy on scripts or `evalJs`.
* Mount paths and connection-lost notices are now escaped in the startup
  script. Remove JavaScript escaping workarounds from `connectionLostWidget`
  even with CSP disabled. Supply actual text and line breaks. Use elements
  for markup and keep escapes required by CSS.
