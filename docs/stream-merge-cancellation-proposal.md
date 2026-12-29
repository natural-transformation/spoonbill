# Streams, cursors and ownership

**Next major release · proposal revision 5 · based on `2124fe2a`**

A stream describes a computation. A cursor answers one reader. A scope
owns the lifetime of a run. **The parent owns the obligation to stop and
join a child. The caller owns the decision to handle its result.** A
failed download can therefore finish without ending the page that
started it.

The [first implementation](../modules/effect/src/main/scala/spoonbill/effect/scoped/)
is private to Spoonbill. Its plans, lifecycle decisions, interpreter and
four backend adapters compile in the normal build. The current public
stream API, application transports, [ADR 0002](adr/0002-stream-routing-and-effect-instances.md)
and release support matrix remain in force. Migration is a separate
decision for the next major release.

Start with [state ownership](#subdomains-and-state-ownership), follow
[one interrupted callback](#one-interrupted-callback), then check
[which facts commit together](#which-facts-commit-together).
The [experiments](stream-ownership-experiments.md) include failures from
the reviews and an interpreter performance comparison.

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

### Revision 5 decisions

| Third review finding | Decision and observable result |
| --- | --- |
| A consumer recovers but still loses the page | Every public opening and offer has its own linked scope. A failed traversal drains before returning its error. A caller can recover and open another. |
| A stop can abandon a handle during creation | Protect creation through deposit against external cancellation. Let the creator apply its own timeout. Never infer physical release from a timeout. |
| A step outlives the row it uses | Each item carries the exact resources that yielded it. Admit a use in every contributing scope before invoking the callback. |
| Errors go missing or appear twice | Separate the result recipient, the retained cleanup outcome and the reporter. Explicit withdrawal transfers a pending failure notification. |
| Issuer and receiver can both own an offer | Move the idle handle and install a revocation link atomically. Only the receiver can close the transferred handle. End the link at that segment's EOF. |
| One worker per step loses sequential context | Supervise each independently stoppable pull or loop. Run its reads and steps inline on that worker. A different scope can still interrupt the whole traversal. |

Three distinctions matter in review. Reaching EOF must discharge the
parent link as well as closing the input. Interrupting an offered input
must reach the worker using that input. Receiving a completion receipt
must not give the issuer a second right to report a failure.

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
| Execution | [Task](../modules/effect/src/main/scala/spoonbill/effect/scoped/TaskMachine.scala) per native invocation | Worker entry, interruption request, caller settlement and worker exit. |
| Physical I/O | Source or sink adapter | Handle, physical activity and evidence that work has stopped touching the handle. |
| Ordering | [Merge](../modules/effect/src/main/scala/spoonbill/effect/StreamMergeMachine.scala) | Slot assignment, rotation and whether refilling is over. |
| Ordering | Concatenation | Deferred expressions and the next input to open. |
| Decoding | Decoder session | Parser state, pushback and remainder across frames. |
| Distribution | [Queue](../modules/effect/src/main/scala/spoonbill/effect/QueueMachine.scala) | Buffered items, capacity, producer waiters and admission. |
| Distribution | [Queue reader registration](../modules/effect/src/main/scala/spoonbill/effect/scoped/QueueReadMachine.scala) | Exclusive reader attachment and removable waiter. |
| Distribution | [Router](../modules/effect/src/main/scala/spoonbill/effect/StreamRoutingMachine.scala) | Shared read credit, lane membership and delivery order. |
| Live input handoff | Dedicated issuer scope | Its idle live member is the offer. [OfferMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/OfferMachine.scala) composes the move and the receiving reservation without its own spent flag. |
| Result delivery | [DeliveryMachine](../modules/effect/src/main/scala/spoonbill/effect/scoped/DeliveryMachine.scala) per outward failure | Whether the caller has accepted the result or withdrawn, and whether a report is owed. |
| Browser | [Page provider](adr/0008-domain-context-map.md) | Current view, ownership epoch and output authority. |
| Browser | Frontend | Descriptor lookup, offer policy and links to active transfers. |
| HTTP | Exchange | Request consumption, response handoff and retention of a pool loan. |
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

## Public model

[StreamApi.scala](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamApi.scala) defines the
internal API. [StreamApiSpec](../modules/effect/src/test/scala/spoonbill/effect/scoped/StreamApiSpec.scala)
checks the boundary from an application's perspective.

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

### Live input and output

A copy can claim a live input before opening a destination.

```scala
def copy[F[_], A](scope: Scope[F], source: OneShot[F, A], sink: Resource[F, A => F[Unit]]): F[Unit] =
  scope.scoped { child =>
    child.effect.flatMap(child.open(source.stream)) { input =>
      child.useResource(sink)(write => input.foreach(write))
    }
  }
```

An offer is a dedicated child with one live member. Closing that child
withdraws an unused input. For an authorized claim, reserve a distinct
fresh segment in the receiving tree. Move the idle handle, remove the
issuer's right to release it, register the receiver's responsibility
and install a revocation link in one commit. Refusal changes neither
owner. A transferred handle has already been acquired. No factory runs
again. Issuer and receiver must share a runtime.

The issuer can stop the traversal while the segment is live. It waits
for a disposal receipt only. The receiver owns the result and all
diagnostics. The segment closes and unlinks on its own EOF. For
`offer.stream ++ other`, the issuer can then end without canceling
`other`. A page's separate policy may still govern a whole download.

A second copy fails before opening its destination. In
`left ++ source.stream`, an offer can be claimed only when reached.
Previously emitted bytes cannot be recalled.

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
pinning the source whose EOF it awaits. A sink stays protected through
its own callback. On success commit `End(sink)` and the last use's
`Exited` together. Wait for `Retired(sink)` within the bracket. Independent
peers may release in either order.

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
| Queue and cursor | Attach one reader. Check its admission under the queue lock immediately before taking a value. Stop before that check preserves the item. A committed take may outlive the caller's observation. |
| Parent and child | Register the child's stop link with the parent ticket and propagate stop before any release waits. Only the child's final outcome can discharge the link. |
| Stop and notification | Consume `Stopped` before publishing `Notify`. Detach waiters for reads, openings and retiring brackets. Each gets the winning error or cancellation so its caller can unwind. |

The command set specifies obligations. Iteration order has no semantics.
Never wait on a sibling while dispatching stop signals. A winning stop
at the root must be visible to descendant admission before it returns.

A queue has a dedicated `Stream.Dequeue` node. Its lock precedes the
scope admission check. A scope sends withdrawal outside its own monitor.
An arbitrary `Input.read()` cannot restore an item already consumed upstream.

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
| `use`, `scoped`, `fold`, `foreach`, early consumer return | Yes | Own run, including failed consumption, callbacks, children and sinks. |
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

A result has one recipient. `Publish` makes an outward failure available.
`Accept` means the runtime has committed the return to its caller.
`Withdraw` before acceptance transfers notification to the reporter.
Publish and withdrawal may arrive in either order. The receiver alone
owns reporting of an offered input's failure. A parent's shutdown can
retain a child's otherwise hidden cleanup error, never a second claim
on the child's primary result.

This contract ends at the runtime's acceptance of a lifted error.
A later native interruption can suppress propagation to the enclosing
caller. The [native diagnostic](stream-ownership-experiments.md#measured-cost-and-retention)
observed this race. End-to-end error delivery remains a release concern.
No library can tell whether application code ever observes a dropped
Future. An intentionally detached operation must have an explicit
observer. A transport owns observation of a child result and its
cleanup receipt.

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
The current adapters are internal to the Future, Cats Effect 3,
ZIO 1 and ZIO 2 modules.

The backend implements three operations in [StreamApi.scala](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamApi.scala).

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

An expected cancellation after an answer must not turn a successful
read into scope cancellation. A caller stop also requests scope stop.
An outer native finalizer alone cannot certify physical worker exit.
See the [existing effect contract](../modules/effect/src/main/scala/spoonbill/effect/Effect.scala)
and [handoff experiments](../misc/effect-handoff-probes/README.md).

**Context boundary.** A new worker inherits its caller's context.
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
| [Queue](../modules/effect/src/main/scala/spoonbill/effect/scoped/StreamQueue.scala) | Reject a second reader. Withdrawal detaches it. `queue.stop()` drains accepted values before EOF. Owner cancellation discards values, wakes producers and fails reads with `StreamCanceled`. |
| [Hub](../modules/effect/src/main/scala/spoonbill/effect/Hub.scala) | Register lanes on opening. The first demand starts upstream reads. Open all required subscriptions before the first pull. Detaching the last lane leaves the producer's owner in control. |
| [FileIO reads](../modules/effect/src/main/scala/spoonbill/effect/io/FileIO.scala), `unfoldResource` | Defer allocation. A path can open again. An existing input is one-shot. Blocking operations run on the blocking executor. |
| `FileIO.write` | A scoped sink owns one destination. Register before writing, stop new writes and close after the active write exits. Release the input even if opening the sink fails. |
| `handleConsumed` | The exchange owns a single replayable result for consumption. Distinguish natural end, handler failure and withdrawal. |
| Uploads and request bodies | A live offer belongs to the exchange until claimed. A failing consumer must settle the request and stop or drain the body according to transport policy. Retain the exchange through transmission of an echoed body. |
| fs2, ZIO, Akka and Pekko bridges | Bind each materialization to a traversal. Cover abandonment before the first pull, early completion, failure and interruption. Never assume that registering a finalizer on first read covers an unstarted body. |

### Downloads

Keep three independent decisions visible at the route.

1. **May the page send this output?** Preserve the original view's
   admission check at the request and for each frozen chunk. This also
   applies to managed pages without sign-in. A replacement owner cannot
   authorize an old view. Guarded sessions currently refuse these
   [legacy HTTP routes](../modules/spoonbill/src/main/scala/spoonbill/server/internal/SpoonbillServiceImpl.scala).
2. **May this request take the input?** HEAD reads metadata only. Only
   an authorized GET can claim. For a one-shot offer, one GET wins and
   subsequent GETs receive 404. Keep a link to the transfer until it ends.
   An unsuccessful second request cannot read a suffix of the first.
   Do not hide a mutable claim flag in a copyable metadata record.
3. **Who ends the transfer?** The transfer scope owns its body. A
   disconnect, source failure or conversion error stops that transfer.
   The page owns the child lifetime. The HTTP exchange handles its
   result. Preserve the cause and keep the page and sibling downloads
   usable.
   Loss of output authority fences the page. Retirement withdraws unused
   offers and stops linked transfers. Withdrawing a pending read must
   abort an incomplete response, including an unsized one.

Offer retries only through an explicit factory for a fresh complete
representation per authorized GET. Specify a stable version and length
or declare that the content is regenerated. Bound the offer lifetime and
concurrent attempts. Reopening a path alone cannot promise identical
bytes. A transfer surviving its page would need an independently owned
export with its own authority and lifetime. Keep that separate.

## How to review and run the model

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

1. **This change** introduces the private stream core, adapters and
   regression tests. Run the broader workload and diagnostic checks
   before exposing an application API.
2. Migrate sinks, uploads and downloads. Wrap an incoming legacy body as
   a scoped one-shot offer and expose an outgoing plan to legacy
   transports through a single linked cursor. Check exact bytes, page
   state, disconnect and cleanup on all four servers.
3. Migrate partitioning, batches, decoders, HTTP and native bridges.
   Replace the temporary hub bridge, remove the migration adapters and
   change the API, contract tests and affected ADRs together. Verify the
   backend matrix before shipping the next major version.
