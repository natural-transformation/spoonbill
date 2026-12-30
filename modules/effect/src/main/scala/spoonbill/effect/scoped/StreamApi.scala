package spoonbill.effect.scoped

import java.nio.file.Path
import java.util.concurrent.CancellationException
import spoonbill.effect.Effect

/** Number of simultaneous child slots. */
private[spoonbill] opaque type Width = Int
private[spoonbill] object Width {
  val one: Width = 1
  def from(n: Int): Option[Width] = Option.when(n > 0)(n)
  extension (width: Width) def value: Int = width
}

/** Number of queued values, per receiver for a hub. */
private[spoonbill] opaque type Capacity = Int
private[spoonbill] object Capacity {
  def from(n: Int): Option[Capacity] = Option.when(n > 0)(n)
  extension (capacity: Capacity) def value: Int = capacity
}

/** An explicit stop observed through the error channel. Native interruption
  * remains native. Only natural EOF returns None.
  */
private[spoonbill] final class StreamCanceled extends CancellationException("Stream traversal stopped")

/** A description has no read position. Opening a description can fail,
  * including when another traversal already claimed a one-shot offer.
  */
private[spoonbill] sealed trait Stream[F[_], A] {
  final def map[B](f: A => B): Stream[F, B] = Stream.Transform(this, f)
  final def evalMap[B](f: A => F[B]): Stream[F, B] = Stream.Evaluate(this, f)
  final def evalMapScoped[B](f: (Scope[F], A) => F[B]): Stream[F, B] = Stream.EvaluateScoped(this, f)
  final def ++(later: => Stream[F, A]): Stream[F, A] = Stream.Append(this, () => later)
  final def interleaveMap[B](width: Width)(child: A => Stream[F, B]): Stream[F, B] =
    Stream.Interleave(this, width, child)
  final def flatMap[B](child: A => Stream[F, B]): Stream[F, B] =
    interleaveMap(Width.one)(child)

  /** These operations start roots. Within an existing scope use scope.use. */
  final def use[R](consume: Cursor[F, A] => F[R])(using run: StreamRuntime[F]): F[R] =
    run.scoped(_.use(this)(consume))
  final def fold[R](initial: R)(step: (R, A) => R)(using StreamRuntime[F]): F[R] =
    use(_.fold(initial)(step))
  final def foreach(consume: A => F[Unit])(using StreamRuntime[F]): F[Unit] =
    use(_.foreach(consume))
}

private[spoonbill] object Stream {
  final case class Values[F[_], A](values: Vector[A]) extends Stream[F, A]
  final case class Lines[F[_]](path: Path) extends Stream[F, String]
  final case class Source[F[_], A](input: Resource[F, Input[F, A]]) extends Stream[F, A]
  final case class Claim[F[_], A](offer: OneShot[F, A]) extends Stream[F, A]
  final case class Dequeue[F[_], A](queue: Queue[F, A]) extends Stream[F, A]
  final case class Subscription[F[_], A](producer: Hub[F, A]) extends Stream[F, A]
  final case class Transform[F[_], A, B](input: Stream[F, A], f: A => B) extends Stream[F, B]
  final case class Evaluate[F[_], A, B](input: Stream[F, A], f: A => F[B]) extends Stream[F, B]
  final case class EvaluateScoped[F[_], A, B](input: Stream[F, A], f: (Scope[F], A) => F[B]) extends Stream[F, B]
  final case class Append[F[_], A](first: Stream[F, A], later: () => Stream[F, A]) extends Stream[F, A]
  final case class Interleave[F[_], A, B](input: Stream[F, A], width: Width, child: A => Stream[F, B])
      extends Stream[F, B]
  final case class Using[F[_], R, A](resource: Resource[F, R], plan: R => Stream[F, A]) extends Stream[F, A]

  /** The enclosed traversal drains before the enclosing resource closes. */
  def using[F[_], R, A](resource: Resource[F, R])(plan: R => Stream[F, A]): Stream[F, A] =
    Using(resource, plan)

  def resource[F[_], A](open: Opening[F, Input[F, A]] => F[Unit]): Stream[F, A] =
    Source(Resource(open, _.interrupt(), _.close()))
}

/** A read settles only when its work has left the resource. Interrupt
  * withdraws a waiter or signals a running read. Close confirms release.
  */
