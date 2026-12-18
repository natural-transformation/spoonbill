package spoonbill.internal

import avocet.{Document, Id, StatefulRenderContext}
import java.io.IOException
import java.util.concurrent.{ConcurrentLinkedQueue, Executors}
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Success
import spoonbill.*
import spoonbill.effect.{Effect, Queue, Reporter, Scheduler}
import spoonbill.server.internal.services.PageService.RenderContextProxy
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{PageStoreClock, RemoteLease, RemoteOwnership, StateRepository}
import spoonbill.state.ownership.StorageProtocol.*

final class RemoteComponentCleanupSpec extends AnyFlatSpec with Matchers {
  import avocet.dsl.*
  import avocet.dsl.html.*
  private val ctx = Context[Future, Int, Unit]
  import ctx.*
  private type B = Context.Binding[Future, Int, Unit]
  private given Effect[Future] = Effect.futureEffect
  private given ExecutionContext = ExecutionContext.global
  private def await[A](future: Future[A]): A = Await.result(future, 10.seconds)
  private val children = 1 to 40

  private enum Replies { case Normal, Lost, Refused }

  private final class Fixture(replies: Replies) {
    val clock = new PageStoreClock(Limits(Millis(100), Millis(50), Millis(40), Millis(50), 1, 1, 1, 256, 41, 65536))
    val db = clock.store.client[Future]
    val released = Promise[Unit]()
    val control = new StateRepository[[A] =>> A] {
      def limits = db.limits
      def admit(command: Command) = await(db.admit(command))
      def cancel(id: OperationId) = await(db.cancel(id))
      def resolve(id: OperationId) = await(db.resolve(id))
      def read(owner: Owner, revision: Option[Long]) = await(db.read(owner, revision))
      def expiredCandidates(limit: Int) = await(db.expiredCandidates(limit))
      def commit(id: OperationId): Result = {
        val result = await(db.commit(id))
        if (result == Result.Released) released.trySuccess(())
        result
      }
    }

    val deletes = new ConcurrentLinkedQueue[Id]()
    val first = Promise[OperationId]()
    val attempts = new AtomicInteger()
    val held = Promise[Unit]()
    val resume = Promise[Unit]()
    val reconciled = Promise[OperationId]()
    val pages = new StateRepository[Future] {
      export db.{limits, read, resolve, expiredCandidates}
      def admit(command: Command): Future[Either[Rejection, OperationId]] = command match {
        case Command.Delete(_, _, address) =>
          deletes.add(address)
          if (replies == Replies.Refused) {
            held.trySuccess(())
            resume.future.map(_ => Left(Rejection.Stale))
          } else db.admit(command).map { answer =>
            answer.foreach(first.trySuccess)
            answer
          }
        case _ => db.admit(command)
      }
      def commit(id: OperationId): Future[Result] = db.commit(id).flatMap { receipt =>
        if (!first.future.value.contains(Success(id))) Future.successful(receipt)
        else {
          attempts.incrementAndGet()
          held.trySuccess(())
          resume.future.map { _ =>
            if (replies == Replies.Lost) throw new IOException("lost delete reply")
            receipt
          }
        }
      }
      def cancel(id: OperationId): Future[Result] = db.cancel(id).map { result =>
        reconciled.trySuccess(id)
        result
      }
    }

    val session = Qsid.of("cleanup", "page")
    val renew = new TimerTestSupport.Worker
    val acquire = new TimerTestSupport.Worker
    val release = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())
    val lease = RemoteLease.start(control, RemoteLease.Settings(Millis(10), Millis(5)), new clock.Timer, renew,
      nanoTime = () => 0L)
    renew.drain()
    await(lease.registration)
    val token = control.commit(control.admit(Command.Reserve(session.viewKey)).toOption.get).asInstanceOf[Result.Reserved].render
    val publish = Command.Publish(token, serializer[Int].serialize(0).toVector, Millis(50))
    control.commit(control.admit(publish).toOption.get) shouldBe Result.Published(token.page)
    val views = new RemoteOwnership[Future](lease, pages, control, control, acquire, release,
      RemoteOwnership.Settings(1, 1, Millis(40), Millis(50)))
    val entered = Promise[RemoteOwnership.View[Future]]()
    val exit = Promise[Unit]()
    val scope = views.claim(token.page, Retention.Discard) { view => entered.success(view); exit.future }
    acquire.drain()
    val view = await(entered.future)

