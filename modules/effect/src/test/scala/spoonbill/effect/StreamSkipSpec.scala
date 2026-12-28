package spoonbill.effect

import java.nio.file.Files
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.effect.io.FileIO

final class StreamSkipSpec extends AnyFlatSpec with Matchers {
  private def await[A](future: Future[A]): A = Await.result(future, 10.seconds)
  private val count = 65536

  // Like a resource that closes on EOF, this refuses another pull after None.
  private def finite[A](values: A*)(using Effect[Future]): Stream[Future, A] = new Stream[Future, A] {
    private val replies = values.iterator.map(Some(_)) ++ Iterator.single(None)
    def pull(): Future[Option[A]] = Future.successful(replies.next())
    def cancel(): Future[Unit]    = Future.unit
  }

  for ((name, effect) <- List("built-in" -> Effect.futureEffect, "composed" -> new ReaderFiberFutureEffect())) {
    given Effect[Future] = effect
    def ready = await(Stream.emits(1 to count).mat[Future]())

    s"Skipping with the $name Future instance" should "collect a match or reach EOF after a long rejected prefix" in {
      val last = ready.collect { case n if n == count => n }
      await(last.pull()) shouldBe Some(count)
      await(last.pull()) shouldBe None
      await(ready.collect { case n if n < 0 => n }.pull()) shouldBe None
    }

    it should "skip a long run of empty children within one pull" in {
      val emptyChild = Stream.empty[Future, Int]
      val merged = ready.flatMapAsync(n => Future.successful(if (n < count) emptyChild else finite(n)))
      await(merged.pull()) shouldBe Some(count)
      await(merged.pull()) shouldBe None
    }

    it should "unchunk after a long run of empty chunks" in {
      val chunks = ready.map(n => if (n < count) Seq.empty[Int] else Seq(1, 2))
      await(chunks.unchunk.fold(Vector.empty[Int])(_ :+ _)) shouldBe Vector(1, 2)
    }
  }

  "flatMapMergeAsync" should "reject nonpositive concurrency before the first pull" in {
    val source = finite(1)
    for (width <- List(0, -1)) {
      an[IllegalArgumentException] should be thrownBy source.flatMapMergeAsync(width)(n => Stream(n).mat[Future]())
    }
    await(source.pull()) shouldBe Some(1)
  }

  it should "drain thousands of exhausted slots after the outer stream ends" in {
    val width  = 8192
    val source = await(Stream.emits(1 to width).mat[Future]())
    val merged = source.flatMapMergeAsync(width)(n => Stream(n).mat[Future]())
    await(merged.fold(Vector.empty[Int])(_ :+ _)) shouldBe (1 to width)
    await(merged.pull()) shouldBe None
  }

  it should "replace a finished slot in place, yield on an empty replacement and never read past EOF" in {
    val children = finite(finite(1, 2), finite(3, 4, 5), finite[Int](), finite(6), finite(7, 8))
    val merged   = children.flatMapMergeAsync(2)(child => Future.successful(child))
    await(merged.fold(Vector.empty[Int])(_ :+ _)) shouldBe Vector(1, 3, 2, 4, 5, 6, 7, 8)
    await(merged.pull()) shouldBe None
  }

  it should "skip a closed empty file and a long comment block without losing duplicate lines" in {
    val emptyFile = Files.createTempFile("stream-empty-", ".txt")
    val rowsFile  = Files.createTempFile("stream-rows-", ".txt")
    try {
      Files.writeString(rowsFile, "# comment\n" * count + "row\nrow\n")
      val rows = finite(emptyFile, rowsFile)
        .flatMapAsync(path => FileIO.readLines[Future](path))
        .collect { case line if !line.startsWith("#") => line }
      await(rows.fold(Vector.empty[String])(_ :+ _)) shouldBe Vector("row", "row")
    } finally {
      Files.deleteIfExists(rowsFile)
      Files.deleteIfExists(emptyFile)
    }
  }

  it should "wait for the current child and leave later slots untouched on failure" in {
    val reply = Promise[Option[Int]]()
    val error = new IllegalStateException("child failed")
    val child = new Stream[Future, Int] {
      def pull(): Future[Option[Int]] = reply.future
      def cancel(): Future[Unit]      = Future.unit
    }
    val source = finite(0, 1, 2)
    val merged = source.flatMapMergeAsync(2)(n => Future.successful(if (n == 0) finite[Int]() else child))
    val first  = merged.pull()
    first.isCompleted shouldBe false
    reply.failure(error)
    await(first.failed) should be theSameInstanceAs error
    await(source.pull()) shouldBe Some(2)
  }

  it should "propagate a failed replacement without starting another child" in {
    val source  = finite(1, 2, 3)
    val waiting = Promise[Stream[Future, Int]]()
    val error   = new IllegalStateException("opening failed")
    val merged  = source.flatMapAsync(n => if (n == 1) Future.successful(finite(n)) else waiting.future)
    await(merged.pull()) shouldBe Some(1)
    val result = merged.pull()
    result.isCompleted shouldBe false
    waiting.failure(error)
    await(result.failed) should be theSameInstanceAs error
    await(source.pull()) shouldBe Some(3)
  }

  "collect" should "propagate a deferred pull failure after many skips" in {
    val queue  = Queue[Future, Int]()
    val error  = new IllegalStateException("read failed")
    val source = await(Stream.emits(1 to count).mat[Future]()) ++ queue.stream
    val result = source.collect { case n if n < 0 => n }.pull()
    result.isCompleted shouldBe false
    queue.failUnsafe(error)
    await(result.failed) should be theSameInstanceAs error
  }

  it should "stop at the first failing predicate and leave the next input untouched" in {
    val source = finite(1, 2, 3)
    val error  = new IllegalArgumentException("predicate failed")
    val result = source.collect { case n if n == 2 => throw error }.pull()
    await(result.failed) should be theSameInstanceAs error
    await(source.pull()) shouldBe Some(3)
  }

  it should "forward cancellation through a merge waiting for more input" in {
    val reply = Promise[Option[Int]]()
    var cancellations = 0
    val source = new Stream[Future, Int] {
      def pull(): Future[Option[Int]] = reply.future
      def cancel(): Future[Unit] = {
        cancellations += 1
        reply.success(None)
        Future.unit
      }
    }
    val selected = source.flatMapAsync(n => Stream(n).mat[Future]()).collect { case n if n > 1 => n }
    val result = selected.pull()
    result.isCompleted shouldBe false
    await(selected.cancel())
    await(result) shouldBe None
    cancellations shouldBe 1
  }

  "Skipped values" should "use the custom fork for continuations and the custom flatMap for pulls" in {
    var forks = 0
    var steps = 0
    given Effect[Future] = new ReaderFiberFutureEffect {
      override def fork[A](task: => Future[A])(implicit ec: ExecutionContext): Future[A] = {
        forks += 1
        super.fork(task)
      }
      override def flatMap[A, B](value: Future[A])(f: A => Future[B]): Future[B] = {
        steps += 1
        super.flatMap(value)(f)
      }
    }
    val selected = finite(1, 2, 2, 3).collect { case n if n != 2 => n }
    await(selected.pull()) shouldBe Some(1)
    forks shouldBe 0
    await(selected.pull()) shouldBe Some(3)
    forks shouldBe 1
    steps shouldBe 4
    val merged = finite(1, 2).flatMapAsync(n => Future.successful(if (n == 1) finite[Int]() else finite(2)))
    await(merged.pull()) shouldBe Some(2)
    await(merged.pull()) shouldBe None
    forks shouldBe 2
  }
}
