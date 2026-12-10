package spoonbill.state

import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}
import scala.annotation.tailrec
import scala.concurrent.ExecutionContext
import spoonbill.effect.Effect
import RepositoryDeletionMachine.{Command, Deletion, Event, State, Turn}

/**
 * The deletions that one storage over a repository has started, and the calls
 * that wait or run. [[RepositoryDeletionMachine]] holds the rules.
 */
private[state] final class RepositoryDeletions[F[_]: Effect] {

  // True: the call goes on. False: it arrives again. An error: it is given up.
  private type Call = Effect.Promise[Boolean]

  private val state = new AtomicReference(State[Call]())
  // Numbers the calls as they come.
  private val places = new AtomicLong()

  /** Takes the event, unless it has become void. */
  @tailrec private def transition(event: Event[Call], void: () => Boolean): Command[Call] = {
    val before = state.get()
    // Asked after the state is read: see `over` in `afterwards`.
    if (void()) Command.Nothing
    else {
      val (next, command) = RepositoryDeletionMachine.step(before, event)
      if (state.compareAndSet(before, next)) command else transition(event, void)
    }
  }

  private def step(event: Event[Call], void: () => Boolean = () => false): Unit = transition(event, void) match {
    case Command.Nothing            => ()
    case Command.GoOn(call)         => tell(call, Right(true))
    case Command.ArriveAgain(calls) => calls.foreach(tell(_, Right(false)))
    case Command.GiveUp(call) =>
      tell(call, Left(new RejectedExecutionException("Too many calls wait for a deletion of one state in the repository")))
  }

  /**
   * Lets a call go on, or fail. With `Future` all that follows it can run right
   * here, and throw a fatal error. That is printed, as an execution context does
   * it: whoever runs this, or waits behind this call, is another request.
   */
  private def tell(call: Call, answer: Either[Throwable, Boolean]): Unit =
    try call(answer)
    catch { case error: Throwable => ExecutionContext.defaultReporter(error) }

  /**
   * Starts a deletion, and reports its error. It runs until it ends, with or
   * without an error, or until it throws here before it is an effect. The calls
   * that wait for it do not wait for `onError`, which can itself make such a
   * call.
   */
  def start(key: String, onError: Throwable => Unit)(deletion: => F[Unit]): Unit = {
    val started = new Deletion
    def end(): Unit = step(Event.Ended(key, started))
    step(Event.Started(key, started))
    try
      Effect[F].runAsync(deletion) { result =>
        try end()
        finally result.left.foreach(onError)
      }
    catch { case error: Throwable => end(); throw error }
  }

  /**
   * Runs `operation` when no deletion of `key` runs: at once, or once those
   * that run have ended. An operation that throws is one that fails. When
   * [[RepositoryDeletionMachine.MaxWaiting]] newer calls wait, this call fails
   * and the operation does not run.
   *
   * @param writes
   *   whether the operation stores a state
   */
  def afterwards[A](key: String, writes: Boolean = false)(operation: Turn => F[A]): F[A] = Effect[F].delayAsync {
    val turn = Turn(key, places.incrementAndGet(), writes)
    // Set once nobody waits for the call any more. On Cats Effect 2, Monix and
    // ZIO 1 a cancel can come before the call has arrived, and it must not
    // arrive after that. The end sets `over` and then replaces the state. So an
    // arrival that has not seen `over` is there before that end, which takes it
    // out again, or it does not find the state that it has read.
    val over = new AtomicBoolean()
    def arrive(): F[A] =
      Effect[F].flatMap(Effect[F].promise[Boolean](call => step(Event.Arrived(turn, call), () => over.get()))) { goesOn =>
        if (goesOn) Effect[F].delayAsync(operation(turn)) else arrive()
      }
    Effect[F].guarantee(arrive())(Effect[F].delay { over.set(true); step(Event.Finished(turn)) })
  }

  /**
   * Whether no deletion has disturbed an operation. To be asked while it runs.
   * If one has, what the operation has loaded or stored may be gone.
   */
  def undisturbed(turn: Turn): Boolean = RepositoryDeletionMachine.undisturbed(state.get(), turn)
}
