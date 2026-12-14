package spoonbill.server.internal.services

import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.{Failure, Success, Try}
import scala.util.control.NonFatal
import spoonbill.effect.{DrainGateMachine, StateCell}
import spoonbill.server.SpoonbillService
import spoonbill.state.ownership.InMemoryLease

/** A host owns the page service. Any number of listeners can borrow its routes. */
private[spoonbill] final class ManagedHttpService[+A] private (
  val routes: A,
  pages: AutoCloseable,
  sockets: ManagedHttpService.Sockets
) extends AutoCloseable {
  def close(): Unit = {
    sockets.close()
    pages.close()
  }

  /** For the simple apps, one actor system owns one service and listener.
    * Install shutdown before binding. The actor dispatcher may already be
    * unavailable when a failed or late bind completes.
    */
  def bind[B](install: (() => Future[Unit]) => Unit)(
    listen: A => Future[B]
  )(terminate: B => Future[Unit]): Future[B] = {
    given ExecutionContext = ExecutionContext.parasitic
    val binding = Promise[B]()
    val pending = new AtomicBoolean(true)

    // Claim a pending startup before closing pages. Even a reentrant bind
    // completion from a cleanup callback must dispose of its listener.
    val shutdown = new ManagedHttpService.Shutdown({ failure =>
      if (pending.getAndSet(false)) {
        val error = failure.getOrElse(new IllegalStateException("HTTP host stopped during startup"))
        InMemoryLease.cleanupAfter(error)(close())
        binding.failure(error)
        Future.unit
      } else {
        val retired = Try(close())
        binding.future.flatMap(terminate).transformWith { result =>
          sockets.drained.flatMap(_ => Future.fromTry(result.flatMap(_ => retired)))
        }
      }
    })

    try {
      install(shutdown)
      if (pending.get()) listen(routes).onComplete {
        case Failure(error) => shutdown.failed(error)
        case Success(listener) =>
          if (pending.getAndSet(false)) binding.success(listener)
          else terminate(listener).failed.foreach(ExecutionContext.parasitic.reportFailure)
      }
    } catch { case NonFatal(error) => shutdown.failed(error) }
    binding.future
  }
}

private[spoonbill] object ManagedHttpService {
  def apply[F[_], A](pages: ManagedPageService[F])(build: (SpoonbillService[F], Sockets) => A): ManagedHttpService[A] =
    try {
      val sockets = new Sockets
      new ManagedHttpService(build(pages.service, sockets), pages, sockets)
    } catch {
      case error: Throwable =>
        InMemoryLease.cleanupAfter(error)(pages.close())
        throw error
    }

  // Listener termination can complete while upgraded connections are still
  // materialized. Keep only a count and wait inside the actor shutdown phase.
  final class Sockets {
    private val gate = new StateCell(DrainGateMachine.initial)
    private val done = Promise[Unit]()

    // Reserve before transferring setup ownership. A failed transfer has
    // no live stream whose completion could return the reservation.
    def attach(terminated: Future[?])(transfer: => Unit): Boolean = {
      val admitted = gate.modify { before =>
        val next = DrainGateMachine.entered(before)
        (next, DrainGateMachine.changed(before, next))
      }
      if (admitted) {
        try transfer
        catch {
          case error: Throwable =>
            advance(DrainGateMachine.finished)
            throw error
        }
        terminated.onComplete(_ => advance(DrainGateMachine.finished))(ExecutionContext.parasitic)
      }
      admitted
    }

    private def advance(step: DrainGateMachine.State => DrainGateMachine.State): Unit =
      if (gate.modify { before =>
        val next = step(before)
        (next, DrainGateMachine.drained(next))
      }) { done.trySuccess(()); () }

    def close(): Unit = advance(DrainGateMachine.close)
    private[services] def drained: Future[Unit] = done.future
  }

  // An actor system retains its termination callback until it exits. Detach
  // the application on failed startup, and share one drain between callers.
  private final class Shutdown(stop: Option[Throwable] => Future[Unit]) extends (() => Future[Unit]) {
    private val action  = new AtomicReference(Option(stop))
    private val stopped = Promise[Unit]()

    def apply(): Future[Unit] = finish(None)
    def failed(error: Throwable): Unit = { finish(Some(error)); () }

    private def finish(failure: Option[Throwable]): Future[Unit] = {
      action.getAndSet(None).foreach { run =>
        stopped.completeWith(try run(failure) catch { case NonFatal(error) => Future.failed(error) })
      }
      stopped.future
    }
  }
}
