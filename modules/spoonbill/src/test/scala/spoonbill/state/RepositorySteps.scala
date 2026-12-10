package spoonbill.state

import avocet.Id
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import scala.util.{Failure, Success}
import spoonbill.Qsid
import spoonbill.effect.Effect
import spoonbill.state.javaSerialization.*

/**
 * A storage over a repository with one state. Each call of the repository waits
 * for two steps of the case: it takes effect in the repository, and the
 * repository answers. It can also fail, before or after it has taken effect.
 *
 * @param effect
 *   the effect of the storage
 */
private[state] final class RepositorySteps(effect: Effect[Future] = Effect.futureEffect) {

  /**
   * @param stores
   *   the state that a `create` stores
   */
  final class Call(val name: String, takeEffect: () => Any, val stores: Option[String]) {
    private val answered           = Promise[Any]()
    private var result             = Option.empty[Any]
    // Whether a deletion has started while this call ran, or a disturbed `create` still ran when it came.
    var disturbed: Boolean         = calls.exists(call => call.disturbed && call.stores.nonEmpty)
    def writes: Boolean            = stores.nonEmpty || name == "remove"
    def future[A]: Future[A]       = answered.future.asInstanceOf[Future[A]]
    def landed: Boolean            = result.nonEmpty
    def succeeded: Boolean         = answered.future.value.exists(_.isSuccess)
    def land(): Unit               = if (result.isEmpty) result = Some(takeEffect())
    def answer(): Unit = {
      land()
      if (name == "load" && result.contains(Map.empty) && !disturbed) emptyCopy = true
      end()
      answered.complete(Success(result.get))
      ()
    }
    def fail(): Unit = {
      if (stores.nonEmpty && landed && !disturbed) asBefore = true
      end()
      answered.complete(Failure(RepositorySteps.Failed))
      ()
    }
    private def end(): Unit        = calls = calls.filterNot(_ eq this)
  }

  /** The state in the repository. */
  var row = Option.empty[String]

  /** The calls that the repository has not answered, the oldest first. */
  var calls = Vector.empty[Call]

  /** Calls that came while a deletion ran. */
  var early = 0

  /** The last call that writes. */
  var lastWrite = Option.empty[Call]

  /**
   * The storage can keep a wrong copy without a deletion, as in 14.0.0: a
   * `create` ran beside another call, or took effect and then failed. A deletion
   * drops that copy.
   */
  var asBefore = false

  /** As in 14.0.0, a load that finds no state leaves a copy, and `exists` finds that. */
  var emptyCopy = false

  private def call[A](name: String, stores: Option[String] = None)(takeEffect: => A): Future[A] = {
    if (name != "remove" && calls.exists(_.name == "remove")) early += 1
    val next = new Call(name, () => takeEffect, stores)
    if (next.writes) lastWrite = Some(next)
    if (name == "remove") {
      calls.foreach(_.disturbed = true)
      asBefore = false
      emptyCopy = false
    } else if (!next.disturbed) {
      val beside = calls.filter(call => !call.disturbed && call.name != "exists")
      if (name != "exists" && beside.exists(call => call.stores.nonEmpty || stores.nonEmpty)) asBefore = true
    }
    calls :+= next
    next.future[A]
  }

  def newStorage(): StateStorage[Future, String] = StateStorage.fromRepository[Future, String](
    repositoryExists = _ => call("exists")(row.isDefined),
    loadSnapshot = _ => call("load")(row.fold(Map.empty)(text => Map(Id.TopLevel -> RepositorySteps.bytes(text)))),
    createSnapshot = (_, snapshot) => {
      val state = Some(RepositorySteps.text(snapshot(Id.TopLevel)))
      call("create", state) { row = state }
    },
    writeNode = (_, _, bytes) => Future.successful { row = Some(RepositorySteps.text(bytes)) },
    deleteNode = (_, _) => Future.unit,
    removeRepository = _ => call("remove") { row = None },
    onRemoveError = _ => ()
  )(using effect, implicitly)

  private var storage               = newStorage()
  private val view                  = Qsid.of("device", "session")
  private val (device, session)     = (view.deviceId, view.sessionId)
  def create(state: String): Future[StateManager[Future]] = storage.create(device, session, state)
  def get(): Future[StateManager[Future]]                 = storage.get(device, session)
  def exists(): Future[Boolean]                           = storage.exists(device, session)
  def remove(): Unit                                      = storage.remove(device, session)

  /** The server starts again: nothing is in its memory. */
  def restart(): Unit = storage = newStorage()

  /** Answers every call, the oldest or the newest first. */
  def settle(newestFirst: Boolean = false): Unit =
    while (calls.nonEmpty) (if (newestFirst) calls.last else calls.head).answer()

  def settled[A](future: Future[A]): A = { settle(); Await.result(future, 5.seconds) }

  /** The state that a call finds which comes now. */
  def found(): Option[String] = RepositorySteps.stateOf(settled(get()))
}

private[state] object RepositorySteps {
  object Failed extends RuntimeException("The repository fails")

  private def bytes(text: String): Array[Byte] = implicitly[StateSerializer[String]].serialize(text)
  private def text(bytes: Array[Byte]): String = implicitly[StateDeserializer[String]].deserialize(bytes).get

  def stateOf(manager: StateManager[Future]): Option[String] =
    Await.result(manager.read[String](Id.TopLevel), 5.seconds)
}
