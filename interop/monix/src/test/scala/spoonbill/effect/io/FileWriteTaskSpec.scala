package spoonbill.effect.io

import java.io.{ByteArrayOutputStream, IOException, OutputStream}
import java.nio.file.Files
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import monix.eval.Task
import monix.execution.Scheduler
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import spoonbill.effect.{Effect, Stream}
import spoonbill.monix.MonixTaskEffect

final class FileWriteTaskSpec extends AnyFlatSpec with Matchers {
  private given Scheduler    = Scheduler(ExecutionContext.parasitic)
  private given Effect[Task] = new MonixTaskEffect()

  "FileIO.write" should "open the file only when the task runs" in {
    val path = Files.createTempFile("spoonbill-write-", ".bin")
    try {
      Files.writeString(path, "original")
      val write = Stream.empty[Task, Array[Byte]].to(FileIO.write(path))
      Files.readString(path) shouldBe "original"
      Await.result(write.runToFuture, 5.seconds)
      Files.size(path) shouldBe 0L
    } finally Files.delete(path)
  }

  it should "preserve a completed file on replay and let the sink write a fresh stream" in {
    val path = Files.createTempFile("spoonbill-write-", ".bin")
    try {
      val sink = FileIO.write[Task, Array[Byte]](path)
      def write(value: Byte): Task[Unit] =
        Await.result(Stream(Array(value)).mat[Task]().runToFuture, 5.seconds).to(sink)
      val first = write(1)
      Await.result(first.runToFuture, 5.seconds)
      an[IllegalStateException] should be thrownBy Await.result(first.runToFuture, 5.seconds)
      Files.readAllBytes(path) shouldBe Array[Byte](1)
      Await.result(write(2).runToFuture, 5.seconds)
      Files.readAllBytes(path) shouldBe Array[Byte](2)
    } finally Files.delete(path)
  }

  it should "refuse a retry before it can replace the file with the remaining chunks" in {
    val path = Files.createTempFile("spoonbill-write-", ".bin")
    try {
      // The second pull fails once. The stream then goes on with its last chunk.
      val pulls = Iterator[() => Option[Array[Byte]]](
        () => Some("first".getBytes),
        () => throw new IOException("interrupted"),
        () => Some("last".getBytes),
        () => None
      )
      val stream = new Stream[Task, Array[Byte]] {
        def pull(): Task[Option[Array[Byte]]] = Task.eval(pulls.next().apply())
        def cancel(): Task[Unit]              = Task.unit
      }
      val retried = stream.to(FileIO.write(path)).onErrorRestart(1)
      an[IllegalStateException] should be thrownBy Await.result(retried.runToFuture, 5.seconds)
      Files.readString(path) shouldBe "first"
    } finally Files.delete(path)
  }

