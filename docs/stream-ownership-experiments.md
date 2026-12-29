# Evidence for streams, cursors and ownership

The [revision 7 proposal](stream-merge-cancellation-proposal.md) separates
the private core corrections from the proposed application migration.
The public baseline is `2124fe2a`. The [fixture archive](../misc/stream-ownership-probes/README.md)
contains the historical trials and current checks. The local runs used
JDK 21 and Scala 3.3.9.

## PR 163 follow-up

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

### What the next design still has to do

* **Transfers.** The review's temporary implementation passed all 15
  copy cases on each of four runtimes in my replay. An empty successful
  source produced `finish, close`. A stop during sink creation produced
  only `close`. An uninterruptible write or pending setup can still
  hang with sibling scopes. The updated core fixes premature return.
  The proposed transfer operation remains future work.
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
duplicates. The proposed [exchange receipt](stream-merge-cancellation-proposal.md#exchange-receipts)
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
