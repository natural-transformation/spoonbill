package spoonbill.zio.http

import java.io.IOException
import spoonbill.data.Bytes
import spoonbill.effect.{Stream, StreamOpeningException}
import spoonbill.effect.io.ExactLength
import spoonbill.web.{Headers, ResponseCommitment}
import zio.{Chunk, RIO, UIO, ZIO}
import zio.stream.ZStream

/** Resolve the response length once. ZIO HTTP owns the wire headers. */
private[http] object ResponseBoundary {
  enum Delivery {
    case Empty
    case Representation(length: Option[Long])
    case Streamed(length: Option[Long])
  }

  final case class Metadata(fields: Seq[(String, String)], length: Option[Long]) {
    // HEAD and 304 can describe the representation a GET would have sent.
    // Apply status-specific restrictions before the method (RFC 9110 §8.6).
    def delivery(code: Int, head: Boolean): Delivery = {
      require(ResponseCommitment.isFinal(code), s"Expected a final HTTP status, got $code")
      if (code == 204 || code == 205) Delivery.Empty
      else if (head || code == 304) Delivery.Representation(length)
      else if (length.contains(0L)) Delivery.Empty
      else Delivery.Streamed(length)
    }
  }

  def metadata(fields: Seq[(String, String)], declared: Option[Long]): Metadata = {
    val other = Vector.newBuilder[(String, String)]
    var explicit = Option.empty[Long]
    var chunked = false
    fields.foreach { case field @ (name, value) =>
      Headers.validate(name, value)
      if (Headers.ContentLength.equalsIgnoreCase(name)) {
        val raw = value.trim
        require(explicit.isEmpty && raw.nonEmpty && raw.forall(c => c >= '0' && c <= '9'), "Invalid Content-Length")
        explicit = Some(raw.toLongOption.getOrElse(throw new IOException("Invalid Content-Length")))
      } else if (Headers.TransferEncoding.equalsIgnoreCase(name)) {
        require(!chunked && "chunked".equalsIgnoreCase(value.trim), "Unsupported Transfer-Encoding")
        chunked = true
      } else other += field
    }
    val length = declared.orElse(explicit)
    require(length.forall(_ >= 0) && explicit.forall(n => length.contains(n)), "Invalid or conflicting Content-Length")
    require(!chunked || length.isEmpty, "Ambiguous response length")
    Metadata(other.result(), length)
  }

  private enum Output {
    case Sized(position: ExactLength.Position[Chunk[Byte]])
    case Unbounded, Ended
  }

  private enum Action {
    case Emit(chunk: Chunk[Byte], next: Output)
    case Read(next: Output)
    case End
  }

  /** Only this source's EOF discharges its release obligation. Observe
    * failures and EOF under the mask, while keeping each pull interruptible.
    * A concurrent disconnect cannot suppress an observed opening error.
    */
  def bytes[R](
    source: Stream[RIO[R, *], Bytes],
    length: Option[Long],
    end: UIO[Unit],
    report: Throwable => UIO[Unit]
  ): ZStream[R, Throwable, Byte] = {
    import ExactLength.{Position, Step}
    import Output.*
    type Next = Option[(Chunk[Byte], Output)]

    def reject(error: IOException) = report(error) *> ZIO.fail(error)

    def advance(output: Output, chunk: Option[Chunk[Byte]]): RIO[R, Action] = output match {
      case Ended => ZIO.succeed(Action.End)
      case Unbounded => ZIO.succeed(chunk match {
        case None => Action.End
        case Some(piece) if piece.isEmpty => Action.Read(output)
        case Some(piece) => Action.Emit(piece, output)
      })
      case Sized(position) => ExactLength.fixed(position, chunk)(_.length.toLong) match {
        case Step.Emit(piece, left) => ZIO.succeed(Action.Emit(piece, Sized(Position.Reading(left))))
        case Step.Hold(piece) =>
          val last = Chunk.fromArray(piece.toArray)
          ZIO.succeed(Action.Read(Sized(Position.Checking(last))))
        case Step.Skip => ZIO.succeed(Action.Read(output))
        case Step.Complete(last) => ZIO.succeed(Action.Emit(last, Ended))
        case Step.Short => reject(new ShortBody)
        case Step.Surplus => reject(new SurplusBody)
      }
    }

    def read(output: Output): RIO[R, Next] = output match {
      case Ended => ZIO.none
      case _ =>
        ZIO.uninterruptibleMask { restore =>
          restore(ZIO.suspend(source.pull())).tapError {
            case error: StreamOpeningException => report(error)
            case _ => ZIO.unit
          }.flatMap {
            case None => end *> advance(output, None)
            case Some(value) => ZIO.attempt(Chunk.fromArray(value.as[Array[Byte]])).flatMap { chunk =>
              advance(output, Some(chunk))
            }
          }
        }.flatMap {
          case Action.Read(next) => read(next)
          case Action.Emit(piece, next) => ZIO.some((piece, next))
          case Action.End => ZIO.none
        }
    }

    ZStream.unfoldChunkZIO(length.fold[Output](Unbounded)(n => Sized(Position.Reading(n))))(read)
  }

  final class ShortBody extends IOException("Response ended before Content-Length")
  final class SurplusBody extends IOException("Response exceeds Content-Length")
}
