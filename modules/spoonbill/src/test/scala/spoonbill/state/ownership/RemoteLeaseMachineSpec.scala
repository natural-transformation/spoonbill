package spoonbill.state.ownership

import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import RemoteLeaseMachine.*
import RemoteLeaseMachine.Event.*
import StorageProtocol.*

class RemoteLeaseMachineSpec extends AnyFlatSpec with Matchers {
  private val store = StoreId(new UUID(1, 2))
  private val other = StoreId(new UUID(3, 4))
  private val instance = InstanceId(new UUID(5, 6))
  private val lease = Lease(store, instance, 7)
  private val lost = Step(State.Stopped, Action.Stop(Some(Rejection.Lost)))

  extension (prior: Step) {
    private def at(now: Long, event: Event): Step = step(prior.state, event, now, budget = 10)
    private def work: Request = prior.action match {
      case Action.Run(request) => request
      case _ => fail(s"Expected a request, got ${prior.action}")
    }
    private def admit(now: Long, id: Long): Step = prior.at(now, Admitted(prior.work, Right(OperationId(store, id))))
    private def reply(now: Long, result: Result): Step = prior.at(now, Answered(prior.work, result))
  }

  private val initial = Step(State.Initial)
  private val start = initial.at(0, Start(instance))
  private val registration = start.admit(1, 7)
  private val active = registration.reply(2, Result.Registered(lease))
  private val renewal = active.at(4, Tick)
  private val submitted = renewal.admit(5, 11)

  "Registration" should "accept only the lease issued for this store, instance and operation" in {
    active.action shouldBe Action.Registered(lease)
    val wrong = List(Lease(other, instance, 7), Lease(store, InstanceId(new UUID(7, 8)), 7), Lease(store, instance, 8))
    for (value <- wrong) registration.reply(2, Result.Registered(value)) shouldBe lost
    for (reason <- List(Rejection.AlreadyActive, Rejection.Capacity))
      registration.reply(2, Result.Rejected(reason)) shouldBe Step(State.Stopped, Action.Stop(Some(reason)))
    registration.reply(10, Result.Registered(lease)) shouldBe lost
  }

  it should "allow one transient admission retry and one same-id commit retry on the original budget" in {
    start.at(1, Failed(start.work, false)) shouldBe lost
    val retry = start.at(1, Failed(start.work, true))
    retry.at(2, Failed(retry.work, true)) shouldBe lost
    val commit = retry.admit(3, 7)
    val replay = commit.at(4, Failed(commit.work, false))
    replay.work.id shouldBe Some(OperationId(store, 7))
    replay.at(5, Failed(replay.work, true)) shouldBe lost
    val resumed = replay.reply(9, Result.Registered(lease))
    resumed.state.current shouldBe Some(lease)
    resumed.at(10, Check) shouldBe lost
  }

  "Renewal" should "reject a foreign or reused operation even after a successful renewal" in {
    val next = submitted.reply(6, Result.Renewed).at(8, Tick)
    for (id <- List(OperationId(other, 12), OperationId(store, 11), OperationId(store, 10)))
      next.at(9, Admitted(next.work, Right(id))) shouldBe lost
    for (result <- List(Result.Pending, Result.Unknown, Result.Registered(lease), Result.Rejected(Rejection.Lost)))
      submitted.reply(6, result) shouldBe lost
  }

  it should "ignore overlapping ticks, duplicate callbacks and a copy of the pending request" in {
    val stale = List(Tick, Admitted(renewal.work, Right(OperationId(store, 12))),
      Answered(registration.work, Result.Registered(lease)), Failed(submitted.work.copy(), false))
    val waiting = stale.foldLeft(submitted) { (prior, event) =>
      val next = prior.at(6, event)
      next.action shouldBe Action.Ignore
      next.state.awaiting(submitted.work) shouldBe true
      next
    }
    val renewed = waiting.at(7, Answered(submitted.work, Result.Renewed))
    val duplicate = renewed.at(8, Answered(submitted.work, Result.Rejected(Rejection.Lost)))
    duplicate.state.current shouldBe Some(lease)
    duplicate.at(10, Check).state.current shouldBe Some(lease)
    duplicate.at(14, Check) shouldBe lost
  }

  it should "keep the old deadline on capacity refusal or an expired command" in {
    val full = renewal.at(5, Admitted(renewal.work, Left(Rejection.Capacity)))
    val expired = submitted.reply(6, Result.Rejected(Rejection.Expired))
    for (prior <- List(full, expired)) {
      prior.state.current shouldBe Some(lease)
      prior.at(9, Tick).work.command shouldBe Command.Renew(lease)
      prior.at(10, Tick) shouldBe lost
    }
  }

  it should "give an unconfirmed renewal another tick without giving its receipt a new budget" in {
    val replay = submitted.at(6, Failed(submitted.work, false))
    val missed = replay.at(7, Failed(replay.work, false))
    missed.state.current shouldBe Some(lease)
    missed.at(10, Tick) shouldBe lost
    val next = missed.at(8, Tick)
    next.work.command shouldBe Command.Renew(lease)
    // Both replies may have been lost after the store actually renewed.
    next.admit(8, 11) shouldBe lost
    val fresh = next.admit(8, 12)
    fresh.reply(10, Result.Renewed) shouldBe lost
    val renewed = fresh.reply(9, Result.Renewed)
    renewed.at(17, Check).state.current shouldBe Some(lease)
    renewed.at(18, Check) shouldBe lost
  }

  it should "never revive an epoch after the previous grant expires or shutdown wins" in {
    val retry = submitted.at(8, Failed(submitted.work, false))
    retry.work.id shouldBe Some(OperationId(store, 11))
    val renewed = retry.reply(9, Result.Renewed)
    renewed.at(13, Check).state.current shouldBe Some(lease)
    renewed.at(14, Check) shouldBe lost
    retry.reply(10, Result.Renewed) shouldBe lost
    for (stop <- List(retry.at(10, Check), retry.at(9, Close))) {
      stop.at(11, Answered(retry.work, Result.Renewed)) shouldBe Step(State.Stopped)
      stop.at(12, Start(instance)) shouldBe Step(State.Stopped)
    }
  }

  "Monotonic samples" should "allow signed wrap and reject a backwards sample inside the budget" in {
    val started = initial.at(Long.MaxValue - 3, Start(instance))
    val wrapped = started.admit(Long.MaxValue, 7).reply(Long.MinValue, Result.Registered(lease))
    wrapped.at(Long.MinValue + 5, Check).state.current shouldBe Some(lease)
    wrapped.at(Long.MinValue + 6, Check) shouldBe lost
    active.at(6, Check).at(5, Tick) shouldBe lost
  }
}
