package zio.http.netty.server

import io.netty.channel.{ChannelHandlerContext, ChannelOutboundHandlerAdapter, ChannelPromise}
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.handler.codec.http.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Executor, Exit, Runtime, Task, Unsafe, ZIO}
import zio.http.{Body, Handler, Response, Routes, Server}
import zio.stream.ZStream

import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.ExecutionContext

final class ResponseReadAdmissionSpec extends AnyFlatSpec with Matchers {
  // Keep the fiber and the embedded event loop on the test thread.
  private val runtime = Unsafe.unsafe { implicit unsafe =>
    val executor = Executor.fromExecutionContext(ExecutionContext.parasitic)
    Runtime.default.unsafe.run(ZIO.runtime[Any].onExecutor(executor)).getOrThrowFiberFailure()
  }

  private def checkEnd(failEnd: Boolean): Unit = {
    var pending = Option.empty[Task[Unit] => Unit]
    val eof = ZIO.async[Any, Throwable, Unit](cb => pending = Some(cb))
    val stream = ZStream.succeed(42.toByte) ++ ZStream.fromZIO(eof).drain
    val response = Response(body = Body.fromStream(stream, 1L))
    val routes = Routes.singleton(Handler.succeed(response))
    val server = ServerInboundHandler(new AtomicReference((routes, runtime)), Server.Config.default)
    var events = Vector.empty[String]
    val observe = new ChannelOutboundHandlerAdapter {
      override def read(ctx: ChannelHandlerContext): Unit = {
        events :+= "read"
        super.read(ctx)
      }
      override def close(ctx: ChannelHandlerContext, promise: ChannelPromise): Unit = {
        events :+= s"close(autoRead=${ctx.channel().config().isAutoRead})"
        super.close(ctx, promise)
      }
    }
    val channel = new EmbeddedChannel(observe, server)
    try {
      channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/"))
      channel.runPendingTasks()
      val out = channel.outboundMessages().toArray.toList
      out.head.asInstanceOf[HttpResponse].headers().get(HttpHeaderNames.CONTENT_LENGTH) shouldBe "1"
      out.collect { case c: HttpContent => c.content().readableBytes() }.sum shouldBe 1
      out.last shouldBe a[LastHttpContent]
      server.inFlightRequests.sum() shouldBe 1
      channel.config().isAutoRead shouldBe false
      val finish = pending.getOrElse(fail("The writer did not ask for EOF"))

      events = Vector.empty
      finish(if (failEnd) Exit.fail(new IOException("failed final pull")) else Exit.unit)
      channel.runPendingTasks()
      channel.checkException()
      server.inFlightRequests.sum() shouldBe 0
      if (failEnd) {
        channel.isOpen shouldBe false
        events shouldBe Vector("close(autoRead=false)")
      } else {
        channel.isOpen shouldBe true
        channel.config().isAutoRead shouldBe true
        events should contain ("read")
      }
    } finally channel.finishAndReleaseAll()
  }

  "A fixed-length response" should "resume reads after a successful EOF" in checkEnd(failEnd = false)

  it should "close without resuming reads if the final pull fails after all bytes" in checkEnd(failEnd = true)
}
