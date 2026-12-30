package spoonbill.effect.scoped

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import spoonbill.effect.StreamRoutingMachine.{Lane, Phase, Pull, Reader}

final class HubMachineSpec extends AnyFlatSpec with Matchers {
  import HubMachine.{Event, Release, State, initial, step}
  import Event.*

  private val fresh = initial[Int](Capacity.from(2).get)
  private val error = new IllegalStateException("source")
  private def run(events: Event[Int]*): State[Int] = events.foldLeft(fresh) { (state, event) =>
    val decision = step(state, event)
    decision.report shouldBe None
    decision.state
  }

  "Shared failure delivery" should "wait for read exit even after a lane detaches" in {
    val lane = new Lane
    val pull = new Pull
    val waiting = run(Attach(lane), Read(lane, pull), Fail(error), Detach(lane))
    waiting.drained shouldBe false
    step(waiting, Exited(lane, new Pull, Some(error))).state shouldBe waiting
    for (outcome <- List(Some(error), Some(new Exception("unrelated")), None)) {
      val done = step(waiting, Exited(lane, pull, outcome))
      done.release shouldBe Release.Retire
      done.report shouldBe Option.unless(outcome.contains(error))(error)
      step(done.state, Detach(lane)).report shouldBe None
    }
  }

  it should "count only an exit that was offered this failure" in {
    val lane = new Lane
    val pull = new Pull
    val receivingValue = run(Attach(lane), Read(lane, pull), Value(1), Fail(error), Detach(lane))
    step(receivingValue, Exited(lane, pull, Some(error))).report shouldBe Some(error)
  }

  it should "report exactly once if both lanes withdraw without accepting, in either order" in {
    val a, b = new Lane
    val x, y = new Pull
    val failed = run(Attach(a), Attach(b), Read(a, x), Read(b, y), Fail(error))
    for (accepted <- List(None, Some(error))) {
      val actions = List(Detach(a), Detach(b), Exited(a, x, accepted), Exited(b, y, None), Stop)
      for (order <- actions.permutations) {
        val (_, reports) = order.foldLeft((failed, List.empty[Throwable])) { case ((s, seen), event) =>
          val result = step(s, event)
          (result.state, seen ++ result.report)
        }
        reports shouldBe (if (accepted.isEmpty) List(error) else Nil)
      }
    }
  }

  it should "wait for the producer on stop and report a late failure even with no subscribers" in {
    val stopped = step(fresh, Stop)
    stopped.release shouldBe Release.Wait
    val failed = step(stopped.state, Fail(error))
    failed.release shouldBe Release.Withdraw
    failed.report shouldBe Some(error)
    step(failed.state, Fail(error)) shouldBe HubMachine.Decision(failed.state)
    step(failed.state, End) shouldBe HubMachine.Decision(failed.state)
    step(stopped.state, Fail(new StreamCanceled)).report shouldBe None

    val lane = new Lane
    val pull = new Pull
    val pending = run(Attach(lane), Read(lane, pull), Stop)
    val late = step(pending, Fail(error))
    late.report shouldBe None
    step(late.state, Fail(new Exception("duplicate"))) shouldBe HubMachine.Decision(late.state)
    step(late.state, Exited(lane, pull, None)).report shouldBe Some(error)
  }

  "Producer credit and retirement" should "match a full scan through membership changes and terminal drainage" in {
    val random = new scala.util.Random(1)
    for (capacity <- List(1, 2, 8); terminal <- List(End, Fail(error), Stop)) {
      val lanes = Vector.fill(32)(new Lane)
      var state = initial[Int](Capacity.from(capacity).get)
      def send(event: Event[Int]): Unit = {
        state = step(state, event).state
        val route = state.routing
        val endpoints = route.lanes.values
        val expectedRead = route.phase == Phase.Open && route.reader == Reader.Waiting &&
          endpoints.exists(_.pulls.nonEmpty) && endpoints.forall(_.values.size < capacity)
        val ended = route.phase == Phase.Ended || route.phase == Phase.Failed(error)
        val expectedDrain = ended && state.inFlight.isEmpty && endpoints.forall(_.values.isEmpty)
        val (next, answer) = HubMachine.credit(state)
        answer.contains(true) shouldBe expectedRead
        state.drained shouldBe expectedDrain
        state = next
      }
      def consume(lane: Lane): Unit = {
        val pull = new Pull
        send(Read(lane, pull))
        send(Exited(lane, pull, None))
      }
      lanes.foreach(lane => send(Attach(lane)))
      val fast = lanes.head
      for (n <- 1 to capacity) {
        val pull = new Pull
        send(Read(fast, pull))
        send(Value(n))
        send(Exited(fast, pull, None))
      }
      // One full lane still prevents filling a waiting pull. The last
      // freed slot restores credit, including when a lane detaches.
      val waiting = new Pull
      send(Read(fast, waiting))
      random.shuffle(lanes.tail).foreach { lane =>
        if (random.nextBoolean()) consume(lane) else send(Detach(lane))
      }
      state.routing.reader shouldBe Reader.Reading
      send(terminal)
      send(Exited(fast, waiting, None))
      random.shuffle(lanes).foreach { lane =>
        while (state.routing.lanes.get(lane).exists(_.values.nonEmpty)) consume(lane)
        send(Detach(lane))
      }
      state.drained shouldBe (terminal == End || terminal == Fail(error))
    }
  }
}
