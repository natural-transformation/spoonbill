package spoonbill.state.ownership

import java.util.UUID
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.util.Try
import scala.util.control.NonFatal
import spoonbill.core.security.ViewKey
import spoonbill.effect.{Effect, Reporter}
import spoonbill.state.StateSerializer
import StorageProtocol.*

private[spoonbill] object InMemoryPageStore {
  /**
   * Own one fixed-delay task, even across a loss of storage authority.
   * Initial registration fails back to the caller. Only an established
   * service retries, always with its original identity.
   */
  def open[F[_]: Effect](
    store: InMemoryStateRepository,
    settings: InMemoryLease.Settings,
    timer: InMemoryLease.Timer,
    instance: InstanceId = InstanceId(UUID.randomUUID()),
    reporter: Reporter,
    shutdownExecutor: ExecutionContext = ExecutionContext.global
  ): Either[Rejection, InMemoryPageStore[F]] = {
    require(timer != null, "A page store needs a maintenance timer")
    require(shutdownExecutor != null, "A page store needs a shutdown executor")
    InMemoryLease.validateRegistration(store, settings, instance, reporter)
    val service = new InMemoryPageStore[F](store, settings, timer, instance, reporter, shutdownExecutor)
    service.start()
  }
}

/** Service lifetime for the local store. A request never drives registration. */
private[spoonbill] final class InMemoryPageStore[F[_]] private (
  store: InMemoryStateRepository,
  settings: InMemoryLease.Settings,
  timer: InMemoryLease.Timer,
  instance: InstanceId,
  reporter: Reporter,
  shutdownExecutor: ExecutionContext
)(using F: Effect[F]) extends GuardedPageStore[F] {
  def remote: Boolean = false
  type View = InMemoryLease[F]#View

  // Before startup and after shutdown even an already dispatched tick is inert.
  // During replacement the old, terminal lease continues to refuse all work.
  private val current = new AtomicReference(Option.empty[InMemoryLease[F]])
  private val ticking = new AtomicBoolean()
  private var retry   = LeaseRetryMachine.ready

  private val unschedule = timer.every(settings.period)(() => tick())

  private def register() = InMemoryLease.register[F](store, settings, instance, reporter)

  private def start(): Either[Rejection, InMemoryPageStore[F]] = {
    val result = try register()
    catch {
      case error: Throwable =>
        InMemoryLease.cleanupAfter(error)(unschedule())
        throw error
    }
    result match {
      case Left(reason) =>
        unschedule()
        Left(reason)
      case Right(lease) =>
        current.set(Some(lease))
        Right(this)
    }
  }

  private def report(send: => Unit): Unit =
    try send
    catch { case NonFatal(_) => () }

  // The fixed-delay executor serializes ticks. Also exclude reentrant or
  // overlapping callbacks from a host timer. Never hold a lock across registration.
  private def tick(): Unit =
    if (ticking.compareAndSet(false, true)) {
      try {
        val prior = current.get()
        prior.foreach { lease =>
          LeaseRetryMachine.tick(retry) match {
            case Some(waiting) => retry = waiting
            case None          => if (!lease.maintain() && (current.get() eq prior)) replace(prior)
          }
        }
      } catch {
        case NonFatal(error) => report(reporter.error("Local storage lease replacement failed", error))
      } finally ticking.set(false)
    }

  private def replace(prior: Option[InMemoryLease[F]]): Unit = {
    // Retry after 1, 2, 4, ... periods, capped at one lease lifetime.
    // Charge even an attempt that throws. A success resets the next sequence.
    retry = LeaseRetryMachine.failed(retry, settings.period, store.limits.leaseFor)
    register() match {
      case Left(reason) =>
        if (current.get() eq prior)
          report(reporter.warning(s"Local storage lease replacement refused ($reason). Will retry."))
      case Right(next) =>
        if (current.compareAndSet(prior, Some(next))) retry = LeaseRetryMachine.ready
        else next.close()
    }
  }

  // Track each attach before dispatch, including one that has no claim yet.
  // A replacement epoch must not forget a view from an earlier epoch.
  private val monitor   = new Object
  private var listeners = Set.empty[() => Unit]

  def onShutdown(stop: () => Unit): Boolean = monitor.synchronized {
    if (current.get().isEmpty) false
    else { listeners += stop; true }
  }

  def removeShutdownListener(stop: () => Unit): Unit = monitor.synchronized { listeners -= stop }

  private val stopped = Promise[Unit]()
  def termination: Future[Unit] = stopped.future
  def isReady: Boolean = current.get().exists(_.isReady)
  def isStopped: Boolean = current.get().isEmpty

  def close(): Unit = current.getAndSet(None).foreach { lease =>
    // Only the call that took the lease may report that shutdown finished.
    val result = Try(stop(lease))
    stopped.complete(result)
    result.get
  }

  private def stop(lease: InMemoryLease[F]): Unit = {
    val pending = monitor.synchronized {
      val all = listeners
      listeners = Set.empty
      all
    }
    // Fence every manager and stop renewal before signalling any view.
    // A strict effect may enter a blocking application callback inline.
    try {
      try lease.close()
      finally unschedule()
    } finally pending.foreach { stop =>
      val task: Runnable = () =>
        try stop()
        catch { case NonFatal(error) => report(reporter.error("View shutdown failed", error)) }
      try shutdownExecutor.execute(task)
      catch { case _: java.util.concurrent.RejectedExecutionException => ExecutionContext.global.execute(task) }
    }
  }

  def active: F[Boolean] = F.delay(isReady)

  // Select an epoch on each evaluation. The lease checks it inside the
  // actual storage transaction. No in-flight operation follows a replacement.
  private def use[A](run: InMemoryLease[F] => F[Either[Rejection, A]]): F[Either[Rejection, A]] =
    F.delayAsync {
      current.get() match {
        case Some(lease) => run(lease)
        case None        => F.pure[Either[Rejection, A]](Left(store.metrics.rejected(Rejection.Lost)))
      }
    }

  /**
   * Build from the same immutable state passed for encoding. Buffer the
   * response until Right so no bytes can escape before publication.
   */
  def render[S: StateSerializer, A](key: ViewKey, state: S, freshFor: Millis)(
    build: PageRef => F[A]
  ): F[Either[Rejection, A]] = renderLoaded(key, freshFor)(F.pure(state))((page, _) => build(page))

  /** Reserve before evaluating the application loader and router. */
  def renderLoaded[S: StateSerializer, A](key: ViewKey, freshFor: Millis)(load: => F[S])(
    build: (PageRef, S) => F[A]
  ): F[Either[Rejection, A]] = use(_.renderLoaded(key, freshFor)(load)(build))

  def claim[A](page: PageRef, onCrash: Retention)(run: View => F[A]): F[Either[Rejection, A]] =
    use(_.claim(page, onCrash)(run))

  def attach(page: PageRef, setup: PageStore.Setup[F])(use: PageStore.View[F] => F[Unit]): F[Either[Rejection, Unit]] =
    claim(page, Retention.Discard) { view =>
      if (setup.begin(() => view.release(Retention.Discard))) use(view) else F.unit
    }

  def recover[A](page: PageRef, onCrash: Retention)(run: View => F[A]): F[Either[Rejection, A]] =
    use(_.recover(page, onCrash)(run))

  /** Observe the exact eligible page without acquiring it. A guard opened
    * against this observation cannot follow a replacement epoch.
    */
  def guarded(page: PageRef, retention: Retention): F[Option[GuardedPage[F]]] = F.delay {
    require(page != null && retention != null && retention.valid)
    current.get().flatMap(_.guarded(page, retention))
  }
}
