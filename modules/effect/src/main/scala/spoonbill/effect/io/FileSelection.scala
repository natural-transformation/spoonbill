package spoonbill.effect.io

import java.io.{FileInputStream, FileNotFoundException, IOException}
import java.nio.file.{AccessDeniedException, AccessMode, Files, FileSystemException, NoSuchFileException, Path}
import java.nio.file.attribute.BasicFileAttributes
import scala.util.control.NonFatal
import spoonbill.effect.{Effect, Stream, StreamOperation}

/** An observed path, never a promise of immutable content or an HTTP length.
  * Metadata detects ordinary replacements. It cannot identify every filesystem
  * incarnation, or prevent a concurrent writer from modifying an open file.
  */
private[io] final class FileSelection private (path: Path, chosen: FileSelection.Attributes) {
  import FileSelection.*

  /** Open, validate and construct the reader in one worker turn. Until the
    * turn returns a stream, this method owns the descriptor on every failure.
    */
  def stream[F[_]: Effect, A](reader: FileInputStream => () => Option[A]): Stream[F, A] =
    Stream.onFirstPull[F, A] {
      JavaIO.blocking {
        val input = new FileInputStream(path.toFile)
        closeOnFailure(input) {
          val opened = chosen.size.map(_ => input.getChannel.size())
          if (!accepts(chosen == observe(path), chosen.size, opened))
            throw new IOException(s"File changed before opening: $path")
          val read = reader(input)
          // Preparation and acquisition can still be refused by a built-in
          // continuation hook. Once acquired, a hook cannot preempt the
          // worker turn that reads and closes on failure, or the close itself.
          val held = Effect.bookkeeping(Effect[F])
          new Stream[F, A] {
            def pull(): F[Option[A]] = JavaIO.blocking {
              val item = closeOnFailure(input)(read())
              if (item.isEmpty) input.close()
              item
            }(using held)
            // Close the underlying descriptor directly. BufferedReader.close
            // could wait behind the read that cancellation needs to unblock.
            def cancel(): F[Unit] = JavaIO.blocking(input.close())(using held)
          }
        }
      }
    }
}

private[io] object FileSelection {
  private final case class Attributes(key: Option[AnyRef], modified: java.nio.file.attribute.FileTime, size: Option[Long])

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
      new FileSelection(path, chosen)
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

  def accepts(unchanged: Boolean, chosen: Option[Long], opened: Option[Long]): Boolean =
    unchanged && chosen == opened

  private def closeOnFailure[A](input: FileInputStream)(task: => A): A =
    try StreamOperation.protect(task)
    catch {
      case NonFatal(primary) =>
        try StreamOperation.protect(input.close())
        catch { case NonFatal(cleanup) if cleanup ne primary => primary.addSuppressed(cleanup) }
        throw primary
    }
}
