/*
 * Copyright 2017-2020 Aleksey Fomkin
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package spoonbill.effect.io

import java.io.{BufferedReader, FileInputStream, FileOutputStream, FileReader, OutputStream}
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.ExecutionContext
import scala.util.control.NonFatal
import spoonbill.data.BytesLike
import spoonbill.effect.{Effect, Stream}
import spoonbill.effect.syntax.*

object FileIO {

  def readBytes[F[_]: Effect, B: BytesLike](path: Path): F[Stream[F, B]] = {
    val inputStream = new FileInputStream(path.toFile)
    JavaIO.fromInputStream(inputStream)
  }

  def readLines[F[_]: Effect](path: Path): F[Stream[F, String]] =
    Stream.unfoldResource[F, BufferedReader, Unit, String](
      default = (),
      create = Effect[F].delay(new BufferedReader(new FileReader(path.toFile))),
      loop = (reader, _) =>
        Effect[F].delay {
          ((), Option(reader.readLine()))
        }
    )

  /**
   * Write chunks in order. Each execution opens the file and reports open,
   * write and close errors through the effect. A failed transfer leaves
   * any bytes already written in place.
   * {{{
   *   chunks.to(FileIO.write(path, append = true))
   * }}}
   */
  def write[F[_]: Effect, B: BytesLike](path: Path, append: Boolean = false): Stream[F, B] => F[Unit] =
    stream => writeTo(stream)(new FileOutputStream(path.toFile, append))

  private enum Output {
    case Pending, Writing, CloseRequested, Released
    case Open(stream: OutputStream)
  }

  // Monix and Cats Effect 2 can run cleanup concurrently with the opener
  // or the single writer. Only an idle handle can be closed by cleanup.
  private final class OutputOwner {
    import Output.*
    private val state = new AtomicReference[Output](Pending)

    private def cancelled(): Nothing = throw new CancellationException("File write cancelled")

    def acquire(create: => OutputStream): Open = {
      if (state.get() == Released) cancelled()
      val handle = new Open(create)
      if (!state.compareAndSet(Pending, handle)) {
        handle.stream.close()
        cancelled()
      }
      handle
    }

    def write(handle: Open, bytes: Array[Byte]): Unit = {
      if (!state.compareAndSet(handle, Writing)) cancelled()
      try handle.stream.write(bytes)
      finally {
        // Only cancellation can prevent handing the same handle back.
        if (!state.compareAndSet(Writing, handle)) {
          state.set(Released)
          try handle.stream.close()
          catch { case NonFatal(_) => () }
        }
      }
      // Some runtimes can keep executing synchronous pulls after cancellation.
      if (state.get() == Released) cancelled()
    }

    def release(): Unit = {
      val previous = state.getAndUpdate {
        case Writing | CloseRequested => CloseRequested
        case _                        => Released
      }
      previous match {
        case Open(out) => out.close()
        case _         => ()
      }
    }
  }

  private[io] def writeTo[F[_], B: BytesLike](stream: Stream[F, B])(open: => OutputStream)(using
    F: Effect[F]
  ): F[Unit] =
    F.delayAsync {
      val owner = new OutputOwner
      val write = F.delay(owner.acquire(open)).flatMap { handle =>
        copy(stream, bytes => owner.write(handle, bytes))
      }

      // Report close errors on success. On failure or cancellation, cleanup
      // must leave the original outcome intact.
      F.guarantee(write.after(F.delay(owner.release())))(F.delay(owner.release()).recover { case NonFatal(_) => () })
    }

  private def copy[F[_], B: BytesLike](stream: Stream[F, B], write: Array[Byte] => Unit)(using
    F: Effect[F]
  ): F[Unit] = {
    // Built-in Futures run callbacks inline. Trampoline the next pull when
    // chunks are ready immediately. Other effects keep their own scheduler.
    val trampoline = F.isInstanceOf[Effect.BuiltinFutureEffect]

    // Return the recursive effect directly. A recover around each step
    // retains one callback per chunk until the whole file finishes.
    def loop(): F[Unit] =
      F.delayAsync(stream.pull()).flatMap {
        case None => F.unit
        case Some(chunk) =>
          F.delay(write(BytesLike[B].asArray(chunk))).flatMap { _ =>
            if (trampoline) F.fork(loop())(ExecutionContext.parasitic)
            else loop()
          }
      }
    loop()
  }
}
