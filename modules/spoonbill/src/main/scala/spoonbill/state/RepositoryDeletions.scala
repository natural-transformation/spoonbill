package spoonbill.state

import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicReference
import scala.annotation.tailrec
import spoonbill.effect.Effect
import RepositoryDeletionMachine.{Command, Deletion, Event, State}

/**
 * The deletions that one storage over a repository has started, and the calls
 * that wait for them. [[RepositoryDeletionMachine]] holds the rules.
 */
private[state] final class RepositoryDeletions[F[_]: Effect] {

  // True: the call goes on. False: it arrives again. An error: it is given up.
  private type Call = Effect.Promise[Boolean]

  private val state = new AtomicReference(State[Call]())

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
  def afterwards[A](key: String)(operation: => F[A]): F[A] =
    Effect[F].flatMap(Effect[F].promise[Boolean](call => step(Event.Arrived(key, call)))) { goesOn =>
      if (goesOn) Effect[F].delayAsync(operation) else afterwards(key)(operation)
    }
}
