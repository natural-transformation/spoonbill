# Reviewing 204, 205 and 304 on Akka HTTP and Pekko HTTP

The [two-argument response constructor](../modules/spoonbill/src/main/scala/spoonbill/server/package.scala)
returns an empty stream with an unknown length. The adapters used to build
chunked entities for these responses. Both hosts require an entity known
to be empty for these statuses. The client received 500 and a supplied
stream could remain open.

## What to check

1. Compare `handleHttpResponse` in [Akka](../interop/akka/src/main/scala/spoonbill/akka/package.scala)
   and [Pekko](../interop/pekko/src/main/scala/spoonbill/pekko/package.scala).
   Each adapter asks its host whether the final status permits an entity.
   The lower bound of 200 matters. An earlier trial used `!code.allowsEntity`
   alone and allowed an informational status to take the place of a final response.
2. Follow the zero-length branch from [PR #176](https://github.com/natural-transformation/spoonbill/pull/176).
   For 204, 205 and 304 that branch now owns the source at any size.
   It waits for one cancellation, reports a cleanup failure and sends an empty
   entity with the original status and application headers. It never creates a
   publisher. A stalled cancellation can still hit the host request timeout.
3. Check the [shared contract](../misc/reactive-streams-tests/HttpResponseSourceContract.scala).
   Each test uses one raw HTTP/1.1 request. The 17 added cases per server
   cover the constructor, streams with a positive or unknown length, cleanup
   success and failure, HEAD with 304, and a 100 Continue control. The existing
   200 checks still require all three bytes for both sized and unsized bodies.

## Run locally

```sh
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'akka/testOnly *AkkaHttpResponseSourceSpec' \
  'pekko/testOnly *PekkoHttpResponseSourceSpec'
```

For both complete modules, replace the last two arguments with
`'akka/test' 'pekko/test'`. An expected host error for the informational
response exercises the rejection path.

| Implementation tested against the new contract | Akka | Pekko |
| --- | --- | --- |
| Original adapters from `d09c7e18` | 16 failures, all three statuses returned 500 | Same |
| Trial without the 200 lower bound | One failure, sent 100 Continue | Same |
| Final status guard | 33 passed | 33 passed |

The full ScalaTest runs passed 114 Akka tests and 124 Pekko tests on
JDK 21. The controls put each alternate adapter ahead of the same test
classes on the class path. No timeout was needed to detect either error.

The change leaves host handling of informational statuses and unknown
status codes alone. It does not preserve a supplied representation length
on 304. Responses that allow a body still have the
[pre-subscription limits](http-response-source-review-guide.md#before-subscription).
These loopback checks used HTTP/1.1 without TLS.
