package spoonbill.core.formal

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/**
 * One table of decisions that a Lean model printed (`modules/core/formal`). A
 * row holds an operation, its arguments and the model's answer. Each operation
 * here gives the answer of the Scala code for the same arguments.
 */
private[formal] final case class ModelTable(name: String, operations: Map[String, Vector[String] => String]) {

  /**
   * The rows of `directory/name.tsv` on which the Scala code and the model
   * differ.
   */
  def check(directory: Path): ModelTable.Report = {
    val rows = Files.readAllLines(directory.resolve(s"$name.tsv")).asScala.toVector.filter(_.nonEmpty)
    val differences = rows.zipWithIndex.flatMap { (line, index) =>
      val cells = line.split("\t", -1).toVector
      val problem = operations.get(cells.head) match {
        case None => Some("no Scala operation has this name")
        case Some(operation) =>
          val actual = ModelTable.answer(operation(cells.tail.init))
          Option.when(actual != cells.last)(s"the Scala code answers $actual")
      }
      problem.map(text => s"$name.tsv:${index + 1}: $line\n    $text")
    }
    // An operation without a row was not compared at all.
    val unused = (operations.keySet -- rows.map(_.takeWhile(_ != '\t'))).toVector.sorted
      .map(operation => s"$name.tsv: no row for the operation $operation")
    ModelTable.Report(name, rows.size, differences ++ unused)
  }
}

private[formal] object ModelTable {
  final case class Report(name: String, rows: Int, problems: Vector[String])

  /**
   * The answer, or how the Scala code failed. No model has an exception as an
   * answer, so a decision that throws differs from its model. A factory whose
   * constructor may refuse its values reads that refusal itself
   * (`Codec.built`).
   */
  private def answer(compute: => String): String =
    try compute
    catch { case NonFatal(error) => s"threw:${error.getClass.getName}: ${error.getMessage}" }
}
