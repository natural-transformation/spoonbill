package spoonbill.server.internal.services

import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.{Failure, Success, Try}
import scala.util.control.NonFatal
import spoonbill.effect.{DrainGateMachine, StateCell}
import spoonbill.server.{ManagedHttpRoutes, ManagedSpoonbillService, SpoonbillService}
import spoonbill.state.ownership.InMemoryLease

/** A host owns the page service. Any number of listeners can borrow its routes. */
private[spoonbill] final class ManagedHttpService[+A] private (
  val routes: A,
  pages: ManagedSpoonbillService[?],
  val started: Future[Unit],
  val termination: Future[Unit],
  sockets: ManagedHttpService.Sockets
) extends AutoCloseable {
  def isReady: Boolean = sockets.accepting

  termination.onComplete(_ => sockets.close())(ExecutionContext.parasitic)

  def close(): Unit = {
    sockets.close()
    pages.close()
  }

  /** For the simple apps, one actor system owns one service and listener.
    * Install shutdown before binding. The actor dispatcher may already be
    * unavailable when a failed or late bind completes.
    */
  def bind[B](install: ManagedHttpService.Shutdown => Unit)(
    listen: A => Future[B]
  )(terminate: B => Future[Unit]): Future[B] = {
    given ExecutionContext = ExecutionContext.parasitic
    val binding = Promise[B]()
    val pending = new AtomicBoolean(true)
    val drained = Promise[Unit]()

    // Claim a pending startup before closing pages. Even a reentrant bind
    // completion from a cleanup callback must dispose of its listener.
    val shutdown = new ManagedHttpService.Shutdown(termination, drained.future)({ failure =>
      val starting = pending.getAndSet(false)
      val retired = Try(close()).fold(Future.failed, _ => termination)
      if (starting) {
        // A readiness check can discover an expired lease before the
        // terminal error arrives. Keep an actual bind or startup failure
        // primary, otherwise use the terminal error when available.
        retired.transform { result =>
          val error = failure.orElse(result.failed.toOption)
            .getOrElse(new IllegalStateException("HTTP host stopped during startup"))
          result.failed.foreach(other => if (other ne error) error.addSuppressed(other))
          binding.failure(error)
          // A failed startup has already reported its failure to the
          // caller. Leave no failed task behind on a shared actor system.
          Success(())
        }
      } else {
        binding.future.flatMap(terminate).transformWith { drain =>
          sockets.drained.flatMap { _ =>
            drained.complete(drain)
            retired.transform {
              case Success(_) => drain
              case failed @ Failure(error) =>
                drain.failed.foreach(other => if (other ne error) error.addSuppressed(other))
                failed
            }
          }
        }
      }
    })

    // Registration is historical. Check authority both before opening a
    // port and after the asynchronous bind, even on a successful grant.
    def ready(): Boolean = pending.get() && (Try(isReady) match {
      case Success(true)  => true
      case Success(false) => shutdown(); false
      case Failure(error) => shutdown.failed(error); false
    })

    try {
      install(shutdown)
      termination.onComplete {
        case Failure(error) => shutdown.failed(error)
        case Success(_)     => shutdown()
      }
      started.onComplete {
        case Failure(error) => shutdown.failed(error)
        case Success(_) if ready() =>
          Try(listen(routes)).fold(Future.failed, identity).onComplete {
            case Failure(error) => shutdown.failed(error)
            case Success(listener) =>
              if (ready() && pending.getAndSet(false)) binding.success(listener)
              else terminate(listener).failed.foreach(ExecutionContext.parasitic.reportFailure)
          }
        case _ => ()
      }
    } catch { case NonFatal(error) => shutdown.failed(error) }
    binding.future
  }
}

private[spoonbill] object ManagedHttpService {
  def apply[F[_], A](pages: ManagedSpoonbillService[F])(build: (SpoonbillService[F], Sockets) => A): ManagedHttpRoutes[A] =
    try {
      // Wrappers can compute a new future on every call. Read each signal
      // once, but check current lease authority on every admission.
      val started = pages.started
      val termination = pages.termination
      val sockets = new Sockets(() => started.value.exists(_.isSuccess) && !termination.isCompleted && pages.isReady)
      new ManagedHttpRoutes(new ManagedHttpService(build(pages.service, sockets), pages, started, termination, sockets))
    } catch {
      case error: Throwable =>
        InMemoryLease.cleanupAfter(error)(pages.close())
        throw error
    }

  // Listener termination can complete while upgraded connections are still
  // materialized. Keep only a count and wait inside the actor shutdown phase.
  final class Sockets(ready: () => Boolean = () => true) {
    private val gate = new StateCell(DrainGateMachine.initial)
    private val done = Promise[Unit]()

    def accepting: Boolean = DrainGateMachine.phase(gate.get) == DrainGateMachine.Phase.Open && ready()

    // Reserve before transferring setup ownership. A failed transfer has
    // no live stream whose completion could return the reservation.
    def attach(terminated: Future[?])(transfer: => Unit): Boolean = {
      val admitted = accepting && gate.modify { before =>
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
  final class Shutdown private[ManagedHttpService] (termination: Future[Unit], drained: Future[Unit])(
    stop: Option[Throwable] => Future[Unit]
  ) extends (() => Future[Unit]) {
    private val action  = new AtomicReference(Option(stop))
    private val stopped = Promise[Unit]()

    def apply(): Future[Unit] = finish(None)
    def failed(error: Throwable): Unit = { finish(Some(error)); () }

    // An earlier page loss has already stopped this application. Replaying
    // it can abort an unrelated actor system shutdown with phase recovery
    // disabled. Still wait for the full drain and propagate its own error.
    def unbind(): Future[Unit] = {
      val prior = termination.value.flatMap(_.failed.toOption)
      apply().recoverWith {
        case error if prior.exists(_ eq error) => drained
      }(ExecutionContext.parasitic)
    }

    private def finish(failure: Option[Throwable]): Future[Unit] = {
      action.getAndSet(None).foreach { run =>
        stopped.completeWith(try run(failure) catch { case NonFatal(error) => Future.failed(error) })
      }
      stopped.future
    }
  }
}
