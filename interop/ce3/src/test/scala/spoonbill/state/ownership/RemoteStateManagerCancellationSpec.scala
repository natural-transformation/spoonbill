package spoonbill.state.ownership

import avocet.Id
import cats.effect.{Deferred, IO, IOLocal, Ref}
import cats.effect.unsafe.implicits.global
import java.util.UUID
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.concurrent.{Await, Promise}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.cats.IO3Effect
import spoonbill.effect.Effect
import spoonbill.state.{StateDeserializer, StateSerializer}
import StorageProtocol.*
import StorageProtocol.Command.*
import StorageProtocol.Result.*

final class RemoteStateManagerCancellationSpec extends RemoteOwnershipCancellationChecks[IO] {
  protected given effect: Effect[IO] = new IO3Effect(global)
  protected def start(task: IO[Unit]): IO[IO[Unit]] = task.start.map(_.cancel)

  private given StateSerializer[Byte]   = value => Array(value)
  private given StateDeserializer[Byte] = _.headOption

  private def run[A](program: IO[A]): A = Await.result(program.timeout(30.seconds).unsafeToFuture(), 31.seconds)

  private class Repository extends StateRepository[IO] {
    val limits = Limits(Millis(10), Millis(5), Millis(20), Millis(30), 1, 1, 1, 16, 1, 16)
    val backend = new InMemoryStateRepository(limits, () => 0L).client[IO]
    def admit(command: Command) = backend.admit(command)
    def commit(id: OperationId) = backend.commit(id)
    def cancel(id: OperationId) = backend.cancel(id)
    def resolve(id: OperationId) = backend.resolve(id)
    def read(owner: Owner, cached: Option[Long]) = backend.read(owner, cached)
    def expiredCandidates(limit: Int) = backend.expiredCandidates(limit)

    def open(effect: Effect[IO] = summon[Effect[IO]]): IO[RemoteStateManager[IO]] = {
      def send(command: Command) = backend.admit(command).flatMap(id => backend.commit(id.toOption.get))
      for {
        registration <- send(Register(InstanceId(UUID.randomUUID())))
        lease = registration.asInstanceOf[Registered].lease
        reserved <- send(Reserve(lease, Qsid.of("io", "page").viewKey))
        token = reserved.asInstanceOf[Reserved].render
        _ <- send(Publish(token, Vector[Byte](1), Millis(5)))
        claim <- send(Claim(lease, token.page, Retention.Discard))
      } yield new RemoteStateManager[IO](this, claim.asInstanceOf[Claimed], maxQueued = 1, supervision = None)(using effect)
    }
  }

  "A cancelled admission" should "leave its command pending and allow a fresh evaluation of the same write" in {
    run {
      for {
        admitted <- Deferred[IO, OperationId]
        repo = new Repository {
          override def admit(command: Command) = backend.admit(command).flatMap { result =>
            admitted.complete(result.toOption.get).flatMap(first => if (first) IO.never else IO.pure(result))
          }
        }
        cell <- repo.open()
        write = cell.manager.write(Id.TopLevel, 2.toByte)
        first <- write.start
        id <- admitted.get
        _ <- first.cancel
        _ <- IO(cell.uncertain shouldBe None)
        _ <- write
        original <- repo.resolve(id)
        current <- repo.read(cell.owner, None)
      } yield {
        original shouldBe Pending
        current shouldBe ReadResult.Snapshot(2L, Map(Id.TopLevel -> Vector[Byte](2)))
      }
    }
  }

