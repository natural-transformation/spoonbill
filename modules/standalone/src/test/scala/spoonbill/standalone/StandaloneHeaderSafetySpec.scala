package spoonbill.standalone

import avocet.dsl.*
import avocet.dsl.html.*
import java.net.{InetSocketAddress, Socket, SocketAddress}
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.auth.*
import spoonbill.core.auth.{BrowserConfiguration, BrowserProviderScope, HostPrincipal}
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Stream}
import spoonbill.server.{
  buildSpoonbillService,
  HttpRequest,
  HttpResponse,
  spoonbillService,
  SpoonbillService,
  SessionMode,
  SpoonbillServiceConfig,
  StateLoader,
  WebSocketRequest,
  WebSocketResponse
}
import spoonbill.state.javaSerialization.*
import spoonbill.state.StateStorage
import spoonbill.web.Response

/**
 * Exercise request decoding, bootstrap, cookie output, and response bytes on a
 * real socket.
 */
final class StandaloneHeaderSafetySpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext = ExecutionContext.global
  private given Effect[Future]   = Effect.futureEffect

  "unsafe application response headers" should "close without emitting bytes and release the response body" in {
    val released = Promise[Unit]()
    val body = new Stream[Future, Bytes] {
      def pull(): Future[Option[Bytes]] = Future.failed(new AssertionError("Invalid response body must not be pulled"))
      def cancel(): Future[Unit]        = { released.trySuccess(()); Future.unit }
    }
    val service = new SpoonbillService[Future] {
      def http(request: HttpRequest[Future]): Future[HttpResponse[Future]] = Future.successful(
        Response(Response.Status.Ok, body, Seq("X-Unsafe" -> "value\r\nX-Spoonbill-Canary: present"), Some(1L))
      )
      def ws(request: WebSocketRequest[Future]): Future[WebSocketResponse[Future]] =
        Future.failed(new IllegalStateException("unused"))
    }
    val handler = Await.result(
      buildServer[Future, Array[Byte]](service, new InetSocketAddress("127.0.0.1", 0), gracefulShutdown = false),
      10.seconds
    )
    val socket = new Socket()
    try {
      socket.connect(handler.localAddress, 3000)
      socket.setSoTimeout(5000)
      socket.getOutputStream.write("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII))
      socket.getOutputStream.flush()
      socket.getInputStream.read() shouldBe -1
      Await.result(released.future, 3.seconds)
    } finally {
      socket.close()
      Await.result(handler.stopServingRequests(), 10.seconds)
    }
  }

  private def rawHeaders(address: SocketAddress, cookieFields: Seq[String], request: String = "GET /"): String = {
    val socket = new Socket()
    try {
      socket.connect(address, 3000)
      socket.setSoTimeout(5000)
      val cookies = cookieFields.map(value => s"Cookie: $value\r\n").mkString
      val length = if (request.startsWith("POST ")) "Content-Length: 0\r\n" else ""
      socket.getOutputStream.write(
        s"$request HTTP/1.1\r\nHost: localhost\r\n$cookies$length\r\n".getBytes(StandardCharsets.US_ASCII)
      )
      socket.getOutputStream.flush()
      val result = new StringBuilder
      while (!result.toString.endsWith("\r\n\r\n") && result.length < 16384) {
        val next = socket.getInputStream.read()
        if (next == -1) fail("Response closed before the HTTP headers completed")
        result.append(next.toChar)
      }
      result.toString
    } finally socket.close()
  }

  private def serving(service: SpoonbillService[Future])(run: SocketAddress => Unit): Unit = {
    val handler = Await.result(
      buildServer[Future, Array[Byte]](
        service, new InetSocketAddress("127.0.0.1", 0), gracefulShutdown = false
      ),
      10.seconds
    )
    try run(handler.localAddress)
    finally Await.result(handler.stopServingRequests(), 10.seconds)
  }

  private def serving(config: SpoonbillServiceConfig[Future, String, Any])(run: SocketAddress => Unit): Unit =
    Using.resource(spoonbillService(config))(pages => serving(pages.service)(run))

  "A refused render-bound transfer" should "send a complete empty 410 response over HTTP/1.1" in {
    val config = SpoonbillServiceConfig[Future, String, Any](stateLoader = StateLoader.default("public"))
    def check(address: SocketAddress): Unit = {
      val query = "?__spoonbill_render=34b15d4d-a152-44b2-a0db-be6b4b1f0042.1"
      for (route <- Seq("POST /bridge/session/form-data/1", "GET /bridge/session/file/4/download")) {
        val raw = rawHeaders(address, Seq("deviceId=device"), route + query)
        raw should startWith("HTTP/1.1 410 Gone\r\n")
        raw should include("\r\nContent-Length: 0\r\n")
        raw should endWith("\r\n\r\n")
      }
    }
    serving(config)(check)
    val storage = StateStorage.ephemeral[Future, String](16)
    serving(buildSpoonbillService(config, None, suppliedStorage = Some(storage)))(check)
  }

  Seq(false, true).foreach { guarded =>
    "standalone response headers" should s"replace unsafe device cookies through ${if (guarded) "guarded"
    else "unguarded"} bootstrap" in {
      val configuration = BrowserConfiguration.parse("headers-test", "browser",
        Set("http://localhost"),
        secureCookies = false
      ).fold(errors => throw new IllegalArgumentException(errors.map(_.message).mkString("; ")), identity)
      val provider = new InMemoryBrowserPersistence[Future, Unit, String](
        (),
        new InMemoryBrowserPersistence.Host[Unit, String] {
          def resolve(state: Unit, sessionId: UUID, now: Instant): Option[HostPrincipal[String]] = None
        },
        () => Instant.now(),
        () => UUID.randomUUID(),
        scope = configuration.scope
      )
      val browser = new BrowserAuthentication[Future, String, String](
        provider,
        BrowserPresentation(() => "public", (_, _) => true, (state, _, _) => state),
        configuration
      )
      val config = SpoonbillServiceConfig[Future, String, Any](
        sessionMode = if (guarded) SessionMode.BrowserAuth(browser.bundle()) else SessionMode.Legacy(),
        stateLoader = StateLoader.default[Future, String]("public"),
        document = state => Html(body(div(state)))
      )
      try serving(config) { address =>
        val cases = Seq(
          Seq("deviceId=canary%0D%0AX-Spoonbill-Canary%3A%20present"),
          Seq("deviceId=canary%0d%0aX-Spoonbill-Canary%3a+present"),
          Seq("deviceId=%GG"),
          Seq("deviceId=" + "x" * 129),
          Seq("deviceId=x%3BPath%3D%2Fevil"),
          Seq("deviceId=first;deviceId=second"),
          Seq("deviceId=first", "deviceId=second")
        )
        cases.foreach { cookies =>
          val raw = rawHeaders(address, cookies)
          raw should startWith("HTTP/1.1 200 ")
          raw should not include "X-Spoonbill-Canary"
          val fields = raw.split("\r\n").filter(_.startsWith("Set-Cookie: "))
          fields.count(_.startsWith("Set-Cookie: deviceId=")) shouldBe 1
          val id = fields
            .find(_.startsWith("Set-Cookie: deviceId="))
            .get
            .stripPrefix("Set-Cookie: deviceId=")
            .takeWhile(_ != ';')
          id should fullyMatch regex "[A-Za-z0-9]{16}"
          val binding = configuration.policy.bindingCookieName.value
          if (guarded) fields.count(_.startsWith(s"Set-Cookie: $binding=")) shouldBe 1
        }
        val valid = rawHeaders(address, Seq("deviceId=custom_0123-UUID.id"))
        valid should startWith("HTTP/1.1 200 ")
        valid should include("Set-Cookie: deviceId=custom_0123-UUID.id;")
      } finally Await.result(browser.close(), 10.seconds)
    }
  }
}
