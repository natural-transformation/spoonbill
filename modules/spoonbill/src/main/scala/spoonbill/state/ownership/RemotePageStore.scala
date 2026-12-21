package spoonbill.state.ownership

import java.util.UUID
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal
import spoonbill.core.security.ViewKey
import spoonbill.effect.{Effect, Reporter}
import spoonbill.state.StateSerializer
import StorageProtocol.*

private[spoonbill] object RemotePageStore {
  /** All six clients must address the same namespace. Reserve connections
    * and workers independently so a stuck application cannot delay renewal
    * or keep the service from resolving a cancelled claim.
    */
  final case class Clients[F[_]](
    control: StateRepository[[A] =>> A],
    renders: RenderRepository,
    cleanup: StateRepository[[A] =>> A],
    acquisitions: StateRepository[[A] =>> A],
    releases: StateRepository[[A] =>> A],
    pages: StateRepository[F]
  ) {
    require(control != null && renders != null && cleanup != null && acquisitions != null && releases != null && pages != null)
    require(control.limits == renders.limits && control.limits == cleanup.limits &&
      control.limits == acquisitions.limits && control.limits == releases.limits && control.limits == pages.limits,
      "Remote page clients must share the same limits")
    private val ids = List(control.storeId, renders.storeId, cleanup.storeId, acquisitions.storeId,
      releases.storeId, pages.storeId)
    require(ids.flatten.distinct.size <= 1, "Remote page clients must share a store id")
    require(control.limits.namespace == Namespace.Unguarded || ids.forall(_.isDefined),
      "Guarded clients must identify their namespace")
  }

  final case class Workers(
    control: ExecutionContext,
    render: ExecutionContext,
    cleanup: ExecutionContext,
    acquire: ExecutionContext,
    release: ExecutionContext
  )

  final case class Settings(lease: RemoteLease.Settings, render: RemoteRender.Settings, ownership: RemoteOwnership.Settings)

  def open[F[_]: Effect, A](
    clients: Clients[F],
    workers: Workers,
    settings: Settings,
    timer: InMemoryLease.Timer,
    reporter: Reporter,
    instance: InstanceId = InstanceId(UUID.randomUUID()),
    nanoTime: () => Long = () => System.nanoTime(),
    guarded: Boolean = false,
    // Keep application notifications off storage workers. Tests can
    // hold this queue between revocation and callback delivery.
    notifications: ExecutionContext = ExecutionContext.global,
    metrics: StorageMetrics = spoonbill.Metrics.storage
  )(build: RemotePageStore[F] => A): A = {
    val limits = clients.control.limits
    require(guarded == (limits.namespace != Namespace.Unguarded), "The guard must match the store namespace")
    require(!guarded || clients.acquisitions.isInstanceOf[GuardedRepository],
      "Guarded acquisition requires a source observation")
    // A renewal already queued at the start of the window can be
    // admitted alongside one per period. Divide first to avoid overflow.
    val window = limits.commitWithin.value + limits.retryFor.value
    val perInstance = (window - 1) / settings.lease.period.value + 2
    require(limits.protectedReceipts && limits.renewals / limits.instances >= perInstance,
      "Reserve renewal receipts for every instance, including one queued renewal per instance")
    require(limits.releases / 2 >= settings.ownership.maxViews,
      "Reserve two release receipts per view up to this host's maxViews")
    RemoteLease.install(clients.control, settings.lease, timer, workers.control, instance, nanoTime, metrics) { lease =>
      val renders = new RemoteRender[F](lease, clients.renders, clients.cleanup, workers.render, workers.cleanup,
        settings.render, reporter)
      val owners = new RemoteOwnership[F](lease, clients.pages, clients.acquisitions, clients.releases,
        workers.acquire, workers.release, settings.ownership, notifications)
      build(new RemotePageStore(lease, renders, owners, reporter, notifications))
    }
  }
}

/** One terminal epoch. A replacement gets a new service and registry. */
private[spoonbill] final class RemotePageStore[F[_]] private (
  lease: RemoteLease,
  renders: RemoteRender[F],
  owners: RemoteOwnership[F],
  reporter: Reporter,
  notifications: ExecutionContext
)(using F: Effect[F]) extends GuardedPageStore[F] {
  private[ownership] def metrics: StorageMetrics = lease.metrics
  def remote: Boolean = true
  def guarded(page: PageRef, retention: Retention): F[Option[GuardedPage[F]]] =
    owners.guarded(page, retention)

  def registration: Future[Lease] = lease.registration
  def termination: Future[Unit] = lease.termination
  def close(): Unit = lease.close()

  private val monitor = new Object
  private var listeners = Set.empty[() => Unit]

  // Register under the same lock as the final budget check. Once the
  // lease stops no more listeners can join, even before notification.
  def onShutdown(stop: () => Unit): Boolean =
    lease.within((_, _) => monitor.synchronized { listeners += stop }).isDefined

  def removeShutdownListener(stop: () => Unit): Unit =
    monitor.synchronized { listeners -= stop }

  termination.onComplete { outcome =>
    val pending = monitor.synchronized {
      val all = listeners
      listeners = Set.empty
      all
    }
    pending.foreach { stop =>
      notifications.execute(() =>
        try stop()
        catch { case NonFatal(error) => reporter.error("Remote view shutdown failed", error) }
      )
    }
    outcome.failed.foreach(error => reporter.error("Remote page service stopped", error))
  }(notifications)

  def renderLoaded[S: StateSerializer, A](key: ViewKey, freshFor: Millis)(load: => F[S])(
    build: (PageRef, S) => F[A]
  ): F[Either[Rejection, A]] = renders.renderLoaded(key, freshFor)(load)(build)

  def attach(page: PageRef, setup: PageStore.Setup[F])(use: PageStore.View[F] => F[Unit]): F[Either[Rejection, Unit]] =
    owners.attach(page, setup) { view =>
      use(new PageStore.View[F] {
        def manager = view.cell.manager
        def attachedManager = view.cell.attachedManager
        def live: F[Boolean] = F.delay(view.live)
      })
    }
}
