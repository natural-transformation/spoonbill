package spoonbill.state

import java.util.concurrent.atomic.AtomicReference
import scala.annotation.tailrec
import spoonbill.effect.Effect
import RepositoryDeletionMachine.{Deletion, Event, State}

/**
 * The deletions that one storage over a repository has started, and the calls
 * that wait for them. [[RepositoryDeletionMachine]] holds the rules.
 */
private[state] final class RepositoryDeletions[F[_]: Effect] {

  private type Call = Effect.Promise[Unit]

  private val state = new AtomicReference(State[Call]())

  @tailrec private def transition(event: Event[Call]): List[Call] = {
    val before        = state.get()
    val (next, calls) = RepositoryDeletionMachine.step(before, event)
    if (state.compareAndSet(before, next)) calls else transition(event)
  }

  private def step(event: Event[Call]): Unit = transition(event).foreach(_(Right(())))

  /**
   * Starts a deletion, and reports its error. It runs until it ends, with or
   * without an error, or until it throws here before it is an effect.
   */
  def start(key: String, onError: Throwable => Unit)(deletion: => F[Unit]): Unit = {
    val started = new Deletion
    def end(): Unit = step(Event.Ended(key, started))
    step(Event.Started(key, started))
    try
      Effect[F].runAsync(deletion) { result =>
        try result.left.foreach(onError)
        finally end()
      }
    catch { case error: Throwable => end(); throw error }
  }

  /**
   * Runs `operation` when no deletion of `key` runs: at once, or once those
   * that run have ended. An operation that throws is one that fails.
   */
  def afterwards[A](key: String)(operation: => F[A]): F[A] =
    Effect[F].flatMap(Effect[F].promise[Unit](call => step(Event.Arrived(key, call))))(_ => Effect[F].delayAsync(operation))
}
