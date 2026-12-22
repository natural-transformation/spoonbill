package spoonbill.server

import java.util.UUID
import java.util.concurrent.ScheduledExecutorService
import scala.concurrent.Future
import spoonbill.effect.Effect
import spoonbill.server.internal.services.ManagedPageService
import spoonbill.state.{StateDeserializer, StateSerializer}
import spoonbill.state.ownership.{InMemoryLease, InMemoryStateRepository, RemoteStorage}
import spoonbill.state.ownership.StorageProtocol.{InstanceId, Limits, Millis, Namespace, Retention}

/** One application registration. Install the close action before waiting
  * for startup. Listeners borrow the service and share its live views.
  */
trait ManagedSpoonbillService[F[_]] extends AutoCloseable {
  def service: SpoonbillService[F]

  /** The initial registration result. A successful result can arrive after close. */
  def started: Future[Unit]

  /** Check current page authority before advertising readiness. This check
    * grants no access. Each page operation still checks its own authority.
    */
  def isReady: Boolean

  /** Completes on close and fails on terminal storage loss or shutdown failure.
    * Local lease replacement can temporarily clear readiness without terminating.
    * Application callbacks and backend operations may still be draining.
    */
  def termination: Future[Unit]

  /** Stop renewal and initiate page retirement, even during startup. Idempotent.
    * The host stops dispatch to all routes and closes its own resources.
    * Local close settles the lease and its pages immediately. Remote close
    * leaves the registration until lease expiry. A peer can recover a page
    * still owned at shutdown only after expiry and a sweep. A browser that
    * reconnects earlier can reload and lose its reference to the retained state.
    */
  def close(): Unit
}

/** A storage namespace for one application and its state codec. Reuse this
  * value to open independent hosts over the same pages. Each open owns one
  * registration and borrows the host's maintenance executor.
  */
sealed abstract class PageStorage[F[_], S] private (namespace: Namespace, retention: Retention) {
  require(retention != null && retention.valid, "Invalid page retention")
  require(namespace != Namespace.Unguarded || retention == Retention.Discard,
    "Only a guarded service can retain pages for recovery")

  /** Local registration completes synchronously. A remote handle is returned
    * before registration completes so shutdown can interrupt startup.
    * Guarded hosts require an origin policy for their WebSocket upgrades.
    */
  final def open[M](
    config: SpoonbillServiceConfig[F, S, M],
    timer: ScheduledExecutorService
  )(using Effect[F], StateSerializer[S], StateDeserializer[S]): ManagedSpoonbillService[F] = {
    require(config != null && timer != null, "A page service needs a configuration and maintenance timer")
    config.sessionMode match {
      case SessionMode.Legacy(None) =>
        require(namespace == Namespace.Unguarded, "A guarded namespace requires a custom guard")
      case SessionMode.CustomGuard(_, Some(_), None) =>
        require(namespace != Namespace.Unguarded, "A custom guard requires a guarded or projected namespace")
        require(config.webSocketEnabled && !config.webSocketCompressionEnabled,
          "Guarded sessions require uncompressed WebSocket transport")
      case SessionMode.CustomGuard(_, None, _) =>
        throw new IllegalArgumentException("A custom guard needs a completion policy for WebSocket origins")
      case SessionMode.BrowserAuth(_) =>
        throw new IllegalArgumentException("Browser authentication owns its presentation storage")
      case _ => throw new IllegalArgumentException("A page service cannot also use separate state or bootstrap storage")
    }
    openPages(config, InMemoryLease.timer(timer))
  }

  private[server] def openPages[M](
    config: SpoonbillServiceConfig[F, S, M],
    timer: InMemoryLease.Timer
  )(using Effect[F], StateSerializer[S], StateDeserializer[S]): ManagedPageService[F]
}

object PageStorage {
  /** Allocate a fresh process-local namespace. All hosts using this value
    * share its bounds, guard policy and retention. Use a period shorter
    * than the lease lifetime and leave room for pauses between ticks.
    * Renewal and release need no local receipts, so their remote quotas
    * are ignored. The full operations limit is available for ordinary work.
    */
  def inMemory[F[_], S](
    limits: Limits,
    period: Millis,
    sweepLimit: Int,
    retention: Retention = Retention.Discard
  ): PageStorage[F, S] = {
    require(limits != null && period != null && period.value < limits.leaseFor.value, "Renew before the lease expires")
    val settings = InMemoryLease.Settings(period, sweepLimit)
    new PageStorage[F, S](limits.namespace, retention) {
      // The local guard checks the source under the same lock as its ordinary
      // claim. Only this guard can access the private backing repository.
      private val local = limits.copy(renewals = 0, releases = 0, namespace = Namespace.Unguarded)
      private val store = limits.namespace match {
        case Namespace.Unguarded => Left(InMemoryStateRepository(local))
        case mode => Right(new ManagedPageService.GuardedRepository(local, retention, projected = mode == Namespace.Projected))
      }

      private[server] def openPages[M](
        config: SpoonbillServiceConfig[F, S, M],
        timer: InMemoryLease.Timer
      )(using Effect[F], StateSerializer[S], StateDeserializer[S]): ManagedPageService[F] =
        store match {
          case Left(repository)  => ManagedPageService.open(config, repository, settings, timer)
          case Right(repository) => repository.open(config, settings, timer)
        }
    }
  }

  /** Connect to an already provisioned namespace. All clients must identify
    * the same store. Reserve independent workers and connections for each
    * role. The host drains and closes them after stopping the service.
    * Each open generates a new identity unless a stable instance is supplied.
    */
  def remote[F[_], S](
    clients: RemoteStorage.Clients[F],
    workers: RemoteStorage.Workers,
    settings: RemoteStorage.Settings,
    retention: Retention = Retention.Discard,
    instance: Option[InstanceId] = None
  ): PageStorage[F, S] = {
    require(clients != null && clients.identified, "Every remote client must identify the store")
    require(workers != null && settings != null && instance != null && !instance.contains(null))
    val policy = clients.control.limits.namespace
    new PageStorage[F, S](policy, retention) {
      private[server] def openPages[M](
        config: SpoonbillServiceConfig[F, S, M],
        timer: InMemoryLease.Timer
      )(using Effect[F], StateSerializer[S], StateDeserializer[S]): ManagedPageService[F] = {
        val id = instance.getOrElse(InstanceId(UUID.randomUUID()))
        if (policy == Namespace.Unguarded)
          ManagedPageService.openRemote(config, clients, workers, settings, timer, id)
        else ManagedPageService.openRemoteGuarded(config, clients, workers, settings, timer, retention, id)
      }
    }
  }
}
