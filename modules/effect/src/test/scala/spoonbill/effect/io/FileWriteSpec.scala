package spoonbill.effect.io

import java.io.{IOException, OutputStream}
import java.nio.file.{Files, Path}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.{Failure, Success}
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Stream}

final class FileWriteSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future] = Effect.futureEffect

  private def withFile(test: Path => Unit): Unit = {
    val file = Files.createTempFile("spoonbill-write-", ".bin")
    try test(file)
    finally Files.delete(file)
  }

  /** Only the test can complete a pull. The built-in Future callbacks run on
    * the completing thread, so no sleeps or other threads are needed.
    */
  private final class Body extends Stream[Future, Bytes] {
    private var waiting = Option.empty[Promise[Option[Bytes]]]
    def hasPendingPull: Boolean = waiting.nonEmpty
    def pull(): Future[Option[Bytes]] = {
      require(waiting.isEmpty, "concurrent pull")
      val next = Promise[Option[Bytes]]()
      waiting = Some(next)
      next.future
    }
    def cancel(): Future[Unit] = Future.unit
    def answer(value: Either[Throwable, Option[Bytes]]): Unit = {
      val pulled = waiting.get
      waiting = None
      pulled.complete(value.toTry)
      ()
    }
  }

  private val payload = Array.tabulate[Byte](50000)(_.toByte)

  "FileIO.write" should "finish a long sequence of deferred pulls in order" in withFile { file =>
    val body    = new Body
    val written = body.to(FileIO.write(file))
    payload.foreach(b => body.answer(Right(Some(Bytes.wrap(Array(b))))))
    written.isCompleted shouldBe false
    body.answer(Right(None))
    written.value shouldBe Some(Success(()))
    Files.readAllBytes(file) shouldBe payload
  }

  it should "preserve a late failure and all bytes already written" in withFile { file =>
    val body    = new Body
    val written = body.to(FileIO.write(file))
    val lost    = new IOException("connection lost")
    payload.foreach(b => body.answer(Right(Some(Bytes.wrap(Array(b))))))
    body.answer(Left(lost))
    written.value shouldBe Some(Failure(lost))
    Files.readAllBytes(file) shouldBe payload
  }

  it should "append a long sequence of immediately available chunks without exhausting the stack" in withFile { file =>
    Files.write(file, Array[Byte](42))
    val input = Await.result(Stream.emits(payload.toVector.map(b => Array(b))).mat[Future](), 5.seconds)
    Await.result(input.to(FileIO.write(file, append = true)), 10.seconds)
    Files.readAllBytes(file) shouldBe (Array[Byte](42) ++ payload)
  }

  it should "write ready chunks through a composed Future instance" in withFile { file =>
    val composed = new spoonbill.effect.ReaderFiberFutureEffect()
    val input = Await.result(Stream.emits(payload.toVector.map(b => Array(b))).mat[Future]()(using composed), 5.seconds)
    Await.result(input.to(FileIO.write(file)(using composed)), 10.seconds)
    Files.readAllBytes(file) shouldBe payload
  }

  private class Output extends OutputStream {
    var closes = 0
    def write(value: Int): Unit = ()
    override def close(): Unit = { closes += 1 }
  }

  it should "close a ready write before returning to an enclosing parasitic batch" in {
    val input = Await.result(Stream.emits(payload.toVector.map(b => Array(b))).mat[Future](), 5.seconds)
    val out   = new Output
    // Sample inside the callback. Waiting outside would let the caller's
    // batch drain first and hide one retained completion per chunk.
    val first = Promise[Unit]()
    val chain = (1 to 40).foldLeft(first.future) { (before, _) =>
      before.flatMap(_ => Future.unit)(ExecutionContext.parasitic)
    }
    val observed = chain.map { _ =>
      val written = FileIO.writeTo(input)(out)
      (written.value, out.closes)
    }(ExecutionContext.parasitic)
    first.success(())
    Await.result(observed, 5.seconds) shouldBe ((Some(Success(())), 1))
  }

  it should "close once if the first pull throws before returning a Future" in {
    val out  = new Output
    val lost = new IOException("pull failed")
    val stream = new Stream[Future, Bytes] {
      def pull(): Future[Option[Bytes]] = throw lost
      def cancel(): Future[Unit] = Future.unit
    }
    FileIO.writeTo(stream)(out).value shouldBe Some(Failure(lost))
    out.closes shouldBe 1
  }

  it should "close once if the first pull returns a failed Future" in {
    val out     = new Output
    val body    = new Body
    val lost    = new IOException("connection lost")
    val written = FileIO.writeTo(body)(out)
    body.answer(Left(lost))
    written.value shouldBe Some(Failure(lost))
    out.closes shouldBe 1
  }

  it should "report a write failure even if closing also fails" in {
    val full = new IOException("disk full")
    val out = new Output {
      override def write(value: Int): Unit = throw full
      override def close(): Unit = { super.close(); throw new IOException("close failed") }
    }
    val body    = new Body
    val written = FileIO.writeTo(body)(out)
    body.answer(Right(Some(Bytes.wrap(Array[Byte](1)))))
    written.value shouldBe Some(Failure(full))
    body.hasPendingPull shouldBe false
    out.closes shouldBe 1
  }

  it should "report a close failure at EOF without retrying close" in {
    val error = new IOException("close failed")
    val out = new Output {
      override def close(): Unit = { super.close(); throw error }
    }
    FileIO.writeTo(Stream.empty[Future, Bytes])(out).value shouldBe Some(Failure(error))
    out.closes shouldBe 1
  }

  it should "fail the effect without pulling if opening fails" in {
    val body  = new Body
    val error = new IOException("open failed")
    FileIO.writeTo(body)(throw error).value shouldBe Some(Failure(error))
    body.hasPendingPull shouldBe false
  }

  it should "preserve a backup if a deferred source has disappeared" in withFile { backup =>
    Files.writeString(backup, "original")
    val missing = Files.createTempFile("missing", ".bin")
    val source = Await.result(FileIO.readBytes[Future, Bytes](missing), 5.seconds)
    Files.delete(missing)
    Await.result(source.to(FileIO.write(backup)).failed, 5.seconds) shouldBe a[spoonbill.effect.StreamOpeningException]
    Files.readString(backup) shouldBe "original"
  }

  it should "keep the old content through empty chunks until the first bytes or successful EOF" in withFile { path =>
    for (ending <- List("failed", "empty", "started")) {
      Files.writeString(path, "previous")
      val body = new Body
      val written = body.to(FileIO.write(path))
      body.answer(Right(Some(Bytes.empty)))
      Files.readString(path) shouldBe "previous"
      if (ending == "started") {
        body.answer(Right(Some(Bytes.wrap(Array[Byte](42)))))
        Files.readAllBytes(path) shouldBe Array[Byte](42)
      }
      if (ending == "empty") {
        body.answer(Right(None))
        written.value shouldBe Some(Success(()))
        Files.size(path) shouldBe 0L
      } else {
        val lost = new IOException("failed")
        body.answer(Left(lost))
        written.value shouldBe Some(Failure(lost))
        if (ending == "failed") Files.readString(path) shouldBe "previous"
        else Files.readAllBytes(path) shouldBe Array[Byte](42)
      }
    }
  }

  it should "reject a direct self-copy or append through another name before writing" in withFile { file =>
    val bytes = Array.fill[Byte](500000)(97)
    Files.write(file, bytes)
    val alias = Files.createLink(file.resolveSibling(file.getFileName.toString + ".alias"), file)
    try for (target <- List(file, alias); append <- List(false, true)) {
      val source = Await.result(FileIO.readBytes[Future, Bytes](file), 5.seconds)
      try {
        val error = Await.result(source.to(FileIO.write(target, append)).failed, 5.seconds)
        error shouldBe a[IOException]
        Files.readAllBytes(file) shouldBe bytes
      } finally Await.result(source.cancel(), 5.seconds)
    } finally Files.delete(alias)
  }

  it should "close an acquired output even if a Future hook starts rejecting continuations" in {
    val reject = new java.util.concurrent.atomic.AtomicBoolean(false)
    given Effect[Future] = Effect.future(Effect.FutureInstrumentation(
      continuation = Some(() => if (reject.get()) throw new IllegalStateException("rejected"))))
    val out = new Output
    val error = new IOException("source failure")
    val source = new Stream[Future, Bytes] {
      def pull(): Future[Option[Bytes]] = { reject.set(true); Future.failed(error) }
      def cancel(): Future[Unit] = Future.unit
    }
    Await.result(FileIO.writeTo(source)(out).failed, 5.seconds) should be theSameInstanceAs error
    out.closes shouldBe 1
  }

  it should "create an absent destination and replace it with an empty file only at successful EOF" in withFile { path =>
    Files.delete(path)
    val source = Await.result(Stream(Bytes.wrap(Array[Byte](1, 2))).mat[Future](), 5.seconds)
    Await.result(source.to(FileIO.write(path)), 5.seconds)
    Files.readAllBytes(path) shouldBe Array[Byte](1, 2)
    Await.result(Stream.empty[Future, Bytes].to(FileIO.write(path, append = true)), 5.seconds)
    Files.readAllBytes(path) shouldBe Array[Byte](1, 2)
    Await.result(Stream.empty[Future, Bytes].to(FileIO.write(path)), 5.seconds)
    Files.size(path) shouldBe 0L
  }
}