  it should "refuse a second run without disturbing the first" in {
    val chunk  = Promise[Option[Array[Byte]]]()
    val closes = new AtomicInteger()
    val output = new ByteArrayOutputStream {
      override def close(): Unit = { closes.incrementAndGet(); () }
    }
    val pulls = Iterator(Task.fromFuture(chunk.future), Task.now(None))
    val stream = new Stream[Task, Array[Byte]] {
      def pull(): Task[Option[Array[Byte]]] = pulls.next()
      def cancel(): Task[Unit]              = Task.unit
    }
    val write = FileIO.writeTo(stream)(output)
    val first = write.runToFuture
    an[IllegalStateException] should be thrownBy Await.result(write.runToFuture, 5.seconds)
    closes.get() shouldBe 0
    chunk.success(Some(Array[Byte](1, 2)))
    Await.result(first, 5.seconds)
    output.toByteArray shouldBe Array[Byte](1, 2)
    closes.get() shouldBe 1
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

  it should "keep every pull on the caller's scheduler while writing multiple chunks" in {
    val caller = Scheduler.singleThread("file-write-caller")
    val output = new ByteArrayOutputStream
    val chunks = Iterator(Array[Byte](1, 2), Array[Byte](3), Array[Byte](4, 5))
    val pulls  = new ConcurrentLinkedQueue[Boolean]()
    val stream = new Stream[Task, Array[Byte]] {
      def pull(): Task[Option[Array[Byte]]] = Task.deferAction { scheduler =>
        pulls.add(scheduler eq caller)
        Task.now(chunks.nextOption())
      }
      def cancel(): Task[Unit] = Task.unit
    }
    try {
      Await.result(FileIO.writeTo(stream)(output).runToFuture(caller), 5.seconds)
      output.toByteArray shouldBe Array[Byte](1, 2, 3, 4, 5)
      pulls.asScala.toList shouldBe List(true, true, true, true)
    } finally caller.shutdown()
  }

  // Monix can run finalizers on the cancelling thread. Wait for the worker
  // itself to finish before checking what happened after cancellation.
  private final class Pause {
    private val entered = new CountDownLatch(1)
    private val resume  = new CountDownLatch(1)

    def block(): Unit = {
      entered.countDown()
      require(resume.await(10, TimeUnit.SECONDS))
    }

    def cancelDuring(write: Task[Unit]): Unit = {
      val worker = Executors.newSingleThreadExecutor()
      val shift  = Task.shift(Scheduler(ExecutionContext.fromExecutor(worker)))
      try {
        val running = shift.flatMap(_ => write).runToFuture
        entered.await(5, TimeUnit.SECONDS) shouldBe true
        running.cancel()
      } finally {
        resume.countDown()
        worker.shutdown()
        worker.awaitTermination(5, TimeUnit.SECONDS) shouldBe true
      }
    }
  }

  it should "not write a chunk that arrives after the cancellation" in {
    val pulling = new Pause
    val events  = new ConcurrentLinkedQueue[String]()
    val output = new OutputStream {
      def write(value: Int): Unit = { events.add(s"write $value"); () }
      override def close(): Unit  = { events.add("close"); () }
    }
    val source = new Stream[Task, Array[Byte]] {
      def pull(): Task[Option[Array[Byte]]] = Task.eval {
        pulling.block()
        Some(Array[Byte](42))
      }
      def cancel(): Task[Unit] = Task.unit
    }
    pulling.cancelDuring(FileIO.writeTo(source)(output))
    events.asScala.toList shouldBe List("close")
  }

  it should "close a late handle exactly once without pulling after cancellation" in {
    val opening = new Pause
    val closes  = new AtomicInteger()
    val pulls   = new AtomicInteger()
    val stream = new Stream[Task, Array[Byte]] {
      def pull(): Task[Option[Array[Byte]]] = {
        pulls.incrementAndGet()
        Task.now(None)
      }
      def cancel(): Task[Unit] = Task.unit
    }
    val write = FileIO.writeTo(stream) {
      opening.block()
      new ByteArrayOutputStream {
        override def close(): Unit = { closes.incrementAndGet(); () }
      }
    }
    opening.cancelDuring(write)
    pulls.get() shouldBe 0
    closes.get() shouldBe 1
  }

  it should "finish the active write, close once and stop pulling on cancellation" in {
    val writing = new Pause
    val events  = new ConcurrentLinkedQueue[String]()
    val output = new OutputStream {
      def write(value: Int): Unit = {
        events.add(s"write $value")
        writing.block()
        events.add("written")
        ()
      }
      override def close(): Unit = { events.add("close"); () }
    }
    val source = new Stream[Task, Array[Byte]] {
      private val chunks = Iterator(Array[Byte](42), Array[Byte](43))
      def pull(): Task[Option[Array[Byte]]] = {
        events.add("pull")
        Task.now(chunks.nextOption())
      }
      def cancel(): Task[Unit] = Task.unit
    }
    writing.cancelDuring(FileIO.writeTo(source)(output))
    events.asScala.toList shouldBe List("pull", "write 42", "written", "close")
  }
}
