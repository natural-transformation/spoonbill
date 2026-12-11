package spoonbill.server.internal.services

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.util.control.NonFatal
import spoonbill.effect.{Effect, Reporter, StateCell, Stream}
import spoonbill.effect.syntax.*
import spoonbill.internal.Frontend

/**
 * One view's output, retained across its physical WebSocket connections.
 *
 * Only demand from the current socket pulls the view, and only one pull may be
 * outstanding. Acknowledgements free the bounded replay window. Detaching a
 * socket neither cancels that pull nor retires the view. All application
 * callbacks, including command liveness and stream cancellation, run outside
 * the atomic state update.
 */
private[services] final class WebSocketDelivery[F[_]: Effect](
  reporter: Reporter,
  limits: WebSocketDelivery.Limits = WebSocketDelivery.Limits()
) {
  private type Frames = Stream[F, Frontend.OutgoingFrame]
  private type Answer = Either[Throwable, Option[String]] => Unit

  private final case class Kept(number: Long, dom: Long, frame: Frontend.OutgoingFrame)
  private final case class Socket(
    attempt: Long,
    next: Long,
    sent: Long,
    sync: Boolean,
    waiting: Option[Answer] = None,
    delivering: Boolean = false
  )
  private final case class Held(
    lastAttempt: Long = 0L,
    confirmed: Long = 0L,
    issued: Long = 0L,
    handed: Long = 0L,
    dom: Long = 0L,
    kept: Vector[Kept] = Vector.empty,
    characters: Long = 0L,
    socket: Option[Socket] = None,
    frames: Option[Frames] = None,
    release: Option[() => F[Unit]] = None,
    pulling: Boolean = false,
    owned: Boolean = false,
    closed: Boolean = false
  )

  private val held = new StateCell(Held())

  // Future callbacks may run inline and immediately ask for another frame.
  // A serial trampoline prevents that reentry from growing the stack. It
  // owns no state lock; attaching or closing can fence a queued action.
  private val actions = new ConcurrentLinkedQueue[() => Unit]()
  private val running = new AtomicInteger()

  private def dispatch(action: () => Unit): Unit = {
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

  /**
   * Called once with the exclusive output ownership obtained from
   * SessionStart.Owned.
   */
  def own(frames: Frames, release: () => F[Unit]): F[Unit] = Effect[F].delay {
    val accepted = held.modify { current =>
      if (current.owned) throw new IllegalStateException("WebSocket delivery already owns an output")
      else if (current.closed) (current.copy(owned = true), false)
      else (current.copy(owned = true, frames = Some(frames), release = Some(release)), true)
    }
    if (accepted) pump()
    else dispatch(() => retire(Some(release)))
  }

  /** A rejected handshake does not displace the current socket. */
  def attach(attempt: Long, seen: Long): F[Option[Stream[F, String]]] = Effect[F].delay {
    val (accepted, replaced) = held.modify { current =>
      if (
        current.closed || attempt <= current.lastAttempt || attempt > WebSocketDelivery.MaxSafeNumber ||
        seen < current.confirmed || seen > current.handed
      ) (current, (false, Option.empty[Answer]))
      else {
        val acknowledged = confirm(current, seen)
        val socket       = Socket(attempt, seen + 1L, seen, sync = true)
        (
          acknowledged.copy(lastAttempt = attempt, socket = Some(socket)),
          (true, current.socket.flatMap(waitingToSettle))
        )
      }
    }
    replaced.foreach(answer => dispatch(() => answer(Right(None))))
    Option.when(accepted)(new Stream[F, String] {
      def pull(): F[Option[String]] = Effect[F]
        .promise[Option[String]] { answer =>
          val result = held.modify { current =>
            current.socket match {
              case Some(socket) if !current.closed && socket.attempt == attempt =>
                if (socket.waiting.nonEmpty) (current, 2)
                else (current.copy(socket = Some(socket.copy(waiting = Some(answer)))), 1)
              case _ => (current, 0)
            }
          }
          result match {
            case 1 => pump()
            case 2 => answer(Left(new IllegalStateException("Concurrent pulls of one WebSocket output")))
            case _ => answer(Right(None))
          }
        }
        .map(value => if (isCurrent(attempt)) value else None)

      def cancel(): F[Unit] = detach(attempt)
    })
  }

  /**
   * Only this socket's delivered prefix can be acknowledged; duplicate
   * acknowledgements are valid.
   */
  def acknowledge(attempt: Long, seen: Long): F[Boolean] = Effect[F].delay {
    val accepted = held.modify { current =>
      current.socket match {
        case Some(socket)
            if !current.closed && socket.attempt == attempt &&
              seen >= current.confirmed && seen <= socket.sent =>
          (confirm(current, seen), true)
        case _ => (current, false)
      }
    }
    if (accepted) pump()
    accepted
  }

  /** Incoming messages must belong to this physical attachment. */
  def isCurrent(attempt: Long): Boolean = {
    val current = held.get
    !current.closed && current.socket.exists(_.attempt == attempt)
  }

  /** Releasing a replaced socket cannot detach its replacement. */
  def detach(attempt: Long): F[Unit] = Effect[F].delay {
    val waiting = held.modify { current =>
      current.socket match {
        case Some(socket) if socket.attempt == attempt => (current.copy(socket = None), waitingToSettle(socket))
        case _                                         => (current, Option.empty[Answer])
      }
    }
    waiting.foreach(answer => dispatch(() => answer(Right(None))))
  }

  /**
   * The view's input cancellation/idle watcher ends delivery and drops its
   * owned references.
   */
  def close(): F[Unit] = Effect[F].delay(ended())

  private def confirm(current: Held, seen: Long): Held = {
    val (removed, kept) = current.kept.span(_.number <= seen)
    current.copy(
      confirmed = seen,
      kept = kept,
      characters = current.characters - removed.map(_.frame.message.length.toLong).sum
    )
  }

  /** Reserve one action in the state; execute it only outside the update. */
  private def pump(): Unit = {
    val action: Option[() => Unit] = held.modify { current =>
      current.socket match {
        case Some(socket) if !current.closed && socket.waiting.nonEmpty && !socket.delivering =>
          val answer = socket.waiting.get
          if (socket.sync) {
            val next = socket.copy(sync = false, delivering = true)
            (current.copy(socket = Some(next)), Some(() => deliver(socket.attempt, answer, s"@${socket.sent}")))
          } else
            current.kept.find(_.number == socket.next) match {
              case Some(kept) =>
                val next = socket.copy(next = kept.number + 1L, sent = kept.number, delivering = true)
                (
                  current.copy(socket = Some(next), handed = current.handed.max(kept.number)),
                  Some { () =>
                    if (!isCurrent(socket.attempt)) answer(Right(None))
                    else {
                      try {
                        val message =
                          if (kept.frame.kind == Frontend.FrameKind.Command && !kept.frame.awaited())
                            Frontend.KeepAliveMessage
                          else kept.frame.message
                        deliver(socket.attempt, answer, s"${kept.number}:${kept.dom}:$message")
                      } catch {
                        case NonFatal(error) =>
                          ended()
                          answer(Left(error))
                      }
                    }
                  }
                )
              case None
                  if !current.pulling && current.frames.nonEmpty &&
                    current.kept.size < limits.maxFrames && current.characters < limits.maxCharacters =>
                if (current.issued >= limits.maxNumber) (current, Some(() => ended()))
                else {
                  val frames = current.frames.get
                  (current.copy(pulling = true), Some(() => startPull(frames)))
                }
              case _ => (current, None)
            }
        case _ => (current, None)
      }
    }
    action.foreach(dispatch)
  }

  private def deliver(attempt: Long, answer: Answer, message: String): Unit = {
    // Keep the demand reserved until its action runs. Another pull cannot
    // overtake a selected frame while its command liveness is being checked.
    val accepted = held.modify { current =>
      current.socket match {
        case Some(socket) if !current.closed && socket.attempt == attempt && socket.delivering =>
          (current.copy(socket = Some(socket.copy(waiting = None, delivering = false))), true)
        case _ => (current, false)
      }
    }
    answer(Right(Option.when(accepted)(message)))
  }

  // A selected delivery action owns its answer, even after replacement. It
  // observes the fence itself; settling that answer here too would duplicate it.
  private def waitingToSettle(socket: Socket): Option[Answer] =
    if (socket.delivering) None else socket.waiting

  private def startPull(frames: Frames): Unit =
    if (!held.get.closed) Effect[F].runAsync(Effect[F].delayAsync(frames.pull())) {
      case Right(Some(frame)) =>
        held.modify { current =>
          if (current.closed || !current.pulling) (current, ())
          else {
            val number = current.issued + 1L
            val dom    = current.dom + (if (frame.kind == Frontend.FrameKind.Dom) 1L else 0L)
            (
              current.copy(
                issued = number,
                dom = dom,
                pulling = false,
                kept = current.kept :+ Kept(number, dom, frame),
                characters = current.characters + frame.message.length.toLong
              ),
              ()
            )
          }
        }
        pump()
      case Right(None) => ended()
      case Left(error) =>
        try reporter.debug(s"WebSocket view ended: ${error.getClass.getSimpleName}")
        catch { case NonFatal(_) => () }
        ended()
    }

  private def ended(): Unit = {
    val cleanup = held.modify { current =>
      if (current.closed) (current, None)
      else {
        val waiting = current.socket.flatMap(waitingToSettle)
        (
          current.copy(
            closed = true,
            socket = None,
            frames = None,
            release = None,
            kept = Vector.empty,
            characters = 0L,
            pulling = false
          ),
          Some((waiting, current.release))
        )
      }
    }
    cleanup.foreach { case (waiting, release) =>
      dispatch(() => retire(release))
      waiting.foreach(answer => dispatch(() => answer(Right(None))))
    }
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
  val MaxSafeNumber: Long = 9007199254740991L

  /**
   * Small limits also allow deterministic tests of the exact production
   * boundaries.
   */
  final case class Limits(maxFrames: Int = 32, maxCharacters: Long = 1024L * 1024L, maxNumber: Long = MaxSafeNumber) {
    require(maxFrames > 0 && maxCharacters > 0L && maxNumber > 0L && maxNumber <= MaxSafeNumber)
  }
}
