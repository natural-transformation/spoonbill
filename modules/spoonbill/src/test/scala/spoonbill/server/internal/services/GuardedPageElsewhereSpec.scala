package spoonbill.server.internal.services

import java.util.concurrent.{CountDownLatch, TimeUnit}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.effect.{Effect, Queue}
import spoonbill.server.SessionAccessDenied
import spoonbill.state.StateStorage

/**
 * A page of a custom guard whose view can be elsewhere: at another service over
 * the same storage, or, when the host has registered the page, on another
 * server. Its state does not expire.
 */
class GuardedPageElsewhereSpec extends AnyFlatSpec with Matchers {
  import GuardedPageFixture.*
  import spoonbill.state.javaSerialization.*
  private given Effect[Future] = Effect.futureEffect

  "A page whose view was at another service over the same storage" should "come back to its state there" in {
    val storage         = StateStorage.ephemeral[Future, Int]()
    val (first, second) = (new GuardedPageFixture(Some(storage)), new GuardedPageFixture(Some(storage)))
    val page            = first.render()
    val input           = Queue[Future, String]()
    outcome(second.attach(page, input)) shouldBe "view"
    second.close(input)
    first.advance(11.seconds)
    first.render()
    outcome(second.attach(page)) shouldBe "view"
  }

  "A page of a storage that two services share" should "keep its state, and leave no record" in {
    val storage         = new Memory()
    val (first, second) = (new GuardedPageFixture(Some(storage)), new GuardedPageFixture(Some(storage)))
    val pages           = Vector.fill(3)(first.render())
    first.advance(11.seconds)
    first.render()
    pages.map(storage.holds) shouldBe Vector(true, true, true)
    first.sessions.freshPageRecords shouldBe 1
    // Either service gives it its view.
    outcome(first.attach(pages(0))) shouldBe "view"
    outcome(second.attach(pages(1))) shouldBe "view"
  }

  it should "keep its state also when the second service was built after its render" in {
    val storage = new Memory()
    val first   = new GuardedPageFixture(Some(storage))
    val page    = first.render()
    val second  = new GuardedPageFixture(Some(storage))
    first.advance(11.seconds)
    first.render()
    storage.holds(page) shouldBe true
    outcome(second.attach(page)) shouldBe "view"
  }

  it should "keep its state also when the second service has no guard" in {
    val storage = new Memory()
    val first   = new GuardedPageFixture(Some(storage))
    val page    = first.render()
    new LongPollingFixture(storage = Some(storage))
    first.advance(11.seconds)
    first.render()
    storage.holds(page) shouldBe true
  }

  "A service over a storage that another one clears" should "not be there before the states of that are gone" in {
    val storage = new Memory()
    val first   = new GuardedPageFixture(Some(storage))
    val page    = first.render()
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    storage.dropping = () => { entered.countDown(); release.await(10, TimeUnit.SECONDS); () }
    first.advance(11.seconds)
    val rendering = Future(first.render())(ExecutionContext.global)
    val started   = new CountDownLatch(1)
    val building = Future {
      entered.await(10, TimeUnit.SECONDS)
      started.countDown()
      new GuardedPageFixture(Some(storage))
    }(ExecutionContext.global)
    try {
      started.await(10, TimeUnit.SECONDS) shouldBe true
      // It would find the state of the page, and the first service then removes it.
      Thread.sleep(200)
      building.isCompleted shouldBe false
    } finally release.countDown()
    await(rendering)
    outcome(await(building).attach(page)) shouldBe "reload"
  }

  "A page that its host has registered" should "keep its state" in {
    val storage = new Memory()
    val f       = new GuardedPageFixture(Some(storage), resume = Some(() => Future.failed(new SessionAccessDenied)))
    f.registering = Some(() => Future.unit)
    val page = f.render()
    // It is registered once and stored once.
    (f.registered.get(), storage.created.values.toList) shouldBe (1, List(1))
    f.sessions.freshPageRecords shouldBe 0
    f.advance(1.hour)
    f.render()
    storage.holds(page) shouldBe true
    outcome(f.attach(page)) shouldBe "view"
  }

  it should "end the other pages that have expired when it is rendered" in {
    val storage = new Memory()
    val f       = new GuardedPageFixture(Some(storage))
    val page    = f.render()
    f.advance(11.seconds)
    f.registering = Some(() => Future.unit)
    val registered = f.render()
    List(page, registered).map(storage.holds) shouldBe List(false, true)
    f.sessions.freshPageRecords shouldBe 0
    outcome(f.attach(page)) shouldBe "reload"
  }

  it should "not be rendered when its host could not register it" in {
    val storage = new Memory()
    val f       = new GuardedPageFixture(Some(storage))
    f.registering = Some(() => Future.failed(new IllegalStateException("not registered")))
    f.rendering(Qsid.of("guarded-page", "page")).value.exists(_.isFailure) shouldBe true
    (f.registered.get(), storage.created.size, f.sessions.freshPageRecords) shouldBe (1, 0, 0)
  }
}
