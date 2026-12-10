package spoonbill.server.internal.services

import avocet.Id
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.collection.concurrent.TrieMap
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Success
import spoonbill.core.security.{DeviceId, SessionId}
import spoonbill.effect.{Effect, Queue}
import spoonbill.state.{StateManager, StateSerializer, StateStorage}
import spoonbill.state.javaSerialization.*

/**
 * The state of an unguarded page that nothing has claimed. A storage that is
 * local to this process loses it at a render after its lifetime; from any
 * other storage this change deletes nothing.
 */
class UnclaimedPageSpec extends AnyFlatSpec with Matchers {
  import LongPollingFixture.*
  private given Effect[Future] = Effect.futureEffect

  private val reload = "[1]"

  /** A repository in memory, under `StateStorage.fromRepository`, whose deletions can be held. */
  private final class Repository(holdDeletions: Boolean) {
    val rows    = TrieMap.empty[String, TrieMap[Id, Array[Byte]]]
    val removes = new AtomicInteger()
    val held    = Promise[Unit]()
    // While it is set, a row cannot be loaded.
    @volatile var failLoads = false
    /** A storage over this repository, as each server has one. */
    def storage(): StateStorage[Future, Int] = StateStorage.fromRepository[Future, Int](
      repositoryExists = key => Future.successful(rows.contains(key)),
      loadSnapshot = key =>
        if (failLoads) Future.failed(new IllegalStateException("the row cannot be loaded"))
        else Future.successful(rows.getOrElse(key, TrieMap.empty).toMap),
      createSnapshot = (key, snapshot) => Future.successful { rows.put(key, TrieMap.from(snapshot)); () },
      writeNode = (key, node, bytes) => Future.successful { rows.getOrElseUpdate(key, TrieMap.empty).put(node, bytes); () },
      deleteNode = (key, node) => Future.successful { rows.get(key).foreach(_.remove(node)); () },
      removeRepository = key => {
        removes.incrementAndGet()
        if (holdDeletions) held.future.map(_ => { rows.remove(key); () })(ExecutionContext.parasitic)
        else Future.successful { rows.remove(key); () }
      }
    )
    def key(page: LongPollingFixture#Page): String = page.qsid.viewKey.value
  }

  /** A storage local to this process, over the default one, that can hold or fail its removal. */
  private final class Local(capacity: Int = 5000) extends StateStorage[Future, Int] {
    @volatile var failReads = false
    // Development mode is one switch for the whole JVM, and a suite beside this
    // one may turn it on: its states go to files that a removal leaves. This
    // storage stays in memory whatever that switch says.
    private val underlying = new StateStorage.DefaultStateStorage[Future, Int](capacity, allowDevMode = false)
    val reads              = new AtomicInteger()
    val removed            = TrieMap.empty[String, Int]
    @volatile var failNext = false
    @volatile var hold: Option[(CountDownLatch, CountDownLatch)] = None // (entered, release)
    // A write that ends only when the case completes this promise.
    @volatile var holdCreate: Option[Promise[Unit]] = None
    override private[spoonbill] def localToProcess: Boolean = true
    def exists(device: DeviceId, session: SessionId): Future[Boolean] = { reads.incrementAndGet(); underlying.exists(device, session) }
    def create(device: DeviceId, session: SessionId, state: Int): Future[StateManager[Future]] =
      holdCreate.fold(underlying.create(device, session, state))(held =>
        held.future.flatMap(_ => underlying.create(device, session, state))(ExecutionContext.parasitic)
      )
    def get(device: DeviceId, session: SessionId): Future[StateManager[Future]] = {
      reads.incrementAndGet()
      if (failReads) Future.failed(new IllegalStateException("the state cannot be read")) else underlying.get(device, session)
    }
    // A removal, or a drop at the expiry: both can be held, can fail, and are counted.
    private def removing(device: DeviceId, session: SessionId)(end: => Unit): Unit = {
      hold.foreach { case (entered, release) => entered.countDown(); release.await(10, TimeUnit.SECONDS) }
      if (failNext) { failNext = false; throw new IllegalStateException("the removal failed") }
      removed.updateWith(s"$device-$session")(count => Some(count.getOrElse(0) + 1))
      end
    }
    def remove(device: DeviceId, session: SessionId): Unit = removing(device, session)(underlying.remove(device, session))
    override private[spoonbill] def drop(device: DeviceId, session: SessionId): Unit =
      removing(device, session)(underlying.drop(device, session))
    def live(device: DeviceId, session: SessionId): Boolean = Await(underlying.exists(device, session))
  }
  private def Await[A](value: Future[A]): A = scala.concurrent.Await.result(value, 5.seconds)

