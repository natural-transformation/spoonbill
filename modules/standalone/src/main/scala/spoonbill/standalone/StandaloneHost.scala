package spoonbill.standalone

import java.util.concurrent.CancellationException
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.control.NonFatal
import spoonbill.effect.{Effect, Reporter, StateCell}
import spoonbill.effect.syntax.*
import spoonbill.server.ManagedSpoonbillService

/** One application run. Release the shutdown hook, listener and page service
  * in reverse order. A hook racing the accept loop must wait for the same
  * release before either side starts waiting for graceful connection drain.
  */
private[standalone] final class StandaloneHost[F[_]](reporter: Reporter)(using F: Effect[F]) {
  private type Release = () => F[Unit]
  private val releases = new StateCell[Option[List[Release]]](Some(Nil))
  private val stopped  = Promise[Unit]()

  private def await(signal: Future[Unit]): F[Unit] =
    F.promise[Unit](resume => signal.onComplete(result => resume(result.toEither))(ExecutionContext.parasitic))

  private def untilStopped(handle: ManagedSpoonbillService[F], task: Future[Unit]): F[Unit] =
    await(Future.firstCompletedOf(List(task, handle.termination))(ExecutionContext.parasitic))

  // Acquire only the handle under the mask. Waiting for remote registration
  // must remain cancelable, with the release already on the stack.
  def open(openPages: => Option[ManagedSpoonbillService[F]]): F[Option[ManagedSpoonbillService[F]]] =
    acquire(F.delay(openPages)) { pages =>
      pages.fold(F.unit) { handle =>
        // The remote service reports retirement failures. Preserve any
        // startup failure and replay termination after a normal listener drain.
        F.delay(handle.close()) *> await(handle.termination).recover { case NonFatal(_) => () }
      }
    }.flatMap { pages =>
      pages.fold(F.unit)(handle => untilStopped(handle, handle.started) *> checkReady(handle)).as(pages)
    }

  private def checkReady(handle: ManagedSpoonbillService[F]): F[Unit] = F.delayAsync {
    if (handle.termination.isCompleted)
      await(handle.termination) *> F.fail(new IllegalStateException("Page service stopped during startup"))
    else if (!handle.isReady) F.fail(new IllegalStateException("Page service is not ready"))
    else F.unit
  }

  // The hook can also win just after its installer returns. A stop that
  // already claimed the release stack is a normal shutdown.
  def announce(pages: Option[ManagedSpoonbillService[F]])(message: => Unit): F[Unit] =
    pages.fold(F.unit)(checkReady).recover { case NonFatal(_) if releases.get.isEmpty => () } *>
      F.delay { if (releases.get.isDefined) message }

  // Closing a listener still leaves existing HTTP connections able to
  // send another request. A local lease replacement alone is temporary.
  def accepting(handle: ManagedSpoonbillService[F]): Boolean =
    releases.get.isDefined && !handle.termination.isCompleted

  def serve(pages: Option[ManagedSpoonbillService[F]], listener: => F[Unit], drain: => F[Unit]): F[Unit] = {
    // Either end wakes the host. Stop both before waiting for long-lived
    // clients. The listener and page service retain their original outcomes.
    val wake = pages.fold(listener)(handle => untilStopped(handle, F.toFuture(listener)))
    wake.map(_ => Option.empty[Throwable]).recover { case NonFatal(error) => Some(error) }.flatMap { failure =>
      stop() *> (failure match {
        case None => drain *> pages.fold(F.unit)(handle => await(handle.termination))
        case Some(cause) =>
          // A connection can fail while draining after lease loss. Preserve
          // the failure that initiated shutdown even when both fail.
          F.delayAsync(drain).recover { case NonFatal(error) =>
            if (error ne cause) cause.addSuppressed(error)
          } *> F.fail(cause)
      })
    }
  }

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
        case None => await(stopped.future)
      }
    }
  }
}
