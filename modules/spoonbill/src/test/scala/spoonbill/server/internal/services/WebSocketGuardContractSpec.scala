package spoonbill.server.internal.services

import java.util.concurrent.atomic.AtomicInteger
import spoonbill.core.auth.BrowserPolicy
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Stream}
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.server.internal.BadRequestException
import spoonbill.server.{
  AuthenticationCompletionConfig,
  SessionAccessControl,
  SessionAccessDenied,
  SessionGuard,
  SessionMode,
  SpoonbillServiceConfig,
  StateLoader,
  WebSocketRequest,
  WebSocketResponse
}
import spoonbill.state.javaSerialization.*
import spoonbill.testExecution.defaultExecutor
import spoonbill.web.{PathAndQuery, Request}

final class WebSocketGuardContractSpec extends AnyFlatSpec with Matchers {
  private implicit val effect: Effect[Future] = Effect.futureEffect

  private final class Probe(authorizeResult: Future[Unit], openResult: Option[Future[SessionGuard[Future, String]]] = None)
      extends SessionAccessControl[Future, String] {
    val opened = new AtomicInteger(0)
    val closed = new AtomicInteger(0)
    val resumed = new AtomicInteger(0)
    def authorizeHttp(request: Request.Head, state: String): Future[Unit] = Future.unit
    def open(qsid: Qsid, request: Request.Head, connectionId: ConnectionId): Future[SessionGuard[Future, String]] = {
      opened.incrementAndGet()
      openResult.getOrElse(Future.successful(guard))
    }
    override def resume(
      qsid: Qsid,
      request: Request.Head,
      connectionId: ConnectionId
    ): Option[Future[SessionGuard[Future, String]]] = {
      resumed.incrementAndGet()
      None
    }
    private def guard: SessionGuard[Future, String] = new SessionGuard[Future, String] {
      val applicationStateInitialization = spoonbill.server.ApplicationStateInitialization.Retained[Future]()
      def authorize(state: String): Future[Unit] = authorizeResult
      def connected(state: String): Future[String] = authorizeResult.flatMap(_ => Future.successful(state))
      def close(): Future[Unit] = effect.delay { closed.incrementAndGet(); () }
    }
  }

  private def messaging(control: SessionAccessControl[Future, String]): (SessionsService[Future, String, Any], MessagingService[Future]) = {
    val config = SpoonbillServiceConfig[Future, String, Any](
      stateLoader = StateLoader.default[Future, String]("initial"),
      sessionMode = SessionMode.CustomGuard(control)
    )
    val sessions = new SessionsService[Future, String, Any](config, new PageService[Future, String, Any](config))
    val service = new MessagingService[Future](config.reporter, new CommonService[Future], sessions, None, 1.second)
    (sessions, service)
  }

  private val root = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())

  "Guarded setup" should "fail closed when authorization fails and release the guard" in {
    val control = new Probe(Future.failed(new SessionAccessDenied))
    val (sessions, service) = messaging(control)
    val qsid = Qsid.of("device", "denied")
    val incoming = Stream.endless[Future, Bytes]
    val result = for {
      _ <- sessions.initAppState(qsid, root)
      failure <- service.webSocketMessaging(qsid, root, incoming, Seq("json")).failed
      app <- sessions.getApp(qsid)
    } yield (failure, app)
    val (failure, app) = Await.result(result, 3.seconds)
    failure shouldBe a[SessionAccessDenied]
    app shouldBe None
    control.opened.get() shouldBe 1
    control.closed.get() shouldBe 1
  }

  it should "reject disabled WebSockets at service startup" in {
    val config = SpoonbillServiceConfig[Future, String, Any](
      stateLoader = StateLoader.default("initial"),
      sessionMode = SessionMode.CustomGuard(new Probe(Future.unit)),
      webSocketEnabled = false
    )
    intercept[IllegalArgumentException](spoonbill.server.spoonbillService(config))
      .getMessage should include("uncompressed WebSocket")
  }

  it should "reject compressed WebSockets at service startup" in {
    val config = SpoonbillServiceConfig[Future, String, Any](
      stateLoader = StateLoader.default("initial"),
      sessionMode = SessionMode.CustomGuard(new Probe(Future.unit)),
      webSocketCompressionEnabled = true
    )
    intercept[IllegalArgumentException](spoonbill.server.spoonbillService(config))
      .getMessage should include("uncompressed WebSocket")
  }

  it should "release a live session without delivering queued output when the response is discarded" in {
    val control = new Probe(Future.unit)
    val (sessions, service) = messaging(control)
    val qsid = Qsid.of("device", "attached")
    val incoming = Stream.endless[Future, Bytes]
    val result = for {
      _ <- sessions.initAppState(qsid, root)
      response <- service.webSocketMessaging(qsid, root, incoming, Seq("json"))
      duplex <- response match {
                  case value: WebSocketResponse.Duplex[Future] => Future.successful(value)
                  case WebSocketResponse.SendThenClose(_, _, _) =>
                    Future.failed(new AssertionError("A live view must stay duplex"))
                }
      _ <- duplex.release()
      pulled <- duplex.output.pull().recover { case _ => None }
      app <- sessions.getApp(qsid)
    } yield (pulled, app)
    val (pulled, app) = Await.result(result, 3.seconds)
    pulled shouldBe None
    app shouldBe None
    control.closed.get() shouldBe 1
  }

  it should "reject a disallowed origin without a successful socket result" in {
    val control = new Probe(Future.unit)
    val config = SpoonbillServiceConfig[Future, String, Any](
      stateLoader = StateLoader.default[Future, String]("initial"),
      sessionMode = SessionMode.CustomGuard(control, completion = Some(AuthenticationCompletionConfig[Future](
        policy = BrowserPolicy
          .parse("test-binding", "test-session", Set("http://localhost"), false, 60L, None)
          .toOption
          .get,
        deliver = (_, _) => Future.successful(None),
        logout = (_, _) => Future.unit
      )))
    )
    scala.util.Using.resource(spoonbill.server.spoonbillService(config)) { owner =>
      val server = owner.service
      val request = Request(
        Request.Method.Get,
        PathAndQuery.fromString("/bridge/web-socket/missing-view"),
        Seq("Origin" -> "http://evil.example", "Sec-Fetch-Site" -> "cross-site"),
        None,
        Stream.endless[Future, Bytes],
        renderedCookie = Some("deviceId=device")
      )
      // A render reference would normally elicit a reload on this service.
      // A disallowed origin must still fail before the transport is selected.
      def bound(origin: String) = request
        .copy(headers = Seq("Origin" -> origin), body = Stream.empty[Future, Bytes])
        .withParam(RenderReference.Parameter, "34b15d4d-a152-44b2-a0db-be6b4b1f0042.1")
      for (attempt <- Seq(request, bound("http://evil.example"))) {
        val failure = Await.result(server.ws(WebSocketRequest(attempt, Seq("json"))).failed, 3.seconds)
        failure shouldBe a[BadRequestException]
        failure.getMessage shouldBe "WebSocket origin rejected"
      }
      val allowed = Await.result(server.ws(WebSocketRequest(bound("http://localhost"), Seq("json"))), 3.seconds)
      allowed shouldBe a[WebSocketResponse.SendThenClose[?]]
      Await.result(allowed.output.pull(), 3.seconds).get.asUtf8String shouldBe "[1]"
      Await.result(allowed.release(), 3.seconds)
      control.opened.get() shouldBe 0
      control.resumed.get() shouldBe 0
    }
  }
}