  "A storage that is not local" should "never be asked to delete: not at an expiry, a reload or a failed attach" in {
    val repository = new Repository(holdDeletions = true)
    val f          = new LongPollingFixture(idleTimeout = 10.seconds, storage = Some(repository.storage()))
    val pages      = Vector.fill(3)(f.render())
    f.advance(11.seconds)
    // The next render ends the expired records.
    f.render()
    f.sessions.freshPageRecords shouldBe 1
    // An expired page polls and is told to reload.
    read(await(f.poll(pages.head, 0L))).body shouldBe reload
    // On another server, an attach of a page whose row holds no state is told
    // to reload before it has a view, as for a state that reads as no state.
    val other = new LongPollingFixture(storage = Some(repository.storage()))
    repository.rows.put(repository.key(pages(1)), TrieMap.empty)
    other.webSocket(other.Page(pages(1).qsid, pages(1).id)).value.collect { case Success(SessionStart.Reload()) => true } shouldBe Some(true)
    // And an attach of a page whose row cannot be loaded fails before it has a view.
    repository.failLoads = true
    other.webSocket(other.Page(pages(2).qsid, pages(2).id)).value.exists(_.isFailure) shouldBe true
    repository.failLoads = false
    repository.removes.get() shouldBe 0
    repository.rows.keySet should contain allElementsOf pages.map(repository.key)
  }

  "Two servers with one repository" should "leave the row of a session whose view is on the other server" in {
    val repository = new Repository(holdDeletions = false)
    val first      = new LongPollingFixture(storage = Some(repository.storage()))
    val second     = new LongPollingFixture(storage = Some(repository.storage()))
    val page       = first.render()
    val poll       = first.poll(page, 0L)
    first.hasView(page) shouldBe true
    // A poll of the page reaches the server that has no view of it.
    read(await(second.poll(second.Page(page.qsid, page.id), 0L))).body shouldBe reload
    // The row is intact in the repository itself, and the view on the first server goes on.
    repository.rows.contains(repository.key(page)) shouldBe true
    repository.removes.get() shouldBe 0
    first.hasView(page) shouldBe true
    read(await(poll)).frame shouldBe Some(1L)
  }

  "A storage that is local" should "lose the states of pages that expired, and keep the state of a view" in {
    val storage = new Local(capacity = 2)
    val f       = new LongPollingFixture(idleTimeout = 10.seconds, storage = Some(storage))
    val expired = Vector.fill(5)(f.render())
    val viewed  = f.render()
    // The viewed page applies its first frames and keeps a poll waiting, so
    // that its view lives on while the clock passes the lifetime.
    var seen = 0L
    var poll = f.poll(viewed, seen)
    def keepPolling(): Unit =
      while (poll.isCompleted) {
        read(await(poll)).frame.foreach(frame => seen = frame)
        poll = f.poll(viewed, seen)
      }
    keepPolling()
    for (_ <- 1 to 11) { f.advance(1.second); keepPolling() }
    f.hasView(viewed) shouldBe true
    f.render()
    // The expired states are dropped for good, past the for-deletion cache.
    expired.map(page => storage.live(page.qsid.deviceId, page.qsid.sessionId)) shouldBe Vector.fill(5)(false)
    storage.live(viewed.qsid.deviceId, viewed.qsid.sessionId) shouldBe true
    storage.removed.keySet should not contain s"${viewed.qsid.deviceId}-${viewed.qsid.sessionId}"
  }

  it should "keep the state of a WebSocket page that is away while more pages expire than the for-deletion cache holds" in {
    // The default storage with a for-deletion cache of 2, so that 3 expired pages would be enough.
    val storage = new StateStorage.DefaultStateStorage[Future, Int](2, allowDevMode = false)
    val f       = new LongPollingFixture(idleTimeout = 10.seconds, storage = Some(storage))
    val page    = f.render()
    val input   = Queue[Future, String]()
    f.webSocket(page, input).value.exists(_.isSuccess) shouldBe true
    // The socket closes (a laptop sleeps): the view retires and its state goes to the for-deletion cache.
    await(input.close())
    f.worker.drain()
    f.hasView(page) shouldBe false
    // Meanwhile pages are rendered that never connect. They expire, and a later render cleans up.
    Vector.fill(3)(f.render())
    f.advance(11.seconds)
    f.render()
    f.webSocket(page).value match {
      case Some(scala.util.Success(SessionStart.Attached(_, release))) => await(release())
      case other                                                       => fail(s"The page that came back got $other")
    }
  }

