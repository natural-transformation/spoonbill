package spoonbill.server.internal.services

import avocet.dsl.*
import avocet.dsl.html.*
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.core.security.{DeviceId, SessionId}
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Queue, Stream}
import spoonbill.internal.DevMode
import spoonbill.internal.TimerTestSupport.Reports
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.server.{
  ApplicationStateInitialization,
  SessionAccessControl,
  SessionGuard,
  SessionMode,
  SpoonbillServiceConfig,
  StateLoader,
  WebSocketResponse
}
import spoonbill.state.{StateManager, StateStorage}
import spoonbill.state.javaSerialization.*
import spoonbill.testExecution.defaultExecutor
import spoonbill.web.{PathAndQuery, Request}

final class InvalidDevRenderContextSpec extends AnyFlatSpec with Matchers {

  private given Effect[Future] = Effect.futureEffect
  private def await[A](operation: Future[A]): A = Await.result(operation, 5.seconds)
  // Long enough for the versioned header, but with incompatible legacy magic.
  private val corruptBytes = Array.fill[Byte](24)(0)
  private val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())

  // Development mode is a switch of the whole JVM, and suites run in parallel.
  // The fixture lets one suite at a time switch it: two suites that save and
  // restore the flag at the same time can leave it switched on for good.
  private def withDevMode(test: scala.collection.mutable.Buffer[File] => Unit): Unit =
    spoonbill.SystemPropertyFixture.withSystemProperty("spoonbill.dev", "true") {
      val files = scala.collection.mutable.ArrayBuffer.empty[File]
      try test(files)
      finally files.foreach(file => Files.deleteIfExists(file.toPath))
    }

  private def savedFile(qsid: Qsid, files: scala.collection.mutable.Buffer[File]): File = {
    val file = new DevMode.ForRenderContext(qsid).file
    files += file
    files += new File(file.getPath + ".invalid")
    file
  }

  private def configuration(
    control: Option[SessionAccessControl[Future, String]] = None,
    storage: StateStorage[Future, String] = StateStorage.ephemeral[Future, String]()
  ) =
    SpoonbillServiceConfig[Future, String, Any](
      stateLoader = StateLoader.default[Future, String]("initial"),
      document = state => Html(body(div(state))),
      reporter = new Reports,
      sessionMode = control match {
        case Some(access) => SessionMode.CustomGuard(access, bootstrapStorage = Some(storage))
        case None         => SessionMode.Legacy(Some(storage))
      }
    )

  private final class PendingInput extends Stream[Future, Bytes] {
    private val next = Promise[Option[Bytes]]()
    val canceled = Promise[Unit]()
    def pull(): Future[Option[Bytes]] = next.future
    def cancel(): Future[Unit] = Effect[Future].delay {
      next.trySuccess(None)
      canceled.trySuccess(())
      ()
    }
  }

  private final class DelayedFirstRead extends StateStorage[Future, String] {
    private val underlying = StateStorage.ephemeral[Future, String]()
    val entered = Promise[Unit]()
    val release = Promise[Unit]()
    val reads = new AtomicInteger()

    def exists(deviceId: DeviceId, sessionId: SessionId): Future[Boolean] = underlying.exists(deviceId, sessionId)
    def create(deviceId: DeviceId, sessionId: SessionId, state: String): Future[StateManager[Future]] =
      underlying.create(deviceId, sessionId, state)
    def remove(deviceId: DeviceId, sessionId: SessionId): Unit = underlying.remove(deviceId, sessionId)
    def get(deviceId: DeviceId, sessionId: SessionId): Future[StateManager[Future]] =
      if (reads.incrementAndGet() == 1) {
        entered.success(())
        release.future.flatMap(_ => underlying.get(deviceId, sessionId))
      } else underlying.get(deviceId, sessionId)
  }

  for (stateExists <- Seq(true, false)) {
    "An invalid dev render context" should s"reload every connection when prior state exists=$stateExists" in withDevMode { files =>
      val storage = new DelayedFirstRead
      val config = configuration(storage = storage)
      def newService() = new SessionsService(config, new PageService(config))
      val sessions = newService()
      val qsid = Qsid.of("invalid-dev", UUID.randomUUID().toString)
      val file = savedFile(qsid, files)
      val retained = new File(file.getPath + ".invalid")
      Files.write(file.toPath, corruptBytes)
      if (stateExists) await(sessions.initAppState(qsid, request))

      def expectReload(service: SessionsService[Future, String, Any]): Future[Unit] = {
        val input = new PendingInput
        val messaging = new MessagingService[Future](
          reporter = config.reporter,
          commonService = new CommonService[Future],
          sessionsService = service,
          compressionSupport = None,
          pollWait = 1.second
        )
        for {
          response <- messaging.webSocketMessaging(qsid, request, input, Seq("json"))
          _ <- response match {
                 case WebSocketResponse.SendThenClose(output, protocol, release) =>
                   for {
                     first <- output.pull()
                     end <- output.pull()
                     _ = protocol shouldBe "json"
                     _ = first.map(_.asUtf8String) shouldBe Some("[1]")
                     _ = end shouldBe None
                     // The rejected session releases input before transport cleanup.
                     _ <- input.canceled.future
                     _ <- release()
                   } yield ()
                 case WebSocketResponse.Duplex(_, _, release) =>
                   release().map(_ => fail("Invalid saved DOM must request a full page reload, not attach a fresh baseline"))
               }
          app <- service.getApp(qsid)
        } yield {
          app shouldBe None
          ()
        }
      }

      // Concurrent waiters and later reconnects must all settle, including the
      // AsyncTable cell whose application producer failed during construction.
      val pending = Vector.fill(4)(expectReload(sessions))
      if (stateExists) {
        try {
          await(storage.entered.future)
          pending.foreach(_.isCompleted shouldBe false)
          storage.reads.get() shouldBe 1
        } finally storage.release.trySuccess(())
        await(Future.sequence(pending))
        await(expectReload(sessions))
        // This failure stays in the session's registry, unlike the failure of
        // an attach that was rolled back. The later connection was answered
        // from it, and the state was not read again.
        storage.reads.get() shouldBe 1
        file.exists() shouldBe false
        Files.readAllBytes(retained.toPath).toSeq shouldBe corruptBytes.toSeq
        await(expectReload(newService()))
        config.reporter.asInstanceOf[Reports].errors.exists { case (message, error) =>
          message.contains(file.getPath) && message.toLowerCase.contains("full page reload") &&
          error.isInstanceOf[DevMode.InvalidSavedRenderContext]
        } shouldBe true
      } else {
        // Without a stored state every connection is told to reload before
        // anything reads a state or the saved render context.
        await(Future.sequence(pending))
        await(expectReload(sessions))
        await(expectReload(newService()))
        storage.reads.get() shouldBe 0
        Files.readAllBytes(file.toPath).toSeq shouldBe corruptBytes.toSeq
        retained.exists() shouldBe false
        // The storage holds its first read. The fresh session below makes it.
        storage.release.trySuccess(())
      }

      // HTTP navigation allocates a new session and establishes its own DOM.
      val fresh = await(sessions.initSession(request))
      fresh should not be qsid
      savedFile(fresh, files)
      await(sessions.initAppState(fresh, request))
      val attached = await(sessions.createAppIfNeeded(fresh, request, Queue[Future, String]().stream))
      attached match {
        case SessionStart.Attached(_, release) =>
          try await(sessions.getApp(fresh)).isDefined shouldBe true
          finally await(release())
        case SessionStart.Reload() => fail("A fresh HTTP session must initialize normally")
        case other                 => fail(s"A fresh HTTP session got $other")
      }
    }
  }

  for ((description, bytes) <- Seq("incompatible" -> corruptBytes, "truncated" -> Array[Byte](0, 1, 2))) {
    it should s"retain $description bytes and explain how to recover" in withDevMode { files =>
      val qsid = Qsid.of("invalid-dev-diagnostic", UUID.randomUUID().toString)
      val file = savedFile(qsid, files)
      val retained = new File(file.getPath + ".invalid")
      Files.write(file.toPath, bytes)
      val error = intercept[DevMode.InvalidSavedRenderContext] {
        new DevMode.ForRenderContext(qsid).restoreRenderContext[Nothing]()
      }
      error.getMessage should include(file.getPath)
      error.getMessage should include(retained.getPath)
      error.getMessage.toLowerCase should include("reload")
      error.getCause should not be null
      file.exists() shouldBe false
      Files.readAllBytes(retained.toPath).toSeq shouldBe bytes.toSeq

      intercept[DevMode.InvalidSavedRenderContext] {
        new DevMode.ForRenderContext(qsid).restoreRenderContext[Nothing]()
      }
      Files.readAllBytes(retained.toPath).toSeq shouldBe bytes.toSeq
    }
  }

  it should "never quarantine a file into another session's render file" in withDevMode { files =>
    val session = UUID.randomUUID().toString
    val first   = Qsid.of("invalid-dev-names", session)
    // A session id may end in `.invalid`: this one names the file that a dot
    // suffix would make the first session's quarantine marker.
    val second = Qsid.of("invalid-dev-names", session + ".invalid")
    val file   = savedFile(first, files)
    savedFile(second, files)
    Files.write(file.toPath, corruptBytes)
    intercept[DevMode.InvalidSavedRenderContext] {
      new DevMode.ForRenderContext(first).restoreRenderContext[Nothing]()
    }
    new File(file.getPath + ".invalid").exists() shouldBe true
    new DevMode.ForRenderContext(second).saved shouldBe false
  }

  it should "leave legacy saved buffers untouched for guarded sessions" in withDevMode { files =>
    val control = new SessionAccessControl[Future, String] {
      def authorizeHttp(request: Request.Head, state: String): Future[Unit] = Future.unit
      def open(qsid: Qsid, request: Request.Head, connectionId: ConnectionId): Future[SessionGuard[Future, String]] =
        Future.successful(new SessionGuard[Future, String] {
          def applicationStateInitialization = ApplicationStateInitialization.Retained[Future]()
          def authorize(state: String): Future[Unit] = Future.unit
          def connected(state: String): Future[String] = Future.successful(state)
          def close(): Future[Unit] = Future.unit
        })
    }
    val config = configuration(Some(control))
    val sessions = new SessionsService(config, new PageService(config))
    val qsid = Qsid.of("guarded-invalid-dev", UUID.randomUUID().toString)
    val file = savedFile(qsid, files)
    Files.write(file.toPath, corruptBytes)
    await(sessions.initAppState(qsid, request))
    await(sessions.createAppIfNeeded(qsid, request, Queue[Future, String]().stream)) match {
      case SessionStart.Attached(_, release) =>
        try {
          await(sessions.getApp(qsid)).isDefined shouldBe true
          Files.readAllBytes(file.toPath).toSeq shouldBe corruptBytes.toSeq
          new File(file.getPath + ".invalid").exists() shouldBe false
        } finally await(release())
      case SessionStart.Reload() => fail("Guarded sessions must not restore legacy dev buffers")
      case other => fail(s"A guarded session got $other")
    }
  }

  it should "preserve both files and the validation error if quarantine loses a race" in withDevMode { files =>
    val qsid = Qsid.of("invalid-dev-quarantine", UUID.randomUUID().toString)
    val file = savedFile(qsid, files)
    val retained = new File(file.getPath + ".invalid")
    val priorEvidence = Array[Byte](9, 8, 7)
    Files.write(file.toPath, corruptBytes)
    val devMode = new DevMode.ForRenderContext(qsid) {
      override def loadRenderContext() = {
        val buffer = super.loadRenderContext()
        // Another restore can create its marker after our initial marker check.
        // Simulate that ordering without platform-dependent permissions or races.
        Files.write(retained.toPath, priorEvidence)
        buffer
      }
    }
    val error = intercept[DevMode.InvalidSavedRenderContext] {
      devMode.restoreRenderContext[Nothing]()
    }
    error.getCause shouldBe a[avocet.RenderException]
    error.getCause.asInstanceOf[avocet.RenderException].code shouldBe avocet.RenderException.Code.InvalidSavedBuffer
    error.getSuppressed.toSeq should have size 1
    error.getMessage.toLowerCase should include("reload")
    Files.readAllBytes(file.toPath).toSeq shouldBe corruptBytes.toSeq
    Files.readAllBytes(retained.toPath).toSeq shouldBe priorEvidence.toSeq
  }
}
