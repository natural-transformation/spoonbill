package probe

import java.lang.management.ManagementFactory
import java.nio.file.Paths
import scala.concurrent.Future
import spoonbill.effect.{Effect, Stream}

/** Fresh ready streams, including their construction and EOF, one calling thread.
  * Each round must emit exactly 0 through 1023, in order, without a pending Future.
  */
object SkipCost {
  private given Effect[Future] = Effect.futureEffect
  private val size = 1024
  private def ready[A](value: Future[A]): A = value.value.get.get

  // Precompute immutable inputs only. The merge interleaves four 16-element
  // children. One pass over four children must yield 64 consecutive integers.
  private val all    = 0 until size
  private val chunks = all.grouped(16).toVector
  private val gaps   = chunks.flatMap(chunk => Vector(Seq.empty[Int], chunk))
  private val lanes  = Vector.tabulate(size / 16) { i =>
    val first = (i / 4) * 64 + i % 4
    first until first + 64 by 4
  }

  private def source(name: String): Stream[Future, Int] = name match {
    case "collect-all"  => ready(Stream.emits(all).mat[Future]()).collect { case i if i >= 0 => i }
    case "collect-half" => ready(Stream.emits(0 until 2 * size).mat[Future]()).collect { case i if i % 2 == 1 => i / 2 }
    case "flatmap-1"    => ready(Stream.emits(all).mat[Future]()).flatMapAsync(i => Stream(i).mat[Future]())
    case "merge4-16"    => ready(Stream.emits(lanes).mat[Future]()).flatMapMergeAsync(4)(xs => Stream.emits(xs).mat[Future]())
    case "unchunk-16"   => ready(Stream.emits[Seq[Int]](chunks).mat[Future]()).unchunk
    case "unchunk-gaps" => ready(Stream.emits(gaps).mat[Future]()).unchunk
  }

  private def run(name: String, rounds: Int): Unit = {
    var round = 0
    while (round < rounds) {
      val stream = source(name)
      var index = 0
      while (index < size) {
        require(ready(stream.pull()).get == index)
        index += 1
      }
      require(ready(stream.pull()).isEmpty)
      round += 1
    }
  }

  def main(args: Array[String]): Unit = {
    val Array(name, variant, pair, artifact) = args
    require(Runtime.version().feature() == 21)
    val loaded = classOf[Stream[Future, Int]].getProtectionDomain.getCodeSource.getLocation
    require(Paths.get(loaded.toURI).toRealPath() == Paths.get(artifact).toRealPath(), s"Loaded unexpected Stream from $loaded")
    val bean = ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]
    require(bean.isCurrentThreadCpuTimeSupported && bean.isThreadAllocatedMemorySupported)
    bean.setThreadCpuTimeEnabled(true)
    bean.setThreadAllocatedMemoryEnabled(true)
    val warmup = 1024
    val rounds = 2048
    val n = rounds * size
    run(name, warmup)
    val startCpu = bean.getCurrentThreadCpuTime
    val startBytes = bean.getCurrentThreadAllocatedBytes
    val startWall = System.nanoTime()
    run(name, rounds)
    val wall = System.nanoTime() - startWall
    val bytes = bean.getCurrentThreadAllocatedBytes - startBytes
    val cpu = bean.getCurrentThreadCpuTime - startCpu
    require(startBytes >= 0 && startCpu >= 0 && bytes > 0 && cpu > 0 && wall > 0)
    println(s"""{"case":"$name","variant":"$variant","pair":$pair,"warmupValues":${warmup * size},"values":$n,"cpuNs":$cpu,"allocatedBytes":$bytes,"wallNs":$wall,"correct":true}""")
  }
}
