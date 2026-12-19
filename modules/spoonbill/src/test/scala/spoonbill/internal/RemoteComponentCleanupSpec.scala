package spoonbill.internal

import avocet.{Document, Id, StatefulRenderContext}
import java.io.IOException
import java.util.concurrent.{ConcurrentHashMap, ConcurrentLinkedQueue, Executors, LinkedBlockingQueue, TimeUnit}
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

  private enum Replies { case Normal, Lost, CancelledDelete, BusyOnce, CancelledBaselines, Busy }

  private final class Fixture(replies: Replies) {
    val clock = new PageStoreClock(Limits(Millis(100), Millis(50), Millis(40), Millis(50), 1, 1, 1, 256, 41, 65536))
    val db = clock.store.client[Future]
    val released = Promise[Unit]()
    val retention = Promise[Retention]()
    val control = new StateRepository[[A] =>> A] {
      def limits = db.limits
      def admit(command: Command) = {
        command match {
          case Command.Release(_, policy) => retention.trySuccess(policy)
          case _ => ()
        }
        await(db.admit(command))
      }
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
    val baselines = new ConcurrentLinkedQueue[Id]()
    private val seen = ConcurrentHashMap.newKeySet[Id]()
    private val dropped = ConcurrentHashMap.newKeySet[OperationId]()
    val first = Promise[OperationId]()
    val attempts = new AtomicInteger()
    val held = Promise[Unit]()
    val resume = Promise[Unit]()
    val reconciled = new ConcurrentLinkedQueue[OperationId]()
    val pages = new StateRepository[Future] {
      export db.{limits, read, resolve, expiredCandidates}
      def admit(command: Command): Future[Either[Rejection, OperationId]] = command match {
        case Command.Delete(_, _, address) =>
          deletes.add(address)
          val busyOnce = replies == Replies.BusyOnce || replies == Replies.CancelledBaselines
          if (replies == Replies.Busy || (busyOnce && deletes.size() == 1))
            Future.successful(Left(Rejection.Capacity))
          else db.admit(command).map { answer =>
            answer.foreach { id =>
              if (first.trySuccess(id) && replies == Replies.CancelledDelete) dropped.add(id)
            }
            answer
          }
        case Command.Write(_, _, node, _) if replies == Replies.CancelledBaselines &&
            node != Id.TopLevel && !deletes.isEmpty =>
          baselines.add(node)
          db.admit(command).map { answer =>
            if (seen.add(node)) answer.foreach(dropped.add)
            answer
          }
        case _ => db.admit(command)
      }
      def commit(id: OperationId): Future[Result] =
        // Neither commit attempt reaches the store. Its real cancel operation
        // must settle this admission before the drain can request another.
        if (dropped.contains(id)) Future.failed(new IOException("lost request"))
        else if ((replies == Replies.Normal || replies == Replies.Lost) && first.future.value.contains(Success(id)))
          db.commit(id).flatMap { receipt =>
            attempts.incrementAndGet()
            held.trySuccess(())
            resume.future.map { _ =>
              if (replies == Replies.Lost) throw new IOException("lost delete reply")
              receipt
            }
          }
        else db.commit(id)
      def cancel(id: OperationId): Future[Result] = db.cancel(id).map { result =>
        reconciled.add(id)
        result
      }
    }

    val session = Qsid.of("cleanup", "page")
    val renew = new TimerTestSupport.Worker
    val acquire = new TimerTestSupport.Worker
    val release = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())
    val timer = new clock.Timer
    val lease = RemoteLease.start(control, RemoteLease.Settings(Millis(10), Millis(5)), timer, renew,
      nanoTime = () => clock.now.millis.toNanos)
    renew.drain()
    val reserve = Command.Reserve(await(lease.registration), session.viewKey)
    val token = control.commit(control.admit(reserve).toOption.get).asInstanceOf[Result.Reserved].render
    val publish = Command.Publish(token, serializer[Int].serialize(0).toVector, Millis(50))
    control.commit(control.admit(publish).toOption.get) shouldBe Result.Published(token.page)
    // Observe the failed attempt after its callback has registered the wait.
    // A tick from the store callback could run too early and miss it.
    private val failures = new LinkedBlockingQueue[Throwable]()
    private val observed = new Effect[Future] {
      export Effect.futureEffect.{blocking, delay, fail, flatMap, fork, fromTry, map, never, promise, promiseF, pure,
        recover, recoverF, run, sequence, start, toFuture, uncancelable, unit}
      def runAsync[A](task: Future[A])(callback: Effect.Promise[A]): Unit =
        Effect.futureEffect.runAsync(task) { result =>
          callback(result)
          result.left.foreach(failures.add)
        }
    }
    def awaitFailure(): Unit = {
      Option(failures.poll(10, TimeUnit.SECONDS)).getOrElse(fail("No failed component edit"))
      view.live shouldBe true
    }
    def tick(): Unit = {
      clock.now += 10
      timer.fire()
      renew.drain()
    }
    val views = new RemoteOwnership[Future](lease, pages, control, control, acquire, release,
      RemoteOwnership.Settings(1, 1, Millis(40), Millis(50)))(using observed)
    val entered = Promise[RemoteOwnership.View[Future]]()
    val exit = Promise[Unit]()
    val scope = views.claim(token.page, Retention.KeepFor(Millis(50))) { view => entered.success(view); exit.future }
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
      if (replies != Replies.Normal)
        original.foreach(address => await(view.cell.manager.write(address, 99)))
      await(access.transitionForce(_ => 1))
      original
    }

    def checkRestored(original: Set[Id]): Unit = {
      // Consume actual DOM patches. No further transition prompts a refresh.
      var missing = children.toSet
      val deadline = 10.seconds.fromNow
      while (missing.nonEmpty && deadline.hasTimeLeft()) {
        val frame = await(frontend.outgoingMessages.pull()).getOrElse(fail("Frontend closed"))
        frame should not include "-99"
        missing = missing.filterNot(n => frame.contains(s"item-$n-7"))
      }
      missing shouldBe empty
      val snapshot = await(view.cell.attachedManager.snapshot)
      original.foreach(address => snapshot[Int](address).getOrElse(7) shouldBe 7)
      reports.errors shouldBe empty
      view.live shouldBe true
    }

    def close(): Unit = try {
      resume.trySuccess(())
      await(frontend.close())
      // A refused predecessor also fails the application drain.
      if (replies == Replies.Busy) Await.ready(app.destroy(), 10.seconds)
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
        await(f.held.future)
        val started = Promise[Unit]()
        val restored = f.access.transitionForce { _ => started.success(()); 2 }
        await(started.future)
        restored.isCompleted shouldBe false
        f.resume.success(())
        await(restored)
        f.checkRestored(original)
        f.deletes.iterator().asScala.toList should contain theSameElementsAs original
        if (replies == Replies.Lost) {
          f.attempts.get() shouldBe 2
          f.reconciled.iterator().asScala.toList shouldBe List(await(f.first.future))
        }
      } finally f.close()
    }
  }

  for (replies <- List(Replies.CancelledDelete, Replies.BusyOnce, Replies.CancelledBaselines)) {
    it should s"restore every child without another click after $replies" in {
      val f = new Fixture(replies)
      try {
        val original = f.remove()
        f.awaitFailure()
        // Remount while the first delete awaits its tick. All addresses are
        // still gated, so every successor will have to establish a baseline.
        await(f.access.transitionForce(_ => 2))
        f.deletes.size() shouldBe 1
        if (replies == Replies.CancelledDelete) {
          val id = await(f.first.future)
          f.reconciled.poll() shouldBe id
          f.control.resolve(id) shouldBe Result.Rejected(Rejection.Cancelled)
        }
        f.tick()
        if (replies == Replies.CancelledBaselines) {
          children.foreach { _ =>
            f.awaitFailure()
            f.control.resolve(f.reconciled.poll()) shouldBe Result.Rejected(Rejection.Cancelled)
            f.tick()
          }
        }
        f.checkRestored(original)
        val deletes = f.deletes.iterator().asScala.toList
        deletes.head shouldBe deletes.tail.head
        deletes.tail should contain theSameElementsAs original
        if (replies == Replies.CancelledBaselines)
          f.baselines.iterator().asScala.toList should contain theSameElementsAs original.toList.flatMap(id => List(id, id))
      } finally f.close()
    }
  }

  it should "reload and discard a retained page when delete admissions stay full through the deadline" in {
    val f = new Fixture(Replies.Busy)
    try {
      f.remove()
      for (attempt <- 1 to 5) {
        f.awaitFailure()
        f.deletes.size() shouldBe attempt
        f.tick()
      }
      val reload = f.frontend.outgoingMessages.collect { case frame if frame.replace(" ", "") == "[1]" => () }
      await(reload.pull()) shouldBe Some(())
      await(f.released.future)
      await(f.retention.future) shouldBe Retention.Discard
      f.view.live shouldBe false
      f.frontend.interactionIsLive shouldBe false
      f.control.read(f.view.cell.owner, None) shouldBe ReadResult.Lost
      f.deletes.size() shouldBe 5
      f.lease.current should not be empty
    } finally f.close()
  }
}
