package spoonbill.effect.proposal

import java.lang.management.ManagementFactory
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import spoonbill.effect.{Effect, Stream as Today}

/** Processor time and memory per value: today's streams and my unpolished trial on the reference machines. Only the order of magnitude counts. */
object Cost {
  private given Effect[Future] = Effect.futureEffect
  private given ExecutionContext = ExecutionContext.parasitic
  private val runtime = new Trial.Runtime(ExecutionContext.global)
  private val bean = ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]
  private def measure(values: Int, warm: Int = 4, times: Int = 5)(run: () => Future[Int]): (Double, Double) = {
    for (_ <- 1 to warm) require(Await.result(run(), 60.seconds) == values)
    val runs = Vector.fill(times) { val id = Thread.currentThread().threadId(); val cpu = bean.getCurrentThreadCpuTime; val bytes = bean.getThreadAllocatedBytes(id); require(Await.result(run(), 60.seconds) == values)
      ((bean.getCurrentThreadCpuTime - cpu).toDouble / values, (bean.getThreadAllocatedBytes(id) - bytes).toDouble / values) }
    (runs.map(_._1).sorted.apply(times / 2), runs.map(_._2).sorted.apply(times / 2)) }
  private final class Count(n: Int) extends Input[Future, Int] { private var k = 0; def read() = if (k == n) Future.successful(None) else { k += 1; Future.successful(Some(k)) }; def interrupt() = Future.unit; def close() = Future.unit }
  private final class Now(n: Int) extends Today[Future, Int] { private var k = 0; def pull() = if (k == n) Future.successful(None) else { k += 1; Future.successful(Some(k)) }; def cancel() = Future.unit }
  private def source(n: Int): Stream[Future, Int] = Stream.resource[Future, Int](_.acquire(Future.successful(new Count(n)))(_.close()))
  private def count(plan: Stream[Future, Int]): Future[Int] = runtime.scoped(_.use(plan)(_.fold(0)((k, _) => k + 1)))
  def main(args: Array[String]): Unit = {
    def row(label: String, now: (Double, Double), next: (Double, Double)) = println(f"${if (Model.patched) "with my changes" else "as written"}%-15s | $label%-46s today ${now._1}%7.0f ns ${now._2}%6.0f bytes, trial ${next._1}%7.0f ns ${next._2}%6.0f bytes per value")
    val n = 200000
    if (args(0) == "values") {
      row("one source", measure(n)(() => new Now(n).fold(0)((k, _) => k + 1)), measure(n)(() => count(source(n))))
      row("an effect on every value", measure(n)(() => new Now(n).mapAsync(k => Future.successful(k + 1)).fold(0)((k, _) => k + 1)), measure(n)(() => count(source(n).evalMap(k => Future.successful(k + 1)))))
      row("20,000 children of one value", measure(20000)(() => new Now(20000).flatMap(_ => new Now(1)).fold(0)((k, _) => k + 1)), measure(20000)(() => count(source(20000).flatMap(_ => source(1)))))
    } else for (width <- List(10, 100, 1000)) { val each = 30000 / width / 5 + 2; val all = width * each
      row(s"$width children open at the same time", measure(all, 3, 3)(() => new Now(width).flatMapMerge(width)(_ => new Now(each)).fold(0)((k, _) => k + 1)), measure(all, 3, 3)(() => count(source(width).interleaveMap(Width.from(width).get)(_ => source(each))))) }
    sys.exit(0)
  }
}
