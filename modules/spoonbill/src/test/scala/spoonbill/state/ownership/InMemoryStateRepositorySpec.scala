package spoonbill.state.ownership

import avocet.Id
import java.util.UUID
import java.util.concurrent.{CyclicBarrier, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicLong
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.effect.Effect
import spoonbill.state.testkit.StorageConformance
import StorageConformance.Store
import StorageProtocol.*
import StorageProtocol.Command.*
import StorageProtocol.Result.*
import StorageProtocol.Retention.*

class InMemoryStateRepositorySpec extends StorageConformance {
  private given Effect[Future] = Effect.futureEffect

  private def await[A](future: Future[A]): A = Await.result(future, 10.seconds)

  private final class Client(store: InMemoryStateRepository) extends GuardedRepository {
    private val repo = store.client[Future]
    override def storeId: Option[StoreId]                           = repo.storeId
    def limits: Limits                                             = repo.limits
    def admit(command: Command): Either[Rejection, OperationId]     = await(repo.admit(command))
    def commit(operation: OperationId): Result                      = await(repo.commit(operation))
    def cancel(operation: OperationId): Result                      = await(repo.cancel(operation))
    def resolve(operation: OperationId): Result                     = await(repo.resolve(operation))
    def read(owner: Owner, cachedRevision: Option[Long]): ReadResult = await(repo.read(owner, cachedRevision))
    def expiredCandidates(limit: Int): List[ExpiryCandidate]         = await(repo.expiredCandidates(limit))
    def renderRejection(token: RenderToken, published: Boolean): Option[Rejection] =
      store.renderRejection(token, published)
    def observe(lease: Lease, page: PageRef): Option[GuardedSource] = store.observe(lease, page)

    def submit(command: Command): OperationId =
      admit(command).fold(reason => fail(s"Admission failed for $command: $reason"), identity)
    def runCommand(command: Command): Result = commit(submit(command))
  }

  private final class Shared(limits: Limits) extends Store {
    private val now   = new AtomicLong()
    private val store = new InMemoryStateRepository(limits, () => now.get())
    val first: Client  = new Client(store)
    val second: Client = new Client(store)
    def at(millis: Long): Unit = now.set(millis)
  }

  def open(limits: Limits): Store = new Shared(limits)

  private val original = Vector[Byte](1)
  private val edited   = Vector[Byte](2)

  private final class GuardedStore(mode: Namespace) {
    private val limits = Limits(Millis(10), Millis(5), Millis(30), Millis(60), 1, 1, 1, 16, 1, 16, namespace = mode)
    val store = new InMemoryStateRepository(limits, () => 0L, new StorageMetrics)
    val repo = new Client(store)
    val lease = repo.runCommand(Register(InstanceId(new UUID(0, 1)))).asInstanceOf[Registered].lease
    val token = repo.runCommand(Reserve(lease, Qsid.of("device", "page").viewKey)).asInstanceOf[Reserved].render

    def acquire(bytes: Vector[Byte]): Claimed = {
      store.publish(token, bytes, Millis(4)) shouldBe Published(token.page)
      repo.runCommand(AcquireGuarded(lease, token.page, GuardedSource.Initial, Discard, true)).asInstanceOf[Claimed]
    }
  }

  "In-memory clients" should "report the same identity as their store's lease" in {
    val db = new GuardedStore(Namespace.Guarded)
    val id = db.store.client[Future].storeId
    id shouldBe Some(db.lease.store)
    db.store.client[Future].storeId shouldBe id
    new GuardedStore(Namespace.Guarded).store.client[Future].storeId should not be id
  }

  "Direct local operations" should "keep a projected marker empty through publication and manager edits" in {
    val db = new GuardedStore(Namespace.Projected)
    db.store.publish(db.token, original, Millis(4)) shouldBe Rejected(Rejection.Stale)
    val Claimed(owner, rev) = db.acquire(Vector.empty)
    val manager = db.store.manager[Future](owner)
    given spoonbill.state.StateSerializer[Array[Byte]] = bytes => bytes
    given spoonbill.state.StateSerializer[String] = _ => fail("serialized projected state")
    def refused(edit: => Future[Unit]): Unit =
      intercept[InMemoryStateRepository.Rejected](await(edit)).reason shouldBe Rejection.Stale
    refused(manager.write(Id.TopLevel, "must not serialize"))
    refused(manager.write(Id.TopLevel, new Array[Byte](db.store.limits.bytesPerPage + 1)))
    refused(manager.write(Id.TopLevel, edited.toArray))
    refused(manager.delete(Id.TopLevel))
    intercept[IllegalArgumentException](await(manager.write(null, "invalid node")))
    intercept[IllegalArgumentException](await(manager.delete(null)))
    db.repo.read(owner, None) shouldBe ReadResult.Snapshot(rev, Map(Id.TopLevel -> Vector.empty[Byte]))
    db.repo.runCommand(Release(owner, Discard)) shouldBe Released
    refused(manager.write(Id.TopLevel, "retired"))
    refused(manager.delete(Id.TopLevel))
    StorageCounts.read(db.store.metrics) shouldBe StorageCounts(stale = 7)
  }

  it should "leave a guarded owner provisional after a local confirmation attempt" in {
    val db = new GuardedStore(Namespace.Guarded)
    val owner = db.acquire(original).owner
    val keep = KeepFor(Millis(4))
    db.store.confirmReconstruction(owner, keep) shouldBe false
    db.repo.runCommand(Release(owner, keep)) shouldBe Released
    db.repo.runCommand(Reserve(db.lease, db.token.page.key)) shouldBe a[Reserved]
  }

  private final class Race(ec: ExecutionContext) {
    private val db = new Shared(Limits(Millis(10), Millis(5), Millis(30), Millis(60), 2, 1, 1, 16, 1, 16))
    val a = db.first
    val b = db.second
    val lease = a.runCommand(Register(InstanceId(new UUID(0, 1)))).asInstanceOf[Registered].lease
    val page = {
      val token = a.runCommand(Reserve(lease, Qsid.of("device", "page").viewKey)).asInstanceOf[Reserved].render
      a.runCommand(Publish(token, original, Millis(4))) shouldBe Published(token.page)
      token.page
    }

    def claim(): Claimed = a.runCommand(Claim(lease, page, Discard)).asInstanceOf[Claimed]

    // Future's delay is strict. Construct both operations on the competing threads after the barrier.
    def race(left: => Result, right: => Result): (Result, Result) = {
      val start = new CyclicBarrier(2)
      def run(operation: => Result): Future[Result] = Future {
        start.await(5, TimeUnit.SECONDS)
        operation
      }(ec)
      val first  = run(left)
      val second = run(right)
      (await(first), await(second))
    }
  }

  private def competing(check: Race => Unit): Unit = {
    val threads = Executors.newFixedThreadPool(2)
    val ec      = ExecutionContext.fromExecutor(threads)
    try (1 to 32).foreach(_ => check(new Race(ec)))
    finally {
      threads.shutdownNow()
      threads.awaitTermination(5, TimeUnit.SECONDS) shouldBe true
    }
  }

  "Concurrent repository clients" should "give a fresh page to exactly one claimant" in competing { r =>
    val otherLease = r.b.runCommand(Register(InstanceId(new UUID(0, 2)))).asInstanceOf[Registered].lease
    val left       = r.a.submit(Claim(r.lease, r.page, Discard))
    val right      = r.b.submit(Claim(otherLease, r.page, Discard))
    val outcome    = r.race(r.a.commit(left), r.b.commit(right))
    val (winner, expected) = outcome match {
      case (claim: Claimed, Rejected(Rejection.AlreadyOwned)) => (claim, r.lease)
      case (Rejected(Rejection.AlreadyOwned), claim: Claimed) => (claim, otherLease)
      case unexpected => fail(s"Invalid claim outcomes: $unexpected")
    }
    winner.owner.lease shouldBe expected
    r.a.read(winner.owner, None) shouldBe ReadResult.Snapshot(winner.revision, Map(Id.TopLevel -> original))
    (r.b.resolve(left), r.a.resolve(right)) shouldBe outcome
  }

  it should "settle cancellation and commit with one receipt and its matching snapshot" in competing { r =>
    val Claimed(owner, rev) = r.claim()
    val id = r.a.submit(Write(owner, rev, Id.TopLevel, edited))
    val (commit, cancel) = r.race(r.a.commit(id), r.b.cancel(id))
    cancel shouldBe commit
    r.a.resolve(id) shouldBe commit
    val expected = commit match {
      case Changed(next) if next == rev + 1 => ReadResult.Snapshot(next, Map(Id.TopLevel -> edited))
      case Rejected(Rejection.Cancelled)    => ReadResult.Snapshot(rev, Map(Id.TopLevel -> original))
      case unexpected                       => fail(s"Invalid commit outcome: $unexpected")
    }
    r.b.read(owner, None) shouldBe expected
  }

  it should "retain a racing write exactly when it committed before release" in competing { r =>
    val Claimed(owner, rev) = r.claim()
    val write   = r.a.submit(Write(owner, rev, Id.TopLevel, edited))
    val release = r.b.submit(Release(owner, KeepFor(Millis(4))))
    val (written, released) = r.race(r.a.commit(write), r.b.commit(release))
    released shouldBe Released
    val expected = written match {
      case Changed(next) if next == rev + 1 => edited
      case Rejected(Rejection.Lost)         => original
      case unexpected                       => fail(s"Invalid write outcome: $unexpected")
    }
    val recovered = r.b.runCommand(Recover(r.lease, r.page, Discard)).asInstanceOf[Claimed]
    r.a.commit(write) shouldBe written
    r.a.read(owner, None) shouldBe ReadResult.Lost
    r.b.read(recovered.owner, None) shouldBe ReadResult.Snapshot(recovered.revision, Map(Id.TopLevel -> expected))
  }
}
