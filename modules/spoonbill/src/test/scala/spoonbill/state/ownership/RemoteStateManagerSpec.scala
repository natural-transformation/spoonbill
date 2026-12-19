package spoonbill.state.ownership

import avocet.Id
import java.util.UUID
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicLong
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.effect.Effect
import spoonbill.state.{StateDeserializer, StateSerializer}
import StateRepository.{Rejected as Refusal, UnreadableComponentState}
import StorageProtocol.*
import StorageProtocol.Command.*
import StorageProtocol.Result.*
import StorageProtocol.Retention.*

class RemoteStateManagerSpec extends AnyFlatSpec with Matchers {
  private given StateSerializer[Array[Byte]] = bytes => bytes
  private given StateDeserializer[Array[Byte]] = bytes => Some(bytes)
  private val root = Id.TopLevel
  private val child = Id("1_2")
  private val keep = KeepFor(Millis(5))
  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)
  private def refused(future: Future[?], reason: Rejection): Unit =
    intercept[Refusal](await(future)).reason shouldBe reason

  private final class Temporary extends RuntimeException with StateRepository.CallFailure {
    def retryableBeforeSubmission: Boolean = true
  }

  // Keep the repository's commit and delivery of its reply independently controllable.
  private class Fixture(effect: Effect[Future] = Effect.futureEffect) extends StateRepository[Future] {
    val now = new AtomicLong()
    val limits = Limits(Millis(100), Millis(5), Millis(10), Millis(20), 1, 1, 1, 32, 3, 5)
    val db = new InMemoryStateRepository(limits, () => now.get()).client[Future]
    def send(command: Command): Result = await(db.commit(await(db.admit(command)).toOption.get))
    val lease = send(Register(InstanceId(UUID.randomUUID()))).asInstanceOf[Registered].lease
    val token = send(Reserve(lease, Qsid.of("device", "page").viewKey)).asInstanceOf[Reserved].render
    send(Publish(token, Vector[Byte](1), Millis(5))) shouldBe Published(token.page)
    val claim = send(Claim(lease, token.page, keep)).asInstanceOf[Claimed]
    val cell = new RemoteStateManager[Future](this, claim, maxQueued = 2, supervision = None)(using effect)
    val manager = cell.manager
    val attached = cell.attachedManager
    val admissions = new AtomicLong()
    def admit(command: Command): Future[Either[Rejection, OperationId]] = {
      admissions.incrementAndGet()
      db.admit(command)
    }
    def commit(id: OperationId): Future[Result] = db.commit(id)
    def cancel(id: OperationId): Future[Result] = db.cancel(id)
    def resolve(id: OperationId): Future[Result] = db.resolve(id)
    def read(owner: Owner, cached: Option[Long]): Future[ReadResult] = db.read(owner, cached)
    def expiredCandidates(limit: Int): Future[List[ExpiryCandidate]] = db.expiredCandidates(limit)
    def value(): List[Byte] = await(attached.read[Array[Byte]](root)).get.toList
  }

  private class Delayed extends Fixture {
    val entered = Promise[OperationId]()
    val reply = Promise[Result]()
    val commits = new AtomicLong()
    override def commit(id: OperationId): Future[Result] = {
      commits.incrementAndGet()
      // A failure loses both replies for this operation. Later edits get their own receipts.
      if (entered.trySuccess(id) || id == this.id) reply.future else db.commit(id)
    }
    def id: OperationId = await(entered.future)
  }

  "An owner's handles" should "serialize writes and deletes in one bounded queue and copy both codec buffers" in {
    val f = new Delayed
    val bytes = Array[Byte](2)
    val first = f.manager.write(root, bytes)
    val id = f.id
    bytes(0) = 9
    val second = f.attached.delete(root)
    val third = f.manager.write(root, Array[Byte](3))
    refused(f.attached.delete(root), Rejection.Capacity)
    f.value() shouldBe List(1)
    val before = await(f.manager.snapshot)
    second.isCompleted shouldBe false
    third.isCompleted shouldBe false
    f.reply.success(await(f.db.commit(id)))
    List(first, second, third).foreach(await)
    await(f.db.read(f.claim.owner, Some(4L))) shouldBe ReadResult.Unchanged(4L)
    val read = await(f.attached.read[Array[Byte]](root)).get
    read(0) = 7
    f.value() shouldBe List(3)
    before[Array[Byte]](root).get(0) = 8
    before[Array[Byte]](root).get.toList shouldBe List(1)
  }

  it should "return the confirmed edit while the next serializer is still blocked" in {
    val f = new Delayed
    val first = f.manager.write(root, Array[Byte](2))
    val id = f.id
    val entered = new CountDownLatch(1)
    val resume = new CountDownLatch(1)
    val worker = Executors.newSingleThreadExecutor()
    val second = f.attached.write(root, "slow")(using _ => {
      entered.countDown()
      if (!resume.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Serializer stalled")
      Array[Byte](3)
    })
    try {
      val delivery = Future(f.reply.success(await(f.db.commit(id))))(ExecutionContext.fromExecutor(worker))
      entered.await(5, TimeUnit.SECONDS) shouldBe true
      await(first)
      await(delivery)
      f.value() shouldBe List(2)
      resume.countDown()
      await(second)
      f.value() shouldBe List(3)
    } finally {
      resume.countDown()
      worker.shutdownNow()
    }
  }

  it should "keep missing and unreadable bytes distinct across bootstrap, attached and historical reads" in {
    val f = new Fixture
    val absent: StateDeserializer[String] = _ => None
    await(f.manager.read[String](root)(using absent)) shouldBe None
    intercept[UnreadableComponentState](await(f.attached.read[String](root)(using absent)))
    await(f.attached.read[String](child)(using absent)) shouldBe None
    val input = Array[Byte](2)
    await(f.manager.write(child, input))
    input(0) = 9
    val snapshot = await(f.manager.snapshot)
    intercept[UnreadableComponentState](await(f.manager.read[String](child)(using absent)))
    await(f.manager.delete(child))
    intercept[UnreadableComponentState](snapshot[String](child)(using absent))
    await(f.manager.delete(root))
    await(f.manager.read[Array[Byte]](root)) shouldBe None
    intercept[UnreadableComponentState](await(f.attached.snapshot)[Array[Byte]](root))
    f.cell.retire()
    snapshot[Array[Byte]](child).get.toList shouldBe List(2)
  }

  it should "keep a delayed cache hit from replacing an acknowledged revision" in {
    val held = Promise[ReadResult]()
    val hints = collection.mutable.ArrayBuffer.empty[Option[Long]]
    val f = new Fixture {
      override def read(owner: Owner, cached: Option[Long]): Future[ReadResult] = {
        hints += cached
        if (hints.size == 2) held.future else db.read(owner, cached)
      }
    }
    f.value() shouldBe List(1)
    val old = f.manager.snapshot
    await(f.attached.write(root, Array[Byte](2)))
    held.success(ReadResult.Unchanged(1))
    await(old)[Array[Byte]](root).get.toList shouldBe List(1)
    f.value() shouldBe List(2)
    hints.toList shouldBe List(None, Some(1L), Some(1L), Some(2L))
  }

  it should "reject a mismatched cache hit or a revision older than the last confirmed edit" in {
    val answers = collection.mutable.Queue.empty[ReadResult]
    val f = new Fixture {
      override def read(owner: Owner, cached: Option[Long]): Future[ReadResult] =
        if (answers.isEmpty) db.read(owner, cached) else Future.successful(answers.dequeue())
    }
    answers.enqueue(ReadResult.Unchanged(1))
    intercept[IllegalStateException](await(f.manager.snapshot))
    await(f.attached.write(root, Array[Byte](2)))
    answers.enqueue(ReadResult.Unchanged(1))
    intercept[IllegalStateException](await(f.manager.snapshot))
    answers.enqueue(ReadResult.Snapshot(1, Map(root -> Vector[Byte](1))))
    intercept[IllegalStateException](await(f.manager.snapshot))
    f.value() shouldBe List(2)
  }

  it should "leave the cell usable after a failed codec, admission or definitive rejection" in {
    val broken = new IllegalArgumentException("codec")
    val f = new Fixture {
      private var first = true
      override def admit(command: Command): Future[Either[Rejection, OperationId]] =
        if (first) {
          first = false
          db.admit(command)
          throw broken
        } else db.admit(command)
    }
    await(f.manager.write(root, "bad")(using _ => throw broken).failed) should be theSameInstanceAs broken
    refused(f.manager.write(root, Array.fill[Byte](6)(1)), Rejection.Capacity)
    await(f.manager.delete(root).failed) should be theSameInstanceAs broken
    refused(f.attached.write(child, Array.fill[Byte](5)(1)), Rejection.Capacity)
    f.cell.uncertain shouldBe None
    f.value() shouldBe List(1)
    await(f.manager.write(root, Array[Byte](2)))
    f.value() shouldBe List(2)
  }

  it should "report stale edits without retrying them over a peer's revision" in {
    val f = new Delayed
    val write = f.manager.write(root, Array[Byte](2))
    val id = f.id
    f.send(Write(f.claim.owner, 1L, root, Vector[Byte](3))) shouldBe Changed(2)
    f.reply.success(await(f.db.commit(id)))
    refused(write, Rejection.Stale)
    f.commits.get() shouldBe 1L
    f.cell.uncertain shouldBe None
    f.value() shouldBe List(3)
  }

  "A transient failure" should "repeat admission with the same bytes and submit only the received id" in {
    val ids = collection.mutable.ArrayBuffer.empty[OperationId]
    val commands = collection.mutable.ArrayBuffer.empty[Command]
    var encodings = 0
    val f = new Fixture {
      override def admit(command: Command): Future[Either[Rejection, OperationId]] = {
        commands += command
        val answer = await(db.admit(command))
        ids += answer.toOption.get
        if (ids.size == 1) throw new Temporary
        Future.successful(answer)
      }
    }
    await(f.manager.write(root, "edit")(using _ => {
      encodings += 1
      Array[Byte](2)
    }))
    encodings shouldBe 1
    commands should have size 2
    commands.last shouldBe commands.head
    await(f.db.resolve(ids.head)) shouldBe Pending
    await(f.db.resolve(ids.last)) shouldBe Changed(2)
    f.now.set(f.limits.commitWithin.value)
    await(f.db.resolve(ids.head)) shouldBe Rejected(Rejection.Expired)
    await(f.db.commit(ids.last)) shouldBe Changed(2)
    f.value() shouldBe List(2)
  }

  it should "refresh a failed read without repeating its decoder" in {
    var reads = 0
    var decoded = 0
    val f = new Fixture {
      override def read(owner: Owner, cached: Option[Long]): Future[ReadResult] = {
        reads += 1
        if (reads == 1) Future.failed(new Temporary) else db.read(owner, cached)
      }
    }
    val failure = new Temporary
    val reading = f.manager.read[Byte](root)(using _ => {
      decoded += 1
      throw failure
    })
    await(reading.failed) should be theSameInstanceAs failure
    reads shouldBe 2
    decoded shouldBe 1
  }

  for (onRead <- List(true, false); retired <- List(true, false)) {
    val stage = if (onRead) "read" else "admission"
    it should s"bound $stage retries and recheck the owner (retired=$retired)" in {
      var attempts = 0
      val failure = new Temporary
      val f = new Fixture {
        private def failed[A]: Future[A] = {
          attempts += 1
          if (retired) cell.retire()
          Future.failed(failure)
        }
        override def read(owner: Owner, cached: Option[Long]): Future[ReadResult] =
          if (onRead) failed else db.read(owner, cached)
        override def admit(command: Command): Future[Either[Rejection, OperationId]] = failed
      }
      val write = f.manager.delete(root)
      if (retired) refused(write, Rejection.Lost) else await(write.failed) should be theSameInstanceAs failure
      attempts shouldBe (if (retired) 1 else 2)
      f.cell.uncertain shouldBe None
    }
  }

  for (stage <- List("failed read", "successful read", "failed admission")) {
    "An early finalizer" should s"prevent more work when a $stage returns to a cancelled turn" in {
      // Force the continuation to run even when a native runtime might discard it.
      val release = Promise[() => Future[Unit]]()
      val early = new Effect[Future] {
        export Effect.futureEffect.{blocking, delay, fail, flatMap, fork, fromTry, map, never, promise, promiseF, pure,
          recover, recoverF, run, runAsync, sequence, start, toFuture, uncancelable, unit}
        override def guarantee[A](task: Future[A])(finalizer: => Future[Unit]): Future[A] = {
          release.success(() => finalizer)
          task
        }
      }
      val heldRead = Promise[ReadResult]()
      val admission = Promise[Either[Rejection, OperationId]]()
      var attempts = 0
      var encodings = 0
      val onAdmit = stage == "failed admission"
      val f = new Fixture(early) {
        override def read(owner: Owner, cached: Option[Long]): Future[ReadResult] =
          if (onAdmit) db.read(owner, cached)
          else { attempts += 1; heldRead.future }
        override def admit(command: Command): Future[Either[Rejection, OperationId]] = {
          attempts += 1
          admission.future
        }
      }
      val edit = f.manager.write(root, "slow")(using _ => { encodings += 1; Array[Byte](2) })
      val finish = await(release.future)
      await(finish())
      if (onAdmit) admission.failure(new Temporary)
      else if (stage == "failed read") heldRead.failure(new Temporary)
      else heldRead.success(await(f.db.read(f.claim.owner, None)))
      refused(edit, Rejection.Cancelled)
      attempts shouldBe 1
      encodings shouldBe (if (onAdmit) 1 else 0)
      f.cell.uncertain shouldBe None
    }
  }

  "An ambiguous commit" should "keep both failures when a lost reply is followed by a connection failure" in {
    val lost = new java.io.IOException("reply lost")
    val unavailable = new java.io.IOException("pool unavailable")
    val f = new Fixture {
      private var first = true
      override def commit(id: OperationId): Future[Result] =
        if (first) {
          first = false
          await(db.commit(id)) shouldBe Changed(2)
          Future.failed(lost)
        } else Future.failed(unavailable)
    }
    val error = intercept[RemoteStateManager.Uncertain](await(f.manager.write(root, Array[Byte](2))))
    error.getCause should be theSameInstanceAs unavailable
    error.getSuppressed.toList shouldBe List(lost)
    unavailable.getSuppressed shouldBe empty
    await(f.cell.reconcile(error.operation)) shouldBe Changed(2)
    f.value() shouldBe List(2)
  }

  it should "recover a lost reply using the same id without encoding or admitting again" in {
    val attempts = collection.mutable.ArrayBuffer.empty[OperationId]
    var encodings = 0
    val f = new Fixture {
      override def commit(id: OperationId): Future[Result] = {
        attempts += id
        if (attempts.size == 1) {
          await(db.commit(id))
          Future.failed(new IllegalStateException("lost reply"))
        } else db.commit(id)
      }
    }
    await(f.manager.write(root, "edit")(using _ => {
      encodings += 1
      Array[Byte](2)
    }))
    encodings shouldBe 1
    f.admissions.get() shouldBe 1L
    attempts should have size 2
    attempts.last shouldBe attempts.head
    f.cell.uncertain shouldBe None
    f.value() shouldBe List(2)
    await(f.db.read(f.claim.owner, Some(2))) shouldBe ReadResult.Unchanged(2)
  }

  it should "fence queued edits and in-flight reads until the original id is settled" in {
    val delayedRead = Promise[ReadResult]()
    val f = new Delayed {
      private var delay = true
      override def read(owner: Owner, cached: Option[Long]): Future[ReadResult] =
        if (cached.nonEmpty && delay) {
          delay = false
          delayedRead.future
        } else db.read(owner, cached)
    }
    val edit = f.manager.write(root, Array[Byte](2))
    val id = f.id
    val reading = f.manager.snapshot
    reading.isCompleted shouldBe false
    val queued = f.attached.delete(root)
    val cause = new IllegalStateException("lost reply")
    await(f.db.commit(id)) shouldBe Changed(2)
    f.reply.failure(cause)
    val failure = intercept[RemoteStateManager.Uncertain](await(edit))
    f.commits.get() shouldBe 2L
    failure.operation shouldBe id
    failure.getCause should be theSameInstanceAs cause
    failure.getSuppressed shouldBe empty
    delayedRead.success(ReadResult.Unchanged(1))
    val attempts =
      List(reading, queued, f.attached.snapshot, f.manager.read[Array[Byte]](root), f.manager.delete(child))
    attempts.foreach { op =>
      intercept[RemoteStateManager.Uncertain](await(op)).operation shouldBe id
    }
    val unrelated = await(f.db.admit(Release(f.claim.owner, Discard))).toOption.get
    refused(f.cell.reconcile(unrelated), Rejection.Stale)
    await(f.db.resolve(unrelated)) shouldBe Pending
    f.cell.uncertain shouldBe Some(id)
    await(f.cell.reconcile(id)) shouldBe Changed(2)
    refused(f.cell.reconcile(id), Rejection.Stale)
    f.value() shouldBe List(2)
    await(f.db.read(f.claim.owner, Some(2))) shouldBe ReadResult.Unchanged(2)
  }

  it should "reject a snapshot older than a reconciled edit" in {
    var stale = false
    val f = new Delayed {
      override def read(owner: Owner, cached: Option[Long]): Future[ReadResult] =
        if (stale) Future.successful(ReadResult.Snapshot(1, Map(root -> Vector[Byte](1))))
        else db.read(owner, cached)
    }
    val write = f.manager.write(root, Array[Byte](2))
    val id = f.id
    await(f.db.commit(id)) shouldBe Changed(2)
    f.reply.failure(new IllegalStateException("lost reply"))
    intercept[RemoteStateManager.Uncertain](await(write))
    await(f.cell.reconcile(id)) shouldBe Changed(2)
    stale = true
    intercept[IllegalStateException](await(f.attached.snapshot))
  }

  it should "keep an edit uncertain without retrying a commit answer for the wrong revision" in {
    val f = new Delayed
    val write = f.manager.write(root, Array[Byte](2))
    val id = f.id
    f.reply.success(Changed(9))
    intercept[RemoteStateManager.Uncertain](await(write)).operation shouldBe id
    f.commits.get() shouldBe 1L
    f.cell.uncertain shouldBe Some(id)
  }

  it should "ignore an old reconciliation reply while another edit is uncertain" in {
    val delayed = Promise[Result]()
    val f = new Fixture {
      private var first = true
      override def commit(id: OperationId): Future[Result] = Future.failed(new IllegalStateException("no reply"))
      override def cancel(id: OperationId): Future[Result] =
        if (first) {
          first = false
          delayed.future
        } else db.cancel(id)
    }
    def lose(): OperationId = intercept[RemoteStateManager.Uncertain](await(f.manager.delete(child))).operation
    val earlier = lose()
    val pending = f.cell.reconcile(earlier)
    val cancelled = Rejected(Rejection.Cancelled)
    await(f.cell.reconcile(earlier)) shouldBe cancelled
    val later = lose()
    delayed.success(cancelled)
    refused(pending, Rejection.Stale)
    f.cell.uncertain shouldBe Some(later)
    await(f.cell.reconcile(later)) shouldBe cancelled
  }

  it should "keep a lost commit reply uncertain even when the error is a rejected execution" in {
    val failure = new java.util.concurrent.RejectedExecutionException("reply rejected")
    val f = new Fixture {
      override def commit(id: OperationId): Future[Result] = {
        await(db.commit(id)) shouldBe Changed(2)
        Future.failed(failure)
      }
    }
    val lost = intercept[RemoteStateManager.Uncertain](await(f.manager.delete(root)))
    lost.getCause shouldBe failure
    await(f.cell.reconcile(lost.operation)) shouldBe Changed(2)
  }

  it should "remember a synchronously thrown commit and reject a malformed settlement" in {
    val failure = new IllegalArgumentException("commit")
    val f = new Fixture {
      override def commit(id: OperationId): Future[Result] = throw failure
      override def cancel(id: OperationId): Future[Result] = Future.successful(Changed(8))
    }
    val lost = intercept[RemoteStateManager.Uncertain](await(f.manager.delete(root)))
    lost.getCause should be theSameInstanceAs failure
    val id = lost.operation
    await(f.db.resolve(id)) shouldBe Pending
    intercept[RemoteStateManager.Uncertain](await(f.cell.reconcile(id)))
    f.cell.uncertain shouldBe Some(id)
    intercept[RemoteStateManager.Uncertain](await(f.attached.snapshot))
  }

  it should "keep retirement final even when reconciliation later confirms the edit" in {
    val held = Promise[Result]()
    val f = new Delayed {
      override def cancel(id: OperationId): Future[Result] = held.future
    }
    val write = f.manager.write(root, Array[Byte](2))
    val id = f.id
    val changed = await(f.db.commit(id))
    f.reply.failure(new IllegalStateException("lost"))
    intercept[RemoteStateManager.Uncertain](await(write))
    val late = f.cell.reconcile(id)
    f.cell.retire()
    f.send(Release(f.claim.owner, keep)) shouldBe Released
    held.success(changed)
    refused(late, Rejection.Lost)
    refused(f.manager.snapshot, Rejection.Lost)
  }

  it should "retire permanently when the receipt is forgotten even if the lease is still live" in {
    val f = new Delayed
    val write = f.manager.delete(root)
    val id = f.id
    f.reply.failure(new IllegalStateException("lost"))
    intercept[RemoteStateManager.Uncertain](await(write))
    f.now.set(30)
    await(f.cell.reconcile(id)) shouldBe Unknown
    refused(f.manager.snapshot, Rejection.Lost)
    refused(f.cell.reconcile(id), Rejection.Lost)
    f.send(Release(f.claim.owner, Discard)) shouldBe Released
  }

  for (duringCommit <- List(false, true)) {
    val operation = if (duringCommit) "commit" else "read"
    "Ownership loss" should s"stop both handles from consulting the store after a lost $operation" in {
      var reads = 0
      val f = new Fixture {
        override def read(owner: Owner, cached: Option[Long]): Future[ReadResult] = {
          reads += 1
          db.read(owner, cached)
        }
        override def commit(id: OperationId): Future[Result] = {
          send(Release(claim.owner, Discard))
          db.commit(id)
        }
      }
      if (!duringCommit) f.send(Release(f.claim.owner, Discard)) shouldBe Released
      refused(if (duringCommit) f.manager.delete(root) else f.manager.snapshot, Rejection.Lost)
      refused(f.attached.snapshot, Rejection.Lost)
      reads shouldBe 1
    }
  }

  "Retirement" should "prevent admission when the serializer returns after retirement" in {
    val f = new Fixture
    val write = f.manager.write(root, "edit")(using _ => {
      f.cell.retire()
      Array[Byte](2)
    })
    refused(write, Rejection.Lost)
    f.admissions.get() shouldBe 0L
  }

  it should "withhold a value decoded after retirement" in {
    val f = new Fixture
    val read = f.attached.read[Byte](root)(using bytes => {
      f.cell.retire()
      bytes.headOption
    })
    refused(read, Rejection.Lost)
  }

  it should "prevent a retry when the first commit fails after retirement" in {
    val f = new Delayed
    val write = f.manager.delete(root)
    val id = f.id
    f.cell.retire()
    f.reply.failure(new IllegalStateException("lost reply"))
    refused(write, Rejection.Lost)
    f.commits.get() shouldBe 1L
    await(f.db.resolve(id)) shouldBe Pending
  }

  it should "prevent submission when the admission reply arrives late" in {
    val admission = Promise[Either[Rejection, OperationId]]()
    val issued = Promise[OperationId]()
    val f = new Fixture {
      override def admit(command: Command): Future[Either[Rejection, OperationId]] = {
        issued.success(await(db.admit(command)).toOption.get)
        admission.future
      }
    }
    val write = f.attached.delete(root)
    val id = await(issued.future)
    f.cell.retire()
    admission.success(Right(id))
    refused(write, Rejection.Lost)
    await(f.db.resolve(id)) shouldBe Pending
    f.cell.uncertain shouldBe None
  }

  for (applied <- List(false, true)) {
    "Retirement" should s"allow release and recovery without waiting for a write (applied=$applied)" in {
      val f = new Delayed
      val write = f.manager.write(root, Array[Byte](2))
      val id = f.id
      val queued = f.attached.delete(root)
      if (applied) await(f.db.commit(id)) shouldBe Changed(2)
      f.cell.retire()
      refused(queued, Rejection.Lost)
      f.send(Release(f.claim.owner, keep)) shouldBe Released
      val next = f.send(Recover(f.lease, f.claim.owner.page, Discard)).asInstanceOf[Claimed]
      val result = await(f.db.commit(id))
      result shouldBe (if (applied) Changed(2) else Rejected(Rejection.Lost))
      f.reply.success(result)
      refused(write, Rejection.Lost)
      refused(f.manager.snapshot, Rejection.Lost)
      refused(f.attached.delete(root), Rejection.Lost)
      val state = if (applied) Vector[Byte](2) else Vector[Byte](1)
      await(f.db.read(next.owner, None)) shouldBe ReadResult.Snapshot(next.revision, Map(root -> state))
    }
  }

  "A first read" should "return its original bytes when a write overtakes the reply" in {
    val held = Promise[ReadResult]()
    val hints = collection.mutable.ArrayBuffer.empty[Option[Long]]
    val f = new Fixture {
      override def read(owner: Owner, cached: Option[Long]): Future[ReadResult] = {
        hints += cached
        if (hints.size == 1) held.future else db.read(owner, cached)
      }
    }
    val reading = f.manager.read[Array[Byte]](root)
    val original = await(f.db.read(f.claim.owner, None))
    await(f.attached.write(root, Array[Byte](2)))
    held.success(original)
    await(reading).get.toList shouldBe List(1)
    f.value() shouldBe List(2)
    hints.toList shouldBe List(None, None, Some(2L))
  }

  "An invalid admission" should "never submit an operation from another store" in {
    val submitted = Promise[OperationId]()
    val f = new Fixture {
      override def admit(command: Command): Future[Either[Rejection, OperationId]] =
        Future.successful(Right(OperationId(StoreId(new UUID(0L, 0L)), 1L)))
      override def commit(id: OperationId): Future[Result] = {
        submitted.success(id)
        Future.successful(Pending)
      }
    }
    intercept[IllegalArgumentException](await(f.manager.delete(root)))
    submitted.isCompleted shouldBe false
    f.cell.uncertain shouldBe None
    f.value() shouldBe List(1)
  }

  "An explicit Pending reply" should "require reconciliation without sending a second commit" in {
    val f = new Delayed
    val write = f.manager.delete(root)
    val id = f.id
    f.reply.success(Pending)
    intercept[RemoteStateManager.Uncertain](await(write)).operation shouldBe id
    f.commits.get() shouldBe 1L
    await(f.cell.reconcile(id)) shouldBe Rejected(Rejection.Cancelled)
    f.value() shouldBe List(1)
  }
}
