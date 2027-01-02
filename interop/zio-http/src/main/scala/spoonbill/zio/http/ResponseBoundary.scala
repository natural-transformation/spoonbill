package spoonbill.zio.http

import java.io.IOException
import spoonbill.data.Bytes
import spoonbill.effect.Stream
import spoonbill.web.Headers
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
      require(code >= 100 && code <= 599, "Invalid HTTP response status")
      if (code < 200 || code == 204 || code == 205) Delivery.Empty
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

  private enum Position {
    case Remaining(count: Long)
    case Unbounded, Surplus
  }

  /** Only this source's EOF discharges its release obligation. Report
    * framing errors where they originate, before a consumer can catch
    * them or propagate them through another response's finalizer.
    */
  def bytes[R](
    source: Stream[RIO[R, *], Bytes],
    length: Option[Long],
    end: UIO[Unit],
    report: Throwable => UIO[Unit]
  ): ZStream[R, Throwable, Byte] = {
    import Position.*
    def reject(error: IOException) = report(error) *> ZIO.fail(error)

    // Keep the pull interruptible. Once EOF arrives, record it before
    // returning control to a possibly interrupted consumer.
    val pull = ZIO.uninterruptibleMask { restore =>
      restore(ZIO.suspend(source.pull())).flatMap {
        case None => end.as(Option.empty[Bytes])
        case some => ZIO.succeed(some)
      }
    }

    def read(position: Position): RIO[R, Option[(Chunk[Byte], Position)]] = position match {
      case Surplus => reject(new SurplusBody)
      case _ => pull.flatMap {
        case None => position match {
          case Remaining(left) if left > 0 => reject(new ShortBody)
          case _                           => ZIO.none
        }
        case Some(value) => ZIO.attempt(Chunk.fromArray(value.as[Array[Byte]])).flatMap { bytes =>
          if (bytes.isEmpty) read(position)
          else position match {
            case Remaining(0) => reject(new SurplusBody)
            // Emit the legal prefix before failing, without pulling again.
            case Remaining(left) if bytes.length > left => ZIO.some((bytes.take(left.toInt), Surplus))
            case Remaining(left) => ZIO.some((bytes, Remaining(left - bytes.length)))
            case _               => ZIO.some((bytes, Unbounded))
          }
        }
      }
    }
    ZStream.unfoldChunkZIO(length.fold[Position](Unbounded)(Remaining(_)))(read)
  }

  final class ShortBody extends IOException("Response ended before Content-Length")
  final class SurplusBody extends IOException("Response exceeds Content-Length")
}
