# One reader per browser download

`access.uploadFile` offers one stream to a browser. Two GETs for the
same link used to divide its chunks between them. Without a declared
size, both downloads could appear complete. Separately, a source error
could close the page and erase text the user had typed.

## Follow one request

1. [PostService](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/PostService.scala)
   checks the original page. [Frontend](../modules/spoonbill/src/main/scala/spoonbill/internal/Frontend.scala)
   checks interaction authority before selecting the descriptor. The
   [legacy bridge](../modules/spoonbill/src/main/scala/spoonbill/server/internal/SpoonbillServiceImpl.scala)
   remains unavailable to guarded sessions.
2. The registry monitor orders the first GET's move from available to
   serving. Another GET gets 404, even before the first pull or after
   a disconnect. Offer a fresh stream to retry. HEAD returns metadata
   and an independent empty body while the descriptor is registered.
   Other methods receive 404 and leave the stream available.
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
   response fails its outstanding and later pulls so the HTTP writer
   cannot end a partial unsized body as a successful download.

| When the page changes | What the caller sees |
| --- | --- |
| The original owner is lost before the response | GET and HEAD receive 410. An unrelated storage error keeps its original meaning. |
| A retired view stops accepting work before reload | New GETs and HEADs are refused. Pending or subsequent pulls fail, including a late EOF. |
| The writer cancels during the page check | A late approval starts no chunk check. The download ends without closing the page. |
| A chunk check already started before the writer canceled | A genuine denial still fences the page. |
| A chunk check fails after storage failure queued a reload | The download fails. The plain socket can still deliver its reload frame. |
| The server closes the page | Unused offers and active bodies are canceled. An already exhausted body still replays EOF. |

The server can keep a page alive until its idle timeout after a tab
closes. Cancellation asks the source to stop. A blocked source may
still need to finish a read. Akka HTTP and Pekko HTTP can log a
truncated response at error level. The expected cancellation exception
omits its stack trace by default.

Selection and delivery to the consumer are separate. If the recipient
fails after selection, for example in a throwing Future continuation,
the GET has still spent the descriptor. A recipient abandoning a body
must cancel it. Otherwise the source can remain registered until page
shutdown, including when a transport never starts its first pull.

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
  'spoonbill/testOnly spoonbill.internal.FrontendDownloadOwnershipSpec spoonbill.internal.FrontendConnectionMachineSpec spoonbill.internal.ClusteredOutputAdmissionSpec spoonbill.internal.RemoteReloadSpec spoonbill.server.internal.services.PageStoreServiceSpec'
```

Twelve of the original 49 tests failed on `a9800015`. They all passed
on `18e43f97`. In the concurrent claim test, all 16 requests received the same source
before the fix. In an intermediate version a canceled pull rejected
late bytes at delivery but still started an admission check. The new
test made that check fail. Checking for cancellation before freezing
the bytes prevented the spurious failure and kept the page usable.
A second test cancels while admission is pending and checks delivery.

### Follow-up controls

All 83 cases in the five suites above passed on `fbb6b985`. With the new ownership
and service tests against `18e43f97`, four of 51 failed. Both GET and
HEAD exposed a storage error when the owner disappeared between route
and frontend checks. A late chunk denial lost the reload frame, and
ordinary cancellation captured a full stack trace.

Further controls removed synchronization at selection, canceled a source
under the registry lock, skipped cleanup of a failed announcement, or
skipped the route's liveness check. Each broke its corresponding test.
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
