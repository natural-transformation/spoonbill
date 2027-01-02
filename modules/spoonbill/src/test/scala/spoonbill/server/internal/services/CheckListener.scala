package spoonbill.server.internal.services

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

object CheckListener {
  import ListenerMachine.*

  def main(args: Array[String]): Unit = {
    val rows = Files.readAllLines(Path.of(args(0))).asScala
    require(rows.distinct.length == 120 && rows.length == 120)
    rows.foreach { line =>
      line.split("\t") match {
        case Array(p, n, c, s, after, admission, done) =>
          val phase = Phase.valueOf(p)
          val (limit, open, pending) = (n.toInt, c.toInt, s.toInt)
          require(unbind(phase).toString == after, line)
          require(permit(phase, limit, open, pending).toString == admission, line)
          require(finished(phase, open, pending) == done.toBoolean, line)
        case _ => sys.error(line)
      }
    }
    println(s"Listener matched ${rows.size} Lean decisions")
  }
}
