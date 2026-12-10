package spoonbill.server.internal.services

import java.io.IOException
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.Promise
import scala.util.Success
import spoonbill.Metrics

/**
 * An unguarded attach never builds a state. When the stored state of its
 * session is missing, the page is told to reload: it loads again, is rendered
 * from its own address, and stores a new state. ADR 0006 records the decision
 * and its cost. `UnreadableStateReloadSpec` has the cases of a state that is
 * there and reads as no state.
 */
class MissingStateReloadSpec extends AnyFlatSpec with Matchers {
  import StoredStateFixture.{*, given}

  "A page rendered on a route whose stored state is gone" should "be told to reload at its first attach" in {
    val repository = new Repository
    val fixture    = new Fixture(Some(repository.storage))
    val before     = Metrics.MissingStateReloads.get
    fixture.render("/orders/42") shouldBe "order 42"
    // The row is deleted before the page connects: by another server, or by a
    // cleanup of the repository.
    repository.storage.remove(fixture.qsid.deviceId, fixture.qsid.sessionId)
    repository.rows shouldBe empty

    val start = fixture.attach()
    withClue(start.value)(isReload(start) shouldBe true)
    fixture.registered shouldBe false
    // The state loader ran once, for the render. No state was built for the
    // bridge request, which matches no route: it would be the home page.
    fixture.loads.get() shouldBe 1
    repository.rows shouldBe empty
    fixture.reporter.reloads shouldBe 1
    fixture.reporter.missingStates shouldBe 1
    Metrics.MissingStateReloads.get - before should be >= 1L
  }

  it should "be told to reload, and its input released, when the reporter throws" in {
    val reporter = new Recording(_.startsWith("State is missing for"))
    val fixture  = new Fixture(Some(new Repository().storage), reporter = reporter)
    val input    = new Input()
    val start    = fixture.attach(input)
    withClue(start.value)(isReload(start) shouldBe true)
    input.cancels.get() shouldBe 1
    reporter.missingStates shouldBe 1
  }

  "A WebSocket page whose socket closed" should "reload at its reconnect when a repository holds its state" in {
    val repository = new Repository
    val fixture    = new Fixture(Some(repository.storage))
    fixture.render("/orders/42")
    fixture.attach().value match {
      case Some(Success(SessionStart.Attached(_, release))) =>
        await(release())
        fixture.worker.drain()
      case other => fail(s"The first attach got no view: $other")
    }
    // The retirement of the view deleted the row.
    fixture.registered shouldBe false
    repository.rows shouldBe empty

    isReload(fixture.attach()) shouldBe true
    fixture.reporter.reloads shouldBe 1
  }

  /** A page whose view has retired, over a repository that has not ended the deletion of its state. */
  private def retiring(repository: Repository, deletion: Promise[Unit]): Fixture = {
    val fixture = new Fixture(Some(repository.storage))
    repository.deletion = Some(deletion)
    fixture.render("/orders/42")
    fixture.attach().value match {
      case Some(Success(SessionStart.Attached(_, release))) =>
        await(release())
        fixture.worker.drain()
      case other => fail(s"The first attach got no view: $other")
    }
    // The retirement has started the deletion of the row, which has not ended.
    fixture.registered shouldBe false
    repository.rows should not be empty
    fixture
  }

  it should "wait at its reconnect for a deletion of its state that has not ended" in {
    // Without the wait it would get a view over a row that is about to go.
    val repository = new Repository
    val deletion   = Promise[Unit]()
    val fixture    = retiring(repository, deletion)
    val reconnect  = fixture.attach()
    reconnect.value shouldBe None
    fixture.registered shouldBe false

    deletion.success(())
    fixture.worker.drain()
    withClue(reconnect.value)(isReload(reconnect) shouldBe true)
    fixture.registered shouldBe false
    fixture.reporter.missingStates shouldBe 1
  }

  it should "keep only its newest reconnects while a deletion of its state does not end" in {
    // A page whose handshake times out connects again, and the attach of the
    // handshake before goes on waiting.
    val repository = new Repository
    val deletion   = Promise[Unit]()
    val fixture    = retiring(repository, deletion)
    val reconnects = List.fill(40)(fixture.attach())
    reconnects.count(_.value.isEmpty) shouldBe 16
    reconnects.last.value shouldBe None

    deletion.success(())
    fixture.worker.drain()
    withClue(reconnects.last.value)(isReload(reconnects.last) shouldBe true)
    fixture.registered shouldBe false
  }

  it should "go on from its state after a deletion that failed" in {
    val repository = new Repository
    val deletion   = Promise[Unit]()
    val fixture    = retiring(repository, deletion)
    val reconnect  = fixture.attach()
    reconnect.value shouldBe None
    deletion.failure(new IOException("The deletion fails"))
    fixture.worker.drain()
    reconnect.value match {
      case Some(Success(SessionStart.Attached(_, _))) => fixture.viewState shouldBe Some("order 42")
      case other                                      => fail(s"The reconnect got no view: $other")
    }
    repository.rows should not be empty
    fixture.reporter.reloads shouldBe 0
  }

  it should "go on from its state with the default storage" in {
    val fixture = new Fixture()
    fixture.render("/orders/42")
    fixture.attach().value match {
      case Some(Success(SessionStart.Attached(_, release))) =>
        await(release())
        fixture.worker.drain()
      case other => fail(s"The first attach got no view: $other")
    }
    fixture.registered shouldBe false

    fixture.attach().value match {
      case Some(Success(SessionStart.Attached(_, _))) => fixture.viewState shouldBe Some("order 42")
      case other                                      => fail(s"The reconnect got no view: $other")
    }
    fixture.reporter.reloads shouldBe 0
  }

  "Two attaches of a session without a stored state" should "both be told to reload, and store nothing" in {
    val repository = new Repository
    val fixture    = new Fixture(Some(repository.storage))
    val first      = fixture.startAttach()
    val second     = fixture.startAttach()
    fixture.worker.drain()
    isReload(first) shouldBe true
    isReload(second) shouldBe true
    repository.rows shouldBe empty
    fixture.registered shouldBe false
    fixture.loads.get() shouldBe 0
    fixture.reporter.reloads shouldBe 2
  }

  "An attach that finds its state" should "not count as a reload for a missing state" in {
    val fixture = new Fixture()
    fixture.render("/orders/7")
    fixture.attach().value match {
      case Some(Success(SessionStart.Attached(_, _))) => fixture.viewState shouldBe Some("order 7")
      case other                                      => fail(s"The attach got no view: $other")
    }
    fixture.reporter.reloads shouldBe 0
    fixture.reporter.missingStates shouldBe 0
  }

  "A WebSocket whose session has a poll's view" should "be refused when its input does not close" in {
    // The page of a refused socket is told to reload too. The input of an
    // adapter can throw at its cancel, which leaves no effect to recover.
    val fixture = new Fixture()
    fixture.render("/orders/7")
    fixture.poll().value match {
      case Some(Success(SessionStart.Owned(_, _))) => succeed
      case other                                   => fail(s"The poll got no view: $other")
    }
    val input = new Input(Some(() => throw new IllegalStateException("The input does not close")))
    fixture.attach(input).value shouldBe Some(Success(SessionStart.Refused()))
    input.cancels.get() shouldBe 1
  }

  "A reload of another cause" should "not count as a reload for a missing state" in {
    // A poll of a page that this server did not render: it has no fresh-page
    // record, and is told to reload before the storage is asked.
    val fixture = new Fixture()
    isReload(fixture.poll()) shouldBe true
    fixture.reporter.reloads shouldBe 1
    fixture.reporter.missingStates shouldBe 0
  }
}
