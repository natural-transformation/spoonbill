package spoonbill.state.ownership

import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.Qsid
import StorageProtocol.*
import RemoteRenderMachine.*

class RemoteRenderMachineSpec extends AnyFlatSpec with Matchers {
  private val store = StoreId(new UUID(0, 1))
  private val lease = Lease(store, InstanceId(new UUID(0, 2)), 1)
  private val page = PageRef(store, Qsid.of("device", "page").viewKey, 1)
  private val other = page.copy(key = Qsid.of("device", "other").viewKey)
  private val reserve = OperationId(store, 2)
  private val publish = OperationId(store, 3)
  private val token = RenderToken(page, reserve, lease)
  private val begin = State.Empty.start(lease, page.key, full = false)
  private val reserving = begin.submit(reserve).get
  private val held = reserving.answer(Result.Reserved(token)).get
  private val publishing = held.submit(publish).get

  "Render cleanup" should "retain only the work owed at each cancellation boundary" in {
    val confirmed = publishing.answer(Result.Published(page)).get
    val cancelled = State.Closed(Rejection.Cancelled)
    for ((state, expected) <- List(
      State.Empty -> None,
      begin -> None,
      reserving -> Some(Cleanup.CancelReserve(lease, page.key, reserve)),
      held -> Some(Cleanup.Abort(token)),
      publishing -> Some(Cleanup.CancelPublish(token, publish)),
      confirmed -> None
    )) {
      state.close(Rejection.Cancelled) shouldBe (cancelled -> expected)
    }
    cancelled.start(lease, page.key, full = false) shouldBe cancelled
    cancelled.close(Rejection.Expired) shouldBe (cancelled -> None)
    cancelled.submit(reserve) shouldBe None
    cancelled.answer(Result.Reserved(token)) shouldBe None
    cancelled.answer(Result.Published(page)) shouldBe None
    State.Empty.start(lease, page.key, full = true) shouldBe State.Closed(Rejection.Capacity)
  }

  it should "keep an exact abort after a rejected publication and drop a rejected reservation" in {
    val refusal = Result.Rejected(Rejection.Expired)
    reserving.answer(refusal) shouldBe Some(begin)
    publishing.answer(refusal) shouldBe Some(held)
  }

  it should "reject a substituted identity, replayed admission or unrelated receipt" in {
    begin.submit(reserve.copy(value = lease.epoch)) shouldBe None
    begin.submit(reserve.copy(store = StoreId(new UUID(0, 3)))) shouldBe None
    held.submit(reserve) shouldBe None
    for (wrong <- List(token.copy(page = other), token.copy(reservation = publish),
                       token.copy(lease = lease.copy(epoch = 2)))) {
      reserving.answer(Result.Reserved(wrong)) shouldBe None
    }
    reserving.answer(Result.Published(page)) shouldBe None
    publishing.answer(Result.Published(other)) shouldBe None
    publishing.answer(Result.Published(page.copy(generation = 2))) shouldBe None
    publishing.answer(Result.Reserved(token)) shouldBe None
  }
}
