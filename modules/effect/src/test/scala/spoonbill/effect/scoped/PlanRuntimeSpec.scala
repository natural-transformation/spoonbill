package spoonbill.effect.scoped

import java.nio.file.{Files as JavaFiles}
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import spoonbill.effect.{Effect, ReaderFiberFutureEffect, StreamLoop}

final class PlanRuntimeSpec extends AnyFlatSpec with Matchers {
  private given StreamRuntime[Future] = StreamRuntime.future(Effect.futureEffect)
  private def await[A](future: Future[A]): A = Await.result(future, 15.seconds)
  private def values(xs: Int*): Stream[Future, Int] = Stream.Values(xs.toVector)
  private def all[A](plan: Stream[Future, A]): Vector[A] = await(plan.fold(Vector.empty[A])(_ :+ _))

  // This input has a single EOF and cannot be read again after retirement.
  private def one(release: => Future[Unit]): Stream[Future, Int] = Stream.resource[Future, Int] { opening =>
    opening.acquire(Future.successful(new Input[Future, Int] {
      private val replies = Iterator(Some(1), None)
      def read(): Future[Option[Int]] = Future.successful(replies.next())
      def interrupt(): Future[Unit] = Future.unit
      def close(): Future[Unit] = release
    }))(_.close())
  }

  "A plan" should "evaluate callbacks on demand and open a fresh cursor on every run" in {
    val visited = new ConcurrentLinkedQueue[Int]
    val plan = values(1, 2, 2).map { n => visited.add(n); n + 1 }
      .evalMap(n => Future.successful(2 * n))
      .evalMapScoped((scope, n) => scope.use(values(n, n))(_.fold(0)(_ + _)))
    visited.isEmpty shouldBe true
    await(plan.use(_.pull())) shouldBe Some(8)
    all(plan) shouldBe Vector(8, 12, 12)
    visited.asScala.toList shouldBe List(1, 1, 2, 2)
  }

  it should "open a UTF-8 file afresh for each occurrence, including an empty one" in {
    val file = JavaFiles.createTempFile("scoped-lines", ".txt")
    try {
      val files = new Files[Future]
      val lines = files.lines(file)
      all(lines) shouldBe empty
      JavaFiles.writeString(file, "あ\nβ\n")
      all(lines ++ lines) shouldBe Vector("あ", "β", "あ", "β")
    } finally JavaFiles.delete(file)
  }

  "Concatenation" should "wait for release before constructing the next plan" in {
    val closing = Promise[Unit]()
    val release = Promise[Unit]()
    val opened = new AtomicInteger
    val plan = one { closing.success(()); release.future } ++ {
      opened.incrementAndGet()
      values(2)
    }
    val done = plan.fold(Vector.empty[Int])(_ :+ _)
    try {
      await(closing.future)
      opened.get() shouldBe 0
      done.isCompleted shouldBe false
    } finally release.trySuccess(())
    await(done) shouldBe Vector(1, 2)
    opened.get() shouldBe 1
  }

  it should "propagate failures constructing the deferred right side" in {
    val error = new IllegalStateException("opening the right side")
    val joined = values(1) ++ (throw error)
    await(joined.use(_.pull())) shouldBe Some(1)
    await(joined.fold(0)(_ + _).failed) should be theSameInstanceAs error
  }

  it should "skip deep left and right joins in a single pull" in {
    val blank = values()
    val left = (1 to 10000).foldLeft(blank)((acc, _) => acc ++ blank)
    val right = (1 to 10000).foldLeft(values(7))((acc, _) => blank ++ acc)
    all(left ++ right) shouldBe Vector(7)
  }

  "Interleaving" should "rotate slots, yield on empty replacements and preserve duplicates" in {
    val children = Vector(values(1, 2), values(3, 4, 5), values(), values(6), values(7, 7))
    val input = values(0, 1, 2, 3, 4)
    all(input.interleaveMap(Width.from(2).get)(children.apply)) shouldBe Vector(1, 3, 2, 4, 5, 6, 7, 7)
    all(input.flatMap(children.apply)) shouldBe Vector(1, 2, 3, 4, 5, 6, 7, 7)
    all(values().flatMap(_ => fail("unexpected child"))) shouldBe empty
  }

  it should "trampoline empty children through the supplied Future instance" in {
    val forks = new AtomicInteger
    val observed = new ReaderFiberFutureEffect {
      override def fork[A](task: => Future[A])(implicit ec: ExecutionContext): Future[A] = {
        if (ec.isInstanceOf[StreamLoop]) forks.incrementAndGet()
        super.fork(task)
      }
    }
    val n = 10000
    val input = Stream.Values[Future, Int]((1 to n).toVector)
    val plan = input.flatMap(i => if (i == n) values(i) else values())
    await(plan.use(_.pull())(using StreamRuntime.future(observed))) shouldBe Some(n)
    forks.get() should be >= (n - 1)
  }

  it should "release rows before their enclosing session on an early return" in {
    val events = new ConcurrentLinkedQueue[String]
    def record(text: String): Future[Unit] = { events.add(text); Future.unit }
    val session = Resource[Future, String](
      _.acquire(Future.successful("db"))(_ => Future.unit),
      _ => Future.unit,
      db => record(db)
    )
    val plan = Stream.using(session)(_ => one(record("row")).map(_ + 1))
    await(plan.use(_.pull())) shouldBe Some(2)
    events.asScala.toList shouldBe List("row", "db")
  }

  it should "hold the producing row and session until a suspended step actually exits after stop" in {
    val entered = Promise[Scope[Future]]()
    val resume = Promise[Unit]()
    val closed = new ConcurrentLinkedQueue[String]
    def record(text: String): Future[Unit] = { closed.add(text); Future.unit }
    val session = Resource[Future, String](
      _.acquire(Future.successful("db"))(_ => Future.unit),
      _ => Future.unit,
      db => record(db)
    )
    val plan = Stream.using(session)(_ => values(1).flatMap(_ => one(record("row")))).map(_ + 1)
    val done = Scope.scoped[Future, Unit] { scope =>
      scope.use(plan)(_.foreach { _ => entered.success(scope); resume.future })
    }
    val scope = await(entered.future)
    try {
      await(scope.requestStop())
      closed.isEmpty shouldBe true
      scope.awaitReleased().isCompleted shouldBe false
    } finally resume.trySuccess(())
    await(done.failed) shouldBe a[StreamCanceled]
    await(scope.awaitReleased())
    closed.asScala.toList shouldBe List("row", "db")
  }
}
