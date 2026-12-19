package spoonbill.state.ownership

import _root_.zio.{Duration, FiberRef, Promise, Ref, Runtime, Task, ZIO}
import avocet.Id
import java.util.UUID
import scala.concurrent.Await
import scala.concurrent.duration.DurationInt
import spoonbill.Qsid
import spoonbill.effect.Effect
import spoonbill.zio.{Zio2Effect, taskEffectInstance}
import StorageProtocol.*
import StorageProtocol.Command.*
import StorageProtocol.Result.*

final class RemoteStateManagerInterruptionSpec extends RemoteOwnershipCancellationChecks[Task] {
  protected given effect: Effect[Task] = taskEffectInstance(Runtime.default)
  protected def start(task: Task[Unit]): Task[Task[Unit]] = task.forkDaemon.map(_.interrupt.unit)

  private val policy = Limits(Millis(10), Millis(5), Millis(20), Millis(30), 1, 1, 1, 16, 1, 16)

  "A snapshot" should "report retirement after loading through ZIO's typed error channel" in {
    val store = new InMemoryStateRepository(policy, () => 0L)
    val lease = store.acquire(Register(InstanceId(UUID.randomUUID()))).asInstanceOf[Registered].lease
    val token = store.reserve(lease, Qsid.of("zio", "page").viewKey).asInstanceOf[Reserved].render
    store.publish(token, Vector[Byte](1), Millis(5)) shouldBe Published(token.page)
    val claim = store.acquire(Claim(lease, token.page, Retention.Discard)).asInstanceOf[Claimed]
    val backend = store.client[Task]
    lazy val cell: RemoteStateManager[Task] = {
      // Retire after the manager accepts the row, before it hands the snapshot to its caller.
      val effect = new Zio2Effect[Any, Throwable](Runtime.default, identity, identity) {
        override def delay[A](value: => A): Task[A] = super.delay(value).tap {
          case _: ReadResult.Snapshot => ZIO.succeed(cell.retire())
          case _                      => ZIO.unit
        }
      }
      new RemoteStateManager[Task](backend, claim, maxQueued = 1, supervision = None)(using effect)
    }

    Await.result(Effect[Task].toFuture(cell.manager.snapshot.either), 31.seconds) match {
      case Left(error: StateRepository.Rejected) => error.reason shouldBe Rejection.Lost
      case other => fail(s"Expected a lost snapshot, got $other")
    }
  }

  "An interrupted reconciliation" should "keep the committed delete retryable in the next caller's context" in {
    val backend = new InMemoryStateRepository(policy, () => 0L).client[Task]
    def send(command: Command) = backend.admit(command).flatMap(id => backend.commit(id.toOption.get))
    val checked = ZIO.scoped {
      for {
        registration <- send(Register(InstanceId(UUID.randomUUID())))
        lease = registration.asInstanceOf[Registered].lease
        reserved <- send(Reserve(lease, Qsid.of("zio", "page").viewKey))
        token = reserved.asInstanceOf[Reserved].render
        _ <- send(Publish(token, Vector[Byte](1), Millis(5)))
        claim <- send(Claim(lease, token.page, Retention.Discard))
        local <- FiberRef.make("default")
        committed <- Promise.make[Nothing, (OperationId, String)]
        settling <- Promise.make[Nothing, Unit]
        attempts <- Ref.make(List.empty[(OperationId, String)])
        repo = new StateRepository[Task] {
          val limits = policy
          def admit(command: Command) = backend.admit(command)
          def read(owner: Owner, cached: Option[Long]) = backend.read(owner, cached)
          def resolve(id: OperationId) = backend.resolve(id)
          def expiredCandidates(limit: Int) = backend.expiredCandidates(limit)
          def commit(id: OperationId): Task[Result] =
            backend.commit(id) *> local.get.flatMap(name => committed.succeed(id -> name)) *> ZIO.never
          def cancel(id: OperationId): Task[Result] = for {
            outcome <- backend.cancel(id)
            name <- local.get
            _ <- attempts.update(_ :+ (id -> name))
            first <- settling.succeed(())
            _ <- ZIO.when(first)(ZIO.never)
          } yield outcome
        }
        cell = new RemoteStateManager[Task](repo, claim.asInstanceOf[Claimed], maxQueued = 1, supervision = None)
        edit <- local.locally("edit")(cell.manager.delete(Id.TopLevel)).fork
        submitted <- committed.await
        interrupted <- edit.interrupt
        reconcile = cell.reconcile(submitted._1)
        first <- local.locally("first")(reconcile).fork
        _ <- settling.await
        cancelled <- first.interrupt
        pending = cell.uncertain
        result <- local.locally("retry")(reconcile)
        observed <- attempts.get
        current <- backend.read(cell.owner, None)
      } yield {
        interrupted.isInterrupted shouldBe true
        submitted._2 shouldBe "edit"
        cancelled.isInterrupted shouldBe true
        pending shouldBe Some(submitted._1)
        observed shouldBe List(submitted._1 -> "first", submitted._1 -> "retry")
        result shouldBe Changed(2L)
        cell.uncertain shouldBe None
        current shouldBe ReadResult.Snapshot(2L, Map.empty)
      }
    }
    val bounded = checked.timeoutFail(new IllegalStateException("Reconciliation timeout"))(Duration.fromSeconds(30))
    Await.result(Effect[Task].toFuture(bounded), 31.seconds)
  }
}
