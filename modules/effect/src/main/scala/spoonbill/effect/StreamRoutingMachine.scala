package spoonbill.effect

/**
 * Routing and read credit. Callback, source and cleanup handles belong to the
 * interpreter.
 */
private[effect] object StreamRoutingMachine {
  final class Lane
  final class Pull
  enum Mode { case Fanout, Partition, Buffered }
  enum Phase {
    case Open, Ended, Canceled
    case Failed(error: Throwable)
  }
  enum Reader    { case Waiting, Reading         }
  enum Recipient { case Deliver, Store, Overflow }
  final case class Control(phase: Phase, reader: Reader, cleanupClaimed: Boolean)
  val idleControl: Control    = Control(Phase.Open, Reader.Waiting, false)
  val readingControl: Control = Control(Phase.Open, Reader.Reading, false)

  def readAllowed(
    mode: Mode,
    phase: Phase,
    reader: Reader,
    hasLanes: Boolean,
    hasDemand: Boolean,
    hasRoom: Boolean
  ): Boolean =
    phase == Phase.Open && reader == Reader.Waiting && hasLanes &&
      (mode == Mode.Buffered || hasDemand) && (mode == Mode.Partition || hasRoom)
  def recipient(waiting: Boolean, queued: Int, capacity: Int): Recipient =
    if (waiting) Recipient.Deliver else if (queued < capacity) Recipient.Store else Recipient.Overflow
  def settleControl(control: Control): Control =
    if (control.phase == Phase.Open) idleControl
    else if (control.reader == Reader.Waiting) control
    else control.copy(reader = Reader.Waiting)
  def endControl(control: Control): Control =
    if (control.phase == Phase.Open) Control(Phase.Ended, Reader.Waiting, control.cleanupClaimed)
    else settleControl(control)
  /** A subscriber arriving during a pending read can still take its failure.
    * Only publication to an empty fanout leaves the error with the owner.
    */
  def unclaimedFailure(mode: Mode, hasLanes: Boolean): Boolean =
    mode == Mode.Fanout && !hasLanes
  def failureCleanup(mode: Mode, phase: Phase, claimed: Boolean): Boolean =
    phase == Phase.Open && mode == Mode.Partition && !claimed
  def failControl(control: Control, mode: Mode, error: Throwable): Control =
    if (control.phase != Phase.Open) settleControl(control)
    else Control(Phase.Failed(error), Reader.Waiting, control.cleanupClaimed || mode == Mode.Partition)
  def canceledPhase(mode: Mode, phase: Phase): Phase = phase match {
    case failed: Phase.Failed if mode == Mode.Partition => failed
    case _                                              => Phase.Canceled
  }
  def cancelControl(control: Control, mode: Mode): Control =
    Control(canceledPhase(mode, control.phase), control.reader, true)

  /**
   * Notification dispatch has one owner at a time, which runs the queued
   * commands in order. `Running` also says that nothing is queued behind the
   * command its owner runs; `Backlogged` says that something is. A cleanup
   * pause holds every further command back, whether or not an owner still runs
   * the command it had.
   */
  enum Dispatch { case Idle, Running, Backlogged, PausedIdle, PausedRunning }

  /** Only a dispatcher without an owner and without a pause is claimed. */
  def dispatchClaimable(state: Dispatch): Boolean = state == Dispatch.Idle

  /**
   * `pending` commands await dispatch. Their thread claims a claimable
   * dispatcher for the first of them. An owner with nothing queued learns that
   * it has to come back.
   */
  def claimDispatch(state: Dispatch, pending: Int): Dispatch =
    if (pending <= 0) state
    else
      state match {
        case Dispatch.Idle    => if (pending == 1) Dispatch.Running else Dispatch.Backlogged
        case Dispatch.Running => Dispatch.Backlogged
        case _                => state
      }

  /** Nothing is queued behind this owner, and no pause waits for it. */
  def dispatchReleasable(state: Dispatch): Boolean = state == Dispatch.Running

  /**
   * The owner finished a command while `queued` commands wait. Unless paused it
   * goes on with the first of them; it releases when there is none.
   */
  def advanceDispatch(state: Dispatch, queued: Int): Dispatch = state match {
    case Dispatch.Running | Dispatch.Backlogged =>
      if (queued <= 0) Dispatch.Idle else if (queued == 1) Dispatch.Running else Dispatch.Backlogged
    case Dispatch.PausedRunning => Dispatch.PausedIdle
    case _                      => state
  }

  /** An owner that advanced to this state holds the next command. */
  def dispatchContinues(state: Dispatch): Boolean = state == Dispatch.Running || state == Dispatch.Backlogged
  def pauseDispatch(state: Dispatch): Dispatch = state match {
    case Dispatch.Idle                          => Dispatch.PausedIdle
    case Dispatch.Running | Dispatch.Backlogged => Dispatch.PausedRunning
    case _                                      => state
  }

  /** The commands held back meanwhile are claimed like any other afterwards. */
  def resumeDispatch(state: Dispatch): Dispatch = state match {
    case Dispatch.PausedIdle    => Dispatch.Idle
    case Dispatch.PausedRunning => Dispatch.Running
    case _                      => state
  }
  // Vector provides bounded-cost length checks even for a deep subscriber FIFO.
  final case class Endpoint[A](values: Vector[A] = Vector.empty[A], pulls: Vector[Pull] = Vector.empty)

  /** Checking producer credit and terminal drainage after each subscriber
    * event must not scan the other lanes. Keep the map, its capacity and
    * the three counts in one immutable value. An update charges just the
    * endpoint it replaces, including during fanout publication.
    */
  final case class Lanes[A] private[StreamRoutingMachine] (
    capacity: Int,
    entries: Map[Lane, Endpoint[A]],
    demanding: Int,
    full: Int,
    buffered: Int
  ) {
    private def changed(lane: Lane, after: Option[Endpoint[A]]): Lanes[A] = {
      val before = entries.get(lane)
      def delta(test: Endpoint[A] => Boolean): Int =
        (if (after.exists(test)) 1 else 0) - (if (before.exists(test)) 1 else 0)
      copy(
        entries = entries.updatedWith(lane)(_ => after),
        demanding = demanding + delta(_.pulls.nonEmpty),
        full = full + delta(_.values.size >= capacity),
        buffered = buffered + delta(_.values.nonEmpty)
      )
    }

    def updated(lane: Lane, endpoint: Endpoint[A]): Lanes[A] = changed(lane, Some(endpoint))
    def removed(lane: Lane): Lanes[A] = changed(lane, None)

    def finish(keepValues: Boolean): Lanes[A] =
      if (keepValues)
        copy(entries = entries.view.mapValues(_.copy(pulls = Vector.empty)).toMap, demanding = 0)
      else Lanes(capacity, entries.view.mapValues(_ => Endpoint[A]()).toMap, 0, 0, 0)
  }

  final case class State[A](
    mode: Mode,
    private[StreamRoutingMachine] val table: Lanes[A],
    phase: Phase = Phase.Open,
    reader: Reader = Reader.Waiting,
    cleanupClaimed: Boolean = false
  ) {
    def capacity: Int = table.capacity
    def lanes: Map[Lane, Endpoint[A]] = table.entries
    def demanding: Int = table.demanding
    def full: Int = table.full
    def buffered: Int = table.buffered
    def withoutLanes: State[A] = copy(table = Lanes(capacity, Map.empty, 0, 0, 0))
  }
  object State {
    def apply[A](mode: Mode, capacity: Int): State[A] =
      new State(mode, Lanes(capacity, Map.empty, 0, 0, 0))
  }
  final case class Delivery[+A](pull: Pull, result: Either[Throwable, Option[A]])
  final case class Step[A](
    state: State[A],
    deliveries: Vector[Delivery[A]] = Vector.empty[Delivery[A]],
    cleanup: Boolean = false,
    unclaimed: Option[Throwable] = None
  )

  def add[A](state: State[A], lane: Lane): State[A] =
    state.copy(table = state.table.updated(lane, Endpoint[A]()))

  def canRead[A](state: State[A]): Boolean =
    readAllowed(
      state.mode,
      state.phase,
      state.reader,
      state.lanes.nonEmpty,
      state.demanding > 0,
      state.full == 0
    )

  def beginRead[A](state: State[A]): State[A]   = state.copy(reader = Reader.Reading)
  def readSettled[A](state: State[A]): State[A] = state.copy(reader = Reader.Waiting)

  def pull[A](state: State[A], lane: Lane, ticket: Pull): Step[A] = state.lanes.get(lane) match {
    case None => Step(state, Vector(Delivery(ticket, Right(None))))
    case Some(endpoint) if endpoint.values.nonEmpty =>
      Step(
        state.copy(table = state.table.updated(lane, endpoint.copy(values = endpoint.values.tail))),
        Vector(Delivery(ticket, Right(Some(endpoint.values.head))))
      )
    case Some(endpoint) =>
      state.phase match {
        case Phase.Open =>
          Step(state.copy(table = state.table.updated(lane, endpoint.copy(pulls = endpoint.pulls :+ ticket))))
        case Phase.Failed(error) => Step(state, Vector(Delivery(ticket, Left(error))))
        case _                   => Step(state, Vector(Delivery(ticket, Right(None))))
      }
  }

  /**
   * The interpreter constructs the public error only if a target lacks credit.
   */
  def overflow[A](state: State[A], lane: Lane): Boolean =
    state.lanes
      .get(lane)
      .exists(endpoint =>
        recipient(endpoint.pulls.nonEmpty, endpoint.values.size, state.capacity) == Recipient.Overflow
      )

  def received[A](state: State[A], value: A, target: Option[Lane]): Step[A] =
    if (state.phase != Phase.Open) Step(state.copy(reader = Reader.Waiting))
    else {
      val destinations = target match {
        case None => state.lanes.iterator
        case Some(lane) => state.lanes.get(lane).iterator.map(lane -> _)
      }
      val answer = Right(Some(value))
      val delivered = destinations.foldLeft((state.table, Vector.empty[Delivery[A]])) {
        case ((lanes, notices), (lane, endpoint)) =>
          endpoint.pulls.headOption match {
            case Some(ticket) =>
              (
                lanes.updated(lane, endpoint.copy(pulls = endpoint.pulls.tail)),
                notices :+ Delivery(ticket, answer)
              )
            case None => (lanes.updated(lane, endpoint.copy(values = endpoint.values :+ value)), notices)
          }
      }
      Step(state.copy(reader = Reader.Waiting, table = delivered._1), delivered._2)
    }

  def ended[A](state: State[A]): Step[A] =
    if (state.phase != Phase.Open) Step(state.copy(reader = Reader.Waiting))
    else
      Step(
        state.copy(
          phase = Phase.Ended,
          reader = Reader.Waiting,
          table = state.table.finish(keepValues = true)
        ),
        state.lanes.valuesIterator.flatMap(_.pulls).map(Delivery(_, Right(None))).toVector
      )

  def failed[A](state: State[A], error: Throwable): Step[A] =
    if (state.phase != Phase.Open) Step(state.copy(reader = Reader.Waiting))
    else {
      val cleanup = failureCleanup(state.mode, state.phase, state.cleanupClaimed)
      Step(
        state.copy(
          phase = Phase.Failed(error),
          reader = Reader.Waiting,
          cleanupClaimed = state.cleanupClaimed || cleanup,
          table = state.table.finish(keepValues = state.mode == Mode.Buffered)
        ),
        state.lanes.valuesIterator.flatMap(_.pulls).map(Delivery(_, Left(error))).toVector,
        cleanup,
        Option.when(unclaimedFailure(state.mode, state.lanes.nonEmpty))(error)
      )
    }

  def cancel[A](state: State[A], lane: Option[Lane]): Step[A] =
    if (state.mode == Mode.Fanout && lane.nonEmpty) {
      val pending = state.lanes.get(lane.get).toVector.flatMap(_.pulls)
      Step(state.copy(table = state.table.removed(lane.get)), pending.map(Delivery(_, Right(None))))
    } else {
      val cleanup = !state.cleanupClaimed
      val phase   = canceledPhase(state.mode, state.phase)
      val result = phase match {
        case Phase.Failed(error) => Left(error)
        case _                   => Right(None)
      }
      Step(
        state.copy(phase = phase, table = state.table.finish(keepValues = false), cleanupClaimed = true),
        state.lanes.valuesIterator.flatMap(_.pulls).map(Delivery(_, result)).toVector,
        cleanup
      )
    }

  def cleanupRejected[A](state: State[A]): State[A] = state.copy(cleanupClaimed = false)

  def drain[A](state: State[A], lane: Lane): (State[A], Vector[A]) = state.lanes.get(lane) match {
    case None => (state, Vector.empty)
    case Some(endpoint) =>
      (state.copy(table = state.table.updated(lane, endpoint.copy(values = Vector.empty))), endpoint.values)
  }
}
