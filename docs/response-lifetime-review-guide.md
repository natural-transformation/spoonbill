# Reviewing response ownership from file selection through socket close

This is one change across several modules. Start with the [migration
guide](migration-v17.md) for user-visible changes. The implementation
began on `0ccb0046`, the main branch after #173–180. The [first commit](https://github.com/natural-transformation/spoonbill/commit/9aeee08792076c9324a51d372211937bc22411ed)
sets out the initial Lean models. Later commits add the Scala interpreters
and the additional cases found by exercising them.

## Which owner can do what?

Follow a single download. A page may withdraw permission while the
connection is healthy. A transport may disappear while the page is healthy.
A file can become unavailable between those events. None of these facts
can substitute for the others.

| Owner | Decision and implementation | Proof |
| --- | --- | --- |
| File API | [FileIO](../modules/effect/src/main/scala/spoonbill/effect/io/FileIO.scala) selects live or captured data. [FileSelection](../modules/effect/src/main/scala/spoonbill/effect/io/FileSelection.scala) validates the new handle and closes it on refusal. Only captured data supplies a length. | [FileSelection](../modules/core/formal/SpoonbillCore/FileSelection.lean) |
| Deferred source | [AcquisitionMachine](../modules/effect/src/main/scala/spoonbill/effect/AcquisitionMachine.scala) owns the recipe, acquired source or terminal result. [FirstPullStream](../modules/effect/src/main/scala/spoonbill/effect/FirstPullStream.scala) executes its commands. Wakeups carry no outcome. | [Acquisition](../modules/core/formal/SpoonbillCore/Acquisition.lean) |
| Page and request | [DownloadMachine](../modules/spoonbill/src/main/scala/spoonbill/internal/DownloadMachine.scala) owns one descriptor and its release receipt. [DownloadHandoff](../modules/spoonbill/src/main/scala/spoonbill/internal/DownloadHandoff.scala) owns the withdrawal right during an interruptible GET. | [Download](../modules/core/formal/SpoonbillCore/Download.lean) |
| Writer | [ExactLength](../modules/effect/src/main/scala/spoonbill/effect/io/ExactLength.scala) holds the final piece of a positive length. [ResponseCommitment](../modules/web/src/main/scala/spoonbill/web/ResponseCommitment.scala) decides final status validity and standalone staging limits. | [Commitment](../modules/core/formal/SpoonbillCore/Commitment.lean) |
| ZIO HTTP write | [ResponseSource](../interop/zio-http/src/main/scala/spoonbill/zio/http/ResponseSource.scala) decides which reader claims a body. [ServerResponseScope](../interop/zio-http-runtime/src/main/scala/zio/http/netty/server/ServerResponseScope.scala) records callbacks still owed by a write. | [ResponseScope](../modules/core/formal/SpoonbillCore/ResponseScope.lean) |
| HTTP/1.x connection | [HttpConnection](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/HttpConnection.scala) holds a slot per admitted invocation. The connection hands a source to one subscriber or releases it when the connection ends. | [Connection](../modules/core/formal/SpoonbillCore/Connection.lean) |
| Actor listener | [ListenerMachine](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/ListenerMachine.scala) admits sockets. [ActorTcpListener](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/ActorTcpListener.scala) performs blocking operations on JDK virtual threads. The listener counts late receipts separately from live sockets. | [Listener](../modules/core/formal/SpoonbillCore/Listener.lean) |

## Where to challenge the implementation

1. **Choose a file, then replace it.** A separate path length can give
   the client a successful prefix of a longer replacement. The snapshot
   owns a private array. Each reader gets fresh chunks. Test mutation of
   a returned array and re-read. A live log may grow if the known key
   and its old boundary still match. Check refusal on rename, truncation,
   deletion and rewrite of that boundary. [FileOutputMachine](../modules/effect/src/main/scala/spoonbill/effect/io/FileOutputMachine.scala)
   delays truncating a backup through empty pieces. Check successful empty
   EOF and a failed first read separately. Recheck a real [page HEAD followed by
   GET](../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/PageStoreServiceSpec.scala).
   No metadata comparison guarantees identity on every filesystem.
2. **Interrupt the opener and a second waiter separately.** Read the
   [six-effect contract](../modules/effect/src/test/scala/spoonbill/effect/AcquisitionContract.scala).
   The opening and release finalizers are inside their cancellation masks.
   A late successful acquisition goes directly to release if cancellation
   already won. A factory's own cancellation exception is an opening failure.
   A pending read waking with bytes, EOF or an exception competes with the
   same application stop. Only the winning result is published.
3. **Stop the page and the writer in either order.** Under the registry
   lock [Frontend](../modules/spoonbill/src/main/scala/spoonbill/internal/Frontend.scala)
   claims the descriptor or detaches a single release. Invoke callbacks
   outside the lock. A page stop must be able to return while its finalizer
   waits on the writer. A later writer cancellation joins that receipt.
   A guarded page rejects the offer before taking any source.
   [ZIO handoff tests](../interop/zio-http/src/test/scala/spoonbill/zio/http/ZioHttpDownloadHandoffSpec.scala)
   hold the request after a real GET claim, then interrupt it, replace it
   or deliver the original body.
4. **Fail just before success.** Test surplus in the final piece and on
   the next pull. Hold EOF after exactly the requested count. Check that
   nothing finishes the response prematurely. Zero length is an explicit
   suppression. For an unsized standalone HTTP/1.0 body the
   [staging operation](../modules/http/src/main/scala/spoonbill/http/Http10Response.scala)
   waits for normal EOF under byte, empty-piece and time limits. On
   failure, [HttpServer](../modules/http/src/main/scala/spoonbill/http/HttpServer.scala)
   sends 500 and closes before awaiting cleanup. A timed-out read can still
   finish but cannot choose a second response. Follow the
   [staging lease](../modules/http/src/main/scala/spoonbill/http/Http10Staging.scala)
   from its first page through final write, timeout or disconnect. A sealed
   lease keeps its allocation. A released one cannot reserve it again.
