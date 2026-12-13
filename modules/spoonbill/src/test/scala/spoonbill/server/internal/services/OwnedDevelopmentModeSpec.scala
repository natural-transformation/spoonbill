package spoonbill.server.internal.services

import avocet.Id
import avocet.dsl.*
import avocet.dsl.html.*
import java.nio.file.{Files, StandardOpenOption}
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.Future
import spoonbill.{Qsid, SystemPropertyFixture}
import spoonbill.effect.{Effect, Queue}
import spoonbill.internal.DevMode
import spoonbill.internal.TimerTestSupport.{Reports, Worker}
import spoonbill.server.{SpoonbillServiceConfig, StateLoader}
import spoonbill.state.StateStorage
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{InMemoryLease, InMemoryPageStore, PageStoreClock}
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.web.{PathAndQuery, Request}

/** A reused session key must never connect an owned view to a legacy development file. */
final class OwnedDevelopmentModeSpec extends AnyFlatSpec with Matchers {
  import LongPollingFixture.{await, ManualTime}

  private given Effect[Future] = Effect.futureEffect
  private def development[A](enabled: Boolean)(body: => A): A =
    SystemPropertyFixture.withSystemProperty("spoonbill.dev", enabled.toString)(body)

  private final class Host {
    val worker = new Worker
    private val time = new ManualTime(worker)
    private val config = SpoonbillServiceConfig[Future, Int, Unit](
      stateLoader = StateLoader.default(7),
      document = state => Html(body(p(s"count $state"))),
      reporter = new Reports
    )(worker)
    private val clock = new PageStoreClock(
      Limits(Millis(10000), Millis(30000), Millis(1000), Millis(5000), 1, 4, 4, 64, 8, 4096)
    )
    val pages = InMemoryPageStore.open[Future](clock.store, InMemoryLease.Settings(Millis(5000), 4),
      new clock.Timer, reporter = config.reporter, shutdownExecutor = worker).toOption.get
    private val sessions = new SessionsService(config, new PageService(config),
      idleTiming = Some(time.idle), pageStore = Some(pages))
    private val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())
    def finish[A](task: Future[A]): A = { worker.drain(); await(task) }

    def render(id: Qsid): PageRef =
      finish(sessions.renderPage(id, request)((_, ref) => Future.successful(ref.get)))

    def attach(id: Qsid, ref: PageRef) =
      finish(sessions.createAppIfNeeded(id, request, Queue[Future, String]().stream,
        PollAdmissionMachine.Transport.Poll, Some(UUID.randomUUID()), Some(Queue[Future, Unit]().stream), Some(ref)))

    def withView(id: Qsid, ref: PageRef)(check: SessionStart.Owned[Future] => Unit): Unit =
      attach(id, ref) match {
        case live: SessionStart.Owned[Future] =>
          try check(live) finally finish(live.release())
        case other => fail(s"Expected an owned view, got $other")
      }

    def edit(id: Qsid, ref: PageRef): Unit = {
      val app = finish(sessions.getApp(SessionPage(id, Some(ref)))).get
      val access = app.topLevelComponentInstance.browserAccess
      finish(access.state) shouldBe 7
      finish(access.transitionForce(_ + 1))
      finish(access.state) shouldBe 8
    }

    def close(): Unit = { pages.close(); worker.drain() }
  }

  private def withHost[A](dev: Boolean)(check: Host => A): A = development(dev) {
    val host = new Host
    try check(host) finally host.close()
  }

  private def withLegacyFiles(marker: Boolean)(check: Qsid => Unit): Unit = development(true) {
    val id = Qsid.of("dev-owner", UUID.randomUUID().toString)
    val storage = new StateStorage.DefaultStateStorage[Future, Int](1)
    val directory = DevMode.sessionsDirectory.toPath.resolve(DevMode.fileName(id.viewKey))
    val state = directory.resolve(Id.TopLevel.mkString)
    val render = new DevMode.ForRenderContext(id).file.toPath
    val invalid = render.resolveSibling(render.getFileName.toString + ".invalid")
    val bytes = Array.fill[Byte](24)(0)
    val saved = if (marker) invalid else render
    try {
      await(storage.create(id.deviceId, id.sessionId, 99))
      val original = Files.readAllBytes(state)
      Files.write(saved, bytes, StandardOpenOption.CREATE_NEW)
      check(id)
      Files.readAllBytes(saved).sameElements(bytes) shouldBe true
      Files.exists(if (marker) render else invalid) shouldBe false
      Files.readAllBytes(state).sameElements(original) shouldBe true
    } finally {
      Files.deleteIfExists(render)
      Files.deleteIfExists(invalid)
      Files.deleteIfExists(state)
      Files.deleteIfExists(directory)
    }
  }

  "An owned view" should "ignore an incompatible session render after development mode is enabled before attach" in
    withLegacyFiles(marker = false) { id =>
      withHost(dev = false) { host =>
        val ref = host.render(id)
        development(true) {
          host.withView(id, ref) { live =>
            host.finish(live.frames.pull()).get.message.replace(" ", "") shouldBe "[17,true]"
            host.finish(live.frames.pull()).get.message.replace(" ", "") shouldBe "[8]"
            host.edit(id, ref)
          }
        }
      }
    }

  it should "leave the previous render intact when development mode is enabled on a live view" in
    withLegacyFiles(marker = false) { id =>
      withHost(dev = false) { host =>
        val ref = host.render(id)
        host.withView(id, ref)(_ => development(true)(host.edit(id, ref)))
      }
    }

  it should "ignore legacy quarantine and state on a new development host and reload after restart" in
    withLegacyFiles(marker = true) { id =>
      val old = withHost(dev = true) { host =>
        val ref = host.render(id)
        host.withView(id, ref)(_ => host.edit(id, ref))
        ref
      }
      withHost(dev = true) { host =>
        val next = host.render(id)
        next.store should not be old.store
        next.generation shouldBe old.generation
        host.attach(id, old) shouldBe SessionStart.Reload[Future]()
        host.withView(id, next)(_ => host.edit(id, next))
      }
    }

  it should "keep successive generations in memory without creating session or render files" in
    withHost(dev = true) { host =>
      val id = Qsid.of("dev-new", UUID.randomUUID().toString)
      val directory = DevMode.sessionsDirectory.toPath.resolve(DevMode.fileName(id.viewKey))
      val render = new DevMode.ForRenderContext(id).file.toPath
      def checkFiles(): Unit = {
        Files.exists(directory) shouldBe false
        Files.exists(render) shouldBe false
        Files.exists(render.resolveSibling(render.getFileName.toString + ".invalid")) shouldBe false
      }
      val first = host.render(id)
      host.withView(id, first) { _ =>
        host.edit(id, first)
        checkFiles()
      }
      val second = host.render(id)
      second.generation should be > first.generation
      host.attach(id, first) shouldBe SessionStart.Reload[Future]()
      host.withView(id, second)(_ => host.edit(id, second))
      checkFiles()
    }
}
