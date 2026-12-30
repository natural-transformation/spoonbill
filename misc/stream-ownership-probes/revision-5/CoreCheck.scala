package spoonbill.effect.scoped

import com.sun.management.UnixOperatingSystemMXBean
import java.lang.management.ManagementFactory
import java.nio.file.{Files as Disk}
import scala.concurrent.{Await, Future}
import scala.concurrent.duration.*
import spoonbill.effect.{Effect, Stream as Legacy}

/** A local Future smoke test for the actual interpreter. The wall-clock
  * measurements include scheduling. Run it in an otherwise idle JVM.
  */
object CoreCheck {
  private given Effect[Future] = Effect.futureEffect
  private given StreamRuntime[Future] = StreamRuntime.future(Effect.futureEffect)
  private def await[A](a: Future[A]): A = Await.result(a, 2.minutes)
  private def values(n: Int) = Stream.Values[Future, Int](Vector.range(0, n))

  private def files(): Unit = {
    val bean = ManagementFactory.getOperatingSystemMXBean.asInstanceOf[UnixOperatingSystemMXBean]
    val path = Disk.createTempFile("spoonbill-scoped", ".txt")
    val kept = Vector.newBuilder[Cursor[Future, String]]
    try {
      Disk.writeString(path, "first\nsecond\n")
      val plan = Stream.Values[Future, java.nio.file.Path](Vector(path)).flatMap(new Files[Future]().lines)
      def read(): Unit = require(await(plan.use { cursor =>
        kept += cursor
        cursor.pull()
      }).contains("first"))
      (1 to 10).foreach(_ => read())
      val before = bean.getOpenFileDescriptorCount
      (1 to 500).foreach(_ => read())
      val after = bean.getOpenFileDescriptorCount
      java.lang.ref.Reference.reachabilityFence(kept.result())
      println(s"500 early returns, open descriptors $before -> $after")
      require(after <= before + 2, "descriptor count increased")
    } finally Disk.delete(path)
  }

  private def compare(n: Int, width: Int): Unit = {
    val chunks = Vector.tabulate(width)(i => Vector.tabulate(n / width)(j => j * width + i))
    def legacy(): Long = {
      val outer = await(Legacy.emits(chunks).mat[Future]())
      await(outer.flatMapMerge(width)(xs => await(Legacy.emits(xs).mat[Future]())).fold(0L)(_ + _))
    }
    def scoped(): Long = await(values(width).interleaveMap(Width.from(width).get) { i =>
      Stream.Values[Future, Int](chunks(i))
    }.fold(0L)(_ + _))
    def measure(run: () => Long): Long = {
      val start = System.nanoTime()
      val actual = run()
      val elapsed = System.nanoTime() - start
      require(actual == n.toLong * (n - 1) / 2)
      elapsed / n
    }
    val samples = Vector.fill(8)((measure(legacy), measure(scoped))).drop(3)
    println(s"$width slots, $n values, median elapsed ns/value, current ${samples.map(_._1).sorted.apply(2)}, scoped ${samples.map(_._2).sorted.apply(2)}")
  }

  def main(args: Array[String]): Unit = {
    files()
    val one = values(1).map(_ + 1)
    val n = 1000000
    val left = (1 until n).foldLeft(one)((a, _) => a ++ one)
    def right(k: Int): Stream[Future, Int] = if (k == 1) one else one ++ right(k - 1)
    for (stream <- List(left, right(n))) require(await(stream.fold(0)(_ + _)) == n)
    println("One million joined inputs in each direction passed")
    List(1, 10, 100, 1000).foreach(compare(100000, _))
  }
}
