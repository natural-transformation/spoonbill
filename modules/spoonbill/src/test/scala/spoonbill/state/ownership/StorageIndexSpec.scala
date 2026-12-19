package spoonbill.state.ownership

import avocet.Id
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.Qsid
import StorageProtocol.*
import StorageProtocol.Command.*
import StorageProtocol.Result.*
import StorageProtocol.Retention.*

class StorageIndexSpec extends AnyFlatSpec with Matchers {
  private val store = StoreId(new UUID(1, 0))
  private val limits = Limits(
    leaseFor = Millis(6), renderFor = Millis(6), commitWithin = Millis(3), retryFor = Millis(4),
    instances = 4, unclaimed = 8, views = 8, operations = 64, nodesPerPage = 4, bytesPerPage = 16
  )

  "Receipt quotas" should "reject partial protection, insufficient headroom and overflow" in {
    for ((renewals, releases) <- List((0, 2), (1, 0), (1, 1), (-1, 2), (1, -1), (60, 4), (Int.MaxValue, 2))) {
      intercept[IllegalArgumentException](limits.copy(renewals = renewals, releases = releases))
    }
    limits.copy(renewals = 61, releases = 2).ordinary shouldBe 1
  }

  "Receipt expiry" should "match the admission history across full windows, ties and a long clock jump" in {
    val request = Register(InstanceId(new UUID(0, 1)))
    var state   = StorageMachine.State(store, limits.copy(operations = 21))
    var history = Map.empty[OperationId, (Long, Result)]

    def queue(): OperationId = {
      val (next, ticket) = state.admit(request)
      state = next
      ticket.toOption.get
    }

    for (time <- (0L until 16L) ++ (30L until 46L)) withClue(s"time $time: ") {
      state = state.at(time)
      val pending = queue()
      val stopped = queue()
      val sent    = queue()
      val (committed, result) = state.commit(sent)
      state = committed.cancel(stopped)._1
      history += pending -> (time, Pending)
      history += stopped -> (time, Rejected(Rejection.Cancelled))
      history += sent    -> (time, result)

      // Three slots per tick, including cancelled and settled operations.
      val kept = history.filter { case (_, (start, _)) => time - start < 7 }
      state.receipts.keySet shouldBe kept.keySet
      if (kept.size == 21) state.admit(request)._2 shouldBe Left(Rejection.Capacity)
      history.foreach { case (id, (start, original)) =>
        val expected =
          if (time - start >= 7) Unknown
          else if (time - start >= 3 && original == Pending) Rejected(Rejection.Expired)
          else original
        state.resolve(id) shouldBe expected
      }
    }
    state.at(52).receipts shouldBe empty
  }

  it should "time out and forget the last possible operation without advancing past it" in {
    val state = StorageMachine.State(store, limits, lastOperation = Long.MaxValue - 1)
    val (pending, ticket) = state.admit(Register(InstanceId(new UUID(0, 1))))
    val expired = pending.at(3)
    expired.resolve(ticket.toOption.get) shouldBe Rejected(Rejection.Expired)
    expired.at(7).receipts shouldBe empty
  }

  /** Reconstruct the expected counts and due candidates from authoritative rows alone. */
  private def check(state: StorageMachine.State): Unit = {
    import StorageMachine.*
    val owned = state.pages.values.collect { case row: Owned => row }
    val keys  = owned.groupBy(_.owner.lease).map { case (lease, rows) => lease -> rows.map(_.owner.page.key).toSet }
    state.usage.renewals shouldBe state.receipts.valuesIterator.count(_.pool == Pool.Renewal)
    state.usage.releases shouldBe state.receipts.valuesIterator.count(_.pool == Pool.Release)
    state.index.ownedCount shouldBe owned.size
    state.index.owners shouldBe keys
    state.index.deadlines.size shouldBe state.pages.size - owned.size + keys.size
    state.index.unclaimed shouldBe state.pages.values.count {
      case _: Rendering | _: Fresh => true
      case _                       => false
    }
    owned.foreach(row => row.byteCount shouldBe row.nodes.valuesIterator.map(_.size).sum)

    val due = state.pages.valuesIterator.flatMap {
      case row: Rendering if row.deadline <= state.now => Some(ExpiryCandidate.Rendering(row.render, row.deadline))
      case row: Fresh if row.deadline <= state.now     => Some(ExpiryCandidate.Fresh(row.page, row.deadline))
      case row: Retained if row.deadline <= state.now  =>
        Some(ExpiryCandidate.Retained(row.page, row.revision, row.deadline))
      case row: Owned =>
        val deadline = state.epochs(row.owner.lease)
        Option.when(deadline <= state.now)(ExpiryCandidate.Owned(row.owner, row.revision, deadline))
      case _ => None
    }.toList
    state.expiredCandidates(32) should contain theSameElementsAs due
    state.expiredCandidates(1).size shouldBe math.min(1, due.size)
  }

  "Page expiry" should "match a full scan after renewal, recovery, key reuse and partial sweeps" in {
    var state = StorageMachine.State(store, limits.copy(renewals = 2, releases = 14))
    def at(time: Long): Unit = {
      state = state.at(time)
      check(state)
    }
    def send(command: Command): Result = withClue(s"$command at ${state.now}: ") {
      val (pending, ticket) = state.admit(command)
      val (next, result)    = pending.commit(ticket.toOption.get)
      state = next
      check(state)
      result
    }
    val leaseA = send(Register(InstanceId(new UUID(0, 1)))).asInstanceOf[Registered].lease
    def reserve(name: String): RenderToken =
      send(Reserve(leaseA, Qsid.of("device", name).viewKey)).asInstanceOf[Reserved].render
    def publish(name: String): PageRef =
      send(Publish(reserve(name), Vector[Byte](1, 2), Millis(6))).asInstanceOf[Published].page

    val keep = KeepFor(Millis(6))
    val leaseB = send(Register(InstanceId(new UUID(0, 2)))).asInstanceOf[Registered].lease
    val first = send(Claim(leaseA, publish("first"), keep)).asInstanceOf[Claimed]
    send(Claim(leaseA, publish("second"), Discard)) shouldBe a[Claimed]
    val moved = send(Claim(leaseB, publish("move"), Discard)).asInstanceOf[Claimed]
    send(Release(moved.owner, keep)) shouldBe Released
    send(Recover(leaseA, moved.owner.page, keep)) shouldBe a[Claimed]
    val held = send(Claim(leaseB, publish("held"), keep)).asInstanceOf[Claimed]
    send(Release(held.owner, keep)) shouldBe Released
    send(Claim(leaseB, publish("third"), Discard)) shouldBe a[Claimed]
    send(Abort(reserve("reuse"))) shouldBe Released
    publish("reuse")
    reserve("unfinished")
    at(3)
    send(Renew(leaseA)) shouldBe Renewed
    val node = Id("1_2")
    val rev = first.revision
    send(Write(first.owner, rev, node, Vector[Byte](1, 2, 3))) shouldBe Changed(rev + 1)
    send(Write(first.owner, rev + 1, node, Vector[Byte](4))) shouldBe Changed(rev + 2)
    send(Delete(first.owner, rev + 2, node)) shouldBe Changed(rev + 3)
    for (time <- List(6L, 9L, 15L)) {
      at(time)
      state.expiredCandidates(32).foreach(c => send(Expire(c)) shouldBe Released)
    }
    state.pages shouldBe empty
  }
}
