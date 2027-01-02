# Reviewing HTTP response cleanup on Akka and Pekko

A route can open a file before returning its response. A failed pull used
to end the subscription without calling `cancel()`. When the declared
length was zero, neither server subscribed at all. In both cases a source
that released its file in `cancel()` could keep it open.

## Follow one request

In GitHub's **Files changed**, open `handleHttpResponse` in
[Akka](../interop/akka/src/main/scala/spoonbill/akka/package.scala) or
[Pekko](../interop/pekko/src/main/scala/spoonbill/pekko/package.scala).
Check how both adapters select delivery.

* **Refused response.** The route owns the input during construction.
  A 1xx final status or a host exception leaves no publisher to clean
  it up. Wait for one cancellation and preserve the original error.
  Report a different cleanup error once.
* **Declared length zero or [status 204, 205 or 304](http-status-without-content-review-guide.md).**
  The route calls `cancel()` without pulling,
  waits for cleanup, then returns an empty entity with the original status
  and content type. For 205 on HTTP/1.x, Akka replaces any Connection
  header with `close` unless the route sees HEAD.
  If cleanup fails, the reporter receives the
  error and the route still sends the empty response. If cleanup never
  finishes, there is no cleanup failure to report. The default HTTP/1.1
  request timeout can return 503 after 20 seconds on either server.
* **Positive or unknown length when a body is allowed.** The route creates a single-subscriber
  HTTP publisher. Follow `Event.Fail` in the
  [Akka](../interop/akka/src/main/scala/spoonbill/akka/util/SpoonbillStreamPublisher.scala)
  or [Pekko](../interop/pekko/src/main/scala/spoonbill/pekko/util/SpoonbillStreamPublisher.scala)
  subscription. The existing [publisher state machine](../modules/spoonbill/src/main/scala/spoonbill/internal/StreamPublisherMachine.scala)
  decides which terminal event wins. On failure it delivers the original
  error before starting cleanup. Even a subscriber that calls `cancel()`
  inside `onError` cannot start cleanup twice. If disconnect wins first,
  it owns cancellation and a late failure has no effect. A normal end
  still leaves release to the source.

[HttpResponseSource](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/HttpResponseSource.scala)
runs the cancellation effect. It reports a distinct cleanup error through
the configured reporter and preserves the response or original error.
The same exception object needs no second report. The route and publisher
never share a cleanup flag.

**For source authors.** Expect one cancellation request from this adapter
on the paths above. A disconnect can arrive during a pull. If a failed
pull already freed the underlying resource, make a later `cancel()` safe.
For example, `Stream.unfoldResource` calls `close()` on read failure and
again on cancellation. Its resource must tolerate both calls. The public
`asPublisher`, `asAkkaSource` and `asPekkoSource` conversions still leave
cleanup to the stream when its pull fails. The owned listener also tracks WebSocket setup and release.

## Before subscription

The following measurements concern native host bindings. Simple apps
and `handle.routes.bind` now track unclaimed Spoonbill bodies at the
socket. See the [connection and shutdown guide](response-lifetime-review-guide.md).
An external host using `handle.routes(config)` still owns delivery.

A server can discard a response that permits a body without subscribing
to its source. That leaves no subscription to cancel. A route can finish
successfully in this case. Even a termination callback on the body needs
the server to materialize the stream first.

The December 31 review reproduced this on `a9800015` and with the fix.
For each binding a raw HTTP/1.1 client closed or reset the connection
50 ms after its GET. The route returned a stream after one second. These
sources were still untouched after four seconds and after shutdown.

| Host | Ordinary close | TCP reset |
| --- | --- | --- |
| Akka HTTP 10.2.9, `bind` or `bindFlow` | 0/10 each | 10/10 each |
| Pekko HTTP 2.0.1, `bind` | 10/10 | 10/10 |
| Pekko HTTP 2.0.1, `bindFlow` or `bind` with HTTP/2 disabled | 0/10 each | 10/10 each |

Pekko HTTP 2.0.1 enables HTTP/2 by default on `Http().newServerAt(...).bind(routes)`.
An HTTP/1.1-only deployment can set `pekko.http.server.enable-http2 = off`
in `application.conf`. That avoided the ordinary close case only.
Neither switching bindings nor disabling HTTP/2 protects against a reset
or a request timeout. A server shutdown can have the same effect if
it closes the connection before the route answers. Spoonbill changes
no listener defaults.