    val reports = new TimerTestSupport.Reports
    given Reporter = reports
    val frontend = new Frontend[Future](Queue[Future, String]().stream, None)
    val child = new Component[Future, Int, Int, Unit](7) {
      def render(number: Int, state: Int): context.Node = div(s"item-$number-$state")
    }
    private var addresses = Set.empty[Id]
    val app = new ApplicationInstance[Future, Int, Unit](
      session, frontend, view.cell.attachedManager, 0,
      state => Html(body(if (state == 1) div("empty")
        else div(children.map(n => child(n): Document.Node[B])*))),
      Root, Router.empty[Future, Int],
      (rc, add) => new StatefulRenderContext[B] with RenderContextProxy[B] {
        val underlyingRenderContext = rc
        def currentContainerId = rc.currentContainerId
        def currentId = rc.currentId
        def subsequentId = rc.subsequentId
        override def addMisc(binding: B): Unit = {
          addresses += subsequentId
          add(this, binding)
        }
      },
      new Scheduler[Future], reports, PartialFunction.empty, Duration.Zero, allowSessionRenderFiles = false
    )
    val access = app.topLevelComponentInstance.browserAccess
    def remove(): Set[Id] = {
      await(app.initialize())
      val original = addresses
      original should have size children.size
      // Include a page with no stored children and one where every old
      // address contains a value that the new incarnation must never see.
      if (replies == Replies.Lost)
        original.foreach(address => await(view.cell.manager.write(address, 99)))
      await(access.transitionForce(_ => 1))
      await(held.future)
      original
    }
    def nextFrame(): String = await(frontend.outgoingMessages.pull()).getOrElse(fail("Frontend closed"))

    def close(): Unit = try {
      resume.trySuccess(())
      await(frontend.close())
      // A refused predecessor also fails the application drain.
      if (replies == Replies.Refused) Await.ready(app.destroy(), 10.seconds)
      else await(app.destroy())
      exit.success(())
      await(scope) shouldBe Right(())
      await(view.release(Retention.Discard))
    } finally {
      lease.close()
      release.shutdown()
    }
  }

  for (replies <- List(Replies.Normal, Replies.Lost)) {
    "Remote component cleanup" should s"restore 40 children with one queued edit and $replies delete replies" in {
      val f = new Fixture(replies)
      try {
        val original = f.remove()
        val started = Promise[Unit]()
        val restored = f.access.transitionForce { _ => started.success(()); 2 }
        await(started.future)
        restored.isCompleted shouldBe false
        f.resume.success(())
        await(restored)
        // Consume actual DOM patches. No further transition prompts a refresh.
        var missing = children.toSet
        val deadline = 10.seconds.fromNow
        while (missing.nonEmpty && deadline.hasTimeLeft()) {
          val frame = f.nextFrame()
          frame should not include "-99"
          missing = missing.filterNot(n => frame.contains(s"item-$n-7"))
        }
        missing shouldBe empty
        f.deletes.iterator().asScala.toList should contain theSameElementsAs original
        if (replies == Replies.Lost) {
          f.attempts.get() shouldBe 2
          await(f.reconciled.future) shouldBe await(f.first.future)
        }
        val snapshot = await(f.view.cell.attachedManager.snapshot)
        original.foreach(address => snapshot[Int](address).getOrElse(7) shouldBe 7)
        f.reports.errors shouldBe empty
        f.view.live shouldBe true
      } finally f.close()
    }
  }

  it should "retire the view and reload on a refused delete before the scope exits" in {
    val f = new Fixture(Replies.Refused)
    try {
      f.remove()
      f.resume.success(())
      val reload = f.frontend.outgoingMessages.collect { case frame if frame.replace(" ", "") == "[1]" => () }
      await(reload.pull()) shouldBe Some(())
      await(f.released.future)
      f.view.live shouldBe false
      f.frontend.interactionIsLive shouldBe false
      f.control.read(f.view.cell.owner, None) shouldBe ReadResult.Lost
      f.lease.current should not be empty
    } finally f.close()
  }
}
