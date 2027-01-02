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

import java.io.{ByteArrayInputStream, FileInputStream, FileOutputStream, IOException, OutputStream}
import java.nio.channels.{Channels, FileChannel}
import java.nio.file.{Files, Path, StandardOpenOption}
import java.util.concurrent.CancellationException
import scala.util.Using
import scala.util.control.NonFatal
import spoonbill.data.{Bytes, BytesLike}
import spoonbill.effect.{Effect, StateCell, Stream}
import spoonbill.effect.syntax.*

object FileIO {

  /** Validate the path in F and sample up to 256 bytes at the end of a
    * regular file. Only the first pull obtains the streaming handle.
    * Replacement, truncation or a changed sample fails that pull with
    * StreamOpeningException. An append on the same file is allowed.
    * Never pair a mutable path with an independently measured length.
    */
  def readBytes[F[_]: Effect, B: BytesLike](path: Path): F[Stream[F, B]] =
    JavaIO.blocking(bytes[F, B](FileSelection.prepare(path)))

  private def bytes[F[_]: Effect, B: BytesLike](selection: FileSelection): Stream[F, B] =
    selection.stream[F, B](input => () => JavaIO.readChunk[B](input, JavaIO.DefaultChunkSize))

  /** As readBytes, with the platform default charset of FileReader. */
  def readLines[F[_]: Effect](path: Path): F[Stream[F, String]] =
    JavaIO.blocking(FileSelection.prepare(path).lines[F])

  /** One source of truth for both the content and its optional wire length.
    * Each call to stream gives the consumer a new cursor.
    */
  sealed abstract class Download private[FileIO] {
    def length: Option[Long]
    def stream[F[_]: Effect](): Stream[F, Bytes]
  }

  private final class Live(selection: FileSelection) extends Download {
    def length: Option[Long] = None
    def stream[F[_]: Effect](): Stream[F, Bytes] = bytes[F, Bytes](selection)
  }

  private final class Snapshot(content: Array[Byte]) extends Download {
    def length: Option[Long] = Some(content.length.toLong)
    // Each read copies into a fresh chunk. Bytes may expose its backing array.
    def stream[F[_]: Effect](): Stream[F, Bytes] =
      Stream.onFirstPull(JavaIO.fromInputStream[F, Bytes](new ByteArrayInputStream(content)))
  }

  /** Prepare an unsized file. Preparation retains no open handle. */
  def download[F[_]: Effect](path: Path): F[Download] =
    JavaIO.blocking(new Live(FileSelection.prepare(path)))

  /** Capture up to maxBytes in memory and close the handle before returning.
    * The retained bytes, including an empty file, determine the exact length.
    * A concurrent in-place edit can affect which bytes are captured. Publish
    * a completed file by rename when a consistent application version matters.
    */
  def snapshot[F[_]: Effect](path: Path, maxBytes: Int): F[Download] =
    JavaIO.blocking {
      require(maxBytes >= 0, "maxBytes must be nonnegative")
      Using.resource(new FileInputStream(path.toFile)) { input =>
        val captured = input.readNBytes(maxBytes)
        if (input.read() != -1) throw new IOException(s"$path exceeds the snapshot limit of $maxBytes bytes")
        new Snapshot(captured)
      }
    }

  /**
   * Write chunks in order. The file opens when the effect runs. Open, write
   * and close errors are reported through the effect. A failed transfer
   * keeps the previous regular file intact until the first nonempty
   * chunk. After writing starts, failures leave the written prefix.
   * With append disabled, successful EOF with no data replaces the
   * file with an empty file. Direct self-copies and appends are refused.
   * Keep input and output distinct after mapping a file stream too.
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
    stream => transfer(stream) {
      stream match {
        case file: FileSelection.Selected[?, ?] if file.sameFile(path) =>
          throw new IOException(s"Source and destination are the same file: $path")
        case _ => ()
      }
      // Validate and acquire the destination before consuming anything.
      // Delay truncation without reopening a possibly different pathname.
      val file = path.toFile
      if (!append && (Files.isRegularFile(path) || Files.notExists(path))) {
        val channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        Target(Channels.newOutputStream(channel), () => { channel.truncate(0L); () })
      } else Target(new FileOutputStream(file, append))
    }

  private final case class Target(output: OutputStream, begin: () => Unit = () => ())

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

    def acquire(create: => Target): Target = {
      stopIfReleased()
      val target = create
      proceed(send(Event.Opened, Some(target.output)))
      target
    }

    def finish(target: Target): Unit =
      if (held.get.state == State.Fresh) commit(target, Array.emptyByteArray)

    def write(target: Target, bytes: Array[Byte]): Unit =
      if (bytes.nonEmpty) commit(target, bytes) else stopIfReleased()

    private def commit(target: Target, bytes: Array[Byte]): Unit = {
      val command = send(Event.Write)
      if (command != Command.Begin) proceed(command)
      try {
        if (command == Command.Begin) target.begin()
        if (bytes.nonEmpty) target.output.write(bytes)
      } finally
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
  ): F[Unit] = transfer(stream)(Target(open))

  private def transfer[F[_], B: BytesLike](stream: Stream[F, B])(open: => Target)(using F: Effect[F]): F[Unit] = {
    // A second run would empty the file, write only what the stream still
    // has and report success. It is refused before it can touch the first one.
    val owner = new OutputOwner
    val book = Effect.bookkeeping(F)
    book.flatMap(F.delay(owner.start())) { _ =>
      val write = book.flatMap(F.delay(owner.acquire(open))) { target =>
        Stream.foreachPull(F.delayAsync(stream.pull())) { chunk =>
          F.delay(owner.write(target, BytesLike[B].asArray(chunk)))
        }.after(F.delay(owner.finish(target)))
      }

      // Report close errors on success. On failure or cancellation, cleanup
      // must leave the original outcome intact.
      book.guarantee(book.flatMap(write)(_ => book.delay(owner.release()))) {
        book.recover(book.delay(owner.release())) { case NonFatal(_) => () }
      }
    }
  }
}
