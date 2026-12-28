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
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal
import spoonbill.data.BytesLike
import spoonbill.effect.{Effect, StateCell, Stream}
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
   * Write chunks in order. The file opens when the effect runs. Open, write
   * and close errors are reported through the effect. A failed transfer
   * leaves any bytes already written in place.
   *
   * Each application of the sink returns a single-use effect. Repeating that
   * effect fails before opening the file, even if the first run failed or
   * is still in progress. To retry, obtain a fresh stream from the beginning
   * and apply the sink again. Reusing the original stream cannot rewind it.
   * {{{
   *   chunks.to(FileIO.write(path, append = true))
   * }}}
   */
  def write[F[_]: Effect, B: BytesLike](path: Path, append: Boolean = false): Stream[F, B] => F[Unit] =
    stream => writeTo(stream)(new FileOutputStream(path.toFile, append))

  /** Runs [[FileOutputMachine]] for one write. The handle changes together with the state. */
  private final class OutputOwner {
    import FileOutputMachine.{Command, Event, State}

    private case class Held(state: State, handle: Option[OutputStream])
    private val held = new StateCell(Held(State.Unused, None))

    private def send(event: Event, opened: Option[OutputStream] = None): Command = {
      val (command, close) = held.modify { before =>
        val (state, command) = FileOutputMachine.step(before.state, event)
        val handle           = before.handle.orElse(opened)
        // Detach the handle in the same step that claims the close. A caller
        // can keep the completed effect alive indefinitely.
        if (command == Command.Close) (Held(state, None), (command, handle))
        else (Held(state, handle), (command, None))
      }
      close.foreach(_.close())
      command
    }

    private def cancelled(): Nothing            = throw new CancellationException("File write cancelled")
    private def stopIfReleased(): Unit          = if (held.get.state == State.Released) cancelled()
    private def proceed(command: Command): Unit = if (command != Command.Proceed) cancelled()

    def start(): Unit =
      if (send(Event.Start) == Command.Refuse)
        throw new IllegalStateException("This file write has already run. Apply the sink to a new stream.")

    def acquire(create: => OutputStream): OutputStream = {
      stopIfReleased()
      val handle = create
      proceed(send(Event.Opened, Some(handle)))
      handle
    }

    def write(handle: OutputStream, bytes: Array[Byte]): Unit = {
      proceed(send(Event.Write))
      try handle.write(bytes)
      finally
        // Only a cancelled write closes its handle here. Nobody waits for the outcome.
        try send(Event.Written)
        catch { case NonFatal(_) => () }
      // Some runtimes can keep executing synchronous pulls after cancellation.
      stopIfReleased()
    }

    def release(): Unit = { send(Event.Release); () }
  }

  private[io] def writeTo[F[_], B: BytesLike](stream: Stream[F, B])(open: => OutputStream)(using
    F: Effect[F]
  ): F[Unit] = {
    // A second run would empty the file, write only what the stream still
    // has and report success. It is refused before it can touch the first one.
    val owner = new OutputOwner
    F.delay(owner.start()).flatMap { _ =>
      val write = F.delay(owner.acquire(open)).flatMap { handle =>
        copy(stream, bytes => owner.write(handle, bytes))
      }

      // Report close errors on success. On failure or cancellation, cleanup
      // must leave the original outcome intact.
      F.guarantee(write.after(F.delay(owner.release())))(F.delay(owner.release()).recover { case NonFatal(_) => () })
    }
  }

  private def copy[F[_], B: BytesLike](stream: Stream[F, B], write: Array[Byte] => Unit)(using
    F: Effect[F]
  ): F[Unit] = {
    // Future callbacks can run inline, including through a composed instance.
    // Use that instance's fork for the next pull. Other effects keep their scheduler.
    val trampoline = F.unit.isInstanceOf[Future[?]]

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
