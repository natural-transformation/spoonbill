package spoonbill.effect.scoped

import java.util.concurrent.atomic.AtomicBoolean
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.collection.mutable
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.effect.Effect

final class StreamQueueSpec extends AnyFlatSpec with Matchers {
  private given StreamRuntime[Future] = StreamRuntime.future(Effect.futureEffect)
  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)
  private val one = Capacity.from(1).get

  // Keep the producer alive across independent reader scopes.
  private final class Owner(using StreamRuntime[Future]) {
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
    val queue = new StreamQueue[Future, Int](Effect.futureEffect, one, () => true)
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

  it should "fence offers, attachment, buffered takes, promotion and unfinished drains before cleanup" in {
    val held = mutable.Queue.empty[Runnable]
    val paused = new ExecutionContext {
      def execute(task: Runnable): Unit = held.enqueue(task)
      def reportFailure(error: Throwable): Unit = throw error
    }
    given StreamRuntime[Future] = new StreamEngine(e => throw e, paused)
      .bind(new FutureStreamBackend(Effect.futureEffect))
    val producer = new Owner
    val consumer = new Owner
    val empty = producer.queue()
    val full = producer.queue()
    val draining = producer.queue()
    val pending = await(consumer.scope.open(empty.stream)).pull()
    val reader = await(consumer.scope.open(full.stream))
    val last = await(consumer.scope.open(draining.stream))
    await(full.offer(1)) shouldBe true
    val blocked = full.offer(2)
    await(draining.offer(3)) shouldBe true
    await(draining.stop())
    await(producer.scope.requestStop())
    held.nonEmpty shouldBe true
    await(empty.offer(42)) shouldBe false
    val attach = consumer.scope.open(empty.stream)
    val take = reader.pull()
    val drain = last.pull()
    blocked.isCompleted shouldBe false
    val stopped = producer.finish()
    while (held.nonEmpty) held.dequeue().run()
    await(blocked) shouldBe false
    for (result <- List(pending, attach, take, drain, stopped))
      await(result.failed) shouldBe a[StreamCanceled]
    val done = consumer.finish()
    while (held.nonEmpty) held.dequeue().run()
    await(done)
  }

  it should "reject the offer when a shared stop lands between the reader and owner samples" in {
    var live = true
    var stop = false
    val queue = new StreamQueue[Future, Int](Effect.futureEffect, one, () => live)
    val source = Stream.Source(queue.input { () =>
      val before = live
      if (stop) live = false
      before
    })
    val pending = source.use(_.pull())
    pending.isCompleted shouldBe false
    stop = true
    await(queue.offer(42)) shouldBe false
    await(queue.cancel())
    await(pending.failed) shouldBe a[StreamCanceled]
  }

  it should "reserve the freed slot before a notification reenters the queue" in {
    val owner = new Owner
    try {
      val q = owner.queue()
      await(q.offer(1)) shouldBe true
      val second = q.offer(2)
      val third = second.flatMap(_ => q.offer(3))(ExecutionContext.parasitic)
      await(q.stream.use(_.pull())) shouldBe Some(1)
      await(second) shouldBe true
      third.isCompleted shouldBe false
      await(q.stream.use(_.pull())) shouldBe Some(2)
      await(third) shouldBe true
      await(q.stop())
      await(q.stream.use(_.pull())) shouldBe Some(3)
    } finally await(owner.finish())
  }
}
