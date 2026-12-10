package spoonbill.server.internal.services

import avocet.Id
import java.io.{IOException, InvalidObjectException}
import java.nio.charset.StandardCharsets.UTF_8
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Future, Promise}
import scala.util.{Failure, Success}
import spoonbill.state.javaSerialization
import spoonbill.state.javaSerialization.*

/**
 * A stored state that is there and reads as no state, as the Java codec
 * answers for a stream whose serial version changed, is answered like a
 * missing one (ADR 0006): the page is told to reload. A read that throws
 * stays an error.
 */
class UnreadableStateReloadSpec extends AnyFlatSpec with Matchers {
  import StoredStateFixture.{*, given}

  /** A page rendered by one server, and a server after a restart over the same repository. */
  private def restartedWith(
    stream: Option[Array[Byte]],
    down: Boolean = false,
    reporter: Recording = new Recording
  ): (Repository, Fixture) = {
    val repository = new Repository
    val rendered   = new Fixture(Some(repository.storage))
    rendered.render("/orders/42") shouldBe "order 42"
    stream.foreach(repository.replaceState)
    repository.down = down
    (repository, new Fixture(Some(repository.newStorage()), rendered.qsid, reporter))
  }

  "A page whose stored state cannot be read" should "be told to reload when it connects after a restart" in {
    // A release changed the serial version of the state's class: the row
    // holds a stream that the codec of this release answers with no state.
    val stream = UnreadableStateReloadSpec.streamOfAChangedClass()
    javaSerialization.deserializer[String].deserialize(stream) shouldBe None
    val (repository, restarted) = restartedWith(Some(stream))

    val start = restarted.attach()
    withClue(start.value)(isReload(start) shouldBe true)
    restarted.registered shouldBe false
    // No state was built for the bridge request.
    restarted.loads.get() shouldBe 0
    restarted.reporter.unreadable shouldBe 1
    restarted.reporter.missingStates shouldBe 0
    restarted.reporter.errors shouldBe empty
    // The row stays: one read does not delete from a storage that servers may share.
    repository.rows.values.toList.map(_.get(Id.TopLevel).map(_.toSeq)) shouldBe List(Some(stream.toSeq))
  }

  it should "leave no copy of its state in the memory of the server" in {
    val (repository, restarted) = restartedWith(Some(UnreadableStateReloadSpec.streamOfAChangedClass()))
    isReload(restarted.attach()) shouldBe true
    // The repository expires the row, which held the only copy now. A copy in
    // the storage's cache would still be found, and never leave: the page has
    // a new session, so no view of this one ever retires.
    repository.rows.clear()
    await(restarted.storage.get.exists(restarted.qsid.deviceId, restarted.qsid.sessionId)) shouldBe false
  }

  it should "be told to reload at its first poll" in {
    val spoiled = new SpoiledReads(new Repository().storage)
    val fixture = new Fixture(Some(spoiled))
    fixture.render("/orders/42")
    spoiled.spoiled = true

    val start = fixture.poll()
    withClue(start.value)(isReload(start) shouldBe true)
    fixture.registered shouldBe false
    fixture.loads.get() shouldBe 1
    fixture.reporter.unreadable shouldBe 1
    fixture.reporter.missingStates shouldBe 0
  }

  it should "be told to reload at an attach that waited for the one that read it" in {
    val (repository, restarted) = restartedWith(Some(UnreadableStateReloadSpec.streamOfAChangedClass()))
    // The first attach waits for its snapshot, so the second one waits in the
    // table of views for the outcome of the first.
    val loaded = Promise[Unit]()
    repository.gate = Some(loaded)
    val first = restarted.startAttach()
    restarted.worker.drain()
    val second = restarted.startAttach()
    restarted.worker.drain()
    (first.value, second.value) shouldBe ((None, None))
    restarted.reporter.creates shouldBe 1

    loaded.success(())
    restarted.worker.drain()
    withClue(first.value)(isReload(first) shouldBe true)
    withClue(second.value)(isReload(second) shouldBe true)
    // One read for both.
    restarted.reporter.creates shouldBe 1
    restarted.registered shouldBe false
    restarted.loads.get() shouldBe 0
    restarted.reporter.unreadable shouldBe 2
    restarted.reporter.errors shouldBe empty
  }

