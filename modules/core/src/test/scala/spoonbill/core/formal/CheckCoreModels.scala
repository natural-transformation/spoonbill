package spoonbill.core.formal

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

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
  private val tables: Vector[ModelTable] = Vector(
    BasicsModel.versions,
    BasicsModel.deadlines,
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
    Sha256DigestModel.table
  )

  def main(arguments: Array[String]): Unit = {
    val directory = arguments match {
      case Array(path) => Path.of(path)
      case _           => throw new IllegalArgumentException("usage: CheckCoreModels <directory of tables>")
    }
    val reports = tables.map(_.check(directory))
    reports.foreach(report => println(s"${report.name}: ${report.rows} rows, ${report.problems.size} problems"))
    // A table that no Scala check reads would pass without being compared.
    val printed = Files.list(directory).iterator.asScala.map(_.getFileName.toString).toSet
    val unread = (printed -- tables.map(table => s"${table.name}.tsv")).toVector.sorted
      .map(file => s"$file: no Scala check reads this table")
    val problems = reports.flatMap(_.problems) ++ unread
    problems.take(30).foreach(println)
    if (problems.nonEmpty)
      throw new IllegalStateException(s"${problems.size} differences between the Scala code and the Lean models")
    println(s"The Scala code agrees with the Lean models on ${reports.map(_.rows).sum} rows.")
  }
}
