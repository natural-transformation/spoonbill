package spoonbill.effect.io

import java.io.{BufferedReader, FileInputStream}
import scala.collection.mutable.ArrayDeque
import scala.util.{Failure, Success, Try}
import spoonbill.effect.{Effect, Stream}

/** A single sequential reader owns the buffered results. Keep read-ahead
  * inside the first-pull owner so even a buffered line competes with cancel.
  * Never wait for a second line from a pipe on the first pull.
  */
private[io] final class FileLines[F[_]](
  input: FileInputStream, reader: BufferedReader, regular: Boolean
)(using F: Effect[F]) extends Stream[F, String] {
  private val pending = ArrayDeque.empty[Try[Option[String]]]

  private def read(): Option[String] = FileSelection.closeOnFailure(input) {
    val line = Option(reader.readLine())
    if (line.isEmpty) input.close()
    line
  }

  private def refill(): Option[String] = {
    val first = read()
    if (regular) first.foreach { line =>
      // Bound the lookahead by line count and stop after crossing the
      // character budget. A single line may itself exceed that budget.
      var remaining = 65536 - line.length
      while (remaining > 0 && pending.size < 255) {
        // Leave EOF for the next pull. A log can grow after this batch.
        Try(FileSelection.closeOnFailure(input)(reader.ready())) match {
          case Success(false) => remaining = 0
          case Failure(error) =>
            pending.append(Failure(error))
            remaining = 0
          case Success(true) =>
            val result = Try(read())
            pending.append(result)
            result match {
              case Success(Some(value)) => remaining -= value.length
              case _ => remaining = 0 // The error or EOF follows all completed lines.
            }
        }
      }
    }
    first
  }

  def pull(): F[Option[String]] = F.delayAsync {
    if (pending.isEmpty) JavaIO.blocking(refill())
    else F.fromTry(pending.removeHead())
  }

  // BufferedReader.close can wait behind the read we need to unblock.
  def cancel(): F[Unit] = JavaIO.blocking(input.close())
}
