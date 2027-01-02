package spoonbill.server.internal.services

import java.net.{InetSocketAddress, Socket}
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.funsuite.AnyFunSuite
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Using

final class ActorTcpListenerSpec extends AnyFunSuite {
  private def await[A](future: Future[A]): A = Await.result(future, 5.seconds)

  test("a saturated listener can write and unbind without retiring the active peer") {
    val finish = Promise[Unit]()
    val binding = await(ActorTcpListener.bind(new InetSocketAddress("127.0.0.1", 0), 16, 1, _ => (), _ => ()) { peer =>
      peer.write(ByteBuffer.wrap(Array[Byte](42))).flatMap(_ => finish.future)(ExecutionContext.parasitic)
    })
    try Using.resource(new Socket()) { client =>
      client.connect(binding.localAddress, 3000)
      client.setSoTimeout(3000)
      assert(client.getInputStream.read() == 42)
      await(binding.unbind())
      assert(!binding.whenTerminated.isCompleted)
      finish.success(())
      await(binding.whenTerminated)
      assert(client.getInputStream.read() == -1)
    } finally {
      finish.trySuccess(())
      await(binding.terminate(3.seconds))
    }
  }

  test("a failed transport setup returns the only socket slot and unbind observes natural completion") {
    val attempts = new AtomicInteger
    val binding = await(ActorTcpListener.bind(new InetSocketAddress("127.0.0.1", 0), 16, 1, _ => (), _ => ()) { peer =>
      if (attempts.incrementAndGet() == 1) throw new UnsatisfiedLinkError("transport provider")
      peer.write(ByteBuffer.wrap(Array[Byte](42)))
    })
    try {
      Using.resource(new Socket()) { first =>
        first.connect(binding.localAddress, 3000)
        first.setSoTimeout(3000)
        try assert(first.getInputStream.read() == -1)
        catch { case _: java.net.SocketException => () }
      }
      Using.resource(new Socket()) { next =>
        next.connect(binding.localAddress, 3000)
        next.setSoTimeout(3000)
        assert(next.getInputStream.read() == 42)
      }
      await(binding.unbind())
      await(binding.whenTerminated)
      assert(attempts.get() == 2)
    } finally await(binding.terminate(3.seconds))
  }
}
