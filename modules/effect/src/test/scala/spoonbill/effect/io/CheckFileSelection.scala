package spoonbill.effect.io

import java.io.IOException
import java.nio.file.{Files, Path}
import scala.concurrent.{Await, Future}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import spoonbill.data.Bytes

/** Compare the actual selection and the bytes served after replacing the
  * path with the decisions in SpoonbillCore.FileSelection.
  */
object CheckFileSelection {
  private def size(text: String): Option[Long] = if (text == "-") None else Some(text.stripPrefix("+").toLong)
  private def render(value: Option[Long]): String = value.fold("-")(n => s"+$n")
  private def await[A](future: Future[A]): A = Await.result(future, 10.seconds)

  def main(args: Array[String]): Unit = {
    val rows = Files.readAllLines(Path.of(args(0))).asScala
    require(rows.size == 1559 && rows.distinct.size == rows.size)
    val file = Files.createTempFile("selection", ".bin")
    try rows.foreach { line =>
      val cells = line.split("\t").toList
      val answer = cells.init match {
        case List("open", key, time, chosen, current, opened, boundary) =>
          FileSelection.accepts(FileSelection.Key.valueOf(key), time.toBoolean, size(chosen), size(current),
            size(opened), boundary.toBoolean).toString
        case List("output", state, event, next) =>
          import FileOutputMachine.*
          val (after, action) = step(State.valueOf(state), Event.valueOf(event))
          require(after.toString == next, line)
          action.toString
        case List("live") => render(await(FileIO.download[Future](file)).length)
        case List("capture", limit, count) =>
          val bytes = Array.fill[Byte](count.toInt)(42)
          Files.write(file, bytes)
          val result = try Some(await(FileIO.snapshot[Future](file, limit.toInt)))
                       catch { case _: IOException => None }
          Files.write(file, Array[Byte](0))
          result.fold("-") { chosen =>
            val body = await(chosen.stream[Future]().fold(Bytes.empty)(_ ++ _))
            require(body.asArray.sameElements(bytes), line)
            "+" + render(chosen.length)
          }
        case _ => sys.error(line)
      }
      require(answer == cells.last, s"$line returned $answer")
    } finally Files.delete(file)
    println(s"File selection matches all ${rows.size} Lean rows")
  }
}
