package spoonbill.effect.io

import java.io.{Closeable, IOException, InputStream}
import java.util.Arrays
import java.util.concurrent.{Executor, Executors, ThreadFactory}
import java.util.zip.InflaterInputStream
import scala.concurrent.ExecutionContext
import spoonbill.data.BytesLike
import spoonbill.effect.{Effect, Stream}

object JavaIO {

  // Future, Cats Effect 2 and Monix submit blocking work to the supplied
  // executor. A waiting input must leave the global pool free to feed it.
  // Idle workers expire. Do not copy the submitting thread's local state.
  private[io] val readerFactory: ThreadFactory = task => {
    val thread = new Thread(null, task, "spoonbill-input", 0L, false)
    thread.setDaemon(true)
    thread.setContextClassLoader(ClassLoader.getSystemClassLoader)
    thread
  }
  private val readers = readerContext(Executors.newCachedThreadPool(readerFactory))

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
    * On Future and Cats Effect 2 the continuation after a pull can also
    * run on a reader thread. Cats Effect 3 and ZIO use their own blocking pools.
    * Limit simultaneous inputs and set read timeouts on sources that can
    * wait indefinitely.
    * Closing an input may leave a read blocked until the producer responds.
    *
    * Inputs reporting zero or one available byte get a one-byte read,
    * except for direct `InflaterInputStream` instances (including gzip).
    * For bulk data, consider a `BufferedInputStream` around a source such as
    * a `DeflaterInputStream` that uses one as a readiness flag.
    * Avoid thread-bound resources such as Java pipes across long pauses.
    * Either end can see a broken pipe when the last reader or writer retires.
    *
    * The stream closes the input at EOF, on read failure or on explicit cancellation.
    * A `LinkageError` or `StackOverflowError` from reading or closing becomes
    * an `IOException` with its cause attached. Other VM failures such as
    * `OutOfMemoryError` or `InternalError` can leave a pull pending. If
    * `close()` throws one, cancellation can also hang on Cats Effect 2 or
    * Monix. The default ZIO runtime can terminate the process.
    */
  def fromInputStream[F[_]: Effect, B: BytesLike](
    inputStream: InputStream,
    chunkSize: Int = 8192 * 50
  ): F[Stream[F, B]] = {
    require(chunkSize > 0, "chunkSize must be positive")
    val F = Effect[F]
    Stream.unfoldResource[F, Input, Unit, B](
      default = (),
      create = F.pure(new Input(inputStream)),
      // Some adapters submit blocking work as soon as it is constructed.
      // Keep submission inside the pull even on those lazy runtimes.
      loop = (input, _) => F.delayAsync {
        F.blocking {
          ((), input.read[B](chunkSize))
        }(readers)
      }
    )
  }

  private final class Input(stream: InputStream) extends Closeable {
    def read[B: BytesLike](limit: Int): Option[B] = attempt(readChunk[B](stream, limit))
    def close(): Unit = attempt(stream.close())

    // Future workers can die without completing the pull. A missing codec
    // and a deeply nested input can fail on either operation. By this point
    // the nested calls have unwound. Let other VM errors propagate.
    private inline def attempt[A](inline operation: A): A =
      try operation
      catch {
        case missing: LinkageError    => throw new IOException("Cannot link input codec", missing)
        case deep: StackOverflowError => throw new IOException("Input exceeded the thread stack", deep)
      }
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
