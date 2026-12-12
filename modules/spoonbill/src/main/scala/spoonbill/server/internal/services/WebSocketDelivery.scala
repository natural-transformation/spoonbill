package spoonbill.server.internal.services

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.util.control.NonFatal
import spoonbill.effect.{Effect, Reporter, StateCell, Stream}
import spoonbill.effect.syntax.*
import spoonbill.internal.Frontend

/**
 * The interpreter of [[WebSocketDeliveryMachine]]. Payloads, release and
 * waiting answers move with their machine state in one cell. A selected
 * action takes its answer out of the cell and runs after the update.
 */
private[services] final class WebSocketDelivery[F[_]: Effect](
  reporter: Reporter,
  limits: WebSocketDeliveryMachine.Limits = WebSocketDeliveryMachine.Limits()
) {
  import PollDeliveryMachine.Kind
  import WebSocketDeliveryMachine.{Event, Result, State}

  private type Frames = Stream[F, Frontend.OutgoingFrame]
  private type Answer = Either[Throwable, Option[String]] => Unit
  private type Action = () => Unit

  private final case class Held(
    state: State,
    kept: Vector[Frontend.OutgoingFrame] = Vector.empty,
    waiting: Option[Answer] = None,
    frames: Option[Frames] = None,
    release: Option[() => F[Unit]] = None
  )

  private val held = new StateCell(Held(State(limits)))

  // Future callbacks may run inline and immediately ask for another frame.
  // A serial trampoline prevents that reentry from growing the stack. It
  // owns no state lock; attaching or closing can fence a queued action.
  private val actions = new ConcurrentLinkedQueue[Action]()
  private val running = new AtomicInteger()

  private def dispatch(action: Action): Unit = {
    actions.offer(action)
    if (running.getAndIncrement() == 0) {
      var pending = 1
      while (pending != 0) {
        var next = actions.poll()
        while (next != null) {
          try next()
          catch { case NonFatal(error) => reportError("WebSocket delivery callback failed", error) }
          next = actions.poll()
        }
        pending = running.addAndGet(-pending)
      }
    }
  }

  def own(frames: Frames, release: () => F[Unit]): F[Unit] = Effect[F].delay {
    val result = transition(Event.Owned, _.copy(frames = Some(frames), release = Some(release)))
    if (result == Result.DuplicateOwner) throw new IllegalStateException("WebSocket delivery already owns an output")
  }

  def attach(attempt: Long, seen: Long): F[Option[Stream[F, String]]] = Effect[F].delay {
    Option.when(transition(Event.Attach(attempt, seen)) != Result.Rejected)(new Stream[F, String] {
      def pull(): F[Option[String]] = Effect[F]
        .promise[Option[String]] { answer =>
          transition(Event.Demand(attempt), _.copy(waiting = Some(answer))) match {
            case Result.Rejected => answer(Right(None))
            case Result.ConcurrentPull =>
              answer(Left(new IllegalStateException("Concurrent pulls of one WebSocket output")))
            case _ => ()
          }
        }
        .map(value => if (isCurrent(attempt)) value else None)

      def cancel(): F[Unit] = detach(attempt)
    })
  }

  def acknowledge(attempt: Long, seen: Long): F[Boolean] =
    Effect[F].delay(transition(Event.Ack(attempt, seen)) != Result.Rejected)

  def isCurrent(attempt: Long): Boolean = held.get.state.current(attempt)

  def detach(attempt: Long): F[Unit] = Effect[F].delay { transition(Event.Detach(attempt)); () }

  def close(): F[Unit] = Effect[F].delay(ended())

  private def ended(): Unit = { transition(Event.Ended); () }

  /** Install incoming handles only on acceptance. No callback runs inside modify. */
  private def transition(event: Event, install: Held => Held = identity): Result = {
    val (result, action) = held.modify { before =>
      val (state, result) = WebSocketDeliveryMachine.step(before.state, event)
      val (after, action) = result match {
        case Result.Rejected | Result.ConcurrentPull | Result.DuplicateOwner => (before, None)
        case _ =>
          val drop  = (state.confirmed - before.state.confirmed).toInt
          val bound = install(before.copy(state = state, kept = before.kept.drop(drop)))
          reserve(bound, result)
      }
      (after, (result, action))
    }
    action.foreach(dispatch)
    result
  }

  /** The machine names the work. Take only the handles that work owns. */
  private def reserve(bound: Held, result: Result): (Held, Option[Action]) = result match {
    case Result.Echo(attempt, seen) =>
      val answer = bound.waiting.get
      (bound.copy(waiting = None), Some(() => deliver(attempt, seen, answer, s"@$seen")))
    case Result.Send(attempt, number, index, frame) =>
      val answer  = bound.waiting.get
      val payload = bound.kept(index)
      (bound.copy(waiting = None), Some(() => send(attempt, number, frame, payload, answer)))
    case Result.Pull =>
      val frames = bound.frames.get
      (bound, Some(() => startPull(frames)))
    case Result.Settle =>
      val answer = bound.waiting.get
      (bound.copy(waiting = None), Some(() => answer(Right(None))))
    case Result.Retire =>
      val release = bound.release
      val waiting = bound.waiting
      (Held(bound.state), Some(() => {
        try retire(release)
        finally waiting.foreach(_(Right(None)))
      }))
    case _ => (bound, None)
  }

  private def send(
    attempt: Long,
    number: Long,
    frame: WebSocketDeliveryMachine.Frame,
    payload: Frontend.OutgoingFrame,
    answer: Answer
  ): Unit =
    if (!isCurrent(attempt)) answer(Right(None))
    else {
      val message = try {
        val awaited = frame.kind != Kind.Command || payload.awaited()
        if (frame.kind.keepAlive(awaited)) Frontend.KeepAliveMessage else payload.message
      } catch {
        case NonFatal(error) =>
          ended()
          answer(Left(error))
          return
      }
      deliver(attempt, number, answer, s"$number:${frame.dom}:$message")
    }

  private def deliver(attempt: Long, number: Long, answer: Answer, message: String): Unit = {
    val accepted = transition(Event.Deliver(attempt, number)) == Result.Accepted
    answer(Right(Option.when(accepted)(message)))
  }

  private def startPull(frames: Frames): Unit =
    if (!held.get.state.closed) Effect[F].runAsync(Effect[F].delayAsync(frames.pull())) {
      case Right(Some(frame)) =>
        val kind = frame.kind match {
          case Frontend.FrameKind.Dom     => Kind.Dom
          case Frontend.FrameKind.Command => Kind.Command
          case Frontend.FrameKind.Other   => Kind.Other
        }
        transition(Event.Pulled(kind, frame.message.length), h => h.copy(kept = h.kept :+ frame))
        ()
      case Right(None) => ended()
      case Left(error) =>
        try reporter.debug(s"WebSocket view ended: ${error.getClass.getSimpleName}")
        catch { case NonFatal(_) => () }
        ended()
    }

  private def retire(release: Option[() => F[Unit]]): Unit =
    // Owned.release cancels the output as well. Do not cancel it twice or
    // await release: it can cancel the input, whose finalizer calls close.
    release.foreach(cleanup =>
      Effect[F].runAsync(Effect[F].delayAsync(cleanup())) {
        case Left(error) => reportError("Unable to retire WebSocket view", error)
        case Right(_)    => ()
      }
    )

  private def reportError(message: String, error: Throwable): Unit =
    try reporter.error(message, error)
    catch { case NonFatal(_) => () }
}

private[services] object WebSocketDelivery {
  export WebSocketDeliveryMachine.{Limits, MaxSafeNumber}
}
