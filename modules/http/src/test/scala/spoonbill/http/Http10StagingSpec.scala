package spoonbill.http

import java.io.IOException
import java.net.{InetSocketAddress, Socket}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.{CancellationException, ConcurrentLinkedQueue, TimeoutException}
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.funsuite.AnyFunSuite
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.effect.Stream
import spoonbill.web.Response

final class Http10StagingSpec extends AnyFunSuite {
  private def await[A](future: Future[A]): A = Await.result(future, 10.seconds)
  private def data(n: Int) = ByteBuffer.wrap(Array.tabulate[Byte](n)(_.toByte))

  test("a listener charges actual page capacity and the tail copy until the write finishes") {
    val pool = new Http10Staging(16384)
    val first = pool.newBuffer()
    val second = pool.newBuffer()
    first.append(data(3), 4096)
    assert(pool.available == 12288)
    first.seal()
    assert(pool.available == 12285)
    assert(first.next().get.sameElements(data(3).array()))
    intercept[CancellationException](first.append(data(1), 4096))
    second.append(data(8192), 8192)
    second.seal()
    assert(pool.available == 4093)
    val third = pool.newBuffer()
    intercept[IOException](third.append(data(4096), 4096))
    assert(pool.available == 4093)
    first.release()
    first.release()
    assert(pool.available == 8192)
    intercept[CancellationException](first.append(data(1), 4096))
    second.release()
    third.release()
    assert(pool.available == 16384)
  }

  test("a final partial page cannot be copied on credit already held by a different response") {
    val pool = new Http10Staging(8192)
    val first = pool.newBuffer()
    val second = pool.newBuffer()
    first.append(data(4096), 4096)
    second.append(data(3000), 4096)
    intercept[IOException](second.seal())
    assert(pool.available == 0)
    second.release()
    first.release()
    assert(pool.available == 8192)
  }

  test("a deadline returns the whole reservation even if the outstanding pull resumes much later") {
    val pool = new Http10Staging(8192)
    val first = pool.newBuffer()
    val entered = Promise[Unit]()
    val late = Promise[Option[Array[Byte]]]()
    val source = new Stream[Future, Array[Byte]] {
      var index = 0
      def pull(): Future[Option[Array[Byte]]] = {
        index += 1
        if (index == 1) Future.successful(Some(data(4096).array()))
        else { entered.success(()); late.future }
      }
      def cancel(): Future[Unit] = Future.unit
    }
    val waiting = Http10Response.prepare(source, 8192, 1.second, _ => () => (), first)
    await(entered.future)
    assert(pool.available == 4096)
    val rejected = await(waiting.failed)
    assert(rejected.getCause.isInstanceOf[TimeoutException])
    assert(rejected.getCause.getMessage.contains("http10ResponseTimeout"))
    assert(pool.available == 8192)
    val next = pool.newBuffer()
    next.append(data(4096), 4096)
    late.success(Some(data(4096).array()))
    intercept[CancellationException](first.append(data(1), 4096))
    assert(pool.available == 4096)
    next.release()
    assert(pool.available == 8192)
  }

  test("release racing page growth cannot strand or double-count any listener credit") {
    given ExecutionContext = ExecutionContext.global
    val pool = new Http10Staging(72000)
    val transfers = List.fill(3000) {
      val buffer = pool.newBuffer()
      val producer = Future {
        try {
          buffer.append(data(8), 16)
          buffer.seal()
        } catch { case _: CancellationException => () }
      }
      val timeout = Future { buffer.release(); buffer.release() }
      producer.zip(timeout)
    }
    await(Future.sequence(transfers))
    assert(pool.available == 72000)
  }

  test("unread responses share one listener budget until the last write, bypassed by HTTP/1.1 and sized output") {
    val errors = new ConcurrentLinkedQueue[Throwable]()
    given ExecutionContext = ExecutionContext.fromExecutor(ExecutionContext.global, errors.add(_))
    val offered = new AtomicInteger
    val size = 8 * 1024 * 1024
    val page = data(65536).array()
    val server = await(HttpServer[Future, Array[Byte]](new InetSocketAddress("127.0.0.1", 0),
      maxHttp10StagingBytes = size.toLong, maxConnections = 32) { request =>
      val fixed = request.pq.mkString == "/fixed"
      val large = request.pq.mkString == "/large"
      val source = new Stream[Future, Array[Byte]] {
        var index = 0
        def pull(): Future[Option[Array[Byte]]] = {
          index += 1
          if (large) Future.successful(Option.when(index <= size / page.length)(page))
          else Future.successful(Option.when(index == 1)("ok".getBytes(US_ASCII)))
        }
        def cancel(): Future[Unit] = { offered.incrementAndGet(); Future.unit }
      }
      Future.successful(Response(Response.Status.Ok, source, Nil, Option.when(fixed)(2L)))
    })

    def request[A](path: String, version: String = "1.0")(check: Socket => A): A = Using.resource(new Socket()) { s =>
      s.setReceiveBufferSize(8192)
      s.setSoTimeout(10000)
      s.connect(server.localAddress, 3000)
      s.getOutputStream.write(s"GET /$path HTTP/$version\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(US_ASCII))
      check(s)
    }
    def get(path: String, version: String = "1.0") =
      request(path, version)(s => new String(s.getInputStream.readAllBytes(), US_ASCII))
    val rejected = "HTTP/1.0 500 Internal Server Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
    try {
      request("large") { slow =>
        assert(new String(slow.getInputStream.readNBytes(12), US_ASCII) == "HTTP/1.0 200")
        assert(get("small") == rejected)
        assert(get("small", "1.1").startsWith("HTTP/1.1 200"))
        assert(get("fixed").endsWith("\r\n\r\nok"))
        val tail = slow.getInputStream.readAllBytes()
        assert(tail.length > size && tail.takeRight(page.length).sameElements(page))
      }
      assert(get("small").endsWith("\r\n\r\nok"))
      assert(errors.size() == 1 && errors.element().getMessage.contains("maxHttp10StagingBytes"))
      assert(offered.get() == 1)
    } finally await(server.stopServingRequests())
  }
}
