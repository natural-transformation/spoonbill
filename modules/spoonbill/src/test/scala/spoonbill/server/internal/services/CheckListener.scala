package spoonbill.server.internal.services

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

object CheckListener {
  import ListenerMachine.*

  private def activity(value: String): Activity =
    if (value == "closed") Activity.Closed else Activity.Live(value.toLong)

  def main(args: Array[String]): Unit = {
    val rows = Files.readAllLines(Path.of(args(0))).asScala
    require(rows.distinct.length == 472 && rows.length == 472)
    rows.foreach { line =>
      line.split("\t") match {
        case Array("capacity", p, n, c, s, after, admission, done) =>
          val phase = Phase.valueOf(p)
          val (limit, open, pending) = (n.toInt, c.toInt, BigInt(s))
          require(unbind(phase).toString == after, line)
          require(permit(phase, limit, open).toString == admission, line)
          require(finished(phase, open, pending) == done.toBoolean, line)
        case Array("retry", p, previous, after) =>
          require(failedAccept(Phase.valueOf(p), previous.toBoolean).toString == after, line)
        case Array("move", before, now, n, after) =>
          require(step(activity(before), Event.Moved(now.toLong, n.toInt)) == activity(after), line)
        case Array("check", before, now, limit, after) =>
          require(step(activity(before), Event.Check(now.toLong, limit.toLong)) == activity(after), line)
        case Array("close", before, after) =>
          require(step(activity(before), Event.Close) == activity(after), line)
        case _ => sys.error(line)
      }
    }
    println(s"Listener matched ${rows.size} Lean decisions")
  }
}
