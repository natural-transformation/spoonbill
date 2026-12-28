package spoonbill.effect

import java.nio.file.Files
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.effect.io.FileIO

final class StreamEndSpec extends AnyFlatSpec with Matchers {
  private def await[A](future: Future[A]): A = Await.result(future, 10.seconds)
  private def all[A](stream: Stream[Future, A]): Vector[A] = await(stream.fold(Vector.empty[A])(_ :+ _))

  // The iterator has exactly one EOF, like a reader that closes after its last line.
  private def finite[A](values: A*)(using Effect[Future]): Stream[Future, A] = new Stream[Future, A] {
    private val replies = values.iterator.map(Some(_)) ++ Iterator.single(None)
    def pull(): Future[Option[A]] = Future.successful(replies.next())
    def cancel(): Future[Unit]    = Future.unit
  }

  "Stream.emits" should "traverse only the requested prefix with an independent cursor per stream" in {
    var evaluated = 0
    val values = LazyList(1, 2, 3).map { n => evaluated += 1; n }
    val template = Stream.emits(values)
    val first = await(template.mat[Future]())
    val second = await(template.mat[Future]())
    evaluated shouldBe 0
    await(first.pull()) shouldBe Some(1)
    evaluated shouldBe 1
    await(first.cancel())
    await(first.pull()) shouldBe None
    evaluated shouldBe 1
    all(second) shouldBe Vector(1, 2, 3)
    evaluated shouldBe 3
  }

  "Concatenation" should "advance only at EOF and stay ended after the last input" in {
    import StreamConcatMachine.*
    next(Input.Open, hasSuccessor = true) shouldBe Step.Read
    next(Input.Open, hasSuccessor = false) shouldBe Step.Read
    next(Input.Ended, hasSuccessor = true) shouldBe Step.Advance
    next(Input.Ended, hasSuccessor = false) shouldBe Step.End
  }

  it should "keep shared prefixes ended when the longer stream consumes them" in {
    val prefix = finite(1) ++ finite(2)
    val whole = prefix ++ finite(3)
    await(prefix.pull()) shouldBe Some(1)
    all(whole) shouldBe Vector(2, 3)
    await(prefix.pull()) shouldBe None
  }

  it should "share the end of common inputs whichever side the longer stream grows on" in {
    val common = finite(2) ++ finite(3)
    val before = finite(1) ++ common
    val joins  = (finite(0) ++ finite[Int]()) ++ common
    all(common) shouldBe Vector(2, 3)
    all(before) shouldBe Vector(1)
    all(joins) shouldBe Vector(0)
  }

  it should "cancel every input from left to right, including one that has ended" in {
    var canceled = Vector.empty[Int]
    def input(n: Int): Stream[Future, Int] = new Stream[Future, Int] {
      def pull(): Future[Option[Int]] = Future.successful(Option.when(n == 2)(n))
      def cancel(): Future[Unit]      = { canceled :+= n; Future.unit }
    }
    val joined = input(1) ++ input(2) ++ input(3)
    await(joined.pull()) shouldBe Some(2)
    await(joined.cancel())
    canceled shouldBe Vector(1, 2, 3)
  }

  it should "preserve a separately composed right side's effect operations" in {
    val refused = new IllegalStateException("custom pull")
    val custom = new ReaderFiberFutureEffect {
      override def delayAsync[A](task: => Future[A]): Future[A] = Future.failed(refused)
    }
    for (left <- List(finite(1), finite[Int]() ++ finite(1))) {
      val joined = left ++ (finite(2)(using custom) ++ finite(3)(using custom))
      await(joined.pull()) shouldBe Some(1)
      await(joined.pull().failed) should be theSameInstanceAs refused
    }
  }

  it should "finish a long cancellation chain when its first input settles late" in {
    val first = Promise[Unit]()
    var started = 0
    val inputs = (1 to 10000).map { n =>
      new Stream[Future, Int] {
        def pull(): Future[Option[Int]] = Future.successful(None)
        def cancel(): Future[Unit] = {
          started += 1
          if (n == 1) first.future else Future.unit
        }
      }
    }
    val done = inputs.reduceLeft[Stream[Future, Int]](_ ++ _).cancel()
    started shouldBe inputs.length
    done.isCompleted shouldBe false
    first.success(())
    await(done) shouldBe (())
  }

  it should "flatten deep joins and skip thousands of empty inputs in either direction" in {
    val inputs = (1 to 10000).map(n => if (n % 1000 == 0) finite(n) else finite[Int]())
    val expected = (1000 to 10000 by 1000).toVector
    all(inputs.reduceLeft(_ ++ _)) shouldBe expected
    val reversed = (1 to 10000).map(n => if (n % 1000 == 0) finite(n) else finite[Int]())
    all(reversed.reduceRight(_ ++ _)) shouldBe expected
  }

