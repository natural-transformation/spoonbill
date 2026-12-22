package sessionconsumer

import java.util.concurrent.ScheduledExecutorService
import scala.concurrent.{ExecutionContext, Future}
import spoonbill.server.{ManagedSpoonbillService, PageStorage, SpoonbillServiceConfig}
import spoonbill.state.{StateDeserializer, StateSerializer}
import spoonbill.state.ownership.{RemoteStorage, StateRepository}
import spoonbill.state.ownership.StorageProtocol.{InstanceId, Millis, Retention}
import spoonbill.state.ownership.jdbc.PostgresStateRepository

/** Build the PostgreSQL test hosts using only the API available to applications. */
final class RemotePageHost(
  client: () => PostgresStateRepository,
  worker: () => ExecutionContext,
  release: StateRepository[[A] =>> A]
) {
  private val settings = RemoteStorage.Settings(
    RemoteStorage.LeaseSettings(Millis(5000), Millis(5000)),
    RemoteStorage.RenderSettings(2, Millis(30000), 2),
    RemoteStorage.OwnershipSettings(2, 1, Millis(30000), Millis(30000))
  )
  private val clients = RemoteStorage.Clients[Future](client(), client(), client(), client(), release,
    client().client[Future](worker(), ExecutionContext.global))
  private val workers = RemoteStorage.Workers(worker(), worker(), worker(), worker(), worker())
  def releaseWorker: ExecutionContext = workers.release

  def open(
    config: SpoonbillServiceConfig[Future, Int, Unit],
    timer: ScheduledExecutorService,
    instance: Option[InstanceId]
  )(using StateSerializer[Int], StateDeserializer[Int]): ManagedSpoonbillService[Future] = {
    val storage = PageStorage.remote[Future, Int](clients, workers, settings, Retention.KeepFor(Millis(30000)), instance)
    storage.open(config, timer)
  }
}
