package spoonbill.server.internal.services

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import spoonbill.core.security.{DeviceId, SessionId}
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Stream}
import spoonbill.server.{spoonbillService, HttpResponse, SpoonbillServiceConfig, StateLoader, WebSocketRequest}
import spoonbill.server.internal.BadRequestException
import spoonbill.state.IdGenerator
import spoonbill.state.javaSerialization.*
import spoonbill.web.{PathAndQuery, Request, Response}

final class DeviceIdSpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext = ExecutionContext.global
  private given Effect[Future]   = Effect.futureEffect

  private def init(rawCookie: Option[String], generated: String = "replacement-device"): String = {
    // The cast stands for a generator that bypasses the id type, as Java code can: only a
    // missing id passes it, since an id is a class, not a String.
    val generator = new IdGenerator[Future] {
      def generateDeviceId()(implicit F: Effect[Future]): Future[DeviceId] =
        Future.successful(DeviceId.fromString(generated).getOrElse(generated.asInstanceOf[DeviceId]))
      def generateSessionId()(implicit F: Effect[Future]): Future[SessionId] =
        Future.successful(SessionId.fromString("session").get)
    }
    val config = SpoonbillServiceConfig[Future, String, Any](
      stateLoader = StateLoader.default[Future, String]("state"),
      idGenerator = generator
    )
    val service = new SessionsService(config, new PageService(config))
    val request = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, (), rawCookie)
    Await.result(service.initSession(request), 3.seconds).deviceId.value
  }

  "device IDs" should "accept existing UUIDs, base64url IDs, and bounded custom generators" in {
    Seq("e83efb64-cb57-4185-8e55-1fa86d80c7de", "aB_09-.~", "x" * 128).foreach { id =>
      init(Some("deviceId=" + id)) shouldBe id
      init(None, id) shouldBe id
    }
  }

  it should "replace malformed, ambiguous, oversized, and unsafe input" in {
    Seq(
      "",
      "%",
      "%GG",
      "%0d%0AX-Canary%3a+yes",
      "x%3By",
      "x+y",
      "x%2Fy",
      "x" * 129,
      "first;deviceId=second",
      "first;%64eviceId=second"
    ).foreach { value =>
      init(Some("deviceId=" + value)) shouldBe "replacement-device"
    }
  }

  it should "fail invalid custom generator output before initializing state" in {
    intercept[IllegalArgumentException](init(None, null))
    Seq("", "x\r\nX-Canary: yes", "x/y", "ü", "x" * 129).foreach { id =>
      DeviceId.fromString(id) shouldBe None
      a[ClassCastException] should be thrownBy init(None, id)
    }
  }

  it should "refuse default generator lengths that no id may have" in {
    IdGenerator.default[Future](deviceIdLength = 128, sessionIdLength = 60)
    Seq(0 -> 8, 129 -> 8, 16 -> 0, 16 -> 61).foreach { case (device, session) =>
      intercept[IllegalArgumentException](IdGenerator.default[Future](device, session))
    }
  }

  it should "treat invalid device IDs as absent on device-bound transport routes" in {
    scala.util.Using.resource(spoonbillService(
      SpoonbillServiceConfig[Future, String, Any](
        stateLoader = StateLoader.default[Future, String]("state")
      )
    )) { owner =>
      val service = owner.service
      Seq("x%0d%0a", "x%3By", "x" * 129).foreach { value =>
        val request = Request(
          Request.Method.Get,
          PathAndQuery.fromString("/bridge/long-polling/session/subscribe"),
          Nil,
          None,
          Stream.empty[Future, Bytes],
          Some("deviceId=" + value)
        )
        Await.result(service.http(request), 3.seconds).status.code shouldBe 404
        val websocket =
          WebSocketRequest(request.copy(pq = PathAndQuery.fromString("/bridge/web-socket/session")), Seq("json"))
        intercept[BadRequestException](Await.result(service.ws(websocket), 3.seconds))
      }
    }
  }

  "session IDs" should "route only valid IDs on the seven session routes" in {
    // A request that matches no session route reaches the application's own
    // handler, which answers 299 here; a session route answers anything else.
    scala.util.Using.resource(spoonbillService(
      SpoonbillServiceConfig[Future, String, Any](
        stateLoader = StateLoader.default[Future, String]("state"),
        http = { case _ => HttpResponse[Future](Response.Status(299, "Unrouted"), Nil) }
      )
    )) { owner =>
      val service = owner.service
      val routes = Seq(
        "/bridge/long-polling/<id>/publish",
        "/bridge/long-polling/<id>/subscribe",
        "/bridge/<id>/form-data/descriptor",
        "/bridge/<id>/file/descriptor/info",
        "/bridge/<id>/file/descriptor/name",
        "/bridge/<id>/file/descriptor"
      )
      def status(route: String, session: String): Int = {
        val request = Request(
          Request.Method.Post,
          PathAndQuery.fromString(route.replace("<id>", session)),
          Nil,
          None,
          Stream.empty[Future, Bytes],
          Some("deviceId=device")
        )
        // A session route may also fail for a session that does not exist.
        Await.result(service.http(request).map(_.status.code).recover { case _ => 500 }, 3.seconds)
      }
      def websocketRouted(session: String): Boolean = {
        val request = Request(
          Request.Method.Get,
          PathAndQuery.fromString(s"/bridge/web-socket/$session"),
          Nil,
          None,
          Stream.empty[Future, Bytes],
          Some("deviceId=device")
        )
        Await.ready(service.ws(WebSocketRequest(request, Seq("json"))), 3.seconds).value.get match {
          case scala.util.Failure(error: BadRequestException) => !error.getMessage.startsWith("Malformed request")
          case _                                              => true
        }
      }
      Seq("missing", "x" * 60, "aB_09-.~", "...").foreach { session =>
        routes.foreach(route => status(route, session) should not be 299)
        websocketRouted(session) shouldBe true
      }
      Seq(".", "..", "x" * 61, "x!y", "x%20y", "%C3%BC").foreach { session =>
        routes.foreach(route => status(route, session) shouldBe 299)
        websocketRouted(session) shouldBe false
      }
    }
  }
}
