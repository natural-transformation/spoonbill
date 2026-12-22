/*
 * Copyright 2017-2020 Aleksey Fomkin
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package spoonbill.pekko

import spoonbill.Context
import spoonbill.data.{Bytes, BytesLike}
import spoonbill.effect.{Reporter, Stream as SpoonbillStream}
import spoonbill.server.{SpoonbillServiceConfig, StateLoader}
import spoonbill.state.javaSerialization.*
import spoonbill.web.{PathAndQuery, Response}
import avocet.dsl.*
import avocet.dsl.html.*
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.model.*
import org.apache.pekko.http.scaladsl.model.{headers => pekkoHeaders}
import org.apache.pekko.http.scaladsl.model.ws.*
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.*
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Seconds, Span}

import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*

/**
 * End-to-end integration tests for Pekko HTTP WebSocket support.
 * These tests verify that the Spoonbill service properly handles WebSocket connections.
 */
final class PekkoHttpIntegrationSpec extends AnyFreeSpec with Matchers with ScalaFutures with BeforeAndAfterAll {

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(10, Seconds), interval = Span(1, Seconds))

  implicit val system: ActorSystem        = ActorSystem("test-system")
  implicit val materializer: Materializer = Materializer(system)
  implicit val ec: ExecutionContext       = system.dispatcher

  private val ctx = Context[Future, String, Any]
  import ctx.*

  private val silentReporter: Reporter = new Reporter {
    def error(message: String, cause: Throwable): Unit                     = ()
    def error(message: String): Unit                                       = ()
    def warning(message: String, cause: Throwable): Unit                   = ()
    def warning(message: String): Unit                                     = ()
    def info(message: String): Unit                                        = ()
    def debug(message: String): Unit                                       = ()
    def debug(message: String, arg1: Any): Unit                            = ()
    def debug(message: String, arg1: Any, arg2: Any): Unit                 = ()
    def debug(message: String, arg1: Any, arg2: Any, arg3: Any): Unit      = ()
  }

  private val simpleDocument: ctx.Render = { state =>
    optimize {
      Html(
        body(
          div(s"State: $state"),
          button(
            "Click me",
            event("click")(access => access.transition(_ => "clicked"))
          )
        )
      )
    }
  }

  private val simpleConfig = SpoonbillServiceConfig[Future, String, Any](
    stateLoader = StateLoader.default("initial"),
    rootPath = PathAndQuery.Root,
    document = simpleDocument,
    reporter = silentReporter
  )

  private def withServer[A](config: SpoonbillServiceConfig[Future, String, Any])(check: Int => Future[A]): A =
    TestHttpServer.withPort(pekkoHttpService(config), 10.seconds, "localhost")(port => check(port).futureValue)

  private def socketUri(port: Int, html: String): String = {
    val sessionId = extractSessionId(html).get
    val render = "render:'([^']+)'".r.findFirstMatchIn(html).getOrElse(fail("Missing render reference")).group(1)
    val page = java.util.UUID.randomUUID()
    s"ws://localhost:$port/bridge/web-socket/$sessionId?resume=1&page=$page&seen=0&__spoonbill_render=$render"
  }

  private def decode(message: Message): Future[String] = message match {
    case TextMessage.Strict(text)       => Future.successful(text)
    case TextMessage.Streamed(stream)   => stream.runFold("")(_ + _)
    case BinaryMessage.Strict(data)     => Future.successful(data.utf8String)
    case BinaryMessage.Streamed(stream) =>
      stream.runFold(org.apache.pekko.util.ByteString.empty)(_ ++ _).map(_.utf8String)
  }

  private val sessionIdRegex = "window\\['kfg'\\]=\\{sid:'([^']+)'".r
  private val deviceIdRegex  = "deviceId=([^;]+)".r

  private def extractSessionId(html: String): Option[String] =
    sessionIdRegex.findFirstMatchIn(html).map(_.group(1))

  private def extractDeviceId(headers: Seq[HttpHeader]): Option[String] =
    headers
      .find(_.lowercaseName() == "set-cookie")
      .flatMap(h => deviceIdRegex.findFirstMatchIn(h.value()).map(_.group(1)))

  override def afterAll(): Unit = {
    Await.result(system.terminate(), 10.seconds)
    super.afterAll()
  }

  "PekkoHttpService" - {

    "should serve the root page with session information" in {
      def result(port: Int) = for {
        response <- Http().singleRequest(HttpRequest(uri = s"http://localhost:$port/"))
        body     <- response.entity.toStrict(5.seconds).map(_.data.utf8String)
      } yield (response.status, body)

      val (status, body) = withServer(simpleConfig)(result)

      status shouldBe StatusCodes.OK
      body should include("State: initial")
      extractSessionId(body) should not be empty
      body should include("render:'")
    }

    "should stream request and response bodies" in {
      val streamConfig = simpleConfig.copy(
        http = {
          case request if request.pq == PathAndQuery.fromString("/stream-read") =>
            for {
              body <- request.body.fold(Bytes.empty)(_ ++ _)
              responseBody <- SpoonbillStream(
                                BytesLike[Bytes].utf8(body.asUtf8String.toUpperCase)
                              ).mat[Future]()
            } yield Response(
              status = Response.Status.Ok,
              body = responseBody,
              headers = Seq("content-type" -> "text/plain"),
              contentLength = None
            )
          case request if request.pq == PathAndQuery.fromString("/stream-write") =>
            SpoonbillStream
              .emits(
                List("hello ", "from ", "response")
                  .map(BytesLike[Bytes].utf8)
              )
              .mat[Future]()
              .map { body =>
                Response(
                  status = Response.Status.Ok,
                  body = body,
                  headers = Seq("content-type" -> "text/plain"),
                  contentLength = None
                )
              }
        }
      )
      val requestEntity = HttpEntity(
        ContentTypes.`text/plain(UTF-8)`,
        Source(List("hello ", "from ", "stream").map(org.apache.pekko.util.ByteString(_)))
      )
      def result(port: Int) = for {
        readResponse <- Http().singleRequest(
                          HttpRequest(
                            method = HttpMethods.POST,
                            uri = s"http://localhost:$port/stream-read",
                            entity = requestEntity
                          )
                        )
        readBody <- readResponse.entity.dataBytes.runFold(Vector.empty[String])(_ :+ _.utf8String)
        writeResponse <- Http().singleRequest(HttpRequest(uri = s"http://localhost:$port/stream-write"))
        writeBody     <- writeResponse.entity.dataBytes.runFold(Vector.empty[String])(_ :+ _.utf8String)
      } yield (readResponse.status, readBody, writeResponse.status, writeBody)

      val (readStatus, readBody, writeStatus, writeBody) = withServer(streamConfig)(result)

      readStatus shouldBe StatusCodes.OK
      readBody.mkString shouldBe "HELLO FROM STREAM"
      writeStatus shouldBe StatusCodes.OK
      writeBody.mkString shouldBe "hello from response"
    }

    "should establish WebSocket connection and receive server frames" in {
      def result(port: Int) = for {
        // Step 1: Get session ID and device ID from the initial page
        response <- Http().singleRequest(HttpRequest(uri = s"http://localhost:$port/"))
        body     <- response.entity.toStrict(5.seconds).map(_.data.utf8String)
        deviceId  = extractDeviceId(response.headers.toSeq).get

        // Step 2: Create WebSocket connection
        receivedMessage = Promise[String]()
        sentResponse    = Promise[Unit]()

        // WebSocket flow: receive first message, send heartbeat response, complete
        wsFlow = Flow[Message]
                   .take(1)
                   .mapAsync(1)(decode)
                   .map { msg =>
                     receivedMessage.success(msg)
                     // Send heartbeat callback: JSON array [CallbackType.Heartbeat]
                     TextMessage("[6]")
                   }
                   .watchTermination { (_, done) =>
                     done.foreach(_ => sentResponse.trySuccess(()))
                     done
                   }

        wsRequest = WebSocketRequest(
                      uri = socketUri(port, body),
                      extraHeaders = List(
                        pekkoHeaders.Cookie("deviceId" -> deviceId),
                        pekkoHeaders.RawHeader("Sec-WebSocket-Protocol", "json")
                      ),
                      subprotocol = Some("json")
                    )

        wsResult = Http().singleWebSocketRequest(wsRequest, wsFlow)
        upgrade <- wsResult._1

        // Wait for message to be received
        message <- receivedMessage.future
      } yield (upgrade.response.status, message)

      val (status, message) = withServer(simpleConfig)(result)

      // WebSocket upgrade should succeed
      status shouldBe StatusCodes.SwitchingProtocols

      message shouldBe "@0" // The socket acknowledges the initial replay cursor.
    }

    "should support bidirectional WebSocket communication" in {
      def result(port: Int) = for {
        // Get session
        response <- Http().singleRequest(HttpRequest(uri = s"http://localhost:$port/"))
        body     <- response.entity.toStrict(5.seconds).map(_.data.utf8String)
        deviceId  = extractDeviceId(response.headers.toSeq).get

        // Wait for the cursor acknowledgement and the first application frame.
        receivedMessages = scala.collection.mutable.ListBuffer[String]()
        firstFrame       = Promise[Unit]()

        // WebSocket flow: collect messages, send heartbeat after first message
        wsFlow = Flow[Message]
                   .mapAsync(1)(decode)
                   .take(2) // Take up to 2 messages then complete
                   .map { text =>
                     receivedMessages += text
                     if (receivedMessages.size == 2) firstFrame.success(())
                     // Send heartbeat response
                     TextMessage("[6]")
                   }

        wsRequest = WebSocketRequest(
                      uri = socketUri(port, body),
                      extraHeaders = List(
                        pekkoHeaders.Cookie("deviceId" -> deviceId),
                        pekkoHeaders.RawHeader("Sec-WebSocket-Protocol", "json")
                      ),
                      subprotocol = Some("json")
                    )

        wsResult = Http().singleWebSocketRequest(wsRequest, wsFlow)
        upgrade <- wsResult._1

        _ <- firstFrame.future
      } yield (upgrade.response.status, receivedMessages.toList)

      val (status, messages) = withServer(simpleConfig)(result)

      status shouldBe StatusCodes.SwitchingProtocols
      messages.head shouldBe "@0"
      messages(1) should startWith("1:0:")
    }

    "should reject WebSocket connections with unsupported protocols" in {
      def result(port: Int) = for {
        // Get session first
        response <- Http().singleRequest(HttpRequest(uri = s"http://localhost:$port/"))
        body     <- response.entity.toStrict(5.seconds).map(_.data.utf8String)
        deviceId  = extractDeviceId(response.headers.toSeq).get

        // Try to connect with unsupported protocol
        wsFlow = Flow[Message].map(identity)

        wsRequest = WebSocketRequest(
                      uri = socketUri(port, body),
                      extraHeaders = List(
                        pekkoHeaders.Cookie("deviceId" -> deviceId),
                        pekkoHeaders.RawHeader("Sec-WebSocket-Protocol", "unsupported-protocol")
                      ),
                      subprotocol = Some("unsupported-protocol")
                    )

        wsResult = Http().singleWebSocketRequest(wsRequest, wsFlow)
        upgrade <- wsResult._1
      } yield upgrade.response.status

      val status = withServer(simpleConfig)(result)

      // Should reject with BadRequest since protocol is not supported
      status shouldBe StatusCodes.BadRequest
    }
  }
}
