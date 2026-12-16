package spoonbill.state.ownership

import avocet.Id
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Promise}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.effect.Effect
import spoonbill.state.StateSerializer
import StorageProtocol.*
import StorageProtocol.Command.*
import StorageProtocol.Result.*

/** On CE2 and Monix the finalizer can run while a masked commit is still suspended. */
abstract class RemoteStateManagerCancellationChecks[F[_]] extends AnyFlatSpec with Matchers {
  protected given effect: Effect[F]
  protected def start(write: F[Unit]): F[F[Unit]]
  private given StateSerializer[Byte] = value => Array(value)

  for (applied <- List(false, true)) {
    "A cancelled write" should s"keep its late receipt separate from the next edit (applied=$applied)" in {
      val F = effect
      def run[A](task: F[A]): A = Await.result(F.toFuture(task), 30.seconds)
      val policy = Limits(Millis(10), Millis(5), Millis(20), Millis(30), 1, 1, 1, 16, 1, 16)
      val backend = new InMemoryStateRepository(policy, () => 0L).client[F]
      def send(command: Command) = run(backend.commit(run(backend.admit(command)).toOption.get))
      val lease = send(Register(InstanceId(UUID.randomUUID()))).asInstanceOf[Registered].lease
      val token = send(Reserve(Qsid.of("device", "page").viewKey)).asInstanceOf[Reserved].render
      send(Publish(token, Vector[Byte](1), Millis(5))) shouldBe Published(token.page)
      val claim = send(Claim(lease, token.page, Retention.Discard)).asInstanceOf[Claimed]

      final class Gate {
        val entered = Promise[(OperationId, Effect.Promise[Unit])]()
        val finished = Promise[Result]()

        def hold(id: OperationId, committed: Boolean): F[Result] = F.uncancelable {
          def pause = F.promise[Unit](resume => { entered.success(id -> resume); () })
          val task =
            if (committed) F.flatMap(backend.commit(id))(answer => F.map(pause)(_ => answer))
            else F.flatMap(pause)(_ => backend.commit(id))
          F.map(task) { answer => finished.success(answer); answer }
        }

        def release(expected: Result): Unit = {
          Await.result(entered.future, 30.seconds)._2(Right(()))
          Await.result(finished.future, 30.seconds) shouldBe expected
        }
      }

      val first = new Gate
      val second = new Gate
      val attempts = new AtomicInteger()
      val repo = new StateRepository[F] {
        export backend.{limits, admit, read, resolve, cancel, expiredCandidates}
        def commit(id: OperationId): F[Result] = attempts.incrementAndGet() match {
          case 1 => first.hold(id, applied)
          case 2 => second.hold(id, committed = false)
          case _ => backend.commit(id)
        }
      }
      val cell = new RemoteStateManager[F](repo, claim, maxQueued = 1)
      def interrupt(write: F[Unit], gate: Gate): OperationId = {
        val cancel = run(start(write))
        val id = Await.result(gate.entered.future, 30.seconds)._1
        run(cancel)
        gate.finished.isCompleted shouldBe false
        cell.uncertain shouldBe Some(id)
        id
      }

      val oldId = interrupt(cell.manager.write(Id.TopLevel, 2.toByte), first)
      val outcome = if (applied) Changed(2L) else Rejected(Rejection.Cancelled)
      run(cell.reconcile(oldId)) shouldBe outcome
      val nextId = interrupt(cell.attachedManager.write(Id.TopLevel, 3.toByte), second)
      nextId should not be oldId
      first.release(outcome)
      cell.uncertain shouldBe Some(nextId)
      run(cell.reconcile(nextId)) shouldBe Rejected(Rejection.Cancelled)
      run(cell.manager.write(Id.TopLevel, 4.toByte))
      second.release(Rejected(Rejection.Cancelled))
      cell.uncertain shouldBe None
      attempts.get() shouldBe 3
      val revision = if (applied) 3L else 2L
      run(backend.read(cell.owner, None)) shouldBe ReadResult.Snapshot(revision, Map(Id.TopLevel -> Vector[Byte](4)))
    }
  }
}
