# Streams, cursors and ownership

**Revision 7 · private implementation for review · next major release · 2026-12-29**

A stream describes a computation. A cursor answers one reader. A scope
owns the lifetime of a run. **The parent stops and joins the child.
The designated recipient handles its result.** A failed download can
therefore finish without ending the page that started it.

**A transfer owns both ends of a copy.** Revoking a live input must
reach the writer holding it. A successful copy finishes the destination
after the last write. Every exit owes release.

The [private implementation](../modules/effect/src/main/scala/spoonbill/effect/scoped/)
in [PR #163](https://github.com/natural-transformation/spoonbill/pull/163)
started with [revision 5](https://github.com/natural-transformation/spoonbill/blob/0470c6e8b715ed629e59c3ae945dd318d733d43a/docs/stream-merge-cancellation-proposal.md).
[Revision 6](https://github.com/natural-transformation/spoonbill/blob/bc752464d5ba760c4153a6bb2fd944df332a533d/docs/stream-merge-cancellation-proposal.md)
proposed transfers, queue admission, hub retirement and exchange
receipts. The [first revision 7 draft](https://github.com/natural-transformation/spoonbill/blob/4d94b6b4309ec540bd6002717cab19d10a30c425/docs/stream-merge-cancellation-proposal.md)
specified their contracts. This revision implements them in the private
core and makes two rules explicit following review. A canceled caller
can lose a committed take. A hub settles a failure on the matching
subscriber read exit. [ADR 0002](adr/0002-stream-routing-and-effect-instances.md)
and the published support matrix remain in force.

## What changed in revision 7

| In PR #163 | Consequence |
| --- | --- |
| [Cursor withdrawal](#reader-settlement) joins the interrupted traversal. | An enclosing bracket can release its handle safely. A manual pull stays exclusive through handoff, which also disarms that call's withdrawal. |
| [Interrupted openings](#waiting-and-failure-policy) join their own setup. | An enclosing bracket may release its handle only after the factory, stop hook and any late disposal have ended. |
| [Future execution](#physical-exit-and-effect-failure) keeps the existing backend signatures. | Check before starting delayed work. Protect internal ownership decisions, observation and cleanup from a second failing continuation hook. |
| [Transfer](#one-transfer-owns-both-ends) | Give the sink a final interruptible operation. An empty copy calls `finish`. A sink created after stop only closes. |
| [Queue](#queue-admission) | Sample reader permission first, then owner permission, with the registration stable. A shared stop must produce a consistent decision. |
| [Hub](#hub-retirement) | Give one owner responsibility for an unobserved failure. Keep terminal answers available to existing lanes through producer retirement. |
| [Exchange](#exchange-receipts) | Storing a receipt transfers responsibility to the host. Acknowledge handling per cause. Report outstanding failures even if they arrive after exchange retirement. |

The public [hub](https://github.com/natural-transformation/spoonbill/pull/164) and [pool](https://github.com/natural-transformation/spoonbill/pull/165) fixes are separate changes. See the
[experiments](stream-ownership-experiments.md) for what reproduced.
Review the [owners](#subdomains-and-state-ownership) and
[atomic decisions](#which-facts-commit-together), then try the
[acceptance cases](#revision-7-acceptance-cases).

## Why a merge fix is insufficient

Today's [Stream](../modules/effect/src/main/scala/spoonbill/effect/Stream.scala)
can be an open file, a deferred computation, a queue reader or a shared
subscription. A mapper returning `F[Stream[F, B]]` obscures who owes a
close. [Merge scheduling](../modules/effect/src/main/scala/spoonbill/effect/StreamMergeMachine.scala)
decides which input is next. It cannot say whether a file is safe to
close or whether another subscriber still needs the producer.

The same issue appears without a merge. A failed fold can leave a file
open. An upload handler can fail on its first chunk while the HTTP
request still waits for the rest. The lifetime must cover consumption,
including the time between reads and the work of constructing an effect.

## Subdomains and state ownership

Each changing fact has exactly one writer. Other components send requests
or consume decisions. They can refer to an identity without duplicating
its state. [Stream](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamApi.scala) is an
immutable expression with no traversal state.

| Subdomain | Single owner | State and decisions |
| --- | --- | --- |
| Lifetime | [Scope](../modules/effect/src/main/scala/spoonbill/effect/scoped/ScopeMachine.scala) | Member phases, pending signals, admitted work, its role and dependencies, first exit and cleanup outcome. |
| Acquisition | [Opening](../modules/effect/src/main/scala/spoonbill/effect/scoped/OpeningMachine.scala) per reservation | Permission to start creation, provisional custody, factory return and rollback. |
| Demand | [Cursor](../modules/effect/src/main/scala/spoonbill/effect/scoped/PullMachine.scala) | Current demand, turn, exclusive consumer step, delivery and observed EOF. |
| Transfer | One linked transfer scope | The source traversal, sink reservation, stop target and final outcome use the ordinary lifetime rules. The serial program orders writes, finish and disposal. |
| Execution | [Task](../modules/effect/src/main/scala/spoonbill/effect/scoped/TaskMachine.scala) per invocation | Entry, interruption request, caller settlement and whether the worker still owes an exit. The backend supplies evidence of exit. |
| Physical I/O | Source or sink adapter | Handle, physical activity and evidence that work has stopped touching the handle. |
| Ordering | [Merge](../modules/effect/src/main/scala/spoonbill/effect/StreamMergeMachine.scala) | Slot assignment, rotation and whether refilling is over. |
| Ordering | Concatenation | Deferred expressions and the next input to open. |
| Decoding | Decoder session | Parser state, pushback and remainder across frames. |
| Distribution | [Queue](../modules/effect/src/main/scala/spoonbill/effect/QueueMachine.scala) | Buffered items, capacity, producer waiters and the decision to stop accepting and drain. Its owning scope supplies lifetime permission. |
| Distribution | [Queue reader registration](../modules/effect/src/main/scala/spoonbill/effect/scoped/QueueReadMachine.scala) | Exclusive reader attachment and removable waiter. |
| Distribution | [Router](../modules/effect/src/main/scala/spoonbill/effect/StreamRoutingMachine.scala) | Shared read credit, lane membership, delivery order, terminal routing and remaining tails. The producer scope owns upstream disposal and unlinking. |
| Distribution | [HubMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/HubMachine.scala) | In-flight deliveries, the disposition of a producer failure and when the producer can retire. A lane can leave during a read. |
| Live input handoff | Dedicated issuer scope | Its idle live member is the offer. [OfferMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/OfferMachine.scala) composes the move and the receiving reservation without its own spent flag. |
| Result delivery | [DeliveryMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/DeliveryMachine.scala) per outward failure | Which recipient has accepted responsibility or withdrawn, and whether a report is owed. |
| Browser | [Page provider](adr/0008-domain-context-map.md) | Current view, ownership epoch and output authority. |
| Browser | Frontend | Descriptor lookup, offer policy and links to active transfers. |
| Host result | [ReceiptMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/ReceiptMachine.scala) per transfer | Single admission, stop target, outcome and handling or reporting of each accepted cause. |
| HTTP | Exchange | Body admission, request EOF, one host receipt per direction, response handoff and retention of a pool loan. |
| HTTP | [Framing model](adr/0005-transport-deadlines-and-framing.md) | Byte counts, suppression and wire termination. |

The interpreter stores payloads, callbacks and physical handles under
the model's identities. Their presence never decides lifecycle.
[ReadMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/ReadMachine.scala) composes
cursor and scope decisions without storing a third lifecycle.
[StreamEngine](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamEngine.scala) connects
the decisions to real resources. [PlanRuntime](../modules/effect/src/main/scala/spoonbill/effect/scoped/PlanRuntime.scala)
owns operator progress. [StreamControl](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamControl.scala)
orders changes and runs notifications after unlocking.

A member ID belongs to one scope and is never reused. A work ticket
identifies one admitted use. A demand identifies the waiting reader.
A turn identifies one attempt within it. A slot number can be reused
after retirement. A late callback must present the original identity.

Use the same distinction for memory ownership. A spent offer needs
only its identity and a route to the issuer's decision. Move the actual
input with its handle. Detach retired node payloads once their last
use exits. An exhausted cursor needs its terminal answer and parent
admission check. Keeping an old token or cursor must not retain the
original file reader, pending callbacks or buffered application data.

## Public model

[StreamApi.scala](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamApi.scala)
and [StreamApiSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/StreamApiSpec.scala)
show the private API, including the terminal operation `scope.transfer`.

* `Stream[F, A]` composes without I/O. Every opening gets fresh traversal
  state. There is no general guarantee of identical values or replay.
* `Cursor[F, A]` offers `pull`, `fold` and `foreach`. Only the scope
  controls release. Reads through an escaped cursor fail after stop.
* `plan.use(f)`, `plan.fold`, `plan.foreach` and `Scope.scoped` start
  roots. Inside an existing run, `scope.scoped`, `scope.use` and
  `scope.useResource` each create a linked child. They return its result
  after cleanup. Each `scope.open` gives the plan a separate traversal.
  On final EOF, detach the child and retain only the cursor's ability
  to replay EOF while its parent lives. Stopping early leaves a direct
  opening under its parent. Prefer `scope.use` for a short read.
* `evalMapScoped((scope, a) => ...)` supplies a linked scope for one step.
  Use it for nested work that must follow cancellation. An unrelated
  root launched inside `evalMap` has an independent lifetime. A Future
  can continue reading indefinitely after its caller stops.
* `scope.offer(resource)` acquires and owns one live input. Its sealed
  `OneShot` exposes `.stream`, a deferred claim that supports the full
  plan algebra. `scope.queue` and `scope.hub` create the other live
  handles. Application code cannot manufacture an empty token.
* `scope.transfer(plan, sink)` runs one linked copy. For a live input,
  pass `offer.stream`. Its `F[Unit]` completes after cleanup.
  Use this operation whenever the destination needs its own stop hook.

For a page reading the first line of many files, use
`page.use(files.lines(path))(_.pull())` per file. Each call releases
its child. If a file is missing and the caller recovers, the next call
can still open another one.

Put a deadline for the whole operation around **`page.use`**. A bare
`page.open` can hand the file to the page just before its caller is
canceled. The cursor may never reach the caller, yet the file remains
open until page exit. Polling has a different requirement. To retry a
wait without losing a value, keep the [same pull](#reader-settlement)
alive across deadlines.

### A session belongs in the plan

An application can hand a report to the HTTP server for later execution.
The session must be acquired on opening and survive every use of its rows.

```scala
def report[F[_], Session, Row](
  session: Resource[F, Session],
  rows: Session => Stream[F, Row],
  details: (Session, Row) => Stream[F, String]
): Stream[F, String] =
  Stream.using(session)(db => rows(db).flatMap(row => details(db, row)))
```

Opening `Using` acquires the session in a bracket. Before evaluating the
inner plan, link an inner scope with a ticket that uses the session.
Keep it through the last read, callback, interrupted opening, rollback
and release. On natural end, stop refills and drain the inner scope.
When the child outcome arrives, retire the session. Only then complete
the bracket. On stop, signal both levels promptly. The session's
interrupt action must leave the handle usable by work already admitted.

The lifetime is a tree. An aborted opening can still have a running stop
hook. The inner scope owns that hook until acknowledgment, so closing the
reservation cannot release the session early. This removes the need
for a second dependency graph between all open members.

`flatMap` orders values. Its mapper must yield a self-contained
description or use resources enclosed by an explicit `using`. A value
that escapes `pull` must be safe to retain independently. A cursor cannot
extend the lifetime of every resource reachable from an arbitrary Scala
closure. Materialize rows or immutable bytes before letting them escape.

### One transfer owns both ends

The [revision 5 copy example](https://github.com/natural-transformation/spoonbill/blob/0470c6e8b715ed629e59c3ae945dd318d733d43a/modules/effect/src/main/scala/spoonbill/effect/scoped/StreamApi.scala#L221)
creates sibling scopes for the traversal and sink. When the issuer
revokes its input, the traversal waits for the write. The sink bracket
waits for the traversal to return before interrupting the writer.
Both can wait forever. Wrapping the whole copy in another scope leaves
that dependency intact.

The [updated example](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamApi.scala)
uses `scope.transfer`. Acquire the sink directly through
`Resource`, which supplies interrupt and close. The factory can register
a setup hook through `Opening.onStop`. Deposit the actual handle before
any fallible transformation.

```scala
trait Sink[F[_], A] {
  def write(value: A): F[Unit]
  def finish(): F[Unit]
}

// On Scope[F]
def transfer[A](source: Stream[F, A], sink: Resource[F, Sink[F, A]]): F[Unit]
```

For example, consider `page.transfer(upload.stream, file)`. Each
execution creates one child T of the receiving page. T is the
independently stoppable traversal. During a write the tree looks like this.

```text
Receiving page
└─ Transfer scope T                         ← stop target for this copy
   ├─ Sink member                           ← T owes close
   ├─ Input segment                         ← issuer can revoke while live
   │  └─ Claimed input member               ← segment owes close
   └─ Consumer                              ← each write uses both members
```

Only T holds the segment as a child. The issuer has a revocation
link. When the issuer and page are the same root, the move still
requires distinct issuer and segment scopes.

| Next operation | What permits it | What follows |
| --- | --- | --- |
| Open the source | Link T, its stop target and result recipient before starting setup. | Open the initial plan without pulling. A bare offer is claimed here. A refused claim leaves the destination untouched. |
| Open the sink | Initial source opening succeeded and T can reserve the sink. | Register the setup hook before waiting. A failed sink opening stops T and releases the input. A consumed claim stays spent. |
| Read | The sink is live and no write is outstanding. | One value permits one write. Successful retirement at whole-plan EOF permits `finish`, even on empty input. |
| Write | Admit the step with every dependency of the item **and** the sink. Union IDs that belong to the same scope. | Hold all uses through the actual exit of `write`. Only success while T is open permits another read. |
| Finish | T is open, the entire source ended successfully and every write succeeded. | Admit `finish()` once as work using the sink. A stop can interrupt it. Wait for actual exit. |
| Dispose | On successful finish issue `End(sink)`. On failure or cancellation use the ordinary stop path. | After uses and signals settle, close once and await release. A failed close fails an otherwise successful copy. |

These are continuations of a serial program. The ordinary scope and
task decisions govern admission and exit. A flush, rename, commit or
final HTTP chunk belongs in `finish`. An early return, failed write or
stop before admission skips it. An admitted finish can have irreversible
effects even if cancellation wins or cleanup later fails. The sink owns
any bytes it retains across writes. Keep protocol work separate from
disposal. Neither input nor sink `close` can wait for the other end
of the transfer. Cleanup waits for both closes, so a close
that waits for its peer can hang the entire run.

**The destination owns evidence that output was committed.** A failed
source close before `finish` and a failed sink close after a successful
`finish` can produce the same transfer outcome. A file sink should
retain the result of its rename or verify the committed destination
before deciding whether to retry. The host can report a cleanup failure
without claiming that the upload was lost. A transfer receipt alone
cannot establish whether a file was saved or a remote peer received it.

**If stop wins**, refuse new operations, signal every live input,
pending opening and sink, and request worker interruption before
waiting for any of them. A protected creation can still return a
handle. Deposit and release it without publishing it. Never invoke
a sink factory if its reservation was refused. An admitted write
holds both sides through actual exit, even if its answer already
failed. Wait independently for the signal acknowledgments. After
the last obligation settles, return T's outcome to its recipient.
The receiving page can handle a failure and continue. A sink acquired
after stop closes without a write or finish.

### A claim ends at the segment boundary

An offer is a dedicated child with one live member. Closing that child
withdraws an unused input. Give each independently withdrawable upload
or download its own supervised scope. For an authorized claim, reserve
a distinct fresh segment in the receiving tree. Move the idle handle,
remove the issuer's right to release it, register the receiver's duty
and install a revocation link in one commit. Refusal changes neither
owner. A transferred handle has already been acquired. No factory runs
again. Issuer and receiver must share a runtime. The existing scope
event `Transfer(id)` denotes this move alone.

The issuer keeps a link to this segment and receives proof of its
disposal only. A revocation names the original segment. At the
receiving tree, check that identity and stop the enclosing traversal
in the same commit if the segment is still live. For a transfer this
reaches T even inside `using`, during sink setup or during a write.
A late revocation cannot affect a different segment.

On natural end, wait for the segment's release acknowledgment and
discharge its link before starting a suffix. In `offer.stream ++ other`,
the issuer can then finish while T continues writing `other`. The
page and the exchange still have their own rights to stop T. For
`left ++ offer.stream`, the claim happens only when reached. An
already written prefix can precede a refused claim. Only a source
whose opening includes the claim guarantees refusal before sink open.

A writer that can wait for network capacity must itself be an
interruptible resource. A stalled plain function can keep the input open
forever. The output adapter must wake the writer on disconnect and
account for any physical write still in progress.

### Source contract

```scala
trait Input[F[_], A] {
  def read(): F[Option[A]]
  def interrupt(): F[Unit]
  def close(): F[Unit]
}
```

| Call | Interpreter guarantees | Adapter guarantees |
| --- | --- | --- |
| `read` | One read at a time. Admit before invocation. No new admission after stop. | Complete only after physical access ends. Use a blocking executor where needed. |
| `interrupt` | At most once for this live input. It can overlap a read. | Withdraw a waiter, wake a blocked read or fence a worker that has yet to start. Acknowledge even a no-op. |
| `close` | Once, after all dependent work and the signal settle. | Confirm physical disposal or return the cleanup failure. Never wait for the peer to finish. |

An adapter whose outer effect can finish while a worker still uses a
handle must obtain an actual exit acknowledgment from that worker.
A file worker can signal from its `finally` block. If an OS primitive
requires closing to wake a read, account for that disposal exactly once.
An adapter that knows its own signal woke a blocked read translates
that specific interruption to `StreamCanceled`. Preserve a real late
I/O failure. A noninterruptible source can delay completion indefinitely.
Values returned by manual pulls or crossing a queue, hub, partition or
buffer must remain safe after release. Copy mutable producer buffers
before publication.

## The lifetime of a run

The first exit closes admission. The scope publishes its final outcome
when its members, work tickets and outstanding interrupt signals are all
gone. No second counter, cancellation flag or finalizer queue decides
completion.

### Acquisition and publication

Reserve before evaluating the factory. For example, an adapter can use
`Stream.resource[F, A](o => o.acquire(fresh())(_.close()))`.
Register `onStop` before an unbounded wait. Registration checks the
reservation and open scope in one commit. A late registration fails.

1. A stop may interrupt setup before `acquire`. Once creation begins,
   external stop cannot discard its result. Future observes creation
   directly. The native adapters join a separately running creator through
   the protected handoff, even during caller interruption. On ZIO the
   creator must be independent of automatic parent interruption.
2. The creator still owns partial construction. A timeout *inside* the
   creator can fail before any handle reaches the interpreter. Release
   intermediate allocations in the creator or deposit the raw handle
   before fallible work. Rollback remains available if registration itself
   throws. A pending stop hook can wake a long connection attempt.
3. `Deposited` moves custody to the reservation. It authorizes zero reads.
   Only successful factory return after one handoff permits publication.
   An unstopped factory that succeeds without a handle fails. A fenced
   factory that never created one resolves as cancellation.
4. Failure before handoff completes rollback and emits `Aborted`.
   Failure after handoff emits `RejectedHandle` and releases the held
   handle once. Preserve distinct factory and rollback failures.
5. The scope separately awaits `Interrupted` for each `StopOpening` or
   `Interrupt` command. A stop hook can finish before or after a factory.
   Neither completion proves the other.

An early return while creation is still in flight stops the scope
with the factory's cause. The opening remains reserved through the
late deposit or rollback. The same cause reaches the scope on
resolution, so it can recognize its own stop. If creation and handoff
fail differently, the opening decision identifies which secondary
cause went to the reporter. Only a worker failure carrying that
same object can defer to the primary opening answer.

```mermaid
stateDiagram-v2
    [*] --> Opening: reserve
    Opening --> Live: completed opening while accepting
    Opening --> Draining: late handoff after stop
    Opening --> Releasing: factory failed after handoff
    Opening --> [*]: rollback complete
    Live --> [*]: moved alive to the receiving segment
    Live --> Draining: end or stop
    Draining --> Releasing: no uses or signal outstanding
    Releasing --> [*]: release settled
```

The diagram follows one scope member. [OpeningSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/OpeningSpec.scala)
checks provisional custody within the opening phase.

### Resources and work

| Event | Decision |
| --- | --- |
| `Enter(uses)` | Verify every member is live. Admit an operation before executing user code. Refuse the entire request if any dependency is stale. |
| `LinkChild(uses)` | Record a child ticket and its stop link together, before starting the child. |
| `Transfer(id)` | An offer can move only from a dedicated scope while idle. Replace it with a completion-only revocation ticket. |
| `Attached(work)` | Attach an operation's native cancellation action if one exists. If stop already won, cancel immediately. |
| `Finish(exit)` | Emit `Stopped` once. Signal all linked children, operations, live inputs and openings before waiting on any release. |
| `Exited(work, outcome)` | Remove that use on actual exit. The role assigned at admission determines who receives the result. Check only the members this use could unblock. |
| `Released(id, error)` | Remove the obligation. Successful retirement while open permits advancement. A failed close fails a waiting reader and remains observable as a cleanup failure. |

**Operation.** A failure terminates the operation's own traversal.
Every emitted `Item` carries a map from producing scopes to member IDs.
Before user code starts, validate every member in that map and admit
one ticket per contributing scope together. Refuse all of them if one
is stale. The active traversal owns the failure and cancellation.
Tickets in other scopes keep their resources alive until actual exit.
A loop consuming pure values can reuse its own worker ticket.

**Child.** The role is decided on entry. An inner run owns its own
resources and returns `ChildResult` after draining. Its caller may
handle the result, including a failed offer, a rejected row or a timed
out pull. The parent stops only if that failure propagates through its
own work. A branch of a merge propagates failure through the operator.
A private operator such as the inside of `using` has no separate
recipient. It forwards failure to the enclosing plan in the stop commit.
Its link stays live until cleanup finishes. An abandoned public child
still owes its outcome to an explicit observer.

**Using.** A linked inner scope protects the session while it runs.
A downstream step also holds the exact rows it received, even when the
step is outside the `using` expression. A revocation inside a bracket
targets the independently stoppable traversal running that step.
Never reconstruct dependencies from the most recent outer slot.

**No cycles.** A surrounding consumer counts as work of the run without
pinning the source whose EOF it awaits. A write borrows the sink just
for that write. The next read can reveal more input, so retire the
sink only after EOF and a successful finish. A worker must drop its use
of a member before waiting for retirement. Independent peers may
release in either order.

### One interrupted callback

Suppose a file yields a line to `evalMap` and the host disconnects
while the callback is constructing its Future.

1. The scope admits work W using file F before calling the function.
2. Stop signals F. W still counts even without a native cancellation handle.
3. The cursor settles the waiting demand. A late return cannot publish.
4. The adapter acknowledges the interrupt. The callback and any Future
   it returned must also exit. Either acknowledgment can arrive first.
5. Only after both does the scope request release of F. The adapter
   confirms the close. The run can finish when all other obligations settle.

### Reader settlement

A demand survives skipped turns. A stale turn cannot deliver or retire.
A stale demand cannot stop or wait for a later one.

* **Manual pull.** A completed worker can still have an answer in
  transit. Keep the logical cursor in `Pending` and reject another
  demand as `Busy`. At handoff, check the matching turn and demand,
  deliver the value, return to idle and disarm that call's withdrawal
  in one commit. A delayed finalizer from this pull has no stop right.
* **Loop.** A `StepDemand` goes directly to `Stepping`. A pull from
  inside the callback is busy, including on the last value. Only a
  matching `StepExited` permits continuation. Independent cursors
  remain usable.
* **Natural EOF.** Move to `Ending`. Commit `End` and the physical
  read's `Exited` before waiting for retirement. Only matching
  `Retired` delivers `None`. Finish the plan and discharge its link.
  An exhausted cursor can repeat EOF while its parent is open.
* **Withdrawal.** If the call still owns the demand, withdraw the
  recipient, stop the traversal and request worker interruption.
  Wait outside the lock for that traversal to drain before unwinding
  the caller's bracket. Never join the calling parent. This matters
  when a noninterruptible write still uses a file owned by the bracket.

**A committed take can be lost to caller cancellation.** A queue can
already have removed a value before a caller sees it. A surrounding
`use` can still be closing its session when the deadline expires. A
timeout around that `use` or `pull` followed by a fresh pull can skip
the original value. There is no automatic replay.

For long polling, start one supervised read and keep its handle. Apply
the deadline only to a wait for that read. On timeout wait again on
the same handle, and advance only after consuming its result. The host
must separately stop the read on permanent withdrawal. The [native
contract](../modules/effect/src/test/scala/spoonbill/effect/scoped/NativeStreamContract.scala)
holds session close open while canceling a wait and then joins again.

`Stopped` settles pending or ending demands once. A step that already
received a value gets no second answer. Explicit stop surfaces as
`StreamCanceled`. Native interruption preserves its backend semantics.
Settling the internal answer can wake a worker before the outer call
is safe to return.

### Which facts commit together

Apply [ADR 0001](adr/0001-pure-runtime-decisions.md). Make coupled
decisions on a consistent snapshot. Commit the new states and detach the
exact payloads together. Run effects, notifications and reporting outside.
A failed speculative update performs no I/O. Use a short admission
boundary for linked lifetimes. Unrelated roots can progress independently.

| Boundary | Required atomic decision |
| --- | --- |
| Issuer and segment | After authorization, move the handle and bind the revocation link while holding both tree boundaries in a fixed order. Only a fresh segment is eligible. |
| Read and scope | Arm exit handling first. Commit `Begin` with `Enter` before invoking any fresh or claimed input. A physical exit drops exactly that ticket. Stop cannot release the handle sooner. |
| Manual handoff | Check the current demand and turn, transfer the answer, clear withdrawal authority and release the cursor together. A losing cancellation cannot touch a successor. |
| Cursor and step | Enter `Stepping` with exclusive delivery. A stop before the resource tickets are admitted prevents callback entry. On return drop the borrowed uses before `StepExited`. Only `Continue` allows another iteration. |
| Transfer and step | Check T and the sink together. Include every yielding member for a write. Admit all uses or none. A stop that wins admission prevents a new write or finish. |
| Queue, reader and owner | Under the queue lock verify the reader and turn before sampling the owner. Commit the FIFO change, promotion and exact notifications together. |
| Router and producer | Derive retirement from terminal phase, upstream exit and remaining lane obligations. Claim normal retirement through the producer scope's member transition. |
| Parent and child | Register the child's stop link with the parent ticket and propagate stop before any release waits. Only the child's final outcome can discharge the link. |
| Job and cancellation | Bind everything a stop action reads before publishing it in the same commit. A stop before worker entry must already have the exact ticket to return. |
| Stop and notification | Consume `Stopped` before publishing `Notify`. Detach waiters for reads, openings and retiring brackets. Each gets the winning error or cancellation so its caller can unwind. |
| Exchange and delivery | Register before launch. Store the outcome and accept its reporting obligations together. Handling and exchange retirement compete for each obligation. Notify outside the lock. |

The command set specifies obligations. Iteration order has no semantics.
Never wait on a sibling while dispatching stop signals. A winning stop
at the root must be visible to descendant admission before it returns.

### Queue admission

The queue owns FIFO order, capacity and graceful drain. Its parent
scope owns permission to keep operating. The attached reader has a
third, independent lifetime. In revision 5, asynchronous cleanup can
reach the [queue](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamQueue.scala)
after the owner's stop has returned. During that gap the FIFO can
still appear open. Consult the live owner on the operation itself.

| First decision to commit | Observable rule |
| --- | --- |
| Owner stops | Immediately refuse attachments and offers, including promotion of blocked producers. Discard buffered data, wake pending producers with `false` and fail waiting or subsequent reads with `StreamCanceled`. Cleanup may perform wakeups later. |
| Reader withdraws while the owner lives | Detach only that registration. Preserve an unclaimed value and its FIFO position. A late withdrawal cannot detach a successor. |
| Explicit `queue.stop()` while the owner lives | Refuse new offers and waiting producers. Drain previously accepted values in order, then commit EOF. Later owner withdrawal cancels any unfinished drain. |
| Offer while live and accepting | Accept into a free place or satisfy an eligible waiter. Otherwise enqueue the producer with a removable identity. An interrupted waiter that withdraws before promotion contributes no value. |
| Take while both scopes permit it | Match the current reader and turn. Remove the oldest value and use the freed place for the oldest eligible producer in one commit. A later stop cannot undo an accepted offer or a committed take. |

Hold the queue monitor to keep the reader registration, turn and
producer order stable. When a reader participates, sample **reader
permission first**, then sample owner permission once. Use those same
answers for acceptance, removal and promotion. An operation with no
reader needs only the owner check. Never enter the queue while holding
a tree lock. Detach the exact callbacks before unlocking and invoke
them afterwards. They can reenter the queue.

This works because permission for each fixed identity can only be
revoked. A live owner at the second check was live at the reader check,
so a permitted take can commit as of that earlier point. A withdrawn
reader leaves the value for a successor if the owner still accepts it.
A stopped owner prevents admission. Sampling the owner first let an
offer return true while a shared stop canceled the waiting reader.
If the offer won, the reader should have received the value. If stop
won, the offer should have failed. The [bounded queue walk](../misc/stream-ownership-probes/queue-admission/README.md)
found 64 mismatches with owner first and none with reader first.

### Hub retirement

A hub has a linked producer scope and a router. The producer owns the
upstream reader. The router owns the live lanes and their queued values.
Register required subscriptions before the first demand starts reads.
Each lane receives values published while it is attached. Full lanes
backpressure the reader.

| Router observation | Decision |
| --- | --- |
| Open, last lane leaves | Detach it. Keep the producer available. Do not start a new read without demand. A read already in flight belongs to the producer. A lane joining before publication participates. |
| Natural EOF | Reject new subscriptions. Deliver each existing lane's accepted tail before EOF. A fast lane can finish while a slow one drains. |
| Upstream failure | Reject new subscriptions, discard queued tails and deliver the same failure to existing lanes. Preserve the terminal answer for an idle lane. |
| Producer owner withdraws | Fence reads and subscriptions, discard uncommitted values, cancel unfinished lanes and signal upstream. Settle pending pulls without joining unrelated consumer scopes. Preserve already committed answers. |

The [scoped hub](../modules/effect/src/main/scala/spoonbill/effect/scoped/HubMachine.scala)
owns **one fallback report per producer failure**. It uses the pure
routing decisions directly. The public hub has its own fallback in
[PR #164](https://github.com/natural-transformation/spoonbill/pull/164).

* The producer records the failure and the identities of the pulls
  offered that failure. An idle lane retains its right to it. A lane
  accepts only when its matching read commits an exit carrying that
  failure. Enqueuing a notification or starting its delivery is too early.
* Detaching an idle lane settles it. A lane leaving during a read
  remains outstanding until that read exits. Owner withdrawal removes
  idle lanes and fences new reads. It cannot retract a completed handoff.
* Once the failure is known, report it if all lanes and in-flight reads
  have settled without acceptance. This covers zero lanes at publication
  and a failure arriving after owner withdrawal. A stop alone carries
  no failure.
* Each accepting page owns its result independently. Several pages can
  later withdraw and report the same source error. The router owes no
  additional report once one lane has accepted.

Record the read's actual outcome in the subscriber's exit commit. Send
that evidence to the producer after unlocking and before waking the
caller. The producer retains the pull identity across a racing detach.
Neither tree has to enter the other while holding its own lock.

Normal retirement requires a terminal router, actual reader exit and
no queued values or deliveries still owed. Each lane must have detached
or taken custody of its final answer. Moving a pull into the dispatch
queue does not establish receipt. A lane can retain its terminal answer
independently of the producer. Keep refusal of new subscribers observable
after unlinking.

Recheck after terminal transition, reader exit, lane drain and detach.
Once terminal and drained, the router cannot gain new work. Claim
`End(router)` only if the producer still permits that member. Commit
normal retirement there so a racing stop and a lane reading its final
answer see one consistent decision. Dispatch after unlocking, wait for
`Retired`, then finish the producer and discharge its parent link.
If owner stop wins, use ordinary cancellation. Canceling a router on
normal retirement can discard tails or replace a failure.

### Scheduling stays independent

`flatMap` is `interleaveMap(Width.one)`. A positive width bounds
simultaneous child slots, including openings and retirements. A single
reader advances them in deterministic round-robin order. An empty
replacement yields its turn. A slow retirement holds up the next turn.
Outer EOF ends refills and existing children finish. Only successful
retirement frees a slot.

Interpret `++` iteratively with a flat sequence of deferred continuations.
Open the right side after the left releases. Each opening gets fresh
positions. Avoid one recursive scope per join. Preserve the million-input
test and [independent ready-loop progress](adr/0002-stream-routing-and-effect-instances.md#progress-of-independent-stream-loops).
Pure values require no per-child physical resource registration.

## Waiting and failure policy

This proposal changes [ADR 0002's cleanup decision](adr/0002-stream-routing-and-effect-instances.md#cancellation-and-cleanup-ownership).
It replaces outer-only merge cancellation and requires scoped completion
to wait for owned releases. Host cancellation remains a prompt request.
An external supervisor retains responsibility for observing cleanup after
the initiating host returns.

| Caller or event | Waits for release? | Boundary |
| --- | --- | --- |
| `use`, `scoped`, `transfer`, `fold`, `foreach`, early consumer return | Yes | Own run, including failed consumption, callbacks, children and sinks. |
| `open`, `offer`, `hub` | On withdrawal or failed setup | Stop and join only the opening branch. Wait for actual setup exit, the stop hook and disposal of a late handle. Successful setup hands the live child to the scope. |
| `cursor.pull()` | On withdrawal, failure or EOF | A successful value leaves the cursor open. Withdrawal of an admitted call joins its traversal, as do interrupted `fold` and `foreach`. |
| Natural EOF, `++` advance, merge refill | Yes | The retiring input and its actual dependencies. |
| `requestStop()`, page retirement, disconnect, refusal, server stop | No | Fence admission, request stops, report stuck or failed cleanup separately. |
| Explicit `awaitReleased()` from outside the run | Yes | Observe the final cleanup result as often as needed. |
| Early HTTP response EOF | Response body only | The exchange separately retains the pool loan until the upload writer and its cleanup settle. |
| Hub subscriber leaving | Its own lane only | The producer scope owns the shared reader and upstream cleanup. |

A finalizer must never depend on the result of the run waiting for it.
Neither a consumer nor its finalizers may await their own scope's release.
The [early response test](../modules/http/src/test/scala/spoonbill/http/HttpClientEarlyResponseSpec.scala)
illustrates a legitimate dependency between different owners. The caller
must receive a response even if the upload's finalizer depends on that
response. A timeout can diagnose a blocked obligation. It cannot certify
release or return a pool loan.

### Errors and cleanup

The first exit stays primary. Retain the first cleanup failure separately.
It fails an otherwise successful run. `awaitReleased()` replays the
cleanup result independently. A host may never call it. Replaying a
failure neither claims it nor triggers a report.

[Outcome](../modules/effect/src/main/scala/spoonbill/effect/scoped/ScopeMachine.scala)
derives the ordinary caller's failure and any distinct cleanup failure
from the exit and first cleanup cause. At the root, the latter goes
directly to the reporter during completion. If a body fails and its
host leaves before accepting the error, withdrawal also sends the
body error to the reporter. Each cause gets one recipient.

| Root exit | Ordinary result with a failed close | Separate report |
| --- | --- | --- |
| Completed | Close failure | None |
| Canceled | Cancellation | Close failure |
| Failed | Body failure | Close failure if it is a distinct cause |

A `Cause` identifies one occurrence within the pure decisions. There
is no page-wide throwable registry. The interpreter reuses the active
exit's cause for the same propagated error. When a different stop
wins before an operation fails, the interpreter reports the observed
late failure once and returns the winning exit to the enclosing worker.

A result has one designated recipient. `Publish` makes an outward failure
available. `Accept` commits delivery to that recipient.
`Withdraw` before acceptance transfers notification to the reporter.
Publish and withdrawal may arrive in either order. The receiver alone
owns reporting of an offered input's failure. For an ordinary child,
its caller sees the primary error. A distinct cleanup failure goes to
the reporter while the parent is live or becomes a cleanup obligation
of a stopping parent. A recipient that accepts the complete outcome
already owns both errors.

For ordinary calls, acceptance is the runtime's commitment to return
the lifted error. A later native interruption can suppress propagation
to the enclosing caller. A dropped Future has no observable withdrawal.
Reporting every error after interruption would duplicate failures
that a caller already handled.

### Exchange receipts

The ordinary `scope.transfer` designates its caller. An HTTP adapter
designates the exchange **before launch**. Give each direction an
in-memory receipt keyed by transfer identity. It holds the immutable
outcome and the disposition of each distinct failure. For a request,
include the [input disposition](#uploads-and-request-bodies) when
adapting the transport. The private core does not yet infer request EOF.

The host obtains a [TransferReceipt](../modules/effect/src/main/scala/spoonbill/effect/scoped/TransferReceipt.scala)
from `scope.newReceipt()` and launches `receipt.transfer(source, sink)`
once. That operation returns the stored outcome, including on failure.
A refused launch fails the call and settles the unused receipt with
cancellation. A replay cannot replace the original outcome. If an
external scheduler refuses or drops the effect before entry, the host
must invoke `requestStop()` or `end()` on the reservation. No child
exists to signal that refusal.

`receipt.outcome` registers a removable waiter. `receipt.error(cause)`
exposes the original exception for a cause stored by this receipt.
Inspection leaves handling and reporting rights unchanged. A foreign
cause is an invalid argument. `handled(cause)`
commits the host's decision and returns whether this caller claimed it.
`end()` withdraws the recipient. `requestStop()` independently stops
the running child, even during a suffix after a claim has retired.

**Accepting custody and handling a cause are separate decisions.**
A canceled waiter can disappear after reading the primary error and
before acting on it. Reading the receipt changes no obligation. Only a
committed host action, such as selecting a failure response, acknowledges
the cause it handles. A distinct cleanup failure still needs its own
disposition. A primary repeated as cleanup is one occurrence.
Expected cancellation alone carries no failure to report.

| Event | Decision |
| --- | --- |
| Admit | Link the child, stop target and empty receipt before starting work or publishing the body. A rejected launch still settles the reservation. |
| Child completes | In the completion commit, store the matching outcome and accept custody of each outward cause. Mark each unhandled. Ignore repeated or stale completion. Wake waiters after unlocking. |
| Waiter leaves | Remove just that waiter. A disconnect can request stop separately. Keep the receipt through cleanup. A later waiter sees the same result. |
| Host handles a cause | Commit its disposition with the host's decision. Only an unhandled cause can become handled. Replaying a receipt or a release notice changes nothing. |
| Exchange ends after storage | Atomically claim a report for each still unhandled cause. A late acknowledgment or repeated end cannot claim it again. |
| Exchange ends before storage | Withdraw the recipient. Preserve that decision until completion, including a late setup or cleanup failure. Publication then claims each otherwise unobserved report once. |

Use the transfer's commit boundary for the exchange slot. Before
storage, the delivery decision assigns custody to the exchange or the
reporter. After storage, only the exchange owns the outstanding causes.
The parent gets completion only, even during shutdown. Dispatch reports,
complete promises and run host callbacks **after unlocking**. A scan
of currently stored errors at disconnect would miss a later failure.

A callback on the returned `F[Unit]` would reintroduce the
[observed gap](../misc/stream-ownership-probes/readiness-0470c6e8/README.md#native-delivery).
Use the scope's outcome for release accounting and the exchange's own
protocol for wire completion. A host may need to reject a request or
abort the transport before the transfer can finish draining.

### Effect support

Composition needs no effect evidence. Execution takes one
`StreamRuntime[F]`, built by binding the shared interpreter to a
`StreamBackend[F]` that carries the selected `Effect[F]`. All descendants
use that instance for application work, including instrumented wrappers.
Code that only has `F[_]: Effect` must request the stronger capability
to run a stream. There is no implicit `runAsync` fallback.

Bind the selected instance with `StreamRuntime.future(effect)` or
`StreamRuntime.bind(backend, report)`. At a call site there is one
`given StreamRuntime[F]`. Obtain `Effect[F]` from that runtime.
Bind it once at service assembly and pass it to pages, transfers and
exchanges. Independent roots may share the same runtime. Check runtime
identity before moving an offer or attaching to a queue or hub. Reject
a mismatch before changing either side, even for the same `F`.

Keep the [existing backend interface](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamApi.scala).
The worker returns `F[Unit]`. Its answer can have any type. Storing
the value under the matching ticket is protected interpreter work.
Only the scope can authorize publication. A late value still requires
an acknowledgment of worker exit.

* `handoff` protects creation through deposit while allowing timeouts
  inside the creator. A failed registration invokes rollback once.
* `observeFailure` records a failure inside creation and around the
  protected handoff. The reservation keeps the first such cause.
  Preserve native interruption for the worker exit observer even if
  application recovery would handle it. In particular, ZIO adapters
  inspect the cause directly. A typed `CancellationException` remains
  a failure. For compound ZIO causes, the creator, rollback and
  worker exit all select the first typed failure, otherwise the first
  defect, before considering interruption. Backend wrappers must
  implement this observation explicitly.
* `run` supervises one independently stoppable consumer, pull, loop or
  opening. A worker can cancel itself, fail before producing an answer
  or be rejected. Either install the exit observer before user code or
  register with a scope that atomically replays an earlier exit. ZIO 1
  uses the latter so the observer also sees a worker defect that skips
  the last continuation.
* `inline` runs in the current supervised worker. Reads, callbacks and
  sequential steps share that worker's context. Inline work must have
  a stop path to the worker or a source interrupt that can wake it.

Keep the consumer's answer separate from the cleanup wait. On success
commit `Exited` before `Finish(Completed)` to avoid canceling the worker
that just completed. Wait for the final outcome only after the consumer
answer. A canceled caller must also drain its owned obligations.

### Physical exit and effect failure

[TaskMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/TaskMachine.scala) specifies
the race. `Settle` resumes the backend caller. `Finished` discharges the
scope ticket through `Exited`. A read uses `ReadMachine.finish` for that
same discharge. Never send a second exit from an enclosing finalizer.

[Run.admitJob](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamEngine.scala)
constructs the job with its immutable work ticket before attaching its
stop action. A stop can finish the job as soon as the lock is released,
even before the admitting thread receives the commit result. The
reader's authority to withdraw a demand ends separately at handoff.

| First event | Caller | Worker obligation |
| --- | --- | --- |
| Rejection or stop before entry | Settle once. | Fence queued entry and finish the ticket. |
| Worker fails or cancels itself | Settle from the actual exit even when the answer was never produced. | Finish once. No dangling answer promise. |
| Worker exits normally | Await the answer. EOF can require retirement first. | Finish immediately so release can produce that answer. |
| Answer or caller stop during work | Settle once and request interruption. | Wait for physical exit. Preserve a genuine late failure. |
| Launcher fails after dispatch | Request stop and preserve the winning exit. | A dispatched worker can still enter. Fence entry or wait for actual exit. |

A strict Future may already be running when a continuation hook
throws. The old `delayAsync` called a second hook while flattening
the result. This could fail the wrapper while the file was still in
use. Changing the backend's result type alone cannot repair a source
or step that uses `delayAsync` internally.

1. **Check before work.** The instrumented built-in Future now checks
   its continuation once per `delayAsync`, before evaluating the body.
   A rejection there starts no work. Preserve the selected instance
   for application code. Custom instances must uphold the same order
   and preserve observation of any task they start.
2. **Observe actual exit.** The backend suspends its by-name task.
   Avoid redundant suspension around entered work. The
   [Future backend](../modules/effect/src/main/scala/spoonbill/effect/scoped/FutureStreamBackend.scala)
   turns synchronous throws, including `InterruptedException`, into
   failed Futures. A `NonFatal` catch alone would strand the ticket.
   If a worker continues beyond its returned effect, the adapter owes
   separate evidence of exit.
3. **Protect ownership.** [Effect.bookkeeping](../modules/effect/src/main/scala/spoonbill/effect/Effect.scala)
   keeps the built-in Future's startup hooks and excludes fallible
   continuation checks from internal state changes, result capture,
   handoff and mandatory cleanup. Custom and native effects keep their
   own control primitives. A startup error after dispatch does not
   prove rejection. A fallback and the original cleanup must compete
   for the same entry. Never retry a close whose entry is uncertain.
4. **Account for failures.** Preserve each independent application or
   cleanup failure observed by the interpreter. A hook that prevents
   entry fails that operation. If instrumentation and the work both
   fail, the adapter may see only one error. Instrumentation needing
   its own diagnostics must record them at the hook. Do not infer a
   second failure from cancellation.

The [Future tests](../modules/effect/src/test/scala/spoonbill/effect/scoped/FutureHookSpec.scala)
cover nested delayed work and synchronous interruption. A pool also
needs protected reservation, registration and return or retirement.
Changing hook order alone left loans pending in the pool experiment.
That fix belongs to the pool.

An expected cancellation after an answer must not turn a successful
read into scope cancellation. A caller stop also requests scope stop.
An outer native finalizer alone cannot certify physical worker exit.
Wrappers of cancelable effects must forward native `guarantee` so
interruption still runs withdrawal and cleanup.
See the [existing effect contract](../modules/effect/src/main/scala/spoonbill/effect/Effect.scala)
and [handoff experiments](../misc/effect-handoff-probes/README.md).

### Context and backend support

Callback registration is part of the work that touches the resource.
On [ZIO 1](../interop/zio/src/main/scala/spoonbill/zio/ZioEffect.scala),
`Effect.promise` runs the registration in a synchronous step on the
calling fiber. Only after it returns does the fiber wait interruptibly
for the first answer. A raw `ZIO.effectAsync` can let interruption run
the caller's finalizers while its registration is still running. A
source using that primitive directly must protect registration itself.
Keep registration short. Waiting for the peer belongs in the
interruptible part.

On ZIO 1 the callback completes a single promise. An answer already
present at the end of registration requires no queue turn. For a
pending answer the completing thread queues the waiting fiber directly.
Application error conversion runs on that fiber. The [executor test](../interop/zio/src/test/scala/spoonbill/zio/ZioPromiseSpec.scala)
drives each turn explicitly.

A new worker inherits its caller's context.
Each sequential step in a loop sees the previous step's local changes.
Cats Effect 3 does not promise to copy those updates back to the caller
after the run. A separate pull can have a new worker. A shared router
has its own reader context.

[Future](../modules/effect/src/main/scala/spoonbill/effect/scoped/FutureStreamBackend.scala),
[Cats Effect 3](../interop/ce3/src/main/scala/spoonbill/cats/Ce3StreamBackend.scala),
[ZIO 1](../interop/zio/src/main/scala/spoonbill/zio/Zio1StreamBackend.scala)
and [ZIO 2](../interop/zio2/src/main/scala/spoonbill/zio/Zio2StreamBackend.scala)
are the initial implementations. Both ZIO adapters currently require
`Throwable` errors. Future hosts install disconnect hooks before opening
and explicitly request stop. Keep Cats Effect 2 and Monix out of this
initial implementation given the observed early cancellation and release
failures. Decide the migration of dependent modules before changing
published support.

## Migration at the application boundary

These are the target contracts. The private core implements composition,
file reads, transfers, host receipts, queues and scoped hubs. The
published API, HTTP adapters, browser and native stream bridges still
use their existing paths.

| Current operation | Next major contract |
| --- | --- |
| `Stream.Template.mat`, raw `pull` and `cancel` | Compose a plan. Run it in a root or a named parent. Only a cursor reads. |
| `flatMapConcat`, `flatMapAsync`, `flatMapMergeAsync` | Choose sequential or bounded interleaving. Move acquisition inside a deferred source. |
| `collect` | Keep one demand through skipped inputs and run retries iteratively. |
| `over` | Allocate progress state per opening. Only natural EOF triggers the end step. |
| `tap` | Track the callback as work. Failure ends the run and releases its resources. |
| [Decoder](../modules/effect/src/main/scala/spoonbill/effect/Decoder.scala) | Allocate decoder state and pushback per traversal. Keep leftover input with the decoding session across frames. |
| `sort` | A partition owns one reader and bounded racks. Preserve FIFO, whole-partition cancellation and explicit overflow. Open required racks before starting upstream. |
| `buffer` | The producer owns its timer, queue and pending batch. Preserve accepted-prefix draining on failure and discard on cancellation. |
| [Queue](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamQueue.scala) | Reject a second reader. Apply [owner admission](#queue-admission) to attachment, delivery and blocked producers. Preserve graceful drain. |
| [Hub](../modules/effect/src/main/scala/spoonbill/effect/Hub.scala) | Preserve dynamic subscriptions while live. [Retire the producer](#hub-retirement) after terminal routing and lane drainage. |
| [FileIO reads](../modules/effect/src/main/scala/spoonbill/effect/io/FileIO.scala), `unfoldResource` | Defer allocation. A path can open again. An existing input is one-shot. Blocking operations run on the blocking executor. |
| `FileIO.write` | Acquire a `Sink` directly. Put flush or commit in `finish`, disposal in `close`. Run `scope.transfer(plan, sink)` so revocation reaches the writer. |
| `handleConsumed` | Replace observation of pulls alone with the [exchange receipt](#exchange-receipts) for consumption. Distinguish natural end, handler failure and withdrawal. |
| fs2, ZIO, Akka and Pekko bridges | Bind each materialization to a traversal. Cover abandonment before the first pull, early completion, failure and interruption. Never assume that registering a finalizer on first read covers an unstarted body. |

### Uploads and request bodies

The exchange owns an incoming body until a consumer claims it. List
file metadata first, then request each browser upload inside a scoped
consumer. Returning a list of already open bodies leaves a request
waiting if the application never visits an entry. Use a separate
offer per upload. Ending one handler must leave the page and sibling
uploads usable.

An early `use(_.pull())` and a full drain can both finish with
`Outcome(Completed, None)`. The exchange must also know **which input
reached EOF**. Bind the request body identity before offering it. On
its natural retirement, commit evidence of EOF to the exchange before
detaching the segment. An unrelated suffix ending, a count of bytes,
and a successful close cannot supply this evidence. Only the issuer
decides whether someone may claim the input.

| Request history | Consumption decision |
| --- | --- |
| Refused or abandoned before a consumer starts | Settle as refused or withdrawn immediately. Withdraw the unused offer. No consumer result is owed. |
| Consumer succeeds and this input reached EOF | Acknowledge consumption after any sink finish and required cleanup succeed. |
| Consumer succeeds without this input's EOF, or cancels | Record withdrawal. An early application result may still be useful. |
| Consumer, finish or cleanup fails | Preserve the failure even if EOF was already observed. |

Derive the decision from the input evidence and the outcome when
publishing the receipt. An early refusal can initiate transport cleanup
while an admitted consumer drains. If a response echoes the request,
keep the exchange alive through transmission. Handler return alone
cannot release the input.

The transport must wake an outstanding read and either verify a
bounded drain through the framing boundary or close the connection.
Give socket reads an idle limit, including while awaiting the initial
request. A vanished peer may produce neither EOF nor an immediate
disconnect. On expiry the transport must stop the exchange and wake
any blocked I/O. The adapter owns this policy. The timeout alone
does not establish that work has exited.
Where an early refusal needs the socket, send it before closing and
observe cleanup separately. The [standalone cancel path](../modules/http/src/main/scala/spoonbill/http/HttpServer.scala#L136)
can leave a read in flight. The [ZIO HTTP probes](zio-http-request-body-lifetime-2026-12-11.md)
also show why releasing a stream alone cannot authorize socket reuse.

### Downloads

Keep three independent decisions visible at the route.

1. **May the page send this output?** Preserve the original view's
   admission check at the request and for each frozen chunk. This also
   applies to managed pages without sign-in. A replacement owner cannot
   authorize an old view. Guarded sessions currently refuse these
   [legacy HTTP routes](../modules/spoonbill/src/main/scala/spoonbill/server/internal/SpoonbillServiceImpl.scala).
2. **May this request take the input?** HEAD reads available metadata
   only. Other methods except GET cannot take the input. One authorized
   GET reserves the descriptor before headers. Concurrent and later
   GETs receive 404. The frontend registry owns the transition from
   available to serving to removed. It records the transfer identity
   and retains the stop link through transmission. The descriptor
   decides HTTP admission. Only the issuer scope can grant the input.
   A failed start consumes the reservation and releases any claimed input.
3. **Who ends the transfer?** The transfer scope owns its body. A
   disconnect, source failure or conversion error stops that transfer.
   The page owns the child lifetime. The HTTP exchange handles its
   result. Preserve the cause and keep the page and sibling downloads
   usable. Loss of output authority fences the page. Retirement
   withdraws unused offers and stops linked transfers.

Register the stop target and exchange receipt before publishing a
response. Recheck the reservation and authority at publication. If
retirement won during setup, stop the unpublished transfer. Abandonment
before the first pull must still trigger cleanup. A completed input
segment says nothing about bytes still waiting to be written. The
[framing decision](adr/0005-transport-deadlines-and-framing.md)
governs the final write. Put a required success terminator in
`finish`. Abort an incomplete response, including an unsized one,
without sending a successful terminator. Keep the exchange
until transmission and transfer cleanup have both settled.

Offer retries only through an explicit factory for a fresh complete
representation per authorized GET. Specify a stable version and length
or declare that the content is regenerated. Bound the offer lifetime and
concurrent attempts. Reopening a path alone cannot promise identical
bytes. A transfer surviving its page would need an independently owned
export with its own authority and lifetime. Keep that separate.

## Revision 7 acceptance cases

The [local diagnostics](../misc/stream-ownership-probes/readiness-0470c6e8/README.md)
reproduce the starting failures. Use gates to control both orders
of each race. Record finalizer entry and worker exit, join teardown,
and check the exact refusal or cancellation. In particular,
`StreamCanceled` is also an `IllegalStateException`. A timeout can
detect stalled progress but cannot establish release.

| Boundary | Test and required outcome |
| --- | --- |
| Cursor | Hold setup, a stop hook, a read or a step inside a native bracket. Cancel `open`, `offer` and `hub` during creation. Cancel `pull`, `fold` and `foreach`. Require exit before enclosing close. Delay a manual answer after worker exit and verify a second pull is busy. After handoff, cancel the first caller and let the next step depend on that cancellation returning. |
| Transfer | Stop the issuer and the receiving page separately during sink setup and a blocked write. Make progress depend on the stop hooks. Hold actual exit and check neither handle closes early. A late creation closes once. A competing claim never opens a second sink. |
| Finish | Empty and nonempty success each finish once before close. Stop during setup or failure during read or write skips finish. Stop a gated finish, require its interrupt and hold close until actual exit. Fail finish and close separately and together. Preserve evidence of a committed output. |
| Segment | Delay revocation until an empty or nonempty segment retires. The suffix continues. Disconnect during that suffix and verify the host still stops it. |
| Execution | Stop between job admission and worker entry. Hold callback registration during interruption and require registration to finish before close. Throw before entry and after dispatch. Exercise nested `delayAsync`, ready Futures, startup rejection, duplicate callbacks and synchronous interruption during create, read, step and close. Require one discharge per ticket and one release per acquired handle. |
| Runtime | Reject a foreign offer, queue or hub before mutation. Verify the original runtime can still use each handle. |
| Queue | Hold cleanup after owner stop. Try attachment, offer, buffered take, promotion and graceful stop. Insert reader-only, owner-only and shared stops between permission samples. Check FIFO, reentrant notifications and a fresh reader. Time out only the waiter during session close and join the same pull again. |
| Hub | Drain a slow tail after fast EOF. Join a replacement during a live read. Fail with zero, one and several lanes. Race all subscribers leaving with failure publication, including a failure after owner withdrawal. Check acceptance at read exit and stop with idle lanes. Require one fallback only if no lane accepts. After 200 drained hubs, child links return to baseline. |
| Delivery | Gate cancellation around receipt storage on CE3 and both ZIO versions. Reject launch and end the exchange before and after publication. Replay without acknowledgment, handle just the primary, then race acknowledgment against retirement. Each distinct cause gets one disposition with a live or stopping parent. |
| Retention | Keep spent offers and exhausted cursors reachable on a live page. Verify their input payloads, buffers and callbacks detach while repeated EOF and refused claims still work. Compare with a live handle and a released traversal with no retained token. Weak references alone cannot prove release. |
| Request | Compare early return with a full drain. Only one acknowledges consumption. Test refusal without a claim and failure after the final pull. |
| HTTP and browser | Test simultaneous GETs, HEAD, failed upload handlers, abandoned bodies, early responses, echo and disconnect before and during writes. Check exact bytes, page usability, release counts and connection reuse independently on standalone, Akka, Pekko and ZIO HTTP. |

Keep the ordering, descriptor, deep join, instrumentation and cost
controls from [revision 5](stream-ownership-experiments.md#revision-5-implementation).
Run the [sustained transfer check](../misc/stream-ownership-probes/transfer/README.md) with a slow destination and a
long-lived page. Record latency, allocation and retained children
alongside the in-memory merge comparison.

Before migrating small sources, measure sequential executor rounds
for one ready source from opening through release. See the [round 8
measurements](stream-ownership-experiments.md#small-sources-under-load)
and the [proposed budgets](scoped-stream-core-review-guide.md#remaining-limits).
Retain the same ownership checks under load.

### Existing model and tests

1. Check [the API](../modules/effect/src/test/scala/spoonbill/effect/scoped/StreamApiSpec.scala) for
   application composition and unforgeable live handles.
2. Follow the [aborted inner opening](../modules/effect/src/test/scala/spoonbill/effect/scoped/WorkSpec.scala)
   and the [failure after handoff](../modules/effect/src/test/scala/spoonbill/effect/scoped/OpeningSpec.scala).
   Verify who can close the session while a stop hook is still pending.
3. Compare a [fresh and claimed read](../modules/effect/src/test/scala/spoonbill/effect/scoped/ReadSpec.scala),
   then inspect [exclusive steps](../modules/effect/src/test/scala/spoonbill/effect/scoped/PullSpec.scala)
   and [worker self-cancellation](../modules/effect/src/test/scala/spoonbill/effect/scoped/TaskSpec.scala).
4. Check [offer withdrawal](../modules/effect/src/test/scala/spoonbill/effect/scoped/OfferSpec.scala)
   and [queue delivery](../modules/effect/src/test/scala/spoonbill/effect/scoped/QueueReadSpec.scala)
   independently of the transport.

The [local review guide](scoped-stream-core-review-guide.md) lists the
implementation order, test commands, limits and failure cases.
The [experiment archive](../misc/stream-ownership-probes/README.md)
contains the historical review fixtures and current stress checks.

### Adoption order

1. Review the private transfer, queue, hub and receipt implementation
   and its [evidence](stream-ownership-experiments.md#revision-7-implementation)
   across all four initial backends.
2. Migrate sinks, uploads and downloads with a host receipt and an
   explicit stop path on each transport. Verify the real exchanges
   before replacing the published routes.
3. Migrate partitioning, batches, decoders and native bridges. Remove
   temporary adapters and update the public API, contract tests, support
   matrix and affected ADRs together for the next major release.
