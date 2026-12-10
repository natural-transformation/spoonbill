package spoonbill.state

import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.{AtomicLong, AtomicReference}
import scala.annotation.tailrec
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

  @tailrec private def transition(event: Event[Call]): Command[Call] = {
    val before          = state.get()
    val (next, command) = RepositoryDeletionMachine.step(before, event)
    if (state.compareAndSet(before, next)) command else transition(event)
  }

  private def step(event: Event[Call]): Unit = transition(event) match {
    case Command.Nothing            => ()
    case Command.GoOn(call)         => call(Right(true))
    case Command.ArriveAgain(calls) => calls.foreach(_(Right(false)))
    case Command.GiveUp(call) =>
      call(Left(new RejectedExecutionException("Too many calls wait for a deletion of one state in the repository")))
  }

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
   */
  def afterwards[A](key: String)(operation: Turn => F[A]): F[A] = Effect[F].delayAsync {
    val turn = Turn(key, places.incrementAndGet())
    def arrive(): F[A] =
      Effect[F].flatMap(Effect[F].promise[Boolean](call => step(Event.Arrived(turn, call)))) { goesOn =>
        if (goesOn) Effect[F].delayAsync(operation(turn)) else arrive()
      }
    // Also when the call is cancelled, while it waits or while it runs. On Cats
    // Effect 2, Monix and ZIO 1 a cancel can come just before the call arrives.
    // Its place then stays in the state until a deletion of the key ends. A
    // deletion never waits for a call, so this costs only that place.
    Effect[F].guarantee(arrive())(Effect[F].delay(step(Event.Finished(turn))))
  }

  /**
   * Whether a deletion has started since an operation went on, so that what
   * the operation loads or stores may be gone. To be asked while it runs.
   */
  def overtaken(turn: Turn): Boolean = RepositoryDeletionMachine.overtaken(state.get(), turn)
}
