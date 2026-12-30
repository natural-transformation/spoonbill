# Evidence for streams, cursors and ownership

The [revision 7 proposal](stream-merge-cancellation-proposal.md) separates
the private core corrections from the proposed application migration.
The public baseline is `2124fe2a`. The [fixture archive](../misc/stream-ownership-probes/README.md)
contains the historical trials and current checks. The local runs used
JDK 21 and Scala 3.3.9.

## Round 10 review

The [implementation diff](https://github.com/natural-transformation/spoonbill/compare/af118e3d416c00f91242826fb82c70538bbcff9f...995e9bf0ed4faa6f2e6c02a9ff979c1a29a2972d)
covers two failure paths and the expanded diagnostic. The
[guide](scoped-stream-core-review-guide.md#round-10) describes the
independent regression tests.

### One native cause, different reported errors

At `af118e3d` a defect in a parallel step could reach the creator
observer as the original error and the worker exit as an interruption.
The scope then had two unrelated error identities. A stop followed
by an exception inside `map` reproduced the extra report on ZIO 2.
During use, read or close the caller could lose the exception entirely.
The fix uses the same primary error selection for observation, worker
exit and rollback. The tests compare the actual throwable objects.

I ran the round 10 `WhoHears` fixture with all three failure shapes
on each ZIO version. These are timed samples with different schedules.

| Version | Runtime | Pages | Injections | Wrong recipients or extra reports |
| --- | --- | ---: | ---: | ---: |
| `af118e3d` | ZIO 1 | 591 | 336 | 181 |
| `af118e3d` | ZIO 2 | 660 | 380 | 189 |
| `995e9bf0` | ZIO 1 | 11,156 | 7,267 | 0 |
| `995e9bf0` | ZIO 2 | 11,339 | 7,563 | 0 |

The last two samples also counted 41 interruptions after acceptance
and two failures lost before the engine observed them. The fixture
classifies these separately and allows several consumers of a shared
failure. The separate `Failures` fixture still elicited native ZIO 1
diagnostics for dying parallel branches. These counts cover only the
stream reporter and caller.

### Distinct failures during opening

With the same backend error returned at both observation points,
disabling one observer could pass the old tests. A staged handoff
instead returned B after creation failed with A. The caller got A,
but the reporter got B twice. The opening decision now retains the
exact secondary cause that it sent to the reporter. A trial that
ignored any failed worker answer after resolution could also admit
a stale handle. The delayed answer test rejects that behavior.

A factory that returned before a detached creation finished could
also report its own error twice. The opening now stops immediately
with that cause and keeps its reservation for the late result.
Returning early without an error also starts the stop hook and
rejects the missing handoff. Both trials ended with zero reads and
one close. The focused suites passed 1,068 cases.

### Expanded native diagnostic

The first attempt rethrew errors inside `recoverF`. The earlier ZIO 2
adapter could invoke a failing handler twice, counting 1,031 converted
errors from only 858 injections. CE3 also printed errors from the
parallel test branch. The [revised diagnostic](../misc/stream-ownership-probes/revision-5/native/README.md)
separates conversion from recovery, requires unique converted objects
and keeps the CE3 failure on the supervised fiber.

With 3,000 programs per adapter, 2,264 failures included 680 throws
in `map` and 673 with a parallel sibling. There were 874 optional
cleanup replays, zero duplicate deliveries and zero unexpected
reporter calls. Twenty-one injections had neither a recipient nor a
failed worker exit. All observed failed exits had a recipient in this
run. The [ordinary delivery limit](stream-merge-cancellation-proposal.md#errors-and-cleanup)
still applies. The executor counts for ten ready values remained
19 rounds on each native adapter and two on Future.

### ZIO 1 worker exit

The [round 6 replay](../misc/stream-ownership-probes/round-6/README.md)
on `995e9bf0` timed out once in 24,305 stops during `using` on ZIO 1.
All handles closed. One operation still held the scope open. The
runtime logged a `ClassCastException` in `FoldCauseMFailureFn`
while invoking a continuation with `BoxedUnit`. The worker had been
responsible for reporting its own result in a last continuation.
Repeating the stop trials on the previous head, this head and the
combined implementation did not reproduce the fault in 946,493 pages.
In an isolated ZIO 1.0.18 control, timing barriers around suspension
and interruption reproduced the same cast failure with a bare
`effectAsync` and one interrupt, before callback registration ran.
The installed dependency and the repository build were unchanged.

The [revised backend](../interop/zio/src/main/scala/spoonbill/zio/Zio1StreamBackend.scala)
registers with the worker's native scope. Either the scope has already
closed and supplies its exit immediately, or the registered observer
receives it on close. It handles a failure of the worker itself as
well as the task result. This protects the work ticket. It does not
repair the runtime or guarantee the exit of unrelated child fibers.
The [tests](../interop/zio/src/test/scala/spoonbill/zio/Zio1StreamBackendSpec.scala)
exercise both orders with success, task failure and a defect before
the worker can return a task result. An isolated trial ran 259,960
stops during `using`, 288,436 during `use` and 541,781 during `scoped`
without a timeout or an open handle. The controlled executor counts
were unchanged.

## Round 9 review

The [page check](../misc/stream-ownership-probes/round-8/page.sh)
now includes both the executor and the load fixtures. It passed from
a fresh archive. The tighter migration check failed on CE3 and both
ZIO versions. Future passed. The [control measurements](#small-sources-under-load)
show why faster iteration alone cannot meet the native target.

### A creator interrupting itself

I tried the [application recovery change](https://github.com/natural-transformation/spoonbill/pull/168)
with the reviewed stream code. On both ZIO versions a native interrupt
during use or close still produced `StreamCanceled`. During creation
alone it became an ordinary `CancellationException`. Application
recovery translated the interruption before the interpreter saw it,
so the reservation recorded a failure. Both new creator tests
reproduced the difference.

Observing the native cause before recovery restored the same stop
result at all three points. A typed error or defect carrying a
`CancellationException` still reached the caller as the original
object. The first ZIO 1 trial also printed the creator's defect as
an unhandled daemon failure. Installing a runtime reporter reproduced
the duplicate. Returning the creator's `Exit` to its joining owner
removed that report. In a separate gated test on CE3 and both ZIO
versions, a real failure after owner stop reached the reporter once.

### Delivery and optional replay

The [native diagnostic](../misc/stream-ownership-probes/revision-5/native/README.md)
still treated retained cleanup as delivery after round 7 made the
reporter responsible for hidden cleanup. Its first run flagged 222
apparent duplicates in 3,000 programs. The revised check counts each
report and each outward error. It records `awaitReleased()` separately.

On `423a01a8`, 3,000 programs per native runtime injected 2,346
failures, with 880 cleanup replays and zero duplicate deliveries.
That generator returned typed failures through delayed effects and
callbacks. The sample did not cover a ZIO defect alongside an
interrupted sibling.
Fifteen injections lacked both a recipient and a matching failed worker
exit. One ZIO 1 opening had a failed worker exit without an outward
error or report. Seeds reproduce a plan but cannot fix its schedule.

I traced the acceptance commit in `deliverFailure` on temporary
builds, 12,000 programs per ZIO version on the core and again with
PRs #164 through #168 included. All 14 unmatched failures with a
failed worker exit had already been accepted. Another 83 injections
had no corresponding failed exit. This is the existing
[ordinary delivery limit](stream-merge-cancellation-proposal.md#errors-and-cleanup).
The trace was confined to the experiment.

The separate round 8 `WhoHears` fixture, with its wrapper forwarding
`observeFailure`, ran 77,590 pages on the combined build. Across
61,296 typed failure injections it found no recipient mismatches outside the two
known limits. It counted 66 interruptions after handoff and two
failures lost before the engine observed them.

## Round 8 review

The PostgreSQL-backed build through `d1a50f73` passed 5,111 ScalaTest
cases and 42 ZIO tests. Six conformance cases were canceled for missing
storage fixture capabilities. Core purity and package checks passed.

### Reporting and creation

With reporting deliberately moved inside the page monitor, the new
lock test failed. The reporter could no longer wait for another thread
to inspect the page. A dedicated inspection thread makes this test
independent of the size of the shared pool.

On CE3 3.3.12 a creator can fail before the parent joins. An immediate
executor made the runtime report that failure even though the parent
received and handled it. Returning the failure as data from the child
until the parent joins removed that extra report. A canceled creator
still returns cancellation. A separate failed rollback stays suppressed
on the original commit failure.

The supplied `prints` step ran randomized CE3 pages with failure
injection for 20 seconds per variant. On `bbbed5c7`, 29,944 failures
produced 30 extra stack traces. The proposed handoff produced zero
in 26,076 failures. Neither sample found a wrong recipient. In 30 and
27 cases respectively the host interrupted a caller after acceptance.
The [ordinary delivery limit](stream-merge-cancellation-proposal.md#errors-and-cleanup)
still applies. The deterministic handoff test failed on the old code
and passed on the revised implementation.

### Small sources under load

I repeated the [round 8 page measurement](scoped-stream-core-review-guide.md#remaining-limits)
on `d1a50f73`. The time is the median in milliseconds per page. The
fixture uses four JVM processors and discards the first quarter of
8,000 idle or 40 loaded samples. The shared machine was also running
tests. The published control took 0.001–0.007 ms across these cases.

| Competing fibers | CE3 | ZIO 1 | ZIO 2 |
| ---: | ---: | ---: | ---: |
| 0 | 0.162 | 0.186 | 0.139 |
| 200 | 32.708 | 27.272 | 101.120 |
| 1,000 | 187.732 | 148.591 | 193.980 |

The timings vary substantially, especially for CE3 and ZIO 2. The
[round counter](../misc/stream-ownership-probes/round-8/Turns.scala)
drains tasks already queued as one batch, then counts newly queued
tasks as another round. It subtracts the empty effect's cost. With two
JVM processors the counts were

| Operation | Future | CE3 | ZIO 1 | ZIO 2 |
| --- | ---: | ---: | ---: | ---: |
| Published, ten values | 0 | 0 | 0 | 0 |
| Scoped `useResource`, no reads | 1 | 10 | 10 | 10 |
| Scoped `use`, no cursor pulls | 2 | 15 | 15 | 15 |
| Scoped `foreach`, EOF only | 2 | 19 | 19 | 19 |
| Scoped, ten values | 2 | 19 | 19 | 19 |
| Scoped, 100 values | 2 | 23 | 21 | 19 |
| Ten separate pulls | 2 | 35 | 35 | 35 |

The round 9 controls isolate the cost of opening and closing a resource,
opening a cursor and returning early, and reading to natural EOF. Empty
and ten-value traversals take the same number of rounds. Even the bare
resource exceeds the proposed nine-round native budget, so a change
confined to the loop cannot reach it. The separate Future pulls schedule
four tasks in two rounds.

The [page runner](../misc/stream-ownership-probes/round-8/page.sh)
checks `foreach` at 10 and 100 values. The proposed migration targets
are 9 and 13 native rounds and 2 for both Future cases. Optimizing
these paths must preserve actual worker exit, stop and release order.

## Round 7 review

I ran the supplied probes on `b3f82853`, their proposed patches in
scratch builds and the revised code through `196763b2`. The
[review guide](scoped-stream-core-review-guide.md#round-7) links the
commits and gives [local replay instructions](scoped-stream-core-review-guide.md#local-review).
All 1,041 focused tests passed. A fresh archive replay also passed
all 35,000 cleanup trials. At 1,000 busy fibers that replay measured
6.57 ms for another thread's answer.

### A close with no observer

`CloseErrors` starts a root, forces a release failure and observes the
outward result and the reporter. It never requests `awaitReleased()`.
The original native matrix counted that optional replay as delivery.
Removing it from the count exposed 60 failing histories on each native
runtime. In a separate stress run each applicable backend ran 5,000
trials per row. A Future host requests stop explicitly.

| How the root ended | Trials | Missing on reviewed head | Missing after correction |
| --- | ---: | ---: | ---: |
| Stop on Future, CE3, ZIO 1 and ZIO 2 | 20,000 | 20,000 | 0 |
| Host interruption on CE3, ZIO 1 and ZIO 2 | 15,000 | 14,986 | 0 |

Both the trial patch and the implementation reported one failure in
every stress case. A separate normal exit delivered the failure to its
caller. With two failing closes after stop, both errors reached the
reporter. A distinct body failure stayed primary. See the [outcome
rules](stream-merge-cancellation-proposal.md#errors-and-cleanup).

The implementation derives both recipients from one outcome. This
also covers a child completing while its parent is still live. The
new tests failed with the reviewed engine in two Future cases and 61
CE3 cases, including host withdrawal. Disabling supervisor withdrawal
alone failed that new native case. Dropping a late body failure failed
the two-close test. A reporter throwing during root cleanup left the
result and repeated release observations intact.

### ZIO 1 under executor load

The idle timings in round 6 missed an extra queue turn in
`ZIO.fromPromiseScala`. I reran `BusyPromise` with four JVM processors.
Each competing fiber works for 50 µs before yielding. These are sample
median microseconds from another thread giving the answer until the
waiting fiber continues.

| Busy fibers | Before registration fix, `4ef41177` | Reviewed `b3f82853` | Trial patch | Current wakeup |
| ---: | ---: | ---: | ---: | ---: |
| 0 | 4.8 | 6.6 | 5.7 | 7.9 |
| 20 | 92.0 | 171.1 | 92.5 | 90.2 |
| 200 | 1,245.8 | 2,506.3 | 1,253.2 | 1,319.2 |
| 1,000 | 6,413.7 | 12,819.2 | 6,420.2 | 6,546.7 |

At 1,000 competing fibers an immediate answer took 6,396.8 µs on
`4ef41177`, 0.7 µs on the reviewed head and 0.6 µs with the change.
The idle cross-thread sample was slower. These timings describe the
wait alone. [ZioPromiseSpec](../interop/zio/src/test/scala/spoonbill/zio/ZioPromiseSpec.scala)
uses a manually driven executor to check the invariant directly.
The answering thread submits the waiting fiber once. The fiber
performs the application error conversion. An immediate answer needs
no additional submission.

### Related findings

- Both ZIO adapters can cut off `promiseF` registration on the reviewed
  head. The interrupted `AsyncTable.getFill` owner left a second reader
  and a later reader pending on both versions. The adapter correction
  has its own review. The scoped stream interpreter uses `promise`.
- The round 7 reviewer reproduced the earlier ticket failure in 26 of
  27 contention runs across two, four and eight processors. The
  held-launch case also passes on the faulty engine. It checks stopping
  before entry once the ticket exists. Keep the contention regression
  for the window while the stop action becomes visible.
- [PR #166](https://github.com/natural-transformation/spoonbill/pull/166)
  covers the independent hub performance comparison, including the
  longer all-active trials and the discarded one-pass experiment.

## Round 6 review

The sixth review examined `4ef41177`. Its first four recommendations
belong to the correctness changes here. High-fanout performance is a
separate change. The [review guide](scoped-stream-core-review-guide.md#round-6)
lists the commits. The [optional runner](../misc/stream-ownership-probes/round-6/README.md)
uses the supplied review sources with the committed implementation.
The figures below are individual local samples. Number of trials and
race frequency depend on scheduling.

The PostgreSQL-backed full build passed 5,102 ScalaTest cases and
42 ZIO tests. Six conformance cases were canceled because the fixtures
lack the required storage capabilities. The purity guard checked 20
core files and 70 machines. The package check covered 28 modules and
68 packages. Both passed.

### Stop during launch

On the reviewed head, a second thread could finish a job between
publishing its stop action and storing the work ticket. The exit
callback then had no ticket to return. Even a parent with no more
user work had to wait. I reproduced this on all four backends.

| Page stop workload | Pages | Unfinished after the wait | Open handles |
| --- | ---: | ---: | ---: |
| Reviewed head, repeated nested scopes and sessions | 239,214 | 49 | 18 |
| Corrected admission, all 13 operations | 868,131 | 0 | 0 |
| Native host interruption, four operations | 181,128 | 0 | 0 |

I used the supplied `StartStop` probe with four threads and a two-second
wait per page. The first run allowed five seconds of sampling per
operation, the second three and the last four. The scopes and sessions
control exposed the race without any hub or queue. A separate gated
test now holds the worker before entry and verifies that the page
can finish, the child unlinks and late dispatch cannot run user code.

The proposed one-line repair passed its review test. I used the
stronger alternative in [StreamEngine](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamEngine.scala).
Both consumer and cursor jobs close over the immutable ticket before
they can be stopped. The mutable reference in the reader concerns only
the caller's remaining authority to withdraw a demand.

On the old implementation the 20,000-iteration contention test timed
out with one and two JVM processors and passed with four. The corrected
implementation passed with all three settings. A passing contention
run alone cannot rule out the race.

### ZIO 1 registration

A read held inside `promise` registration reproduced the exact ordering
failure. CE3 and ZIO 2 registered before close. ZIO 1 ran the finalizer
and closed the handle first. The review's atomic cell and the revised
[ZioEffect](../interop/zio/src/main/scala/spoonbill/zio/ZioEffect.scala)
both restored registration before close.

| ZIO 1 control | Reviewed head | Synchronous registration then interruptible wait |
| --- | ---: | ---: |
| Undo before registration finished | 5,289 of 123,111 | 0 of 159,586 |
| Canceled offer delivered to a reader | 1,007 of 13,297 | 0 of 16,172 |
| Outstanding reads after subscriber churn and EOF | 33 in 24,045 visits | 0 in 14,843 visits |
| Outstanding reads after churn and source failure | 4 in 16,761 visits | 0 in 26,320 visits |
| Reports of that unclaimed failure | 0 | 1 |

These stress samples preceded the final change to reporting a throw
after a successful callback. The [adapter tests](../interop/zio/src/test/scala/spoonbill/zio/ZioPromiseSpec.scala)
also check the late throw with a normal and a throwing reporter.
Registration gets a fresh Scala promise per execution. Its value is
an `Either`, so a callback carrying an `InterruptedException` reaches
the typed error mapping with the original identity. Duplicate answers
cannot replace the first. A registration defect before any answer
remains a defect. If a callback already won, the selected runtime hears
the late defect once.

The supplied `PromiseCost` timing loop ran 12 samples per case, discarding
the first five. In one reverse-order comparison, median immediate replies
took 226 ns on the old adapter, 262 ns with the review cell and 258 ns
with the final implementation. Cross-thread replies took 11.04, 13.93
and 13.58 µs respectively. Other runs changed the ordering. The extra
wait can cost time. The simpler standard promise keeps a single owner
of completion and avoids a second callback protocol.

**Initial observation for `promiseF`.** Holding the effect returned by
a ZIO 1 `promiseF` registration in a synchronous step allowed its
caller's finalizer to run first, on interruption and on an early reply.
The scoped interpreter uses `promise`. The effectful variant starts
separate work and has existing callers in session and component
handling. This PR leaves its contract unchanged. See the
[round 7 findings](#related-findings) for both ZIO versions.

### Receipts, timeouts and hub retirement

* The supplied adapter test failed to compile because `StreamControl`
  is private. [HostReceiptSpec](../modules/effect/src/test/scala/spoonbill/effect/HostReceiptSpec.scala)
  inspects a write failure and a separate close failure from outside
  the interpreter. It handles only the write failure. The reporter
  receives the close failure once. A different receipt rejects the cause.
* In the supplied `EvidenceMain` probe, a failed input close prevented
  `finish`. A failed destination close followed a successful `finish`.
  Both outcomes had a primary and a cleanup cause. A sink must keep
  evidence of its commit when that distinction matters.
* With 4,000 timed calls per adapter, canceled direct opens left three
  CE3, four ZIO 1 and seven ZIO 2 inputs without a returned cursor
  until page exit. Timed `use` left zero. Neither approach left any
  handle after the page ended. For a retryable wait, keep the same
  read alive as described in [reader settlement](stream-merge-cancellation-proposal.md#reader-settlement).
* Removing the terminal withdrawal transition made the owner hang
  with an unread tail. Calling the hub directly inside the subscriber
  commit blocked an independent query of that subscriber. Each
  deliberate change failed its own [HubSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/HubSpec.scala)
  case. Both tests also passed three repeated one-processor runs.
* The supplied generated hub tests completed 12,969 programs with
  zero mismatches. A five-round sweep of Future continuation failures
  covered 795 injected throws across copies, claims, receipts, hubs
  and queues. All had the expected disposition.

The loopback fixture completed 19,260 exchanges across all four
backends with a 1.5 second socket read limit and no reported check
failures. Without that limit, 20 of 4,761 Future and seven of 5,192
ZIO 2 exchanges still had not finished at the fixture's deadline.
They retained open handles and partial files in the temporary
directories. These are synthetic transports. The measurements do
not set a default timeout for the library or qualify an HTTP adapter.

### High fanout

At 1,000 subscribers with one stalled, the scoped Future hub took
30.9 ms per source message in one sample. The ZIO 2 readers received
12 to 138 of 1,000 messages in 25 seconds. The producer checked for
demand and room by walking the lane map after each subscriber event.
The follow-up performance branch keeps the derived counts with that
map and checks them against full scans. This PR retains the original
routing representation so correctness and cost can be reviewed
independently.

## Revision 7 implementation

The fifth review examined `4d94b6b4`. I compared it with the first
three review patches in temporary builds. I used the fourth patch as
a trial. The implementation uses the existing pure routing decisions,
keeps `Opening` sealed and registers a single-use receipt on the same
boundary as its transfer. The [review guide](scoped-stream-core-review-guide.md)
links each implementation commit and the tests that exercise it.

### Build verification

The implementation at `78349d05` passed 1,021 focused tests. The
PostgreSQL-backed full build passed 5,088 ScalaTest cases and 42 ZIO
tests. A separate checkout combined that tree with the pool changes
from `e130aa3b..d718f0ef` and the public hub changes from
`2124fe2a..494822ca`. It passed 5,107 ScalaTest cases and 42 ZIO tests.
Each build canceled six fixture-specific cases whose required storage
capabilities were absent. Both passed the core purity checks across
20 core files and 70 machines and the package checks across 28 modules
and 68 packages. The [local commands](scoped-stream-core-review-guide.md#local-review)
cover both checks.

### Opening, cancellation and ownership

* **Opening withdrawal.** The old code returned from `open`, `offer`
  and `hub` while a factory or stop hook still used the enclosing
  resource. I reproduced 12 failing arrangements per native adapter,
  including page and host stops. Future passed. Joining the opening
  branch fixed those 36 failures. All 63 checks including controls
  passed on the updated core. The caller waits only for its child.
* **Runtime boundaries.** All four backends previously let another
  runtime take the queue value or the hub's first value. The original
  queue reader then timed out. After the fix, the foreign call fails
  before attachment. The home runtime still gets the first value.
* **Failure identity.** Before correction, the caller got the read
  failure and the reporter logged it again if close returned that
  same exception. A first fix reused the local primary. An extra
  [receipt case](../modules/effect/src/test/scala/spoonbill/effect/scoped/ReceiptSpec.scala)
  failed when the writer and a claimed input's close returned the same
  exception. The stopped segment only knew about cancellation. Its
  cleanup now recognizes the enclosing traversal's primary at the
  acknowledgment. Independent causes remain independent.
* **Future dispatch.** Refusing a cleanup or hub submission stranded
  all four [rejection cases](../modules/effect/src/test/scala/spoonbill/effect/scoped/FutureDispatchSpec.scala).
  Trying a fallback without claiming entry let a queued original run
  too. I observed six backend entries instead of five for cleanup and
  twelve instead of eleven for the hub. A shared entry decision lets
  exactly one attempt run. All four cases pass.

### A deadline can discard a committed take

These observations use the supplied `LostEvents` fixture on
`4d94b6b4`. Each number counts accepted events the application missed.
The queue may hand over a value before a caller is canceled. The
session then has to close before `use` returns.

| Polling method | Events per adapter | CE3 | ZIO 1 | ZIO 2 |
| --- | ---: | ---: | ---: | ---: |
| Fresh pull per 2 ms deadline | 6,000 | 668 | 669 | 583 |
| One pull across 2 ms waits | 6,000 | 0 | 0 | 0 |
| Fresh pull per 100 ms deadline | 300 | 1 | 3 | 1 |
| Fresh pull per 100 ms deadline with 10 ms close | 300 | 37 | 37 | 37 |
| One pull across 100 ms waits with 10 ms close | 300 | 0 | 0 | 0 |

Keep one pull running. Apply the deadline only to a wait on that
operation. The [native tests](../modules/effect/src/test/scala/spoonbill/effect/scoped/NativeStreamContract.scala)
hold close open and cancel the join. A later join still gets 42.
The API deliberately provides no automatic replay after a committed take.

### Transfer, receipt and hub trials

The figures below come from timed runs using the separately supplied
round 5 probes. The [optional runner](../misc/stream-ownership-probes/transfer/README.md#optional-round-5-review-replay)
includes the adapter needed for those fixtures. The measured runs used
eight seconds per timed probe, with the backends in separate JVMs.
Run counts vary with scheduling. These tests use synthetic sources
and sinks.

| Check | Observation |
| --- | --- |
| Transfer | All 13 acceptance cases and seven sink traces on each backend matched. This includes 20,000 values, empty EOF, revocation during setup, no finish on stop and independent failure of write and close. |
| Random plans | 62,370 programs, including 22,716 stops during waits. No wrong result, premature disposal or stranded program. |
| Revocation near segment end | 98,589 races. Each copy either stopped before its suffix or completed the entire suffix. |
| Wait for a peer at every step | The 184 waits before disposal ended. The 52 deliberately blocked closes required rescue, 26 per end. Neither close may wait for its peer. |
| Native write failure against caller cancellation | Of 79,872 injected failures, the host handled 37,964 and the reporter received 41,908. Zero losses and zero double reports. |
| All 20 subscribers leave near failure | On the old head 23 of 101 runs were silent. On the scoped implementation none of 1,421 were silent. A further 1,929 runs with 19 leaving also had no silent failure. |

The old hub retained 200 child links for 200 exhausted producers on
every backend. The revised hub retained zero in the same check. A
replacement could join during an outstanding read. Slow and idle
subscribers received the expected tail. A source failure with zero
lanes caused one report. With one or two active lanes, each got the
failure with no fallback. Each accepting page has its own reporting
duty if its caller subsequently withdraws.

The first purity run flagged the hub file's import from the runtime
package. The callback-bearing lane now lives in the interpreter.
The [hub model](../modules/effect/src/main/scala/spoonbill/effect/scoped/HubMachine.scala)
composes the pure routing machine and returns identities of canceled
pulls. The interpreter constructs cancellation errors and dispatches
callbacks. The guard passed unchanged. Another 945 races with all
subscribers leaving and 1,194 with one staying had no silent failure.

[ReceiptSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/ReceiptSpec.scala)
checks all 630 distinct permutations of two completion events, two
primary acknowledgments, one cleanup acknowledgment and two end
events. The first acknowledgment or exchange end wins per cause.
[HubMachineSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/HubMachineSpec.scala)
checks 240 detach, exit and owner-stop orders for two lanes. A
matching failure must belong to the exact pull that was offered it.

### Regressions and failed controls

The review reported that CI caught 34 of the original 57 planted
defects and all five new ones at `4d94b6b4`. I ran selected mutations,
without repeating the whole campaign.

* Removing keyed queue withdrawal let each native adapter retrieve
  the canceled second offer. Removing protection around the blocking
  file read failed the new check on all three. Moving CE3 creation
  inside the outer mask made an intrinsically canceled creator
  publish a handle. The unmodified cases all passed.
* The [queue walk](../misc/stream-ownership-probes/queue-admission/README.md)
  reproduces 64 inconsistent owner-first decisions. The checkout
  passes 42,174 serial histories, 24,264 one-sided stops and 6,898
  shared stops.
* With asynchronous cleanup the Future tests missed removal of the
  source use three times in three trials and removal of the sink use
  once in three trials. Running cleanup synchronously in that fixture
  exposed both mutations on each repeat. Production retains its own
  dispatcher.
* In 9,000 [ordinary native programs](../misc/stream-ownership-probes/revision-5/native/README.md)
  eight injected errors had no matching failed worker exit. No failed
  exit lacked a recipient and no failure was reported twice in this
  sample. Earlier runs below show why ordinary delivery still cannot
  prove later application handling.

### Memory and elapsed time

The [retention check](../misc/stream-ownership-probes/readiness-0470c6e8/Readiness.scala)
keeps the page and handles reachable. All 20 live controls retained
their payloads. No payload remained in any group of 20 spent offers,
exhausted cursors or completed uses. The probe also counts 80 releases,
retries the spent claims, repeats EOF and counts active children.
Weak reference counts depend on GC. A separate four-backend run also
observed zero retained payloads in the three retired groups.

The [sustained Future workload](../misc/stream-ownership-probes/transfer/README.md)
used one long-lived page, four active processors, a 2 GiB heap and eight
warmups per phase. Each phase measured 128 one-shot transfers of 1 MiB.
Every phase checked 8,192 writes, 128 finishes, 256 closes, a checksum,
no read-ahead and zero children after every copy.

| Requested delay per write | Elapsed | Median per copy | p95 per copy | Estimated bytes allocated per copy |
| --- | ---: | ---: | ---: | ---: |
| 0 | 0.196 s | 1.381 ms | 2.909 ms | 494,885 |
| 1 ms | 12.876 s | 103.361 ms | 114.805 ms | 442,620 |

Allocation includes the harness and background JVM threads and excludes
prebuilt input arrays. The difference between phases does not establish
a memory improvement. Earlier delayed runs took 11.386 s and 13.273 s. Scheduling
and machine load affect both latency and allocation.

The [Future stress and file checks](../misc/stream-ownership-probes/revision-5/README.md)
passed 100,000 generated programs from seed zero with 298,437 handles,
38,339 injected failures and 13,202 stops. Open descriptors stayed at
14 across 500 early returns. A million joined inputs in each direction
passed. At widths 1, 10, 100 and 1,000 the median public merge costs
were 60, 63, 71 and 105 ns/value. The scoped costs were 157, 160, 189
and 223 ns/value. This shared-machine rerun confirms the direction
of the earlier result. The private core remains slower on that workload.
High fanout, long-running memory use, real HTTP exchanges and browser
behavior with this private core still need qualification.

## PR 163 follow-up

This section records the earlier work through `4d94b6b4`.

### What changed after review

The old head `0470c6e8` closed a file while a cursor step was still
writing it. A native caller's finalizer withdrew the reader but returned
without joining the worker. On the supplied early-close probe, 24
combinations failed across CE3, ZIO 1 and ZIO 2. They covered page and
host stops of four bracket shapes. All 24 passed with the first two
review patches. The Future control preserved the correct order.

Waiting for the whole traversal introduced another risk. In a CE3
control, a worker had exited but its backend delayed the first manual
answer. A second pull entered. Canceling the first then stopped the
second on both builds. With just the proposed wait it also blocked on
that second step. In the revised interpreter, a manual demand stays
exclusive through backend delivery. Handoff makes the cursor idle and
removes the old caller's right to stop it together.
[Ce3StreamBackendSpec](../interop/ce3/src/test/scala/spoonbill/cats/Ce3StreamBackendSpec.scala)
holds the answer on either side of that commit. All three native
suites keep a write running through interruption, check that a sibling
can progress and assert the order of the write and both closes.

### Throwing continuation hooks

The review swept the available hook positions for four small programs,
with and without an enclosing session and a nested `delayAsync`. These
are single sweeps of the supplied diagnostic, with a different number
of hook sites per version. Counts are observations, not probabilities.
The short synthetic operation delays make timing variable.

| Implementation | Injected throws | Closed during use | Still open | Duplicate reports | Missing errors |
| --- | ---: | ---: | ---: | ---: | ---: |
| `0470c6e8` | 994 | 59 | 13 | 24 | 0 |
| First two review patches together | 550 | 0 | 0 | 0 | 4 |
| Protected interpreter bookkeeping | 96 | 0 | 0 | 0 | 0 |

The review's typed-backend trial still closed resources early when the
source itself used the old `delayAsync`. Moving the hook before creation
eliminated early closure in that trial but left some handles open.
The PR keeps the existing signatures. The built-in effect checks work
before entry. Once admitted, the interpreter can observe its result,
update ownership and schedule cleanup without a continuation check
interrupting these operations.

Two additional programs failed their last step. With the initial patch
each lost an error in 33 positions. Across 35 positions on the revised
built-in path, each observed failure had one recipient. A custom effect
deliberately inheriting the unsafe flatten still closed a resource
early in five positions and left one open in the nested program.
Custom adapters must preserve the [Future contract](effect-future-instances.md).
No interpreter can recover a handle that a source started and then hid.

Using Scala `Try(task)` in the proposed Future backend created a new
hang. A synchronous `InterruptedException` from a read or a close left
one child linked and no final result. Matching the built-in Future's
exception normalization settled both. [FutureHookSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/FutureHookSpec.scala)
covers setup, read, step and close. Its sweep drives pending work
explicitly, without a clock.

### Coverage and limits

The reviewer found that the original CI tests detected 16 of 57 planted
defects. I did not repeat the mutation campaign. The updated
[interpreter tests](../modules/effect/src/test/scala/spoonbill/effect/scoped/InterpreterRulesSpec.scala)
adapt the 15 proposed cases with controlled cleanup dispatch, joined
fixture pages and exact refusal checks. The [native contract](../modules/effect/src/test/scala/spoonbill/effect/scoped/NativeStreamContract.scala)
now runs 216 terminal histories and 16 delivery gates per adapter in
the normal test build. This covers 648 histories and 48 gates in total.
An independent run of [ScopedPrograms](../misc/stream-ownership-probes/revision-5/ScopedPrograms.scala)
from seed zero passed 100,000 Future programs with 299,530 handles,
38,426 injected errors and 12,388 stops.

### Open issues at the first revision 7 draft

* **Transfers.** The review's temporary implementation passed all 15
  copy cases on each of four runtimes in my replay. An empty successful
  source produced `finish, close`. A stop during sink creation produced
  only `close`. An uninterruptible write or pending setup can still
  hang with sibling scopes. The earlier fix covered cursor calls.
  The transfer operation was still missing at `4d94b6b4`.
* **Queues.** The [shared-stop walk](../misc/stream-ownership-probes/queue-admission/README.md)
  extends the supplied one-sided walk. Both permission orders passed
  all 42,174 serial cases. Checking the owner first produced 64 invalid
  results in 6,732 shared-stop insertions. Checking the reader first
  produced none in 6,898. This is bounded evidence under the queue lock.
* **Hubs.** The reviewer observed a lost failure after the last lane
  left on all four backends. I reproduced the public Future case.
  Combining an unconditional empty-router report with the scoped
  trial produced two reports for one failure. [PR #164](https://github.com/natural-transformation/spoonbill/pull/164)
  gives the public hub its own fallback. Scoped retirement, failure
  custody and payload retention remain separate checks.
* **Receipts.** In the review trial, asking for unread errors before
  storage suppressed a late error. Reading only the primary error
  also suppressed an independent cleanup failure. The proposed
  protocol assigns a disposition to each cause and remembers exchange
  retirement across late publication.

The review's transfer trial and timing sweeps were supplied separately.
The archive contains the adapted regression tests and queue comparison,
not the temporary transfer interpreter. Browser and server integration
have yet to be verified against the proposed API.

### Related public failures

In the [pool investigation](https://github.com/natural-transformation/spoonbill/pull/165)
the seventh of 16 continuation checks could hand another caller a
resource still in use. Five other injections left a borrower waiting.
The shared hook change removed the overlap. Protecting registration
and return in the separate pool PR also eliminated the stranded
borrowers in that sweep. A failed clock after independent closure
exposed an extra close in the first compensation path. The correction
checks the original allocation before starting a close.

## Revision 6 evidence

The [readiness assessment](../misc/stream-ownership-probes/readiness-0470c6e8/README.md)
contains the reproduction commands, controls and three independent trial
patches. The 90 scoped tests passed on the same revision that exhibited
all four problems. These observations motivate the new contracts.
The measurements below describe the original head.

| Probe on `0470c6e8` | Control or attempted repair | What it establishes |
| --- | --- | --- |
| Revoke an offered input during a blocked write. | Stopping the receiver woke the writer. Stopping only the issuer required an external wakeup. A shared transfer scope woke the writer in both cases and refused a second copy before opening another sink. | The writer's interrupt was effective. The sibling scopes left it outside the revocation path. |
| Throw from Future instrumentation after a read or `evalMap` starts. | Both closed the source with the original Future still pending. Removing one `delayAsync` changed neither result. Removing additional wrappers protected the read but still closed during the step. | Observe each original invocation. Changing only the read path leaves callbacks exposed. |
| Offer 42 after owner stop with cleanup paused. | An independent reader received 42. A trial checking the owner refused the offer and the reader received `StreamCanceled`. | Waiting for cleanup leaves a gap. The other queue orderings still need joint admission checks. |
| Consume 200 one-element hubs on one page. | All values arrived. All 200 producer links remained until page shutdown. | This measures retained child links. The descriptor check below concerns a different resource. |

Across CE3, ZIO 1 and ZIO 2, 648 controlled outcome cases and 48
delivery gates passed. In a separate instrumented sample of 54,000
explicit-stop programs, 31 unmatched injections lacked a matching
failed worker exit. Three had one, one on ZIO 1 and two on ZIO 2.
All three traces showed acceptance before withdrawal. There were no
duplicates. The [exchange receipt](stream-merge-cancellation-proposal.md#exchange-receipts)
changes who accepts a host result. The ordinary effect interface
cannot establish that later application code observed it.

Timing matters. In a separate review experiment, a write failure and
interruption were deliberately scheduled within 0.2 ms of each other.
The original implementation lost one error in 107,723 CE3 cases and
about 1–2% on ZIO. The trial retained the result across 372,000 runs,
but 11–28% of the errors on native effects sat in unread receipts.
The probe looked at stored results. It did not exercise a final
report at exchange shutdown. These figures come from the supplied
review and use a different workload from the 54,000-case sample.

The [supplemental controls](../misc/stream-ownership-probes/readiness-0470c6e8/README.md#supplemental-controls)
preserve the occupied cleanup worker test, the failed experiment
removing one suspension and the per-cause trace logging. The
automated acceptance tests check both sides of the result handoff.

## Revision 5 implementation

### Which review findings reproduced?

The third review used a disposable interpreter for revision 4 and a
patched variant. The [round 3 fixtures](../misc/stream-ownership-probes/round-3/run.sh)
reproduce those variants against frozen sources. The model tests passed
57 and 63 cases respectively. The walk covered 540,167 states per
variant, now including linked children and rejected handles. It found
no missing release acknowledgments. It counted some child cleanup errors
twice. Those counts include both a child result and a retained cleanup
failure. They do not measure duplicate log messages.

| Boundary | Observation from the third review and follow-up | Current regression |
| --- | --- | --- |
| Local recovery | Handling a missing offer, failed read or timeout could still end the page. | [StreamEngineSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/StreamEngineSpec.scala) checks fallback values and a usable parent. |
| Creation | A canceled blocking open leaked on both ZIO versions. Adding a wrapping step also leaked on CE3. Masking the whole create in place on ZIO 2 defeated the timeout. | Protect creation and join the independent creator, preserving its own timeout. Stop before deposit, then allow the handle to arrive. Expect one close and no reads. |
| Using | A callback outside the bracket lost its row on all four backends. | Hold the row and session through actual step exit. Release the row before the session. |
| Successful EOF | The patched trial closed 200 inputs but retained 200 child links after direct opens. | Retire the last member, close the traversal, unlink and replay EOF while the parent lives. The new test sees zero links. |
| Offer claim | An aliased issuer and receiver produced two incompatible successor states. The issuer could also cancel an unrelated suffix after the input ended. | [OfferSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/OfferSpec.scala) and the interpreter require a distinct fresh segment. The issuer finishes before the suffix. |
| Independent interruption | A worker per scope restored CE3 sequential locals. In the follow-up, all nine inline trials remained pending 700 ms after issuer stop during a gated step. | A supervised loop owns inline steps. The issuer can stop the loop without stopping its page. |
| Delivery | A second cleanup failure B was reported both when the child finished and when the caller returned B. | [DeliverySpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/DeliverySpec.scala) checks both command sets and the emitted reports. |

The old walk that assumes every child caller has already left found 622
work failures without recipients in the one-member, one-ticket case.
The [withdrawal decision](../modules/effect/src/main/scala/spoonbill/effect/scoped/DeliveryMachine.scala)
now retains a reporting obligation when a caller withdraws before the
failure arrives. The actual contract ends at a protected return to the
effect. There is no way to detect a dropped ordinary Future.

### Failures during implementation

* A canceled Future callback could report its failure both on the nested
  use and on the worker ticket. An opening that failed just before a
  stop could also disappear during cleanup. Deterministic gates reproduced
  both. A callback now propagates the winning exit after accounting for a
  late error. A nested setup transfers any displaced failure.
* An initial revision treated every internal bracket exit as a second
  operation result. Seed 153 of the Future fixture reported a close
  failure twice. The final design forwards a private operator failure to
  the enclosing plan in the stop commit. The link still waits for cleanup.
* The first interruptible worker inherited a masked caller on both ZIO
  versions. None of ten workers per version exited in that control. The
  worker now starts interruptibly while the exit observer stays protected.
* Revoking a nested claim initially stopped the bracket without reaching
  the actual consumer. All three native tests timed out after ten seconds.
  The bracket now points to the enclosing traversal's stop target.
* CE3 could lose a failure if lifting it into the effect paused just
  after the caller was marked as having received it. A gated effect
  reproduces this case. Acceptance now follows the effectful lift.
* Creator failures can be superseded by interruption during join. The
  creator now records a failed acquisition before it crosses that boundary.
  The controlled tests exercise physical closure and diagnostics separately.

### Measured cost and retention

Run the [revision 5 checks](../misc/stream-ownership-probes/revision-5/README.md).
`CoreCheck` keeps retired cursors reachable. In a separate JVM, 500
early-return traversals left 13 descriptors before and after. The sbt run
left 174 before and after. One million inputs joined in each direction
produced all values with a 1 MiB stack in the separate JVM.

The elapsed-time fixture compares the current public merge and scoped
merge over 100,000 in-memory integers. It checks sums, warms up three
times, then reports the median of five runs in ns per value. The
separate JVM used four active processors and a 2 GiB heap.

| Slots | Public baseline | First core | Core reusing the loop ticket | Public baseline in the later run |
| --- | ---: | ---: | ---: | ---: |
| 1 | 61 | 609 | 165 | 75 |
| 10 | 63 | 608 | 150 | 58 |
| 100 | 79 | 665 | 173 | 64 |
| 1,000 | 102 | 680 | 197 | 96 |

For values without resource dependencies the loop already covers step
execution. Reusing its ticket and consolidating the loop cut the measured
cost considerably. The scoped path is still roughly two to three times
as expensive as the public implementation here. The test does not measure
real downloads, blocking I/O, native throughput or server latency.

The [Future stress test](../misc/stream-ownership-probes/revision-5/ScopedPrograms.scala)
checks values against an independent vector oracle, the actual release
order, surviving child links and each injected exception. A timing-dependent
negative control on the initial core reproduced a duplicate report at
seed 2506. The final direct JVM run from seed 0 passed 100,000
programs with 295,647 handles, 38,154 injected failures and 14,314
stopped runs. Starting seeds are reproducible. Thread schedules vary.

The [native diagnostic](../misc/stream-ownership-probes/revision-5/native/README.md)
forces stop while injecting errors. Count failures
observed by the adapter separately from exceptions created inside work
that the native runtime canceled. In one run of 28,524 explicit-stop
programs there were 32 injections without a matching result, retained
cleanup or report. All 32 also lacked a matching failed worker exit.
There were no duplicate notifications in that run. This distinction
limits the diagnostic claim. The stream runtime cannot report an error
that never reached it.

A later sbt sample of 3,000 programs per adapter found eight unmatched
injections without a corresponding failed exit and one **with** a failed
exit on ZIO 1. No release or ordering assertions failed. An independent
sample from the same starting seeds found no unmatched failed exits.
Tracing the failure window on temporary builds found a sequence where
the interpreter accepted delivery while the caller was live, then parent
stop interrupted the receiving fiber before the error reached the outer
result. Masking just the commit and rethrow did not solve this. In that
experiment, 40,000 ZIO 2 cases still produced six unmatched failed exits.
The experiment was discarded. The deterministic test covers withdrawal
during the initial error lift. It cannot certify delivery to arbitrary
later application continuations.

**Keep the native delivery boundary under review before migration.**
If observing a particular application action is required, the receiver
needs to acknowledge that action explicitly. A passing process status
alone is not a clean delivery result. Inspect both counters.

## Historical trials

The following measurements used earlier, partial interpreters. Run their
archived scripts independently of the current code.

## What the second review established

The reviewed copy matched revision 3 byte for byte. I used the supplied
`stream-proposal-review-probes-2026-12-28-round-2` fixtures on disposable
copies. The last column below uses the proposed patch plus the trial's
extra behavior, including work tickets for ordinary source reads.

| Check | Revision 3 | Review changes |
| --- | --- | --- |
| ScalaTest cases | 36 passed | 41 passed |
| Walk of the scope model | 106,974 states, some failures reported twice | 137,573 states, no duplicate reports in that walk |
| Deliberately introduced defects detected | 44 of 49 | 54 of 54 |
| Random Future programs over six seconds | 72,567 programs, 66 closes during reads | 61,228 programs, no such overlap in generated cases |
| Handled missing file, then a third read | Third read refused | Third read returned its first line |
| Two transfers, one broken | Both stopped | Other transfer delivered all five values |
| Pull again inside a consumer step | Hung at final line | Prompt rejection |
| A million inputs joined from either direction | Completed | Completed |

The generators exercise different programs. The sample counts describe the runs and cannot establish relative
speed. Both trials closed 500 merged files and
preserved the queue value offered after stop. Both still let a nested
Future root continue after parent stop. A stalled plain writer kept a
file open. An interruptible sink released it.

### Counterexamples to the patch and trial

The following follow-up probes used gates or explicit events. I repeated
each three times in fresh JVMs. The same outcomes occurred each time.

| Test | Result | Revision 4 check |
| --- | --- | --- |
| Deliver the same failure to the same ticket using the two exit events | `Exited` stopped the parent. `ChildClosed` left it open. The interpreter could choose after seeing the result. | [WorkSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/WorkSpec.scala) checks roles fixed at admission and one exit event. |
| Abort a row opening while its stop hook waits | The patched model authorized release of the session. The Future trial closed it. The nested control waited. | [WorkSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/WorkSpec.scala) holds the parent ticket until the child's final outcome. |
| Stop a gated read after a one-shot claim | The trial closed the input and reported completion before the read returned. An ordinary source stayed open. | [ReadSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/ReadSpec.scala) checks both sources in both signal orders. |
| Fail the opening after depositing its handle | The trial returned `Some(7)` despite failure. | [OpeningSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/OpeningSpec.scala) rejects publication and accounts for one close. |
| Self-cancel from `foreach` with `IO.canceled` or `ZIO.interrupt` | All six calls remained unanswered after 1.5 seconds. Normal controls completed. Both `evalMap` controls returned a stopped run. | [TaskSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/TaskSpec.scala) requires the missing reply on abnormal exit. |

For the session race, reserve rows under a live session. Stop the run,
acknowledge the session's interrupt, then fail row creation while holding
its stop hook. The patch removed the dependency with the row reservation.
The oracle also considered the row gone. The outstanding hook still needed
the session. The control used `useResource(session)` around a linked
`use(rows)`. It waited for the hook and released the session after the
gate opened. This is the reason for the lexical design of `Stream.using`.

### Native and browser observations

* ZIO 2 and Cats Effect 3 interrupted the trial's delayed effect after
  13 ms and 7 ms respectively. The original trial took 249 ms and
  257 ms. These timings describe the waiter. The delayed callback had
  no cancellation handle and could still run.
* Only those two adapters implemented the extra race operation. ZIO 2
  propagated the changed `FiberRef` in the success case. Cats Effect 3
  read the caller's `IOLocal` but lost changes. Open and close context
  still need direct tests.
* ZIO 1 used the fallback and took 262 ms. Cats Effect 2 closed a source
  under a running effect. On Monix, 1,791 of 4,456 interruptions returned
  with handles still open. One earlier Monix run failed to finish a scope.
* Chromium and WebKit, also under device emulation, issued one GET per
  ordinary download across seven media types with and without a size.
  This does not establish safe retries or behavior on physical phones.
  A plan can discover a spent claim after a successful prefix.

## Revision 4 checks

The [archived revision 4 checks](../misc/stream-ownership-probes/revision-4/run.sh)
reconstruct the decision variants and their tests.
The revision 3 scope walk was rerun against the revised scope decisions
with its original event vocabulary.

| Members | Operations | States | Transitions |
| --- | --- | --- | --- |
| 1 | 1 | 1,446 | 14,902 |
| 2 | 1 | 71,944 | 1,065,221 |
| 1 | 2 | 21,800 | 282,435 |

All 95,190 states passed the walk's accounting checks. There were no
unanswered obligations, lost failures or duplicate reports in those
histories. The walk does not generate the new child, provisional
acquisition or worker events. Separate tests cover those transitions.

### Deliberately introduced defects

In temporary copies I changed one decision at a time, recompiled the
affected machine and reran the proposal tests. All 16 variants compiled
and caused test failures with no aborted suites. Five repeat the gaps
from revision 3. The other eleven target revision 4.

| Group | Changed behavior |
| --- | --- |
| Previously missed | End an already ending member again, suppress a late failure, succeed after failed cleanup, accept a stale skip, read a retired member. |
| Scope | Stop on a handled child failure, release a session during child stop, report the primary twice, omit release when the last use exits. |
| Opening | Publish a rejected handle, discard a distinct failure of the factory. |
| Physical read | Omit the resource from a read ticket, skip retirement on EOF. |
| Cursor and task | Permit step reentry, leave a self-canceling worker unanswered, count an interrupt request as exit. |

### Cost of choosing what can close

I compared two builds of the same revision 4 scope decision inside the
round-two Future cost fixture. The fixture used its original API, the
`ModelText` shim with read accounting enabled, and the same successful
workload for both variants. Only the release candidate selection changed.
This isolates the cost of the scope decision. It does not measure a full
revision 4 interpreter.

* The control iterated all members, selecting draining members with
  no signal and no users. The revised decision visits the IDs affected
  by this event and checks outstanding work only for a draining member.
* I tried filtering the entire key set first. That took 59–166 µs per
  value at width 1,000. I discarded it as a comparison against the
  original iterator because it changes how the collection is built.
* I then ran iterator, affected IDs, affected IDs, iterator in separate
  JVMs with a 2 GiB heap and three active processors. Each process warmed
  up three times and took the median of three runs of the review's
  `Cost wide`. The fixture measures current-thread CPU and allocation.
  The two reported measurements are the range of those process medians.

| Open children | Iterator, µs/value | Affected IDs, µs/value |
| --- | --- | --- |
| 10 | 4.79–5.17 | 4.32–4.65 |
| 100 | 4.70–5.14 | 2.14–2.34 |
| 1,000 | 19.94–21.12 | 3.64–3.83 |

At width 1,000 allocation fell from 55,553 to 5,599–5,634 bytes per
value. Today's stream still took only 0.24–0.30 µs per value. The revised
reference decision still scans active work when a member drains. Before
production, compare an index of users per member with this reference
on identical traces. Any index must be derived and updated atomically
with the tickets. It cannot independently authorize release.

## Earlier experiments and acceptance cases

The revision 2 review used a throwaway Future interpreter. These are
observations from that review and focused reruns on JDK 21. They establish
the regressions to test in the eventual production interpreter.

| Experiment | Observation | Required behavior |
| --- | --- | --- |
| Cancel a merge after the first line of 500 two-line files with strong references | Three baseline runs grew from 13 to 513 descriptors. The trial closed all 500. | All close before successful scope completion without forced GC. |
| Fail `foreach`, `fold`, `foldAsync`, `mapAsync` or the destination open | Each baseline left 200 of 200 files open. Natural exhaustion left zero. | Source and sink each close once, including synchronous failure. |
| Read one line from each file under one page scope | The trial retained 500 until page close. A separate nested root kept reading after parent stop. | With linked `use`, each child releases before the next call. Parent stop reaches all children. |
| Stop while waiting for a queue child or outer input, then offer 42 | The first trial withdrew the child waiter but lost the outer value during slow child cleanup. | Stop wins the take decision for either position. A later reader can receive 42. |
| Stop during acquisition, then return a child | Baseline read once and emitted 7. The trial released once with zero reads. | Late success releases once. Late failure completes rollback and reports errors. |
| Stop during `evalMap` | Waiting for the returned Future fixed the delayed result case. In three further runs the improved trial closed the source while the function was still constructing the Future. | Admit before invocation. Withhold release until actual exit in both cases. |
| Explore reader settlement | 18 reachable cases in the original bounded walk left a waiting reader. The suggested patch reduced that count to zero. | Also settle the initiating failed read and retain a failed retirement as a cleanup failure. |
| Run random programs in both trial modes | 64,506 programs in a focused rerun preserved ordering and closed handles. The gated startup race still escaped this test. | Keep generated histories and deterministic gates at each ownership transfer. |
| Wait for one's own reader from a finalizer | Neither trial completed the cycle. | Forbid self-dependency. Test the separate upload and response lifetimes. |
| Chain `++` with a recursive scope per join | The trial overflowed at 1,000 joins. | Preserve iterative traversal of one million inputs. |
| Fail an upload handler on its first chunk | The browser review observed a request still open for 30–40 seconds across the four servers. | Settle the exchange promptly and confirm physical cleanup separately. |

An earlier model used tuple IDs with `Map.collect` and collapsed two
sibling releases under one key. The reference model uses nominal IDs
and emits commands from individual entries. Do not retain retired IDs
in a production run to recognize stale callbacks.

### Independent fixes on the current API

The following regressions can be repaired and tested independently of
the major release. The table records the original production cases.

| Boundary | Regression to keep |
| --- | --- |
| [Frontend](../modules/spoonbill/src/main/scala/spoonbill/internal/Frontend.scala) | A source failure leaves typed text and page state intact. A denied chunk still fences output. A blocked cancel cannot hold the page hostage. |
| [JavaIO](../modules/effect/src/main/scala/spoonbill/effect/io/JavaIO.scala) | Only a read returning -1 establishes EOF. A split input previously returned 60,000 of 100,000 bytes. The review patch read all six inputs completely. Also test invalid chunk sizes and zero progress. |
| [Download route](../modules/spoonbill/src/main/scala/spoonbill/server/internal/services/PostService.scala) | Race two GETs, HEAD, unsupported methods and view retirement. Test declared and unknown lengths, disconnect and retry. Never produce two apparently complete partial files. |
| [ZIO HTTP](../interop/zio-http/src/main/scala/spoonbill/zio/http/ZioHttpSpoonbill.scala) | Release an abandoned response once before or during streaming. Cover failed pulls that already closed the source. Keep ownership local to the response adapter. |
