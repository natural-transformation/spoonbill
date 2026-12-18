package spoonbill.state.ownership

import avocet.Id
import java.util.concurrent.Executors
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.effect.Effect
import StorageProtocol.*
import StorageProtocol.Command.*
import StorageProtocol.Result.*

/** Run the same ownership boundaries with each runtime's native cancellation. */
abstract class RemoteOwnershipCancellationChecks[F[_]] extends AnyFlatSpec with Matchers {
  protected given effect: Effect[F]
  protected def start(task: F[Unit]): F[F[Unit]]

  private def await[A](future: Future[A]): A = Await.result(future, 30.seconds)
  private def runTask[A](task: F[A]): A = await(effect.toFuture(task))

  private final class InterruptedEdit(pages: StateRepository[F]) extends StateRepository[F] {
    export pages.{limits, admit, read, resolve, expiredCandidates}
    private val held = Promise[(OperationId, Result, Effect.Promise[Result])]()
    private val reconciled = Promise[(OperationId, Result)]()

    def commit(id: OperationId): F[Result] = effect.flatMap(pages.commit(id)) { receipt =>
      if (held.isCompleted) effect.pure(receipt)
      else effect.promise[Result](resume => { held.success((id, receipt, resume)); () })
    }

    def cancel(id: OperationId): F[Result] = effect.map(pages.cancel(id)) { receipt =>
      reconciled.success(id -> receipt)
      receipt
    }

    def check(view: RemoteOwnership.View[F]): Unit = {
      val manager = view.cell.attachedManager
      val refresh = Promise[Unit]()
      manager.componentEdits.get.observe(() => refresh.success(()), error => refresh.failure(error))
      def write(value: Byte) = manager.write(Id.TopLevel, value)(using byte => Array(byte))
      def current = runTask(manager.snapshot).apply[Byte](Id.TopLevel)(using _.headOption)
      val interrupt = runTask(start(write(2)))
      val (id, receipt, resume) = await(held.future)
      try {
        receipt shouldBe Changed(2L)
        reconciled.isCompleted shouldBe false
        // Only the writer is cancelled. No caller catches Uncertain or requests reconciliation.
        runTask(interrupt)
        await(reconciled.future) shouldBe (id -> receipt)
        current shouldBe Some(2.toByte)
        await(refresh.future)
        runTask(write(3))
      } finally resume(Right(receipt))
      current shouldBe Some(3.toByte)
      view.live shouldBe true
    }
  }