private[spoonbill] trait Input[F[_], A] {
  def read(): F[Option[A]]
  def interrupt(): F[Unit]
  def close(): F[Unit]
}

/** Register a stop signal before waiting. A successful acquire puts the
  * handle in the reservation's provisional custody. The interpreter can
  * publish it only after open succeeds with exactly one such handoff.
  */
private[spoonbill] sealed trait Opening[F[_], A] {
  def onStop(signal: => F[Unit]): F[Unit]
  def acquire(create: => F[A])(rollback: A => F[Unit]): F[Unit]
}

/** Before handoff, partial construction belongs to the producer. After
  * handoff the scope owes release, even if open then fails or is stopped.
  */
private[spoonbill] final case class Resource[F[_], A](
  open: Opening[F, A] => F[Unit],
  interrupt: A => F[Unit],
  close: A => F[Unit]
)

/** A destination finishes once on whole-plan EOF, including empty input.
  * A stop may interrupt either operation. Resource.close only disposes
  * of the handle and must never wait for the peer to finish the protocol.
  * A sink that commits output must record that fact itself. A subsequent
  * close failure can fail the transfer after the output is durable.
  */
private[spoonbill] trait Sink[F[_], A] {
  def write(value: A): F[Unit]
  def finish(): F[Unit]
}

/** A read capability within one scope. It has no release authority. */
private[spoonbill] sealed trait Cursor[F[_], A] {
  /** Cancellation can lose a value already taken from the source. When
    * polling with a deadline, keep the same pull alive across waits.
    * Cancel only the wait. This applies to a surrounding use as well.
    */
  def pull(): F[Option[A]]
  def fold[R](initial: R)(step: (R, A) => R): F[R]
  def foreach(consume: A => F[Unit]): F[Unit]
}

/** Each open, offer, scoped, use or useResource has an isolated lifetime. The parent
  * can stop it and waits for its exit. Its result goes to the caller.
  */
private[spoonbill] sealed trait Scope[F[_]] {
  val runtime: StreamRuntime[F]
  final def effect: Effect[F] = runtime.effect
  def scoped[R](consume: Scope[F] => F[R]): F[R]
  def use[A, R](stream: Stream[F, A])(consume: Cursor[F, A] => F[R]): F[R]
  def useResource[A, R](resource: Resource[F, A])(consume: A => F[R]): F[R]
  /** The parent owns a successful opening even if cancellation hides its
    * cursor from the caller. For bounded work put the deadline around use.
    * For repeatable waits on the same pull see Cursor.pull.
    */
  def open[A](stream: Stream[F, A]): F[Cursor[F, A]]
  def offer[A](input: Resource[F, Input[F, A]]): F[OneShot[F, A]]
  /** One linked child opens the source first and owns both ends through release. */
  def transfer[A](source: Stream[F, A], sink: Resource[F, Sink[F, A]]): F[Unit]
  /** Host adapter only. Allocate one receipt per direction before launching work. */
  private[spoonbill] def newReceipt(): TransferReceipt[F]
  def queue[A](capacity: Capacity): F[Queue[F, A]]
  def hub[A](source: Stream[F, A], capacity: Capacity): F[Hub[F, A]]
  def requestStop(): F[Unit]
  /** Wait for release and replay its first cleanup failure. Replaying does
    * not claim delivery. A root reports cleanup hidden by failure or stop
    * even when nobody awaits release.
    */
  def awaitReleased(): F[Unit]
  private[scoped] def activeChildren: Int
}

private[spoonbill] object Scope {
  def scoped[F[_], R](consume: Scope[F] => F[R])(using run: StreamRuntime[F]): F[R] =
    run.scoped(consume)
}

/** A queue take commits with its reader's turn. The owner ends the queue. */
private[spoonbill] sealed trait Queue[F[_], A] {
  def offer(value: A): F[Boolean]
  def stop(): F[Unit]
  final def stream: Stream[F, A] = Stream.Dequeue(this)
}

/** The producer scope owns upstream. Each opening registers its own lane. */
private[spoonbill] sealed trait Hub[F[_], A] {
  final def subscribe: Stream[F, A] = Stream.Subscription(this)
}

/** The offering scope owns the input until a receiving scope claims it.
  * Every description referring to the offer competes for the same claim.
  */
