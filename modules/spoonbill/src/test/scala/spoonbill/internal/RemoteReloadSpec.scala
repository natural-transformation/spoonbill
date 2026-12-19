package spoonbill.internal

import avocet.{Document, XmlNs}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.*
import spoonbill.effect.{Effect, Queue, Reporter, Scheduler}
import spoonbill.server.SessionAccessDenied
import spoonbill.state.StateManager
import spoonbill.state.javaSerialization.*

final class RemoteReloadSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future] = Effect.futureEffect
  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)

  "Storage retirement" should "keep only a plain live socket open for reload and honor a later close" in {
    import FrontendConnectionMachine.*
    for (guarded <- List(false, true); resumes <- List(false, true)) {
      val next = storageFailed(initial, guarded, resumes)
      admitsWork(next) shouldBe false
      reloading(next) shouldBe (!guarded && !resumes)
      closed(close(next)) shouldBe true
      closed(storageFailed(close(initial), guarded, resumes)) shouldBe true
    }
    reloading(retire(initial)) shouldBe false
  }

  private final class Page {
    val worker = new TimerTestSupport.Worker
    val reports = new TimerTestSupport.Reports
    given ExecutionContext = worker
    given Reporter = reports
    val failure = Promise[Throwable => Unit]()
    private val storage = new StateManager[Future] {
      private val cached = StateManager.cached[Future]()
      export cached.{delete, read, snapshot, write}
      override private[spoonbill] val componentEdits = Some(new StateManager.ComponentEdits[Future] {
        def enqueue(operation: => Future[Unit], deleting: Boolean)(complete: Effect.Promise[Unit]): Unit =
          fail("No child edits expected")
        def observe(refresh: () => Unit, failed: Throwable => Unit): Unit = { failure.success(failed); () }
      })
    }

    val entered = Promise[Unit]()
    val permission = Promise[Unit]()
    @volatile var hold = false
    private def check(): Future[Unit] =
      if (!hold) Future.unit
      else { entered.trySuccess(()); permission.future }
    val frontend = new Frontend[Future](Queue[Future, String]().stream, None,
      captureOutputAuthorization = Some(() => Future.successful(() => check())))
    val app = new ApplicationInstance[Future, Int, Unit](
      Qsid.of("remote-reload", java.util.UUID.randomUUID().toString), frontend, storage, 0,
      state => Document.Node[Context.Binding[Future, Int, Unit]] { rc =>
        rc.openNode(XmlNs.html, "html")
        rc.openNode(XmlNs.html, "body")
        rc.addTextNode(state.toString)
        rc.closeNode("body")
        rc.closeNode("html")
      },
      Root, Router.empty[Future, Int], (rc, _) => rc, new Scheduler[Future], reports,
      PartialFunction.empty, Duration.Zero, allowSessionRenderFiles = false
    )
    await(app.initialize())
    worker.drain()
    await(frontend.outgoingMessages.pull()).isDefined shouldBe true // reset event counters

    def render(): Future[Unit] = {
      val rendered = app.topLevelComponentInstance.browserAccess.transitionForce(_ + 1)
      worker.drain()
      rendered
    }
    def retire(): Unit = {
      await(failure.future)(new IllegalStateException("storage failed"))
      frontend.interactionIsLive shouldBe false
    }
    def close(): Unit = {
      permission.trySuccess(())
      await(frontend.close())
      val done = app.destroy()
      worker.drain()
      await(done)
    }
  }

  "Remote view retirement" should "preserve a queued reload when a render reaches publication late" in {
    val page = new Page
    try {
      page.hold = true
      val render = page.render()
      await(page.entered.future)
      render.isCompleted shouldBe false
      page.retire()
      page.permission.success(())
      page.worker.drain()
      await(render.failed) shouldBe a[SessionAccessDenied]
      await(page.frontend.outgoingMessages.pull()) shouldBe Some("[1 ]")
      page.frontend.outgoingMessages.pull().isCompleted shouldBe false
    } finally page.close()
  }

  for (allowed <- List(false, true)) {
    it should s"drop a stale patch whose release check returns after retirement (allowed=$allowed)" in {
      val page = new Page
      try {
        await(page.render())
        page.hold = true
        val frame = page.frontend.outgoingMessages.pull()
        await(page.entered.future)
        page.retire()
        if (allowed) page.permission.success(()) else page.permission.failure(new SessionAccessDenied)
        page.worker.drain()
        await(frame) shouldBe Some("[1 ]")
      } finally page.close()
    }
  }

  it should "replace a long backlog of obsolete commands with a reload" in {
    val page = new Page
    try {
      for (n <- 1 to 2000) await(page.frontend.listenEvent(s"event$n", preventDefault = false))
      page.retire()
      await(page.frontend.outgoingMessages.pull()) shouldBe Some("[1 ]")
    } finally page.close()
  }

  it should "report an owner failure even when transport retirement destroyed the application first" in {
    val page = new Page
    page.close()
    val cause = new IllegalStateException("edit expired")
    await(page.failure.future)(cause)
    page.reports.errors shouldBe Vector("Remote view storage failed" -> cause)
    await(page.frontend.outgoingMessages.pull()) shouldBe None
  }

  it should "report the failed reload when the socket has already closed" in {
    val page = new Page
    try {
      await(page.frontend.close())
      page.retire()
      page.reports.errors.map(_._1) should contain ("Unable to close or reload the remote view")
      await(page.frontend.outgoingMessages.pull()) shouldBe None
    } finally page.close()
  }
}
