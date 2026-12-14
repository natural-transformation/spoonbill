package spoonbill.standalone

import java.util.concurrent.CancellationException
import scala.concurrent.{ExecutionContext, Promise}
import scala.util.control.NonFatal
import spoonbill.effect.{Effect, Reporter, StateCell}
import spoonbill.effect.syntax.*

/** One application run. Release the shutdown hook, listener and page service
  * in reverse order. A hook racing the accept loop must wait for the same
  * release before either side starts waiting for graceful connection drain.
  */
private[standalone] final class StandaloneHost[F[_]](reporter: Reporter)(using F: Effect[F]) {
  private type Release = () => F[Unit]
  private val releases = new StateCell[Option[List[Release]]](Some(Nil))
  private val stopped  = Promise[Unit]()

  private def cleanup(action: => F[Unit]): F[Unit] =
    F.delayAsync(action).recover { case NonFatal(error) =>
      try reporter.error("Standalone server cleanup failed", error)
      catch { case NonFatal(_) => () }
    }

  // CE2 and Monix can run the enclosing finalizer while a masked acquire
  // is still in flight. Its result must then release itself, never escape.
  private def register[A](open: => F[A])(release: A => F[Unit]): F[Option[A]] = F.uncancelable {
    F.delayAsync {
      if (releases.get.isEmpty) F.none
      else open.flatMap { value =>
        val close = () => cleanup(release(value))
        val installed = releases.modify {
          case Some(stack) => (Some(close :: stack), true)
          case None        => (None, false)
        }
        if (installed) F.pure(Some(value)) else close() *> F.none
      }
    }
  }

  def acquire[A](open: => F[A])(release: A => F[Unit]): F[A] =
    register(open)(release).flatMap {
      case Some(value) => F.pure(value)
      case None => F.fail(new CancellationException("Standalone host stopped during startup"))
    }

  // The JVM may run the hook before its installer returns. That is a
  // normal shutdown, and the listener still owns the outcome of the drain.
  def installHook(install: => () => Unit): F[Boolean] =
    register(F.delay(install))(remove => F.delay(remove())).map(_.isDefined)

  def stop(): F[Unit] = F.uncancelable {
    F.delayAsync {
      releases.modify(stack => (None, stack)) match {
        case Some(stack) =>
          stack.foldLeft(F.unit)((task, close) => task *> close()) *>
            F.delay { stopped.trySuccess(()); () }
        case None =>
          F.promise[Unit] { resume =>
            stopped.future.onComplete(result => resume(result.toEither))(ExecutionContext.parasitic)
          }
      }
    }
  }
}
