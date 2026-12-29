package spoonbill.effect.scoped

import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import java.util.concurrent.{ConcurrentLinkedQueue, Executors, ScheduledExecutorService, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Try
import spoonbill.effect.Effect

/** Repeated one-shot copies on one live page. Both variants complete writes
  * on the same single-threaded executor. Only the scheduled delay changes.
  */
object TransferCheck {
  private val chunks = Vector.tabulate(64)(i => Array.fill[Byte](16 * 1024)(i.toByte))
  private val expected = {
    val crc = new CRC32
    chunks.foreach(chunk => crc.update(chunk))
    crc.getValue
  }
  private def await[A](a: Future[A]): A = Await.result(a, 30.seconds)

  private final class Copy(page: Scope[Future], worker: ScheduledExecutorService, delayMicros: Long) {
    private val writing = new AtomicBoolean
    private val digest = new CRC32
    private var reads, writes, finished, inputClosed, sinkClosed = 0

    private val input = new Input[Future, Array[Byte]] {
      def read(): Future[Option[Array[Byte]]] = {
        require(!writing.get && reads == writes && inputClosed == 0, "read ahead or read after release")
        reads += 1
        Future.successful(chunks.lift(reads - 1))
      }
      def interrupt(): Future[Unit] = Future.failed(new IllegalStateException("unexpected input stop"))
      def close(): Future[Unit] = { inputClosed += 1; Future.unit }
    }

    private val sink = new Sink[Future, Array[Byte]] {
      def write(chunk: Array[Byte]): Future[Unit] = {
        require(writing.compareAndSet(false, true), "overlapping writes")
        val done = Promise[Unit]()
        worker.schedule((() => {
          done.complete(Try {
            digest.update(chunk)
            writes += 1
            writing.set(false)
          })
          ()
        }): Runnable, delayMicros, TimeUnit.MICROSECONDS)
        done.future
      }
      def finish(): Future[Unit] = {
        require(!writing.get && writes == chunks.size && digest.getValue == expected, "incomplete payload")
        require(inputClosed == 1 && sinkClosed == 0, "wrong release order")
        finished += 1
        Future.unit
      }
    }

    def run(): Unit = {
      val source = Resource[Future, Input[Future, Array[Byte]]](
        _.acquire(Future.successful(input))(_.close()), _.interrupt(), _.close()
      )
      val destination = Resource[Future, Sink[Future, Array[Byte]]](
        _.acquire(Future.successful(sink))(_ => Future.unit),
        _ => Future.failed(new IllegalStateException("unexpected sink stop")),
        _ => { sinkClosed += 1; Future.unit }
      )
      val offer = await(page.offer(source))
      await(page.transfer(offer.stream, destination))
      require(reads == chunks.size + 1 && finished == 1 && inputClosed == 1 && sinkClosed == 1)
    }
  }

  private def measure(page: Scope[Future], worker: ScheduledExecutorService, copies: Int, delay: Long): Unit = {
    val bean = ManagementFactory.getPlatformMXBean(classOf[ThreadMXBean])
    require(bean.isThreadAllocatedMemoryEnabled, "enable thread allocation accounting")
    val baseline = page.activeChildren
    def once(): Long = {
      val start = System.nanoTime()
      new Copy(page, worker, delay).run()
      val elapsed = System.nanoTime() - start
      require(page.activeChildren == baseline, s"retained child after transfer: ${page.activeChildren}")
      elapsed
    }
    for (_ <- 1 to 8) once()
    val nanos = new Array[Long](copies)
    val before = bean.getTotalThreadAllocatedBytes
    val start = System.nanoTime()
    for (i <- nanos.indices) nanos(i) = once()
    val elapsed = System.nanoTime() - start
    val allocated = bean.getTotalThreadAllocatedBytes - before
    require(before >= 0 && allocated > 0, "no JVM allocation estimate")
    java.util.Arrays.sort(nanos)
    def ms(q: Double) = nanos(math.ceil(q * copies).toInt - 1) / 1e6
    val writes = copies.toLong * chunks.size
    println(f"delay_us=$delay copies=$copies writes=$writes elapsed_s=${elapsed / 1e9}%.3f " +
      f"p50_ms=${ms(0.50)}%.3f p95_ms=${ms(0.95)}%.3f allocated_bytes_per_copy=${allocated / copies} " +
      s"finishes=$copies closes=${copies * 2L} children=$baseline->${page.activeChildren}")
  }

  def main(args: Array[String]): Unit = {
    val copies = args.headOption.fold(128)(_.toInt)
    require(args.length <= 1 && copies > 0, "pass a positive transfer count")
    val reports = new ConcurrentLinkedQueue[Throwable]
    val runtime = StreamRuntime.future(Effect.futureEffect, e => { reports.add(e); () })
    val ready = Promise[Scope[Future]]()
    val leave = Promise[Unit]()
    val done = runtime.scoped[Unit] { page => ready.success(page); leave.future }
    val worker = Executors.newSingleThreadScheduledExecutor()
    try {
      val page = await(ready.future)
      require(page.activeChildren == 0)
      measure(page, worker, copies, 0)
      measure(page, worker, copies, 1000)
    } finally {
      leave.trySuccess(())
      try await(done) finally worker.shutdownNow()
    }
    require(reports.isEmpty, s"unexpected reports $reports")
  }
}
