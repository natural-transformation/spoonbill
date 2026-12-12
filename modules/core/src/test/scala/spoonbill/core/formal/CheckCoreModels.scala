package spoonbill.core.formal

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

/**
 * Compares the Scala code of the core with the Lean models of
 * `modules/core/formal` on the decision tables that the models print:
 *
 * {{{
 * sbt "core/Test/runMain spoonbill.core.formal.CheckCoreModels <directory of tables>"
 * }}}
 *
 * `scripts/verify-core-formal.sh` proves the models, prints the tables and runs
 * this check. A difference means that the Scala code and its model have drifted
 * apart: the theorems then say nothing about the Scala code.
 */
object CheckCoreModels {

  /**
   * How the check says that it stopped before it had compared every row,
   * because the Scala code refused a fixed value that a table is built from.
   * The probes of the check read this line: it is the only failure without a
   * differing row that they count as a catch.
   */
  val Stopped = "The check stopped before it compared every row"

  // Read when the check runs, not when this object is loaded: a model whose fixed
  // values the Scala code refuses then fails inside `main`, which can say so.
  private def tables: Vector[ModelTable] = Vector(
    BasicsModel.versions,
    BasicsModel.deadlines,
    BasicsModel.storageFence,
    BrowserSlotModel.table,
    ViewOwnershipModel.table,
    GrantModel.invocationDecision,
    GrantModel.operationAuthorization,
    BrowserCeremonyModel.table,
    SensitivePresentationModel.table,
    ViewKeyModel.table,
    BrowserReplacementModel.table,
    CapacityModel.table,
    BrowserPolicyModel.table,
    BrowserConfigurationModel.table,
    Sha256DigestModel.table
  )

  def main(arguments: Array[String]): Unit = {
    val directory = arguments match {
      case Array(path) => Path.of(path)
      case _           => throw new IllegalArgumentException("usage: CheckCoreModels <directory of tables>")
    }
    // Reading the tables builds the fixed values of every model, and checking them runs the core.
    val reports =
      try tables.map(_.check(directory))
      catch {
        // An object of the models or of the core could not be built: its initializer threw.
        // A failure of the machine, such as memory that has run out, is an error and not this.
        case error: ExceptionInInitializerError if error.getCause != null && NonFatal(error.getCause) =>
          println(s"$Stopped: ${error.getCause.toString.linesIterator.next()}")
          throw error
      }
    reports.foreach(report => println(s"${report.name}: ${report.rows} rows, ${report.problems.size} problems"))
    // A table that no Scala check reads would pass without being compared.
    val printed = Using.resource(Files.list(directory))(_.iterator.asScala.map(_.getFileName.toString).toSet)
    val unread = (printed -- reports.map(report => s"${report.name}.tsv")).toVector.sorted
      .map(file => s"$file: no Scala check reads this table")
    val problems = reports.flatMap(_.problems) ++ unread
    problems.take(30).foreach(println)
    if (problems.nonEmpty)
      throw new IllegalStateException(s"${problems.size} differences between the Scala code and the Lean models")
    println(s"The Scala code agrees with the Lean models on ${reports.map(_.rows).sum} rows.")
  }
}
