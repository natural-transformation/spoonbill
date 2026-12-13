package spoonbill.server.internal.services

import java.util.UUID
import scala.collection.concurrent.TrieMap
import scala.util.control.NonFatal
import spoonbill.data.Bytes
import spoonbill.effect.{AsyncTable, Effect, Queue, Reporter, Stream}
import spoonbill.effect.syntax.*
import spoonbill.web.Request.Head

/**
 * A resumable unguarded view owns its input, idle timer and delivery window.
 * Each physical WebSocket borrows the view until it closes or is replaced.
 */
private[services] final class WebSocketSessions[F[_]: Effect](
  sessions: SessionsService[F, ?, ?],
  reporter: Reporter
) {
  import PollAdmissionMachine.{Route, SocketRequest}

  private val F       = Effect[F]
  private val entries = TrieMap.empty[SessionPage, Entry]

  private final class Entry(val target: SessionPage, val page: UUID) {
    val input    = Queue[F, String](128)
    val activity = Queue[F, Unit](1)
    val delivery = new WebSocketDelivery[F](reporter)
    val ready    = AsyncTable.unsafeCreateEmpty[F, Unit, Boolean]

    def close(): F[Unit] = F.delay {
      entries.remove(target, this)
      activity.unsafeClose()
    }.flatMap(_ => delivery.close())

    def ifLive[A](gone: => F[A])(run: => F[A]): F[A] =
      sessions.ifLive[A](target)(F.uncancelable(close()) *> gone)(run)
  }

  private def create(head: Head, entry: Entry): F[Boolean] = {
    F.delayAsync {
      entry.input.cancelSignal.runAsync(_ => F.runAsync(entry.close())(_ => ()))
      // Both resumable transports claim the fresh render once and own a
      // revisioned frontend. Neither reconstructs a view from a stored row.
      sessions.createAppIfNeeded(
        entry.target.qsid,
        head,
        entry.input.stream,
        PollAdmissionMachine.Transport.Poll,
        Some(entry.page),
        Some(entry.activity.stream),
        entry.target.reference
      )
    }.flatMap {
      case SessionStart.Owned(frames, release) => entry.delivery.own(frames, release).as(true)
      case _                                   => entry.close().as(false)
    }.recoverF { case error => entry.close().flatMap(_ => F.fail(error)) }
  }

  /**
   * Only the request that installed the entry claims the render. A concurrent
   * handshake checks the page of the entry that won and waits for its result.
   * Publication and the claim run in the same uncancelable region.
   */
  private def admit(target: SessionPage, head: Head, request: SocketRequest): F[Option[Entry]] = {
    def join(entry: Entry): F[Option[Entry]] =
      if (request.route(Some(entry.page)) == Route.Deliver)
        entry.ready.get(()).map(ready => Option.when(ready)(entry))
      else F.pure(None)

    entries.get(target) match {
      case Some(entry) => join(entry)
      case None if request.route(None) == Route.FirstAttach =>
        val created = new Entry(target, request.cursor.page)
        entries.putIfAbsent(target, created) match {
          case Some(winner) => join(winner)
          case None =>
            create(head, created)
              .recoverF { case error => created.ready.fail((), error).flatMap(_ => F.fail[Boolean](error)) }
              .flatMap(ready => created.ready.put((), ready).as(Option.when(ready)(created)))
        }
      case None => F.pure(None)
    }
  }

  final case class Socket(output: Stream[F, Bytes], release: () => F[Unit])

  def attach(
    target: SessionPage,
    head: Head,
    incoming: Stream[F, String],
    encode: String => F[Bytes]
  ): F[Option[Socket]] = F.delayAsync {
    PollAdmissionMachine.socketRequest(head.param("page"), head.param("seen"), head.param("resume")) match {
      case Some(request) =>
        F.uncancelable {
          F.delayAsync(admit(target, head, request)).flatMap {
            case Some(entry) =>
              entry.ifLive[Option[Socket]](F.pure(None)) {
                entry.delivery.attach(request.attempt, request.cursor.seen).flatMap {
                  case Some(output) => connect(entry, request.attempt, incoming, output.mapAsync(encode)).map(Some(_))
                  case None         => F.pure(None)
                }
              }
            case None => F.pure(None)
          }
        }
      case None => F.pure(None)
    }
  }

  // A replay can bypass the frontend entirely. Check again after encoding
  // because both the socket attempt and the view owner can change meanwhile.
  private def checkedOutput(entry: Entry, attempt: Long, output: Stream[F, Bytes]): Stream[F, Bytes] =
    if (entry.target.reference.isEmpty) output
    else new Stream[F, Bytes] {
      def pull(): F[Option[Bytes]] = entry.ifLive[Option[Bytes]](F.pure(None)) {
        output.pull().flatMap {
          case Some(bytes) =>
            entry.ifLive[Option[Bytes]](F.pure(None))(F.delay(Option.when(entry.delivery.isCurrent(attempt))(bytes)))
          case None => F.pure(None)
        }
      }
      def cancel(): F[Unit] = output.cancel()
    }

  private def connect(
    entry: Entry,
    attempt: Long,
    incoming: Stream[F, String],
    output: Stream[F, Bytes]
  ): F[Socket] = {
    def detach(): F[Unit] = entry.delivery.detach(attempt)
    def release(): F[Unit] = detach().flatMap(_ => F.delayAsync(incoming.cancel()).recover { case NonFatal(_) => () })
    def receive(message: String): F[Unit] = {
      val taken = entry.ifLive(F.pure(false)) {
        if (message.startsWith("@")) {
          PollAdmissionMachine.seen(message.drop(1)).fold(F.pure(false))(entry.delivery.acknowledge(attempt, _))
        } else F.delay(entry.delivery.isCurrent(attempt) && entry.input.offerUnsafe(message))
      }
      taken.flatMap {
        case true  => F.delay { entry.activity.offerUnsafe(()); () }
        case false => F.fail(new IllegalStateException("Rejected WebSocket input"))
      }
    }
    // Ending the physical reader wakes a blocked output pull. Only retiring
    // the logical view cancels entry.input and drops its delivery window.
    val read = F.guarantee(F.delayAsync(incoming.foreach(receive)).recover { case NonFatal(_) => () })(detach())
    F.start(read)(sessions.config.executionContext)
      .map(_ => Socket(checkedOutput(entry, attempt, output), () => release()))
      .recoverF { case error => release().flatMap(_ => F.fail(error)) }
  }
}
