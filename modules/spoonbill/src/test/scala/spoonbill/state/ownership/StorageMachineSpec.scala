package spoonbill.state.ownership

import java.util.UUID
import spoonbill.Qsid
import spoonbill.state.testkit.StorageConformance
import StorageProtocol.*
import StorageConformance.*

/** Deterministic interpreter. Register the same cases against each real adapter. */
class StorageMachineSpec extends StorageConformance {
  private var lastStore = 0L

  def open(limits: Limits): Store = new Store {
    lastStore += 1
    private var state = StorageMachine.State(StoreId(new UUID(0, lastStore)), limits)
    def at(millis: Long): Unit = state = state.at(millis)

    private def applyStep[A](step: (StorageMachine.State, A)): A = {
      state = step._1
      step._2
    }

    private def client(): Repository = new GuardedRepository {
      override def storeId: Option[StoreId] = Some(state.store)
      def limits: Limits = state.limits
      def admit(command: Command): Either[Rejection, OperationId] = applyStep(state.admit(command))
      def commit(operation: OperationId): Result = applyStep(state.commit(operation))
      def cancel(operation: OperationId): Result = applyStep(state.cancel(operation))
      def resolve(operation: OperationId): Result = state.resolve(operation)
      def read(owner: Owner, cachedRevision: Option[Long]): ReadResult = state.read(owner, cachedRevision)
      def renderRejection(token: RenderToken, published: Boolean): Option[Rejection] =
        state.renderRejection(token, published)
      def observe(lease: Lease, page: PageRef): Option[GuardedSource] = state.observe(lease, page)
      def expiredCandidates(limit: Int): List[ExpiryCandidate] = state.expiredCandidates(limit)
    }

    val first: Repository  = client()
    val second: Repository = client()
  }

  private val store = StoreId(new UUID(1, 0))
  private val viewKey = Qsid.of("device", "session").viewKey
  private val settings = Limits(Millis(10), Millis(2), Millis(3), Millis(4), 1, 1, 1, 4, 1, 8)

  "Storage inputs" should "refuse missing and invalid identities, policies, times and limits" in {
    val page  = PageRef(store, viewKey, 1)
    val lease = Lease(store, InstanceId(new UUID(0, 1)), 1)
    val other = lease.copy(store = StoreId(new UUID(2, 0)))
    val db    = open(settings)
    intercept[IllegalArgumentException](StoreId(null))
    intercept[IllegalArgumentException](PageRef(store, viewKey, 0))
    intercept[IllegalArgumentException](Owner(page, other, 1))
    intercept[IllegalArgumentException](RenderToken(page, OperationId(store, 2), null))
    intercept[IllegalArgumentException](RenderToken(page, OperationId(store, 2), other))
    intercept[IllegalArgumentException](db.first.admit(Command.Reserve(null, viewKey)))
    intercept[IllegalArgumentException](db.first.admit(Command.Reserve(lease, null)))
    intercept[IllegalArgumentException](db.first.admit(Command.Claim(lease, page, Retention.KeepFor(null))))
    intercept[IllegalArgumentException](db.first.admit(Command.Recover(lease, page, Retention.Discard, null)))
    intercept[IllegalArgumentException](db.first.admit(Command.AcquireGuarded(lease, page, null, Retention.Discard, true)))
    intercept[IllegalArgumentException] {
      db.first.admit(Command.AcquireGuarded(lease, page, GuardedSource.Recovery(0), Retention.Discard, false))
    }
    intercept[IllegalArgumentException](db.first.admit(Command.Confirm(null)))
    intercept[IllegalArgumentException](settings.copy(namespace = null))
    intercept[IllegalArgumentException](settings.copy(operations = 0))
    intercept[IllegalArgumentException](Millis(0))
    intercept[IllegalArgumentException](Millis(Long.MaxValue))
    intercept[IllegalArgumentException](db.first.expiredCandidates(0))
    db.at(1)
    intercept[IllegalArgumentException](db.at(0))
  }

  it should "refuse new work rather than wrap exhausted identity counters" in {
    val lease = Lease(store, InstanceId(new UUID(0, 1)), 1)
    val state = StorageMachine.State(store, settings, lastOperation = Long.MaxValue - 1,
      lastGeneration = Long.MaxValue, epochs = Map(lease -> 10L))
    val (pending, ticket) = state.admit(Command.Reserve(lease, viewKey))
    val (refused, result) = pending.commit(ticket.toOption.get)
    result shouldBe Result.Rejected(Rejection.Capacity)
    refused.admit(Command.Reserve(lease, viewKey))._2 shouldBe Left(Rejection.Capacity)
  }

  "Guarded recovery" should "confirm the last revision and refuse to advance it again" in {
    val lease = Lease(store, InstanceId(new UUID(0, 1)), 1)
    val page = PageRef(store, viewKey, 1)
    val keep = Retention.KeepFor(Millis(4))
    val nodes = Map(avocet.Id.TopLevel -> Vector[Byte](1))
    val row = StorageMachine.Retained(page, Long.MaxValue - 1, nodes, 4L)
    val epochs = Map(lease -> 10L)
    var state = StorageMachine.State(store, settings.copy(namespace = Namespace.Guarded, operations = 8),
      lastOperation = 1, lastGeneration = 1, epochs = epochs, pages = Map(viewKey -> row),
      index = StorageMachine.Index().update(row, epochs, adding = true))
    def send(command: Command): Result = {
      val (pending, ticket) = state.admit(command)
      val (next, answer) = pending.commit(ticket.toOption.get)
      state = next
      answer
    }

    val source = GuardedSource.Recovery(Long.MaxValue - 1)
    state.observe(lease, page) shouldBe Some(source)
    val claim = send(Command.AcquireGuarded(lease, page, source, keep, provisional = true)).asInstanceOf[Result.Claimed]
    claim.revision shouldBe Long.MaxValue
    send(Command.Confirm(claim.owner)) shouldBe Result.Confirmed
    state.read(claim.owner, None) shouldBe ReadResult.Snapshot(Long.MaxValue, nodes)
    send(Command.Release(claim.owner, keep)) shouldBe Result.Released
    state.observe(lease, page) shouldBe None
    send(Command.AcquireGuarded(lease, page, GuardedSource.Recovery(Long.MaxValue), keep, provisional = true)) shouldBe
      Result.Rejected(Rejection.Capacity)
    state.pages(viewKey) shouldBe row.copy(revision = Long.MaxValue)
  }
}
