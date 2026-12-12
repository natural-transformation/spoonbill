package spoonbill.server.internal.services

/**
 * One view owns the replay window and at most one upstream pull. Only the
 * current socket can ask for output. Its demand waits in the cell until an
 * echo or frame is selected. The selected action then owns the answer, even
 * across replacement, and checks its reservation before handing it out.
 *
 * A live view keeps metadata for confirmed + 1 through issued. A pull can
 * finish without a socket, so issued can exceed handed. A replacement can
 * replay part of the window, so its own sent cursor can lag behind handed.
 * [[WebSocketDelivery]] holds the payloads in the same order as the metadata.
 */
private[services] object WebSocketDeliveryMachine {
  import PollDeliveryMachine.{Cursor, Kind, cursor}

  val MaxSafeNumber: Long = PollAdmissionMachine.maxCursor

  final case class Limits(maxFrames: Int = 32, maxCharacters: Long = 1024L * 1024L, maxNumber: Long = MaxSafeNumber) {
    require(maxFrames > 0 && maxCharacters > 0L && maxNumber > 0L && maxNumber <= MaxSafeNumber)
  }

  enum Source { case Unowned, Ready, Pulling, EndedBeforeOwnership, Ended }
  enum Demand {
    case Idle, Waiting
    case Selected(number: Long)
  }
  final case class Socket(attempt: Long, sent: Long, echo: Boolean = true, demand: Demand = Demand.Idle)
  final case class Frame(dom: Long, kind: Kind, size: Int)
  final case class State(
    limits: Limits = Limits(),
    source: Source = Source.Unowned,
    lastAttempt: Long = 0L,
    confirmed: Long = 0L,
    handed: Long = 0L,
    dom: Long = 0L,
    kept: Vector[Frame] = Vector.empty,
    characters: Long = 0L,
    socket: Option[Socket] = None
  ) {
    /** The upper end of the live window. Retirement discards the window. */
    def issued: Long                    = confirmed + kept.size
    def closed: Boolean                 = source == Source.Ended || source == Source.EndedBeforeOwnership
    def current(attempt: Long): Boolean = socket.exists(_.attempt == attempt)
  }

  enum Event {
    case Owned, Ended
    case Attach(attempt: Long, seen: Long)
    case Demand(attempt: Long)
    case Ack(attempt: Long, seen: Long)
    case Detach(attempt: Long)
    case Pulled(kind: Kind, size: Int)
    case Deliver(attempt: Long, number: Long)
  }

  enum Result {
    case Accepted, Rejected, DuplicateOwner, ConcurrentPull
    /** Complete the displaced socket's waiting demand with end of stream. */
    case Settle
    /** Release the view and settle any waiting demand. */
    case Retire
    case Pull
    case Echo(attempt: Long, seen: Long)
    case Send(attempt: Long, number: Long, index: Int, frame: Frame)
  }

  def step(state: State, event: Event): (State, Result) = event match {
    case Event.Owned => state.source match {
      case Source.Unowned              => advance(state.copy(source = Source.Ready))
      case Source.EndedBeforeOwnership => (state.copy(source = Source.Ended), Result.Retire)
      case _                           => (state, Result.DuplicateOwner)
    }
    case _ if state.closed => (state, Result.Rejected)
    case Event.Ended       => end(state)

    case Event.Attach(attempt, seen) =>
      if (
        attempt <= state.lastAttempt || attempt > MaxSafeNumber ||
        cursor(state.confirmed, state.handed, seen) != Cursor.Valid
      ) (state, Result.Rejected)
      else {
        val next = confirm(state, seen).copy(lastAttempt = attempt, socket = Some(Socket(attempt, seen)))
        (next, displaced(state))
      }
    case Event.Detach(attempt) =>
      if (state.current(attempt)) (state.copy(socket = None), displaced(state))
      else (state, Result.Rejected)
    case Event.Ack(attempt, seen) => state.socket match {
      case Some(socket) if socket.attempt == attempt && cursor(state.confirmed, socket.sent, seen) == Cursor.Valid =>
        advance(confirm(state, seen))
      case _ => (state, Result.Rejected)
    }
    case Event.Demand(attempt) => state.socket match {
      case Some(socket) if socket.attempt == attempt =>
        if (socket.demand != Demand.Idle) (state, Result.ConcurrentPull)
        else advance(state.copy(socket = Some(socket.copy(demand = Demand.Waiting))))
      case _ => (state, Result.Rejected)
    }
    case Event.Pulled(kind, size) if state.source == Source.Pulling =>
      val dom = kind.domAfter(state.dom)
      advance(
        state.copy(
          source = Source.Ready,
          dom = dom,
          kept = state.kept :+ Frame(dom, kind, size),
          characters = state.characters + size
        )
      )
    case Event.Pulled(_, _) => (state, Result.Rejected)
    // A liveness check can reenter before delivery. Only a winning handoff
    // advances either cursor, so a reservation alone cannot be acknowledged.
    case Event.Deliver(attempt, number) => state.socket match {
      case Some(socket) if socket.attempt == attempt && socket.demand == Demand.Selected(number) =>
        val next = socket.copy(sent = number, echo = false, demand = Demand.Idle)
        (state.copy(handed = state.handed.max(number), socket = Some(next)), Result.Accepted)
      case _ => (state, Result.Rejected)
    }
  }

  private def displaced(state: State): Result =
    if (state.socket.exists(_.demand == Demand.Waiting)) Result.Settle else Result.Accepted

  private def confirm(state: State, seen: Long): State =
    if (seen == state.confirmed) state
    else {
      val (removed, kept) = state.kept.splitAt((seen - state.confirmed).toInt)
      state.copy(confirmed = seen, kept = kept, characters = state.characters - removed.iterator.map(_.size.toLong).sum)
    }

  /** Select one action in the same step as the event that made it possible. */
  private def advance(state: State): (State, Result) = state.socket match {
    case Some(socket) if socket.demand == Demand.Waiting =>
      def select(number: Long, result: Result): (State, Result) =
        (state.copy(socket = Some(socket.copy(demand = Demand.Selected(number)))), result)

      val index = (socket.sent - state.confirmed).toInt
      if (socket.echo) select(socket.sent, Result.Echo(socket.attempt, socket.sent))
      else if (index < state.kept.size) {
        val number = socket.sent + 1L
        select(number, Result.Send(socket.attempt, number, index, state.kept(index)))
      } else if (
        state.source != Source.Ready || state.kept.size >= state.limits.maxFrames ||
        state.characters >= state.limits.maxCharacters
      ) (state, Result.Accepted)
      else if (state.issued == state.limits.maxNumber) end(state)
      else (state.copy(source = Source.Pulling), Result.Pull)
    case _ => (state, Result.Accepted)
  }

  private def end(state: State): (State, Result) = {
    val source = if (state.source == Source.Unowned) Source.EndedBeforeOwnership else Source.Ended
    (state.copy(source = source, socket = None, kept = Vector.empty, characters = 0L), Result.Retire)
  }
}
