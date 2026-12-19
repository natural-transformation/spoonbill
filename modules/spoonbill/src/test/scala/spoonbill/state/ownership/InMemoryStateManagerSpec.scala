package spoonbill.state.ownership

import avocet.Id
import java.util.UUID
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicLong
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.effect.Effect
import spoonbill.state.{StateDeserializer, StateSerializer}
import StorageProtocol.*
import StorageProtocol.Command.*
import StorageProtocol.Result.*
import StorageProtocol.Retention.*

class InMemoryStateManagerSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future] = Effect.futureEffect
  // Deliberately retain or return the codec's buffer to exercise both copy boundaries.
  private given StateSerializer[Array[Byte]]   = bytes => bytes
  private given StateDeserializer[Array[Byte]] = bytes => Some(bytes)

  private val limits = Limits(
    leaseFor = Millis(10), renderFor = Millis(4), commitWithin = Millis(5), retryFor = Millis(15),
    instances = 2, unclaimed = 4, views = 4, operations = 32, nodesPerPage = 2, bytesPerPage = 4
  )
  private val root  = Id.TopLevel
  private val child = Id("1_2")
  private val keep  = KeepFor(Millis(5))
  private def await[A](f: Future[A]): A = Await.result(f, 5.seconds)

  private def refused(f: Future[?], reason: Rejection): Unit =
    intercept[InMemoryStateRepository.Rejected](await(f)).reason shouldBe reason

  private final class Fixture(policy: Limits = limits) {
    val now    = new AtomicLong()
    val store  = new InMemoryStateRepository(policy, () => now.get())
    val client = store.client[Future]
    def send(command: Command): Result = {
      val ticket = await(client.admit(command)).fold(reason => fail(s"Admission failed: $reason"), identity)
      await(client.commit(ticket))
    }
    def register(): Lease = send(Register(InstanceId(new UUID(0, 1)))).asInstanceOf[Registered].lease
    def publish(name: String): PageRef = {
      val render = send(Reserve(lease, Qsid.of("device", name).viewKey)).asInstanceOf[Reserved].render
      send(Publish(render, Vector[Byte](1), Millis(4))) shouldBe Published(render.page)
      render.page
    }

    val lease = register()
    val page  = publish("page")
    val claim = send(Claim(lease, page, keep)).asInstanceOf[Claimed]
    val manager = store.manager[Future](claim.owner)
  }

  "An owned manager" should "share committed edits across handles and keep snapshots and codec buffers isolated" in {
    val f      = new Fixture
    val second = f.store.manager[Future](f.claim.owner)
    val input  = Array[Byte](2, 3)
    await(f.manager.write(child, input))
    input(0) = 9
    val output = await(second.read[Array[Byte]](child)).get
    output(1) = 8
    val snap = await(second.snapshot)
    snap[Array[Byte]](child).get(0) = 7
    await(f.manager.read[Array[Byte]](child)).get.toList shouldBe List(2, 3)
    await(second.delete(child))
    await(f.manager.read[Array[Byte]](child)) shouldBe None
    f.send(Release(f.claim.owner, Discard)) shouldBe Released
    snap[Array[Byte]](child).get.toList shouldBe List(2, 3)
    refused(second.snapshot, Rejection.Lost)
  }

  it should "reject invalid retention before changing the crash policy" in {
    val f = new Fixture
    for (invalid <- List(null, KeepFor(null)))
      intercept[IllegalArgumentException](f.store.confirmReconstruction(f.claim.owner, invalid))
    f.store.stop(f.lease)
    f.send(Recover(f.register(), f.page, Discard)) shouldBe a[Claimed]
  }

  it should "leave the original revision intact after a codec failure or a capacity refusal" in {
    val f = new Fixture
    val broken = new IllegalArgumentException("codec failed")
    val write = f.manager.write(root, "bad")(using (_: String) => throw broken)
    await(write.failed) should be theSameInstanceAs broken
    val read = f.manager.read[String](root)(using (_: Array[Byte]) => throw broken)
    await(read.failed) should be theSameInstanceAs broken
    await(f.manager.read[String](root)(using (_: Array[Byte]) => None)) shouldBe None
    refused(f.manager.write(root, Array.fill[Byte](5)(1)), Rejection.Capacity)
    refused(f.manager.write(child, Array.fill[Byte](4)(1)), Rejection.Capacity)
    await(f.client.read(f.claim.owner, Some(f.claim.revision))) shouldBe ReadResult.Unchanged(f.claim.revision)
    await(f.manager.write(child, Array[Byte](2)))
    refused(f.manager.write(Id("1_3"), Array[Byte](3)), Rejection.Capacity)
    await(f.manager.read[Array[Byte]](root)).get.toList shouldBe List(1)
  }

  it should "distinguish an unreadable child from a missing child on reads and historical snapshots" in {
    val f = new Fixture
    val unreadable: StateDeserializer[String] = _ => None
    val broken = new IllegalArgumentException("codec failed")
    val throwing: StateDeserializer[String] = _ => throw broken
    val before = await(f.manager.snapshot)
    await(f.manager.read[String](child)(using unreadable)) shouldBe None
    await(f.manager.write(child, Array[Byte](2)))
    val stored = await(f.manager.snapshot)
    before[String](child)(using unreadable) shouldBe None
    stored[String](root)(using unreadable) shouldBe None
    await(f.manager.read[String](child)(using throwing).failed) should be theSameInstanceAs broken
    intercept[IllegalArgumentException](stored[String](child)(using throwing)) should be theSameInstanceAs broken
    intercept[InMemoryStateRepository.UnreadableComponentState](await(f.manager.read[String](child)(using unreadable)))
    await(f.manager.read[Array[Byte]](child)).get.toList shouldBe List(2)
    await(f.manager.delete(child))
    await(f.manager.read[String](child)(using unreadable)) shouldBe None
    intercept[InMemoryStateRepository.UnreadableComponentState](stored[String](child)(using unreadable))
    stored[Array[Byte]](child).get.toList shouldBe List(2)
  }

  it should "require the live root without requiring a stored value for every child" in {
    val f = new Fixture
    val live = f.store.manager[Future](f.claim.owner, requireRoot = true)
    val before = await(live.snapshot)
    await(live.read[Array[Byte]](child)) shouldBe None
    before[Array[Byte]](child) shouldBe None
    await(f.manager.delete(root))
    await(f.manager.read[Array[Byte]](root)) shouldBe None
    intercept[InMemoryStateRepository.UnreadableComponentState](await(live.read[Array[Byte]](root)))
    intercept[InMemoryStateRepository.UnreadableComponentState](await(live.snapshot)[Array[Byte]](root))
    before[Array[Byte]](root).get.toList shouldBe List(1)
  }

  it should "advance the same revision as a repository client and reject a stale queued edit" in {
    val f = new Fixture
    val queued = Write(f.claim.owner, f.claim.revision, root, Vector[Byte](9))
    val ticket = await(f.client.admit(queued)).toOption.get
    await(f.manager.write(root, Array[Byte](2)))
    await(f.client.commit(ticket)) shouldBe Rejected(Rejection.Stale)
    val revision = f.claim.revision + 1
    await(f.client.read(f.claim.owner, Some(revision))) shouldBe ReadResult.Unchanged(revision)
    f.send(Write(f.claim.owner, revision, root, Vector[Byte](3))) shouldBe Changed(revision + 1)
    await(f.manager.read[Array[Byte]](root)).get.toList shouldBe List(3)
  }

  it should "invalidate every entry point at lease expiry before sweeping or registering again" in {
    val f = new Fixture
    f.now.set(10)
    refused(f.manager.read[Array[Byte]](root), Rejection.Lost)
    refused(f.manager.snapshot, Rejection.Lost)
    refused(f.manager.write(root, Array[Byte](2)), Rejection.Lost)
    refused(f.manager.delete(root), Rejection.Lost)
    await(f.store.sweep[Future](1)) shouldBe 1
    val next = f.send(Recover(f.register(), f.page, Discard)).asInstanceOf[Claimed]
    await(f.store.manager[Future](next.owner).read[Array[Byte]](root)).get.toList shouldBe List(1)
    refused(f.manager.write(root, Array[Byte](3)), Rejection.Lost)
  }

  it should "allow release and recovery while a serializer is stalled and reject the late write" in {
    val f       = new Fixture
    val started = new CountDownLatch(1)
    val finish  = new CountDownLatch(1)
    val pool    = Executors.newSingleThreadExecutor()
    val encode: StateSerializer[String] = _ => {
      started.countDown()
      if (!finish.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("release stalled")
      Array[Byte](9)
    }
    try {
      val write = Future(await(f.manager.write(root, "edit")(using encode)))(ExecutionContext.fromExecutor(pool))
      started.await(5, TimeUnit.SECONDS) shouldBe true
      f.send(Release(f.claim.owner, keep)) shouldBe Released
      val next = f.send(Recover(f.lease, f.page, Discard)).asInstanceOf[Claimed]
      finish.countDown()
      refused(write, Rejection.Lost)
      await(f.store.manager[Future](next.owner).read[Array[Byte]](root)).get.toList shouldBe List(1)
    } finally {
      finish.countDown()
      pool.shutdownNow()
      pool.awaitTermination(5, TimeUnit.SECONDS) shouldBe true
    }
  }

  "Local expiry" should "reclaim bounded batches without new renders or free operation slots" in {
    val f = new Fixture(limits.copy(operations = 8))
    f.publish("second")
    f.publish("third")
    await(f.client.admit(Renew(f.lease))) shouldBe Left(Rejection.Capacity)
    f.now.set(4)
    await(f.store.sweep[Future](1)) shouldBe 1
    await(f.client.expiredCandidates(10)).size shouldBe 1
    await(f.store.sweep[Future](10)) shouldBe 1
    await(f.store.sweep[Future](1)) shouldBe 0
    await(f.manager.read[Array[Byte]](root)).get.toList shouldBe List(1)
    f.now.set(10)
    await(f.store.sweep[Future](1)) shouldBe 1
    f.now.set(15)
    await(f.store.sweep[Future](1)) shouldBe 1
    await(f.client.expiredCandidates(1)) shouldBe empty
  }

  it should "fail a backwards clock sample without letting the old lease become live again" in {
    val f = new Fixture
    f.now.set(10)
    intercept[IllegalArgumentException](await(f.store.sweep[Future](0)))
    f.now.set(9)
    intercept[IllegalArgumentException](await(f.manager.snapshot))
    f.now.set(10)
    refused(f.manager.snapshot, Rejection.Lost)
  }
}
