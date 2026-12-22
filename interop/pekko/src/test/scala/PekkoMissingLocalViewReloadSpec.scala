package spoonbill.pekko

import java.util.concurrent.atomic.AtomicInteger
import spoonbill.core.auth.BrowserPolicy
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.StatusCodes
import org.apache.pekko.http.scaladsl.model.headers.{Cookie, RawHeader}
import org.apache.pekko.http.scaladsl.model.ws.{BinaryMessage, Message, TextMessage, WebSocketRequest}
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.{Flow, Keep, Sink, Source}
import org.apache.pekko.util.ByteString
import org.scalatest.BeforeAndAfterAll
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.server.{
  AuthenticationCompletionConfig,
  SessionAccessControl,
  SessionGuard,
  SessionMode,
  SpoonbillServiceConfig,
  StateLoader
}
import spoonbill.state.javaSerialization.*
import spoonbill.web.Request

/** Exercises the public service and official adapter over an actual WebSocket. */
final class PekkoMissingLocalViewReloadSpec extends AnyFreeSpec with Matchers with BeforeAndAfterAll {
  private implicit val system: ActorSystem = ActorSystem("missing-local-view-reload-spec")
  private implicit val materializer: Materializer = Materializer(system)
  private implicit val ec: ExecutionContext = system.dispatcher
  private val timeout = 10.seconds

  override def afterAll(): Unit =
    try Await.result(system.terminate(), timeout)
    finally super.afterAll()

  private final class NoResumeControl extends SessionAccessControl[Future, String] {
    val opened = new AtomicInteger(0)
    val resumed = new AtomicInteger(0)
    def authorizeHttp(request: Request.Head, state: String): Future[Unit] = Future.unit
    def open(qsid: Qsid, request: Request.Head, connectionId: ConnectionId): Future[SessionGuard[Future, String]] = {
      opened.incrementAndGet()
      Future.failed(new IllegalStateException("An absent local view must not open a guard"))
    }
    override def resume(qsid: Qsid, request: Request.Head, connectionId: ConnectionId): Option[Future[SessionGuard[Future, String]]] = {
      resumed.incrementAndGet()
      None
    }
  }

  private def decode(message: Message): Future[String] = message match {
    case TextMessage.Strict(text) => Future.successful(text)
    case TextMessage.Streamed(parts) => parts.runFold("")(_ + _)
    case BinaryMessage.Strict(bytes) => Future.successful(bytes.utf8String)
    case BinaryMessage.Streamed(parts) => parts.runFold(ByteString.empty)(_ ++ _).map(_.utf8String)
  }

  private def expectReload(control: Option[NoResumeControl], wsLoggingEnabled: Boolean = false): Unit = {
    val rebuilds = new AtomicInteger(0)
    // Guarded public WebSocket routes require an allowed Origin. These
    // callbacks do no authentication work and require no database or secrets.
    val completion = AuthenticationCompletionConfig[Future](
      policy = BrowserPolicy
        .parse("test-binding", "test-session", Set("http://localhost"), false, 60L, None)
        .toOption
        .get,
      deliver = (_, _) => Future.successful(None),
      logout = (_, _) => Future.unit
    )
    val config = SpoonbillServiceConfig[Future, String, Any](
      stateLoader = StateLoader[Future, String] { (_, _) =>
        rebuilds.incrementAndGet()
        Future.failed(new IllegalStateException("Synthetic view cannot be rebuilt"))
      },
      sessionMode = control match {
        case Some(access) => SessionMode.CustomGuard(access, Some(completion))
        case None         => SessionMode.Legacy()
      }
    )
    val cursor =
      if (control.isDefined) "__spoonbill_location=%2F"
      else "resume=1&page=34b15d4d-a152-44b2-a0db-be6b4b1f0042&seen=0"
    // A valid reference from another store cannot authorize a recovery attempt.
    val foreign = s"?$cursor&__spoonbill_render=00000000-0000-0000-0000-000000000000.1"
    def exchange(port: Int, query: String): (Int, Either[String, Seq[String]]) = {
      // Collect until the server completes. take(1) would let the client end
      // the exchange before server closure is observable.
      val receive = Flow[Message]
        .mapAsync(1)(decode)
        .completionTimeout(5.seconds)
        .toMat(Sink.seq[String])(Keep.right)
      // Keep client input open until the server sends a frame or closes. A
      // finite client source would itself trigger the server's coupled close.
      val client = Flow.fromSinkAndSourceMat(receive, Source.maybe[Message])(Keep.both)
      val (upgrade, (received, outgoing)) = Http().singleWebSocketRequest(
        WebSocketRequest(
          uri = s"ws://127.0.0.1:$port/bridge/web-socket/missing-view$query",
          extraHeaders = List(Cookie("deviceId" -> "test-device"), RawHeader("Origin", "http://localhost")),
          subprotocol = Some("json")
        ),
        client
      )
      try {
        val status = Await.result(upgrade, timeout).response.status.intValue
        val outcome = Await.result(
          received
            .map[Either[String, Seq[String]]](frames => Right(frames))
            .recover { case error => Left(error.getClass.getSimpleName) },
          timeout
        )
        (status, outcome)
      } finally {
        outgoing.trySuccess(None)
      }
    }
    val service = pekkoHttpService(config, wsLoggingEnabled = wsLoggingEnabled)
    TestHttpServer.withPort(service, timeout) { port =>
      for (query <- List("", foreign, foreign)) {
        val (status, outcome) = exchange(port, query)
        status shouldBe StatusCodes.SwitchingProtocols.intValue
        rebuilds.get() shouldBe 0
        control.foreach { probe =>
          probe.opened.get() shouldBe 0
          probe.resumed.get() shouldBe 0
        }
        withClue(s"WebSocket upgrade=$status; query=$query; received frames or terminal failure=$outcome: ") {
          outcome shouldBe Right(Seq("[1]"))
        }
      }
    }
  }

  "Missing local view over the official Pekko adapter" - {
    "sends reload when an unguarded view has no stored state (control)" in {
      expectReload(None)
    }

    "sends reload before guard recovery for a missing or foreign render" in {
      expectReload(Some(new NoResumeControl))
    }

    "sends reload when frame logging is enabled" in {
      expectReload(Some(new NoResumeControl), wsLoggingEnabled = true)
    }
  }
}
