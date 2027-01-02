package spoonbill.server.internal.services

import scala.concurrent.{ExecutionContext, Future, Promise}
import spoonbill.effect.{StateCell, StreamOperation}

/** One slot per route. Disconnection is the socket writer's terminal event.
  * A peer FIN, a route flow ending and a body reaching its length are not
  * disconnections. See SpoonbillCore.Connection and CheckConnection.
  */
private[spoonbill] object HttpConnection {
  enum Phase { case Serving, Draining, Closed }
  enum Slot[+A] {
    case Running, Claimed, Releasing, Done
    case Offered(release: A)
  }
  enum Event[+A] {
    case Finish, Claim, Settle, Disconnect
    case Offer(release: A)
  }
  enum Command[+A] {
    case None, Transfer, Refuse
    case Release(release: A)
  }

  import Slot.*, Phase.*
  def step[A](phase: Phase, slot: Slot[A], event: Event[A]): (Slot[A], Command[A]) =
    (slot, event) match {
      case (Running, Event.Offer(release)) =>
        if (phase == Closed) Releasing -> Command.Release(release)
        else Offered(release) -> Command.None
      case (_, Event.Offer(_))              => slot -> Command.Refuse
      case (Running, Event.Finish)           => Done -> Command.None
      case (Offered(_), Event.Claim) if phase != Closed => Claimed -> Command.Transfer
      case (Offered(release), Event.Disconnect) => Releasing -> Command.Release(release)
      case (Claimed | Releasing, Event.Settle)  => Done -> Command.None
      case _                                    => slot -> Command.None
    }

  def admit(phase: Phase, upgraded: Boolean): Boolean = phase == Serving && !upgraded
  def permit(phase: Phase, upgraded: Boolean, slots: Int, uploadsOnly: Int, limit: Int): Boolean =
    admit(phase, upgraded) && slots.toLong + uploadsOnly < limit

  def endInput(phase: Phase, upgraded: Boolean, uploading: Boolean, running: Boolean): Boolean =
    phase == Draining && !upgraded && !uploading && !running
  def drained(phase: Phase, busy: Boolean): Boolean = phase == Closed && !busy

  /** A verified connection may still have answers to send. A handshake
    * that loses to input shutdown has no HTTP work that needs draining.
    */
  enum Handshake { case Pending, Verified, Abandoned }
  enum Signal { case Verify, Stop }

  def negotiate(handshake: Handshake, signal: Signal): Handshake = handshake match {
    case Handshake.Pending => signal match {
      case Signal.Verify => Handshake.Verified
      case Signal.Stop   => Handshake.Abandoned
    }
    case settled => settled
  }

  final class TlsSetup {
    private val state = new StateCell(Handshake.Pending)

    def advance(signal: Signal): Handshake = state.modify { before =>
      val next = negotiate(before, signal)
      next -> next
    }
  }

  type Release = () => Future[Unit]

  /** Passed directly to the owned route. Request attributes and headers
    * can be rewritten or copied by middleware and cannot carry authority.
    */
  final class Invocation private[HttpConnection] (connection: HttpConnection) {
    def uploaded(): Unit = connection.modify(s => s.copy(uploads = s.uploads - this) -> ())
    def finish(upgrade: Boolean): Unit = {
      connection.change(this, Event.Finish, upgrade)
      ()
    }
    /** False leaves the caller responsible for the unaccepted body. */
    def offer(release: Release, upgrade: Boolean = false): Boolean =
      connection.change(this, Event.Offer(release), upgrade) != Command.Refuse
    def claim(): Boolean = connection.change(this, Event.Claim) == Command.Transfer
    def settled(): Unit = { connection.change(this, Event.Settle); () }
  }

  private final case class State(
    phase: Phase = Serving,
    upgraded: Boolean = false,
    slots: Map[Invocation, Slot[Release]] = Map.empty,
    uploads: Set[Invocation] = Set.empty
  ) {
    def end: Boolean = endInput(phase, upgraded, uploads.nonEmpty, slots.valuesIterator.contains(Running))
    def complete: Boolean = drained(phase, slots.nonEmpty)

    def advance(id: Invocation, event: Event[Release], upgrade: Boolean): (State, Command[Release]) = {
      val (next, command) = step(phase, slots.getOrElse(id, Done), event)
      val updated = if (next == Done) slots - id else slots.updated(id, next)
      if (command == Command.Refuse) this -> command
      else copy(slots = updated, upgraded = upgraded || upgrade) -> command
    }
  }
}

/** The cell owns all outstanding work. The promises are one-way
  * notifications. No callback or release runs inside a transition.
  */
private[spoonbill] final class HttpConnection(cleanups: ExecutionContext) {
  import HttpConnection.*

  private val cell = new StateCell(State())
  private val end = Promise[Unit]()
  private val complete = Promise[Unit]()

  def endInput: Future[Unit] = end.future
  def drained: Future[Unit] = complete.future

  private def modify[A](decide: State => (State, A)): A = {
    val (after, result) = cell.modify { before =>
      val (next, action) = decide(before)
      next -> (next, action)
    }
    if (after.end) end.trySuccess(())
    if (after.complete) complete.trySuccess(())
    result
  }

  /** A transfer occupies one credit until both halves finish. HEAD can
    * complete on the wire while its response cleanup is still pending.
    */
  def admit(uploading: Boolean, limit: Int): Option[Invocation] = {
    val id = new Invocation(this)
    modify { state =>
      val uploadsOnly = state.uploads.count(id => !state.slots.contains(id))
      if (!permit(state.phase, state.upgraded, state.slots.size, uploadsOnly, limit)) state -> None
      else state.copy(
        slots = state.slots.updated(id, Slot.Running),
        uploads = if (uploading) state.uploads + id else state.uploads
      ) -> Some(id)
    }
  }

  private def change(id: Invocation, event: Event[Release], upgrade: Boolean = false): Command[Release] = {
    val command = modify(_.advance(id, event, upgrade))
    dispatch(id, command)
    command
  }

  private def dispatch(id: Invocation, command: Command[Release]): Unit = command match {
    case Command.Release(release) =>
      Future(StreamOperation.protect(release()))(cleanups).flatten.onComplete { result =>
        id.settled()
        result.failed.foreach(cleanups.reportFailure)
      }(ExecutionContext.parasitic)
    case _ => ()
  }

  def drain(): Unit = modify { state =>
    if (state.phase == Phase.Serving) state.copy(phase = Phase.Draining) -> ()
    else state -> ()
  }

  /** Releasing stays in the ledger through the actual finalizer, including
    * when the answer arrives after the socket has closed.
    */
  def disconnected(): Unit = {
    val commands = modify { state =>
      val closed = state.copy(phase = Phase.Closed, uploads = Set.empty)
      state.slots.keysIterator.foldLeft((closed, List.empty[(Invocation, Command[Release])])) {
        case ((current, pending), id) =>
          val (next, command) = current.advance(id, Event.Disconnect, upgrade = false)
          next -> ((id -> command) :: pending)
      }
    }
    commands.foreach { (id, command) => dispatch(id, command) }
  }
}
