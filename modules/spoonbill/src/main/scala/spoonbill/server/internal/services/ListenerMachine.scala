package spoonbill.server.internal.services

/** One acceptor, two independent limits. Closing a socket returns its
  * connection credit. A late route or release stays in the ledger until it
  * finishes, so an arbitrary number of stuck cleanups cannot accumulate.
  * See SpoonbillCore.Listener for the bounds over all histories.
  */
private[services] object ListenerMachine {
  enum Phase { case Listening, Unbound, Draining }
  enum Permit { case Accept, Wait, Stop }

  def unbind(phase: Phase): Phase = phase match {
    case Phase.Listening => Phase.Unbound
    case other           => other
  }

  def permit(phase: Phase, limit: Int, connected: Int, settling: Int): Permit = phase match {
    case Phase.Listening =>
      if (connected < limit && connected.toLong + settling < 2L * limit) Permit.Accept
      else Permit.Wait
    case _ => Permit.Stop
  }

  def finished(phase: Phase, connected: Int, settling: Int): Boolean =
    phase != Phase.Listening && connected == 0 && settling == 0

  final case class State[P] private[ListenerMachine] (
    phase: Phase,
    connected: Set[P],
    settling: Set[P]
  ) {
    def next(limit: Int): Permit = permit(phase, limit, connected.size, settling.size)
    def complete: Boolean = finished(phase, connected.size, settling.size)

    /** Only the acceptor calls this, once per fresh socket. Rechecking
      * admission here puts shutdown and the actual registration in order.
      */
    def register(peer: P, limit: Int): Option[State[P]] =
      Option.when(next(limit) == Permit.Accept)(copy(connected = connected + peer))

    def disconnected(peer: P): State[P] =
      if (connected.contains(peer)) copy(connected = connected - peer, settling = settling + peer)
      else this // Its independent drain notification may already have arrived.

    def settled(peer: P): State[P] = copy(connected = connected - peer, settling = settling - peer)
    def unbound: State[P] = copy(phase = unbind(phase))
    def draining: State[P] = copy(phase = Phase.Draining)
  }

  def initial[P]: State[P] = new State(Phase.Listening, Set.empty, Set.empty)
}
