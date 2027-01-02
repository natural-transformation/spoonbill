package spoonbill.internal

import spoonbill.data.Bytes
import spoonbill.effect.{StateCell, Stream}

/** A single request can take one page download. Until the writer receives
  * that very stream, interruption or a replacement response owes a stop.
  * The page still owns the download itself, including its release receipt.
  */
private[spoonbill] object DownloadHandoff {
  enum State[+A] {
    case Ready, Done
    case Held(offer: A)
  }
  enum Event[+A] {
    case Register(offer: A)
    case Finish(sameBody: Boolean)
  }
  enum Command[+A] {
    case Accept, Transfer, Ignore
    case Stop(offer: A)
  }

  import State.*, Event.*, Command.*
  def step[A](state: State[A], event: Event[A]): (State[A], Command[A]) = (state, event) match {
    case (Ready, Register(offer))      => (Held(offer), Accept)
    case (Held(_), Finish(true))       => (Done, Transfer)
    case (Held(offer), Finish(false))  => (Done, Stop(offer))
    case (_, Finish(_))                => (Done, Ignore)
    case (_, Register(_))              => (state, Ignore)
  }
}

private[spoonbill] final class DownloadHandoff[F[_]] {
  import DownloadHandoff.*

  private final class Offer(val body: Stream[F, Bytes], val stop: () => F[Unit])
  private val owner = new StateCell[State[Offer]](State.Ready)

  // Called in the registry's claim decision. Never invoke user code here.
  def register(body: Stream[F, Bytes], stop: () => F[Unit]): Boolean = {
    val event = Event.Register(new Offer(body, stop))
    owner.modify(step(_, event)) == Command.Accept
  }

  def finish(delivered: Option[Stream[F, Bytes]]): Option[() => F[Unit]] = {
    val command = owner.modify { state =>
      val same = state match {
        case State.Held(offer) => delivered.exists(_ eq offer.body)
        case _                 => false
      }
      step(state, Event.Finish(same))
    }
    command match {
      case Command.Stop(offer) => Some(offer.stop)
      case _                   => None
    }
  }
}
