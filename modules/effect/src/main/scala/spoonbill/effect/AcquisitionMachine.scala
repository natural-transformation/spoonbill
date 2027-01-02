package spoonbill.effect

/** One recipe, at most one source and one right to cancel it. The owner's
  * transition is also the point at which a completed read wins or loses
  * against cancellation. See SpoonbillCore.Acquisition for the proofs.
  */
private[effect] object AcquisitionMachine {
  type ReleaseFailure = Option[Throwable]

  enum State[+R, +S] {
    case Idle(recipe: R)
    case Opening, Stopping
    case Open(source: S)
    case Failed(cause: Throwable)
    case Releasing
    case Closed(failure: ReleaseFailure)
  }

  enum Event[+S] {
    case Pull, Cancel, ReadFinished
    case Acquired(source: S)
    case Refused(cause: Throwable)
    case Released(failure: ReleaseFailure)
  }

  enum Command[+R, +S] {
    case Start(recipe: R)
    case WaitForOpen, WaitForClose
    case Read(source: S)
    case Deliver, Cancelled
    case Fail(cause: Throwable)
    case Release(source: S)
    case Reply(failure: ReleaseFailure)
    case Notify, Ignore
  }

  import State.*, Event.*, Command.*

  def step[R, S](state: State[R, S], event: Event[S]): (State[R, S], Command[R, S]) = (state, event) match {
    case (Idle(make), Pull)            => (Opening, Start(make))
    case (Opening, Pull)               => (state, WaitForOpen)
    case (Open(in), Pull)              => (state, Read(in))
    case (Failed(t), Pull)             => (state, Fail(t))
    case (_, Pull)                     => (state, Cancelled)
    case (Open(_), ReadFinished)       => (state, Deliver)
    case (_, ReadFinished)             => (state, Cancelled)
    case (Idle(_) | Failed(_), Cancel) => (Closed(None), Reply(None))
    case (Opening, Cancel)             => (Stopping, WaitForClose)
    case (Stopping | Releasing, Cancel) => (state, WaitForClose)
    case (Open(in), Cancel)            => (Releasing, Release(in))
    case (Closed(r), Cancel)           => (state, Reply(r))
    case (Opening, Acquired(in))       => (Open(in), Read(in))
    case (Stopping, Acquired(in))      => (Releasing, Release(in))
    case (Opening, Refused(t))         => (Failed(t), Fail(t))
    case (Stopping, Refused(t))        => (Closed(None), Fail(t))
    case (Releasing, Released(r))      => (Closed(r), Notify)
    case _                             => (state, Ignore)
  }
}
