package spoonbill.server.internal.services

import java.util.UUID
import scala.collection.concurrent.TrieMap
import scala.util.control.NonFatal
import spoonbill.Qsid
import spoonbill.effect.{AsyncTable, Effect, Queue, Reporter, Stream}
import spoonbill.effect.syntax.*
import spoonbill.web.Request.Head

/** A resumable unguarded view owns its input, idle timer and delivery window.
  * Each physical WebSocket borrows the view until it closes or is replaced.
  */
private[services] final class WebSocketSessions[F[_]: Effect](
  sessions: SessionsService[F, ?, ?],
  reporter: Reporter
) {
  private val F = Effect[F]
  private val entries = TrieMap.empty[Qsid, Entry]

  private final class Entry(val page: UUID) {
    val input = Queue[F, String](128)
    val activity = Queue[F, Unit](1)
    val delivery = new WebSocketDelivery[F](reporter)
    val ready = AsyncTable.unsafeCreateEmpty[F, Unit, Boolean]
  }

  private def create(qsid: Qsid, head: Head, entry: Entry): F[Boolean] = {
    def forget(): F[Unit] = F.delay {
      entries.remove(qsid, entry)
      entry.activity.unsafeClose()
    }.flatMap(_ => entry.delivery.close())

    entry.input.cancelSignal.runAsync(_ => F.runAsync(forget())(_ => ()))
    // Both resumable transports claim the fresh render once and own a
    // revisioned frontend. Neither reconstructs a view from a stored row.
    F.delayAsync(sessions.createAppIfNeeded(qsid, head, entry.input.stream, PollAdmissionMachine.Transport.Poll,
      Some(entry.page), Some(entry.activity.stream))).flatMap {
      case SessionStart.Owned(frames, release) => entry.delivery.own(frames, release).as(true)
      case _ => forget().as(false)
    }.recoverF { case error => forget().flatMap(_ => F.fail(error)) }
  }

  /** A late handshake cannot create a second view, even with an empty cursor. */
  def attach(qsid: Qsid, head: Head, incoming: Stream[F, String]): F[SessionStart[F]] = F.delayAsync {
    val cursor = PollAdmissionMachine.cursor(head.param("page"), head.param("seen"))
    val attempt = head.param("resume").flatMap(PollAdmissionMachine.seen).filter(_ > 0L)
    val reload: SessionStart[F] = SessionStart.Reload()
    (cursor, attempt) match {
      case (Some(request), Some(number)) =>
        F.uncancelable {
          F.delay {
            if (request.seen == 0L && number == 1L) {
              val created = new Entry(request.page)
              Some(entries.putIfAbsent(qsid, created).getOrElse(created))
            } else entries.get(qsid)
          }.flatMap {
            case Some(entry) if entry.page == request.page =>
              entry.ready.getFill(())(create(qsid, head, entry)).flatMap {
                case false => F.pure(reload)
                case true => entry.delivery.attach(number, request.seen).flatMap {
                  case Some(output) => connect(entry, number, incoming, output)
                  case None         => F.pure(reload)
                }
              }
            case _ => F.pure(reload)
          }
        }
      case _ => F.pure(reload)
    }
  }

  private def connect(entry: Entry, attempt: Long, incoming: Stream[F, String], output: Stream[F, String]): F[SessionStart[F]] = {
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
