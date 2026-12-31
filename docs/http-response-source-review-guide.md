# Reviewing HTTP response cleanup on Akka and Pekko

A route can open a file before returning its response. A failed pull used
to end the subscription without calling `cancel()`. When the declared
length was zero, neither server subscribed at all. In both cases a source
that released its file in `cancel()` could keep it open.

## Follow one request

In GitHub's **Files changed**, open `handleHttpResponse` in
[Akka](../interop/akka/src/main/scala/spoonbill/akka/package.scala) or
[Pekko](../interop/pekko/src/main/scala/spoonbill/pekko/package.scala).
Compare the two branches.

* **Declared length zero.** The route calls `cancel()` without pulling,
  waits for cleanup, then returns an empty entity with the original status,
  content type and headers. A slow cleanup can delay the response.
* **Positive or unknown length.** The route creates a single-subscriber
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
the configured reporter and preserves the response or original pull error.
The same exception object needs no second report. The route and publisher
never share a cleanup flag.

**For source authors.** Expect one cancellation request from this adapter
on the paths above. A disconnect can arrive during a pull. If a failed
pull already freed the underlying resource, make a later `cancel()` safe.
The adapter cannot count physical closes inside a source. The public
publisher, fanout and WebSocket paths keep their existing contracts.
For nonempty bodies this change covers sources that reach a subscription.

## Run locally

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'akka/testOnly *AkkaHttpResponseSourceSpec *SpoonbillStreamPublisherSpec *PublisherInvalidDemandSpec *PublisherLateSubscriptionSpec *StreamPublisherFanoutCapacitySpec *AkkaResponseReleaseSpec' \
  'pekko/testOnly *PekkoHttpResponseSourceSpec *SpoonbillStreamPublisherSpec *PublisherInvalidDemandSpec *PublisherLateSubscriptionSpec *StreamPublisherFanoutCapacitySpec *PekkoResponseReleaseSpec' \
  'spoonbill/testOnly spoonbill.internal.StreamPublisherMachineSpec'
```

The [shared tests](../misc/reactive-streams-tests/HttpResponseSourceContract.scala)
include five loopback cases per adapter. Each sends one GET with no
client retries. In the failure cases the test lets the first chunk through,
fails the next pull and waits for cancellation with the client still open.
The zero-length tests check the status, content type, length, application
header and absence of body bytes. One makes both cleanup and reporting fail.

For a negative control I compiled each original route (`package.scala`
from `a9800015`) ahead of the initial test classes.
Both original routes failed four of five. Neither zero-length case called
`cancel()`, and both the fixed and unsized failures timed out waiting for
it. The natural end passed on both. All ten loopback cases passed with the
updated routes.

Four more tests per adapter drive the HTTP publisher directly. They cover
same and distinct cleanup errors, a thrown pull with cleanup held pending,
and disconnect during a pending pull.

The second review found a gap in the cleanup order checks. Both original
suites passed even when the route returned an empty response while
cleanup was pending. A new test per adapter holds the cancellation
promise open and runs ready callbacks inline. It observes one cancellation
and an incomplete response. After release the request must succeed.
Both premature-return variants failed the new check. A custom effect
that refuses conversion to a Future also exercises the synchronous
cleanup error path. Replacing the successful empty response with that
error failed the new assertion on both adapters. All 92 focused tests
passed, including 44 per adapter and four state machine tests.
