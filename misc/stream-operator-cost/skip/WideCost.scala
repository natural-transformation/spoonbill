package probe
import java.lang.management.ManagementFactory
import scala.concurrent.Future
import spoonbill.effect.{Effect, Stream}

/** CPU time and bytes per value of a merge of ready streams, by width. Children of one value refill a slot on every turn. */
object WideCost {
  given Effect[Future] = Effect.futureEffect
  def ready[A](f: Future[A]): A = f.value.get.get
  def main(args: Array[String]): Unit = {
    val bean = ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]
    val line = for ((width, each) <- List((4, 1), (64, 1), (1024, 1), (64, 16), (1024, 16), (4096, 1))) yield {
      val total = 65536
      def round(): Unit = {
        val stream = ready(Stream.emits(0 until total / each).mat[Future]()).flatMapMergeAsync(width)(k => Stream.emits(Vector.fill(each)(k)).mat[Future]())
        var n = 0; while (ready(stream.pull()).nonEmpty) n += 1
        require(n == total)
      }
      for (_ <- 1 to 25) round()
      val cpu = bean.getCurrentThreadCpuTime; val bytes = bean.getCurrentThreadAllocatedBytes
      for (_ <- 1 to 25) round()
      f"$width x $each: ${(bean.getCurrentThreadCpuTime - cpu) / 25.0 / total}%.0f ns, ${(bean.getCurrentThreadAllocatedBytes - bytes) / 25.0 / total}%.0f B"
    }
    println(line.mkString("  |  "))
  }
}
