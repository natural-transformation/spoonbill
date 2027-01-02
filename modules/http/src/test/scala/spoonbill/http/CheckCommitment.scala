package spoonbill.http

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import spoonbill.effect.io.ExactLength.*
import spoonbill.web.ResponseCommitment.*

/** Replay the tables generated from the same functions Lean proves. */
object CheckCommitment {
  private def size(text: String): Option[Long] = if (text == "eof") None else Some(text.toLong)

  private def step(position: Position[Long], value: String): String = fixed(position, size(value))(identity) match {
    case Step.Emit(_, n) => s"emit $n"
    case Step.Hold(_) => "hold"
    case Step.Skip => "skip"
    case Step.Complete(_) => "complete"
    case Step.Short => "short"
    case Step.Surplus => "surplus"
  }

  def main(args: Array[String]): Unit = {
    val rows = Files.readAllLines(Path.of(args(0))).asScala
    require(rows.size == 383, s"Expected 383 commitment rows, received ${rows.size}")
    rows.foreach { line =>
      val columns = line.split("\t")
      val actual = columns match {
        case Array("status", code, _) => isFinal(code.toInt).toString
        case Array("checking", n, _) => step(Position.Checking(1L), n)
        case Array("fixed", left, n, _) => step(Position.Reading(left.toLong), n)
        case Array("stage", left, empty, n, _) => stage(Budget(left.toInt, empty.toInt), size(n)) match {
          case Staging.Append(next) => s"append ${next.bytes} ${next.empty}"
          case Staging.Commit => "commit"
          case Staging.TooLarge => "large"
          case Staging.TooManyEmpty => "empty"
        }
      }
      require(actual == columns.last, s"$line yielded $actual")
    }
    println(s"Checked ${rows.size} HTTP commitment decisions")
  }
}