  it should "tell a WebSocket page that first connects after the cleanup of its record to reload" in {
    val storage = new StateStorage.DefaultStateStorage[Future, Int](5000, allowDevMode = false)
    val f       = new LongPollingFixture(idleTimeout = 10.seconds, storage = Some(storage))
    val page    = f.render()
    f.advance(11.seconds)
    f.render()
    f.webSocket(page).value match {
      case Some(scala.util.Success(SessionStart.Reload())) => ()
      case other                                          => fail(s"A late first attach got $other")
    }
  }

  it should "refuse a claim while a removal runs, without reading the storage" in {
    val storage = new Local()
    val f       = new LongPollingFixture(idleTimeout = 10.seconds, storage = Some(storage))
    val page    = f.render()
    f.advance(11.seconds)
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    storage.hold = Some(entered -> release)
    // A render ends the record and removes its state. The removal is held.
    val rendering = Future(f.render())(ExecutionContext.global)
    entered.await(10, TimeUnit.SECONDS) shouldBe true
    storage.hold = None
    val reads = storage.reads.get()
    // A WebSocket takes a record at any age, so only the fence keeps it away
    // from a state whose removal runs. A poll of an expired record is told to
    // reload anyway.
    f.webSocket(page).value match {
      case Some(scala.util.Success(SessionStart.Reload())) => ()
      case other                                          => fail(s"The WebSocket attach got $other")
    }
    read(await(f.poll(page, 0L))).body shouldBe reload
    storage.reads.get() shouldBe reads
    release.countDown()
    await(rendering)
  }

  it should "report a removal that fails, keep its record, and remove the state at the next render" in {
    val storage = new Local()
    val f       = new LongPollingFixture(idleTimeout = 10.seconds, storage = Some(storage))
    val page    = f.render()
    f.advance(11.seconds)
    storage.failNext = true
    f.render()
    f.reports.errors.map(_._1).exists(_.contains("Unable to remove the state of an unclaimed page")) shouldBe true
    storage.removed.get(s"${page.qsid.deviceId}-${page.qsid.sessionId}") shouldBe None
    f.render()
    storage.removed.get(s"${page.qsid.deviceId}-${page.qsid.sessionId}") shouldBe Some(1)
  }

  it should "leave no reservation when the storage fails, also when it throws before it returns an effect" in {
    // The review at b6194262: fromRepository calls the serializer while it
    // builds its effect, so one that throws throws out of create itself.
    val rows = TrieMap.empty[String, Map[Id, Array[Byte]]]
    @volatile var writes: String = "fail"
    val serializer = new StateSerializer[Int] {
      def serialize(value: Int): Array[Byte] =
        if (writes == "throw") throw new IllegalStateException("the serializer threw")
        else implicitly[StateSerializer[Int]].serialize(value)
    }
    val storage = StateStorage.fromRepository[Future, Int](
      repositoryExists = key => Future.successful(rows.contains(key)),
      loadSnapshot = key => Future.successful(rows.getOrElse(key, Map.empty)),
      createSnapshot = (key, snapshot) =>
        writes match {
          case "fail"     => Future.failed(new IllegalStateException("the database is down"))
          case "callback" => throw new IllegalStateException("the database driver threw")
          case _          => Future.successful { rows.put(key, snapshot); () }
        },
      writeNode = (key, node, bytes) => Future.successful { rows.updateWith(key)(_.map(_.updated(node, bytes))); () },
      deleteNode = (_, _) => Future.unit,
      removeRepository = key => Future.successful { rows.remove(key); () }
    )(using summon[Effect[Future]], serializer)
    val f = new LongPollingFixture(idleTimeout = 10.seconds, storage = Some(storage))
    def renderFails(): Unit = {
      val rendered = f.sessions.initAppState(
        spoonbill.Qsid.of("long-polling", java.util.UUID.randomUUID().toString),
        spoonbill.web.Request(spoonbill.web.Request.Method.Get, spoonbill.web.PathAndQuery.Root, Nil, None, ())
      )
      f.worker.drain()
      rendered.value.exists(_.isFailure) shouldBe true
    }
    for (mode <- List("fail", "callback", "throw")) {
      writes = mode
      for (_ <- 1 to 10) renderFails()
      withClue(s"after writes that $mode: ")(f.sessions.freshPageRecords shouldBe 0)
    }
    // Later the writes succeed: the expiry and an attach leave nothing behind.
    writes = "ok"
    f.advance(2.minutes)
    val page = f.render()
    read(await(f.poll(page, 0L))).frame shouldBe Some(1L)
    f.sessions.freshPageRecords shouldBe 0
  }

