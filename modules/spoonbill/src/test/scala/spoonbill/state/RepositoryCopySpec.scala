package spoonbill.state

import avocet.Id
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Future, Promise}
import spoonbill.effect.Effect
import spoonbill.state.javaSerialization.*

/**
 * `StateStorage.fromRepository` keeps a copy of a state in memory. A deletion
 * or a cancelled write leaves no wrong copy there. Without them the storage
 * does what it did in 14.0.0.
 */
class RepositoryCopySpec extends AnyFlatSpec with Matchers {
  /** A repository with the state "old". */
  private def stored(): RepositorySteps = {
    val steps = new RepositorySteps
    steps.settled(steps.create("old"))
    steps
  }

  "A storage over a repository" should "keep no copy of a load that a write has passed" in {
    for (loadFirst <- List(true, false)) withClue(s"The load is answered first: $loadFirst. ") {
      val steps   = stored()
      val created = steps.create("new")
      val write   = steps.calls.head
      steps.remove()
      steps.calls.last.fail()
      // The write has not taken effect, and the load finds the old state.
      val loaded = steps.get()
      val load   = steps.calls.last
      load.land()
      if (loadFirst) { load.answer(); write.answer() }
      else { write.answer(); load.answer() }
      RepositorySteps.stateOf(loaded.value.get.get) shouldBe Some("old")
      created.isCompleted shouldBe true
      steps.row shouldBe Some("new")
      steps.found() shouldBe Some("new")
    }
  }

  it should "keep no copy from before a write that took effect and then failed" in {
    val steps   = stored()
    val created = steps.create("new")
    val write   = steps.calls.head
    steps.remove()
    steps.calls.last.fail()
    val loaded = steps.get()
    steps.calls.last.answer()
    RepositorySteps.stateOf(loaded.value.get.get) shouldBe Some("old")
    write.land()
    write.fail()
    created.value.exists(_.isFailure) shouldBe true
    steps.row shouldBe Some("new")
    steps.found() shouldBe Some("new")
  }

  it should "keep the copy of a new state when a load of the one before it ends" in {
    val steps = stored()
    steps.restart()
    val loaded = steps.get()
    val load   = steps.calls.head
    load.land()
    steps.remove()
    steps.calls.last.answer()
    val replacement = steps.create("new")
    steps.calls.last.answer()
    load.answer()
    RepositorySteps.stateOf(steps.settled(loaded)) shouldBe Some("old")
    steps.found() shouldBe Some("new")

    val manager = steps.settled(replacement)
    steps.settled(manager.write(Id.TopLevel, "updated"))
    steps.row shouldBe Some("updated")
    steps.found() shouldBe Some("updated")
  }

  // Without a deletion the storage does what it did in 14.0.0.
  it should "find what its manager writes into a state that was not there" in {
    val steps   = new RepositorySteps
    val manager = steps.settled(steps.get())
    steps.settled(manager.write(Id.TopLevel, "first"))
    steps.found() shouldBe Some("first")
    steps.settled(manager.write(Id.TopLevel, "updated"))
    steps.found() shouldBe Some("updated")
  }

  it should "find what its manager writes after a new write has failed" in {
    val steps   = new RepositorySteps
    val manager = steps.settled(steps.create("original"))
    steps.create("new")
    steps.calls.head.fail()
    steps.found() shouldBe Some("original")
    steps.settled(manager.write(Id.TopLevel, "updated"))
    steps.found() shouldBe Some("updated")
  }

  /**
   * A cancel, as on Cats Effect 2 and Monix: the end of a call comes when the
   * case says so, also before the call has arrived or while it goes on.
   */
  private final class CancelEffect extends Effect[Future] {
    var holdsArrivals = false
    var holdsEnds     = false
    var arrivals      = Vector.empty[() => Unit]
    var ends          = Vector.empty[() => Unit]
    export Effect.futureEffect.{
      blocking, delay, fail, flatMap, fork, fromTry, map, never, promiseF, pure, recover, recoverF, run, runAsync,
      sequence, start, toFuture, uncancelable, unit
    }
    def promise[A](register: (Either[Throwable, A] => Unit) => Unit): Future[A] =
      if (!holdsArrivals) Effect.futureEffect.promise(register)
      else {
        val result = Promise[A]()
        arrivals :+= (() => register(value => result.complete(value.toTry)))
        result.future
      }
    override def guarantee[A](task: Future[A])(finalizer: => Future[Unit]): Future[A] =
      if (!holdsEnds) Effect.futureEffect.guarantee(task)(finalizer)
      else {
        ends :+= (() => { finalizer; () })
        task
      }
  }

  "A call that is cancelled before it arrives" should "take no place from one that waits" in {
    val effect = new CancelEffect
    val steps  = new RepositorySteps(effect)
    steps.remove()
    val waiting = steps.exists()
    effect.holdsArrivals = true
    effect.holdsEnds = true
    List.fill(20)(steps.exists())
    effect.holdsArrivals = false
    effect.holdsEnds = false
    effect.ends.foreach(_())
    effect.arrivals.foreach(_())
    effect.arrivals should have size 20
    waiting.value shouldBe None
    steps.settled(waiting) shouldBe false
  }

  "A write that is cancelled and goes on" should "leave no copy from before it" in {
    for (deletion <- List(true, false)) withClue(s"A deletion runs meanwhile, and fails: $deletion. ") {
      val effect = new CancelEffect
      val steps  = new RepositorySteps(effect)
      steps.settled(steps.create("old"))
      effect.holdsEnds = true
      steps.create("new")
      effect.holdsEnds = false
      val write = steps.calls.head
      if (deletion) {
        steps.remove()
        steps.calls.last.fail()
      }
      effect.ends.foreach(_())
      val found = steps.get()
      steps.calls.filterNot(_ eq write).foreach(_.answer())
      RepositorySteps.stateOf(found.value.get.get) shouldBe Some("old")

      write.answer()
      steps.row shouldBe Some("new")
      steps.found() shouldBe Some("new")
    }
  }
}
