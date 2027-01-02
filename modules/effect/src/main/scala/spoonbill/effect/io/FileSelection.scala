package spoonbill.effect.io

import java.io.{BufferedReader, FileInputStream, FileNotFoundException, IOException, InputStreamReader}
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.{AccessDeniedException, AccessMode, Files, FileSystemException, NoSuchFileException, Path}
import java.nio.file.attribute.BasicFileAttributes
import scala.util.Using
import scala.util.control.NonFatal
import spoonbill.effect.{Effect, Stream, StreamOperation}

/** An observed path, never a promise of immutable content or an HTTP length.
  * Metadata detects ordinary replacements. It cannot identify every filesystem
  * incarnation, or prevent a concurrent writer from modifying an open file.
  */
private[io] final class FileSelection private (
  path: Path,
  chosen: FileSelection.Attributes,
  boundary: Array[Byte]
) {
  import FileSelection.*

  def stream[F[_]: Effect, A](reader: FileInputStream => () => Option[A]): Stream[F, A] =
    open { (input, held) =>
      val read = reader(input)
      new Stream[F, A] {
        def pull(): F[Option[A]] = JavaIO.blocking {
          val item = closeOnFailure(input)(read())
          if (item.isEmpty) input.close()
          item
        }(using held)
        def cancel(): F[Unit] = JavaIO.blocking(input.close())(using held)
      }
    }

  def lines[F[_]: Effect]: Stream[F, String] = open { (input, held) =>
    val reader = new BufferedReader(new InputStreamReader(input))
    new FileLines(input, reader, chosen.size.isDefined)(using held)
  }

  /** Open, validate and construct the reader in one worker turn. Until the
    * turn returns a stream, this method owns the descriptor on every failure.
    */
  private def open[F[_]: Effect, A](build: (FileInputStream, Effect[F]) => Stream[F, A]): Stream[F, A] = {
    val deferred = Stream.onFirstPull[F, A] {
      JavaIO.blocking {
        val input = new FileInputStream(path.toFile)
        closeOnFailure(input) {
          val current = observe(path)
          val channel = input.getChannel
          val opened = current.size.map(_ => channel.size())
          val sameBoundary = chosen.size.forall { end =>
            current.size.isDefined && boundary.length == math.min(end, SampleBytes.toLong) &&
              java.util.Arrays.equals(tail(channel, end), boundary)
          }
          if (!accepts(chosen.compare(current), chosen.modified == current.modified,
              chosen.size, current.size, opened, sameBoundary))
            throw new IOException(s"File changed before opening: $path")
          // No application continuation hook can preempt closure once acquired.
          build(input, Effect.bookkeeping(Effect[F]))
        }
      }
    }
    new Selected(path, chosen.key, deferred)
  }
}

private[io] object FileSelection {
  /** A direct file-to-file transfer can check both names before opening
    * its destination. Never propagate identity through arbitrary transforms.
    */
  final class Selected[F[_]: Effect, A](path: Path, key: Option[AnyRef], source: Stream[F, A])
      extends Stream[F, A] {
    def pull(): F[Option[A]] = source.pull()
    def cancel(): F[Unit] = source.cancel()

    def sameFile(destination: Path): Boolean =
      path == destination || (Files.exists(destination) && (
        key.exists(_ == Files.readAttributes(destination, classOf[BasicFileAttributes]).fileKey()) ||
          (Files.exists(path) && Files.isSameFile(path, destination))
      ))
  }

  enum Key { case Same, Unknown, Different }

  private final case class Attributes(key: Option[AnyRef], modified: java.nio.file.attribute.FileTime, size: Option[Long]) {
    def compare(other: Attributes): Key =
      if (key != other.key) Key.Different
      else if (key.isDefined) Key.Same
      else Key.Unknown
  }

  private val SampleBytes = 256

  // Positional reads leave the stream at byte zero. A concurrent truncation
  // can cause a short sample. It cannot provide evidence of an append.
  private def tail(channel: FileChannel, end: Long): Array[Byte] = {
    val block = ByteBuffer.allocate(math.min(end, SampleBytes.toLong).toInt)
    val from = end - block.capacity()
    while (block.hasRemaining && channel.read(block, from + block.position()) > 0) ()
    if (block.hasRemaining) java.util.Arrays.copyOf(block.array(), block.position()) else block.array()
  }

  private def observe(path: Path): Attributes = {
    val info = Files.readAttributes(path, classOf[BasicFileAttributes])
    if (info.isDirectory) throw new FileNotFoundException(s"$path (Is a directory)")
    Attributes(Option(info.fileKey()), info.lastModifiedTime(), Option.when(info.isRegularFile)(info.size()))
  }

  def prepare(path: Path): FileSelection = {
    path.toFile // Refuse providers that cannot supply a FileInputStream before returning a stream.
    try {
      val chosen = observe(path)
      path.getFileSystem.provider().checkAccess(path, AccessMode.READ)
      // Never retain the sampling handle, even if the request disappears.
      // Opening a pipe here could block until a writer arrives.
      val boundary = chosen.size match {
        case Some(end) if end > 0 => Using.resource(FileChannel.open(path))(tail(_, end))
        case _ => Array.emptyByteArray
      }
      new FileSelection(path, chosen, boundary)
    } catch {
      case error: FileSystemException =>
        val reason = error match {
          case _: NoSuchFileException   => "No such file or directory"
          case _: AccessDeniedException => "Permission denied"
          case other => Option(other.getReason).getOrElse(other.getMessage)
        }
        throw new FileNotFoundException(s"$path ($reason)").initCause(error)
    }
  }

  /** A keyless filesystem cannot establish that growth was on this file.
    * Even a matching key and sample cannot rule out all in-place edits.
    */
  def accepts(key: Key, sameTime: Boolean, chosen: Option[Long], current: Option[Long],
      opened: Option[Long], boundary: Boolean): Boolean = (chosen, current, opened) match {
    case (None, None, None) => key == Key.Same || (key == Key.Unknown && sameTime)
    case (Some(old), Some(now), Some(seen)) =>
      key != Key.Different && boundary && old <= now && now <= seen &&
        ((old == seen && sameTime) || (key == Key.Same && old < seen))
    case _ => false
  }

  private[io] def closeOnFailure[A](input: FileInputStream)(task: => A): A =
    try StreamOperation.protect(task)
    catch {
      case NonFatal(primary) =>
        try StreamOperation.protect(input.close())
        catch { case NonFatal(cleanup) if cleanup ne primary => primary.addSuppressed(cleanup) }
        throw primary
    }
}
