package spoonbill.effect.scoped

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import spoonbill.effect.Effect

final class DeliverySpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext = ExecutionContext.parasitic
  private def await[A](a: Future[A]): A = Await.result(a, 5.seconds)
  private val session = Resource[Future, Unit](_.acquire(Future.unit)(_ => Future.unit), _ => Future.unit, _ => Future.unit)
  private val one = Stream.Values[Future, Int](Vector(1))

  "A late failure" should "be reported by its operation without a second report from the caller" in {
    for (use <- List(false, true); wrapped <- List(false, true)) {
      val reports = new ConcurrentLinkedQueue[Throwable]()
      given StreamRuntime[Future] = StreamRuntime.future(Effect.futureEffect, e => { reports.add(e); () })
      val entered = Promise[Unit]()
      val gate = Promise[Int]()
      val owner = Promise[Scope[Future]]()
      val failure = new Exception("callback")
      val values = one.evalMap { _ => entered.success(()); gate.future }
      val plan = if (wrapped) Stream.using(session)(_ => values) else values
      val done = Scope.scoped[Future, Option[Int]] { page =>
        owner.success(page)
        if (use) page.use(plan)(_.pull()) else page.open(plan).flatMap(_.pull())
      }
      await(entered.future)
      await(await(owner.future).requestStop())
      gate.failure(failure)
      await(done.failed) shouldBe a[StreamCanceled]
      reports.asScala.toList shouldBe List(failure)
    }
  }

  it should "keep a nested opening failure when the page stops during its close" in {
    for (use <- List(false, true); wrapped <- List(false, true)) {
      val reports = new ConcurrentLinkedQueue[Throwable]()
      given StreamRuntime[Future] = StreamRuntime.future(Effect.futureEffect, e => { reports.add(e); () })
      val closing = Promise[Unit]()
      val release = Promise[Unit]()
      val owner = Promise[Scope[Future]]()
      val failure = new Exception("after deposit")
      val source = Stream.resource[Future, Int] { o =>
        o.acquire(Future.successful(new Input[Future, Int] {
          def read(): Future[Option[Int]] = fail("read during opening")
          def interrupt(): Future[Unit] = Future.unit
          def close(): Future[Unit] = { closing.success(()); release.future }
        }))(_.close()).flatMap(_ => Future.failed(failure))
      }
      val plan = if (wrapped) Stream.using(session)(_ => source) else source
      val done = Scope.scoped[Future, Option[Int]] { page =>
        owner.success(page)
        if (use) page.use(plan)(_.pull()) else page.open(plan).flatMap(_.pull())
      }
      try {
        await(closing.future)
        await(await(owner.future).requestStop())
        done.isCompleted shouldBe false
      } finally release.trySuccess(())
      await(done.failed) shouldBe a[StreamCanceled]
      reports.asScala.toList shouldBe List(failure)
    }
  }

  it should "avoid reporting the same child cleanup when the caller propagates it" in {
    import ScopeMachine.*, Command.*, Event.*
    val (opening, commands) = step(initial(new Owner), Reserve)
    val id = commands.collectFirst { case Acquire(i) => i }.get
    val live = step(opening, Acquired(id))._1
    val (consuming, first) = step(live, Enter(Set.empty))
    val caller = first.collectFirst { case Run(w) => w }.get
    val (linked, second) = step(consuming, LinkChild(Set.empty))
    val child = second.collectFirst { case Run(w) => w }.get
    val (stopping, _) = step(linked, Finish(Exit.Canceled))
    val (pending, _) = step(stopping, Interrupted(id, Some(new Cause)))
    val b = new Cause
    val (returned, childNotice) = step(pending, Exited(child, Outcome(Exit.Completed, Some(b))))
    val (_, callerNotice) = step(returned, Exited(caller, Outcome(Exit.Failed(b))))
    childNotice.contains(Report(b)) shouldBe false
    callerNotice.contains(Report(b)) shouldBe true
  }

  "A Future registration" should "roll back once when the protected commit fails" in {
    val backend = new FutureStreamBackend(Effect.futureEffect)
    val primary = new Exception("commit")
    val rollback = new Exception("rollback")
    val count = new AtomicInteger
    val transfer = backend.handoff(Future.successful(9))(_ => throw primary, value => {
      count.addAndGet(value)
      Future.failed(rollback)
    })
    await(transfer.failed) should be theSameInstanceAs primary
    count.get() shouldBe 9
    primary.getSuppressed.toList shouldBe List(rollback)
  }
}
