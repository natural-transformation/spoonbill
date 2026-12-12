package spoonbill.server.internal.services

import java.util.UUID
import scala.collection.concurrent.TrieMap
import scala.util.control.NonFatal
import spoonbill.Qsid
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
  private val entries = TrieMap.empty[Qsid, Entry]

  private final class Entry(val page: UUID) {
    val input    = Queue[F, String](128)
    val activity = Queue[F, Unit](1)
    val delivery = new WebSocketDelivery[F](reporter)
    val ready    = AsyncTable.unsafeCreateEmpty[F, Unit, Boolean]
  }

  private def create(qsid: Qsid, head: Head, entry: Entry): F[Boolean] = {
    def forget(): F[Unit] = F.delay {
      entries.remove(qsid, entry)
      entry.activity.unsafeClose()
    }.flatMap(_ => entry.delivery.close())

    F.delayAsync {
      entry.input.cancelSignal.runAsync(_ => F.runAsync(forget())(_ => ()))
      // Both resumable transports claim the fresh render once and own a
      // revisioned frontend. Neither reconstructs a view from a stored row.
      sessions.createAppIfNeeded(
        qsid,
        head,
        entry.input.stream,
        PollAdmissionMachine.Transport.Poll,
        Some(entry.page),
        Some(entry.activity.stream)
      )
    }.flatMap {
      case SessionStart.Owned(frames, release) => entry.delivery.own(frames, release).as(true)
      case _                                   => forget().as(false)
    }.recoverF { case error => forget().flatMap(_ => F.fail(error)) }
  }

  /**
   * Only the request that installed the entry claims the render. A concurrent
   * handshake checks the page of the entry that won and waits for its result.
   * Publication and the claim run in the same uncancelable region.
   */
  private def admit(qsid: Qsid, head: Head, request: SocketRequest): F[Option[Entry]] = {
    def join(entry: Entry): F[Option[Entry]] =
      if (request.route(Some(entry.page)) == Route.Deliver)
        entry.ready.get(()).map(ready => Option.when(ready)(entry))
      else F.pure(None)

    entries.get(qsid) match {
      case Some(entry) => join(entry)
      case None if request.route(None) == Route.FirstAttach =>
        val created = new Entry(request.cursor.page)
        entries.putIfAbsent(qsid, created) match {
          case Some(winner) => join(winner)
          case None =>
            create(qsid, head, created)
              .recoverF { case error => created.ready.fail((), error).flatMap(_ => F.fail[Boolean](error)) }
              .flatMap(ready => created.ready.put((), ready).as(Option.when(ready)(created)))
        }
      case None => F.pure(None)
    }
  }

  def attach(qsid: Qsid, head: Head, incoming: Stream[F, String]): F[SessionStart[F]] = F.delayAsync {
    val reload: SessionStart[F] = SessionStart.Reload()
    PollAdmissionMachine.socketRequest(head.param("page"), head.param("seen"), head.param("resume")) match {
      case Some(request) =>
        F.uncancelable {
          F.delayAsync(admit(qsid, head, request)).flatMap {
            case Some(entry) =>
              entry.delivery.attach(request.attempt, request.cursor.seen).flatMap {
                case Some(output) => connect(entry, request.attempt, incoming, output)
                case None         => F.pure(reload)
              }
            case None => F.pure(reload)
          }
        }
      case None => F.pure(reload)
    }
  }

  private def connect(
    entry: Entry,
    attempt: Long,
    incoming: Stream[F, String],
    output: Stream[F, String]
  ): F[SessionStart[F]] = {
    def detach(): F[Unit] = entry.delivery.detach(attempt)
    def release(): F[Unit] = detach().flatMap(_ => F.delayAsync(incoming.cancel()).recover { case NonFatal(_) => () })
    def receive(message: String): F[Unit] = {
      val taken = if (message.startsWith("@")) {
        PollAdmissionMachine.seen(message.drop(1)).fold(F.pure(false))(entry.delivery.acknowledge(attempt, _))
      } else F.delay(entry.delivery.isCurrent(attempt) && entry.input.offerUnsafe(message))
      taken.flatMap {
        case true  => F.delay { entry.activity.offerUnsafe(()); () }
        case false => F.fail(new IllegalStateException("Rejected WebSocket input"))
      }
    }
    // Ending the physical reader wakes a blocked output pull. Only retiring
    // the logical view cancels entry.input and drops its delivery window.
    val read = F.guarantee(F.delayAsync(incoming.foreach(receive)).recover { case NonFatal(_) => () })(detach())
    F.start(read)(sessions.config.executionContext)
      .map(_ => SessionStart.Attached(output, () => release()): SessionStart[F])
      .recoverF { case error => release().flatMap(_ => F.fail(error)) }
  }
}
