package spoonbill.server.internal.services

import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.funsuite.AnyFunSuite
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.effect.{Reporter, Stream}

final class HttpConnectionSpec extends AnyFunSuite {
  private given ExecutionContext = ExecutionContext.global
  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)

  test("a close keeps the late route and every release until completion") {
    val owner = new HttpConnection(ExecutionContext.parasitic)
    val late = owner.admit(false, 64).get
    val offered = owner.admit(false, 64).get
    val ended = owner.admit(false, 64).get
    val first = Promise[Unit]()
    val second = Promise[Unit]()
    val calls = new AtomicInteger
    offered.offer(() => { calls.incrementAndGet(); first.future })
    owner.disconnected()
    owner.disconnected()
    assert(!offered.claim())
    assert(owner.admit(false, 64).isEmpty)
    ended.finish(false)
    first.success(())
    assert(!owner.drained.isCompleted)
    late.offer(() => { calls.incrementAndGet(); second.future })
    late.finish(false)
    assert(!late.claim())
    assert(calls.get() == 2)
    assert(!owner.drained.isCompleted)
    second.success(())
    await(owner.drained)
  }

  test("the outstanding request budget counts a pending upload exactly once through response completion") {
    val owner = new HttpConnection(ExecutionContext.parasitic)
    val upload = owner.admit(true, 2).get
    val download = owner.admit(false, 2).get
    assert(owner.admit(false, 2).isEmpty)
    upload.finish(false)
    assert(owner.admit(false, 2).isEmpty)
    upload.uploaded()
    val next = owner.admit(false, 2).get
    assert(owner.admit(false, 2).isEmpty)
    download.finish(false)
    next.finish(false)
    owner.disconnected()
    await(owner.drained)
  }

  test("a synchronous release defect still settles the slot and is reported once") {
    val defects = Seq(new UnsatisfiedLinkError("missing"), new StackOverflowError("deep"), new InterruptedException)
    defects.foreach { defect =>
      val reports = new java.util.concurrent.ConcurrentLinkedQueue[Throwable]
      val owner = new HttpConnection(ExecutionContext.fromExecutor(_.run(), error => { reports.add(error); () }))
      val slot = owner.admit(false, 64).get
      slot.offer(() => throw defect)
      owner.disconnected()
      owner.disconnected()
      await(owner.drained)
      assert(reports.size() == 1)
      assert(reports.peek().isInstanceOf[java.io.IOException] && (reports.peek().getCause eq defect))
    }
  }

  test("a duplicate or retired response cannot claim a different body's slot") {
    val owner = new HttpConnection(ExecutionContext.parasitic)
    val call = owner.admit(false, 1).get
    def source(cancels: AtomicInteger) = new HttpResponseSource[Future, Int](new Stream[Future, Int] {
      def pull(): Future[Option[Int]] = fail("unexpected pull")
      def cancel(): Future[Unit] = { cancels.incrementAndGet(); Future.unit }
    }, Reporter.PrintReporter, Some(call))
    val accepted, refused = new AtomicInteger
    val original = source(accepted)
    def duplicate(): Unit = {
      val other = source(refused)
      val outcome = other.prepareFinal(200)(HttpResponseSource.Delivery.Streamed("duplicate"))
      assert(await(outcome.failed).isInstanceOf[IllegalStateException])
    }
    assert(await(original.prepareFinal(200)(HttpResponseSource.Delivery.Streamed("first"))) == "first")
    duplicate()
    assert(!call.offer(() => fail("duplicate upgrade"), upgrade = true))
    assert(original.claim())
    duplicate()
    original.settled()
    duplicate()
    assert(accepted.get() == 0 && refused.get() == 3)
    owner.drain()
    await(owner.endInput)
    owner.disconnected()
    await(owner.drained)
  }

  test("publisher claim and transport close have exactly one winner") {
    for (_ <- 0 until 500) {
      val owner = new HttpConnection(ExecutionContext.parasitic)
      val slot = owner.admit(false, 64).get
      val calls = new AtomicInteger
      slot.offer(() => { calls.incrementAndGet(); Future.unit })
      val publisher = Future(slot.claim())
      val transport = Future(owner.disconnected())
      await(transport)
      if (await(publisher)) {
        assert(!owner.drained.isCompleted)
        assert(calls.get() == 0)
        slot.settled()
      } else assert(calls.get() == 1)
      assert(!slot.claim())
      await(owner.drained)
    }
  }

  test("a stop preserves a queued answer through a slow predecessor and a running upload") {
    val owner = new HttpConnection(ExecutionContext.parasitic)
    val first = owner.admit(false, 64).get
    val second = owner.admit(true, 64).get
    first.offer(() => fail("transferred"))
    assert(first.claim())
    owner.drain()
    assert(owner.admit(false, 64).isEmpty)
    assert(!owner.endInput.isCompleted)
    second.offer(() => fail("not abandoned"))
    assert(!owner.endInput.isCompleted)
    second.uploaded()
    await(owner.endInput)
    first.settled()
    assert(second.claim())
    second.settled()
    assert(!owner.drained.isCompleted)
    owner.disconnected()
    await(owner.drained)
  }

  test("a pre-admitted upgrade retains input and its release until it settles") {
    val owner = new HttpConnection(ExecutionContext.parasitic)
    val upgrade = owner.admit(false, 64).get
    owner.drain()
    upgrade.offer(() => fail("still available"), upgrade = true)
    upgrade.finish(true)
    assert(!owner.endInput.isCompleted)
    assert(upgrade.claim())
    owner.disconnected()
    assert(!owner.drained.isCompleted)
    upgrade.settled()
    await(owner.drained)
  }
}
