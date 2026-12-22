package spoonbill.state.ownership

import java.util.concurrent.{Executors, ScheduledExecutorService}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.effect.Effect
import spoonbill.server.*
import spoonbill.state.javaSerialization.*
import StorageProtocol.*

/** Two remote services backed by the same in-process repository. Hold the
  * first host's retirement while the browser reaches its replacement.
  */
private[spoonbill] final class RollingGuardedHosts[S](
  config: SpoonbillServiceConfig[Future, S, Any],
  timer: ScheduledExecutorService
)(using Effect[Future], ExecutionContext) extends SpoonbillService[Future] {
  private val store = InMemoryStateRepository(Limits(Millis(60000), Millis(30000), Millis(10000), Millis(20000),
    2, 4, 4, 256, 32, 65536, renewals = 80, releases = 16, namespace = Namespace.Guarded))
  private val pages = store.client[Future]
  private val switching = new AtomicBoolean()
  private val attempts = new AtomicInteger()
  private val allowRetirement = Promise[Unit]()

  private def await[A](response: Future[A]): A = Await.result(response, 15.seconds)
  private val client = new GuardedRepository with LeaseRetirement {
    override def storeId = pages.storeId
    def limits = pages.limits
    def admit(command: Command) = await(pages.admit(command))
    def commit(id: OperationId) = await(pages.commit(id))
    def cancel(id: OperationId) = await(pages.cancel(id))
    def resolve(id: OperationId) = await(pages.resolve(id))
    def read(owner: Owner, revision: Option[Long]) = await(pages.read(owner, revision))
    def expiredCandidates(limit: Int) = await(pages.expiredCandidates(limit))
    def renderRejection(token: RenderToken, published: Boolean) = store.renderRejection(token, published)
    def observe(lease: Lease, page: PageRef) = store.observe(lease, page)
    def retire(lease: Lease): Unit = {
      await(allowRetirement.future)
      store.stop(lease)
    }
  }
  private val clients = RemoteStorage.Clients[Future](client, client, client, client, client, pages)
  private val settings = RemoteStorage.Settings(RemoteStorage.LeaseSettings(Millis(1000), Millis(1000)),
    RemoteStorage.RenderSettings(4, Millis(20000), 4),
    RemoteStorage.OwnershipSettings(4, 4, Millis(20000), Millis(20000)))
  private val pools = Vector.fill(2)(Vector.fill(5)(ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())))
  private def open(pool: Vector[ExecutionContext]) = {
    val workers = RemoteStorage.Workers(pool(0), pool(1), pool(2), pool(3), pool(4))
    PageStorage.remote[Future, S](clients, workers, settings, Retention.KeepFor(Millis(30000))).open(config, timer)
  }
  private val first = open(pools(0))
  private val peer = open(pools(1))

  def http(request: HttpRequest[Future]): Future[HttpResponse[Future]] =
    first.started.zip(peer.started).flatMap(_ => (if (switching.get()) peer else first).service.http(request))

  def restart(): Unit = {
    require(switching.compareAndSet(false, true))
    first.close()
  }

  def ws(request: WebSocketRequest[Future]): Future[WebSocketResponse[Future]] =
    if (!switching.get()) first.service.ws(request)
    // Let two real observations see the old owner, then hold the next
    // handshake until the control worker has handed the page back.
    else if (attempts.incrementAndGet() <= 2) peer.service.ws(request)
    else first.termination.flatMap(_ => peer.service.ws(request))

  def retire(): Future[Unit] = {
    require(attempts.get() >= 2)
    allowRetirement.trySuccess(())
    first.termination
  }

  def close(): Future[Unit] = {
    allowRetirement.trySuccess(())
    first.close()
    peer.close()
    first.termination.zip(peer.termination).map(_ => ()).andThen { case _ => pools.flatten.foreach(_.shutdown()) }
  }
}
