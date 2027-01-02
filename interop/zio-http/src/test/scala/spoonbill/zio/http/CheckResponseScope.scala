package spoonbill.zio.http

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import zio.{Ref, Runtime, UIO, Unsafe, ZIO}
import zio.http.netty.server.TestRequest

/** Replay the real request-scope implementation against Lean histories.
  * Each observation records the event that ran a release and the event
  * that registered it, so early execution and replay are visible too.
  */
object CheckResponseScope {
  private def trace(events: String): UIO[String] = {
    val request = new TestRequest
    for {
      observed <- Ref.make((0, Vector.empty[String]))
      _ <- ZIO.foreachDiscard(events.toList.zipWithIndex) { (event, i) =>
        val release = observed.update { (at, prior) => (at, prior :+ s"$at:$i") }
        val step = event match {
          case 'a' => request.scope.onEnd(release)
          case 'b' => request.scope.onEndOrNow(release)
          case 'e' => request.end
        }
        observed.update { (_, prior) => (i, prior) } *> step
      }
      result <- observed.get.map(_._2)
    } yield if (result.isEmpty) "-" else result.mkString(",")
  }

  def main(args: Array[String]): Unit = {
    val rows = Files.readAllLines(Path.of(args(0))).asScala.map(_.split("\t"))
    val histories = rows.map(_.head)
    require(histories.distinct.size == 364 && histories.size == 364 &&
      histories.forall(_.matches("[abe]{0,5}ee")), "Incomplete request lifetime table")
    val replay = ZIO.foreachDiscard(rows) { row =>
      trace(row.head).map(actual => require(actual == row(1), s"${row.head} expected ${row(1)}, got $actual"))
    }
    Unsafe.unsafe(implicit u => Runtime.default.unsafe.run(replay).getOrThrowFiberFailure())
    println(s"Checked ${rows.size} request release histories")
  }
}
