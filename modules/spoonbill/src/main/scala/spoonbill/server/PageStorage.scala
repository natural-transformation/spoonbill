package spoonbill.server

import java.util.UUID
import java.util.concurrent.{ScheduledExecutorService, ScheduledThreadPoolExecutor, ThreadFactory}
import scala.concurrent.{Future, Promise}
import spoonbill.effect.Effect
import spoonbill.server.internal.services.{ManagedPageService, RemoteRetirement}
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
    * For a confirmed registration with a LeaseRetirement control client
    * (including PostgreSQL), successful close includes store acknowledgement.
    * Keep the timer and control worker available until this future completes.
    * Local lease replacement can temporarily clear readiness without terminating.
    * Application callbacks and backend operations may still be draining.
    */
  def termination: Future[Unit]

  /** Stop renewal and initiate page retirement, even during startup. Idempotent.
    * The host stops dispatch to all routes and closes its own resources.
    * Local close settles the lease and its pages immediately. Remote close
    * fences local access immediately and requests retirement asynchronously
    * when supported. Closing before registration returns can leave the stable
    * id in use until expiry even if termination succeeds. An unsupported
    * adapter or a failed retirement can also leave ownership in the store
    * until expiry and sweep.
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
      case SessionMode.Legacy() =>
        require(namespace == Namespace.Unguarded, "A guarded namespace requires a custom guard")
      case SessionMode.CustomGuard(_, completion) =>
        require(namespace != Namespace.Unguarded, "A custom guard requires a guarded or projected namespace")
        require(config.webSocketEnabled && !config.webSocketCompressionEnabled,
          "Guarded sessions require uncompressed WebSocket transport")
        require(completion.isDefined, "A custom guard needs a completion policy for WebSocket origins")
      case SessionMode.BrowserAuth(_) =>
        throw new IllegalArgumentException("Browser authentication owns its presentation storage")
    }
    openPages(config, timer)
  }

  private[server] def openPages[M](
    config: SpoonbillServiceConfig[F, S, M],
    timer: ScheduledExecutorService
  )(using Effect[F], StateSerializer[S], StateDeserializer[S]): ManagedPageService[F]
}

object PageStorage {
  /** Each default application has one namespace. Custom guards need an
    * explicit projected store if the guard supplies a snapshot session.
    */
  private[server] def openDefault[F[_]: Effect, S: StateSerializer: StateDeserializer, M](
    config: SpoonbillServiceConfig[F, S, M]
  ): ManagedSpoonbillService[F] = config.sessionMode match {
    case SessionMode.BrowserAuth(_) =>
      // The coordinator owns all presentation leases. Only the application's
      // admission lifetime belongs to this handle.
      new ManagedSpoonbillService[F] {
        private val stopped = Promise[Unit]()
        val service = buildSpoonbillService(config, None)
        def started = Future.unit
        def isReady = !stopped.isCompleted
        def termination = stopped.future
        def close(): Unit = { stopped.trySuccess(()); () }
      }
    case mode =>
      val limits = Limits(
        leaseFor = Millis(60000), renderFor = Millis(30000), commitWithin = Millis(5000), retryFor = Millis(10000),
        instances = 1, unclaimed = 5000, views = 5000, operations = 65536,
        nodesPerPage = 4096, bytesPerPage = 16 * 1024 * 1024,
        namespace = if (mode.accessControl.isDefined) Namespace.Guarded else Namespace.Unguarded
      )
      val storage = inMemory[F, S](limits, period = Millis(5000), sweepLimit = 512)
      // One application's blocked maintenance must not expire another
      // application's pages. Do not inherit caller thread-local state.
      val threads: ThreadFactory = task => {
        val thread = new Thread(null, task, "spoonbill-page-maintenance", 0L, false)
        thread.setDaemon(true)
        thread
      }
      val timer = new ScheduledThreadPoolExecutor(1, threads)
      try {
        val pages = storage.open(config, timer)
        new ManagedSpoonbillService[F] {
          export pages.{service, started, isReady, termination}
          def close(): Unit = try pages.close() finally timer.shutdown()
        }
      } catch {
        case error: Throwable =>
          InMemoryLease.cleanupAfter(error)(timer.shutdown())
          throw error
      }
  }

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
        executor: ScheduledExecutorService
      )(using Effect[F], StateSerializer[S], StateDeserializer[S]): ManagedPageService[F] = {
        val timer = InMemoryLease.timer(executor)
        store match {
          case Left(repository)  => ManagedPageService.open(config, repository, settings, timer)
          case Right(repository) => repository.open(config, settings, timer)
        }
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
        executor: ScheduledExecutorService
      )(using Effect[F], StateSerializer[S], StateDeserializer[S]): ManagedPageService[F] = {
        val id = instance.getOrElse(InstanceId(UUID.randomUUID()))
        val timer = InMemoryLease.timer(executor)
        val retire = RemoteRetirement(clients.control, workers.control, executor, settings.ownership.releaseWithin)
        if (policy == Namespace.Unguarded)
          ManagedPageService.openRemote(config, clients, workers, settings, timer, id, retire = retire)
        else ManagedPageService.openRemoteGuarded(config, clients, workers, settings, timer, retention, id, retire = retire)
      }
    }
  }
}
