package spoonbill.internal

/** A descriptor remains attached through the admitted GET. Either EOF
  * discharges its obligation or one owner takes the source for cleanup.
  * A page stop must not wait on a writer that may still need the page.
  * See SpoonbillCore.Download for arbitrary-history proofs.
  */
private[internal] object DownloadMachine {
  enum State[+A, +R] {
    case Available(source: A)
    case Serving(source: A)
    case Exhausted
    case Canceled(completion: R)
  }

  enum Event[+R] {
    case Claim, Eof
    case Stop(completion: R)
    case Cancel(completion: R)
  }

  enum Command[+A, +R] {
    case Claimed, Retire
    case Dispatch(source: A)
    case Release(source: A)
    case Join(completion: R)
    case Ignore
  }

  import State.*, Event.*, Command.*

  def step[A, R](state: State[A, R], event: Event[R]): (State[A, R], Command[A, R]) = (state, event) match {
    case (Available(source), Claim)     => (Serving(source), Claimed)
    case (Serving(_), Eof)              => (Exhausted, Retire)
    case (Available(source), Stop(r))   => (Canceled(r), Dispatch(source))
    case (Serving(source), Stop(r))     => (Canceled(r), Dispatch(source))
    case (Available(source), Cancel(r)) => (Canceled(r), Release(source))
    case (Serving(source), Cancel(r))   => (Canceled(r), Release(source))
    case (Canceled(r), Cancel(_))       => (state, Join(r))
    case _                              => (state, Ignore)
  }
}
