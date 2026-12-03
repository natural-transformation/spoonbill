package spoonbill.snapshot

import cats.effect.{FiberIO, IO}
import cats.effect.kernel.Outcome
import cats.effect.unsafe.{IORuntime, IORuntimeConfig}
import cats.effect.unsafe.implicits.global
import java.util.concurrent.{CancellationException, CountDownLatch, LinkedBlockingQueue, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{ExecutionContext, Promise}
import scala.jdk.CollectionConverters.*
import spoonbill.cats.IO3Effect
import spoonbill.core.security.Versions.{ViewOwnershipEpoch, ViewRevision}
import spoonbill.effect.Effect

/** Actual fiber cancellation at the store/result and session/acknowledgement boundaries. */
class ProjectedSnapshotCancellationSpec extends AnyFlatSpec with Matchers {
  private given Effect[IO] = new IO3Effect(global)
  private def revision(value: Long): ViewRevision = ViewRevision.fromLong(value).toOption.get

  private final class SteppedExecutor extends ExecutionContext {
    private val tasks = new LinkedBlockingQueue[Runnable]()
    def execute(task: Runnable): Unit = tasks.put(task)
    def reportFailure(cause: Throwable): Unit = throw cause
    def step(): Unit = Option(tasks.poll(5, TimeUnit.SECONDS)).fold(fail("Cancellation made no progress"))(_.run())
    def hold(): List[Runnable] = {
      val held = new java.util.ArrayList[Runnable]()
      tasks.drainTo(held)
      held.asScala.toList
    }
    def resume(held: List[Runnable]): Unit = held.foreach(tasks.put)
    def runtime(config: IORuntimeConfig = IORuntimeConfig()): IORuntime =
      IORuntime(this, ExecutionContext.global, global.scheduler, () => (), config)
  }

  /** A committed compare-and-save cannot be cancelled; its acknowledgement can be held after storage changed. */
  private final class Store(initial: Option[Int] = None) extends ViewSnapshotStore[IO, Int] {
    private val stored = new AtomicReference((revision(if (initial.isDefined) 1 else 0), initial))
    val ownerEpoch: ViewOwnershipEpoch = ViewOwnershipEpoch.fromLong(1).toOption.get
    val pauseLoad = new AtomicBoolean()
    val pauseSave = new AtomicBoolean()
    val settled = new CountDownLatch(1)
    val delivery = Promise[Unit]()
    def current: Long = stored.get()._1.toLong
    private def held[A](armed: AtomicBoolean, result: A): IO[A] =
      if (armed.compareAndSet(true, false)) IO(settled.countDown()) *> IO.fromFuture(IO(delivery.future)).as(result)
      else IO.pure(result)
    def load(): IO[Either[ViewSnapshotError, SnapshotLoad[Int]]] = IO.uncancelable { _ =>
      IO {
        val (current, value) = stored.get()
        Right(value.fold[SnapshotLoad[Int]](SnapshotLoad.Empty(current))(SnapshotLoad.Restored(current, _)))
      }.flatMap(held(pauseLoad, _))
    }
    def save(expected: ViewRevision, value: Int): IO[Either[ViewSnapshotError, ViewRevision]] = IO.uncancelable { _ =>
      IO {
        val before = stored.get()
        if (before._1 != expected) Left(ViewSnapshotError.RevisionConflict)
        else {
          val next = revision(expected.toLong + 1)
          if (stored.compareAndSet(before, (next, Some(value)))) Right(next)
          else Left(ViewSnapshotError.RevisionConflict)
        }
      }.flatMap(held(pauseSave, _))
    }
    def reset(expected: ViewRevision, value: Int): IO[Either[ViewSnapshotError, ViewRevision]] = save(expected, value)
    def session: ViewSnapshotSession[IO, Int] = ViewSnapshotSession.projected(this, identity, (_, restored) => restored)
    def cancelBeforeDelivery(fiber: FiberIO[?]): Unit = {
      val stepped = new SteppedExecutor
      val cancelled = fiber.cancel.unsafeToFuture()(stepped.runtime())
      stepped.step() // Register cancellation before the committed store result is released.
      delivery.trySuccess(())
      while (!cancelled.isCompleted) stepped.step()
    }
  }

  "A projected snapshot session" should "give back its initialization claim after actual cancellation" in {
    val store = new Store()
    val session = store.session
    val initialization = session.initialize(1)
    store.pauseLoad.set(true)
    val fiber = initialization.start.unsafeRunSync()
    try {
      store.settled.await(5, TimeUnit.SECONDS) shouldBe true
      // Refused concurrent executions must not release the first execution's claim.
      for (_ <- 1 to 2) initialization.attempt.unsafeRunSync() should matchPattern { case Left(_: IllegalStateException) => }
      store.cancelBeforeDelivery(fiber)
      fiber.join.unsafeRunSync() shouldBe Outcome.Canceled()
      session.initialize(1).unsafeRunSync() shouldBe 1
      session.commit(2).unsafeRunSync()
      store.current shouldBe 2L
    } finally store.delivery.trySuccess(())
  }

  it should "record a durable save before honoring commit cancellation, so the next commit succeeds" in {
    val store = new Store()
    val session = store.session
    session.initialize(1).unsafeRunSync()
    store.pauseSave.set(true)
    val fiber = session.commit(2).start.unsafeRunSync()
    try {
      store.settled.await(5, TimeUnit.SECONDS) shouldBe true
      store.current shouldBe 2L // Persistence has changed; only the result is held.
      store.cancelBeforeDelivery(fiber)
      session.commit(3).attempt.unsafeRunSync() shouldBe Right(())
      store.current shouldBe 3L
    } finally store.delivery.trySuccess(())
  }

  it should "remain usable when cancellation lands at each scheduling point of seeding or restoration" in {
    def shifted(prefix: Int, task: IO[Int]): IO[Int] =
      if (prefix == 0) task else IO.unit.flatMap(_ => shifted(prefix - 1, task))
    for (initial <- List(None, Some(4)); prefix <- 0 until 3) {
      def cancelledAfter(steps: Int): Boolean = {
        val store = new Store(initial)
        val session = store.session
        val stepped = new SteppedExecutor
        val (outcome, cancel) = shifted(prefix, session.initialize(1))
          .unsafeToFutureCancelable()(stepped.runtime(IORuntimeConfig(1, 2)))
        (1 to steps).iterator.takeWhile(_ => !outcome.isCompleted).foreach(_ => stepped.step())
        val cancelling = !outcome.isCompleted
        if (cancelling) {
          val paused = stepped.hold()
          val cancelled = cancel()
          stepped.step()
          stepped.resume(paused)
          while (!cancelled.isCompleted || !outcome.isCompleted) stepped.step()
        }
        withClue(s"initial=$initial prefix=$prefix steps=$steps: ") {
          outcome.value.foreach(_.failed.foreach(_ shouldBe a[CancellationException]))
          val retried = session.initialize(1).attempt.unsafeRunSync()
          retried.left.foreach(_ shouldBe an[IllegalStateException])
          if (outcome.value.exists(_.isSuccess)) retried.isLeft shouldBe true
          store.current shouldBe 1L
          session.commit(9).attempt.unsafeRunSync() shouldBe Right(())
          store.current shouldBe 2L
        }
        cancelling
      }
      val points = (1 to 256).iterator.takeWhile(cancelledAfter).size
      points should be > 1
      points should be < 256
    }
  }
}
