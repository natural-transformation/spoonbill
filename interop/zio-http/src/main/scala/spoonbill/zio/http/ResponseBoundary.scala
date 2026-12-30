package spoonbill.zio.http

import java.io.IOException
import spoonbill.data.Bytes
import spoonbill.effect.Stream
import spoonbill.web.Headers
import zio.{Chunk, RIO, ZIO}
import zio.stream.ZStream

/** Resolve the response length once. ZIO HTTP owns the wire headers. */
private[http] object ResponseBoundary {
  final case class Metadata(fields: Seq[(String, String)], length: Option[Long])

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
    case Surplus
  }

  // Netty trusts the emitted bytes. If a chunk straddles the boundary,
  // emit the allowed prefix before failing, without another source pull.
  def fixed[R](source: Stream[RIO[R, *], Bytes], length: Long): ZStream[R, Throwable, Byte] = {
    import Position.*
    def read(left: Long): RIO[R, Option[(Chunk[Byte], Position)]] = ZIO.suspend(source.pull()).flatMap {
      case None if left > 0 => ZIO.fail(new ShortBody)
      case None             => ZIO.none
      case Some(value) =>
        ZIO.attempt(Chunk.fromArray(value.as[Array[Byte]])).flatMap { bytes =>
          // An empty chunk after the final byte cannot start another write.
          if (bytes.isEmpty) read(left)
          else if (left == 0) ZIO.fail(new SurplusBody)
          else if (bytes.length > left) ZIO.some((bytes.take(left.toInt), Surplus))
          else ZIO.some((bytes, Remaining(left - bytes.length)))
        }
    }
    ZStream.unfoldChunkZIO(Remaining(length): Position) {
      case Surplus         => ZIO.fail(new SurplusBody)
      case Remaining(left) => read(left)
    }
  }

  final class ShortBody extends IOException("Response ended before Content-Length")
  final class SurplusBody extends IOException("Response exceeds Content-Length")
}
