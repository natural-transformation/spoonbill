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
    case Pending, Released
    case Open(stream: OutputStream)
  }

  private[io] def writeTo[F[_], B: BytesLike](stream: Stream[F, B])(open: => OutputStream)(using
    F: Effect[F]
  ): F[Unit] =
    F.delayAsync {
      // One owner per execution. On Monix and Cats Effect 2 cancellation
      // can run the finalizer while the file is still being opened.
      val output = new AtomicReference[Output](Output.Pending)

      def acquire(): OutputStream = {
        if (output.get() == Output.Released) throw new CancellationException("File write cancelled")
        val out = open
        if (!output.compareAndSet(Output.Pending, Output.Open(out))) {
          out.close()
          throw new CancellationException("File write cancelled")
        }
        out
      }

      def release(): Unit = output.getAndSet(Output.Released) match {
        case Output.Open(out) => out.close()
        case _                => ()
      }

      // Report close errors on success. On failure or cancellation, cleanup
      // must leave the original outcome intact.
      val write = F.delay(acquire()).flatMap(out => copy(stream, out))
      F.guarantee(write.after(F.delay(release())))(F.delay(release()).recover { case NonFatal(_) => () })
    }

  private def copy[F[_], B: BytesLike](stream: Stream[F, B], out: OutputStream)(using F: Effect[F]): F[Unit] = {
    // Built-in Futures run callbacks inline. Trampoline the next pull when
    // chunks are ready immediately. Other effects keep their own scheduler.
    val trampoline = F.isInstanceOf[Effect.BuiltinFutureEffect]

    // Return the recursive effect directly. A recover around each step
    // retains one callback per chunk until the whole file finishes.
    def loop(): F[Unit] =
      F.delayAsync(stream.pull()).flatMap {
        case None => F.unit
        case Some(chunk) =>
          F.delay(out.write(BytesLike[B].asArray(chunk))).flatMap { _ =>
            if (trampoline) F.fork(loop())(ExecutionContext.parasitic)
            else loop()
          }
      }
    loop()
  }
}