  for (phase <- List("before dispatch", "before the claim reply", "with cancellation queued",
                     "with a commit replay queued", "during view setup", "after an interrupted edit")) {
    val holdCancel = phase == "with cancellation queued"
    val holdReplay = phase == "with a commit replay queued"
    val holdReply = phase == "before the claim reply" || holdCancel
    val setup = phase == "during view setup" || phase == "after an interrupted edit"
    "Cancelling a remote view" should s"allow recovery on the same lease $phase" in {
      val policy = Limits(Millis(100), Millis(5), Millis(20), Millis(30), 1, 1, 1, 16, 1, 16)
      val store = new InMemoryStateRepository(policy, () => 0L)
      val backend = store.client[Future]
      val committed = Promise[Owner]()
      val resume = Promise[Unit]()
      val entered = Promise[RemoteOwnership.View[F]]()
      val released = Promise[Unit]()
      val attempts = new java.util.concurrent.atomic.AtomicInteger()

      final class Repository extends StateRepository[[A] =>> A] {
        def limits = policy
        def admit(command: Command) = await(backend.admit(command))
        def cancel(id: OperationId) = await(backend.cancel(id))
        def resolve(id: OperationId) = await(backend.resolve(id))
        def read(owner: Owner, revision: Option[Long]) = await(backend.read(owner, revision))
        def expiredCandidates(limit: Int) = await(backend.expiredCandidates(limit))
        def commit(id: OperationId): Result = {
          val result = await(backend.commit(id))
          result match {
            case Claimed(owner, _) =>
              attempts.incrementAndGet()
              committed.trySuccess(owner)
              if (holdReplay) throw new IllegalStateException("lost claim reply")
              if (holdReply) Await.result(resume.future, 90.seconds)
            case Released => released.success(())
            case _        => ()
          }
          result
        }
      }

      def worker() = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())
      val control = worker()
      val acquisitions = worker()
      val releases = worker()
      val fire = Promise[() => Unit]()
      val timer = new InMemoryLease.Timer {
        def every(period: Millis)(tick: () => Unit): () => Unit = {
          fire.success(tick)
          () => ()
        }
      }
      val lease = RemoteLease.start(new Repository, RemoteLease.Settings(Millis(5), Millis(5)), timer, control,
        nanoTime = () => 0L)
      try {
        val epoch = await(lease.registration)
        val token = store.reserve(epoch, Qsid.of("device", "page").viewKey).asInstanceOf[Reserved].render
        store.publish(epoch, token, Vector[Byte](1), Millis(5)) shouldBe Published(token.page)
        val queued = Promise[Runnable]()
        val paused = ExecutionContext.fromExecutor(task => queued.success(task))
        val worker = if (phase == "before dispatch") paused else acquisitions
        val cleanup = if (holdCancel || holdReplay) paused else releases
        val pages = store.client[F]
        val edit = Option.when(phase == "after an interrupted edit")(new InterruptedEdit(pages))
        val views = new RemoteOwnership[F](lease, edit.getOrElse(pages), new Repository, new Repository,
          worker, cleanup, RemoteOwnership.Settings(1, 1, Millis(20), Millis(20)))
        val request = views.claim[Unit](token.page, Retention.KeepFor(Millis(5))) { view =>
          entered.success(view)
          effect.never[Unit]
        }
        val cancel = runTask(start(effect.map(request)(_ => ())))
        if (phase == "before dispatch") {
          val abandoned = await(queued.future)
          runTask(cancel)
          // The slot is free but its abandoned task still occupies the worker queue.
          runTask(request) shouldBe Left(Rejection.Capacity)
          abandoned.run()
          committed.isCompleted shouldBe false
          entered.isCompleted shouldBe false
          store.acquire(Claim(epoch, token.page, Retention.Discard)) shouldBe a[Claimed]
        } else {
          val owner = await(committed.future)
          if (setup) await(entered.future).live shouldBe true
          edit.foreach(_.check(await(entered.future)))
          if (holdReplay) {
            await(Future(())(acquisitions))
            await(fire.future)()
            queued.isCompleted shouldBe true
          }
          runTask(cancel)
          if (holdReplay) {
            // The queued replay owns the only permit. It must skip commit
            // and let the waiting cancellation settle the same id.
            await(queued.future).run()
            attempts.get() shouldBe 2
          }
          if (holdCancel) {
            // The late claim wins while its cancellation holds the only
            // cleanup permit. Returning that worker must run release now.
            val stale = await(queued.future)
            resume.success(())
            await(Future(())(acquisitions))
            released.isCompleted shouldBe false
            stale.run()
          }
          await(released.future)
          await(Future(())(releases))
          store.active(owner) shouldBe false
          if (setup) await(entered.future).live shouldBe false

          // The old reply must not be needed to release or allowed to retire a successor.
          val next = store.acquire(Recover(epoch, token.page, Retention.Discard)).asInstanceOf[Claimed]
          resume.trySuccess(())
          await(Future(())(acquisitions))
          entered.isCompleted shouldBe setup
          store.active(next.owner) shouldBe true
        }
        lease.current shouldBe Some(epoch)
      } finally {
        resume.trySuccess(())
        lease.close()
        List(control, acquisitions, releases).foreach(_.shutdownNow())
      }
    }
  }
}
