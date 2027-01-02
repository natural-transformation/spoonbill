package spoonbill.server.internal.services

import java.net.{InetSocketAddress, ServerSocket, Socket}
import java.nio.ByteBuffer
import java.nio.channels.{AsynchronousCloseException, ServerSocketChannel, SocketChannel}
import java.util.concurrent.locks.ReentrantLock
import scala.concurrent.{Await, ExecutionContext, Future, Promise, TimeoutException}
import scala.concurrent.duration.FiniteDuration
import scala.util.{Failure, Try}
import scala.util.control.NonFatal
import spoonbill.effect.StreamOperation
import spoonbill.server.ActorHttpBinding

/** A half-closed socket can still have outstanding writes. Observe completion
  * at the write boundary, independently of HTTP demand and actor termination.
  * Blocking socket operations run on JDK virtual threads, never on a dispatcher.
  */
private[spoonbill] object ActorTcpListener {
  private val threads = Thread.ofVirtual().name("spoonbill-http-", 0L).inheritInheritableThreadLocals(false).factory()
  private val workers = ExecutionContext.fromExecutor(command => threads.newThread(command).start())

  final class Peer private[ActorTcpListener] (channel: SocketChannel) {
    val connection = new HttpConnection(workers)
    private val closed = Promise[Unit]()
    private[ActorTcpListener] def whenClosed: Future[Unit] = closed.future
    private val failure = Promise[Throwable]()
    def aborted: Future[Throwable] = failure.future

    def remoteAddress: InetSocketAddress = channel.getRemoteAddress.asInstanceOf[InetSocketAddress]

    /** The stream requests at most one read and one write concurrently. */
    def read(): Future[Option[ByteBuffer]] = Future {
      val bytes = ByteBuffer.allocate(32768)
      if (channel.read(bytes) < 0) None else Some(bytes.flip())
    }(workers)

    def write(bytes: ByteBuffer): Future[Unit] = Future {
      while (bytes.hasRemaining) channel.write(bytes)
    }(workers)

    def close(result: Try[Unit]): Unit = {
      result.failed.foreach { error =>
        failure.trySuccess(error)
        // Do not turn a failed close-delimited response into a clean EOF.
        try channel.socket().setSoLinger(true, 0)
        catch { case NonFatal(_) => () }
      }
      try channel.close()
      finally {
        if (closed.trySuccess(())) connection.disconnected()
      }
    }
  }

  def bind(
    address: InetSocketAddress,
    backlog: Int,
    maxConnections: Int,
    beforeBind: ServerSocket => Unit,
    afterConnect: Socket => Unit
  )(serve: Peer => Future[Unit]): Future[ActorHttpBinding] = Future {
    require(maxConnections > 0)
    val server = ServerSocketChannel.open()
    try {
      StreamOperation.protect(beforeBind(server.socket()))
      server.bind(address, backlog)
      val listener = new Listener(server, maxConnections)
      listener.start(afterConnect, serve)
      listener
    } catch {
      case error: Throwable =>
        server.close()
        throw error
    }
  }(workers)

  import ListenerMachine.{Permit, State}

  /** One lock protects registration and shutdown together. There is only
    * one acceptor, which waits for capacity before calling accept. A stop
    * sees every registered peer or wins the race and rejects the new one.
    */
  private final class Listener(server: ServerSocketChannel, limit: Int) extends ActorHttpBinding {
    val localAddress = server.getLocalAddress.asInstanceOf[InetSocketAddress]
    private val stopped = Promise[Unit]()
    private val drained = Promise[Unit]()
    private val lock = new ReentrantLock
    private val capacityChanged = lock.newCondition()
    private var state = ListenerMachine.initial[Peer]

    private inline def locked[A](inline body: A): A = {
      lock.lock()
      try body
      finally lock.unlock()
    }

    def whenTerminated: Future[Unit] = drained.future

    // A monitor wait can occupy the carrier needed by a peer's write on
    // JDK 21. Park the acceptor until a slot returns or admission stops.
    private def capacity(): Boolean = locked {
      while (state.next(limit) == Permit.Wait) capacityChanged.await()
      state.next(limit) == Permit.Accept
    }

    private def register(peer: Peer): Boolean = locked {
      state.register(peer, limit) match {
        case Some(next) => state = next; true
        case None       => false
      }
    }

    // Only the acceptor may add a peer. After unbind there is no way
    // back to a nonempty ledger, even if a stale notification arrives.
    private def advance(step: State[Peer] => State[Peer]): State[Peer] = {
      val next = locked {
        val before = state
        state = step(before)
        if (before.next(limit) == Permit.Wait && state.next(limit) != Permit.Wait)
          capacityChanged.signal()
        state
      }
      if (next.complete) drained.completeWith(stopped.future)
      next
    }

    def start(configure: Socket => Unit, serve: Peer => Future[Unit]): Unit = {
      Future {
        try {
          while (capacity()) {
            val channel = server.accept()
            val peer = new Peer(channel)
            if (register(peer)) {
              peer.whenClosed.foreach(_ => advance(_.disconnected(peer)))(ExecutionContext.parasitic)
              peer.connection.drained.foreach(_ => advance(_.settled(peer)))(ExecutionContext.parasitic)
              Future {
                // User-supplied socket options and the TLS engine factory
                // run here. A throwing factory must return its socket slot.
                StreamOperation.protect {
                  channel.socket().setTcpNoDelay(true)
                  configure(channel.socket())
                  serve(peer)
                }
              }(workers).flatten.onComplete(peer.close)(ExecutionContext.parasitic)
            } else channel.close()
          }
        } catch {
          case _: AsynchronousCloseException if !server.isOpen => ()
        } finally server.close()
      }(workers).onComplete { result =>
        stopped.tryComplete(result)
        result.failed.foreach(force)
      }(ExecutionContext.parasitic)
    }

    def unbind(): Future[Unit] = {
      advance(_.unbound)
      try server.close()
      catch { case NonFatal(error) => stopped.tryFailure(error) }
      stopped.future
    }

    private def force(error: Throwable): Unit = {
      val active = advance(_.draining)
      active.connected.foreach { peer =>
        try peer.close(Failure(error))
        catch { case NonFatal(cause) => workers.reportFailure(cause) }
      }
    }

    def terminate(deadline: FiniteDuration): Future[Unit] = {
      val active = advance(_.draining)
      unbind()
      active.connected.foreach(_.connection.drain())
      Future {
        try Await.result(whenTerminated, deadline)
        catch {
          case _: TimeoutException =>
            val pending = locked(state)
            val error = new TimeoutException(s"HTTP transport deadline expired with ${pending.connected.size} sockets " +
              s"and ${pending.settling.size} disconnected peers still settling")
            force(error)
            throw error
        }
      }(workers)
    }
  }
}