I also ran a plain Pekko route on loopback with a publisher recording
subscription and a `watchTermination` callback recording materialization.
Each row describes one local check with JDK 21.

| Check | What happened |
| --- | --- |
| HTTP/1.1 client closed normally before the one-second answer | The route completed. Neither callback ran on the default host. Both ran with HTTP/2 disabled and with the former simple app's `bindFlow` path. |
| Server request timeout shortened to 200 ms | All three paths sent 503 and discarded a later answer without materializing it. |
| Live HTTP/1.1 client with `pipelining-limit = 2` | After 1.2 seconds a ready second response still had no subscriber. Releasing the first let both bodies through. |
| Cleartext HTTP/2, client reset one stream and kept the connection open | Pekko subscribed to the late source and cancelled it. Other requests succeeded. |
| Cleartext HTTP/2, client shut down the connection | The late route completed without materializing its source. |

These observations do not establish a timing threshold. The pipelined case
shows why a fixed subscription deadline could also discard a healthy
response. No TLS or proxy was involved. On Akka HTTP too, a route that
outlives the request timeout can leave the source open. Defer opening a
file or cursor until the first pull where possible.

## Run locally

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'akka/testOnly *AkkaHttpResponseSourceSpec *SpoonbillStreamPublisherSpec *PublisherInvalidDemandSpec *PublisherLateSubscriptionSpec *StreamPublisherFanoutCapacitySpec *AkkaResponseReleaseSpec' \
  'pekko/testOnly *PekkoHttpResponseSourceSpec *SpoonbillStreamPublisherSpec *PublisherInvalidDemandSpec *PublisherLateSubscriptionSpec *StreamPublisherFanoutCapacitySpec *PekkoResponseReleaseSpec' \
  'spoonbill/testOnly spoonbill.internal.StreamPublisherMachineSpec'
```

The [shared tests](../misc/reactive-streams-tests/HttpResponseSourceContract.scala)
include six original loopback cases per adapter. Each sends one GET with
no client retries. In the failure cases the test lets the first chunk through,
fails the next pull and waits for cancellation with the client still open.
The zero-length tests check the status, content type, length, application
header and absence of body bytes. One makes both cleanup and reporting fail.

For a negative control I compiled each original route (`package.scala`
from `a9800015`) ahead of the initial test classes.
Both original routes failed four of five. Neither zero-length case called
`cancel()`, and both the fixed and unsized failures timed out waiting for
it. The natural end passed on both. All ten original loopback cases passed with
the updated routes.

The additional loopback case checks that a successful three-byte response
has `Content-Length: 3` and exactly the three bytes. Direct publisher tests
cover same and distinct cleanup errors, a thrown pull with cleanup held
pending, and disconnect during a pending pull.

The second review found a gap in the cleanup order checks. Both original
suites passed even when the route returned an empty response while
cleanup was pending. A new test per adapter holds the cancellation
promise open and runs ready callbacks inline. It observes one cancellation
and an incomplete response. After release the request must succeed.
Both premature-return variants failed the new check. A custom effect
that refuses conversion to a Future also exercises the synchronous
cleanup error path. Replacing the successful empty response with that
error failed the new assertion on both adapters.

## Invalid demand

A nonpositive request ends the subscription with one
`IllegalArgumentException`. If the subscriber requests zero or fewer items
inside `onNext`, the publisher signals the error after `onNext` returns.
The tests queue a cleanup task, refuse it, or queue and then refuse it.
A queued task that runs after the fallback cannot cancel a second time.
A late failed pull cannot replace the demand error. Both rejection and
disconnect return while the cleanup effect is pending. A separate cleanup
failure reaches the configured reporter once.

I changed one behavior at a time in each adapter. The tests caught all
14 variants. They detected skipping cancellation, bypassing the HTTP
reporter, running cleanup twice, dropping the fallback, waiting for cleanup
during demand rejection or disconnect, and omitting the declared length.
The two blocking variants per adapter failed the five-second wait and
the tests released their held promises. All 102 focused tests passed on
the unchanged implementation, 49 per adapter and four state machine tests.