5. **Make the finalizer wait for the client to observe closure.** In
   [ZIO HTTP](../interop/zio-http/src/main/scala/spoonbill/zio/http/ResponseBoundary.scala)
   the pull is interruptible. The opening report and release handoff
   are protected. A failed handler read starts cleanup immediately to
   allow a retry, with the completion receipt joined after the write.
   A failed transport writer schedules cleanup only after closing the
   connection. A late debt runs immediately. A newly offered
   body after request end stays with its creator. Compare
   [the real socket cases](../interop/zio-http/src/test/scala/spoonbill/zio/http/ZioHttpResponseReleaseSpec.scala)
   with [the registration races](../interop/zio-http/src/test/scala/zio/http/netty/server/ServerResponseScopeSpec.scala).
6. **Let request B wait behind A.** Compare [Akka](../interop/akka/src/main/scala/spoonbill/akka/OwnedHttpListener.scala)
   with [Pekko](../interop/pekko/src/main/scala/spoonbill/pekko/OwnedHttpListener.scala).
   A can be strict, or can send its last piece while delaying EOF.
   A peer FIN, cancellation of the HTTP flow and request B's subscription
   can be arbitrarily far apart. The socket writer observes the end of
   output directly. Only a transport close sweeps unclaimed offers.
   Uploads and a WebSocket upgrade admitted before shutdown can still
   need input. A timeout can force closure, never a successful drain.
7. **Separate admission from completion.** A socket can return capacity
   while earlier user cleanup is running. Only live sockets consume
   connection capacity. Receipt counts keep drain honest. Stop during
   a TLS handshake, inject an accept failure, and let the last socket
   write stall. See [the listener cases](../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/ActorTcpListenerSpec.scala).
   A long-lived connection also has a
   bound on outstanding requests. Include a HEAD whose unused source
   has slow cleanup. The [actor contract](../misc/reactive-streams-tests/ActorConnectionContract.scala)
   exercises both hosts. [TLS tests](../misc/reactive-streams-tests/ActorTlsContract.scala)
   include an unfinished handshake and immediate actor termination after
   a large reply drains. For a route wrapping the managed service use
   `handle.routes.mapRoute { base => own ~ base }`. A raw route assembled
   from `handle.routes(config)` has no invocation to hand over.

## Proofs and their limits

Read [Lifetime.lean](../modules/core/formal/SpoonbillCore/Lifetime.lean) for
composition across owners and the [invariant catalogue](../modules/core/formal/README.md)
for individual statements. For example, an unclaimed release followed by
any history produces no file opening. A connection sweep over a mixture of
slots releases precisely its offers. A completed positive snapshot has the
retained length even when the path changes.

Lean proves statements about the model. The Scala comparison runs the actual
decisions against generated tables. Review the event sources and side effects
separately. The proofs assume truthful events, serialized pulls on sequential
sources, and that commands actually run. No theorem promises progress of a
blocked codec, finalizer, network peer or user handler. A socket write can
finish before the client receives the bytes.

External native bindings do not supply a connection lifetime to Spoonbill.
Direct calls outside a driver-owned ZIO request must consume or release their
returned response. A custom service that acquires resources before returning
a response must arrange its own release on interruption. Scope shared workers
to the application. Calls to interrupt a fiber and to cancel its stream have
different lifetimes.

## Run locally

From the repository root, with the PR checked out, inspect the commits and
run the proof build, axiom audit, catalogue check and Scala comparisons.

```sh
git log --oneline 0ccb0046..HEAD
git diff --stat 0ccb0046...HEAD
nix develop .#formal --no-write-lock-file --command bash scripts/verify-core-formal.sh
```

Run the focused suites or the complete build. The latter uses a disposable
PostgreSQL cluster.

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'effect/testOnly *AcquisitionSpec *File*Spec *ExactLengthSpec *StreamOpeningExceptionSpec *StreamReadySpec' \
  'ce2/testOnly *AcquisitionSpec' 'ce3/testOnly *AcquisitionSpec' \
  'monix/testOnly *AcquisitionSpec' 'zio/testOnly *AcquisitionSpec' 'zio2/testOnly *AcquisitionSpec' \
  'spoonbill/testOnly *Download*Spec *PageStoreServiceSpec *GuardedPageServiceSpec *Listener*Spec *HttpConnectionSpec' \
  'http/testOnly *ResponseCommitmentSpec *HttpServerBodyFramingSpec *Http10StagingSpec' \
  'standalone/testOnly *StandaloneDownloadSpec *Http10StagingCancellationSpec' \
  'akka/testOnly *ConnectionSpec *TlsSpec' 'pekko/testOnly *ConnectionSpec *TlsSpec' \
  'zioHttp/testOnly *DownloadHandoffSpec *ResponseReleaseSpec *ResponseScopeSpec *ResponseBoundarySpec'

nix develop --no-write-lock-file --command bash scripts/with-test-postgres.sh \
  sbt --batch --supershell=false -Dsbt.server.autostart=false \
  'set Global / concurrentRestrictions += Tags.limit(Tags.Test, 1)' \
  compile 'Test / compile' testFull
```

See [the experiment record](response-lifetime-experiments.md) for
counterexamples, wire trials, the one-carrier listener test and how to
repeat the focused model mutations.
