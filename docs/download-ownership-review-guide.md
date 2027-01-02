# One reader per browser download

`access.uploadFile` offers one stream to a browser. Two GETs for the
same link used to divide its chunks between them. Without a declared
size, both downloads could appear complete. Separately, a source error
could close the page and erase text the user had typed.

If `uploadFile` fails, cancel the stream yourself. A refusal before
registration can leave it untouched. A failed announcement can
already have started cancellation. Make cancellation safe to repeat.

## Guarded pages

The next major version shares one bridge policy between the HTTP
router and the frontend. On a guarded page, file and multipart
operations fail with `FileBridgeUnavailable` before allocating a
descriptor or taking a supplied stream. The guarded HTTP endpoint
still returns 404. See [the guarded page case](../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/GuardedPageServiceSpec.scala).

The January 1 review also found stack overflow while closing thousands
of unclaimed offers. Shutdown now dispatches those cleanups through the
stack-safe stream loop. [DownloadBacklogSpec](../modules/spoonbill/src/test/scala/spoonbill/internal/DownloadBacklogSpec.scala)
checks 10,000 unused offers and a repeated close.

## Follow one request

1. [PostService](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/PostService.scala)
   checks the original page. [Frontend](../modules/spoonbill/src/main/scala/spoonbill/internal/Frontend.scala)
   checks interaction authority before selecting the descriptor. The
   [legacy bridge](../modules/spoonbill/src/main/scala/spoonbill/server/internal/SpoonbillServiceImpl.scala)
   returns 404 for guarded sessions before checking the render reference.
   [RenderReferenceSpec](../modules/spoonbill/src/test/scala/spoonbill/server/internal/services/RenderReferenceSpec.scala)
   checks both GET and HEAD with and without that reference.
2. The first GET moves the offer from available to serving. Selection
   and the claim both take the same registry lock. While the page is
   live, another GET gets 404 even before the first pull or after a
   disconnect. Once the page is gone, a GET gets 410. Offer a fresh
   stream to retry. HEAD returns metadata and an independent empty
   body while the descriptor is registered. Other methods receive
   404 and leave the stream available.
3. Serving keeps the source reachable for page shutdown. If output
   admission applies, freeze each chunk before the check. A source
   or conversion error stops only this download. A denied output
   check normally closes the page and cancels its other downloads.
   A late denial preserves a reload that has already been selected.
   If page teardown also fails, the refusal remains primary. A different
   close error goes to the reporter once, even if the reporter throws.
4. Cancellation and EOF compete to detach the same entry. Call the
   source outside the monitor. Page shutdown and failed pulls start
   cancellation without waiting for a finalizer that might need its
   consumer to return. Only normal EOF can replay EOF. A canceled
   response fails its outstanding and later pulls. For unsized HTTP/1.1
   downloads the standalone writer omits the terminating chunk on failure.
   With HTTP/1.0 and no size the standalone writer stages the bounded
   body and sends a 500 on failure. Inspect the registry lock around
   `advance()`, `deliver()` and the phase check after page approval.
   A writer may have to join a release the page already dispatched. Removing an individual lock can
   still pass the tests because they do not force every interleaving.

| When the page changes | What the caller sees |
| --- | --- |
| The original owner is lost before the response | GET and HEAD receive 410. An unrelated storage error keeps its original meaning. |
| A retired view stops accepting work before reload | New GETs and HEADs are refused. Pending or subsequent pulls fail, including a late EOF. |
| The writer cancels during the page check | A late approval starts no chunk check. The download ends without closing the page. |
| The view retires during the page check | A late approval starts no chunk check even though the writer is still present. The reload frame still reaches the page. |
| A chunk check already started before the writer canceled | A genuine denial still fences the page. |
| A chunk check fails after storage failure queued a reload | The download fails. The plain socket can still deliver its reload frame. |
| The server closes the page | Unused offers and active bodies are canceled. An already exhausted body still replays EOF. |

The server can keep a page alive until its idle timeout after a tab
closes. Cancellation asks the source to stop. A blocked source may
still need to finish a read. Akka HTTP and Pekko HTTP can log a
truncated response at error level. The `DownloadCanceled` exception
omits its stack trace by default. If the page closes during a check and
the check then approves, `authorizeWith` finds the closed page before
the writer can check its claim again. That path still reports
`SessionAccessDenied` with a stack trace. A real refusal can also
close the page, so the final download phase alone cannot distinguish
the two cases.

## Verify the proxy used for downloads