  for ((name, effect) <- List("built-in" -> Effect.futureEffect, "composed" -> new ReaderFiberFutureEffect())) {
    given Effect[Future] = effect
    def letters(n: Int) = finite(s"${n}a", s"${n}b", s"${n}c")

    s"Concatenation with the $name Future instance" should "stop reading either side at its first EOF" in {
      val joined = finite(1, 2).concat(finite[Int]()) ++ finite(3, 3)
      all(joined) shouldBe Vector(1, 2, 3, 3)
      await(joined.pull()) shouldBe None
      val emptyPair = finite[Int]() ++ finite[Int]()
      await(emptyPair.pull()) shouldBe None
      await(emptyPair.pull()) shouldBe None
    }

    s"Mapping to streams with the $name Future instance" should "preserve order across child boundaries" in {
      val ordered = Vector("1a", "1b", "1c", "2a", "2b", "2c", "3a", "3b", "3c")
      all(finite(1, 2, 3).flatMap(letters)) shouldBe ordered
      all(finite(1, 2, 3).flatMapConcat(letters)) shouldBe ordered
      all(for (n <- finite(1, 2); letter <- letters(n)) yield letter.toUpperCase) shouldBe
        Vector("1A", "1B", "1C", "2A", "2B", "2C")
      all(finite(1, 2, 3).flatMapMerge(2)(letters)) shouldBe Vector("1a", "2a", "1b", "2b", "1c", "2c", "3a", "3b", "3c")
      all(finite(1, 2, 3).flatMapMerge(3)(letters)) shouldBe Vector("1a", "2a", "3a", "1b", "2b", "3b", "1c", "2c", "3c")
    }

    it should "end on an empty source and skip long runs of empty children" in {
      all(Stream.empty[Future, Int].flatMap(letters)) shouldBe Vector.empty
      all(finite(1, 2, 3).flatMap(_ => finite[Int]())) shouldBe Vector.empty
      val emptyOuter = finite[Int]().flatMap(letters)
      await(emptyOuter.pull()) shouldBe None
      await(emptyOuter.pull()) shouldBe None
      val many = await(Stream.emits(1 to 65536).mat[Future]())
      val kept = many.flatMap(n => if (n == 65536) finite(n) else Stream.empty[Future, Int])
      all(kept) shouldBe Vector(65536)
    }
  }

  "Joining two files" should "read both through EOF without returning to a closed reader" in {
    val left  = Files.createTempFile("left-", ".txt")
    val right = Files.createTempFile("right-", ".txt")
    try {
      Files.writeString(left, "a1\na2")
      Files.writeString(right, "b1\nb2")
      val joined = await(FileIO.readLines[Future](left)) ++ await(FileIO.readLines[Future](right))
      all(joined) shouldBe Vector("a1", "a2", "b1", "b2")
      await(joined.pull()) shouldBe None
    } finally {
      Files.deleteIfExists(left)
      Files.deleteIfExists(right)
    }
  }

  "concat" should "wait for left EOF and propagate errors from the selected side" in {
    val pending   = Promise[Option[Int]]()
    val readError = new IllegalStateException("left failed")
    val openError = new IllegalStateException("right failed")
    val left = new Stream[Future, Int] {
      private val replies = Iterator(pending.future, Future.successful(Some(6)), Future.successful(None))
      def pull(): Future[Option[Int]] = replies.next()
      def cancel(): Future[Unit]      = Future.unit
    }
    var reads = 0
    val right = new Stream[Future, Int] {
      def pull(): Future[Option[Int]] = {
        reads += 1
        if (reads == 1) throw openError else Future.successful(Some(7))
      }
      def cancel(): Future[Unit] = Future.unit
    }
    val joined = left ++ right
    val first = joined.pull()
    first.isCompleted shouldBe false
    pending.failure(readError)
    await(first.failed) should be theSameInstanceAs readError
    // A failed pull does not end the left side.
    await(joined.pull()) shouldBe Some(6)
    reads shouldBe 0
    await(joined.pull().failed) should be theSameInstanceAs openError
    await(joined.pull()) shouldBe Some(7)
  }

  "flatMapMerge" should "reject nonpositive widths without consuming the source" in {
    val source = finite(1)
    for (width <- List(0, -1)) {
      an[IllegalArgumentException] should be thrownBy source.flatMapMerge(width)(n => finite(n))
    }
    await(source.pull()) shouldBe Some(1)
  }

  it should "construct children only on demand and surface a failed replacement" in {
    val error = new IllegalStateException("factory failed")
    var opened = Vector.empty[Int]
    val source = finite(1, 2, 3)
    val merged = source.flatMapMerge(1) { n =>
      opened :+= n
      if (n == 2) throw error else finite(n)
    }
    opened shouldBe empty
    await(merged.pull()) shouldBe Some(1)
    opened shouldBe Vector(1)
    await(merged.pull().failed) should be theSameInstanceAs error
    opened shouldBe Vector(1, 2)
    await(source.pull()) shouldBe Some(3)
  }

  "Cancellation" should "reach both concatenated sources and only the outer stream of a merge" in {
    val left  = Queue[Future, Int]()
    val right = Queue[Future, Int]()
    val child = Queue[Future, Int]()
    left.offerUnsafe(1) shouldBe true
    child.offerUnsafe(2) shouldBe true
    val merged = (left.stream ++ right.stream).flatMap(_ => child.stream)
    await(merged.pull()) shouldBe Some(2)
    await(merged.cancel())
    left.isClosed shouldBe true
    right.isClosed shouldBe true
    child.isClosed shouldBe false
  }
}
