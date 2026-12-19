package spoonbill.state.ownership.jdbc

import avocet.Id
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicLong
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.Qsid
import spoonbill.state.ownership.{InMemoryLease, RemoteLease, RemoteOwnership, StateRepository}
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.state.ownership.StorageProtocol.Command.*
import spoonbill.state.ownership.StorageProtocol.Result.*
import spoonbill.state.ownership.StorageProtocol.Retention.*

final class PostgresRemoteOwnershipSpec extends AnyFlatSpec with Matchers {
  private type View = RemoteOwnership.View[Future]
  private def await[A](future: Future[A]): A = Await.result(future, 15.seconds)
  private def lost(future: Future[?]): Unit =
    intercept[StateRepository.Rejected](await(future)).reason shouldBe Rejection.Lost

  private final class Scope(start: (View => Future[Unit]) => Future[Either[Rejection, Unit]]) {
    private val entered = Promise[View]()
    private val exit = Promise[Unit]()
    private val result = start { view => entered.success(view); exit.future }
    val view = await(entered.future)
    def finish(): Unit = {
      exit.success(())
      await(result) shouldBe Right(())
    }
  }

  private final class Fixture(db: StateDatabase, holdRelease: Boolean, applied: Boolean = true)
      extends InMemoryLease.Timer with AutoCloseable {
    // Keep an admitted edit committable even after the first lease deadline.
    private val limits = Limits(Millis(100), Millis(50), Millis(200), Millis(60), 1, 2, 2, 32, 5, 64)
    private val store = PostgresStateRepository.create(db.source, limits)
    private def open() = PostgresStateRepository.open(StateDatabase.source(db.schema), store)
    val peer = open()
    private val control = open()
    private val acquisitions = open()
    private val releases = open()
    private def worker() = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())
    private val renew = worker()
    val acquire = worker()
    val release = worker()
    private val jdbc = worker()
    private val service = worker()
    private val now = new AtomicLong()
    @volatile private var tick: () => Unit = () => ()

    def every(period: Millis)(task: () => Unit): () => Unit = {
      tick = task
      () => tick = () => ()
    }
    def at(millis: Long): Unit = {
      db.at(millis)
      now.set(millis.millis.toNanos)
    }
    def fire(): Unit = {
      tick()
      await(Future(())(renew))
    }

    val blocked = Promise[OperationId]()
    val resume = new CountDownLatch(1)
    private def pause(id: OperationId): Unit =
      if (blocked.trySuccess(id)) require(resume.await(60, TimeUnit.SECONDS))

    @volatile var holdVerification = false
    @volatile var loseClaimReplies = false
    @volatile var dropped = Vector.empty[OperationId]
    @volatile var replayed = Vector.empty[OperationId]
    private val acquiring = new StateRepository[[A] =>> A] {
      export acquisitions.{admit, cancel, expiredCandidates, limits, resolve}
      def commit(id: OperationId): Result = {
        val answer = acquisitions.commit(id)
        if (loseClaimReplies && answer.isInstanceOf[Claimed]) {
          dropped :+= id
          throw new IllegalStateException("Lost claim reply")
        }
        answer
      }
      def read(owner: Owner, revision: Option[Long]): ReadResult = {
        val answer = acquisitions.read(owner, revision)
        if (holdVerification) pause(OperationId(owner.page.store, owner.acquisition))
        answer
      }
    }
    val released = Promise[Unit]()
    private val retiring = new StateRepository[[A] =>> A] {
      export releases.{admit, cancel, expiredCandidates, limits, read, resolve}
      def commit(id: OperationId): Result = {
        val answer = releases.commit(id)
        if (answer.isInstanceOf[Claimed]) replayed :+= id
        if (answer == Released) released.trySuccess(())
        if (holdRelease) pause(id)
        answer
      }
    }
    private val client = open().client[Future](jdbc, service)
    @volatile var dropEditReplies = false
    val resolving = Promise[OperationId]()
    val answer = Promise[Unit]()
    private val pages = new StateRepository[Future] {
      export client.{admit, expiredCandidates, limits, read, resolve}
      def cancel(id: OperationId): Future[Result] =
        if (!dropEditReplies) client.cancel(id)
        else {
          resolving.trySuccess(id)
          answer.future.flatMap(_ => client.cancel(id))(service)
        }
      def commit(id: OperationId): Future[Result] =
        if (dropEditReplies) client.commit(id).map(_ => throw new java.io.IOException("lost delete reply"))(service)
        else if (holdRelease) client.commit(id)
        else if (applied) client.commit(id).map { answer => pause(id); answer }(service)
        else Future(pause(id))(jdbc).flatMap(_ => client.commit(id))(service)
    }
    val lease = RemoteLease.start(control, RemoteLease.Settings(Millis(20), Millis(5)), this, renew,
      nanoTime = () => now.get())
    lazy val owners = new RemoteOwnership[Future](lease, pages, acquiring, retiring, acquire, release,
      RemoteOwnership.Settings(2, 1, Millis(60), Millis(60)))