Check the nginx location for the file link, even if the WebSocket
location already uses HTTP/1.1. The [nginx proxy default](https://nginx.org/en/docs/http/ngx_http_proxy_module.html#proxy_http_version)
changed in 1.29.7. On older versions set `proxy_http_version 1.1;`
or provide an exact length. Before bounded staging, the reviewer's browser accepted
1 MiB of a 2 MiB response through nginx 1.28 with no size. It
rejected the same failure with an exact size or through nginx 1.30.
Verify both the payload and the client's completion signal.

## Interruption after a claim

A GET spends the descriptor before the HTTP writer receives the body.
The built-in ZIO HTTP bridge now arms an explicit withdrawal when a
GET takes a download. Interruption before handoff spends the descriptor
and stops the transfer. A caller of a raw service that abandons an
already returned body must cancel it. See [response lifetimes](response-lifetime-review-guide.md).

In two December 31 review runs, the probe interrupted ZIO HTTP requests
at random times inside an in-process handler and its body reader. Of
20,000 requests per run, 164 and 161 respectively took the stream
without pulling or canceling it. A second GET received 404. Page
shutdown still released the sources. The timing of the probe determines
how often it hits this window.

The legacy stream tracks source consumption through EOF. Confirming
the final socket write belongs to the HTTP adapter. The separate
[scoped transfer proposal](stream-merge-cancellation-proposal.md#downloads)
describes the wider exchange lifetime.

## Regression checks

Run from the checkout root with the pinned JDK.

```sh
git diff origin/main...HEAD -- modules/spoonbill
nix develop --no-write-lock-file --command sbt --batch --supershell=false \
  -Dsbt.server.autostart=false \
  'spoonbill/testOnly spoonbill.internal.FrontendDownloadOwnershipSpec spoonbill.internal.FrontendConnectionMachineSpec spoonbill.internal.ClusteredOutputAdmissionSpec spoonbill.internal.RemoteReloadSpec spoonbill.server.internal.services.PageStoreServiceSpec spoonbill.server.internal.services.RenderReferenceSpec'
```

Twelve of the original 49 tests failed on `a9800015`. They all passed
on `18e43f97`. In the concurrent claim test, all 16 requests received the same source
before the fix. In an intermediate version a canceled pull rejected
late bytes at delivery but still started an admission check. The new
test made that check fail. Checking for cancellation before freezing
the bytes prevented the spurious failure and kept the page usable.
A second test cancels while admission is pending and checks delivery.

### Follow-up controls

All 83 cases in the original five suites passed on `fbb6b985`. With the new ownership
and service tests against `18e43f97`, four of 51 failed. Both GET and
HEAD exposed a storage error when the owner disappeared between route
and frontend checks. A late chunk denial lost the reload frame, and
ordinary cancellation captured a full stack trace.

Controls at that revision removed synchronization at selection,
canceled a source under the registry lock, skipped cleanup of a failed
announcement, or skipped the route's liveness check. Each broke its
corresponding test.
An intentionally non-returning body cancellation failed its test in
three seconds. The ownership suite uses bounded waits, without a shared
serial executor that could prevent its timeout from running.

The December 31 review fixtures passed 20,000 histories of up to 40 events
(seed 1) and 10,000 threaded races (seed 7). The latter ran three GETs
against cancellation, page close and source completion. Neither run
found a broken rule. These are bounded observations on the JVM.

### Refusal and cleanup together

The expanded [ownership suite](../modules/spoonbill/src/test/scala/spoonbill/internal/FrontendDownloadOwnershipSpec.scala)
failed five of 27 cases on `fbb6b985`. A failing input cancellation
replaced the owner's refusal on GET, HEAD and a page check during a
pull. A refused chunk kept the primary error but lost the cleanup
error. The fifth case canceled the writer while the page check was
pending. A late approval still started a chunk check, which could
then close the page.

The controls cover a synchronous throw, a delayed failure, the same
exception returned by both operations and a reporter that throws.
They also distinguish withdrawal from an actual refusal of a chunk
already under review. All 93 cases in the five suites passed with
the correction. Three runs of the ownership suite with one JVM
processor passed all 81 cases.

### Claim and reload controls

In a temporary copy we moved the claim after the registry lookup
returned. Locking only the lookup let multiple GETs win in four of
6,000 rounds, with up to three winners. With `claim()` also taking
the registry lock, all 6,000 rounds had one winner. Each round
released 16 GETs from one promise. Half ran with two JVM processors
and half with four. The implementation keeps the claim inside the
registry decision.

The ownership suite now holds the publication lock during retirement
until the thread denying a chunk blocks on that lock. Reading the
reload decision before taking the lock lost the reload in this test.
Two other controls claimed cleanup while preserving the reload or
ignored an explicit close with a reload queued. Both left an unused
source open and failed the suite. The cancellation name check also
failed on the anonymous exception in `10d6497b`.

With the changes, all 95 tests in the five suites passed. Three more
runs with one JVM processor passed all 29 ownership tests each.

### The page retires during a check

The test holds a page check pending until the writer cancels, the view
retires, or storage fails and a reload is queued. After approval, both
the writer and the page must still accept work before the chunk check
can start. In a temporary build we checked only the writer. Both
retirement cases then failed on each of two runs. They saw
`SessionAccessDenied` from the extra chunk check.

The six suites above passed all 106 cases. The ownership suite also
passed all 31 cases in three runs with one JVM processor.

## Browser and HTTP experiments

A separate run used standalone, Pekko HTTP, Akka HTTP and ZIO HTTP
with the related I/O fixes in a combined checkout. The client raced
two GETs for 100 numbered chunks of 16,384 bytes each, with and without
a declared length. On the baseline all four unsized pairs completed
with gaps. One standalone pair received 835,584 and 802,816 bytes.
With the fix, in all eight pairs one request received the exact
1,638,400 bytes and the other received 404. Retrying a broken transfer
also returned 404 in every case.

In Chromium, the source failed after five chunks. All four servers
reported a failed download both before and after the change. Before,
the page reloaded once, reset its counter to zero and lost the text.
Afterward it retained the counter at 3 and the text “half a letter”.
The next click advanced the counter to 4. A successful download left
the page intact in both versions.
