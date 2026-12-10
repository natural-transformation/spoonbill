package spoonbill.state

import avocet.Id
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
    // While it is set, a load or a write is done, and its answer comes once the promise completes.
    @volatile var answer: Option[Promise[Unit]] = None
    // Runs when a write has begun, before the row is there.
    @volatile var beforeWrite: () => Unit = () => ()

    private def call[A](name: String)(value: => A): Future[A] = synchronized {
      calls :+= name
      Future.successful(value)
    }
    private def answered[A](value: A): Future[A] =
      answer.fold(Future.successful(value))(_.future.map(_ => value)(ExecutionContext.parasitic))
    private def delete(row: String): Future[Unit] = synchronized {
      if (refuses) throw new IllegalStateException("The driver throws")
      val end = Promise[Unit]()
      deletions :+= end
      end.future.map { _ => rows.remove(row); () }(ExecutionContext.parasitic)
    }
    val storage: StateStorage[Future, String] = StateStorage.fromRepository[Future, String](
      repositoryExists = row => call("exists")(rows.contains(row)),
      loadSnapshot = row => call("load")(rows.getOrElse(row, Map.empty)).flatMap(answered)(ExecutionContext.parasitic),
      createSnapshot = (row, snapshot) => {
        beforeWrite()
        call("create") { rows.put(row, snapshot); () }.flatMap(answered)(ExecutionContext.parasitic)
      },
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

  it should "give up the oldest call also when another deletion has made the calls wait again" in {
    val database = new Database
    val view     = database.stored()
    database.remove(view)
    // The first of 16 reads goes on, and starts a deletion. A write and a read
    // come before the other 15 reads find that deletion.
    var later = Option.empty[(Future[StateManager[Future]], Future[Boolean])]
    val first = database.exists(view).map { _ =>
      database.remove(view)
      later = Some((database.create(view, "new"), database.exists(view)))
    }(ExecutionContext.parasitic)
    val reads = List.fill(15)(database.exists(view))
    database.deletions.head.success(())
    await(first)
    val (write, read) = later.get
    reads.map(_.value.exists(_.isFailure)) shouldBe true :: List.fill(14)(false)
    (write.value, read.value) shouldBe (None, None)

    database.deletions.last.success(())
    stateOf(await(write)) shouldBe Some("new")
    database.holds(view) shouldBe Some("new")
    await(read) shouldBe true
  }

  it should "keep a copy of a state that it has stored or loaded" in {
    val database = new Database
    val view     = database.stored()
    await(database.exists(view)) shouldBe true
    stateOf(await(database.get(view))) shouldBe Some("old")
    database.calls shouldBe Vector("create")

    database.remove(view)
    database.deletions.head.failure(new IllegalStateException("The deletion fails"))
    stateOf(await(database.get(view))) shouldBe Some("old")
    await(database.exists(view)) shouldBe true
    stateOf(await(database.get(view))) shouldBe Some("old")
    database.calls shouldBe Vector("create", "load")
  }

  // A call that has gone on does not hold back a deletion that starts later.
  // Whichever is last in the database, the storage then says what is there.
  it should "keep no copy of a state that a deletion took before its write was answered" in {
    val database = new Database
    val view     = database.stored()
    val answer   = Promise[Unit]()
    database.answer = Some(answer)
    val created = database.create(view, "new")
    database.remove(view)
    database.deletions.head.success(())
    database.rows shouldBe empty
    await(database.exists(view)) shouldBe false

    answer.success(())
    await(created)
    await(database.exists(view)) shouldBe false
  }

  it should "keep no copy of a state that a deletion took before its load was answered" in {
    val database = new Database
    val view     = database.stored()
    // A removal drops the copy in memory, and this one leaves the row.
    database.remove(view)
    database.deletions.head.failure(new IllegalStateException("The deletion fails"))
    val answer = Promise[Unit]()
    database.answer = Some(answer)
    val loaded = database.get(view)
    database.remove(view)
    database.deletions.last.success(())

    answer.success(())
    stateOf(await(loaded)) shouldBe Some("old")
    await(database.exists(view)) shouldBe false
  }

  it should "keep no copy of a state that it wrote while a deletion ran" in {
    // The deletion starts when the write has gone on, and before it has written.
    val database = new Database
    val view     = database.stored()
    database.beforeWrite = () => database.remove(view)
    stateOf(await(database.create(view, "new"))) shouldBe Some("new")
    database.holds(view) shouldBe Some("new")

    database.deletions.head.success(())
    database.rows shouldBe empty
    await(database.exists(view)) shouldBe false
  }

  it should "find a state whose write came after the deletion" in {
    val database = new Database
    val view     = database.stored()
    database.beforeWrite = () => { database.remove(view); database.deletions.head.success(()); () }
    await(database.create(view, "new"))
    database.holds(view) shouldBe Some("new")
    await(database.exists(view)) shouldBe true
    stateOf(await(database.get(view))) shouldBe Some("new")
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

  it should "let the waiting calls go on after one that throws a fatal error" in {
    val database = new Database
    val view     = database.stored()
    database.remove(view)
    database.exists(view).map(_ => throw new NoClassDefFoundError("Printed by a test"))(ExecutionContext.parasitic)
    val other = database.exists(view)
    database.deletions.head.success(())
    await(other) shouldBe false
  }

  it should "let a call wait when the one that it pushes out throws a fatal error" in {
    val database = new Database
    val view     = database.stored()
    database.remove(view)
    database.exists(view).recover { case _ => throw new NoClassDefFoundError("Printed by a test") }(ExecutionContext.parasitic)
    val reads = List.fill(15)(database.exists(view))
    val write = database.create(view, "new")
    (write.value, reads.flatMap(_.value)) shouldBe (None, Nil)

    database.deletions.head.success(())
    stateOf(await(write)) shouldBe Some("new")
    database.holds(view) shouldBe Some("new")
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
}
