package spoonbill.effect.io

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import monix.eval.Task
import monix.execution.Scheduler
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext}
import scala.concurrent.duration.*
import spoonbill.effect.{Effect, Stream}
import spoonbill.monix.MonixTaskEffect

final class FileWriteTaskSpec extends AnyFlatSpec with Matchers {
  private given Scheduler    = Scheduler(ExecutionContext.parasitic)
  private given Effect[Task] = new MonixTaskEffect()

  "FileIO.write" should "open the file only when the task runs and reopen it on each run" in {
    val path = Files.createTempFile("spoonbill-write-", ".bin")
    try {
      Files.writeString(path, "original")
      val write = Stream.empty[Task, Array[Byte]].to(FileIO.write(path))
      Files.readString(path) shouldBe "original"
      Await.result(write.runToFuture, 5.seconds)
      Files.size(path) shouldBe 0L
      Files.writeString(path, "replacement")
      Await.result(write.runToFuture, 5.seconds)
      Files.size(path) shouldBe 0L
    } finally Files.delete(path)
  }

  it should "close the output once when cancelled during the first pull" in {
    val pulling = new CountDownLatch(1)
    val closed  = new CountDownLatch(1)
    val closes  = new AtomicInteger()
    val stream = new Stream[Task, Array[Byte]] {
      def pull(): Task[Option[Array[Byte]]] = Task.defer { pulling.countDown(); Task.never }
      def cancel(): Task[Unit] = Task.unit
    }
    val output = new ByteArrayOutputStream {
      override def close(): Unit = { closes.incrementAndGet(); closed.countDown() }
    }
    val running = FileIO.writeTo(stream)(output).runToFuture
    try {
      pulling.await(5, TimeUnit.SECONDS) shouldBe true
      closes.get() shouldBe 0
    } finally running.cancel()
    closed.await(5, TimeUnit.SECONDS) shouldBe true
    closes.get() shouldBe 1
  }

  it should "close a handle that arrives after cancellation without pulling" in {
    val opening = new CountDownLatch(1)
    val resume  = new CountDownLatch(1)
    val closed  = new CountDownLatch(1)
    val pulls   = new AtomicInteger()
    val stream = new Stream[Task, Array[Byte]] {
      def pull(): Task[Option[Array[Byte]]] = Task.eval { pulls.incrementAndGet(); None }
      def cancel(): Task[Unit] = Task.unit
    }
    val write = FileIO.writeTo(stream) {
      opening.countDown()
      require(resume.await(10, TimeUnit.SECONDS))
      new ByteArrayOutputStream {
        override def close(): Unit = closed.countDown()
      }
    }
    val running = Task.shift(Scheduler.global).flatMap(_ => write).runToFuture
    try {
      opening.await(5, TimeUnit.SECONDS) shouldBe true
      running.cancel()
    } finally resume.countDown()
    closed.await(5, TimeUnit.SECONDS) shouldBe true
    pulls.get() shouldBe 0
  }
}
