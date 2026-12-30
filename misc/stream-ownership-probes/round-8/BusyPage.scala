package spoonbill.effect.scoped

import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.Await
import scala.concurrent.duration.*

/** Separate timing experiment on each native runtime's normal executor. */
abstract class BusyPage[F[_]](name: String) extends Page[F](name) {
  def launch(n: Int, stop: AtomicBoolean, work: () => Unit): Unit

  private def spin(): Unit = {
    val until = System.nanoTime() + 50000
    while (System.nanoTime() < until) Thread.onSpinWait()
  }

  private def measure(others: Int, label: String, n: Int)(program: => F[Unit]): Unit = {
    def many(left: Int, times: List[Long]): F[List[Long]] =
      if (left == 0) f.pure(times)
      else f.flatMap(f.delay(System.nanoTime())) { from =>
        f.flatMap(program)(_ => f.flatMap(f.delay(System.nanoTime() - from))(ns => many(left - 1, ns :: times)))
      }
    val times = Await.result(f.toFuture(many(n, Nil)), 90.seconds).dropRight(n / 4).sorted
    val median = times(times.size / 2) / 1e6
    val p90 = times(times.size * 9 / 10) / 1e6
    println(f"$name | $others%4d busy fibers | $label%-16s | median $median%.3f ms | p90 $p90%.3f ms")
  }

  def main(args: Array[String]): Unit = {
    val runtime = StreamRuntime.bind(backend)
    for (n <- List(0, 200, 1000)) {
      val stop = new AtomicBoolean(false)
      try {
        launch(n, stop, () => spin())
        Thread.sleep(200)
        measure(n, "published stream", if (n == 0) 20000 else 40)(published())
        measure(n, "scoped core", if (n == 0) 8000 else 40)(scoped(runtime, 10))
      } finally stop.set(true)
      Thread.sleep(150)
    }
  }
}
