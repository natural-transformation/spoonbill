# Changelog

## Unreleased

### Changes

- [Response lifetime and migration](docs/migration-v17.md). Both file readers
  validate in the effect and open on first pull. A bounded snapshot provides
  a stable length. Guarded pages reject unavailable transfers immediately.
  The HTTP writers withhold the last fixed-length piece until EOF.
  Standalone HTTP/1.0 stages unsized responses under per-response limits
  and a shared listener budget (`maxHttp10StagingBytes`).
- The simple Akka and Pekko applications and `handle.routes.bind` now own
  HTTP/1.x connections through the last socket write and response cleanup.
  Use JDK 21 or later for this listener. See the [design, Lean proofs and
  review guide](docs/response-lifetime-review-guide.md).

- Pages with many interactive components publish their DOM event handlers in
  one traversal. Encoding non-ASCII text in DOM patches also takes less work.
  See the [click measurements](docs/render-performance-2026-12-27.md).

### Fixes

- **Java inputs could silently lose bytes.** `JavaIO.fromInputStream` and
  `FileIO.readBytes` wait for data, return short reads immediately and
  end only at EOF. Future, Cats Effect 2 and Monix use dedicated reader
  threads with the submitting caller's context class loader. Future and
  Cats Effect 2 continuations can run on a reader thread. Cats Effect 3
  and ZIO use their own blocking pools. A missing codec or stack overflow
  while reading or closing now produces an `IOException` with its cause.
  A nonpositive chunk size throws immediately. See the
  [input tests and limits](docs/java-input-review-guide.md).
- **A throwing Future hook could block later sign-in checks.** A
  continuation check can still reject the application operation.
  The browser coordinator now releases the granted turn and wakes
  waiting callers even when the hook throws. See the
  [coordinator tests](docs/future-coordinator-review-guide.md).
- **A throwing Future hook could leave a pool with no available resources.**
  `AsyncResourcePool` now protects registration and return from built-in
  continuation checks. If registration throws or the idle clock fails,
  the pool retires the resource. A failed close remains available to
  [retry with `cleanup()`](docs/future-pool-review-guide.md).
- **A throwing Future hook could let two callers use one pooled resource.**
  With `Effect.future` continuation checks enabled, `delayAsync` now checks
  once before starting work. A second check could previously fail the result
  while the work was still running, causing `AsyncResourcePool.use` to
  return the resource too early. See the [hook contract](docs/effect-future-instances.md).
- **A page could stop updating while a Future handler worked through a list.**
  When the handler chained transitions on `ExecutionContext.parasitic`,
  ready renders could wait until the last step and the next click could
  arrive stale. Empty [render checks](docs/ready-render-checks-review-guide.md)
  now skip sequencing for every effect. Built-in Futures also finish
  immediately when all active checks have succeeded.
- **ZIO 1 could release a handle while a callback was still registering.**
  `ZioEffect.promise` now finishes synchronous registration on the calling
  fiber before waiting for a reply. The wait remains interruptible. The first
  reply wins, and the selected runtime reports a later registration defect.
- **Interrupting a caller could strand other readers of an async table.**
  On ZIO 1 and 2, `Effect.promiseF` now finishes registration on the
  calling fiber before returning an early answer or honoring cancellation.
  On Cats Effect 2 and Monix, registration continues even after a caller
  leaves or accepts an early reply. Keep registration bounded, including
  the factory in `AsyncTable.getFill`. See the [registration guide](docs/zio-promise-registration-review-guide.md).
- **Blocking work could start before a task ran.** Cats Effect 2 and
  Monix now submit `Effect.blocking` work once per execution. Running
  the same task again repeats the operation, including its side effects.
  Running a task returned by `JdbcTransactionExecutor.transact` twice
  can therefore commit two transactions. The operation protocol's
  internal `transactOnce` guard still rejects a second execution.
- **A late Monix reply could make an async table update throw.** If
  `promiseF` registration fails first, a later reply now leaves that failure
  intact and lets the caller of `AsyncTable.put` or `remove` finish normally.
- **An interrupted factory could leave an async table key waiting forever.**
  If a factory exits before publishing, readers now receive a shared
  cancellation failure. Removing the key revokes that fill. Its late
  result can no longer recreate the entry or reach a new set of readers.
- **Callback registration errors could leave callers waiting.** Cats
  Effect 2 now forwards a failed `promiseF` registration. Cats Effect 3
  now catches a throw during registration without losing a compute
  worker. A nonfatal throw while building the registration now returns
  a failed Future or a typed ZIO error that the caller can recover.
- **Ready stream values could overflow the stack.** `Stream.foreach`,
  `fold` and `foldAsync` now handle long runs of ready values with the
  built-in `Future` effect and wrappers that delegate scheduling to it.
  Previously a burst of queued transitions could stop a page from responding.
  See the [regression tests and click measurements](docs/stream-loops-2026-12-28.md).