  for (applied <- List(false, true)) {
    "An interrupted commit" should s"quarantine both handles until the same id is settled (applied=$applied)" in {
      run {
        for {
          entered <- Deferred[IO, OperationId]
          repo = new Repository {
            override def commit(id: OperationId): IO[Result] =
              (if (applied) backend.commit(id).void else IO.unit) *> entered.complete(id) *> IO.never
          }
          cell <- repo.open()
          writer <- cell.manager.write(Id.TopLevel, 2.toByte).start
          id <- entered.get
          _ <- writer.cancel
          _ <- IO(cell.uncertain shouldBe Some(id))
          read <- cell.attachedManager.read[Byte](Id.TopLevel).attempt
          edit <- cell.manager.delete(Id.TopLevel).attempt
          receipt <- cell.reconcile(id)
          current <- cell.attachedManager.read[Byte](Id.TopLevel)
        } yield {
          List(read, edit).foreach {
            case Left(error: RemoteStateManager.Uncertain) => error.operation shouldBe id
            case other => fail(s"Unexpected operation while uncertain: $other")
          }
          receipt shouldBe (if (applied) Changed(2L) else Rejected(Rejection.Cancelled))
          cell.uncertain shouldBe None
          current shouldBe Some(if (applied) 2.toByte else 1.toByte)
        }
      }
    }
  }

  "A cancelled waiter" should "free its only slot and resume the next write with that caller's context" in {
    val waiting = Promise[Unit]()
    val replaced = Promise[Unit]()
    val observed = new IO3Effect(global) {
      private val turns = new AtomicInteger()
      override def promise[A](register: Effect.Promise[A] => Unit): IO[A] = super.promise { callback =>
        register(callback)
        // The first registration owns the turn. The next two must wait for that writer.
        turns.incrementAndGet() match {
          case 2 => waiting.success(())
          case 3 => replaced.success(())
          case _ => ()
        }
      }
    }
    run {
      for {
        local <- IOLocal("default")
        calls <- Ref.of[IO, List[String]](Nil)
        entered <- Deferred[IO, Unit]
        release <- Deferred[IO, Unit]
        repo = new Repository {
          override def commit(id: OperationId) =
            local.get.flatMap(name => calls.update(_ :+ name)) *>
              entered.complete(()).flatMap(first => if (first) release.get else IO.unit) *> backend.commit(id)
        }
        cell <- repo.open(observed)
        first <- (local.set("first") *> cell.manager.write(Id.TopLevel, 2.toByte)).start
        _ <- entered.get
        cancelled <- cell.attachedManager.delete(Id.TopLevel).start
        _ <- IO.fromFuture(IO.pure(waiting.future))
        _ <- cancelled.cancel
        outcome <- cancelled.join
        next <- (local.set("next") *> cell.attachedManager.write(Id.TopLevel, 3.toByte)).start
        _ <- IO.fromFuture(IO.pure(replaced.future))
        _ <- release.complete(())
        _ <- first.joinWithNever *> next.joinWithNever
        contexts <- calls.get
        current <- repo.read(cell.owner, None)
      } yield {
        outcome.isCanceled shouldBe true
        contexts shouldBe List("first", "next")
        current shouldBe ReadResult.Snapshot(3L, Map(Id.TopLevel -> Vector[Byte](3)))
      }
    }
  }

  "An early finalizer" should "prevent late admission without blocking a later write" in {
    // Cats Effect 2 and Monix can run cleanup before the protected task has started.
    val early = new IO3Effect(global) {
      private val once = new AtomicBoolean(true)
      override def guarantee[A](task: IO[A])(finalizer: => IO[Unit]): IO[A] =
        if (once.getAndSet(false)) finalizer *> task else super.guarantee(task)(finalizer)
    }
    val admissions = new AtomicInteger()
    val repo = new Repository {
      override def admit(command: Command) = IO(admissions.incrementAndGet()) *> backend.admit(command)
    }
    val cell = run(repo.open(early))
    run(cell.manager.write(Id.TopLevel, 2.toByte).attempt) match {
      case Left(error: StateRepository.Rejected) => error.reason shouldBe Rejection.Cancelled
      case other => fail(s"Unexpected late write result: $other")
    }
    admissions.get() shouldBe 0
    run(cell.manager.write(Id.TopLevel, 3.toByte))
    run(repo.read(cell.owner, None)) shouldBe ReadResult.Snapshot(2L, Map(Id.TopLevel -> Vector[Byte](3)))
  }
}
