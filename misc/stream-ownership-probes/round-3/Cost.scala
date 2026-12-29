package spoonbill.effect.proposal

import java.lang.management.ManagementFactory
import scala.concurrent.Await
import scala.concurrent.duration.*
import spoonbill.effect.{Effect, Stream as Today}

/** Processor time of the whole process per value: today's streams and my unpolished trial. Only the order of magnitude counts. */
final class Cost[F[_]](host: Host[F]) {
  private given F: Effect[F] = host.effect
  private val bean = ManagementFactory.getOperatingSystemMXBean.asInstanceOf[com.sun.management.OperatingSystemMXBean]
  private def measure(values: Int, warm: Int, times: Int)(run: () => F[Int]): (Double, Double) = {
    def once(): (Double, Double) = { val cpu = bean.getProcessCpuTime; val t = System.nanoTime(); require(Await.result(host.launch(run())._1, 60.seconds) == values); ((bean.getProcessCpuTime - cpu).toDouble / values, (System.nanoTime() - t).toDouble / values) }
    for (_ <- 1 to warm) once(); val runs = Vector.fill(times)(once()); (runs.map(_._1).sorted.apply(times / 2), runs.map(_._2).sorted.apply(times / 2)) }
  private final class Count(n: Int) extends Input[F, Int] { private var k = 0; def read() = F.delay(if (k == n) None else { k += 1; Some(k) }); def interrupt() = F.unit; def close() = F.unit }
  private final class Now(n: Int) extends Today[F, Int] { private var k = 0; def pull() = F.delay(if (k == n) None else { k += 1; Some(k) }); def cancel() = F.unit }
  private def source(n: Int): Stream[F, Int] = Stream.resource[F, Int](_.acquire(F.delay(new Count(n)))(_.close()))
  def main(): Unit = {
    val scale = if (host.name == "Future") 10 else 1; val n = 10000 * scale; val m = 2000 * scale
    def lines(name: String, today: Boolean, rules: Rules): Unit = { val trial = new Trial(rules); given StreamRuntime[F] = trial.bind(host.backend(if (rules == Rules.text) Protect.Value else Protect.Apart))
      def row(what: String, values: Int)(old: () => F[Int])(plan: => Stream[F, Int]): Unit = { val (cpu, wall) = measure(values, 6, 5)(if (today) old else () => plan.fold(0)((k, _) => k + 1)); println(f"${host.name} | $name | $what: $cpu%.0f ns of processor time per value, $wall%.0f ns on the clock") }
      row("one source", n)(() => new Now(n).fold(0)((k, _) => k + 1))(source(n))
      row("an effect on every value", n)(() => new Now(n).mapAsync(k => F.delay(k + 1)).fold(0)((k, _) => k + 1))(source(n).evalMap(k => F.delay(k + 1)))
      val u = 500 * scale; def pages(scope: Scope[F])(left: Int): F[Int] = if (left == 0) F.pure(u) else F.flatMap(scope.use(Stream.Values[F, Int](Vector(1)))(_.pull()))(_ => pages(scope)(left - 1))
      if (!today) { val (cpu, wall) = measure(u, 8, 5)(() => Scope.scoped[F, Int](scope => pages(scope)(u))); println(f"${host.name} | $name | one page.use of one value: $cpu%.0f ns of processor time, $wall%.0f ns on the clock") }
      for (width <- List(10, 1000)) { val each = 10; val all = width * each * (if (width == 10) 20 else 1); def plan = source(width).interleaveMap(Width.from(width).get)(_ => source(all / width)); if (!today && scale == 10) { val (cpu, wall) = measure(all, 8, 5)(() => plan.fold(0)((k, _) => k + 1)); println(f"${host.name} | $name | $width children open at the same time: $cpu%.0f ns of processor time per value, $wall%.0f ns on the clock") } }
      row("children of one value", m)(() => new Now(m).flatMap(_ => new Now(1)).fold(0)((k, _) => k + 1))(source(m).flatMap(_ => source(1))) }
    val backend = host.backend(Protect.Value); val k = 5000 * scale
    def loop(step: () => F[Unit])(left: Int): F[Int] = if (left == 0) F.pure(k) else F.flatMap(step())(_ => loop(step)(left - 1))
    def alone(what: String, step: () => F[Unit]): Unit = { val (cpu, wall) = measure(k, 8, 7)(() => F.delayAsync(loop(step)(k))); println(f"${host.name} | $what: $cpu%.0f ns of processor time, $wall%.0f ns on the clock") }
    alone("StreamBackend.run of an empty task", () => backend.run[Unit](F.unit, F.unit)(_ => ()))
    backend match { case b: Inline[F @unchecked] => alone("the same in the fiber of its caller", () => b.inline[Unit](F.unit, F.unit)(_ => ())); case _ => () }
    lines("today", true, Rules.text); lines("as written", false, Rules.text); lines("with my changes", false, Rules.mine); lines("one worker per scope", false, Rules.mine.copy(name = "one worker", inline = true))
    sys.exit(0) }
}
