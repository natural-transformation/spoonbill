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
   entity with the original status and content type. It never creates a
   publisher. A stalled cancellation can still hit the host request timeout.
3. Check the [shared contract](../misc/reactive-streams-tests/HttpResponseSourceContract.scala).
   Force the response to wait for cleanup on 204, 205 and 304 as well
   as a zero-length 200. Check the content type, absent length on
   HTTP/1.1 304, zero payload bytes and one cancellation. The 100,
   102 and 103 controls exercise the no-size constructor.

## Why HTTP/1.x closes after a 205 on Akka

Akka HTTP 10.2.9 omits the length on 205. The original loopback tests
asked for a close on every request. On a persistent connection, curl and
the JDK client each timed out in all ten GET and POST trials across
`bind` and `bindFlow`. A 204 or 304 ends with its headers. A 205 needs
a delimiter. Keep the registered `StatusCodes.ResetContent`. An earlier
trial that made the status allow an entity could send 25 bytes of gzip
with `encodeResponse` and no longer compared equal to the registered status.

* Replace any Connection field with one `Connection: close` on Akka
  HTTP/1.x, except when the route sees HEAD. The default HEAD path
  keeps its connection. With transparent HEAD enabled, Akka rewrites
  HEAD to GET before the adapter. A request pipelined behind a 205
  may run on the server without a reply reaching the client.
* Pekko writes a zero length on an HTTP/1.1 GET. The new persistent
  socket test expects EOF after the headers or a zero length followed
  by a complete second GET on the same connection.
* HTTP/2 already ends each stream. The Akka adapter adds no connection
  header there. All six cleartext HTTP/2 trials sent zero length on 205
  and served the next GET on the same connection. No TLS or proxy was
  involved.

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
| Initial status guard | 33 passed | 33 passed |

The initial ScalaTest runs passed 114 Akka tests and 124 Pekko tests on
JDK 21. The controls put each alternate adapter ahead of the same test
classes on the class path. No timeout was needed to detect either error.

## Persistent connections and cleanup controls

At `33e89e3f`, the persistent socket case was the only failure on
Akka. The revised tests passed 40 of 40 on Akka and 39 of 39 on Pekko.
The JDK client and curl both completed the 205 with an empty body.
A two-second cleanup delayed the reply by about two seconds on both
hosts. A cleanup that never returned on 304 or zero-length 200 produced
503 after about 20 seconds.

Seven isolated variants failed their targeted tests. Returning before
cleanup failed all three new wait cases per adapter. Lowering the status
threshold to above 100 failed the 102 and 103 cases on each. Closing
HEAD, setting Connection on HTTP/2 or retaining a conflicting keep-alive
field each failed the Akka-specific check.

The adapters omit a representation length on 304 over HTTP/1.1.
Akka can emit zero length there over HTTP/2. Responses that allow a body
still have the [pre-subscription limits](http-response-source-review-guide.md#before-subscription).
