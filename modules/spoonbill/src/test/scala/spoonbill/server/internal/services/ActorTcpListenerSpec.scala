package spoonbill.server.internal.services

import java.io.IOException
import java.net.{InetSocketAddress, Socket}
import java.nio.ByteBuffer
import java.util.concurrent.{CountDownLatch, TimeUnit, TimeoutException}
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
    val reported = Promise[Throwable]()
    val binding = await(ActorTcpListener.bind(new InetSocketAddress("127.0.0.1", 0), 16, 1, _ => (), _ => (),
      report = (_, error) => { reported.trySuccess(error); () }) { peer =>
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
      assert(await(reported.future).getCause.isInstanceOf[UnsatisfiedLinkError])
    } finally await(binding.terminate(3.seconds))
  }


  private val address = new InetSocketAddress("127.0.0.1", 0)

  private def connected[A](binding: spoonbill.server.ActorHttpBinding)(body: Socket => A): A =
    Using.resource(new Socket()) { socket =>
      socket.setReceiveBufferSize(32768)
      socket.setSoTimeout(5000)
      socket.connect(binding.localAddress, 3000)
      body(socket)
    }

  test("a burst of accept failures leaves existing connections and future admission intact") {
    val attempts = new AtomicInteger
    val reported = new AtomicInteger
    val last = Promise[Unit]()
    val binding = await(ActorTcpListener.bind(address, 16, 2, _ => (), _ => (),
      accept = server => attempts.incrementAndGet() match {
        case 2 | 3 | 4 => throw new IOException("temporarily unavailable")
        case _ => server.accept()
      },
      report = (_, _) => {
        if (reported.incrementAndGet() == 3) last.trySuccess(())
        throw new IllegalStateException("broken reporter")
      }
    ) { peer =>
      peer.read().flatMap(bytes => peer.write(bytes.get))(ExecutionContext.parasitic)
    })
    def roundTrip(socket: Socket): Unit = {
      socket.getOutputStream.write(42)
      assert(socket.getInputStream.read() == 42)
    }
    try connected(binding) { first =>
      await(last.future)
      connected(binding)(roundTrip)
      roundTrip(first)
      await(binding.unbind())
      assert(reported.get() == 3)
    } finally await(binding.terminate(3.seconds))
  }

  test("closed sockets with late handlers leave capacity available but keep termination pending") {
    val calls = Vector.fill(4)(Promise[HttpConnection.Invocation]())
    val attempts = new AtomicInteger
    val binding = await(ActorTcpListener.bind(address, 16, 1, _ => (), _ => ()) { peer =>
      val index = attempts.getAndIncrement()
      if (index < calls.size) {
        calls(index).success(peer.connection.admit(uploading = false, limit = 1).get)
        Future.unit
      } else peer.write(ByteBuffer.wrap(Array[Byte](42)))
    })
    try {
      calls.foreach { call =>
        connected(binding) { client =>
          await(call.future)
          assert(client.getInputStream.read() == -1)
        }
      }
      connected(binding)(client => assert(client.getInputStream.read() == 42))
      await(binding.unbind())
      calls.tail.foreach(call => await(call.future).finish(upgrade = false))
      assert(!binding.whenTerminated.isCompleted)
      await(calls.head.future).finish(upgrade = false)
      await(binding.whenTerminated)
    } finally {
      calls.foreach(_.future.foreach(_.finish(upgrade = false))(ExecutionContext.parasitic))
      await(binding.terminate(3.seconds))
    }
  }

  test("blocking cleanup of an unclaimed body runs away from the socket carriers") {
    val cleanup = Promise[Thread]()
    val finish = new CountDownLatch(1)
    val binding = await(ActorTcpListener.bind(address, 16, 1, _ => (), _ => ()) { peer =>
      if (cleanup.isCompleted) peer.write(ByteBuffer.wrap(Array[Byte](42)))
      else {
        peer.connection.admit(uploading = false, limit = 1).get.offer(() => {
          cleanup.success(Thread.currentThread())
          finish.synchronized(finish.await(10, TimeUnit.SECONDS))
          Future.unit
        })
        Future.unit
      }
    })
    try {
      connected(binding)(client => assert(client.getInputStream.read() == -1))
      assert(!await(cleanup.future).isVirtual)
      connected(binding)(client => assert(client.getInputStream.read() == 42))
      await(binding.unbind())
      assert(!binding.whenTerminated.isCompleted)
    } finally {
      finish.countDown()
      await(binding.terminate(3.seconds))
    }
  }

  test("a stalled final socket write releases its place when the HTTP codec has already ended") {
    val started = Promise[ActorTcpListener.Peer]()
    val binding = await(ActorTcpListener.bind(address, 16, 1, _ => (), _.setSendBufferSize(32768), Some(500.millis)) { peer =>
      if (started.trySuccess(peer)) peer.write(ByteBuffer.allocate(8 * 1024 * 1024))
      else peer.write(ByteBuffer.wrap(Array[Byte](42)))
    })
    try connected(binding) { first =>
      first.shutdownOutput()
      val peer = await(started.future)
      assert(await(peer.aborted).isInstanceOf[TimeoutException])
      connected(binding)(next => assert(next.getInputStream.read() == 42))
    } finally await(binding.terminate(3.seconds))
  }

  test("a slow final write with continuing byte progress outlives the idle interval") {
    val data = Array.tabulate[Byte](2 * 1024 * 1024)(_.toByte)
    val binding = await(ActorTcpListener.bind(address, 16, 1, _ => (), _.setSendBufferSize(32768), Some(1.second)) {
      _.write(ByteBuffer.wrap(data))
    })
    try connected(binding) { client =>
      client.shutdownOutput()
      val bytes = new Array[Byte](data.length)
      for (offset <- bytes.indices by 65536) {
        Thread.sleep(50L)
        assert(client.getInputStream.readNBytes(bytes, offset, 65536) == 65536)
      }
      assert(data.sameElements(bytes))
    } finally await(binding.terminate(3.seconds))
  }
}
