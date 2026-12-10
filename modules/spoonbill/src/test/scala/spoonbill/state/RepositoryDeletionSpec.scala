package spoonbill.state

import avocet.Id
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.collection.concurrent.TrieMap
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.core.security.{DeviceId, SessionId, ViewKey}
import spoonbill.effect.Effect
import spoonbill.state.javaSerialization.*

/**
 * `StateStorage.fromRepository` starts a deletion and does not wait for it. A
 * call for the same state that comes before the deletion has ended waits for
 * it: otherwise the deletion would end under a view that has loaded the state,
 * or under a page that has just stored it.
 */
class RepositoryDeletionSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future] = Effect.futureEffect

  private def await[A](value: Future[A]): A = Await.result(value, 5.seconds)

  /** A database whose deletions end only when the case ends them. */
  private final class Database(
    key: (DeviceId, SessionId) => String = (device, session) => ViewKey(device, session).value,
    onRemoveError: Throwable => Unit = _ => ()
  ) {
    val rows = TrieMap.empty[String, Map[Id, Array[Byte]]]
    // The calls that have reached the database, the oldest first.
    @volatile var calls = Vector.empty[String]
    // The deletions that have started, the oldest first. A success deletes the row.
    @volatile var deletions = Vector.empty[Promise[Unit]]
    // While it is set, a deletion throws before it starts.
    @volatile var refuses = false

    private def call[A](name: String)(answer: => A): Future[A] = synchronized {
      calls :+= name
      Future.successful(answer)
    }
    private def delete(row: String): Future[Unit] = synchronized {
      if (refuses) throw new IllegalStateException("The driver throws")
      val end = Promise[Unit]()
      deletions :+= end
      end.future.map { _ => rows.remove(row); () }(ExecutionContext.parasitic)
    }
    val storage: StateStorage[Future, String] = StateStorage.fromRepository[Future, String](
      repositoryExists = row => call("exists")(rows.contains(row)),
      loadSnapshot = row => call("load")(rows.getOrElse(row, Map.empty)),
      createSnapshot = (row, snapshot) => call("create") { rows.put(row, snapshot); () },
      writeNode = (row, node, bytes) => call("write") { rows.updateWith(row)(_.map(_.updated(node, bytes))); () },
      deleteNode = (row, node) => call("delete") { rows.updateWith(row)(_.map(_ - node)); () },
      removeRepository = delete,
      onRemoveError = onRemoveError,
      key = key
    )
    private var last = 0

    /** A session whose state is stored, under a view that has not retired. */
    def stored(): Qsid = {
      last += 1
      val view = Qsid.of("device", s"session-$last")
      await(create(view, "old"))
      view
    }
    def create(view: Qsid, state: String): Future[StateManager[Future]] = storage.create(view.deviceId, view.sessionId, state)
    def exists(view: Qsid): Future[Boolean]                             = storage.exists(view.deviceId, view.sessionId)
    def get(view: Qsid): Future[StateManager[Future]]                   = storage.get(view.deviceId, view.sessionId)
    def remove(view: Qsid): Unit                                        = storage.remove(view.deviceId, view.sessionId)

    /** The state that the database holds, as a server reads it after a restart. */
    def holds(view: Qsid): Option[String] = rows.get(key(view.deviceId, view.sessionId)).flatMap { nodes =>
      nodes.get(Id.TopLevel).flatMap(implicitly[StateDeserializer[String]].deserialize)
    }
  }

  private def stateOf(manager: StateManager[Future]): Option[String] = await(manager.read[String](Id.TopLevel))

  "A storage over a repository" should "look for a state only when its deletion has ended" in {
    val database = new Database
    val view     = database.stored()
    database.remove(view)
    val exists = database.exists(view)
    exists.value shouldBe None
    database.calls should not contain "exists"

    database.deletions.head.success(())
    await(exists) shouldBe false
  }

  it should "load a state only when its deletion has ended" in {
    val database = new Database
    val view     = database.stored()
    database.remove(view)
    val loaded = database.get(view)
    loaded.value shouldBe None
    database.calls should not contain "load"

    // No state comes back that the database no longer holds.
    database.deletions.head.success(())
    stateOf(await(loaded)) shouldBe None
  }

  it should "store a new state only when the deletion of the old one has ended" in {
    val database = new Database
    val view     = database.stored()
    database.remove(view)
    val created = database.create(view, "new")
    created.value shouldBe None
    database.holds(view) shouldBe Some("old")

    database.deletions.head.success(())
    stateOf(await(created)) shouldBe Some("new")
    database.holds(view) shouldBe Some("new")
  }

  it should "go on with a state whose deletion failed" in {
    @volatile var reported = Vector.empty[String]
    val database = new Database(onRemoveError = error => reported :+= error.getMessage)
    val view     = database.stored()
    database.remove(view)
    val exists = database.exists(view)
    val loaded = database.get(view)
    (exists.value, loaded.value) shouldBe (None, None)

    database.deletions.head.failure(new IllegalStateException("The deletion fails"))
    await(exists) shouldBe true
    stateOf(await(loaded)) shouldBe Some("old")
    database.holds(view) shouldBe Some("old")
    reported shouldBe Vector("The deletion fails")
  }

  it should "find no state after a deletion that took it and then failed" in {
    // The database commits the deletion, and its answer is lost.
    val database = new Database
    val view     = database.stored()
    database.remove(view)
    val exists = database.exists(view)
    database.rows.clear()
    database.deletions.head.failure(new IllegalStateException("The connection is lost"))
    await(exists) shouldBe false
  }

  it should "let the handler of a failed deletion read the state" in {
    @volatile var found = Option.empty[Boolean]
    lazy val database: Database = new Database(onRemoveError = _ => found = Some(Await.result(database.exists(view), 1.second)))
    lazy val view               = database.stored()
    database.remove(view)
    val exists = database.exists(view)
    database.deletions.head.failure(new IllegalStateException("The deletion fails"))
    found shouldBe Some(true)
    await(exists) shouldBe true
  }

  it should "go on after a failed deletion whose handler throws" in {
    // The handler's error goes to the execution context, which prints it.
    val database = new Database(onRemoveError = _ => throw new IllegalStateException("The handler throws"))
    val view     = database.stored()
    database.remove(view)
    val exists = database.exists(view)
    database.deletions.head.failure(new IllegalStateException("The deletion fails"))
    await(exists) shouldBe true
    await(database.exists(view)) shouldBe true
  }

  it should "wait for no deletion that threw before it started" in {
    val database = new Database
    val view     = database.stored()
    database.refuses = true
    an[IllegalStateException] should be thrownBy database.remove(view)
    await(database.exists(view)) shouldBe true
    stateOf(await(database.get(view))) shouldBe Some("old")
  }

  it should "not wait once the deletion has ended" in {
    val database = new Database
    val view     = database.stored()
    database.remove(view)
    database.deletions.head.success(())
    await(database.exists(view)) shouldBe false
    stateOf(await(database.create(view, "new"))) shouldBe Some("new")
    await(database.exists(view)) shouldBe true
  }

  it should "not wait for the deletion of another state" in {
    val database = new Database
    val (retired, other) = (database.stored(), database.stored())
    database.remove(retired)
    await(database.exists(other)) shouldBe true
    stateOf(await(database.get(other))) shouldBe Some("old")
    stateOf(await(database.create(Qsid.of("device", "third"), "new"))) shouldBe Some("new")
  }

  it should "wait for every deletion of the state, in whatever order they end" in {
    for (order <- List(List(0, 1), List(1, 0))) withClue(s"$order: ") {
      val database = new Database
      val view     = database.stored()
      database.remove(view)
      database.remove(view)
      database.deletions should have size 2
      val created = database.create(view, "new")
      database.deletions(order.head).success(())
      created.value shouldBe None
      database.deletions(order.last).success(())
      stateOf(await(created)) shouldBe Some("new")
      database.holds(view) shouldBe Some("new")
    }
  }

  it should "wait for a deletion that starts before its turn comes" in {
    val database = new Database
    val view     = database.stored()
    database.remove(view)
    // The first call that goes on starts another deletion, before the second one goes on.
    val exists  = database.exists(view).map(_ => database.remove(view))(ExecutionContext.parasitic)
    val created = database.create(view, "new")
    database.deletions.head.success(())
    await(exists)
    database.deletions should have size 2
    created.value shouldBe None
    database.rows shouldBe empty

    database.deletions.last.success(())
    stateOf(await(created)) shouldBe Some("new")
    database.holds(view) shouldBe Some("new")
  }

  it should "give up the oldest call when more than 16 wait" in {
    // A page whose handshakes time out leaves the calls of the earlier ones behind.
    val database = new Database
    val view     = database.stored()
    database.remove(view)
    val calls = List.fill(20)(database.exists(view))
    calls.take(4).map(_.value.exists(_.isFailure)) shouldBe List.fill(4)(true)
    calls.drop(4).map(_.value) shouldBe List.fill(16)(None)
    val other = database.stored()
    await(database.exists(other)) shouldBe true

    database.deletions.head.success(())
    calls.drop(4).map(await) shouldBe List.fill(16)(false)
  }

  it should "let every waiting call go on" in {
    val database = new Database
    val view     = database.stored()
    database.remove(view)
    val waiting = List.fill(3)(database.exists(view))
    all(waiting.map(_.value)) shouldBe None
    database.deletions.head.success(())
    waiting.map(await) shouldBe List(false, false, false)
  }

  it should "wait when the application keeps two sessions under one key" in {
    // With a key of the device alone, the page of a new session replaces the
    // state of the one before, whose deletion can still run.
    val database = new Database(key = (device, _) => device.value)
    database.remove(database.stored())
    val page    = Qsid.of("device", "next")
    val created = database.create(page, "new")
    created.value shouldBe None
    database.deletions.head.success(())
    await(created)
    database.holds(page) shouldBe Some("new")
  }

  "The deletions of a storage" should "hold each call until they have ended, also when many threads use them" in {
    val deletions = new RepositoryDeletions[Future]
    val threads   = Executors.newFixedThreadPool(4)
    val ends      = Executors.newSingleThreadExecutor()
    try {
      val early = new AtomicInteger()
      val done = Future.sequence(List.tabulate(4) { thread =>
        Future {
          for (turn <- 1 to 2000) {
            val key = s"key ${(thread + turn) % 3}"
            val end = Promise[Unit]()
            deletions.start(key, _ => ())(end.future)
            // The deletion has started, so the call waits for it.
            val call = deletions.afterwards(key)(Future.successful(if (!end.isCompleted) early.incrementAndGet()))
            ends.execute(() => { end.success(()); () })
            Await.result(call, 30.seconds)
          }
        }(ExecutionContext.fromExecutor(threads))
      })(using implicitly, ExecutionContext.parasitic)
      Await.result(done, 60.seconds)
      early.get() shouldBe 0
    } finally {
      threads.shutdownNow()
      ends.shutdownNow()
      ()
    }
  }
}
