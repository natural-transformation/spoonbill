package spoonbill.effect.io

import java.io.{IOException, InputStream}
import java.util.Arrays
import java.util.zip.InflaterInputStream
import scala.concurrent.ExecutionContext
import spoonbill.data.BytesLike
import spoonbill.effect.{Effect, Stream}

object JavaIO {

  /** Read an existing input in chunks of at most `chunkSize` bytes.
    * Each pull may wait for data. A short read yields its bytes immediately.
    * The stream closes the input at EOF, on read failure or on explicit cancellation.
    */
  def fromInputStream[F[_]: Effect, B: BytesLike](
    inputStream: InputStream,
    chunkSize: Int = 8192 * 50
  ): F[Stream[F, B]] = {
    require(chunkSize > 0, "chunkSize must be positive")
    val F = Effect[F]
    Stream.unfoldResource[F, InputStream, Unit, B](
      default = (),
      create = F.pure(inputStream),
      // Some adapters submit blocking work as soon as it is constructed.
      // Keep submission inside the pull even on those lazy runtimes.
      loop = (input, _) => F.delayAsync {
        F.blocking(((), readChunk[B](input, chunkSize)))(ExecutionContext.global)
      }
    )
  }

  private def readChunk[B: BytesLike](input: InputStream, limit: Int): Option[B] = {
    // The default bulk read may wait for every requested byte. When
    // nothing is ready, wait for just one. InflaterInputStream has its
    // own bulk read and advertises a 0/1 end flag instead of a byte count.
    val size = input match {
      case _: InflaterInputStream => math.min(limit, 8192)
      case _                      => math.min(limit, math.max(1, input.available()))
    }
    val buffer = new Array[Byte](size)
    input.read(buffer) match {
      case -1 => None
      case n if n <= 0 || n > size => throw new IOException(s"Invalid read count $n for a $size-byte buffer")
      case n => Some(BytesLike[B].wrapArray(if (n == size) buffer else Arrays.copyOf(buffer, n)))
    }
  }
}