    def send(command: Command): Result = peer.commit(peer.admit(command).fold(e => fail(e.toString), identity))
    def fresh(name: String, freshFor: Millis = Millis(50)): PageRef = {
      val epoch = await(lease.registration)
      val token = send(Reserve(epoch, Qsid.of("device", name).viewKey)).asInstanceOf[Reserved].render
      send(Publish(token, Vector[Byte](1), freshFor)) shouldBe Published(token.page)
      token.page
    }
    def claim(name: String): Scope = new Scope(run => owners.claim(fresh(name), Discard)(run))

    def close(): Unit = {
      resume.countDown()
      lease.close()
      val workers = List(renew, acquire, release, jdbc, service)
      workers.foreach(_.shutdown())
      workers.foreach(w => if (!w.awaitTermination(15, TimeUnit.SECONDS)) w.shutdownNow())
    }
  }

  "A committed component delete" should "settle from its receipt before the next component takes a turn" in {
    Using.resource(new StateDatabase()) { db =>
      Using.resource(new Fixture(db, holdRelease = false)) { f =>
        await(f.lease.registration)
        val scope = f.claim("children")
        val manager = scope.view.cell.attachedManager
        val owner = scope.view.cell.owner
        val first = Id("1_2")
        val second = Id("1_3")
        f.send(Write(owner, 1, first, Vector[Byte](2))) shouldBe Changed(2)
        f.send(Write(owner, 2, second, Vector[Byte](3))) shouldBe Changed(3)
        def delete(node: Id): Future[Unit] = {
          val result = Promise[Unit]()
          manager.componentEdits.get.enqueue(manager.deleteComponent(node), deleting = true)(r => result.complete(r.toTry))
          result.future
        }
        f.dropEditReplies = true
        val removing = delete(first)
        val next = delete(second)
        val id = await(f.resolving.future)
        f.peer.resolve(id) shouldBe Changed(4)
        val root = Id.TopLevel -> Vector[Byte](1)
        f.peer.read(owner, None) shouldBe ReadResult.Snapshot(4, Map(root, second -> Vector[Byte](3)))
        val rendering = manager.snapshot
        List(removing, next, rendering).foreach(_.isCompleted shouldBe false)
        f.dropEditReplies = false
        f.resume.countDown()
        f.answer.success(())
        await(removing)
        await(next)
        await(rendering).apply[Byte](first)(using _.headOption) shouldBe None
        f.peer.read(owner, None) shouldBe ReadResult.Snapshot(5, Map(root))
        await(scope.view.release(Discard))
        scope.finish()
      }
    }
  }

  "An unresolved claim" should "replay on the cleanup client ahead of an unsent claim" in {
    Using.resource(new StateDatabase()) { db =>
      Using.resource(new Fixture(db, holdRelease = false)) { f =>
        val epoch = await(f.lease.registration)
        val page = f.fresh("committed")
        val fresh = f.fresh("queued", Millis(90))
        f.loseClaimReplies = true
        val pending = f.owners.claim(page, KeepFor(Millis(50)))(_ => fail("Late verification entered setup"))
        await(Future(())(f.acquire))
        f.loseClaimReplies = false
        f.dropped should have size 2
        val id = f.dropped.head
        f.dropped shouldBe Vector(id, id)
        val original = f.peer.resolve(id).asInstanceOf[Claimed].owner

        // Keep the sole acquisition worker busy through both deadlines.
        // Only the cleanup client can settle the committed operation in time.
        f.acquire.execute(() => require(f.resume.await(60, TimeUnit.SECONDS)))
        val queued = f.owners.claim(fresh, Discard)(_ => fail("Unsent claim entered setup"))
        f.at(20)
        f.fire()
        await(Future(())(f.release))
        f.replayed shouldBe Vector(id)
        pending.isCompleted shouldBe false
        f.peer.read(original, Some(1L)) shouldBe ReadResult.Unchanged(1L)

        f.at(60)
        f.fire()
        await(pending) shouldBe Left(Rejection.Expired)
        await(queued) shouldBe Left(Rejection.Capacity)
        await(f.released.future)
        val next = f.send(Recover(epoch, page, Discard)).asInstanceOf[Claimed].owner
        val retry = f.send(Claim(epoch, fresh, Discard)).asInstanceOf[Claimed].owner
        f.resume.countDown()
        await(Future(())(f.acquire))
        await(Future(())(f.release))
        f.at(100)
        f.lease.current shouldBe Some(epoch)
        f.peer.read(next, Some(2L)) shouldBe ReadResult.Unchanged(2L)
        f.peer.read(retry, Some(1L)) shouldBe ReadResult.Unchanged(1L)
        f.send(Release(next, Discard)) shouldBe Released
        f.send(Release(retry, Discard)) shouldBe Released
      }
    }
  }

  "A verification reply held past its deadline" should "release only the known owner and allow recovery" in {
    Using.resource(new StateDatabase()) { db =>
      Using.resource(new Fixture(db, holdRelease = false)) { f =>
        val epoch = await(f.lease.registration)
        val other = f.claim("other")
        val page = f.fresh("slow")
        val entered = Promise[Unit]()
        f.holdVerification = true
        val request = f.owners.claim(page, KeepFor(Millis(50))) { _ => entered.success(()); Future.unit }
        val original = f.peer.resolve(await(f.blocked.future)).asInstanceOf[Claimed].owner
        f.at(59)
        f.fire()
        request.isCompleted shouldBe false
        f.peer.read(original, Some(1L)) shouldBe ReadResult.Unchanged(1L)

        f.at(60)
        f.fire()
        await(request) shouldBe Left(Rejection.Expired)
        await(f.released.future)
        f.peer.read(original, None) shouldBe ReadResult.Lost
        // Recover through a peer while the acquisition worker still holds the old reply.
        val next = f.send(Recover(epoch, page, Discard)).asInstanceOf[Claimed].owner
        next.acquisition should not be original.acquisition
        f.at(100)
        f.lease.current shouldBe Some(epoch)
        other.view.live shouldBe true
        await(other.view.cell.manager.snapshot)

        f.resume.countDown()
        await(Future(())(f.acquire))
        await(Future(())(f.release))
        entered.isCompleted shouldBe false
        f.peer.read(next, Some(2L)) shouldBe ReadResult.Unchanged(2L)
        f.send(Release(next, Discard)) shouldBe Released
        await(other.view.release(Discard))
        other.finish()
      }
    }
  }

  "A release reply held past its deadline" should "stop the epoch even when PostgreSQL committed" in {
    Using.resource(new StateDatabase()) { db =>
      Using.resource(new Fixture(db, holdRelease = true)) { f =>
        val epoch = await(f.lease.registration)
        val first = f.claim("first")
        val other = f.claim("other")
        val released = first.view.release(Discard)
        f.peer.resolve(await(f.blocked.future)) shouldBe Released
        released.isCompleted shouldBe false
        first.view.live shouldBe false
        f.at(30)
        f.fire()
        f.lease.current shouldBe Some(epoch)
        other.view.live shouldBe true

        f.at(60)
        f.fire()
        lost(f.lease.termination)
        lost(released)
        other.view.live shouldBe false
        lost(other.view.cell.manager.snapshot)
        val owner = other.view.cell.owner
        f.peer.read(owner, Some(1L)) shouldBe ReadResult.Unchanged(1L)
        f.resume.countDown()
        await(Future(())(f.release))
        f.lease.current shouldBe None
        first.finish()
        other.finish()
        // The renewal at 30 reached the store. A renewal at 60 would keep it live at 130.
        f.at(129)
        f.peer.read(owner, Some(1L)) shouldBe ReadResult.Unchanged(1L)
        f.at(130)
        f.peer.read(owner, None) shouldBe ReadResult.Lost
      }
    }
  }

  for (applied <- List(false, true)) {
    "An independent release" should s"allow recovery and renewal during a stalled edit (applied=$applied)" in {
      Using.resource(new StateDatabase()) { db =>
        Using.resource(new Fixture(db, holdRelease = false, applied = applied)) { f =>
          val epoch = await(f.lease.registration)
          val old = f.claim("page")
          val cell = old.view.cell
          val edit = cell.manager.write[Byte](Id.TopLevel, 2)(using value => Array(value))
          val id = await(f.blocked.future)
          f.peer.resolve(id) shouldBe (if (applied) Changed(2L) else Pending)
          await(old.view.release(KeepFor(Millis(50))))
          f.peer.read(cell.owner, None) shouldBe ReadResult.Lost
          val next = new Scope(run => f.owners.recover(cell.owner.page, Discard, RecoveryScope.AllNodes)(run))
          val owner = next.view.cell.owner
          owner.lease shouldBe epoch
          owner.acquisition should not be cell.owner.acquisition
          val revision = if (applied) 3L else 2L
          val bytes = if (applied) Vector[Byte](2) else Vector[Byte](1)
          val stored = ReadResult.Snapshot(revision, Map(Id.TopLevel -> bytes))
          f.peer.read(owner, None) shouldBe stored
          f.at(30)
          f.fire()
          f.at(100)
          next.view.live shouldBe true
          edit.isCompleted shouldBe false
          f.resume.countDown()
          lost(edit)
          f.peer.resolve(id) shouldBe (if (applied) Changed(2L) else Rejected(Rejection.Lost))
          old.finish()
          f.peer.read(owner, None) shouldBe stored
          await(next.view.release(Discard))
          next.finish()
        }
      }
    }
  }
}
