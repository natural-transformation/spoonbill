package spoonbill.state.ownership

import java.util.concurrent.{Executors, TimeUnit}
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import spoonbill.server.SpoonbillServiceConfig
import spoonbill.server.internal.services.ManagedPageService
import spoonbill.state.javaSerialization.*
import StorageProtocol.*

/** Real dispatch, with both storage time and the local lease clock under
  * test control. Each role can be paused independently.
  */
private[spoonbill] final class RemoteServiceFixture(
  renewals: Int = 24, releases: Int = 12, namespace: Namespace = Namespace.Unguarded
) extends AutoCloseable {
  private val limits = Limits(Millis(10000), Millis(30000), Millis(5000), Millis(5000), 2, 4, 4, 128, 16, 8192,
    renewals = renewals, releases = releases, namespace = namespace)
  val clock = new PageStoreClock(limits)
  val client = clock.store.client[Future]
  val timer = new clock.Timer
  @volatile var now = 0L

  private def await[A](future: Future[A]): A = Await.result(future, 10.seconds)
  class Repository extends GuardedRepository {
    override def storeId = client.storeId
    def observe(lease: Lease, page: PageRef) = clock.store.observe(lease, page)
    def limits = clock.store.limits
    def admit(command: Command) = await(client.admit(command))
    def commit(id: OperationId) = await(client.commit(id))
    def cancel(id: OperationId) = await(client.cancel(id))
    def resolve(id: OperationId) = await(client.resolve(id))
    def read(owner: Owner, revision: Option[Long]) = await(client.read(owner, revision))
    def expiredCandidates(limit: Int) = await(client.expiredCandidates(limit))
    def renderRejection(token: RenderToken, published: Boolean) = clock.store.renderRejection(token, published)
  }

  private val executors = List.fill(5)(Executors.newSingleThreadExecutor())
  private val contexts = executors.map(ExecutionContext.fromExecutor(_))
  val workers = RemotePageStore.Workers(contexts(0), contexts(1), contexts(2), contexts(3), contexts(4))
  val clients = RemotePageStore.Clients[Future](new Repository, new Repository, new Repository, new Repository,
    new Repository, client)
  val settings = RemotePageStore.Settings(RemoteLease.Settings(Millis(1000), Millis(500)),
    RemoteRender.Settings(4, Millis(5000), 4), RemoteOwnership.Settings(4, 4, Millis(4000), Millis(4000)))

  private var handles = List.empty[AutoCloseable]
  def keep[A <: AutoCloseable](resource: A): A = {
    handles = resource :: handles
    resource
  }

  def open(
    config: SpoonbillServiceConfig[Future, Int, Unit],
    pages: StateRepository[Future] = client
  ): ManagedPageService.Remote[Future] =
    keep(ManagedPageService.openRemote(config, clients.copy(pages = pages), workers, settings, timer,
      nanoTime = () => now.millis.toNanos))

  def close(): Unit = {
    handles.foreach(_.close())
    executors.foreach(_.shutdown())
    executors.foreach(worker => if (!worker.awaitTermination(10, TimeUnit.SECONDS)) worker.shutdownNow())
  }
}
