package spoonbill.server.internal.services

import spoonbill.effect.Effect
import spoonbill.server.{buildSpoonbillService, SpoonbillService, SpoonbillServiceConfig}
import spoonbill.state.{StateDeserializer, StateSerializer}
import spoonbill.state.ownership.{InMemoryLease, InMemoryPageStore, InMemoryStateRepository}
import spoonbill.state.ownership.StorageProtocol.{Limits, Retention}

/** One host owns the registration and lends the service to its listeners. */
private[spoonbill] final class ManagedPageService[F[_]] private (
  val service: SpoonbillService[F],
  pages: InMemoryPageStore[F]
) extends AutoCloseable {
  /** Stop renewal and initiate retirement. Application teardown can finish later. */
  def close(): Unit = pages.close()
}

private[spoonbill] object ManagedPageService {
  // A guard protects a whole namespace. An unguarded service must never
  // get a client that can claim its pages by render reference alone.
  final class GuardedPages[F[_]] private[services] (
    private[services] val pages: InMemoryPageStore[F],
    private[services] val retention: Retention,
    private[services] val projected: Boolean = false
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
    try new ManagedPageService(build(pages), pages)
    catch {
      case error: Throwable =>
        InMemoryLease.cleanupAfter(error)(pages.close())
        throw error
    }
  }
}
