package spoonbill.server.internal.services

/** Admission counts sockets. Completion counts both sockets and unfulfilled
  * receipts. The latter retain no reference to a closed peer in the listener.
  * See SpoonbillCore.Listener for the bounds and the accounting invariant.
  */
private[services] object ListenerMachine {
  enum Phase { case Listening, Unbound, Draining }
  enum Permit { case Accept, Wait, Stop }
  enum Retry { case Immediate, Delayed, Stop }

  def unbind(phase: Phase): Phase = phase match {
    case Phase.Listening => Phase.Unbound
    case other           => other
  }

  def permit(phase: Phase, limit: Int, connected: Int): Permit = phase match {
    case Phase.Listening => if (connected < limit) Permit.Accept else Permit.Wait
    case _               => Permit.Stop
  }

  def finished(phase: Phase, connected: Int, settling: BigInt): Boolean =
    phase != Phase.Listening && connected == 0 && settling == 0

  def failedAccept(phase: Phase, previousFailure: Boolean): Retry = phase match {
    case Phase.Listening => if (previousFailure) Retry.Delayed else Retry.Immediate
    case _               => Retry.Stop
  }

  /** Positive reads and writes refresh the same clock, including the last
    * socket write after HTTP has ended. Compare nanoTime samples by signed
    * subtraction to ignore stale notifications and tolerate clock rollover.
    */
  enum Activity {
    case Live(last: Long)
    case Closed
  }
  enum Event {
    case Moved(now: Long, bytes: Int)
    case Check(now: Long, limit: Long)
    case Close
  }
  def step(state: Activity, event: Event): Activity = (state, event) match {
    case (Activity.Live(last), Event.Moved(now, n)) if n > 0 && now - last >= 0 => Activity.Live(now)
    case (Activity.Live(last), Event.Check(now, limit)) if now - last >= limit => Activity.Closed
    case (_, Event.Close) => Activity.Closed
    case _ => state
  }

  final case class State[P] private[ListenerMachine] (
    phase: Phase,
    connected: Set[P],
    settling: BigInt
  ) {
    def next(limit: Int): Permit = permit(phase, limit, connected.size)
    def complete: Boolean = finished(phase, connected.size, settling)
    def noMoreSockets: Boolean = phase != Phase.Listening && connected.isEmpty

    /** Only the acceptor calls this, once per fresh socket. Rechecking
      * admission here puts shutdown and the actual registration in order.
      */
    def register(peer: P, limit: Int): Option[State[P]] =
      Option.when(next(limit) == Permit.Accept)(copy(connected = connected + peer))

    /** Only register the settlement callback after recording its debt.
      * A receipt already complete at close needs neither operation.
      */
    def disconnected(peer: P, pending: Boolean): State[P] =
      copy(connected = connected - peer, settling = if (pending) settling + 1 else settling)

    def settled: State[P] = {
      require(settling > 0, "No outstanding peer to settle")
      copy(settling = settling - 1)
    }
    def unbound: State[P] = copy(phase = unbind(phase))
    def draining: State[P] = copy(phase = Phase.Draining)
  }

  def initial[P]: State[P] = new State(Phase.Listening, Set.empty, 0)
}
