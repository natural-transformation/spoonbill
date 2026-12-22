package spoonbill.server.internal.services

import java.util.UUID
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success}
import spoonbill.effect.Effect
import spoonbill.server.{buildSpoonbillService, ManagedSpoonbillService, SpoonbillService, SpoonbillServiceConfig}
import spoonbill.state.{StateDeserializer, StateSerializer}
import spoonbill.state.ownership.{GuardedPageStore, InMemoryLease, InMemoryPageStore, InMemoryStateRepository, PageStore, RemotePageStore}
import spoonbill.state.ownership.StorageProtocol.{InstanceId, Lease, Limits, Namespace, Retention}

/** One host owns the registration and lends the service to its listeners. */
private[spoonbill] sealed abstract class ManagedPageService[F[_]] private (
  val service: SpoonbillService[F],
  pages: PageStore[F]
) extends ManagedSpoonbillService[F] {
  /** Stop renewal and initiate retirement. Application teardown can finish later. */
  def close(): Unit = pages.close()
}

private[spoonbill] object ManagedPageService {
  /** The handle owns the epoch even while registration is pending.
    * Wait for registration before advertising readiness. Both render
    * and attach check authority again on each request.
    */
  final class Remote[F[_]] private[ManagedPageService] (
    service: SpoonbillService[F], pages: RemotePageStore[F], retire: Option[Lease => Future[Unit]], reporter: SessionReporter
  )
      extends ManagedPageService[F](service, pages) {
    def registration: Future[Lease] = pages.registration
    val started: Future[Unit] = registration.map(_ => ())(ExecutionContext.parasitic)
    def isReady: Boolean = pages.isReady
    // Local fencing and shutdown callbacks never wait for the control worker.
    // A close can also win before registration returns a known epoch.
    val termination: Future[Unit] = retire.fold(pages.termination) { finish =>
      given ExecutionContext = ExecutionContext.parasitic
      pages.termination.flatMap { _ =>
        val retirement = registration.transformWith {
          case Success(lease) => finish(lease)
          case Failure(_)     => Future.unit
        }
        // The page store reports lease loss itself. Observe only the final
        // retirement failure and never make termination wait for the reporter.
        retirement.failed.foreach(error => reporter.error("Remote lease retirement failed", error))(ExecutionContext.global)
        retirement
      }
    }
  }

  def openRemote[F[_]: Effect, S: StateSerializer: StateDeserializer, M](
    config: SpoonbillServiceConfig[F, S, M],
    clients: RemotePageStore.Clients[F],
    workers: RemotePageStore.Workers,
    settings: RemotePageStore.Settings,
    timer: InMemoryLease.Timer,
    instance: InstanceId = InstanceId(UUID.randomUUID()),
    nanoTime: () => Long = () => System.nanoTime(),
    retire: Option[Lease => Future[Unit]] = None
  ): Remote[F] = {
    require(config.reporter != null, "A page service needs a reporter")
    val reporter = SessionReporter(config.reporter)
    RemotePageStore.open(clients, workers, settings, timer, reporter, instance, nanoTime) { pages =>
      new Remote(buildSpoonbillService(config, Some(pages)), pages, retire, reporter)
    }
  }

  /** Read the projection policy from the provisioned namespace before
    * rendering any document. The guard still authorizes each attachment.
    */
  def openRemoteGuarded[F[_]: Effect, S: StateSerializer: StateDeserializer, M](
    config: SpoonbillServiceConfig[F, S, M],
    clients: RemotePageStore.Clients[F],
    workers: RemotePageStore.Workers,
    settings: RemotePageStore.Settings,
    timer: InMemoryLease.Timer,
    retention: Retention,
    instance: InstanceId = InstanceId(UUID.randomUUID()),
    nanoTime: () => Long = () => System.nanoTime(),
    retire: Option[Lease => Future[Unit]] = None
  ): Remote[F] = {
    require(config.reporter != null && retention != null && retention.valid)
    val reporter = SessionReporter(config.reporter)
    RemotePageStore.open(clients, workers, settings, timer, reporter, instance, nanoTime,
      guarded = true) { pages =>
      // One static budget for the application. An individual refusal must
      // never tell a browser whether another host still owns its page.
      val retry = if (retire.isDefined && retention != Retention.Discard)
        math.min(3000L, settings.ownership.releaseWithin.value) else 0L
      val guarded = new GuardedPages(pages, retention, clients.control.limits.namespace == Namespace.Projected, retry)
      new Remote(buildSpoonbillService(config, None, guardedPages = Some(guarded)), pages, retire, reporter)
    }
  }

  // A guard protects a whole namespace. An unguarded service must never
  // get a client that can claim its pages by render reference alone.
  final class GuardedPages[F[_]] private[services] (
    private[services] val pages: GuardedPageStore[F],
    private[services] val retention: Retention,
    private[services] val projected: Boolean = false,
    private[server] val retryMillis: Long = 0L
  )

  // The HTTP render precedes the guard, so every host sharing this namespace
  // must already agree whether the page may contain application state.
  final class GuardedRepository(limits: Limits, retention: Retention, projected: Boolean = false) {
    require(retention != null && retention.valid)
    private val store = InMemoryStateRepository(limits)

    def open[F[_]: Effect, S: StateSerializer: StateDeserializer, M](
      config: SpoonbillServiceConfig[F, S, M],
      settings: InMemoryLease.Settings,
      timer: InMemoryLease.Timer
    ): ManagedPageService[F] =
      allocate(config, store, settings, timer) { pages =>
        buildSpoonbillService(config, None, guardedPages = Some(new GuardedPages(pages, retention, projected)))
      }
  }

  /** The repository and the timer's executor remain the caller's. */
  def open[F[_]: Effect, S: StateSerializer: StateDeserializer, M](
    config: SpoonbillServiceConfig[F, S, M],
    store: InMemoryStateRepository,
    settings: InMemoryLease.Settings,
    timer: InMemoryLease.Timer
  ): ManagedPageService[F] =
    allocate(config, store, settings, timer)(pages => buildSpoonbillService(config, Some(pages)))

  private def allocate[F[_]: Effect, S, M](
    config: SpoonbillServiceConfig[F, S, M],
    store: InMemoryStateRepository,
    settings: InMemoryLease.Settings,
    timer: InMemoryLease.Timer
  )(build: InMemoryPageStore[F] => SpoonbillService[F]): ManagedPageService[F] = {
    require(config.reporter != null, "A page service needs a reporter")
    val pages = InMemoryPageStore.open[F](store, settings, timer, reporter = SessionReporter(config.reporter))
      .fold(reason => throw new InMemoryStateRepository.Rejected(reason), identity)
    try new ManagedPageService(build(pages), pages) {
      def started: Future[Unit] = Future.unit
      def isReady: Boolean = pages.isReady
      def termination: Future[Unit] = pages.termination
    }
    catch {
      case error: Throwable =>
        InMemoryLease.cleanupAfter(error)(pages.close())
        throw error
    }
  }
}