  it should "get its view at a later attach that can read the state" in {
    // The answer to the first attach leaves the table of views with it: it
    // must not answer a later one, which reads the state again.
    val spoiled = new SpoiledReads(new Repository().storage)
    val fixture = new Fixture(Some(spoiled))
    fixture.render("/orders/42")
    spoiled.spoiled = true
    isReload(fixture.attach()) shouldBe true
    spoiled.spoiled = false
    fixture.attach().value match {
      case Some(Success(SessionStart.Attached(_, _))) => fixture.viewState shouldBe Some("order 42")
      case other                                      => fail(s"The later attach got no view: $other")
    }
    fixture.reporter.creates shouldBe 2
  }

  it should "be told to reload, and its input released, when the reporter throws and the input does not close" in {
    // The warning, and the error of an input that does not close, are for the
    // developer: neither may keep the input open or change the answer. The
    // cancel of an input can fail in two ways: it answers a failed effect, or
    // it throws and answers none.
    def broken                = new IllegalStateException("The input does not close")
    val failed: Future[Unit]  = Future.failed(broken)
    val closes                = List[(String, () => Future[Unit])](("fails", () => failed), ("throws", () => throw broken))
    closes.foreach { case (clue, close) =>
      withClue(s"The cancel $clue: ") {
        val reporter       = new Recording(line => line.startsWith("A stored state") || line.startsWith("Unable to close"))
        val (_, restarted) = restartedWith(Some(UnreadableStateReloadSpec.streamOfAChangedClass()), reporter = reporter)
        val input          = new Input(Some(close))
        val start          = restarted.attach(input)
        withClue(start.value)(isReload(start) shouldBe true)
        input.cancels.get() shouldBe 1
        reporter.unreadable shouldBe 1
        reporter.errors.count(_.startsWith("Unable to close session")) shouldBe 1
      }
    }
  }

  "A page whose stored state cannot be loaded" should "get the error of the storage, not a reload" in {
    // A storage that is down must not make a page drop its state.
    val (repository, restarted) = restartedWith(None, down = true)
    restarted.attach().value match {
      case Some(Failure(error: IOException)) => error.getMessage shouldBe "The repository is down"
      case other                             => fail(s"The attach did not fail with the storage's error: $other")
    }
    restarted.reporter.unreadable shouldBe 0
    repository.rows should have size 1
  }

  it should "get the error when the codec refuses the stream" in {
    // A stream that a class refuses when it is read back is no state of a
    // changed class: the codec throws, and the attach fails with it.
    val stream = UnreadableStateReloadSpec.streamThatIsRefused()
    an[InvalidObjectException] should be thrownBy javaSerialization.deserializer[String].deserialize(stream)
    val (_, restarted) = restartedWith(Some(stream))
    restarted.attach().value match {
      case Some(Failure(_: InvalidObjectException)) => succeed
      case other                                    => fail(s"The attach did not fail with the codec's error: $other")
    }
    restarted.reporter.unreadable shouldBe 0
  }
}

object UnreadableStateReloadSpec {

  /** A state of an earlier release of the application. */
  final case class EarlierState(text: String)

  /** A state that refuses its stream when it is read back, as a class with a check in `readResolve` does. */
  final case class RefusingState(text: String) {
    @throws[java.io.ObjectStreamException]
    private def readResolve(): AnyRef = throw new InvalidObjectException("The stream is refused")
  }

  /** A stream of an [[EarlierState]] with another serial version: of a class that changed since it was written. */
  def streamOfAChangedClass(): Array[Byte] = {
    val stream = javaSerialization.serializer[EarlierState].serialize(EarlierState("order 42"))
    // The descriptor of a class holds its name and then its serial version, in eight bytes.
    val name  = classOf[EarlierState].getName.getBytes(UTF_8).toSeq
    val start = stream.indexOfSlice(name)
    require(start >= 0, "The stream names no class EarlierState")
    val version = start + name.length
    stream(version) = (stream(version) ^ 1).toByte
    stream
  }

  def streamThatIsRefused(): Array[Byte] = javaSerialization.serializer[RefusingState].serialize(RefusingState("order 42"))
}