  /** A render whose write ends only when the returned promise is completed, and its page. */
  private def slowRender(f: LongPollingFixture, storage: Local): (f.Page, Promise[Unit], Future[Int]) = {
    val page  = f.Page(spoonbill.Qsid.of("long-polling", java.util.UUID.randomUUID().toString))
    val write = Promise[Unit]()
    storage.holdCreate = Some(write)
    val rendering = f.sessions.initAppState(
      page.qsid,
      spoonbill.web.Request(spoonbill.web.Request.Method.Get, spoonbill.web.PathAndQuery.Root, Nil, None, ())
    )
    f.worker.drain()
    storage.holdCreate = None
    (page, write, rendering)
  }

  it should "keep the record of a write that ends after a sweep, so that its page gets its view" in {
    // The review at fe313e1a, finding 2: the write takes longer than the
    // lifetime of a record, and another render sweeps meanwhile.
    val storage                 = new Local()
    val f                       = new LongPollingFixture(idleTimeout = 10.seconds, storage = Some(storage))
    val (page, write, rendering) = slowRender(f, storage)
    f.advance(11.seconds)
    f.render()
    write.success(())
    f.worker.drain()
    Await(rendering)
    storage.live(page.qsid.deviceId, page.qsid.sessionId) shouldBe true
    // The page reaches the browser only now, and its first poll gets its view.
    read(await(f.poll(page, 0L))).frame shouldBe Some(1L)
  }

  it should "remove the state of a write that ended after a sweep, once its own lifetime is over" in {
    val storage                 = new Local()
    val f                       = new LongPollingFixture(idleTimeout = 10.seconds, storage = Some(storage))
    val (page, write, rendering) = slowRender(f, storage)
    f.advance(11.seconds)
    f.render()
    write.success(())
    f.worker.drain()
    Await(rendering)
    // Its page never connects: a render after its lifetime removes its state.
    f.advance(11.seconds)
    f.render()
    storage.live(page.qsid.deviceId, page.qsid.sessionId) shouldBe false
  }

  it should "step every record of a batch when the report of a failed removal throws" in {
    val storage = new Local()
    val f       = new LongPollingFixture(idleTimeout = 10.seconds, storage = Some(storage))
    val first   = f.render()
    val second  = f.render()
    def key(page: f.Page) = s"${page.qsid.deviceId}-${page.qsid.sessionId}"
    f.advance(11.seconds)
    // The oldest record goes first: its removal fails, and so does its report.
    storage.failNext = true
    f.reports.failing = true
    f.render()
    f.reports.failing = false
    // The rest of the batch went on.
    storage.removed.get(key(second)) shouldBe Some(1)
    storage.live(second.qsid.deviceId, second.qsid.sessionId) shouldBe false
    // The first record came back, and the next render removes its state.
    storage.removed.get(key(first)) shouldBe None
    f.render()
    storage.removed.get(key(first)) shouldBe Some(1)
  }

  it should "fail an attach with its own error when the removal after it fails too" in {
    val storage = new Local()
    val f       = new LongPollingFixture(storage = Some(storage))
    val page    = f.render()
    storage.failReads = true
    storage.failNext = true
    val attach = f.webSocket(page)
    attach.value.flatMap(_.failed.toOption).map(_.getMessage) shouldBe Some("the state cannot be read")
    f.reports.errors.map(_._1) should contain("Legacy session cleanup failed")
  }

  it should "lose the state of a page whose attach failed before it had a view" in {
    val storage = new Local()
    val f       = new LongPollingFixture(storage = Some(storage))
    val page    = f.render()
    storage.failReads = true
    f.webSocket(page).value.exists(_.isFailure) shouldBe true
    storage.removed.get(s"${page.qsid.deviceId}-${page.qsid.sessionId}") shouldBe Some(1)
  }
}
