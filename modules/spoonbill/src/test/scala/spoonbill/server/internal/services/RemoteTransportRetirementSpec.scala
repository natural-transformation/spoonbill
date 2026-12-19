package spoonbill.server.internal.services

import avocet.dsl.*
import avocet.dsl.html.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.{Context, Extension, SystemPropertyFixture}
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Queue, Stream}
import spoonbill.internal.TimerTestSupport.Reports
import spoonbill.server.{DeflateCompressionService, HttpResponse, SpoonbillServiceConfig, WebSocketRequest, WebSocketResponse}
import spoonbill.state.ownership.{RemoteServiceFixture, StateRepository}
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.web.{PathAndQuery, Request}

final class RemoteTransportRetirementSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future] = Effect.futureEffect
  private given ExecutionContext = ExecutionContext.global
  private def await[A](future: Future[A]): A = Await.result(future, 10.seconds)
  private def text(response: HttpResponse[Future]): String = await(response.body.fold(Bytes.empty)(_ ++ _)).asUtf8String

  private final class Page(f: RemoteServiceFixture, codec: Option[DeflateCompressionService[Future]]) {
    private val db = f.client
    // Let an exact release win between write admission and commit. The
    // store itself rejects the edit while the service's epoch stays live.
    private val pages = new StateRepository[Future] {
      export db.{limits, read, commit, cancel, resolve, expiredCandidates}
      def admit(command: Command) = command match {
        case Command.Write(owner, _, _, _) =>
          for {
            write <- db.admit(command)
            release <- db.admit(Command.Release(owner, Retention.Discard))
            result <- db.commit(release.toOption.get)
          } yield {
            result shouldBe Result.Released
            write
          }
        case _ => db.admit(command)
      }
    }

    private val access = Promise[Context.BaseAccess[Future, Int, Unit]]()
    private val destroyed = Promise[Int]()
    private val config = SpoonbillServiceConfig[Future, Int, Unit](
      stateLoader = (_, _) => Future.successful(7),
      document = n => Html(body(p(s"count $n"))),
      sessionIdleTimeout = 10.minutes,
      webSocketCompressionEnabled = codec.isDefined,
      compressionSupport = codec,
      reporter = new Reports,
      extensions = List(Extension[Future, Int, Unit]("view") { view =>
        access.success(view)
        Future.successful(Extension.Handlers[Future, Int, Unit](
          onDestroy = state => { destroyed.success(state); Future.unit }
        ))
      })
    )
    private val host = f.open(config, pages)
    await(host.registration)

    private def request(path: String, input: Stream[Future, Bytes] = Stream.empty[Future, Bytes]) =
      Request(Request.Method.Get, PathAndQuery.fromString(path), Nil, None, input, Some("deviceId=device"))

    private val html = text(await(host.service.http(request("/"))))
    private def field(name: String) = s"$name:'([^']+)'".r.findFirstMatchIn(html).getOrElse(fail(s"Missing $name")).group(1)
    private val session = field("sid")
    private val query = s"page=34b15d4d-a152-44b2-a0db-be6b4b1f0042&seen=0&__spoonbill_render=${field("render")}"

    def poll(): HttpResponse[Future] =
      await(host.service.http(request(s"/bridge/long-polling/$session/subscribe?$query")))

    def socket(attempt: Int)(check: WebSocketResponse[Future] => Unit): Unit = {
      val input = Queue[Future, Bytes]()
      val path = s"/bridge/web-socket/$session?$query&resume=$attempt"
      val protocol = if (codec.isDefined) "json-deflate" else "json"
      val response = await(host.service.ws(WebSocketRequest(request(path, input.stream), Seq(protocol))))
      try check(response)
      finally await(response.release())
    }

    def expectReload(): Unit = socket(2) { socket =>
      socket shouldBe a[WebSocketResponse.SendThenClose[?]]
      pull(socket) shouldBe "[1]"
      await(socket.output.pull()) shouldBe None
    }

    def loseOwner(): Unit = {
      destroyed.isCompleted shouldBe false
      val failure = intercept[StateRepository.Rejected](await(await(access.future).transitionForce(_ + 1)))
      failure.reason shouldBe Rejection.Lost
    }

    def expectRetired(): Unit = {
      await(destroyed.future) shouldBe 7
      host.termination.isCompleted shouldBe false
    }
  }

  private def pull(socket: WebSocketResponse[Future]): String =
    await(socket.output.pull()).getOrElse(fail("Socket ended unexpectedly")).asUtf8String

  private def withPage(codec: Option[DeflateCompressionService[Future]] = None)(test: Page => Unit): Unit =
    SystemPropertyFixture.withSystemProperty("spoonbill.dev", "false") {
      val fixture = new RemoteServiceFixture
      try test(new Page(fixture, codec))
      finally fixture.close()
    }

  "Remote owner loss" should "retire a disconnected socket before any reconnect or idle timeout" in withPage() { page =>
    page.socket(1) { live =>
      pull(live) shouldBe "@0"
      pull(live) should startWith("1:0:")
    }
    page.loseOwner()
    page.expectRetired()
    page.expectReload()
  }

  it should "retire between polls and fence an already selected response body" in withPage() { page =>
    val selected = page.poll()
    selected.header("spoonbill-frame") shouldBe Some("1")
    page.loseOwner()
    page.expectRetired()
    await(selected.body.pull().failed) shouldBe SessionsService.MissingLocalView
    val retry = page.poll()
    retry.header("spoonbill-frame") shouldBe None
    text(retry) shouldBe "[1]"
  }

  it should "drop a socket frame still encoding at retirement and reload the next attempt at cursor zero" in {
    val entered = Promise[String]()
    val finish = Promise[Bytes]()
    val codec = DeflateCompressionService[Future](
      bytes => Future.successful(bytes.asUtf8String),
      message =>
        if (message.startsWith("1:")) { entered.success(message); finish.future }
        else Future.successful(Bytes.wrap(message.getBytes("UTF-8")))
    )
    withPage(Some(codec)) { page =>
      page.socket(1) { live =>
        pull(live) shouldBe "@0"
        val pending = live.output.pull()
        val frame = await(entered.future)
        try page.loseOwner()
        finally finish.success(Bytes.wrap(frame.getBytes("UTF-8")))
        await(pending) shouldBe None
      }
      page.expectReload()
      page.expectRetired()
    }
  }
}