private[spoonbill] sealed trait OneShot[F[_], A] {
  final def stream: Stream[F, A] = Stream.Claim(this)
}

/** A backend reports the worker's actual exit independently of the answer.
  * Rejection means the worker provably never entered.
  */
private[spoonbill] enum TaskExit {
  case Completed, Canceled
  case Failed(error: Throwable)
  case Rejected(error: Throwable)
}

/** The backend supplies native operations for the exact selected effect.
  * It must preserve caller context and support interruption when available.
  */
private[spoonbill] abstract class StreamBackend[F[_]](val effect: Effect[F]) {
  /** Run deferred work while observing a detachable answer. An early answer
    * requests interruption. Report exit once, even on rejection or a defect.
    * A normal exit can precede an answer that depends on resource release.
    */
  def run[A](task: => F[Unit], answer: => F[A])(exited: TaskExit => Unit): F[A]

  /** Run sequentially inside an already supervised consumer. */
  def inline[A](task: => F[Unit], answer: => F[A])(exited: TaskExit => Unit): F[A]

  /** Observe a creation or handoff failure before a pending stop can
    * obscure it. Native cancellation stays with the worker's exit observer.
    * Override when application recovery also handles native interruption.
    */
  def observeFailure[A](task: F[A])(record: Throwable => Unit): F[A] = {
    val f = Effect.bookkeeping(effect)
    f.recoverF(task) { case error =>
      f.delayAsync { record(error); f.fail(error) }
    }
  }

  /** Protect creation through the bounded transfer against an external
    * stop. An independent timeout inside create must still be effective.
    * The interpreter supplies a total callback that accepts late handles.
    */
  def handoff[A](create: => F[A])(commit: A => Unit, rollback: A => F[Unit]): F[Unit]
}

/** Signature of the shared interpreter. These internal bases allow core
  * implementations in other files while keeping live handles sealed.
  */
private[spoonbill] abstract class StreamInterpreter private[scoped] () {
  protected abstract class LiveScope[F[_]] extends Scope[F]
  protected abstract class LiveCursor[F[_], A] extends Cursor[F, A]
  protected abstract class Reservation[F[_], A] extends Opening[F, A]
  protected abstract class LiveOffer[F[_], A] extends OneShot[F, A]
  protected abstract class LiveQueue[F[_], A] extends Queue[F, A]
  protected abstract class LiveHub[F[_], A] extends Hub[F, A]

  private[scoped] def scoped[F[_], R](runtime: StreamRuntime[F])(consume: Scope[F] => F[R]): F[R]
  final def bind[F[_]](backend: StreamBackend[F]): StreamRuntime[F] = new StreamRuntime(backend, this)
}

/** The only execution evidence required at a call site. */
private[spoonbill] final class StreamRuntime[F[_]] private[scoped] (val backend: StreamBackend[F], core: StreamInterpreter) {
  val effect: Effect[F] = backend.effect
  def scoped[R](consume: Scope[F] => F[R]): F[R] = core.scoped(this)(consume)
}

private[spoonbill] object StreamRuntime {
  def bind[F[_]](backend: StreamBackend[F], report: Throwable => Unit = scala.concurrent.ExecutionContext.defaultReporter): StreamRuntime[F] =
    new StreamEngine(report).bind(backend)

  def future(effect: Effect[scala.concurrent.Future], report: Throwable => Unit = scala.concurrent.ExecutionContext.defaultReporter): StreamRuntime[scala.concurrent.Future] =
    bind(new FutureStreamBackend(effect), report)
}

private[spoonbill] final class Files[F[_]] {
  def lines(path: Path): Stream[F, String] = Stream.Lines(path)
}

private[spoonbill] object Example {
  def count[F[_]: StreamRuntime](files: Files[F], paths: Stream[F, Path]): F[Long] =
    paths.flatMap(files.lines).fold(0L)((n, _) => n + 1)

  def report[F[_], Session, Row](
    session: Resource[F, Session],
    rows: Session => Stream[F, Row],
    details: (Session, Row) => Stream[F, String]
  ): Stream[F, String] =
    Stream.using(session)(db => rows(db).flatMap(row => details(db, row)))

  def copy[F[_], A](scope: Scope[F], source: OneShot[F, A], sink: Resource[F, Sink[F, A]]): F[Unit] =
    scope.transfer(source.stream, sink)
}
