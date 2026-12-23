package spoonbill.standalone

import java.net.InetSocketAddress
import spoonbill.core.auth.BrowserPolicy
import java.net.URI
import java.net.http.{HttpClient, WebSocket}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.{CompletableFuture, CopyOnWriteArrayList, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using
import spoonbill.Qsid
import spoonbill.effect.Effect
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.server.{
  AuthenticationCompletionConfig,
  buildSpoonbillService,
  SessionAccessControl,
  SessionGuard,
  spoonbillService,
  SessionMode,
  SpoonbillServiceConfig,
  StateLoader
}
import spoonbill.state.StateStorage
import spoonbill.state.javaSerialization.*
import spoonbill.web.Request

/** Delivery and closure at the standalone socket, not only in a core stream. */
final class StandaloneMissingViewReloadSpec extends AnyFlatSpec with Matchers {
  private implicit val effect: Effect[Future] = Effect.futureEffect
  private implicit val ec: ExecutionContext = ExecutionContext.global
  private val timeout = 10.seconds

  private final class NoResumeControl extends SessionAccessControl[Future, String] {
    val opened = new AtomicInteger(0)
    val resumed = new AtomicInteger(0)
    def authorizeHttp(request: Request.Head, state: String): Future[Unit] = Future.unit
    def open(qsid: Qsid, request: Request.Head, connectionId: ConnectionId): Future[SessionGuard[Future, String]] = {
      opened.incrementAndGet()
      Future.failed(new IllegalStateException("An absent local view must not open a guard"))
    }
    override def resume(
      qsid: Qsid,
      request: Request.Head,
      connectionId: ConnectionId
    ): Option[Future[SessionGuard[Future, String]]] = {
      resumed.incrementAndGet()
      None
    }
  }

  private def expectReload(control: Option[NoResumeControl], keyOnly: Boolean): Unit = Using.Manager { resources =>
    val rebuilds = new AtomicInteger(0)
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
    val service = if (keyOnly) {
      val storage = StateStorage.ephemeral[Future, String](16)
      buildSpoonbillService(config, None, suppliedStorage = Some(storage))
    } else resources(spoonbillService(config)).service
    // Send a well-formed reference from a different store. Only unguarded
    // owned sockets also carry the browser's resumable cursor.
    val reference = "?__spoonbill_render=34b15d4d-a152-44b2-a0db-be6b4b1f0042.1"
    val query = if (keyOnly) "" else if (control.isDefined) reference
      else reference + "&page=97ad7d0d-b6f5-4e1f-b620-a75c6f82ede9&seen=0&resume=1"
    val handler = Await.result(
      buildServer[Future, Array[Byte]](
        service,
        new InetSocketAddress("127.0.0.1", 0),
        None,
        gracefulShutdown = false
      ),
      timeout
    )
    val port = handler.localAddress.asInstanceOf[InetSocketAddress].getPort
    val frames = new CopyOnWriteArrayList[String]()
    val done = new CompletableFuture[Unit]()
    val listener = new WebSocket.Listener {
      override def onOpen(webSocket: WebSocket): Unit =
        webSocket.request(1)
      override def onBinary(webSocket: WebSocket, data: ByteBuffer, last: Boolean): java.util.concurrent.CompletionStage[?] = {
        val bytes = new Array[Byte](data.remaining())
        data.get(bytes)
        frames.add(new String(bytes, StandardCharsets.UTF_8))
        webSocket.request(1)
        null
      }
      override def onClose(webSocket: WebSocket, statusCode: Int, reason: String): java.util.concurrent.CompletionStage[?] = {
        done.complete(())
        null
      }
      override def onError(webSocket: WebSocket, error: Throwable): Unit =
        done.completeExceptionally(error)
    }
    val client = HttpClient.newHttpClient()
    try {
      client
        .newWebSocketBuilder()
        .header("Cookie", "deviceId=test-device")
        .header("Origin", "http://localhost")
        .subprotocols("json")
        .buildAsync(URI.create(s"ws://127.0.0.1:$port/bridge/web-socket/missing-view$query"), listener)
        .join()
      done.get(8, TimeUnit.SECONDS)
      frames.asScala.toList shouldBe List("[1]")
      // An attach never builds a state, so the state loader is not called.
      rebuilds.get() shouldBe 0
      control.foreach { probe =>
        probe.opened.get() shouldBe 0
        probe.resumed.get() shouldBe (if (keyOnly) 1 else 0)
      }
    } finally {
      Await.result(handler.stopServingRequests(), timeout)
      client.close()
    }
  }.get

  "The default standalone service" should "send reload and close for an unknown render" in {
    expectReload(None, keyOnly = false)
  }

  it should "reject an unknown render before consulting a custom guard" in {
    expectReload(Some(new NoResumeControl), keyOnly = false)
  }

  "A key-only socket" should "send reload and close when the stored state is missing" in {
    expectReload(None, keyOnly = true)
  }

  it should "send reload and close when guarded recovery declines the view" in {
    expectReload(Some(new NoResumeControl), keyOnly = true)
  }
}
