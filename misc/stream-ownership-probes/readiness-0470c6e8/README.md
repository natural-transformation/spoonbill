# Is revision 5 ready for the full migration?

**Historical baseline and current regression checks.** The third review tested revision 4 and its proposed repairs.
[PR 163](https://github.com/natural-transformation/spoonbill/pull/163) at
`0470c6e8` already contains the [revision 5](https://github.com/natural-transformation/spoonbill/blob/0470c6e8b715ed629e59c3ae945dd318d733d43a/docs/stream-merge-cancellation-proposal.md)
interpreter. The six recommendations have corresponding decisions in that version.
The following probes exercise its actual code. The first three cases can hang a
transfer, release a handle while work is still using it or deliver a value after
owner withdrawal. The fourth concerns memory retained by a long-lived page.
The [revision 6 proposal](https://github.com/natural-transformation/spoonbill/blob/bc752464d5ba760c4153a6bb2fd944df332a533d/docs/stream-merge-cancellation-proposal.md#what-changed-in-revision-6)
describes the first proposed changes. [Revision 7](../../../docs/stream-merge-cancellation-proposal.md#what-changed-in-revision-7)
distinguishes the changes in the updated PR from the remaining work.

## Reproduce

The table below records the original head. On the updated PR the two
physical-exit observations are now `false`. A read can succeed if there
is no further check after it starts. The updated example uses one
transfer. Both stops wake the writer without rescue, the stopped queue
refuses the offer and the 200 completed hubs leave no producer links.
To repeat the original experiment, run the command in the
[reviewed revision 6 checkout](https://github.com/natural-transformation/spoonbill/blob/bc752464d5ba760c4153a6bb2fd944df332a533d/misc/stream-ownership-probes/readiness-0470c6e8/README.md)
at `bc752464`, which has the same implementation as `0470c6e8`.

From the repository root, run [the Future checks](Readiness.scala) and the existing
scoped suites. Add `native` to run the Cats Effect 3, ZIO 1 and ZIO 2 checks too.

```sh
nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/readiness-0470c6e8/run.sh native
```

The script adds test sources for this sbt session. The Future diagnostic prints
observations so that every case runs even on the affected commit. Read the output
even if sbt exits successfully. The one-second waits bound the observation period.
The fixture then unblocks the operation and checks completion. Immediate snapshots
of `issuerDone` and `receiverDone` can vary with scheduling.

The final line measures retention while keeping the page and handles
reachable. In a local run 20 live offers held all 20 payloads. Spent
offers, exhausted cursors and finished uses each retained zero of 20.
GC timing is diagnostic. The checks separately require 80 closes,
repeated EOF, refused second claims and no retained completed children.

| Case on `0470c6e8` | Observation | Expected after correction |
| --- | --- | --- |
| Stop the receiving page during a blocked write | Writer interrupted, no rescue needed | Same |
| Revoke the input during the same write | Writer never signaled in the observation period. Both runs pending until rescue. | Interrupt the writer and finish both runs without rescue |
| Throw from a selected Future continuation after starting a read | `closedBeforePhysicalExit=true` | `false` |
| Repeat during an `evalMap` step | `closedBeforePhysicalExit=true` | `false` |
| Delay cleanup, stop the queue owner, then offer 42 | `true`, independent reader received `Some(42)` | `false`, pending reader gets `StreamCanceled` |
| Run 200 one-element hubs to EOF under one page | 200 child links remain | Detach terminated producers once the last lane drains |

### 1. One transfer must own both ends

[The example](https://github.com/natural-transformation/spoonbill/blob/0470c6e8b715ed629e59c3ae945dd318d733d43a/modules/effect/src/main/scala/spoonbill/effect/scoped/StreamApi.scala#L221)
opens the input and brackets the sink as siblings. Revocation reaches
[the input traversal](https://github.com/natural-transformation/spoonbill/blob/0470c6e8b715ed629e59c3ae945dd318d733d43a/modules/effect/src/main/scala/spoonbill/effect/scoped/StreamEngine.scala#L487).
The traversal holds the input while waiting for the write. The sink's bracket
does not interrupt the writer until the traversal returns. The test writer
can wake immediately on interrupt. The same writer wakes when the receiving
page stops, because that stop reaches both siblings.

In the [copy trial](copy-trial.diff), one traversal claims the offer before
opening the sink. Each write borrows the yielding input and the sink together.
Revocation reaches both hooks. The blocked transfer finished without rescue,
each resource closed once, and a competing copy failed before a second sink
opened. For the public model I would expose an operation such as
`scope.transfer(source, sink)`. The temporary internal stream of units just
tests the ownership arrangement. A transfer has one terminal result.

Keep the issuer's revocation limited to its live segment. Do not let a spent
offer stop an unrelated suffix. Also test revocation during sink setup, a
late writer exit after interrupt, and simultaneous write and close failures.

### 2. A failed wrapper can finish before the work it started

The [original Future instance](https://github.com/natural-transformation/spoonbill/blob/0470c6e8b715ed629e59c3ae945dd318d733d43a/modules/effect/src/main/scala/spoonbill/effect/Effect.scala)
supports continuation hooks that throw. Its default `delayAsync` flattens
`delay(task)` with `flatMap(identity)`. A strict task can already have started
when the hook on that flatten fails. The [interpreter](https://github.com/natural-transformation/spoonbill/blob/0470c6e8b715ed629e59c3ae945dd318d733d43a/modules/effect/src/main/scala/spoonbill/effect/scoped/StreamEngine.scala#L653)
then receives an exit while the original Future is still pending. The probe
samples that original Future inside `close()`.

Removing just the inner `delayAsync` around `input.read()` failed both
checks. The [physical read trial](physical-trial.diff) removed two more
wrappers. The read then closed after the original Future, with the original
hook error preserved. The step **still closed early**. This trial changes
where instrumentation runs and is unsuitable for adoption.

The backend should own observation of actual exit from the moment an
operation starts. The scope must retain the use until that exit. Apply the
same rule to reads, callback construction, writes, interruption and release.
The effect still owns user-visible failure and instrumentation semantics.

### 3. Queue admission needs the producer's owner

[The queue](https://github.com/natural-transformation/spoonbill/blob/0470c6e8b715ed629e59c3ae945dd318d733d43a/modules/effect/src/main/scala/spoonbill/effect/scoped/StreamQueue.scala#L25)
checks the reader's permission and its own FIFO state. It learns that the
producer's owner stopped when asynchronous cleanup reaches it. The probe
delays cleanup after an independent reader has started, waits for the owner
to return from `requestStop()` and then makes a new offer. A second run
using the ordinary Future backend with its sole cleanup worker occupied
also delivered 42.

The [admission trial](fence-trial.diff) checked the owning scope before
attachment, acceptance and delivery. It refused 42 and the waiting reader
got cancellation. Specify one ordered decision for producer admission,
reader admission, taking a value and promoting a blocked producer. Leave
wakeups outside the lock. Preserve explicit `queue.stop()` as a normal drain.
The trial checks one ordering and does not establish all these races.

### 4. A terminal hub needs a retirement rule

[Opening a hub](https://github.com/natural-transformation/spoonbill/blob/0470c6e8b715ed629e59c3ae945dd318d733d43a/modules/effect/src/main/scala/spoonbill/effect/scoped/StreamEngine.scala#L521)
creates a producer scope. Its upstream cursor can finish while the producer
scope stays linked until page shutdown. The count measures retained child
links. It says nothing about open file descriptors. Let the router decide
when a terminal producer has no more deliverable lanes. The scope can then
retire the producer. Detaching the last lane from a still-live hub must
preserve the ability to subscribe later.

## Native delivery

[Matrix](https://github.com/natural-transformation/spoonbill/blob/bc752464d5ba760c4153a6bb2fd944df332a533d/misc/stream-ownership-probes/readiness-0470c6e8/native/Matrix.scala) checks six plan shapes under `open` and `use`,
including stop, failure after deposit, read and step failures and a separate
cleanup error. Check for 216 cases per adapter and no mismatch lines.
[NativeGate](https://github.com/natural-transformation/spoonbill/blob/bc752464d5ba760c4153a6bb2fd944df332a533d/misc/stream-ownership-probes/readiness-0470c6e8/native/NativeGate.scala) isolates withdrawal before acceptance
and interruption after it. The [native contract suites](../../../modules/effect/src/test/scala/spoonbill/effect/scoped/NativeStreamContract.scala)
now exercise both controls in the regular test build. All 648 cases
and 48 gates passed. An early
control that failed to forward the native `guarantee` lost reports before
acceptance. The corrected wrapper preserves that existing effect contract.

In a separate instrumented run of the [native diagnostic](../revision-5/native/README.md)
with 18,000 programs per adapter from seed zero, 31 injected errors had no
matching failed worker exit or receipt. Three had a failed worker exit and
no receipt, one on ZIO 1 and two on ZIO 2. All three traces showed publication,
acceptance and then withdrawal. No duplicates appeared. The diagnostic
counts vary by schedule. The deterministic gates reproduce the boundary.
A host that must observe the end of a transfer needs an explicit receipt
owned by the exchange, independent of a cancelable caller's continuation.

## Trying the controls

The copy, fence and physical-read trials use `0470c6e8`. Each
was compiled against that checkout in a separate temporary directory.
Test one at a time in a disposable checkout of `bc752464` with its
original runner. For example, to isolate the transfer change, run

```sh
probe=misc/stream-ownership-probes/readiness-0470c6e8
git apply --check "$probe/copy-trial.diff"
git apply "$probe/copy-trial.diff"
nix develop --no-write-lock-file --command bash "$probe/run.sh"
```

No patch here has been qualified for public use. These checks cover the
scoped interpreter and synthetic resources. Browser transfers, real sockets,
abandonment before the first body pull and connection reuse still need
end-to-end tests once the ownership contracts are settled.

## Supplemental controls

[controls.sh](controls.sh) uses a fresh temporary build at `bc752464`.
That commit contains the original implementation and readiness fixtures.
The argument controls the number of cases per native runtime. Use 100
for a smoke test or 18,000 for the size of the original sample.

```sh
nix develop --no-write-lock-file --command bash misc/stream-ownership-probes/readiness-0470c6e8/controls.sh 100
```

1. [BusyWorker](BusyWorker.scala) holds the only cleanup worker. The
   original queue still accepts 42 after its owner has stopped.
2. [Removing one suspension](read-only.diff) leaves both early closes
   observable. The script checks the original read and step Futures.
3. [Temporary tracing](trace.diff) marks publication, acceptance and
   withdrawal for each injected exception. Inspect any trace printed
   with `failedExit=true`. These races depend on scheduling. The
   script imposes no minimum count. This diagnostic keeps strong
   references for one process and must stay outside the normal build.
