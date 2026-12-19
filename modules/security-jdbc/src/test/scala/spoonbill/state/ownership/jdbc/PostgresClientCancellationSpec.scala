package spoonbill.state.ownership.jdbc

import _root_.zio.{Runtime, Task, ZIO}
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.cats.IO3Effect
import spoonbill.effect.Effect
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.zio.taskEffectInstance

final class PostgresClientCancellationSpec extends AnyFlatSpec with Matchers {
  private def check[F[_]](invalidClock: Boolean)(cancel: (F[Result], Future[Thread]) => F[Boolean])(using effect: Effect[F]): Unit =
    Using.resource(new StateDatabase()) { db =>
      val limits = Limits(Millis(100), Millis(50), Millis(30), Millis(60), 1, 1, 1, 16, 5, 64)
      val store = PostgresStateRepository.create(db.source, limits)
      val peer = PostgresStateRepository.open(db.source, store)
      val id = peer.admit(Command.Register(InstanceId(UUID.randomUUID()))).toOption.get
      val armed = new AtomicBoolean(false)
      val entered = Promise[Thread]()
      val resume = new CountDownLatch(1)
      val returned = new AtomicBoolean(false)
      val source = StateDatabase.proxy(classOf[DataSource], db.source) {
        case ("getConnection", open) if armed.get() =>
          StateDatabase.proxy(classOf[Connection], open().asInstanceOf[Connection]) {
            case ("prepareStatement", prepare) =>
              entered.success(Thread.currentThread())
              require(resume.await(60, TimeUnit.SECONDS))
              prepare()
            case ("close", close) =>
              val result = close()
              returned.set(true)
              result
          }
      }
      val repo = PostgresStateRepository.open(source, store)
      val jdbc = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())
      try {
        val worker = Await.result(Future(Thread.currentThread())(jdbc), 10.seconds)
        val base = repo.client[F](jdbc, ExecutionContext.global)
        val invalid = Promise[Throwable]()
        val client = base.supervised(error => { invalid.success(error); () })
        armed.set(true)
        val cancelled = cancel(client.commit(id), entered.future)
        Await.result(effect.toFuture(cancelled), 30.seconds) shouldBe true
        Await.result(entered.future, 10.seconds) shouldBe worker
        returned.get() shouldBe false
        peer.resolve(id) shouldBe Result.Pending

        // The waiting fiber has finished. The JDBC worker still owns the
        // connection and can complete the original command independently.
        val replacement = Promise[Throwable]()
        base.supervised(error => { replacement.success(error); () })
        if (invalidClock) db.at(-1)
        resume.countDown()
        Await.result(Future(())(jdbc), 30.seconds)
        returned.get() shouldBe true
        replacement.isCompleted shouldBe false
        if (invalidClock) {
          val failure = Await.result(invalid.future, 10.seconds).asInstanceOf[PostgresStateRepository.Failure]
          failure.invalidatesLease shouldBe true
          db.at(0)
          peer.resolve(id) shouldBe Result.Pending
        } else {
          invalid.isCompleted shouldBe false
          peer.resolve(id) shouldBe a[Result.Registered]
        }
      } finally {
        resume.countDown()
        jdbc.shutdown()
        if (!jdbc.awaitTermination(30, TimeUnit.SECONDS)) jdbc.shutdownNow()
      }
    }

  for (invalidClock <- List(false, true)) {
    "The PostgreSQL client" should s"finish Cats Effect 3 cancellation before an outstanding commit returns (invalidClock=$invalidClock)" in {
      check[IO](invalidClock) { (commit, entered) =>
        for {
          fiber <- commit.start
          _ <- IO.fromFuture(IO.pure(entered))
          _ <- fiber.cancel
          result <- fiber.join
        } yield result.isCanceled
      }(using new IO3Effect(global))
    }

    it should s"finish ZIO 2 interruption before an outstanding commit returns (invalidClock=$invalidClock)" in {
      check[Task](invalidClock) { (commit, entered) =>
        for {
          fiber <- commit.fork
          _ <- ZIO.fromFuture(_ => entered)
          result <- fiber.interrupt
        } yield result.isInterrupted
      }(using taskEffectInstance(Runtime.default))
    }
  }
}
