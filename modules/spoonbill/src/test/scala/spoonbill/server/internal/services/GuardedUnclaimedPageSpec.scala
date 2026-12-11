package spoonbill.server.internal.services

import avocet.Id
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.collection.concurrent.TrieMap
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.effect.{Effect, Queue}
import spoonbill.server.SessionAccessDenied
import spoonbill.state.StateStorage
import spoonbill.state.javaSerialization.*

/**
 * The state of a page of a custom guard that no attach has claimed. A storage
 * that is local to this process loses it at a render after its lifetime, as it
 * loses the state of an unguarded page (see [[UnclaimedPageSpec]]).
 */
class GuardedUnclaimedPageSpec extends AnyFlatSpec with Matchers {
  import GuardedPageFixture.*
  private given Effect[Future] = Effect.futureEffect

  private final class Case(
    val storage: Memory = new Memory(),
    resume: Option[() => Future[Unit]] = None,
    lifetime: FiniteDuration = 10.seconds
  ) {
    val f = new GuardedPageFixture(Some(storage), lifetime, resume)
  }
  private def denied(): Future[Unit] = Future.failed(new SessionAccessDenied)

  "A page of a custom guard that never connects" should "lose its state at a render after its lifetime" in {
    val c = new Case()
    import c.*
    val pages = Vector.fill(3)(f.render())
    // Within the lifetime nothing expires.
    f.advance(10.seconds)
    f.render()
    pages.map(storage.holds) shouldBe Vector(true, true, true)
    f.advance(1.nano)
    val last = f.render()
    pages.map(storage.holds) shouldBe Vector(false, false, false)
    storage.holds(last) shouldBe true
    // Each was stored once, and is gone for good: past the cache of the states whose views have retired.
    storage.created.values.toSet shouldBe Set(1)
    storage.removed shouldBe empty
    f.opened.get() shouldBe 0
  }

  it should "lose it after the idle timeout of a session, whatever that is" in {
    for (lifetime <- List(1.second, 3.minutes)) {
      val c = new Case(lifetime = lifetime)
      import c.*
      val page = f.render()
      f.advance(lifetime)
      f.render()
      storage.holds(page) shouldBe true
      f.advance(1.nano)
      f.render()
      storage.holds(page) shouldBe false
    }
  }

  it should "leave nothing behind, however many there are" in {
    val c = new Case()
    import c.*
    val pages = Vector.fill(250)(f.render())
    f.advance(11.seconds)
    // A render ends at most 100 records.
    val later = Vector.fill(3)(f.render())
    pages.count(storage.holds) shouldBe 0
    f.sessions.freshPageRecords shouldBe later.size
  }

  it should "be told to reload when it connects after that, and its guard is not opened" in {
    val c = new Case()
    import c.*
    val page = f.render()
    f.advance(11.seconds)
    f.render()
    outcome(f.attach(page)) shouldBe "reload"
    (f.opened.get(), f.hasView(page)) shouldBe (0, false)
  }

  it should "get its view when it connects at last and nothing was rendered meanwhile" in {
    val c = new Case()
    import c.*
    val page = f.render()
    f.advance(1.hour)
    outcome(f.attach(page)) shouldBe "view"
    f.hasView(page) shouldBe true
    f.render()
    storage.dropped shouldBe empty
  }

  it should "be told to reload also by a guard that resumes pages, which is not asked" in {
    // Such a guard refuses a page that it has never opened, and a page that is
    // refused connects again and again.
    val c = new Case(resume = Some(() => denied()))
    import c.*
    val page = f.render()
    f.advance(11.seconds)
    f.render()
    // A failed reload comes again.
    for (_ <- 1 to 2) outcome(f.attach(page)) shouldBe "reload"
    (f.opened.get(), f.resumed.get()) shouldBe (0, 0)
    // A page that this server did not render, as after a restart.
    outcome(f.attach(Qsid.of("guarded-page", "another"))) shouldBe "denied"
    f.resumed.get() shouldBe 1
  }

  it should "be told so only while it is among the newest 5000 such pages" in {
    val c = new Case(resume = Some(() => denied()))
    import c.*
    val pages = Vector.fill(5001)(f.render())
    f.advance(11.seconds)
    Vector.fill(51)(f.render())
    pages.count(storage.holds) shouldBe 0
    List(pages(1), pages(5000)).map(page => outcome(f.attach(page))) shouldBe List("reload", "reload")
    f.resumed.get() shouldBe 0
    outcome(f.attach(pages.head)) shouldBe "denied"
    f.resumed.get() shouldBe 1
  }

