# Response lifetimes in the next major release

These changes are on the development branch. Upgrade matching Spoonbill
modules together and recompile. No database or browser protocol migration is needed
for these changes.

## Prepare a file in the effect

`FileIO.readBytes` and `readLines` validate the path when their returned
effect runs. For Future this starts immediately. Replace a synchronous
`try/catch` around `readBytes` with effect recovery. A missing file, a
directory or an access refusal yields `FileNotFoundException` with a
diagnostic. A path without a `java.io.File` representation fails preparation.

```scala
import java.io.FileNotFoundException
import java.nio.file.Path
import scala.concurrent.{ExecutionContext, Future}
import spoonbill.effect.io.FileIO
import spoonbill.server.HttpResponse
import spoonbill.web.Response

def report(path: Path)(using ExecutionContext): Future[HttpResponse[Future]] =
  FileIO.download[Future](path)
    .map(file => HttpResponse.file[Future](file, "text/csv"))
    .recoverWith { case _: FileNotFoundException =>
      HttpResponse[Future](Response.Status(404, "Not Found"), "Report unavailable")
    }
```

Preparation retains no descriptor. The first pull opens the file and
checks the observed file key, modification time and regular file size.
A later disappearance or a detected change fails that pull with
`StreamOpeningException`. Once headers leave, a handler can no longer
select a different status. A filesystem can omit or reuse keys. A writer
can also edit a file in place while it is being read. Treat live reads
as unsized. Use paths controlled by your application.

For exact bytes across requests, capture a bounded snapshot before
returning the response or announcing a page download.

```scala
FileIO.snapshot[Future](path, maxBytes = 8 * 1024 * 1024).flatMap { file =>
  access.uploadFile("report.csv", file, "text/csv")
}
```

This reads the file into memory, closes it and derives the length from
the retained bytes. Exceeding the limit fails the effect. Each call to
`stream[F]()` gets a new reader. Publish a completed file by rename if the
application requires a consistent version during capture. For large files,
prefer an unsized response on HTTP/1.1. Never attach a separate
`Files.size(path)` to a stream of a replaceable file.

## Source and writer contracts

- Put resource acquisition inside `Stream.onFirstPull[F, A] { ... }`,
  including construction of a Future. `Stream.unfoldResource` alone
  acquires when its effect runs. `JavaIO.fromInputStream` takes an
  already open handle. A failed factory must release anything it cannot
  hand off. A custom worker must deliver failures through its effect.
- A factory failure, including its own `CancellationException`, is an
  opening failure. Stopping the stream fails pending or later reads
  with cancellation when the stop wins. Cancel after interrupting a
  consumer. One waiting fiber leaving does not stop a shared source.
  Bound opening and finalization. Neither can wait for its own release.
- Close an inner resource on EOF or a failed pull. Make cancellation
  safe after that. The wrapper shares the result of its one explicit
  cancellation. It does not serialize concurrent reads for you.
- A declared positive byte count now requires the source to signal EOF.
  The writer holds the final piece until that signal. A source that
  waits for the client to acknowledge the final bytes before returning
  EOF must change. A declared zero suppresses the body. Responses to HEAD
  and bodyless statuses never need a payload to calculate their size.
  For an unsized HEAD, Akka and Pekko can include
  `Transfer-Encoding: chunked` to describe the corresponding GET.
  The HEAD response ends with the headers on all four servers.
- Ordinary final status codes are 200 through 599. The native host can
  reject additional unregistered codes. Use the upgrade API for a WebSocket.
- Standalone HTTP/1.0 buffers an unsized body until EOF. By default the
  limits per response are 8 MiB, 30 seconds and 65,536 empty pieces.
  Set `maxHttp10ResponseBytes` and `http10ResponseTimeout` on
  `buildServer` or `SpoonbillApp`. Budget memory for concurrent
  responses and buffer copies. A failure or limit sends an empty 500
  and closes the socket before cancellation. HTTP/1.1 still streams.
- On `SessionMode.CustomGuard` and `SessionMode.BrowserAuth`, the file
  and multipart APIs fail with `FileBridgeUnavailable` before announcing a
  descriptor or taking a supplied stream. The caller still owns it.
  The HTTP bridge remains unavailable. An unguarded page may still revoke
  an active download. Use a fresh offer to retry.

## ZIO HTTP

Use matching adapter and `spoonbill-zio-http-runtime` versions. A failed
writer now defers owed cleanup until the driver ends the write. This
allows a source to wait for the connection to close without blocking that
same close. A GET interrupted after a built-in page download claim and
before delivery withdraws the offer.

A direct handler call outside a live Netty request has no driver to
release its returned response. Use a bracket around the call and body
consumption if interruption can leave an unread body. A custom service
that delegates only `http` owns its own handoff to the writer. Create
long-lived shared workers outside requests.

## Akka HTTP and Pekko HTTP

The simple applications use a Spoonbill-owned HTTP/1.x listener. Use JDK 21
or later for this listener. `AkkaHttpService` and `PekkoHttpService` are now
single-method traits. A lambda with the appropriate expected type still
works. Explicitly type function values that used to rely on the type alias.
The simple app's protected `bind` method is final. If you store its
result or the result of `handle.routes.bind`, use
`Future[ActorHttpBinding]`. See [the binding API](../modules/spoonbill/src/main/scala/spoonbill/server/ActorHttpBinding.scala).

An embedding app can own the listener too. After the managed handle is
ready, call `handle.routes.bind(host, port, httpConfig)` with its actor
system in scope. This borrows the page service. Keep the handle alive
through the listener's drain and close it once after the last listener.
Observe lease loss independently. An application calling
`handle.routes(httpConfig)` still gets a native route for an external
host. Such a host can discard an unmaterialized answer without any
notification. Open on first pull or arrange your own cleanup there.
A custom route that constructs native entities owns those resources.

- `unbind()` stops new sockets. Existing sessions can continue to serve.
  `terminate(deadline)` also stops request admission and drains work.
  After timeout it forces sockets closed and fails the wait. Late route
  and cleanup callbacks can still be running. `whenTerminated` observes
  actual settlement. Keep the effect runtime alive for cleanup.
- Simple applications default to a three-second `shutdownTimeout`. Set
  it for the downloads you intend to finish and allow more time in the
  actor system's coordinated shutdown phase. An expired page or lease
  still withdraws page-owned responses. For planned restarts, drain the
  binding before retiring the page service when those transfers must finish.
- `maxOutstandingRequestsPerConnection` defaults to 64 and includes
  unfinished uploads and cleanups. The listener refuses excess work with
  503 and closes the connection. Configure the native host's connection
  and idle limits too. A disconnected peer waiting on cleanup frees
  its socket credit but still counts toward a total of twice the socket limit.
- Supply `tlsEngine = Some(() => ...)` for a fresh server-mode SSLEngine
  per connection, configured for HTTP/1.x. The engine may advertise
  only `http/1.1` via ALPN. Use a native listener for
  HTTP/2. TCP write completion means the local kernel accepted the bytes.
  Only an application acknowledgement establishes receipt by the peer.

See the [review guide and evidence](response-lifetime-review-guide.md).
