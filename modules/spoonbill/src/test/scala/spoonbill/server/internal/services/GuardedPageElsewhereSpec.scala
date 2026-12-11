package spoonbill.server.internal.services

import java.util.concurrent.{CountDownLatch, TimeUnit}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Future, Promise}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.core.security.{DeviceId, SessionId}
import spoonbill.effect.{Effect, Queue}
import spoonbill.server.SessionAccessDenied
import spoonbill.state.{StateManager, StateStorage}

/**
 * A page of a custom guard whose state does not expire, since its view can be
 * elsewhere: the application brought the storage, or the host has registered
 * the page. And pages that follow each other under one id.
 */
class GuardedPageElsewhereSpec extends AnyFlatSpec with Matchers {
  import GuardedPageFixture.*
  import spoonbill.state.javaSerialization.*
  private given Effect[Future] = Effect.futureEffect

  /** A storage of the application that passes every call on to another one. */
  private final class Forwarding(to: StateStorage[Future, Int]) extends StateStorage[Future, Int] {
    def exists(device: DeviceId, session: SessionId): Future[Boolean]           = to.exists(device, session)
    def get(device: DeviceId, session: SessionId): Future[StateManager[Future]] = to.get(device, session)
    def create(device: DeviceId, session: SessionId, state: Int): Future[StateManager[Future]] =
      to.create(device, session, state)
    def remove(device: DeviceId, session: SessionId): Unit = to.remove(device, session)
  }

  for ((name, other) <- List[(String, StateStorage[Future, Int] => StateStorage[Future, Int])](
      "the storage itself" -> identity,
      "a storage that passes every call on to it" -> (new Forwarding(_))
    ))
    "A storage that the application brings" should s"keep the state of a page whose view is at another service, which has $name" in {
      val storage = StateStorage.ephemeral[Future, Int]()
      val renders = new GuardedPageFixture(None, brought = Some(storage))
      val serves  = new GuardedPageFixture(None, brought = Some(other(storage)))
      val page    = renders.render()
      val input   = Queue[Future, String]()
      outcome(serves.attach(page, input)) shouldBe "view"
      serves.close(input)
      renders.advance(11.seconds)
      renders.render()
      outcome(serves.attach(page)) shouldBe "view"
    }

  it should "keep the state of a page that never connects" in {
    val storage = new Memory()
    val f       = new GuardedPageFixture(None, brought = Some(storage))
    val page    = f.render()
    f.advance(1.hour)
    f.render()
    (storage.holds(page), f.sessions.freshPageRecords) shouldBe (true, 0)
    outcome(f.attach(page)) shouldBe "view"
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

  for {
    registers <- List(true, false)
    (time, before) <- List[(String, GuardedPageFixture => Unit)](
      "waits" -> (_ => ()),
      "has waited too long" -> (_.advance(11.seconds)),
      "has expired" -> { f => f.advance(11.seconds); f.render(); () }
    )
  } s"A page under the id of one that $time" should s"have a state of its own (registered=$registers)" in {
    val storage = new Memory()
    val f       = new GuardedPageFixture(Some(storage))
    val page    = f.render()
    before(f)
    if (registers) f.registering = Some(() => Future.unit)
    await(f.rendering(page))
    // A registered page does not expire, and another one has a lifetime of its own.
    f.advance(if (registers) 1.hour else 9.seconds)
    f.render()
    storage.holds(page) shouldBe true
    outcome(f.attach(page)) shouldBe "view"
  }

  for (registers <- List(true, false))
    "A page that takes the id of one whose attach runs" should s"keep its state when that attach is refused (registered=$registers)" in {
      val storage = new Memory()
      val f       = new GuardedPageFixture(Some(storage))
      val page    = f.render()
      val gate    = Promise[Unit]()
      f.opening = () => gate.future
      val before = f.attach(page)
      if (registers) f.registering = Some(() => Future.unit)
      await(f.rendering(page))
      f.registering = None
      gate.failure(new SessionAccessDenied)
      f.worker.drain()
      outcome(before) shouldBe "denied"
      // The refusal gave nothing back: a registered page has no record, and
      // another one has the lifetime of its own render.
      f.sessions.freshPageRecords shouldBe (if (registers) 0 else 1)
      f.opening = () => Future.unit
      f.advance(if (registers) 1.hour else 9.seconds)
      f.render()
      storage.holds(page) shouldBe true
      outcome(f.attach(page)) shouldBe "view"
    }

  for (registers <- List(true, false))
    "A render under the id of a page whose state is being removed" should s"wait for the end of that (registered=$registers)" in {
      val storage  = new Memory()
      val f        = new GuardedPageFixture(Some(storage))
      val page     = f.render()
      val removing = new CountDownLatch(1)
      val release  = new CountDownLatch(1)
      storage.dropping = () => { removing.countDown(); release.await(10, TimeUnit.SECONDS); () }
      f.advance(11.seconds)
      // Each on a thread of its own: both wait. Each keeps what came of it.
      val results = new java.util.concurrent.ConcurrentHashMap[String, String]()
      def thread(name: String)(work: => Any): Thread =
        new Thread(() => { results.put(name, scala.util.Try(work).fold(_.toString, _ => "done")); () })
      val sweeps  = thread("sweep")(f.render())
      val renders = thread("render")(await(f.rendering(page)))
      sweeps.start()
      try {
        removing.await(10, TimeUnit.SECONDS) shouldBe true
        if (registers) f.registering = Some(() => Future.unit)
        renders.start()
        // A render that goes on stores its state now, and loses it to the removal.
        renders.join(500)
      } finally {
        release.countDown()
        List(sweeps, renders).foreach(_.join(10000))
      }
      (results.get("sweep"), results.get("render")) shouldBe ("done", "done")
      storage.holds(page) shouldBe true
      outcome(f.attach(page)) shouldBe "view"
    }

  for (registeredLast <- List(true, false))
    "Two renders of one id that overlap" should s"leave the state and the record of the one that writes last (registered last=$registeredLast)" in {
      val storage = new Memory()
      val f       = new GuardedPageFixture(Some(storage))
      val page    = Qsid.of("guarded-page", "page")
      val writing = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      @volatile var holds = true
      // The write of the first render waits until the second has started.
      storage.putting = () => if (holds) { holds = false; writing.countDown(); release.await(10, TimeUnit.SECONDS); () }
      val results = new java.util.concurrent.ConcurrentHashMap[String, String]()
      def thread(name: String)(work: => Any): Thread =
        new Thread(() => { results.put(name, scala.util.Try(work).fold(_.toString, _ => "done")); () })
      f.registering = Option.when(!registeredLast)(() => Future.unit)
      val first  = thread("first")(await(f.rendering(page)))
      val second = thread("second")(await(f.rendering(page)))
      first.start()
      try {
        writing.await(10, TimeUnit.SECONDS) shouldBe true
        f.registering = Option.when(registeredLast)(() => Future.unit)
        second.start()
        // The second render waits for the step of the first.
        second.join(300)
        second.isAlive shouldBe true
      } finally {
        release.countDown()
        List(first, second).foreach(_.join(10000))
      }
      (results.get("first"), results.get("second")) shouldBe ("done", "done")
      f.registering = None
      f.sessions.freshPageRecords shouldBe (if (registeredLast) 0 else 1)
      f.advance(if (registeredLast) 1.hour else 11.seconds)
      f.render()
      storage.holds(page) shouldBe registeredLast
      outcome(f.attach(page)) shouldBe (if (registeredLast) "view" else "reload")
    }
}