  it should "keep its state when its host has registered it, since its view can be on another server" in {
    val c = new Case(resume = Some(() => denied()))
    import c.*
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

  it should "not be rendered when its host could not register it" in {
    val c = new Case()
    import c.*
    f.registering = Some(() => Future.failed(new IllegalStateException("not registered")))
    f.rendering(Qsid.of("guarded-page", "page")).value.exists(_.isFailure) shouldBe true
    (f.registered.get(), storage.created.size, f.sessions.freshPageRecords) shouldBe (1, 0, 0)
  }

  it should "leave no record when its state could not be stored" in {
    val c = new Case()
    import c.*
    storage.storing = () => Future.failed(new IllegalStateException("not stored"))
    for (n <- 1 to 3) f.rendering(Qsid.of("guarded-page", s"page-$n")).value.exists(_.isFailure) shouldBe true
    f.sessions.freshPageRecords shouldBe 0
  }

  it should "be told to reload while its state is being removed, without a look into the storage" in {
    val c = new Case()
    import c.*
    val page    = f.render()
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    storage.dropping = () => { entered.countDown(); release.await(10, TimeUnit.SECONDS); () }
    f.advance(11.seconds)
    val rendering = Future(f.render())(ExecutionContext.global)
    try {
      entered.await(10, TimeUnit.SECONDS) shouldBe true
      val reads = storage.reads.get()
      outcome(f.attach(page)) shouldBe "reload"
      storage.reads.get() shouldBe reads
      f.opened.get() shouldBe 0
      // The attach that was told to reload did not touch the state.
      storage.removed shouldBe empty
    } finally release.countDown()
    await(rendering)
    f.sessions.freshPageRecords shouldBe 1
  }

  "A page whose view is there, or that is away from it" should "keep its state, however many pages expire" in {
    val c = new Case(new Memory(capacity = 2))
    import c.*
    val (stays, leaves) = (f.render(), f.render())
    val input           = Queue[Future, String]()
    List(f.attach(stays), f.attach(leaves, input)).map(outcome) shouldBe List("view", "view")
    f.close(input)
    f.hasView(leaves) shouldBe false
    Vector.fill(5)(f.render())
    f.advance(11.seconds)
    f.render()
    storage.dropped.size shouldBe 5
    List(stays, leaves).map(storage.holds) shouldBe List(true, true)
    f.hasView(stays) shouldBe true
    // The page that was away comes back to its state.
    outcome(f.attach(leaves)) shouldBe "view"
  }

  "A page whose guard is opening" should "keep its state, and get its view after a long wait" in {
    val c = new Case()
    import c.*
    val page = f.render()
    val gate = Promise[Unit]()
    f.opening = () => gate.future
    val attach = f.attach(page)
    outcome(attach) shouldBe "waits"
    f.advance(11.seconds)
    f.render()
    storage.holds(page) shouldBe true
    gate.success(())
    f.worker.drain()
    outcome(attach) shouldBe "view"
  }

  "A page whose guard refused to open it" should "connect again within a lifetime of that, as before" in {
    val c = new Case()
    import c.*
    val page = f.render()
    f.opening = () => denied()
    // Every refusal starts the lifetime again: the page is still there.
    for (_ <- 1 to 3) {
      f.advance(9.seconds)
      outcome(f.attach(page)) shouldBe "denied"
      f.render()
    }
    storage.holds(page) shouldBe true
    f.opening = () => Future.unit
    outcome(f.attach(page)) shouldBe "view"
    // The state was never handed to the cache of the retired views.
    storage.removed shouldBe empty
  }

  it should "lose its state at a render after that, like a page that never connected" in {
    val c = new Case()
    import c.*
    val page = f.render()
    f.opening = () => denied()
    outcome(f.attach(page)) shouldBe "denied"
    f.advance(11.seconds)
    f.render()
    storage.holds(page) shouldBe false
    storage.removed shouldBe empty
    outcome(f.attach(page)) shouldBe "reload"
  }

  it should "not be taken by a render while a later attach of it runs" in {
    val c = new Case()
    import c.*
    val page = f.render()
    f.opening = () => denied()
    outcome(f.attach(page)) shouldBe "denied"
    val gate = Promise[Unit]()
    f.opening = () => gate.future
    val again = f.attach(page)
    f.advance(11.seconds)
    f.render()
    gate.success(())
    f.worker.drain()
    outcome(again) shouldBe "view"
  }

  it should "not be opened by another attach before the refused one has given its record back and ended" in {
    val c = new Case()
    import c.*
    val page    = f.render()
    var reads   = 0
    var another = ""
    f.opening = () => denied()
    // The refused attach reads the clock when it takes the record, and when it gives it back.
    f.readingClock = () => {
      reads += 1
      if (reads == 2) {
        f.opening = () => Future.unit
        another = outcome(f.attach(page))
      }
    }
    outcome(f.attach(page)) shouldBe "denied"
    f.readingClock = () => ()
    (reads, another) shouldBe (2, "denied")
    f.sessions.freshPageRecords shouldBe 1
  }

  it should "keep its record when its attach did not get the attachment" in {
    // Every attach is refused at once when a session may not idle at all.
    val c = new Case(lifetime = Duration.Zero)
    import c.*
    val page = f.render()
    outcome(f.attach(page)) shouldBe "denied"
    (f.opened.get(), f.sessions.freshPageRecords) shouldBe (0, 1)
  }

  it should "lose its state also when the storage failed before the guard was opened" in {
    val c = new Case()
    import c.*
    val page = f.render()
    storage.reading = () => Future.failed(new IllegalStateException("the storage failed"))
    outcome(f.attach(page)) shouldBe "failed: the storage failed"
    storage.reading = () => Future.unit
    storage.holds(page) shouldBe true
    f.advance(11.seconds)
    f.render()
    storage.holds(page) shouldBe false
  }

  "A page that its guard refused after it had opened it" should "keep its state as before, like a page whose view has closed" in {
    val c = new Case()
    import c.*
    val page = f.render()
    f.checking = () => denied()
    outcome(f.attach(page)) shouldBe "denied"
    (storage.removed.values.toList, f.sessions.freshPageRecords) shouldBe (List(1), 0)
    f.advance(1.hour)
    f.render()
    storage.dropped shouldBe empty
    f.checking = () => Future.unit
    outcome(f.attach(page)) shouldBe "view"
  }

  "A second attach of a page whose first one runs" should "be refused and change nothing" in {
    val c = new Case()
    import c.*
    val page = f.render()
    val gate = Promise[Unit]()
    f.opening = () => gate.future
    val first = f.attach(page)
    outcome(f.attach(page)) shouldBe "denied"
    f.advance(11.seconds)
    f.render()
    storage.holds(page) shouldBe true
    gate.success(())
    f.worker.drain()
    outcome(first) shouldBe "view"
  }

  "A long poll of a guarded page" should "be told to reload and leave the page as it is" in {
    val c = new Case()
    import c.*
    val page = f.render()
    outcome(f.attach(page, transport = PollAdmissionMachine.Transport.Poll)) shouldBe "reload"
    f.sessions.freshPageRecords shouldBe 1
    outcome(f.attach(page)) shouldBe "view"
    // The poll does not start the lifetime of a page again.
    val polled = f.render()
    f.advance(9.seconds)
    outcome(f.attach(polled, transport = PollAdmissionMachine.Transport.Poll)) shouldBe "reload"
    f.advance(2.seconds)
    f.render()
    storage.holds(polled) shouldBe false
  }

  "A removal that fails" should "be reported, and tried again at a later render" in {
    val c = new Case()
    import c.*
    val page  = f.render()
    val fails = new AtomicInteger(1)
    storage.dropping = () => if (fails.getAndDecrement() > 0) throw new IllegalStateException("not removed")
    f.advance(11.seconds)
    f.render()
    storage.holds(page) shouldBe true
    f.reports.errors.map(_._1).exists(_.contains("Unable to remove the state of an unclaimed page")) shouldBe true
    f.render()
    storage.holds(page) shouldBe false
  }

  "A storage that is not local" should "never be asked to remove the state of an unclaimed page" in {
    val rows    = TrieMap.empty[String, Map[Id, Array[Byte]]]
    val removes = new AtomicInteger()
    val storage = StateStorage.fromRepository[Future, Int](
      repositoryExists = key => Future.successful(rows.contains(key)),
      loadSnapshot = key => Future.successful(rows.getOrElse(key, Map.empty)),
      createSnapshot = (key, snapshot) => Future.successful { rows.put(key, snapshot); () },
      writeNode = (_, _, _) => Future.unit,
      deleteNode = (_, _) => Future.unit,
      removeRepository = key => Future.successful { removes.incrementAndGet(); rows.remove(key); () }
    )
    val f    = new GuardedPageFixture(Some(storage))
    val page = f.render()
    val late = f.render()
    // No record is made that could end.
    f.sessions.freshPageRecords shouldBe 0
    f.opening = () => denied()
    outcome(f.attach(page)) shouldBe "denied"
    f.advance(1.hour)
    f.render()
    (removes.get(), rows.size) shouldBe (0, 3)
    f.opening = () => Future.unit
    outcome(f.attach(late)) shouldBe "view"
  }

  "The storage that a custom guard gets by default" should "lose the states of unclaimed pages too" in {
    val f    = new GuardedPageFixture(None)
    val page = f.render()
    f.sessions.freshPageRecords shouldBe 1
    f.advance(11.seconds)
    f.render()
    f.sessions.freshPageRecords shouldBe 1
    outcome(f.attach(page)) shouldBe "reload"
  }
}
