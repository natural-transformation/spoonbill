package spoonbill.server.internal.services

import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.Future
import scala.concurrent.duration.*
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Queue}
import spoonbill.server.WebSocketResponse
import spoonbill.web.{PathAndQuery, Request}

class WebSocketResumeSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future] = Effect.futureEffect

  private final class Server {
    val f    = new LongPollingFixture()
    val page = f.render()

    def run[A](value: Future[A]): A = {
      f.worker.drain()
      LongPollingFixture.await(value)
    }

    final class Socket(attempt: Long, seen: Long, id: UUID = page.id) {
      val input = Queue[Future, Bytes]()
      private val path = PathAndQuery.fromString(s"/bridge/web-socket/x?resume=$attempt&page=$id&seen=$seen")
      private val request = Request(Request.Method.Get, path, Nil, None, ())
      val response = run(f.messaging.webSocketMessaging(page.qsid, request, input.stream, Seq("json")))
      def send(text: String): Unit = run(input.enqueue(Bytes.wrap(text.getBytes("UTF-8"))))
      def pull(): String = run(response.output.pull()).getOrElse(fail("Socket ended unexpectedly")).asUtf8String
      def release(): Unit = run(response.release())
      def reload(): Unit = {
        response shouldBe a[WebSocketResponse.SendThenClose[?]]
        pull() shouldBe "[1]"
        run(response.output.pull()) shouldBe None
        release()
      }
    }
  }

  "An unguarded WebSocket" should "continue the same view and replay only its unconfirmed suffix" in {
    val server = new Server
    import server.*
    val first = new Socket(1, 0)
    val view = f.view(page)
    first.pull() shouldBe "@0"
    first.pull() should startWith("1:0:[17,")
    first.send("@1")
    val missed = first.pull()
    missed should startWith("2:0:[2,")
    first.release()
    f.advance(2.seconds)
    f.view(page) should be theSameInstanceAs view
    val second = new Socket(2, 1)
    second.pull() shouldBe "@1"
    second.pull() shouldBe missed
    second.send("@2")
    second.send("[6]")
    second.pull() shouldBe "3:0:[16]"
    second.release()
    f.advance(11.seconds)
    f.hasView(page) shouldBe false
    new Socket(3, 2).reload()
    new Socket(1, 0).reload()
  }

  it should "keep a replacement alive when an old socket arrives late or closes" in {
    val server = new Server
    import server.*
    val first = new Socket(1, 0)
    first.pull() shouldBe "@0"
    val frame = first.pull()
    val current = new Socket(3, 0)
    current.pull() shouldBe "@0"
    new Socket(2, 0).reload()
    new Socket(4, 0, UUID.randomUUID()).reload()
    new Socket(4, 77).reload()
    first.release()
    current.pull() shouldBe frame
    current.send("@1")
    new Socket(5, 0).reload()
    current.pull() should startWith("2:0:")
    current.release()
    f.advance(11.seconds)
    f.hasView(page) shouldBe false
  }

  it should "never let a reconnect or an invalid first cursor claim a fresh page" in {
    val server = new Server
    import server.*
    new Socket(2, 0).reload()
    new Socket(1, 1).reload()
    new Socket(0, 0).reload()
    f.hasView(page) shouldBe false
    val socket = new Socket(1, 0)
    socket.pull() shouldBe "@0"
    socket.release()
    f.advance(11.seconds)
    f.hasView(page) shouldBe false
  }
}