- **Akka HTTP and Pekko HTTP now cancel a response source after a failed
  pull.** Make `cancel()` safe after the source has closed itself. A response
  with a declared length of zero now waits for cancellation. The adapter reports
  a distinct cleanup error and preserves the original outcome. If cleanup hangs,
  the default request timeout can return 503 after 20 seconds. A connection
  reset or timeout can still leave an early resource open on an external
  host using native `bind` or `bindFlow`. A normal close on a native Pekko
  host with HTTP/2 enabled can also leave it open. See the
  [limits and Pekko configuration](docs/http-response-source-review-guide.md#before-subscription).
- **Akka HTTP and Pekko HTTP could turn a 204, 205 or 304 into a 500.**
  This affected even `HttpResponse(status, headers)`. Both adapters now
  preserve the status and cancel any supplied stream without pulling it,
  regardless of its declared size. As with a zero-length response, the
  adapter waits for cleanup and reports failures. To delimit a 205 on
  Akka HTTP/1.x, the adapter closes the connection unless the route sees
  HEAD. Avoid pipelining another request behind that response. See the
  [review guide](docs/http-status-without-content-review-guide.md).
- **Akka HTTP and Pekko HTTP could leave a source open when they
  rejected a response.** Ordinary routes now reject a 1xx final status
  even with a declared length of zero. Both adapters wait for cleanup
  when response construction fails, then propagate the original error.
  The default error handler returns 500. WebSocket upgrades are unchanged.
- **Filtering or flattening a stream could overflow the stack within one pull.**
  `collect`, `flatMapAsync`, `flatMapMergeAsync` and `unchunk` now handle
  long runs of ready misses and empty streams. The asynchronous merge
  also stops reading exhausted streams and selects a slot each time a
  lazy pull runs. It now rejects nonpositive concurrency at construction.
  See the [ordering rules and measurements](docs/stream-skips-review-guide.md).
- **`Stream.flatMap` could silently drop values.** `flatMap`,
  `flatMapConcat` and `flatMapMerge` now continue after a child ends and
  finish on empty input. Merge widths must be positive. Joining streams
  with `++` no longer reads a closed file again. `Stream.emits` advances
  through linked sequences once and only evaluates requested elements.
  See the [regressions and measurements](docs/stream-exhaustion-review-guide.md).
- **A hub could lose a source error after its last subscriber left.**
  If a pending read fails with no subscribers, `Hub` now reports the
  original error once. A subscriber that joins before the read fails
  still receives the error directly.
  See the [failure cases](docs/hub-failure-review-guide.md).
- **Repeated requests for a download could silently split the file.**
  The first authorized GET now takes the stream offered by `uploadFile`.
  HEAD reads metadata. Repeated GETs receive 404 while the page is live
  and 410 once it is gone. Other methods receive 404.
  To retry, offer a fresh stream. A source failure ends only its download,
  preserving the page and unsaved input.
- **A browser could show a partial download as complete.** Closing the
  page now aborts a running download even without a declared size. Akka
  HTTP and Pekko HTTP can log this as an error. `DownloadCanceled` omits
  the stack trace by default. Closing during a pending page check can still
  log `SessionAccessDenied` with a trace. See the [download checks](docs/download-ownership-review-guide.md).
- **A click could run the handler of a removed component.** When a render
  removed a child component and put an ordinary element in its place, a click
  on that element could run the removed component's handler until the next render.
  For example, a click on "Print" could delete the row that had been there
  before. This affects unguarded pages in 15.0.0 and 16.0.0, long-polling
  pages since 11.0.0, and guarded views that can recover.
- **One failed transition could freeze a page on ZIO.** On ZIO 1 an
  exception in `map` or `flatMap` could stop the component queue. On
  both versions joining an interrupted fiber could do the same.
  `recover` and `recoverF` now handle these failures so the page can
  report the error and process the next click. ZIO 1 `run` and
  `runAsync` now return the original error. On both versions an interrupted
  parallel sibling no longer hides a thrown exception. ZIO 2 no longer
  retries a failing handler. See the [recovery rules](docs/zio-transition-recovery-review-guide.md).
- **An interrupted authentication check could block later requests.**
  The browser coordinator now releases every granted turn even if a
  provider interrupts a wait or joins an interrupted task. Callers
  waiting on an interrupted shutdown receive the same close failure.
- **A page could stop answering after a long session.** With `Future` on Akka
  HTTP or Pekko HTTP in 15.0.0 and 16.0.0, every frame sent to a page left
  a callback behind. After many frames, a lost connection could overflow the
  server's stack. The page could then freeze until it reloaded, losing its
  state. The stream now releases each callback as it goes.
- **Formatting empty bytes could throw.** `Bytes.empty.asHexString` now
  returns the empty string and `Bytes.empty.toString` returns `Bytes()`.
- **A large upload could finish on disk and leave the caller waiting.**
  `FileIO.write` now completes or reports the error after long streams of
  chunks with the built-in `Future` effect and wrappers that delegate
  scheduling to it. Constructing a lazy task leaves the file intact.
  Opening errors now fail the returned effect. An existing regular file
  stays intact until the first nonempty piece or successful empty EOF.
- **Downloads without a size now arrive on the standalone server.**
  HTTP/1.1 uses chunked encoding for unsized bodies. HTTP/1.0 closes
  after each response. HEAD leaves the download available for GET on
  standalone, Pekko HTTP and Akka HTTP. Standalone redirects from
  `HttpResponse.seeOther` now arrive too. Use no declared size for a
  growing file. The server rejects length mismatches and conflicting
  framing fields. A positive fixed-length response needs source EOF
  before the last piece can be sent.
  See the [response framing rules](docs/standalone-download-review-guide.md).
- **A cancelled file write closes its file.** With Monix, Cats Effect or ZIO,
  a cancelled `FileIO.write` used to keep the file open until it was garbage
  collected. It now finishes the chunk in progress and closes the file. The
  returned effect is single-use. Rerunning it fails before opening the file.
  To restart a transfer, wait for the previous writer to finish and supply
  a fresh stream. See the [retry examples](docs/file-write-review-guide.md#retry-a-transfer).
- **ZIO HTTP now cancels a running response stream on failure or interruption.**
  This releases the source when a client disconnects mid-download.
  Custom sources should accept cancellation after a failed pull.
  See the [cancellation contract](docs/zio-http-response-review-guide.md#limits).
- **ZIO HTTP could send extra bytes before the next response.** The
  adapter releases unused HEAD, 1xx, 204, 205, 304 and zero-length
  sources without pulling. It waits for cleanup and reports a failure
  with HTTP 500. The derived runtime skips the body writer for streamed
  HEAD and 304 responses on all routes, including application routes.
  A length mismatch closes the connection before the last piece of a
  positive-length response is sent. At the end of a write the standard server withdraws unread
  bodies registered by the handler and its children, even if middleware
  replaces the response or the environment. Direct callers and workers
  running after their request ends must release bodies they abandon.
  Start shared workers with the application. When a handler starts
  a worker, the end of that request can cut off a response the worker
  prepared for another client.
  A streamed response can be consumed only once. A successful partial
  read releases the input. A failed write keeps request reads paused
  until the connection closes.
  See the [response boundaries and limits](docs/zio-response-boundaries-review-guide.md).
- **ZIO HTTP can return 500 for previously accepted response metadata.**
  The adapter reports invalid status codes, malformed field names and
  control characters in values. It rejects invalid or duplicate
  `Content-Length`, disagreement with the typed size, transfer coding
  alongside a size and any transfer coding except a single `chunked`.
  The diagnostic identifies the rule and can omit the offending field.

## 16.0.0 — 2026-12-26

Spoonbill now keeps more clicks in flight during property updates and skips
unmatched partial transitions. This major release changes the public
`Context.BaseAccess` trait. Upgrade all modules together and recompile.
See the [16.0 migration guide](docs/migration-v16.md).

### Changes

- **Partial transitions.** An unmatched `access.maybeTransition` now skips the
  write, the `onState` notification and the render. This keeps events in transit
  valid. To request a render even on a miss, add `case state => state`.
  A scoped fallback requires a present, writable focus.
- **`access.maybeTransitionForce`** returns `true` after the server render or
  `false` as soon as the update is skipped. A missing focus or a scoped setter
  that rejects the result also skips the update. See
  [transitions in the user guide](docs/user-guide.adoc#low-level-event-handlers-and-transitions).
- **Breaking for custom access classes.** A class that implements
  `Context.BaseAccess` itself must add both methods and be recompiled. Code that
  only calls `maybeTransition` needs no change.
- In the testkit, a skipped update records no `Action.Transition`. A matched
  identity still records one.
- **Reusing a transition.** Running the same lazy effect returned by
  `transition`, `transitionAsync` or `maybeTransition` now enqueues a fresh
  turn each time. Previously, only the first execution ran the update.

### Fixes

- **Fewer lost clicks during property updates.** On guarded views and resumable
  unguarded pages, `access.property(id).set(...)` now leaves unrelated DOM
  events current. Older events on the changed element, its ancestors and its
  descendants are still discarded. A property change alone no longer forces a
  reconnect on guarded history navigation. Custom callbacks still require the
  current revision because the application can reassign a callback name.
- **Preventing duplicate work.** Two handlers can start before the server
  publishes `disabled` on a button. A separate overlay no longer blocks
  earlier clicks on that button. Claim one-time work atomically on the server
  or make it safe to repeat.

## 15.0.0 — 2026-12-23

This major release changes how applications own page state and stop their
servers. Upgrade every Spoonbill module together, recompile the application
and deploy the matching client. Start with the [migration guide](docs/migration-v15.md).

### Storage, hosting and client compatibility

- **Managed services.** `spoonbillService(config)` returns a managed handle. Lend its `service`
  to listeners, then close the handle and await `termination`. Unguarded
  pages and custom guards use a bounded, process-local page store by
  default. BrowserAuth retains its coordinator-owned storage.
- **Storage migration.** `StateStorage`, `StateStorage.fromRepository` and
  the two session-mode storage arguments are no longer public. Use
  `PageStorage` to configure the store. A tab must present its exact
  render reference. Drain old writers and serve the matching client.
  The new store uses a separate namespace and never imports old rows or
  development files. Old tabs can reload and lose unsaved edits. Test
  serialization of the complete page and component state before deployment.
- **Managed storage for ZIO HTTP.** Acquire `ZioHttpSpoonbill.service`
  for default storage or `ZioHttpSpoonbill.managedService` for a custom store
  in an application scope. It waits for registration, shares routes across
  listeners and waits for retirement on scope exit. Observe terminal lease
  loss with `handle.awaitTermination`. See [ZIO HTTP hosting](docs/state-storage-ownership-design.md#zio-http).
- **Managed storage for Akka HTTP and Pekko HTTP.** `akkaHttpService`
  and `pekkoHttpService` return managed handles. Pass a fresh handle
  to the simple app or use `handle.routes(httpConfig)` in a custom host.
  Select explicit storage with `managedAkkaHttpService` or
  `managedPekkoHttpService`. See [actor HTTP hosting](docs/state-storage-ownership-design.md#akka-http-and-pekko-http).
- **Standalone managed storage.** Override `SpoonbillApp.openPages` to
  open a page service for each run. The server waits for registration
  before binding and awaits retirement on shutdown. Use `runServer()`
  to run the server in the application's effect. `channelGroup` is now
  a method backed by a lazy default. An existing `override val` still
  works. Code needing a stable path can bind the group to a local `val`.
  `buildServer` continues to borrow the supplied service. See
  [standalone hosting](docs/state-storage-ownership-design.md#host-shutdown).
- **Remote page shutdown.** The managed PostgreSQL service can retire
  its exact registration and hand retained pages to a peer on normal
  shutdown. Keep the timer and control worker alive while awaiting
  `termination`. Earlier development schemas need the new
  `spoonbill_state_retire_v1` function. See
  [graceful remote shutdown](docs/state-storage-ownership-design.md#graceful-remote-shutdown)
  and [provisioning](docs/state-storage-ownership-design.md#provisioning).
- **Managed page services.** Configure local or shared storage with
  `PageStorage.inMemory` or `PageStorage.remote`. Open a
  `ManagedSpoonbillService` once per host to share it across listeners,
  check readiness and stop renewal on shutdown. See
  [managed service construction](docs/state-storage-ownership-design.md#managed-service-construction)
  for capacity limits and remote restart behavior.
- **Page storage adapters.** The repository protocol and PostgreSQL
  adapter are public. Use `spoonbill-storage-testkit` in test scope to
  [check an adapter against the shared storage laws](docs/state-storage-ownership-design.md#qualifying-a-page-storage-adapter).
- **Page storage metrics.** `Metrics.storage` exposes process-wide counters
  for expirations, stale operations, uncertain outcomes, renewal failures
  and capacity refusals, plus a gauge of pending owner releases.
  These readings cover stores that track page ownership.
  See [operating metrics](docs/state-storage-ownership-design.md#operating-metrics)
  for how retries and cleanup affect the readings.
- **Content Security Policy.** Set `SpoonbillServiceConfig.contentSecurityPolicy`
  to build enforced or report-only headers, or both, with a fresh nonce per
  HTML response. Spoonbill gives it only to its own startup and recovery
  scripts. Check application scripts and `evalJs` before enforcing a policy.
  See [Content Security Policy in the user guide](docs/user-guide.adoc#content-security-policy).
- **Upgrade all Spoonbill modules together and recompile.** Even with the
  default `None`, the new final parameter changes the JVM signatures of the
  `SpoonbillServiceConfig` constructor, `apply` and `copy`. Old binaries can
  fail with `NoSuchMethodError`. Ordinary construction still works after
  recompilation. Add a 24th field to positional pattern matches and update
  code that expects `productArity` to be 23. Code constructing the internal
  `ApplicationInstance` directly also needs recompilation for its new
  `allowSessionRenderFiles` parameter.
- **Mount paths and connection-lost notices.** Spoonbill now escapes both
  values in the page's configuration script. An apostrophe or line break in
  a notice no longer prevents startup, and a mount such as `/a&b/` reaches
  the client intact. Encoding leaves the default mount and notice unchanged.
  Markup characters in notice text now display as typed. For example,
  `<b>Offline</b>` shows the tags. To make the word bold, build a `b`
  element in `connectionLostWidget`.
  Remove any JavaScript escaping you added to `connectionLostWidget`, even
  with Content Security Policy disabled. Supply the actual text and keep
  escapes required by CSS. For example, as characters passed to the renderer,
  `Can't reconnect` now displays as written, while `Can\'t reconnect` displays
  the backslash too. Use an actual line break for a new line. The two
  characters `\n` now appear literally. To match class `a:b`, use `.a\:b`
  in the stylesheet. The old workaround `.a\\:b` no longer matches.
  The widget decoder still interprets literal character references such as
  `&lt;` inside CSS strings.

### Fixes

- **Scheduler shutdown.** Spoonbill's timer threads are now daemons.
  After the last listener stops, a timer created for an earlier view
  can no longer keep the JVM alive. Applications that need a delayed
  job to finish before exit should await its result. If your own `main`
  starts a standalone server with `buildServer`, wait for the returned
  handler's `awaitShutdown()` before returning from `main`.
- **Akka HTTP and Pekko HTTP startup.** The simple applications now log
  failed HTTP binds and terminate the actor system they created. A
  synchronous route construction error still reaches the caller. A
  caller-supplied actor system stays open.
- **Long polling during shutdown.** A stopped or temporarily unready page
  service tells waiting tabs to retry so they can recover when a host is
  ready. The standalone managed host closes persistent connections
  after its final response.
  Further requests can no longer keep a graceful shutdown waiting forever.
- **Standalone shutdown.** A failed bind now closes the socket channel.
  If the executor refuses to start the accept loop, graceful shutdown
  reports the failure instead of waiting indefinitely. `SpoonbillApp`
  removes its hook and stops its listener on startup failure. Its default
  channel group now uses a separate pool so `main` can shut it down
  without interrupting application cleanup. After a failed start or run,
  `main` reports the failure and exits the JVM with status 1. Applications
  and tests sharing a JVM should use `runServer()` and handle its result.
  Each run keeps the JVM alive until it ends, even with no visitors.
- **Cancelled guarded connections.** Cancellation during restoration
  releases the acquired owner. A failed read cannot remove a page that
  was never acquired.
- **Form data example.** Submitted fields now survive Java serialization
  in development mode. The example stores the ordered text fields it displays
  and releases its reference to the request buffers.
- **Lost page ownership.** A late edit or input after ownership ends
  closes the view without duplicate error reports. Forced transitions
  still return their failure. A malformed guarded frame or full input
  queue produces one diagnostic. Transport and application failures
  remain visible.
- **Unguarded WebSocket reconnects.** Newly rendered pages resume their
  live view after a short break and receive any missed frames in order.
  If the view has expired or a reconnect reaches another server during a
  rolling restart, the page reloads even when a shared repository still
  holds its state. A reload can lose unsent edits. Route the initial render
  and reconnects to the same service instance to preserve continuity.
  Guarded recovery requires the configured policy and guard approval.
- **Legacy disconnects.** In 14.0.1, a reconnect could attach to a stale
  view if the reporter threw while logging a disconnect or reporting a
  connection error. Spoonbill now retires the view even if either report
  throws a nonfatal exception.
- **Idle timeouts.** A custom reporter throwing a nonfatal exception while
  logging timer creation or reset could close an active unguarded page at
  its original idle deadline. WebSocket activity and long-polling progress
  now keep the view alive even when logging fails.

## 14.0.1 — 2026-12-12

This patch fixes session cleanup and storage and corrects the ZIO error
mapping examples. Upgrade all Spoonbill modules together. Upgrading from
14.0.0 requires no database changes. If you copied the custom ZIO mapping,
update both conversions as described below.

### Fixes

- **Development mode.** If the new state cannot be serialized, the last
  saved state now survives a restart. If the first write fails during
  serialization, creating the same session again can save its initial state.
- **A reconnect while a repository deletes the state.** When a view retires,
  `StateStorage.fromRepository` starts `removeRepository` and does not wait for
  it. A page whose WebSocket reconnected before that deletion had ended got a
  view over the stored state, and then lost the stored state under that view.
  Now `exists`, `get` and `create` wait for the deletions of the same key that
  the storage has started. The page waits, finds no state and reloads, as it
  does after a deletion that ended before it came. If the deletion fails while
  the first connection of the page waits, and the state is still there, the page
  gets its view. The wait has no time limit: a `removeRepository` that never
  ends keeps such a page waiting, and one that calls the storage for the same
  key now waits for itself. At most 16 calls wait for one key; a further one
  makes the oldest of them fail.
- **A copy in memory of a deleted state.** When a deletion ran beside a `get`
  or a `create` of its key, `StateStorage.fromRepository` could keep a copy of a
  state that the repository no longer had. Now it keeps no copy of what such a
  call has loaded or stored, and the next call asks the repository.
- **A repository callback that throws.** A `repositoryExists`, `loadSnapshot`
  or `createSnapshot` that throws before it returns an effect now fails the
  effect of the call, where the call itself threw before.
- **Session cleanup.** A reporter that threw while reporting a cleanup
  failure could leave a guarded page unable to reconnect until the server
  restarted. Guarded and legacy sessions now continue cleanup if reporting
  throws a nonfatal exception. A failed guarded storage removal still has
  to succeed on retry before another guard can open.
- **The state of a guarded page that never connects.** With
  `SessionMode.CustomGuard` and no `bootstrapStorage`, the stored state of a
  page stayed in memory for good when the page never connected, as with a
  crawler, or when its guard refused to open it. A guarded page now has
  `sessionIdleTimeout` to connect, starting when its HTTP response is ready.
  The timeout restarts when a connection ends without acquiring the state.
  After the timeout, a later render removes the state. The server tells the
  newest 5000 pages whose state it removed to reload. An older page goes to
  `SessionAccessControl.resume`, as after a restart. Without a `resume` hook,
  it reloads even if the application's effect wraps errors. Nothing changes with a
  `bootstrapStorage` of your own, since other services can use it too, or for a
  page that `SessionAccessControl.prepareHttp` has registered, since its view
  can be on another server.

### Documentation

- **Custom ZIO errors.** If you copied the earlier `zioEffectInstance`
  example for ZIO 1 or 2, update both conversions. Wrapping exceptions in
  both directions can break recovery wherever Spoonbill matches an exception
  by class, including guarded page reloads, access denials and bad requests.
  It can also change an application error that Spoonbill raises again after
  cleanup. The corrected examples preserve both kinds of errors. The adapters
  are unchanged.

## 14.0.0 — 2026-12-10

Spoonbill 14.0.0 makes the core's ids, keys, names and records check
themselves and holds the browser settings in one checked `BrowserPolicy`. It
refuses at start an allowed origin in another spelling than a browser sends,
such as a default port or upper case, and, on purpose, a host with a last full
stop or a name longer than DNS allows, which 13.x accepted. It also refuses a
heartbeat limit below 2. Upgrade all Spoonbill modules together, recompile,
and follow the [14.0 migration guide](docs/migration-v14.md).
Before 14.0 starts, stop every 13.x server and remove the states that 13.x
stored with Java serialization and that hold an id, a key, a name or a record
of browser authentication whose stored form 14.0 changed, or name a class with
an id, a key or a name; if you are not sure which, remove them all: see
[States that 13.x stored](docs/migration-v14.md#states-that-13x-stored).

### Fixes

- **Missing values in core records.** `HostPrincipal`, `BrowserChallenge`, the
  two capacity records and `Sha256Digest.ofUtf8` refuse a missing value with
  `IllegalArgumentException`, as their other checks do:
  - `HostPrincipal` refuses a missing subject, where it threw
    `NullPointerException`, and a missing expiry, which it kept until then.
  - `BrowserChallenge` refuses a missing subject or reference, where it threw
    `NullPointerException`. The new `BrowserChallenge.reconstitute` reads a
    stored challenge back as an `Option`: `None` where the constructor throws.
    `JdbcBrowserPersistence` uses it for the challenge columns of a ceremony
    row; a refused row is a storage failure, as before.
  - `BrowserPersistenceLimits` refuses a missing retention policy, and
    `BrowserPersistenceUsage` refuses missing limits. Both were built before,
    and the usage then threw `NullPointerException` from `warnings`.
  - `Sha256Digest.ofUtf8` refuses a missing text, where it threw
    `NullPointerException`.
- `BrowserOwnedViewPage.toString` prints the fixed text
  `BrowserOwnedViewPage(<redacted>)`, as `BrowserOwnedView` does. It printed
  the number of views, and threw `NullPointerException` for a page without
  them.
- **Region ids and purposes.** `RegionId` and `Purpose` are classes instead of
  opaque types over `String`. Their constructor checks the rule of `parse`, so
  a cast or Java code can no longer give a sensitive presentation a name that
  `parse` refuses, such as an empty one or one with a line break. A name
  equals only a name of its kind with the same text and prints its text. A
  cast from a `String` now throws `ClassCastException`. Both stay
  serializable for a state that Java serialization writes, and one read
  back from a stream is checked again; a state that 13.x wrote and that
  holds one does not read back as it was written, and 13.x cannot read one
  that 14.0 wrote.
- **The browser slot holds its reservation.** `BrowserSlot` keeps the
  ceremony, the successor and the completion deadline of the replacement that
  reserved it, as `BrowserSlotState.Reserved(predecessor, SlotReservation)`.
  It activated the successor and checked the deadline of whatever reservation
  was presented for the ceremony; a second reservation from the same admitted
  ceremony could activate its own successor. Now only the reserved successor
  activates, before the reserved deadline. A presentation that names another
  handoff, or a slot without a reservation, is `Denied` before the deadline is
  read, where a late one was `Expired`. `activateReplacement` on the fields of
  a row is public and takes no deadline; `recover` takes the slot.
  `JdbcBrowserPersistence` reads the successor and the deadline from its
  replacement row: no schema change.
- **Allowed origins are written as a browser sends them.** The new
  `BrowserOrigin.parse`, a parser of the core's own, reads each allowed origin
  in place of `java.net.URI`, and accepts it only in the form a browser sends:
  a lower-case scheme and host, a port only when it is not the default and
  without a leading zero, an IPv4 address as four decimal octets, an IPv6
  address in its shortest form. Configurations with `https://app.example:443`,
  `https://APP.example` or an IP address in a form a browser does not send,
  such as `https://0127.0.0.1` or `https://[::01]`, started and then refused
  every browser; they are refused at start now. So are, on purpose,
  `https://app.example.`, which a browser on that host sends but which is
  another origin than `https://app.example`, a label of more than 63
  characters and a host of more than 253.
  `https://host.3com`, which
  `java.net.URI` refused, is accepted. A check in the probes asks a URL
  Standard engine whether a browser sends each accepted origin of the tables
  as written.
- **A stored value that its field no longer takes reads as no state.**
  `spoonbill.state.javaSerialization` answered no state for a class whose
  serial version changed, and threw `ClassCastException` for a class with a
  fixed `@SerialVersionUID` whose field cannot hold the value that the
  stream has for it, such as a state of 13.x with a text where 14.0 has an
  id or a name. It answers no state for that too. A stream that a class refuses when it is read back
  still throws `InvalidObjectException`.
- **An unguarded page whose stored state reads as no state reloads at once.**
  The top-level state of a page without session access control could be
  there and read as no state: `javaSerialization` answers so where the read
  throws `InvalidClassException`, as for a class whose serial version
  changed, or `ClassCastException`, as for a field that cannot hold the value
  in the stream. Its attach failed, and the server answered `500` (`400` to a
  WebSocket on Pekko and Akka). A WebSocket page that had worked and
  reconnected, as after a restart, kept trying again and did not reload. A
  page that met the state at its first connection was told to reload after
  the failed request, and a WebSocket page then stayed on long polling until
  its tab closed. The page is now told to reload at once, as a page whose
  state is missing is
  ([ADR 0006](docs/adr/0006-legacy-attach-needs-stored-state.md)), and keeps
  its WebSocket; the server writes a warning. A read that throws stays an
  error: from a storage that is down, for a class that is gone
  (`ClassNotFoundException`) or for a stream that its class refuses
  (`InvalidObjectException`).
- **A heartbeat limit below 2 is refused.** `SpoonbillServiceConfig` throws
  `IllegalArgumentException` for a `heartbeatLimit` below 2. With 1 a page
  reached the limit at its first heartbeat interval and reloaded without
  ever sending a heartbeat; with 0 or less the page had no limit. The
  parameter now says what the limit counts.

### Changes

- **Host stamps, ceremony ids and capacity records check themselves.**
  `HostPrincipalStamp` refuses a missing or empty subject, one of more than
  256 characters, a negative version and a missing expiry; `CeremonyId`
  refuses a missing id. Each has `reconstitute` for values read back from
  storage, and `JdbcBrowserPersistence` reads its stored stamps and ceremony
  ids through it: a stored stamp that no principal has is a storage failure
  now. A value that the core refuses was answered as `Denied`, a NULL
  successor version was read as version 0, and an expiry text that is missing
  or no instant rolled the transaction back. `HostPrincipal` holds its stamp
  and keeps its five-argument factory. `BrowserPersistenceUsage` refuses a
  negative count, `activeViews` included. `BrowserCapacityWarning.resource` is
  a `BrowserCapacityResource`, which prints the name it had as a text, and a
  warning refuses a negative use and a limit that is not above zero.

- **One browser policy.** The cookie names, the allowed origins, the cookie
  setting and lifetime, and the logout redirect are a `BrowserPolicy`, which
  `BrowserConfiguration` and `AuthenticationCompletionConfig` each hold, so
  both check the same rules once. `CookieName` and `OriginRelativePath` check
  their texts, and `BrowserProviderScope` checks its parts in its
  constructor. `BrowserConfiguration.parse` reads the settings as texts and
  `create` takes a scope and a policy; both report typed errors
  (`BrowserConfigurationError`, `BrowserPolicyError`) whose `message` is the
  text of 13.x. `BrowserPolicyValidation` is gone: its token rule is
  `BrowserPolicy.validToken`. The rule on a logout redirect reads characters
  instead of `java.net.URI`, and refuses characters beyond ASCII and brackets
  in a query or a fragment, which it accepted. Java serialization no longer
  writes a page state that holds a `BrowserConfiguration` or an
  `AuthenticationCompletionConfig`: it throws `NotSerializableException`.

- **Device ids, session ids and view keys check themselves.** `DeviceId`,
  `SessionId` and `ViewKey` are classes instead of opaque types over
  `String`. The constructor of an id checks the rule of `fromString`, and a
  key is built from two ids, so a cast or Java code can no longer make an id
  or a key that `fromString` or `parse` refuses. `ViewKey.apply`, the `Qsid`
  constructor, `ViewFence` and `ViewOwnership` refused such a value by reading
  it again; they refuse only a missing one now. An id or a key equals only one
  of its kind with the same text and prints its text, so the key text, the
  page and the cookies stay the same. A cast from a `String` now throws
  `ClassCastException`. The three stay serializable for a state that Java
  serialization writes, and one read back from a stream is checked again; a
  state that 13.x wrote and that holds one does not read back as it was
  written, and 13.x cannot read one that 14.0 wrote. The change met its
  declared performance bar; the
  [evidence](misc/presentation-cost/evidence/2026-12-07-checked-view-ids.json)
  holds the bar, the medians, the artifact hashes and the hashes of the
  recordings of both collections.

The Lean models of `modules/core` hold these checks, with a theorem for each
and rows in the decision tables.

### Known limitations, now documented

- On Cats Effect 2 and Monix a cancellation runs the finalizer of
  `Effect.guarantee` at once, without waiting for uncancelable work, so such a
  finalizer cannot end mutual exclusion there. `Effect` and both instances say
  so; the Cats Effect 3 and ZIO instances wait.
- On a WebSocket, an unguarded page, or a guarded view that is not recovered,
  can miss a frame when its connection breaks. It then shows an older state
  after it reconnects, while its clicks run the handlers of the newer one. The
  user guide's section on connections says so; a reload brings the page back.

## 13.0.0 — 2026-12-03

Spoonbill 13.0.0 moves `spoonbill-pekko` to Pekko 2 and Pekko HTTP 2.0.1. Move
Pekko applications to Pekko 2, upgrade all Spoonbill modules together and
recompile. Applications without `spoonbill-pekko` need no code change.

- **Pekko 2.** `spoonbill-pekko` now uses Pekko 2.0.0 and Pekko HTTP 2.0.1.
  Pekko 2.0 requires Java 17 or later and is not binary compatible with 1.x, so
  applications move to Pekko 2 together with this adapter and recompile. See
  the Pekko 2.0 migration guide.
- Spoonbill WebSockets on Pekko decline `permessage-deflate`, which Pekko HTTP
  2.0 negotiates by default. Its inflate cap (256 KiB by default) would
  otherwise drop browser messages that `wsMaxMessageBytes` permits, and smaller
  limits would no longer bound the inflated allocation. The wire behaviour
  matches Pekko HTTP 1.x.
- Avocet 2.0.2, which speeds up diffing elements with many attributes.
- Every module builds with Scala 3.3.9, the version the Pekko 2.0 artifacts
  require. Published POMs declare scala3-library 3.3.9.
- **Build: sbt 2.1.2.** The repository and its consumer fixtures build with
  sbt 2. For contributors:
  - Build output moves to `target/out/jvm/scala-3.3.9/<module>/`, for example
    `target/out/jvm/scala-3.3.9/spoonbill-pekko/spoonbill-pekko_3-<version>.pom`.
  - `test` reruns only failed or changed tests; `testFull` runs all of them.
  - `export <project>/<Config>/fullClasspath` no longer prints a usable
    classpath. Use `<project>/<Config>/printClasspath`; benchmark scripts pick
    the right command for older sbt 1 checkouts.
  - `.sbtopts` passes `--server`, so `sbt` keeps the JVM launcher instead of the
    native client that sbt 2 starts by default.
  - Releases stage the signed bundle locally and publish it with sbt's built-in
    `sonaRelease`, which replaces the sbt-sonatype plugin.

### Fixes

- **JDBC maintenance after a cancellation.** A maintenance tick on a cancelable
  effect (Cats Effect, ZIO) that was cancelled between claiming maintenance and
  releasing it kept the claim, so every later tick on that provider did nothing.
  The claim, the cleanup transaction and the release are now uncancelable.
  Present since 11.1.0.
- **JDBC lanes with a throwing Future instrumentation hook.** With
  `Effect.future(FutureInstrumentation(continuation = Some(hook)))` and a hook
  that throws, an operation could leave its admission lane entered, so
  `close()` never completed, or finish it while its transaction still ran.
  Maintenance could also keep its claim, or queue a second cleanup beside a
  pending one. Each lane and the maintenance claim are now released when the
  admitted transaction settles, also when submitting it was interrupted.
- The browser-authentication example's memory adapter refuses sensitive access
  with `SessionAccessDenied`, as the JDBC adapter does.
- Contributors: the release job uses the build's repository override and checks
  package boundaries before the signing key is imported; CI compiles the Pekko
  HTTP example; `flake.lock` no longer lists the removed `gitignore` and
  `sbtix` inputs.

## 12.0.0 — 2026-12-03

Spoonbill 12.0.0 changes packages and value types, service and JDBC ownership
configuration, and the PostgreSQL browser-authentication schema (V8). Upgrade
all Spoonbill modules together and see the [migration guide](docs/migration-v12.md).

- **PostgreSQL schema upgrade.** Drain all 11.x instances and retention workers
  before applying V8. The migration renames browser-auth columns and preserves
  existing sessions, snapshots and references under the new view keys. Fresh
  installations can call `initialize`. See the [upgrade and rollback procedure](docs/migration-v12.md#postgresql-browser-authentication).

- **Breaking JDBC API change.** `JdbcBrowserPersistence` replaces its `host`,
  `ownership` and `concurrentChecks` constructor arguments with `JdbcOwnershipMode[P]`.
  - For a single owner, pass `Exclusive(host)` or `Exclusive(host, Some(checks))`.
  - For shared views with ordinary host resolution, pass `Shared(host)`. Earlier
    versions automatically used held resolution when a `SharedViews` host implemented
    `JdbcHeldHostSessions`. Migrate that configuration to `SharedHeld(heldHost)` to
    preserve `lockResolution`, `onAcceptedAt`, and any idle refresh in that hook.
    `Shared(heldHost)` uses only ordinary `resolve` for authenticated checks.
    Replace `JdbcBrowserPersistence.sharedViewsWithConcurrentChecks` with
    `SharedHeld(heldHost, Some(checks))`.
  - Use the provider for session operations, its `transact` method for protected
    writes, and `projectedSnapshots` for inline projections. The public
    `JdbcBrowserSessions` constructors and v3 methods are gone, including `activate`,
    `authorize`, `authorizeIn`, `captureExistingSlotGeneration`, `claimExistingView`,
    `claimView`, `delivery`, `logout`, `openSlot`, `prepare`, `releaseView`, `revoke`,
    `snapshots`, `validate` and `validateView`. This also removes `DeliveryPermit`,
    `HostSnapshotIdentity`, `JdbcViewSnapshots`, and `JdbcAuthError`.
  - `JdbcBrowserClock`, `JdbcAuthException`, `PreparedBrowserSession`, `PreparedReceipt`,
    `ActiveBrowserSession`, `HostSessionHooks`, `HostSessionAuthorization`, `JdbcViewFence`
    and `JdbcBrowserAuthorization` are internal. Use `JdbcBrowserPersistence.initialize`
    for schema setup. It propagates the driver's `SQLException` on DDL failure.
    Storage failures from `release`, `maintenance`, `close`, and the host callback's
    `tx.now` use the public `OperationProtocolException`. Clock and reservation
    failures during capacity sampling return `Left(BrowserFailure.Settlement(...))`.
  - Inline snapshot reads and writes now report `AccessDenied` for expired authority
    and `StaleOwner` for a missing view, matching reference-backed snapshots.

- Breaking: no two modules that an application can install together share a
  package. Each module that shared one now has packages of its own:
  - `spoonbill-core` moves from `spoonbill.auth`, `spoonbill.security` and
    `spoonbill.sensitive` to `spoonbill.core.auth`, `spoonbill.core.security`
    and `spoonbill.core.sensitive`. The runtime keeps the old package names
    for its own types. Code that imports `spoonbill.auth.*` and uses a core
    type such as `BrowserConfiguration`, `HostPrincipal` or `CeremonyId` also
    imports `spoonbill.core.auth.*`.
  - The sockets of `spoonbill-http` move from `spoonbill.effect.io` to
    `spoonbill.http.io`. `FileIO` and `JavaIO` stay in `spoonbill.effect.io`.
  - `spoonbill-standalone` moves from `spoonbill.server` to
    `spoonbill.standalone`. `buildServer` is a member of that package, so after
    `import spoonbill.standalone` the call `standalone.buildServer(...)` stays
    as it is. `SpoonbillApp` is `spoonbill.standalone.SpoonbillApp`.
  - The objects `spoonbill.fs2` and `spoonbill.scodec` become packages of the
    same name. `import spoonbill.fs2.*` and `import spoonbill.scodec.*` stay
    as they are.

  CI refuses a package that two such modules share. The modules for Cats
  Effect 2 and 3, ZIO 1 and 2, their streams and fs2 are alternatives: an
  application installs one of each pair, so the two may share packages.
- Breaking: the package `spoonbill.security.store` is removed. Its in-memory
  reference store `InMemorySecurityStore`, the three store traits
  `BrowserSessionSlotStore`, `ViewOwnershipStore` and
  `OperationAuthorizationStore`, and their record, error and limit types had
  no caller in the library: the browser persistence providers and the
  operation transactions keep their own records. `GrantDefinition` and
  `InvocationStatus` move to `spoonbill.core.security`, next to the
  `OperationAuthorization` that they describe.
- Breaking: one SHA-256 digest type, `spoonbill.core.security.Sha256Digest`,
  replaces `RequestDigest`, the JDBC module's `Digest256`, and the raw
  `Vector[Byte]` hashes of the browser models: the `bindingKey` of
  `BrowserAuthorityStamp` and `BrowserCeremonyRecord`, the `credentialHash` of
  a replacement's predecessor and successor, and `BrowserCeremony.browserKey`.
  A digest holds exactly 32 bytes, never prints them and compares in constant
  time, so the core decisions no longer compare such hashes with `==` on a
  byte vector, and no longer check their length. `RequestDigest.fromBytes` and
  `Digest256.fromBytes` become `Sha256Digest.fromBytes`.
- Breaking: `BrowserConfiguration` has a private constructor. Build one with
  `BrowserConfiguration.create(...)`, which takes the same parameters and
  defaults and returns the configuration or one message for each broken rule;
  `errors` is removed, since every configuration is now valid. The cookie,
  origin and logout rules live once, in `spoonbill.core.auth.BrowserPolicyValidation`,
  which `AuthenticationCompletionConfig` checks too, so its messages change
  wording. The same object holds the syntax of binding and session tokens,
  which every route and both providers now read from there.
- Breaking: one slot model, `spoonbill.core.auth.BrowserSlot`, replaces
  `BrowserReplacementSlot` and `spoonbill.core.security.BrowserSessionSlot`.
  A slot has a generation, the current session and the pending replacement;
  it decides ordinary activation (`activate`), replacement (`reserve`,
  `activateReplacement`), logout and expiry (`retire`), and whether captured
  authority still holds (`holds`). A refusal is a `BrowserSlotError`:
  `Denied`, `Expired`, or `Exhausted` at the last generation, which used to be
  `Denied` for a replacement. Build a slot with `BrowserSlot.initial` or read
  one back with `BrowserSlot.reconstitute`, which refuses values that no slot
  can reach; the constructor is private. Both providers use the slot model
  for browser session transitions. `BrowserSessionSlot` had no caller, and its
  types `SlotBinding`, `PendingActivation`, `ActiveSlotSession` and `SlotError` and
  the identifiers `BrowserSessionSlotId`, `BrowserBindingId`, `CompletionId`
  and `CookieNamespace` are removed with it.
- Breaking: the ceremony record, the replacement reservation and the
  operation grant are valid by construction. Their constructors are private to
  their packages and check every value; outside, build them with the
  factories:
  - `BrowserCeremonyRecord.begin(...)` starts a ceremony, and
    `BrowserCeremonyRecord.reconstitute(...)` reads one back. It refuses a
    missing or out-of-range value, a begun record with a challenge and a
    challenged one without.
  - `BrowserReplacementReservation.reconstitute(...)` reads back a reservation
    that `prepare` could have built: a committed ceremony, the facts that
    `prepare` checks apart from the clock, and a deadline no later than the
    ceremony's and the successor's. A missing successor or predecessor used to
    make the slot and `recover` throw.
  - `OperationAuthorization.create(definition)` issues a grant,
    `burnedConditional(definition)` records a conditional attempt reconciled
    before it was prepared, `reconstitute(...)` reads a grant back and refuses
    a missing value, and `matchesDefinition(definition)` tells whether a grant
    was issued from a definition. Every grant transition that takes an
    invocation id refuses a missing one with the new
    `OperationAuthorizationError.MissingInvocation`, before any other check,
    and `BrowserCeremonyRecord.bind` denies a missing challenge.

  The PostgreSQL provider reports a stored record that the factories refuse
  as a storage failure.
- Breaking: a view fence names its view by the view key: `ViewFence(view,
  ownerId, epoch)` takes a `ViewKey` where it took a `ViewSessionId`, a UUID
  that the runtime derived from the key, and `ViewSessionId` is removed. The
  fence's constructor checks its fields; its epoch is at least 1, since an
  owner holds a view only after an acquisition. `ViewKey.parse` reads a stored
  key back and accepts exactly the keys that `ViewKey(...)` builds. The
  PostgreSQL provider reads a stored replacement's view id and owner epoch
  through these rules, so a view id that is no key, such as the colon form of
  earlier releases, or an epoch below 1 is a storage failure at every step
  that reads the row. The presentation store refuses a claim whose fence names
  another view (`WrongView`), also the first claim of a view.
- Breaking: `ViewOwnership` holds the view key and the digest of the binding
  that the view belongs to, and is valid by construction: build an unowned one
  with `ViewOwnership.create(view, binding, floor)` or read one back with
  `reconstitute`. Both providers use `ViewOwnership.firstClaim` to give an
  absent view its first owner at the provider's epoch floor. Claiming an
  existing view requires its binding (`OwnershipError.WrongBinding`) and an
  owner (`OwnershipError.MissingOwner`), and advances the epoch. A release
  raises the epoch below `Long.MaxValue` and clears the owner at the last
  epoch, where it used to fail with `EpochExhausted`. The released fence can
  no longer be used. `ViewOwnership.unowned` is removed.
- When a binding's current session expires at the last slot generation,
  maintenance keeps its fence, releases its view owners and continues
  reclaiming other bindings. Direct JDBC callers can also release a view at
  its final epoch with the matching owner and fence.
- Breaking: the device id and the session id are types of their own,
  `spoonbill.core.security.DeviceId` and `SessionId`, instead of the `String`
  aliases in `spoonbill.state`. `DeviceId.fromString` accepts 1 to 128 ASCII
  letters, digits or `._~-`, `SessionId.fromString` 1 to 60 of them but not
  `.` or `..`; both return `None` otherwise, and `value` gives the string.
  - `Qsid` takes the two types and its constructor checks both ids again, as
    `ViewKey` does.
    `Qsid.of(deviceId, sessionId)` builds one from strings known to be valid,
    such as literals, and throws `IllegalArgumentException` otherwise.
  - The seven session routes (long-polling publish and subscribe, form data,
    file info, download and upload, and the WebSocket) check the session id of
    their path. One that breaks the rule matches no session route, as a
    request without a device id does.
  - An `IdGenerator` returns the two types. `IdGenerator.default` throws
    `IllegalArgumentException` for a length that no id may have.
  - A view has one key, `ViewKey`: the device id's length, a comma, the device
    id and the session id, at most 192 characters. The in-memory state storage,
    the default `key` of `StateStorage.fromRepository` and both browser
    authentication providers use it. V8 converts the old PostgreSQL keys.
    Hosts using the old repository default (`<device>-<session>`) must
    migrate their records or supply a custom [repository key](docs/migration-v12.md#repository-backed-state).
  - Development mode names a view's session directory and render file by the
    SHA-256 digest of its key in lowercase hex, since a file system may fold
    case or drop a final period. It finds no file from before. After the
    upgrade, reload the pages that were open in development mode: with a
    custom `key` a page's state is still found while its render file is not,
    and the page would attach to a render that it does not show.
- Breaking: the browser binding and the session token are types of their own,
  `spoonbill.server.BrowserBindingSecret` (new) and `BrowserSessionToken`,
  wherever the runtime passes them: the provider methods `capture`,
  `inspectPrincipal`, `deliver` and `logout`, `BrowserCapabilityScope.identity`,
  `BrowserReplacementRequest`, and the `deliver`, `logout` and `activate`
  callbacks of `AuthenticationCompletionConfig` and
  `AuthenticationReplacementConfig`. A binding cannot be passed as a token, or
  a token as a binding.
  - Both are built by `fromString`, which accepts a token text (43 URL-safe
    Base64 characters) and returns a message otherwise; the constructor checks
    the text too. Both are redacted, and neither a Product nor serializable.
  - Two parses of the same cookie are equal: equality compares the SHA-256
    digests in constant time. `digest` is that digest.
  - The one public Scala API for a secret's text is
    `spoonbill.auth.BrowserSecretAccess.reveal`, for a provider or a provider
    decorator that must hash it with its own scheme. Application code never
    needs it. The token's `value` is gone; only Spoonbill could read it.
  - The providers no longer check the text of a binding or a token, since the
    type does: a text that is no token is refused where it is parsed. A
    missing (null) binding or token is refused as `Denied`, before any change.
  - Concurrent checks take turns by the binding's digest instead of its text.
  - Logout receives the session token when the session cookie holds one. A
    session cookie that is no token arrives as `None`, so logout stays
    binding-wide; the callback used to receive the cookie's text.
- `SpoonbillServiceConfig.sessionMode` replaces `stateStorage`,
  `sessionAccessControl`, `authenticationCompletion` and
  `browserSecurityInstallation`. Choose the mode when building the service.
  - `SessionMode.Legacy()` is the default and allocates storage per service.
    Pass `SessionMode.Legacy(Some(store))` to supply storage.
  - `SessionMode.CustomGuard(access, completion, bootstrapStorage)` accepts
    optional completion settings and bootstrap storage. The service removes
    a view's bootstrap state on teardown and retries failed removal before
    restoring the view.
  - Replace `browser.configure(config)` with
    `sessionMode = SessionMode.BrowserAuth(browser.bundle())`. The coordinator
    issues a `BrowserSecurityBundle` containing its access control, completion
    settings and presentation store. `BoundedPresentationStore` implements
    `PresentationStore` directly. Call `exists`, `create` and `get` on the
    store in place of its removed `storage` adapter. The coordinator retires
    state through fenced leases, and the host closes the coordinator,
    including on startup failure.
    Both guarded modes require enabled, uncompressed WebSockets.
- Pass the coordinator's `reporter` to the `BrowserAuthentication` constructor.
  Its default is `Reporter.PrintReporter`. To direct coordinator and service
  diagnostics to the same destination, supply the same reporter to both.
  Repeated provider refusals are reported at counts 1, 2, 4 and subsequent
  powers of two for each operation and reason. Browser-facing denials still
  omit provider details.
- The deprecated authenticated overloads of `BrowserAuthentication.begin`,
  `resume` and `recover` are removed. Ordinary sign-in uses the
  `PublicActionContext` methods. For an authenticated replacement use
  `beginReplacement`, `resumeReplacement` and `recoverReplacementOutcome`.
  Exhaustive matches on `BrowserReplacementAvailability` must now handle
  `AlreadyActive`. A valid successor cookie can recover with or without the
  ceremony ID after activation while the linkage and authority remain valid.
  The pending-handoff probe returns false in that case.
- The following optional arguments now use `Option`. Wrap supplied values in
  `Some`, and omit optional arguments or pass `None` to use their defaults.
  - `Request.renderedCookie` is an `Option[String]`. An absent Cookie header
    reads as `None` and a present empty one as `Some("")`. The HTTP/1.1 writer
    omits both.
  - `StateManager.cached` and `serialized` take optional `onWrite` and
    `onDelete` callbacks. `Stream.unfold` takes an optional `doCancel`.
  - `HttpClient` takes an optional name, blocking executor and channel group.
    The channel group is also optional on `HttpServer`, `RawDataSocket`,
    `ServerSocket` and `standalone.buildServer`. The server configurations on
    `SimpleAkkaHttpSpoonbillApp` and `SimplePekkoHttpSpoonbillApp` are optional.
- Trusted callers of the memory and JDBC browser transactions receive
  specific refusals. A missing preparation returns `NotPrepared`, a conflict
  returns `CapacityOrConflict`, and a denied host check returns `HostDenied`.
- New module `spoonbill-auth-testkit` (package `spoonbill.auth.testkit`): the
  provider-independent laws of browser persistence
  (`BrowserPersistenceConformance`, `BrowserReplacementConformance`) and their
  fixture contract, which the tests of both providers run. They used to be test
  sources that each provider's test project compiled in, in `spoonbill.auth`.
- Fix: two views with different ids could share one state storage entry and
  one development render file, since both keys joined the ids with a hyphen:
  device `a-b` with session `c` and device `a` with session `b-c` gave the same
  key, so removing one view's state removed the other's. In development mode
  the render file of a session id ending in `.invalid` was also the marker of
  another session's render file, which then could not be restored, and on a
  file system that folds case two sessions whose ids differ only in case
  shared their files.
- Fix: the PostgreSQL provider reads a ceremony's four challenge columns
  together. A missing version used to read as version 0, and a missing
  reference rolled the transaction back; both are now a storage failure.
- Fix: every run of the effect that `toSpoonbill` returns for an fs2 stream
  converts the stream anew. A second run used to give the stream of the first
  run again, which had ended. Two runs at the same time fed one queue, so one
  consumer got the values of both.
- Fix: `toSpoonbill` for an fs2 stream tells its consumer when the stream was
  cancelled before its end. The consumer gets the emitted values, then every
  `pull` fails with a `CancellationException`. Such a `pull` used to stay
  pending for ever. An effect of the stream that cancels itself cancels the
  stream only with fs2 3.2.13 or later; an older fs2 never ends such a stream.
- Fix: `InMemoryBrowserPersistence` erases an ordinary login's delivery
  material at its last permitted delivery, as the JDBC provider does. Such
  material used to count toward the `deliveryMaterials` limit until its
  deadline. A cookie that was already delivered can still be activated until
  that deadline.
- Fix: the core decisions refuse a missing (`null`) input instead of throwing
  out of their `Either` or `Option`. `Sha256Digest.fromBytes(null)` is
  `InvalidLength`; `BrowserSlot.reserve` and `activateReplacement` deny a
  missing reservation; `OperationAuthorization.burnedConditional` is `None`
  for a missing definition or one with a missing value; a replacement's
  `prepare` denies a missing ceremony or deadline, and `recover` a missing
  observation or credential option. A missing time is never before a
  deadline, so each decision answers as it does once its deadlines have
  passed. `SensitivePresentation.prepare` refuses a missing binding or part of
  one (`WrongBinding`), purpose (`InvalidName`) or time (`InvalidDeadline`)
  instead of storing it or throwing, and its constructor checks the same
  rules. `SensitivePresentation.clear` and `OperationAuthorization.create`
  take trusted input, so they throw `IllegalArgumentException` for a missing
  reason or definition, as `BrowserCeremonyRecord.begin` and
  `ViewOwnership.create` do.

  A host can see one change: a sensitive presentation whose audience (from the
  `SensitiveAccess` policy), region or purpose is missing now fails with an
  `IllegalArgumentException` that says what the presentation needs. A missing
  audience used to be disclosed, and a missing region or purpose answered
  `Uncertain` without sending the payload.
- With the default Future instance, extension delivery no longer observes a
  callback whose Future has already succeeded, and allocates about a quarter
  of the bytes per notification it used to. See the
  [benchmark results](misc/extension-contention/README.md#settling-lane-steps-that-have-already-succeeded).

## 11.1.0 — 2026-11-26

This release reduces the database round trips of JDBC authority checks.
Applications upgrading from 11.0.1 keep their database schema; every change is
an opt-in, and the existing behavior stays the default.

- `JdbcIsolation.readCommittedOnCheckout(source)` certifies that a pool
  establishes `READ COMMITTED` on every checkout. Spoonbill's transactions on
  a certified source skip the isolation setter, which the PostgreSQL driver
  sends as one `SET` per transaction. See
  [JDBC deployment](docs/browser-authentication.md#jdbc-deployment-and-credential-custody).
- A host that implements `JdbcHeldHostSessions` lets a `SharedViews` check of
  an authenticated view resolve the host once and decide every deadline at one
  durable clock checkpoint, sampled under the clock row lock after the check's
  last wait. Such a check used to resolve the host twice and commit five
  checkpoints. Other flows and hosts without the capability are unchanged.
- `JdbcBrowserPersistence.projectedSnapshotsIfChanged` is
  `projectedSnapshots` whose queued top-level write saves nothing when the
  encoded projection is unchanged: one provider transaction checks the view
  and reads its snapshot revision, instead of a check followed by a save. See
  [Clustered browser authentication](docs/clustered-browser-authentication.md).
  `BrowserPersistence.guardedWriteObservations` is the provider capability
  behind it; it defaults to `None`, and a provider decorator can forward it.
- `JdbcBrowserPersistence.sharedViewsWithConcurrentChecks` lets the checks of
  authenticated `SharedViews` views run concurrently under the shared realm
  lock, with a `JdbcHeldHostSessions` host and a reserved clock source.
  Writers and every other check keep the exclusive lock. The
  `concurrentChecks` constructor parameter still refuses `SharedViews`. See
  [Concurrent authority checks](docs/browser-authentication.md#concurrent-authority-checks).
- `BrowserPersistence.checkConcurrency` and `BrowserCheckConcurrency` are
  public, so a provider decorator can forward the inner provider's
  concurrent-check setting to the coordinator. Only Spoonbill's providers
  create the setting.

## 11.0.1 — 2026-11-25

This patch reduces work during extension delivery. Applications upgrading
from 11.0.0 can keep their extension code and database schema.

- Writers skip a queue check when a worker already owns the delivery lane.
- Each handler reuses the notification from its most recent state callback
  to supply the last state to `onDestroy`, avoiding a per-handler allocation
  on state delivery. See the [benchmark results](misc/extension-contention/README.md#recording-the-last-state-received-by-each-handler).

## 11.0.0 — 2026-11-24

Spoonbill 11.0.0 changes the extension contract, Future effect instances
and stream behavior. See the [migration guide](docs/migration-v11.md).

- **Breaking:** Replace direct construction or subclassing of `Effect.FutureEffect`
  with a built-in instance or a composed `Effect[Future]`, and recompile the
  consumer. See [Future effect instances](docs/effect-future-instances.md).
- `Hub` applies lossless backpressure at its configured capacity. Akka and
  Pekko fanout publishers buffer up to 128 elements per subscriber.
- `Stream.sort` preserves FIFO order up to the per-rack capacity (default 128).
  Overflow fails all racks with `StreamSortOverflowException`. `Stream.buffer`
  drains accepted data before reporting upstream completion or failure.
- `toSpoonbill` on an fs2 stream passes a failure of that stream on. The
  consumer gets the values that the stream emitted, then every `pull` fails
  with the stream's error. Such a `pull` used to stay pending for ever.
- `AsyncResourcePool.use` returns a managed loan when the callback fails or
  is canceled.
- `toSpoonbill` on a ZIO stream passes a failure of that stream on, with
  ZIO 1 and with ZIO 2. The `pull` that meets the failure and every later one
  fail with the stream's error. Such a `pull` used to report a normal end.
- `toSpoonbill` on a ZIO 2 stream keeps what the stream owns until the stream
  ends or fails or the result is cancelled, and releases it then. It used to
  release nothing. `cancel` admits no new pull and interrupts the pull that is
  under way; a `pull` after `cancel` ends with `None`. Every pull now runs in
  a fiber of the bridge, with the `FiberRef` values of the consumer. What
  dies in a pull or in a finalizer is not forgotten: every later `pull` dies
  with it, also after `cancel`. `cancel` dies with what died in the closing
  and in the pull that it interrupted. A fiber that the stream forks outlives
  `cancel`, unless the stream forks it in its scope.
- Graceful `Queue.stop()` releases blocked producers and drains accepted values.
  A late fanout subscriber in Akka or Pekko receives `onSubscribe` followed by
  `onError` when registration is refused.
- `Queue.fail` releases the producers that wait in `enqueue` on a full queue.
  An `enqueue` that had to wait completes normally after the failure and its
  value is not accepted, as after `stop` or `close`. This also holds when a
  drain makes room before the producer runs again. Such an `enqueue` used to
  wait until the queue was stopped, closed or drained with `dequeueAll`, and
  for ever without one of these; after a drain it still put its value in the
  buffer. An `enqueue` that starts on a failed queue takes its value while
  there is room and returns at once when the queue is full. `offer` and
  `canOffer` behave as before.
- Idle pool cleanup retains failed close attempts for retry. Canceling the
  cleanup caller leaves any close already in progress owned by the pool.

- **Breaking:** `Extension.Handlers.onDestroy` takes the last state:
  `onDestroy(lastState)`. The view is closed before it runs, so the access
  cannot read the state there.
- **Breaking:** `Extension.apply`, `pure`, `managed` and `managedF` take a
  name. Failure reports use it.
- **Breaking:** `onState` is called first with the state the view has when
  delivery starts. States that were written before that are folded into this
  call: only the newest one is delivered. Extensions that replay the first
  state in `setup` must drop that code.
- **Breaking:** `setup` runs for one extension at a time, in registration
  order, with a 10-second bound in every session mode. A failed `setup` fails
  the attach: the view is closed, and the extensions that are already set up
  are destroyed. A legacy session used to log the failure and run without that
  extension, and a `setup` that never completed left the session without
  cleanup.
- **Breaking:** a legacy session completes its connection after the last
  `setup`, as a guarded session does. A `setup` that waits for the browser
  (an `evalJs` result, a property read, a callback from the page) can no
  longer complete, and the WebSocket opens after the last `setup`.
- **Breaking:** the callbacks of a view run one at a time. `onDestroy` runs
  last, once, in reverse setup order in every session mode.
- **Breaking:** with ZIO, each callback runs in a fiber of its own. Work that
  a handler starts with `.fork` is interrupted when the handler returns; use
  `.forkDaemon`.
- Fix: a failed `onState` or `onMessage` no longer stops delivery to every
  extension for the rest of the session. It is reported with the extension's
  name, and delivery continues. A handler that is interrupted or cancelled is
  treated the same.
- Fix: with a lazy effect, a state written during `setup` is no longer missed.
- Fix: `transitionForce` fails with `SessionAccessDenied` when the view closes
  before the change was rendered. It used to stay pending for ever.
- Fix: a legacy attach that fails for a reason other than an invalid saved
  render context frees its session entry. Later attaches of that session used
  to wait without an end.
- Fix: a guarded attach that is cancelled (cats-effect, ZIO) cleans up after
  itself: the view is closed and its attachment is released. It used to keep
  both. A cleanup that has started is not cancelable any more, so a
  cancellation waits until it is done.
- `onDestroy` starts in a task of the execution context, like `onState` and
  `onMessage`. With `Future` it could run on the timer thread of the service,
  which serves the timers of every view.
- Add `Extension.Handlers.partial`, which takes partial functions and ignores
  a state or a message that is not matched. `Handlers.apply` no longer has
  `null` defaults: a `null` callback is rejected when the handlers are built.
- Add `Extension#imapState`, which runs an extension that is written for a
  part of the state inside an application with a larger state.
- A view without extensions pays nothing for the extension runtime. With
  extensions, a guarded session still makes one authority observation per
  delivered state and per message, whatever the number of extensions. A
  guarded session with snapshots or reconstruction makes one more observation
  per attach, for the attach state. `ExtensionCostSpec` pins these numbers.
- Extension delivery no longer runs on the thread that writes the state or on
  the thread that completed the previous callback, and it is stack-safe under
  a backlog.
- Internal: `ApplicationInstance.stateStream` and `messagesStream` are
  removed, without a replacement outside the `spoonbill` package.
- Internal: `AsyncTable.settled` completes when a key is no longer being
  filled.

- **Long polling resumes after a failed poll.** A long-polling page keeps its
  bridge, its view and what the user typed when a poll fails, and polls again
  after the reconnect back-off. Every poll and message names the page (a
  UUID that the page makes) and the last frame that it applied:
  `?page=<id>&seen=<n>`. The server answers `seen=n` only with frame `n + 1`
  of the view that this page owns, names its number and the DOM revision
  after it in the headers `spoonbill-frame` and `spoonbill-dom`, and keeps
  the frame until the page confirms it. A poll waits `longPollingWait` (new,
  15 seconds by default, at most half of `sessionIdleTimeout`) and is then
  answered with `204`; the Akka and Pekko poll routes raise their request
  timeout above that wait. A click or a custom
  callback made on an older display than the view's runs no handler and is
  counted in `obsolete-browser-events`; a history event is always handled.
  The page reloads only when its view is gone or an answer does not fit;
  `408` and `429` are failed polls. The connection-lost notice shows from the
  second failed poll in a row until the next answer. A message that no view
  can take is answered with `410`. Only a DOM patch must apply: another
  frame that throws is delivered once, as on a WebSocket.
- On long polling the heartbeat goes on while the link is interrupted. A
  heartbeat that cannot be sent is a failed poll, so a link that hangs shows
  the notice; heartbeats that the server takes and does not answer give one
  re-poll, then a reload through the reload guard. A heartbeat that fails
  gives that re-poll back, and a heartbeat that is written off gives up its
  request. The first message that the server takes while the link is
  interrupted replaces a poll that hangs or waits out its back-off at once;
  the poll that it starts waits for its answer. A WebSocket
  of a session whose view a poll owns gets the reload frame.
- A framework reload of an unguarded page happens at most once in 30 seconds
  for a tab, on both transports. A second one shows the connection-lost
  notice and waits for the end of that time; meanwhile the page sends,
  polls and reconnects nothing. Without `sessionStorage` the page reloads at
  once.
- **A missing stored state means reload.** An unguarded attach whose stored
  state is missing no longer builds a state from its bridge request, which
  matches no route and gave the view of the default route. The page is told
  to reload, on a WebSocket and on long polling, and is rendered again from
  its own address. `missing-state-reloads` counts these reloads.
  [ADR 0006](docs/adr/0006-legacy-attach-needs-stored-state.md) records the
  decision, its cost and when to revisit it.
- The stored state of an unguarded page that no view claimed within
  `sessionIdleTimeout` is removed at a later render, and the state of an
  attach that failed before it had a view is removed at once. Only the
  built-in default storage, which is local to the process, removes anything:
  a storage over a repository and a storage that an application wrote are
  never asked to delete.
- An attach that failed and was rolled back no longer fails the attaches of
  that session that come after it.
- A long-polling view whose frames end, or whose input fails (a message that
  it cannot read), retires at once, and its page is told to reload. Before,
  it lived until its idle timeout and handled nothing.
- An unguarded attach is one effect from the claim of its fresh-page record
  to its end. A storage whose `exists` throws, instead of failing its effect,
  no longer leaves a long-polling entry without a view, whose polls only got
  `204`; with cats-effect and ZIO a cancelled WebSocket attach no longer
  leaves a stored state without its record or a view.
- The cleanup of unclaimed pages steps every record that it took, also when
  a removal fails and its report throws. An attach that failed before it had
  a view keeps its own error when the removal of its state fails too.
- cats-effect: `Effect.promise` can be cancelled also with cats-effect 3.5 or
  newer, where `IO.async_` cannot be cancelled while it waits. A long poll
  whose request is cancelled leaves its wait there too.

- Fix: the browser client keeps one connection at a time. A
  `Spoonbill.connect()` while an attempt is pending, or while a WebSocket is
  connecting or open, starts nothing; while a WebSocket is closing it
  reconnects when the close has ended, with a new bridge. A WebSocket is
  closing until its close handler has applied the last frame that arrived and
  has torn the bridge down. An explicit
  `connect()` also turns automatic reconnect back on after `disconnect()`. A
  new transport closes the one it replaces. Two quick calls used to open two WebSockets, and a call on an
  open connection opened a second one, whose view announced its listeners to
  the same page, so a click went out twice.
- Fix: `Spoonbill.disconnect()` stops long polling. The poll that waits is
  given up and the page sends nothing more, but it keeps its bridge and its
  view: a later `Spoonbill.connect()` goes on with the same page and the
  frame that it applied last, and the page reloads only if its view has
  ended meanwhile. `disconnect(true)` polls again after 200 ms. The heartbeat
  pauses too and starts over afterwards, so a paused page never reloads for
  missing replies. If the user navigated during the pause, `connect()`
  reloads the page at its new URL, since the server never heard of it; also
  when the application's own `popstate` listener paused the page after Back
  had changed the URL. On resume, the client makes one POST attempt for each
  reply it kept during the pause, including an `evalJs` result. If the reply
  fails to reach the server, the RPC can time out. The client drops user
  events during the pause. A notice that showed before the pause hides at the
  first answer after it, and answered re-polls do not grow the reconnect
  back-off. The page used to go on polling and applying frames.
- Fix: a click right after Back no longer runs the handler of the route that
  the user left. An unguarded view confirms each navigation once the render
  of its route has published the patch and the handlers, with the procedure
  that completes a guarded navigation (24), and its first frame says that it
  does. Until then the page drops its user events, on long polling and on a
  WebSocket; history events, heartbeats and replies to the server go on, and
  the page keeps its document and what the user typed. A navigation that the
  page makes before that first frame waits for it. On long polling a history
  event is posted only after the answer to the one before it, so Back and
  Forward reach the view in order, and only a `200` counts as taken; a
  confirmation proves a navigation also when the answer to its POST is lost.
  The render that publishes the route sends its URL with the number of the
  navigation, and confirms the navigation once its patch is published, so the
  URL and the confirmation belong to the display that the page shows. While a
  navigation waits, the page skips the other URLs that the server sends; the
  numbered one takes the entry that the user chose. So the tab keeps its
  entries and shows the server's form of the URL, and a path that the router
  does not route keeps its URL. The render sends no other URL frame, so an
  older client changes its URL once, as before. A history POST that fails or
  has no answer within the deadline of a poll makes the page reload at the
  URL that it shows, and so does a confirmation that does not come within a
  second such deadline, counted from the answer (on a WebSocket, from the
  history event). A paused page, and one that its user disconnected with
  `Spoonbill.disconnect()`, also while its socket still closes, reload at
  `connect()`; only a pause gives a navigation more time. A page whose socket
  is lost while a navigation waits reloads at its URL instead of connecting
  again. A route that fails on the server, or whose render fails, a denial
  too, retires the view: it runs no more routes, handlers, callbacks, timers
  or delays, and its page reloads. On long polling the click used to reach
  the server before the history event, and on both transports it could be
  handled before the new route was published.
  [ADR 0007](docs/adr/0007-navigation-confirmation.md) records the rule, its
  cost and what a redesign has to keep.
- Fix: Back or Forward to an entry that the page did not push, the first entry
  of the document above all, sends the path and the query of that entry. It
  used to send the path that the page had at its start, without the query,
  so the server routed `/orders?stage=1` as `/orders`.
- Fix: rendering the current route preserves the tab’s Forward entry and URL
  fragment when the router sends a raw Unicode path such as `/café/1`. A
  change to the query still updates browser history.

**For deployments.**

- The long-polling protocol changed on both sides. A long-polling page that
  an earlier version rendered is told to reload when it reaches a server of
  this version.
- A page waits for the confirmation of a navigation only when its view says
  that it confirms navigations; a navigation that it makes before the first
  frame of its view waits for that frame. An older page ignores the flag, the
  confirmations and the number that a view adds to the URL of a navigation.
  So during a rolling deploy a page and a view of two versions work together,
  as before for the race of a click with Back.
- With `StateStorage.fromRepository` the retirement of a view removes its
  row, so every reconnect after a closed WebSocket now reloads the page. With
  the default storage a page reloads after a restart of the server. With
  several servers that share no repository and have no sticky routing, a page
  reloads until its render and its attach meet on one server. Watch
  `missing-state-reloads`; ADR 0006 says what a redesign has to keep. It
  counts the reloads where the storage was asked: a WebSocket attach, and the
  first poll of a page that this server rendered. A long-polling page after a
  restart of the server, or on another server, is told to reload before that,
  for its missing fresh-page record, and is not counted.

## 10.0.1 — 2026-11-12

Upgrade all Spoonbill modules together to `10.0.1` and align explicit Avocet
dependencies with `2.0.1`. This patch adds no database migration beyond the V7
schema required by 10.0.0. See the
[patch upgrade notes](docs/migration-v10.md#upgrading-from-1000-to-1001).

- Upgrade the rendering dependency to Avocet 2.0.1. `CssValue` rejects CSS
  comment delimiters outside quoted strings; valid math expressions and quoted
  literals remain supported. Review values that previously relied on comments.
  Use `CssValue.trusted` only deliberately in a context known to accept the value.
- Fix preset-id registration of text after a keyed element. With
  `presetIds = true`, the client read the `k` attribute as a string, so a text
  node after an element with `k="1"` was registered as `…_11` instead of `…_2`.
  Its first patch then appended a duplicate text node and left the stale one in
  place. Default ids were unaffected. Found by the real-service renderer
  acceptance runner (Avocet F2).
- Add the real-service renderer acceptance matrix to CI: long names,
  collision-prone names, encoding and the first patch, each with default and
  preset IDs in Chromium and WebKit. The runner includes a name-truncation fault
  probe and checks the upgraded Avocet dependency through the assembled client.

## 10.0.0 — 2026-11-09

This release adds portable UI recovery: opt-in external storage of snapshot
payloads behind provider-published references. Existing inline PostgreSQL snapshots stay the default. Every JDBC
deployment applies the forward V7 migration after V4, V5 and V6 and drains older
serving, writing and retention binaries first; see the
[V7 procedure](docs/request-admission-lifecycle.md#postgresql-v7-snapshot-references-migration).
Upgrade every Spoonbill module together and recompile consumers against Avocet
2.0.0; follow the [10.0 migration guide](docs/migration-v10.md).

- Upgrade the rendering dependency to Avocet 2.0.0, including its SSR escaping,
  name validation, diff correctness and buffer lifecycle fixes. Recompile
  consumers; old unversioned Avocet dev-mode render buffers cannot be loaded.
  Invalid development buffers are quarantined beside the original file with an
  `.invalid` suffix, and the affected legacy session receives a full-page reload
  with an actionable server diagnostic naming the file. Old connections remain
  rejected after reconnect or restart; a fresh page creates a new session.
  If quarantine fails, the original file is retained and the failure is reported.
  Application presentation snapshots and PostgreSQL recovery data use a separate
  format and do not require deletion.
- Server-side rendering now rejects a style emitted after an attribute. Put
  styles first in hand-written render contexts and dynamic DSL content that the
  optimizer cannot reorder.
- Live rendering rejects nesting beyond 255 levels or more than 32767 sibling
  positions instead of allowing identifiers to wrap.
- A failed update render keeps the previously accepted DOM and reports the error;
  a later successful render diffs against that accepted baseline.
- Preserve styled SSR with preset DOM IDs by emitting generated attributes after
  styles. Promote render buffers only after frontend acceptance, so a failed
  render can recover against the last accepted DOM. Clear partial diff frames
  on failure and truncate overwritten development snapshots to their new size.
- Tighten payload adapter qualification guidance around durable fence retention
  and accounting. The independent file adapter completes partial writes and
  repeats directory sync on duplicate puts; its consumer can verify matching
  released artifacts using Maven Central without the local Ivy resolver.
- Add an isolated post-publication recovery-kit verification runner, populated
  V6-to-V7 snapshot migration coverage and separate-JVM payload adapter probes
  for retirement and delayed upload admission. Document release and rollout
  acceptance in the [portable recovery runbook](docs/portable-recovery-rollout.md).

- Add the `spoonbill.recovery` API: `SnapshotPayloadStore` for immutable
  payload adapters with a declared `CleanupBasis`, and the optional
  provider-neutral `SnapshotReferenceSupport` capability (bound reservation,
  publication, read pins, operation status and leased garbage claims).
  `PayloadRecovery.projectedWithPayloads` composes both with the application's
  format, `project` and `restore` into a `PayloadSnapshotBinding` whose
  `snapshots` factory feeds the unchanged `BrowserAuthentication` parameter and
  whose `maintenance()` and `close()` the application schedules and owns.
  Sweeps are cancellable: `Effect` gains `guarantee`, overridden natively in
  the Cats Effect, Monix and ZIO instances, so interrupting a managed
  maintenance fiber during a stalled adapter call completes at once and leaves
  the claimed obligation durable for a later sweep.
- A healthy save spends one reservation, one durable put and one publication;
  lost replies reconcile through the operation id, and an unresolved outcome
  fails that commit closed. Reads pin the reference, validate digest, length and
  schema, and revalidate authority, owner and revision before adopting bytes.
  Cleanup is a durable provider obligation with leased claims; `FinalDeleted`
  is accepted only from a fencing or quiescent adapter, unproven adapters keep
  obligations open, the backlog is visible, and new reservations are refused
  once open obligations plus outstanding reservations reach
  `SnapshotReferenceSettings.maxOpenObligations`.
- `JdbcBrowserPersistence.snapshotReferences()` implements the capability in
  the provider's view transaction and realm lock, with the new
  `spoonbill_snapshot_reference` and `spoonbill_snapshot_read_pin` tables and a
  `payload_operation` pointer on `spoonbill_view_snapshot` (migration V7). The
  retention sweep retires references of reclaimed views, expired reservations
  and orphaned references, and reclaims settled rows behind the history window.
  `InMemoryBrowserPersistence` hosts `InMemorySnapshotReferences`, the
  deterministic protocol model.
- Publish `spoonbill-recovery-testkit`: `PayloadStoreLaws`, `RecoveryLaws`, the
  `RecoveryFixture` contract with fault gates at every protocol point, the
  `InMemoryRecoveryFixture` law host and `InMemoryPayloadStore`. The JDBC
  provider runs the same laws against PostgreSQL, and an independent
  file-system adapter in `misc/recovery-adapter-consumer` runs them from the
  locally published kit. See the [qualification guide](docs/recovery-adapter-qualification.md).
- The browser-auth example selects `SPOONBILL_AUTH_SNAPSHOT_STORAGE=reference`
  to publish references into its own PostgreSQL payload table through a fencing
  adapter; the two-JVM fixture gains the `reference-payloads` scenario. The
  click-latency harness gains authenticated `jdbc-snapshot` and
  `jdbc-reference` modes that assert the healthy commit budget (one provider
  transaction per inline save; reserve, publish and one payload put per
  reference-backed save) and report the measured latency difference; see the
  [event latency report](docs/event-latency-performance.md).

## 9.0.0 — 2026-11-06

This release adds render-owned state timers and component ownership handoff.
Upgrade every Spoonbill module together and recompile your application. The
public `SpoonbillServiceConfig` constructor gains `timerSettings`; previously
compiled configuration calls are not binary compatible with this release.

- Add inert render-owned `timer.after` and `timer.every` bindings for
  `StateUpdate`, with typed `TimerId`, structural `RestartKey`, validated
  `DelayDuration` and `Period`, and `SpoonbillServiceConfig.timerSettings`.
  Registration follows accepted live rendering. Duplicate, invalid, and excess
  timers are omitted with diagnostics; the default budget is 1024 retained
  identities, including completed one-shots whose bindings remain rendered.
- Fence component state access across removal and replacement, and drain
  admitted writes before reusing an address. Failed address cleanup remains
  fenced until the view ends; unrelated renders do not repeatedly initialize it.
  Commit admission follows asynchronous application computation, so an unfinished
  transition or history computation cannot hold session teardown indefinitely;
  late results are discarded, while admitted writes and notifications still drain.
  All traversals check the captured component incarnation and baseline revision,
  preventing a delayed snapshot from reaching a successor's renderer or parameter
  loader. Known unrelated component baselines survive deletions elsewhere.
  Ordinary parameter reloads and repeated baseline refreshes preserve valid
  same-owner snapshots, avoiding unnecessary loading placeholders and rerenders.
- Timers that wake before generated component state exists now skip the tick
  without reporting an error. Periodic timers can recover on a later tick;
  a one-shot skip remains consumed. Document the preparation-time state read and
  the absence of transaction isolation against writers outside the component lane.
- Restore support for the `delay` helper by removing its deprecation. Legacy
  callbacks keep render-driven repetition but construct and execute off the
  scheduler thread, with unexpected failures reported once.
- Continue legacy session cleanup after frontend/component teardown errors,
  including extension destruction and removal from the application registry.
  Guarded teardown retires component admission before draining storage writes.
  New timers wait for guarded readiness and extension state-stream registration.
- Legacy teardown now closes the frontend explicitly. In-flight handlers that
  try to send output during teardown can fail with an access denial, rather than
  having output silently dropped, and may produce event/transition error reports.
- Migrate dismissal and streaming examples to the timer API; keep timer bindings
  inert in static testkit rendering. Internal `ComponentInstance` construction
  and `ComponentEntry.createInstance` gained parameters: defaults preserve source
  compatibility, but consumers calling these directly must recompile. Binary
  compatibility for those signatures is not promised by this change.

## 8.1.0 — 2026-11-03

This release reduces guarded event latency and timer memory, and adds an
opt-in for concurrent authority checks with the JDBC provider. See the
[event latency report](docs/event-latency-performance.md) and the
[concurrent authorization design](docs/concurrent-authorization-design.md).

- A guarded click that changes state now makes 5 authority observations instead
  of 14: event admission, the transition's read, its write, the render's
  snapshot and the patch's release. Each boundary still observes current
  authority. A duplicate check that immediately followed another one with no
  application code in between is removed, and checks of two presentations at one
  boundary share one observation. With the JDBC provider this cuts PostgreSQL
  round trips per click from 243 to 47. A custom `SessionGuard` sees 7
  `authorize` calls, one per presentation checked.
- Single-owner (exclusive) output is checked once, immediately before transport
  handoff, for both the current and the produced presentation. This matches the
  shared-ownership output admission. A rendered frame's presentation is still
  authorized by the guarded snapshot it was rendered from.
- Guarded sessions without extensions no longer authorize every state change
  and published message only to invoke no callback.
- An exclusive `JdbcBrowserClock` commits at most one checkpoint per second
  instead of one per observation. Concurrent observations share one renewal; a
  caller that waits for it samples time again, and fails closed after five
  seconds. Returned times never exceed an acknowledged durable checkpoint; after
  a quick restart, time can run up to one second ahead. Shared clock writers
  still consult storage on every observation.
- The scheduler removes canceled timers at once. Previously every canceled
  bounded wait, idle timeout or RPC deadline kept its callback until its original
  due time, retaining thousands of timer objects per busy guarded session.
- `BrowserAuthentication.maintenance()` takes one short coordinator turn per
  owned view instead of one turn for the whole sweep. Clicks and other
  operations now interleave with a sweep instead of waiting for it. A sweep is
  no longer atomic with respect to other coordinator operations: a view closed
  during it is skipped, and a sweep that overlaps `close()` ends quietly.
- `JdbcBrowserPersistence` takes an optional
  `JdbcConcurrentChecks(clockSource, maxConcurrentChecks)` setting. With it,
  authority checks run concurrently: the coordinator runs them in read turns
  keyed by the browser binding, at most the cap at once plus one for
  maintenance, and the provider takes the realm advisory lock in shared mode
  for checks, so checks exclude only writers. Every writer keeps the exclusive
  lock, and every other coordinator operation stays exclusive. A check denied
  in a read turn is final at once, a check aborted by a database deadlock is
  retried once, checks have their own admission budget, and lease renewals
  never move a lease backward. The setting requires a reserved clock data
  source, refuses `SharedViews`, and runs the host's session resolution
  concurrently, so hosts must lock their rows in one global order. Without the
  setting nothing changes; the previous constructor is kept for binary
  compatibility.
- With that setting, a provider-owned daemon thread renews the exclusive clock
  lease ahead of its expiry while observations happen, so checks perform no
  clock I/O inside their transactions in the normal case. An idle provider
  commits nothing in the background. A lease that has expired anyway, because
  the renewal fell behind, is still renewed by the caller inside its own
  transaction as before, so bound the clock source's pool, statement, lock and
  socket timeouts. `close()` stops the thread.
- The browser client observes document mutations only while a sensitive region
  is shown, instead of recording every DOM patch.

## 8.0.1 — 2026-11-02

This patch release changes how guarded connections treat obsolete browser
events. Its only public API addition is one metric.

- Keep a guarded connection open when a valid browser sends a DOM event or
  custom callback for a view that a newer render has already replaced. This
  happens in ordinary use: an input or window resize can cross a server-pushed
  patch, or follow an earlier event whose handler rendered. The obsolete event
  is discarded without running an old handler or selecting a newer one; the
  next current event and heartbeats continue on the same connection.
  Previously the server closed the connection and the browser reconnected.
- Future or invalid revisions, revoked authority and replaced view ownership
  still deny and close. Browser history and programmatic transitions keep their
  strict check: an obsolete history change still reconnects, and the new
  connection reads the current URL.
- A discarded event is not replayed. A one-shot event, such as a `change` or a
  form submit, sent before the newer view arrived has no effect and must be
  repeated.
- Count discarded events in `Metrics.ObsoleteBrowserEvents` and log each one at
  debug level without event data.

## 8.0.0 — 2026-10-23

This is a major release with public Scala signature/binary compatibility changes
and a required PostgreSQL V6 cutover. Update every Spoonbill module together,
recompile, and follow the [v8 migration guide](docs/migration-v8.md).

- Bound static-resource cache entries, payload bytes and concurrent reads;
  validate directory/JAR containment and canonical asset names.
- Add guarded browser retention, anonymous-binding quotas, renewable owner
  leases and capacity warnings. Permanent issuance and generation fences keep
  retired security history from reopening old authority. Shared JDBC cadence
  bounds maintenance scans; local ownership reconciliation remains independent.
- Bound inbound WebSocket messages across standalone, Akka, Pekko and ZIO HTTP.
  The published `spoonbill-zio-http-runtime` derives from ZIO HTTP 3.11.6 with
  bounded pre-conversion ingress and uses ZIO 2.1.27. Consumers must exclude a
  second original `zio-http` runtime.
- Bound standalone HTTP headers, chunk metadata and body assembly time; reject
  ambiguous framing and stream chunk payload without whole-chunk accumulation.
  Preserve ordinary empty request bodies and the public WebSocket upgrade API.
- Bound client TCP/TLS setup and response headers; validate HTTPS/WSS hostnames
  and use TLS for WSS. Recover pool capacity after failed setup, parsing, writes
  or cancellation. Correct bodyless and informational responses, and deliver
  final response EOF independently of unfinished request uploads.
- Keep deadline-triggered physical socket closure independent of application
  finalizers, reserve finite cleanup capacity, isolate repeated lazy server
  starts, and avoid application-error traces for expected malformed input.
- Harden release source selection and require the configured GitHub release
  protection boundary before accessing signing/publishing credentials.

PostgreSQL deployments must drain all older writers before applying V6 and
starting retention-aware providers. Schedule `browser.maintenance()` for every
live coordinator; preserve issuance keys/counters, fences and the durable clock.
Older binaries cannot safely resume a reclaimed scope.

See the [release notes](https://github.com/natural-transformation/spoonbill/releases/tag/v8.0.0)
and [consolidated review and validation record](docs/pr-17-review-resolution.md).

## 7.0.0 — 2026-10-18

This is a source and binary compatibility break. Update all Spoonbill modules
together and recompile using the [v7 migration guide](docs/migration-v7.md).

- Added explicit `StateUpdate.NoUpdate()` and `StateUpdate.Modify(reduce)`
  outcomes, with `UiOutcome.noUpdate` and `UiOutcome.modify` helpers for ordinary
  action results. Pure `andThen` composition and `zoom` preserve the distinction
  without evaluating reducers or lenses during construction.
- Sensitive completion and form rejection callbacks returning `NoUpdate` now
  finish without requesting a transition, render, handler replacement, or guarded
  patch. A subsequent action from the same delivered view remains admissible
  when authority and ownership are unchanged. Genuine later publications still
  invalidate older revisions; `Modify(identity)` still requests publication.
- Both `ActionForms.onSubmit` rejection callbacks now return `StateUpdate[S]`.
  Removed `UiOutcome.Updated`, `UiOutcome.update`, the old `unchanged` helpers,
  and the function-like `StateUpdate` construction and evaluation APIs.
- Completion and rejection callbacks execute through `Effect.delay`. Ordinary
  thrown ZIO callback exceptions now enter the typed failure channel instead of
  becoming defects; queued reducer execution and failure reporting are unchanged.
- Added typed-form, guarded-runtime, IO/ZIO, and real-service Chromium/WebKit
  coverage. Browser fixture cleanup starts adapter shutdown before releasing
  response resources, avoiding a reentrant cleanup wait.

See [release notes](https://github.com/natural-transformation/spoonbill/releases/tag/v7.0.0)
and [validation results](docs/sensitive-acknowledgement-implementation-validation.md).

## 6.0.0 — 2026-10-17

- Made guarded presentation initialization explicit. Custom `SessionGuard`
  implementations must supply `applicationStateInitialization`, selecting a
  retained baseline or a reconstructed baseline with a deferred acknowledgement.
  The ordinary `BrowserAuthentication` coordinator supplies this contract.
- Fixed anonymous peer attachment in clustered deployments: HTTP rendering on
  one node followed by the first WebSocket on another preserves the requested
  public route and continuation without requiring an authenticated snapshot.
  Failed initialization discards unfinished presentation; retained reconnects
  preserve existing state.
- Fixed chained JDBC replacement recovery by excluding revoked historical
  successors when finding the current committed replacement after response loss.
- Replaced independent route strings and flags in the browser-authentication
  example with `PageRoute` and an opaque `PublicContinuation`.

This is a breaking release for custom guard implementations. See the
[initialization contract](docs/clustered-browser-authentication.md#custom-session-guard-initialization)
and [release notes](https://github.com/natural-transformation/spoonbill/releases/tag/v6.0.0).
No additional database schema migration is required when upgrading from 5.1.0;
earlier installations still need their documented migrations.

## 5.1.0 — 2026-10-17

- Added explicit authenticated session replacement for factor enrollment,
  replacement, disabling, and recovery-code regeneration. Host proof use,
  predecessor revocation, successor creation, audit, and browser reservation
  settle together. The old session loses ordinary application authority.
- Added bounded recovery after lost completion or delivery. A valid successor
  cookie can activate on a fresh socket after the final delivery budget is used,
  without replaying the security change. The memory and JDBC providers support
  the new operation; JDBC supports recovery on another compatible node.
- Added verified successor metadata and one-use encrypted recovery results.
  Consumption is at most once; response loss does not permit redisclosure.
- Authenticated-action calls to ordinary `begin`, `resume`, and `recover` are
  deprecated in favor of the replacement API. Ordinary sign-in and its provider
  SPI remain supported.

Upgrade all Spoonbill modules together and refresh browser pages onto the new
client bundle. Drain older serving binaries, apply the explicit V5 PostgreSQL
migration, and enable replacement only after compatible nodes are running.
Previously applied V4 migration bytes remain unchanged. Mixed-version
replacement serving is unsupported. See the
[API and review guide](docs/authenticated-session-replacement-review-guide.md)
and [deployment procedure](docs/browser-auth-v4-deployment.md).

## 5.0.2 — 2026-10-13

- Fixed authentication reconnect rendering in memory and JDBC exclusive mode:
  when the server rebuilds a presentation after an authority change, the browser
  receives a complete authorized DOM baseline before incremental patches and
  user-event readiness. An invalid-code retry can no longer leave old setup
  controls mixed into the recovery-code screen.
- The reset requirement stays with the reconstructed presentation through failed
  setup and later reconnects. Same-identity reconnects retain authorized server
  state and component nodes; ordinary HTTP bootstraps keep their existing path.
- Regression coverage includes credential delivery, logout, presentation expiry,
  JDBC coordinator restart, failed claim admission, and invalid-then-valid browser
  authentication in Chromium and WebKit.

No public API migration is required. Consumers using a forced-page-reload
workaround for this rendering issue can remove it after validating this release.

## 5.0.1 — 2026-10-13

- `spoonbill-zio-http` now uses ZIO HTTP **3.11.6** (from 3.11.4). ZIO 2 core,
  streams and test libraries stay at **2.1.26**; the legacy `spoonbill-zio` and
  `spoonbill-zio-streams` adapters stay on ZIO **1.0.18**.
- Fixed: ordinary HTTP responses with a known length of zero (for example the
  204/403/303 authentication completion, rejection and logout responses) no
  longer stall the next request on a kept-alive ZIO HTTP connection. ZIO HTTP
  3.11.4 and 3.11.6 never complete a streamed body declared as zero bytes; the
  adapter now sends `Body.empty` and cancels the unused response stream, so
  resource-owning streams are released. Status, headers, chunked and nonempty
  responses, and WebSocket upgrades are unchanged.
- The ZIO HTTP example now depends on the ZIO 2 adapter instead of the legacy
  ZIO 1 adapter.

Consumers that added their own zero-length `Body.empty` middleware as a
workaround can remove it after validating against this release.

## 5.0.0 — 2026-10-11

This is a breaking release. Update all modules together and recompile consumers
using the [v5 migration guide](docs/migration-v5.md).

- Opt-in shared PostgreSQL browser authentication across overlapping web nodes,
  with durable view registration, fenced takeover and protected output admission.
- `JdbcBrowserPersistence.projectedSnapshots` restores explicitly selected
  non-sensitive presentation after reconnect or process replacement.
- Snapshot schema incompatibility preserves stored drafts; `SnapshotFormat.reading`
  supports explicit pure compatibility conversions.
- A two-process browser fixture exercises rolling handoff, process loss and
  recovery without replaying committed business actions.
- `BrowserOwnership.ExclusiveScope` / `SharedViews` replaces Boolean ownership
  configuration and capability flags.
- Ordinary output validates its producer/current presentation and owner in one
  database admission, preserving fresh checks while avoiding duplicate work.
- Bounded administrative usage, owner discovery and authorized conditional
  retirement release active capacity while preserving snapshots and fences.
- Failed snapshot initialization cannot commit; setup failures produce a
  redacted diagnostic without changing refusal or cleanup behavior.

See the [shared-store integration guide](docs/clustered-browser-authentication.md).
The initial move from 4.0.0's exclusive mode requires draining old writers.
Performance acceptance remains unmeasured for the new shared mode.

## 4.0.0 — 2026-10-11

Browser authentication is coordinated through a Scala API with generic memory
and PostgreSQL providers. Upgrade modules together and recompile using the
[v4 migration guide](docs/migration-v4.md).

### Added

- `spoonbill-core` for immutable security decisions and browser ceremony models.
- `BrowserAuthentication` for coherent HTTP/socket/action authorization,
  completion delivery, continuation recovery and bounded presentation ownership.
- Provider-owned live ceremonies, commit-gated receipts, and instance-dependent
  host transaction handles with scope and thread checks.
- Atomic in-memory host/browser publication and a generic JDBC provider with
  explicit host hooks, encrypted credential custody, durable recovery and
  restart-safe expiry checkpoints.
- Shared provider conformance tests and an effect-polymorphic Scala example:
  native IO/Future memory authentication and Future PostgreSQL authentication.

### Changed

- Browser security configuration is installed and validated as one bundle;
  partial replacement is rejected.
- The Pekko adapter uses native Scala 3 dependencies.
- Browser protocol tables are generated from Scala declarations, replacing
  independently maintained client constants and operand widths.
- Cached state managers support direct node reads and immutable snapshots.

### Fixed

- Wake another waiting producer after direct queue delivery so free capacity
  cannot leave a bounded queue stalled.

See the [validation report](docs/browser-auth-v4-validation.md) for correctness
and bundle-size results. Comprehensive performance profiling remains deferred.

## 3.0.0

This release makes WebSocket response lifetime explicit. Recompile all integrations
and follow the [migration guide](docs/migration-3.0.md).

### Changed

- Replace the HTTP-shaped WebSocket result with `Duplex` and `SendThenClose`.
  Adapters choose connection behavior from the public result and execute its
  idempotent resource finalizer on termination or abandoned setup.
- Preserve output disposition and resource ownership through `mapOutput` and
  `withOutput`.
- Add bounded WebSocket setup ownership in the HTTP integrations and cancellation
  masking for effect-safe cleanup.

### Fixed

- Deliver the reload frame for guarded missing local views before transport close.
- Release pending output and acquired resources on input termination, failed
  writes, peer Close, and abandoned upgrades.
- Preserve lazy-effect execution context and complete shared cleanup when its
  first caller is interrupted.

## 2.0.0 — 2026-10-09

Spoonbill 2.0 adds typed actions, guarded browser sessions, protected presentation
and database-independent operation transactions. This is a major release;
recompile integrations and follow the [migration guide](docs/migration-2.0.md).

### Added

- Typed action inputs captured in one WebSocket submission, with explicit
  authority and invocation binding.
- Guarded browser sessions, origin-checked authentication completion, logout
  handling and exclusive view ownership.
- Typed, non-sensitive presentation snapshots with schema and ownership checks.
- Transient sensitive regions with separate authorization, bounded lifetimes and
  clearing barriers; sensitive output is excluded from ordinary snapshots.
- Transaction executor and store interfaces separating the application effect,
  native transaction program and database capability. Both direct and native
  asynchronous transaction programs are supported.
- Durable operation grants and issuer-bound one-use authority, with commit-gated
  results, replay fences and status reconciliation.
- The optional `spoonbill-security-jdbc` module for PostgreSQL browser sessions,
  snapshots and operation stores, and ZIO2 transaction-program integration.

### Changed

- Public access interfaces and service configuration constructors changed.
- WebSocket compression now requires explicit opt-in. Guarded sessions require
  WebSockets without compression and do not use legacy HTTP bridge transports.
- Custom state-store removal must tolerate retries. Typed snapshot persistence
  is separate from legacy state serialization.

### Fixed

- Stream-subscriber cancellation and terminal-signal races in HTTP integrations.
- Stale-view, asynchronous admission and canceled-departure handling for guarded
  actions and transient sensitive output.
- Transaction cleanup after uncertain commits or rollbacks; unresolved JDBC
  connections are aborted. Failed aborts require host pool eviction or
  administrative recovery before reuse.
