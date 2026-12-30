# One reader per browser download

`access.uploadFile` offers one stream to a browser. Two GETs for the
same link used to divide its chunks between them. Without a declared
size, both downloads could appear complete. Separately, a source error
could close the page and erase text the user had typed.

## Follow one request in Files changed

1. [PostService](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/PostService.scala)
   checks the original page. [Frontend](../modules/spoonbill/src/main/scala/spoonbill/internal/Frontend.scala)
   checks interaction authority before selecting the descriptor. The
   [legacy bridge](../modules/spoonbill/src/main/scala/spoonbill/server/internal/SpoonbillServiceImpl.scala)
   remains unavailable to guarded sessions.
2. The registry monitor orders the first GET's move from available to
   serving. Another GET gets 404, even before the first pull or after
   a disconnect. Offer a fresh stream to retry. HEAD returns metadata
   and an independent empty body while the descriptor is registered.
   Other methods cannot take the stream.
3. Serving keeps the source reachable for page shutdown. If output
   admission applies, freeze each chunk before the check. A source
   or conversion error stops only this download. A denied output
   check still closes the page and cancels its other downloads.
4. Cancellation and EOF compete to detach the same entry. Call the
   source outside the monitor. Page shutdown and failed pulls start
   cancellation without waiting for a finalizer that might need its
   consumer to return. Only normal EOF can replay EOF. A canceled
   response fails its outstanding and later pulls so the HTTP writer
   cannot end a partial unsized body as a successful download.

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
  'spoonbill/testOnly spoonbill.internal.FrontendDownloadOwnershipSpec spoonbill.internal.ClusteredOutputAdmissionSpec spoonbill.server.internal.services.PageStoreServiceSpec'
```

Twelve of the 49 tests failed on `a9800015`. All 49 passed here.
In the concurrent claim test, all 16 requests received the same source
before the fix. In an intermediate version a canceled pull rejected
late bytes at delivery but still started an admission check. The new
test made that check fail. Checking for cancellation before freezing
the bytes prevented the spurious failure and kept the page usable.
A second test cancels while admission is pending and checks delivery.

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
