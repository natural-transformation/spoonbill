package spoonbill.effect.io

import java.io.{IOException, InputStream}
import java.util.Arrays
import java.util.concurrent.{Executor, Executors}
import java.util.zip.InflaterInputStream
import scala.concurrent.ExecutionContext
import spoonbill.data.BytesLike
import spoonbill.effect.{Effect, Stream}

object JavaIO {

  // Future, Cats Effect 2 and Monix submit blocking work to the supplied
  // executor. A waiting input must leave the global pool free to feed it.
  // Idle workers expire. Do not copy the submitting thread's local state.
  private val readers = readerContext(Executors.newCachedThreadPool { task =>
    val thread = new Thread(null, task, "spoonbill-input", 0L, false)
    thread.setDaemon(true)
    thread.setContextClassLoader(ClassLoader.getSystemClassLoader)
    thread
  })

  // Cached workers can serve different applications. Scope the loader to
  // each submission, including any continuation that runs on this worker.
  private[io] def readerContext(executor: Executor): ExecutionContext =
    ExecutionContext.fromExecutor { task =>
      val loader = Thread.currentThread().getContextClassLoader
      executor.execute { () =>
        val worker = Thread.currentThread()
        val previous = worker.getContextClassLoader
        worker.setContextClassLoader(loader)
        try task.run()
        finally worker.setContextClassLoader(previous)
      }
    }

  /** Read an existing input in chunks of at most `chunkSize` bytes.
    * A nonpositive chunk size throws `IllegalArgumentException` at the call site.
    * Future, Cats Effect 2 and Monix use dedicated cached daemon threads.
    * Each reader task uses the submitting thread's context class loader.
    * Cats Effect 3 and ZIO use their own blocking pools. Limit simultaneous
    * inputs and set read timeouts on sources that can wait indefinitely.
    * Closing an input may leave a read blocked until the producer responds.
    *
    * An ordinary input reporting zero available bytes gets a one-byte read.
    * Consider a `BufferedInputStream` for bulk data from such an input.
    * Avoid `PipedInputStream` across long pauses. Its writer can see a dead
    * reader when the thread that performed the last read retires.
    *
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
        F.blocking {
          // A codec may load a class or native library on first use. A
          // LinkageError escaping a Future worker would strand the pull.
          try ((), readChunk[B](input, chunkSize))
          catch { case missing: LinkageError => throw new IOException("Cannot link input codec", missing) }
        }(readers)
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
