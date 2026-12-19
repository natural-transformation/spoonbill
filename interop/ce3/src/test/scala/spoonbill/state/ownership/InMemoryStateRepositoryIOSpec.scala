package spoonbill.state.ownership

import avocet.Id
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.cats.IO3Effect
import spoonbill.effect.Effect
import spoonbill.state.StateSerializer
import StorageProtocol.*
import StorageProtocol.Command.*
import StorageProtocol.Result.*

class InMemoryStateRepositoryIOSpec extends AnyFlatSpec with Matchers {
  private given Effect[IO]     = new IO3Effect(global)
  private given Effect[Future] = Effect.futureEffect

  "A deferred manager edit" should "check the lease when the effect runs and share receipts with Future clients" in {
    val now    = new AtomicLong()
    val limits = Limits(Millis(10), Millis(5), Millis(20), Millis(30), 2, 2, 2, 8, 2, 16)
    val store  = new InMemoryStateRepository(limits, () => now.get())
    val client = store.client[IO]
    val peer   = store.client[Future]
    def send(command: Command): Result = {
      val id = client.admit(command).unsafeRunSync().toOption.get
      val commit = client.commit(id)
      Await.result(peer.resolve(id), 5.seconds) shouldBe Pending
      val result = commit.unsafeRunSync()
      Await.result(peer.commit(id), 5.seconds) shouldBe result
      result
    }

    val lease = send(Register(InstanceId(new UUID(0, 1)))).asInstanceOf[Registered].lease
    val token = send(Reserve(lease, Qsid.of("io", "page").viewKey)).asInstanceOf[Reserved].render
    send(Publish(token, Vector[Byte](1), Millis(5))) shouldBe Published(token.page)
    val claim = send(Claim(lease, token.page, Retention.Discard)).asInstanceOf[Claimed]
    val manager = store.manager[IO](claim.owner)
    val calls = new AtomicLong()
    given StateSerializer[Byte] = value => {
      calls.incrementAndGet()
      Array(value)
    }
    val write = manager.write(Id.TopLevel, 2.toByte)
    val read  = manager.snapshot
    calls.get() shouldBe 0L
    write.unsafeRunSync()
    calls.get() shouldBe 1L
    Await.result(peer.read(claim.owner, None), 5.seconds) shouldBe
      ReadResult.Snapshot(claim.revision + 1, Map(Id.TopLevel -> Vector[Byte](2)))

    now.set(10)
    intercept[InMemoryStateRepository.Rejected](write.unsafeRunSync()).reason shouldBe Rejection.Lost
    calls.get() shouldBe 1L
    intercept[InMemoryStateRepository.Rejected](read.unsafeRunSync()).reason shouldBe Rejection.Lost
  }
}
