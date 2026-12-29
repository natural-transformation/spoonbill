# Streams, cursors and ownership

**Revision 6 · design for review · next major release · 2026-12-29**

A stream describes a computation. A cursor answers one reader. A scope
owns the lifetime of a run. **The parent stops and joins the child.
The designated recipient handles its result.** A
failed download can therefore finish without ending the page that
started it.

**A transfer owns both ends of a copy.** Revoking a live input must
reach the writer that is holding it. Only the writer's actual exit
allows its borrowed resources to close.

The [private implementation](../modules/effect/src/main/scala/spoonbill/effect/scoped/)
in [PR #163](https://github.com/natural-transformation/spoonbill/pull/163)
at `0470c6e8` implements [revision 5](https://github.com/natural-transformation/spoonbill/blob/0470c6e8b715ed629e59c3ae945dd318d733d43a/docs/stream-merge-cancellation-proposal.md).
Revision 6 specifies changes to that implementation. The public baseline
is `2124fe2a`. [ADR 0002](adr/0002-stream-routing-and-effect-instances.md)
and the published support matrix remain in force.

## What changed in revision 6

The [readiness probes](../misc/stream-ownership-probes/readiness-0470c6e8/README.md)
found four cases missed by the scoped suites. They also isolated the
boundary of native error delivery. The right column is the proposed
contract. The [experiment notes](stream-ownership-experiments.md#revision-6-evidence)
separate measured results from work still required.

| Observation on revision 5 | Decision to review |
| --- | --- |
| Revoking a claimed input left both sides waiting for a blocked write. | [One transfer](#one-transfer-owns-both-ends) claims the input, opens the sink, admits each write against both and signals both on stop. |
| A throwing Future hook closed an input during a read or an `evalMap` step. | Let the [backend](#effect-support) observe the original result type. Only [actual exit](#physical-exit-and-effect-failure) can discharge entered work. |
| After the queue owner stopped, an independent reader still received a new offer. | [Queue admission](#queue-admission) checks the lifetime of the owner and the reader in the same decision as the FIFO change. |
| 200 exhausted hubs left 200 child links on one page. | [Hub retirement](#hub-retirement) follows terminal routing and lane drainage. A live producer can have zero lanes. |
| Native interruption could prevent an already accepted error reaching application code. | An [exchange receipt](#exchange-receipts) accepts the outcome before waking any waiter. Ordinary effect calls keep their existing delivery boundary. |

Review the [owners](#subdomains-and-state-ownership) and
[atomic decisions](#which-facts-commit-together), then try the
[acceptance cases](#revision-6-acceptance-cases).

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

### Decisions retained from revision 5

| Third review finding | Decision and observable result |
| --- | --- |
| A consumer recovers but still loses the page | Every public opening and offer has its own linked scope. A failed traversal drains before returning its error. A caller can recover and open another. |
| A stop can abandon a handle during creation | Protect creation through deposit against external cancellation. Let the creator apply its own timeout. Never infer physical release from a timeout. |
| A step outlives the row it uses | Each item carries the exact resources that yielded it. Admit a use in every contributing scope before invoking the callback. |
| Errors go missing or appear twice | Separate the result recipient, the retained cleanup outcome and the reporter. Explicit withdrawal transfers a pending failure notification. |
| Issuer and receiver can both own an offer | Move the idle handle and install a revocation link atomically. Only the receiver can close the transferred handle. End the link at that segment's EOF. |
| One worker per step loses sequential context | Supervise each independently stoppable pull or loop. Run its reads and steps inline on that worker. A different scope can still interrupt the whole traversal. |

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
| Transfer | One linked transfer scope | The source traversal, sink reservation, stop target and final outcome use the ordinary lifetime rules. The sequential program decides the next operation. |
| Execution | [Task](../modules/effect/src/main/scala/spoonbill/effect/scoped/TaskMachine.scala) per invocation | Entry, interruption request, caller settlement and whether the worker still owes an exit. The backend supplies evidence of exit. |
| Physical I/O | Source or sink adapter | Handle, physical activity and evidence that work has stopped touching the handle. |
| Ordering | [Merge](../modules/effect/src/main/scala/spoonbill/effect/StreamMergeMachine.scala) | Slot assignment, rotation and whether refilling is over. |
| Ordering | Concatenation | Deferred expressions and the next input to open. |
| Decoding | Decoder session | Parser state, pushback and remainder across frames. |
| Distribution | [Queue](../modules/effect/src/main/scala/spoonbill/effect/QueueMachine.scala) | Buffered items, capacity, producer waiters and the decision to stop accepting and drain. Its owning scope supplies lifetime permission. |
| Distribution | [Queue reader registration](../modules/effect/src/main/scala/spoonbill/effect/scoped/QueueReadMachine.scala) | Exclusive reader attachment and removable waiter. |
| Distribution | [Router](../modules/effect/src/main/scala/spoonbill/effect/StreamRoutingMachine.scala) | Shared read credit, lane membership, delivery order, terminal routing and remaining tails. The producer scope owns upstream disposal and unlinking. |
| Live input handoff | Dedicated issuer scope | Its idle live member is the offer. [OfferMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/OfferMachine.scala) composes the move and the receiving reservation without its own spent flag. |
| Result delivery | [DeliveryMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/DeliveryMachine.scala) per outward failure | Which recipient has accepted responsibility or withdrawn, and whether a report is owed. |
| Browser | [Page provider](adr/0008-domain-context-map.md) | Current view, ownership epoch and output authority. |
| Browser | Frontend | Descriptor lookup, offer policy and links to active transfers. |
| HTTP | Exchange | Admission of a body, evidence of request EOF, the receipt for each direction, response handoff and retention of a pool loan. |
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
show the existing private API. Revision 6 adds a terminal operation
`scope.transfer` and strengthens execution and distribution contracts.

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

The [revision 5 copy example](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamApi.scala#L221)
creates sibling scopes for the traversal and sink. When the issuer
revokes its input, the traversal waits for the write. The sink bracket
waits for the traversal to return before interrupting the writer.
Both can wait forever. Wrapping the whole copy in another scope leaves
that dependency intact.

Add one operation to `Scope[F]`. The sink is a resource whose live
handle writes one value. The resource already defines how to interrupt
and close that handle.

```scala
def transfer[A](source: Stream[F, A], sink: Resource[F, A => F[Unit]]): F[Unit]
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

The [trial](../misc/stream-ownership-probes/readiness-0470c6e8/copy-trial.diff)
used an internal stream of units to test the arrangement. The proposed
API exposes only the terminal result.

| Next operation | What permits it | What follows |
| --- | --- | --- |
| Open the source | Link T, its stop target and result recipient before starting setup. | Open the initial plan without pulling. A bare offer is claimed here. A refused claim leaves the destination untouched. |
| Open the sink | Initial source opening succeeded and T can reserve the sink. | Register the setup hook before waiting. A failed sink opening stops T and releases the input. A consumed claim stays spent. |
| Read | The sink is live and no write is outstanding. | One value permits one write. Natural EOF retires the source and proceeds to sink retirement, including an empty source. |
| Write | In one commit admit the step with every dependency of the item **and** the sink. Union IDs that belong to the same scope. | Run the function and its returned effect under that admission. Drop all uses on actual exit. Only success while T is open permits another read. |
| Retire the sink | The source has ended successfully and the last write has exited. | Issue `End(sink)`, wait for `Retired`, exit the consumer and finish T. A failed close fails an otherwise successful copy. |

These are continuations of a serial program. The existing opening,
demand, task and scope decisions guard each transition. T owns the
first exit and the cleanup outcome. There is no separate mutable
`copying`, `stopped` or `finished` flag. Apply the same rules to a
deferred file source and a claimed upload. A failed transfer can
leave already written bytes at the destination.

**If stop wins**, refuse new operations, signal every live input,
pending opening and sink, and request worker interruption before
waiting for any of them. A protected creation can still return a
handle. Deposit and release it without publishing it. Never invoke
a sink factory if its reservation was refused. An admitted write
holds both sides through actual exit, even if its answer already
failed. Wait independently for the signal acknowledgments. After
the last obligation settles, return T's outcome to its recipient.
The receiving page can handle a failure and continue.

### A claim ends at the segment boundary

An offer is a dedicated child with one live member. Closing that child
withdraws an unused input. For an authorized claim, reserve a distinct
fresh segment in the receiving tree. Move the idle handle, remove the
issuer's right to release it, register the receiver's responsibility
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
| `close` | Once, after all dependent work and the signal settle. | Confirm physical disposal or return the cleanup failure. |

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
sink only after natural EOF. A worker waiting for retirement must
already have relinquished its use of that member. Independent peers
may release in either order.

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

One outstanding demand can survive many skipped turns. A stale turn
cannot deliver or retire. A stale demand cannot cancel a later one.

* A manual value returns the cursor to idle. A loop's `StepDemand`
  moves directly to `Stepping`. A second pull on that cursor returns
  `Busy` immediately, including from the callback itself. Only a
  matching `StepExited` can let the loop continue. Independent cursors
  remain usable. Use a serial manual pull loop or a decoder for lookahead.
* Natural EOF moves to `Ending`. Commit `End` and the physical read's
  `Exited` before waiting for retirement. Only matching `Retired`
  delivers `None`. Finish the plan and discharge its link. A caller
  holding an exhausted cursor can repeat EOF while its parent is open.
* Keep the initiating demand until `Stopped` settles every pending or
  ending reader exactly once. An early successful return cancels any
  abandoned demand. A delivered step receives no second answer.
  An explicit stop surfaces as `StreamCanceled` through the error channel.
  Native interruption preserves its backend semantics.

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
| Cursor and step | Enter `Stepping` with exclusive delivery. A stop before the resource tickets are admitted prevents callback entry. On return drop the borrowed uses before `StepExited`. Only `Continue` allows another iteration. |
| Transfer and step | Check T, the yielding members and the sink together. Admit all uses or none. Stop and a new write cannot both win admission. |
| Queue, owner and reader | Check owner lifetime and FIFO admission. For delivery also verify the reader and turn. Commit removal, promotion and the exact notifications together. |
| Router and producer | Derive retirement from terminal phase, upstream exit and remaining lane obligations. Claim normal retirement through the producer scope's member transition. |
| Parent and child | Register the child's stop link with the parent ticket and propagate stop before any release waits. Only the child's final outcome can discharge the link. |
| Stop and notification | Consume `Stopped` before publishing `Notify`. Detach waiters for reads, openings and retiring brackets. Each gets the winning error or cancellation so its caller can unwind. |
| Exchange and delivery | Register the transfer and its recipient before launch. Accept custody of a result together with storing the receipt. Notify waiters afterwards. |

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

Use the dedicated `Dequeue` node. Compose the queue and reader decisions
with scope permissions from a single snapshot. Hold the queue monitor
first, then the owner and reader tree boundaries in the fixed order
of [Boundary.together](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamControl.scala).
Acquire a shared tree once. Never enter a queue while holding a tree
monitor. Stop fences admission in the tree and dispatches withdrawal
after unlocking. Detach the exact callbacks before unlocking and run
them after **all** locks are released. A callback can reenter the queue.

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

The router receives the upstream result once. On failure it publishes
one shared cause. Each eligible lane can read that same failure.
The first lane to accept it discharges the router's reporting duty.
If the last eligible lane withdraws before any acceptance, report once.
With zero lanes at publication, report immediately. Use the existing
delivery decision for this duty. A lane detaching cannot withdraw
another lane's opportunity to receive the error. The producer's parent
gets no extra reporting right.

For normal retirement, including upstream failure, the router can
relinquish its producer when it is terminal, the reader has exited
and every lane has detached or taken custody of its final answer
with no values or deliveries still owed by the router. Recheck on
terminal transition, reader exit, lane drain and detach. A lane can
retain a terminal answer independently of the producer. Keep the
closed hub's refusal of new subscribers observable after unlinking.

Compose that predicate with `End(router)` under the router monitor
then the producer boundary. Only the live member can retire. Dispatch
after unlocking, wait for `Retired`, then finish the producer and
discharge its parent link. A racing owner stop uses the scope's
ordinary stop path. Never invoke the legacy router's cancel operation
as normal retirement. It can discard tails or replace a failure.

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
cleanup result independently. A closed scope has a known result, which
can include a failed release.

A `Cause` identifies one occurrence within the pure decisions. There
is no page-wide throwable registry. The interpreter reuses the active
exit's cause for the same propagated error. An operation that fails
after a different stop reports that failure once and returns the
winning exit to the enclosing worker.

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

Make the result recipient an explicit argument to the internal transfer
runner. The public `scope.transfer` selects its caller. The HTTP adapter
selects the exchange **before launch**, so the host can observe a result
even if a waiting fiber disappears. Give each direction of the exchange
one in-memory receipt keyed by transfer identity. It references the
immutable final scope outcome, including the winning exit and any
distinct retained cleanup failure. For a request, include the
[input disposition](#uploads-and-request-bodies). The receipt survives
cancellation of a waiting fiber for the exchange's lifetime.

| Event | Decision |
| --- | --- |
| Admit | Register the child, stop target and empty receipt before starting work or publishing the body. A rejected launch must still settle its reservation. |
| Child completes | With the transfer's completion decision, store its final outcome in the matching installed receipt and accept delivery of any outward failure. Then wake waiters outside the lock. A stale or repeated completion changes nothing. |
| Waiter times out or leaves | Remove just that waiter. A disconnect can separately request transfer stop. The exchange retains responsibility through cleanup. Later observers see the same outcome. |
| Exchange relinquishes its role before handoff | Remove the recipient and commit `Withdraw` together. Send each otherwise unobserved cause, including distinct cleanup, to the reporter once even if published later. Normal disconnect keeps the receipt installed. |
| Receipt already owns the result | The exchange alone decides how to handle it. Replaying a receipt, a cleanup acknowledgment or an issuer's disposal notice creates no additional report. |

The receipt belongs to the exchange. Its slot participates in the
transfer tree's commit, without calling the host under a lock. Assign
the recipient when linking the child. For an exchange transfer, the
parent receives completion only, even during shutdown. It cannot
inherit or report either error. A callback on the returned `F[Unit]` would
reintroduce the [observed gap](../misc/stream-ownership-probes/readiness-0470c6e8/README.md#native-delivery).
Use the scope's outcome for release accounting and the exchange's own
protocol for wire completion. A host may need to reject a request or
abort the transport before the transfer can finish draining.

### Effect support

Composition needs no effect evidence. Execution takes one
`StreamRuntime[F]`, built by binding the shared interpreter to a
`StreamBackend[F]` that carries the selected `Effect[F]`. All descendants
use that instance, including wrappers with instrumentation. Code that
only has `F[_]: Effect` must request the stronger capability to run a
stream. There is no implicit `runAsync` fallback.

Bind the selected instance with `StreamRuntime.future(effect)` or
`StreamRuntime.bind(backend, report)`. At a call site there is one
`given StreamRuntime[F]`. Obtain `Effect[F]` from that runtime.
Bind it once at service assembly and pass it to pages, transfers and
exchanges. Independent roots may share the same runtime. Check runtime
identity before moving an offer or attaching to a queue or hub. Reject
a mismatch before changing either side, even for the same `F`.

Revision 5 requires an `F[Unit]` worker in
[StreamApi.scala](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamApi.scala).
That forces a read returning `F[Option[A]]` through an extra transformation
before the backend sees it. In revision 6, let the backend observe the
worker's actual result type `W` independently of the caller's answer `A`.

```scala
enum TaskExit[+W] {
  case Completed(value: W)
  case Canceled
  case Failed(error: Throwable)
  case Rejected(error: Throwable)
}

abstract class StreamBackend[F[_]](val effect: Effect[F]) {
  def run[W, A](task: => F[W], answer: => F[A])(exited: TaskExit[W] => Unit): F[A]
  def inline[W, A](task: => F[W], answer: => F[A])(exited: TaskExit[W] => Unit): F[A]
  def handoff[A](create: => F[A])(commit: A => Unit, rollback: A => F[Unit]): F[Unit]
}
```

For a read, pass `input.read()` directly as the by-name task. Pass the
callback itself by name for an effectful step. The observer hands
`Completed(value)` to the interpreter, which stores the payload under
the matching turn and feeds only the exit decision to the pure model.
If the turn has lost permission, discard the value and still acknowledge
exit. Successful acquisition always follows the protected handoff below.

* `handoff` protects creation through deposit while allowing timeouts
  inside the creator. A failed registration invokes rollback once.
* `run` supervises one independently stoppable consumer, pull, loop or
  opening. Install its exit observer before user code. A worker can
  cancel itself, fail before producing an answer or be rejected.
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

| First event | Caller | Worker obligation |
| --- | --- | --- |
| Rejection or stop before entry | Settle once. | Fence queued entry and finish the ticket. |
| Worker fails or cancels itself | Settle from the actual exit even when the answer was never produced. | Finish once. No dangling answer promise. |
| Worker exits normally | Await the answer. EOF can require retirement first. | Finish immediately so release can produce that answer. |
| Answer or caller stop during work | Settle once and request interruption. | Wait for physical exit. Preserve a genuine late failure. |
| Selected hook throws after work starts | Fail the operation if still pending and request stop. Preserve an earlier winner. | The original operation still owes its exit. A late value cannot publish. Route a distinct late failure once. |

The backend owns the observation of execution. A strict Future can
start in `delay(task)` before the selected hook on `flatMap(identity)`
runs. That hook can throw, leaving the original Future running.
Observing only the failed wrapper would tell the scope it is safe to
close. This happened for both a read and a callback in the
[Future controls](../misc/stream-ownership-probes/readiness-0470c6e8/Readiness.scala).

1. Arm the task and reserve its uses before invoking the thunk. Run
   selected entry hooks before construction. Reject only if entry can
   still be fenced. A synchronous throw from an entered thunk counts
   as its exit if it returned no work. The producer owns any work it
   started without returning a handle.
2. At the point of invocation capture the **original** returned Future
   and register an unconditional completion observer before returning
   to any selected map, flatten or startup hook. Use a trusted backend
   callback for this bookkeeping. An already completed Future may
   call back immediately. Commit state before running notifications.
3. Keep the selected effect's hooks for application work and answer
   delivery. If a launcher throws after entry, send a failed answer
   and request scope stop. The original task still owns its exit.
   Only the matching completion can discharge an entered use.
   If physical work continues beyond the
   returned effect, the adapter owes an independent acknowledgment.
4. Apply this boundary at **each** user invocation, including setup,
   reads, steps, writes, interruption, rollback and close. An observer
   on the outer loop alone cannot protect an inner Future. Execute
   mandatory cleanup and its acknowledgment even if instrumentation
   fails. Never retry a close whose entry is uncertain.

Entry hooks can therefore run earlier than in revision 5. This is
an intentional timing change. Preserve hook errors and the selected
effect instance. The backend supplies exit evidence, the task issues
`Finished` once and the scope alone removes the ticket. Do not infer
a second count of uses from pending Futures.

An expected cancellation after an answer must not turn a successful
read into scope cancellation. A caller stop also requests scope stop.
An outer native finalizer alone cannot certify physical worker exit.
Wrappers of cancelable effects must forward native `guarantee` so
interruption still runs withdrawal and cleanup.
See the [existing effect contract](../modules/effect/src/main/scala/spoonbill/effect/Effect.scala)
and [handoff experiments](../misc/effect-handoff-probes/README.md).

### Context and backend support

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
file reads, queues and a bridge to the current hub router. HTTP, browser
and native stream migrations remain future work.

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
| `FileIO.write` | Describe the sink as a resource. Run `scope.transfer(plan, sink)` so destination failure releases the input and revocation reaches the writer. |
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
| Consumer succeeds and this input reached EOF | Acknowledge consumption after sink cleanup succeeds. |
| Consumer succeeds without this input's EOF, or cancels | Record withdrawal. An early application result may still be useful. |
| Consumer fails, or cleanup fails after success | Preserve the failure even if EOF was already observed. |

Derive the decision from the input evidence and the outcome when
publishing the receipt. An early refusal can initiate transport cleanup
while an admitted consumer drains. If a response echoes the request,
keep the exchange alive through transmission. Handler return alone
cannot release the input.

The transport must wake an outstanding read and either verify a
bounded drain through the framing boundary or close the connection.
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
governs the final write. Abort an incomplete response, including an
unsized one, without sending a successful terminator. Keep the exchange
until transmission and transfer cleanup have both settled.

Offer retries only through an explicit factory for a fresh complete
representation per authorized GET. Specify a stable version and length
or declare that the content is regenerated. Bound the offer lifetime and
concurrent attempts. Reopening a path alone cannot promise identical
bytes. A transfer surviving its page would need an independently owned
export with its own authority and lifetime. Keep that separate.

## Revision 6 acceptance cases

These are requirements for the implementation review. The
[local diagnostics](../misc/stream-ownership-probes/readiness-0470c6e8/README.md)
reproduce the starting failures. Turn each observation into an assertion
and test both orders of the relevant events. A timeout is a failed
progress check, never evidence that a resource has been released.

| Boundary | Test and required outcome |
| --- | --- |
| Transfer | Stop the issuer and the receiving page separately during sink setup and a blocked write. Both hooks must run without rescuing the write. Hold its actual exit and check neither handle closes early. A late creation closes once. A competing claim never opens a second sink. |
| Segment | Delay revocation until an empty or nonempty segment retires. The suffix continues. Disconnect during that suffix and verify the host still stops it. A write failure and independent close failure each have one observer. |
| Execution | Throw before entry, after dispatch and while a read, step, interrupt or close is pending. Check actual completion inside the finalizer. Include synchronous throws, ready Futures, duplicate callbacks and a distinct late failure. |
| Runtime | Use two runtimes over the same effect type. Reject a foreign offer, queue or hub before mutation. Verify the original runtime can still use each handle. |
| Queue | Hold cleanup after owner stop. Try attachment, offer, buffered take, promotion and graceful stop across roots. No admission succeeds. Race reader withdrawal with delivery and reenter from a notification. Verify FIFO order and a fresh reader. |
| Hub | Drain a slow tail after a fast subscriber sees EOF. Join a replacement during a live read. Fail upstream with zero, one and several lanes racing detach. Check fallback reporting and owner stop with idle lanes. After 200 fully drained hubs, child links return to baseline. |
| Delivery | Gate cancellation around receipt storage on CE3 and both ZIO versions. Replay after waiter cancellation. Exercise withdrawal, launch rejection and primary plus cleanup failure with a live and a stopping parent. Each cause gets one recipient. |
| Request | Compare a successful early return with a full drain. Only one acknowledges consumption. Test refusal without a claim and failure after the final pull. |
| HTTP and browser | Test simultaneous GETs, HEAD, failed upload handlers, abandoned bodies, early responses, echo and disconnect before and during writes. Check exact bytes, page usability, release counts and connection reuse independently on standalone, Akka, Pekko and ZIO HTTP. |

Keep the ordering, descriptor, deep join, instrumentation and cost
controls from [revision 5](stream-ownership-experiments.md#revision-5-implementation).
Add a sustained transfer workload with a slow destination and a
long-lived page. Record latency, allocation and retained children
alongside the in-memory merge comparison.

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

1. Review the revision 6 contracts against the private core. Implement
   physical exit observation before relying on it for transfers. Exercise
   the queue and hub rules independently, then run the combined probes.
2. Migrate sinks, uploads and downloads with a host receipt and an
   explicit stop path on each transport. Verify the real exchanges
   before replacing the published routes.
3. Migrate partitioning, batches, decoders and native bridges. Remove
   temporary adapters and update the public API, contract tests, support
   matrix and affected ADRs together for the next major release.
