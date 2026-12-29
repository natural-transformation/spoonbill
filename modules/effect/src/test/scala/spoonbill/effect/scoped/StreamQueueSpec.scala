package spoonbill.effect.scoped

import java.util.concurrent.atomic.AtomicBoolean
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.effect.Effect

final class StreamQueueSpec extends AnyFlatSpec with Matchers {
  private given StreamRuntime[Future] = StreamRuntime.future(Effect.futureEffect)
  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)
  private val one = Capacity.from(1).get

  // Keep the producer alive across independent reader scopes.
  private final class Owner {
    private val ready = Promise[Scope[Future]]()
    private val release = Promise[Unit]()
    private val done = Scope.scoped[Future, Unit] { scope =>
      ready.success(scope)
      release.future
    }
    val scope = await(ready.future)
    def queue(): Queue[Future, Int] = await(scope.queue[Int](one))
    def finish(): Future[Unit] = {
      release.trySuccess(())
      done
    }
  }

  "A scoped queue" should "backpressure in order and drain accepted data on normal stop" in {
    val owner = new Owner
    try {
      val q = owner.queue()
      await(q.offer(1)) shouldBe true
      val second = q.offer(2)
      val third = q.offer(3)
      second.isCompleted shouldBe false
      third.isCompleted shouldBe false
      await(q.stream.use(_.pull())) shouldBe Some(1)
      await(second) shouldBe true
      third.isCompleted shouldBe false
      await(q.stream.use(_.pull())) shouldBe Some(2)
      await(third) shouldBe true
      val refused = q.offer(4)
      await(q.stop())
      await(refused) shouldBe false
      await(q.offer(5)) shouldBe false
      await(q.stream.fold(Vector.empty[Int])(_ :+ _)) shouldBe Vector(3)
    } finally await(owner.finish())
  }

  it should "refuse a second attachment without disturbing the current reader" in {
    val owner = new Owner
    try {
      val q = owner.queue()
      val first = q.stream.use(_.pull())
      first.isCompleted shouldBe false
      await(q.stream.use(_.pull()).failed).getClass shouldBe classOf[IllegalStateException]
      await(q.offer(7)) shouldBe true
      await(first) shouldBe Some(7)
      val next = q.stream.use(_.pull())
      await(q.stop())
      await(next) shouldBe None
    } finally await(owner.finish())
  }

  it should "allow a fresh reader after stopping a waiting consumer" in {
    val owner = new Owner
    try {
      val q = owner.queue()
      val active = Promise[Scope[Future]]()
      val first = Scope.scoped[Future, Option[Int]] { scope =>
        active.success(scope)
        scope.use(q.stream)(_.pull())
      }
      first.isCompleted shouldBe false
      await(await(active.future).requestStop())
      await(q.offer(42)) shouldBe true
      await(first.failed) shouldBe a[StreamCanceled]
      await(q.stream.use(_.pull())) shouldBe Some(42)
    } finally await(owner.finish())
  }

  it should "keep an offer if admission closes before the waiter has detached" in {
    val queue = new StreamQueue[Future, Int](Effect.futureEffect, one)
    val open = new AtomicBoolean(true)
    val reader = Stream.Source(queue.input(() => open.get()))
    val first = reader.use(_.pull())
    first.isCompleted shouldBe false
    open.set(false)
    await(queue.offer(42)) shouldBe true
    await(first.failed) shouldBe a[StreamCanceled]
    open.set(true)
    await(reader.use(_.pull())) shouldBe Some(42)
    await(queue.stop())
  }

  it should "cancel pending demand and wake blocked producers when the owner stops" in {
    val owner = new Owner
    try {
      val emptyQueue = owner.queue()
      val full = owner.queue()
      await(full.offer(1)) shouldBe true
      val read = emptyQueue.stream.use(_.pull())
      val blocked = full.offer(2)
      read.isCompleted shouldBe false
      blocked.isCompleted shouldBe false
      await(owner.scope.requestStop())
      await(read.failed) shouldBe a[StreamCanceled]
      await(blocked) shouldBe false
      await(full.offer(3)) shouldBe false
      await(full.stream.use(_.pull()).failed) shouldBe a[StreamCanceled]
    } finally await(owner.finish().failed) shouldBe a[StreamCanceled]
  }
}
