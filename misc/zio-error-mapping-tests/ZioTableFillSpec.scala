package spoonbill.zio

import _root_.zio.{Fiber, Promise, Runtime, Task, ZIO}
import java.util.concurrent.CancellationException
import org.scalatest.flatspec.AnyFlatSpec
import scala.concurrent.Await
import scala.concurrent.duration.*
import spoonbill.effect.{AsyncTable, Effect}

/** Exercise the same registration and cleanup on both ZIO versions. */
final class ZioTableFillSpec extends AnyFlatSpec {
  private given f: Effect[Task] = taskEffectInstance(Runtime.default)
  private def run[A](body: Task[A]): A = Await.result(f.toFuture(body), 5.seconds)

  // Wait inside the registration mask until interruption has been requested.
  private def stopped: Task[Unit] =
    ZIO.descriptorWith(d => if (d.interrupters.isEmpty) ZIO.yieldNow *> stopped else ZIO.unit)

  for (step <- List("interrupted wait", "interrupted join", "failure and interrupted join")) {
    "An interrupted table fill" should s"settle every reader after $step" in {
      val failure = new IllegalStateException("factory")
      val table = AsyncTable.unsafeCreateEmpty[Task, String, Unit]
      val (joined, later) = run(for {
        entered <- Promise.make[Nothing, Unit]
        loader <- (ZIO.never: Task[Unit]).interruptible.forkDaemon
        owner <- table.getFill("key") {
          entered.succeed(()) *> stopped *> (step match {
            case "interrupted wait" => ZIO.never.interruptible
            case "interrupted join" => loader.join
            case _ => ZIO.fail(failure).ensuring(loader.join.orDie)
          })
        }.forkDaemon
        _ <- entered.await
        joined <- table.get("key").either.forkDaemon
        settled <- table.settled("key").forkDaemon
        _ <- joined.status.repeatUntil(_.isInstanceOf[Fiber.Status.Suspended])
        _ <- settled.status.repeatUntil(_.isInstanceOf[Fiber.Status.Suspended])
        // Both interrupts have the same sender. Recovery may have to
        // propagate the native cause without invoking any error handler.
        _ <- loader.interrupt
        _ <- owner.interrupt
        _ <- settled.join
        first <- joined.join
        replay <- table.getFill("key")(ZIO.unit).either
      } yield (first, replay))
      // A typed error can still reach recovery on a mixed native cause.
      val error = joined.swap.toOption.get
      assert((error eq failure) || error.isInstanceOf[CancellationException])
      assert(later.left.exists(_ eq error))
    }
  }

  it should "leave a new fill alone when the removed owner is interrupted" in {
    val table = AsyncTable.unsafeCreateEmpty[Task, String, Int]
    val (fresh, replay) = run(for {
      entered <- Promise.make[Nothing, Unit]
      replaced <- Promise.make[Nothing, Unit]
      release <- Promise.make[Nothing, Int]
      old <- table.getFill("key")(entered.succeed(()) *> ZIO.never.interruptible).forkDaemon
      _ <- entered.await
      _ <- table.remove("key")
      next <- table.getFill("key")(replaced.succeed(()) *> release.await).forkDaemon
      _ <- replaced.await
      _ <- old.interrupt
      _ <- release.succeed(7)
      result <- next.join
      stored <- table.get("key")
    } yield (result, stored))
    assert(fresh == 7 && replay == fresh)
  }
}
