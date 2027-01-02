package spoonbill.server.internal.services

import java.lang.System.Logger.Level
import java.net.{InetSocketAddress, ServerSocket, Socket}
import java.nio.ByteBuffer
import java.nio.channels.{ClosedChannelException, ServerSocketChannel, SocketChannel}
import java.util.concurrent.{LinkedBlockingQueue, ThreadPoolExecutor, TimeUnit}
import java.util.concurrent.locks.ReentrantLock
import scala.concurrent.{Await, ExecutionContext, Future, Promise, TimeoutException}
import scala.concurrent.duration.FiniteDuration
import scala.util.{Failure, Try}
import scala.util.control.NonFatal
import spoonbill.effect.{StateCell, StreamOperation}
import spoonbill.server.ActorHttpBinding

/** A half-closed socket can still have outstanding writes. Observe completion
  * at the write boundary, independently of HTTP demand and actor termination.
  * Blocking socket operations run on JDK virtual threads, never on a dispatcher.
  */
private[spoonbill] object ActorTcpListener {
  import ListenerMachine.{Activity, Event, Permit, Retry, State}

  private val log = System.getLogger("spoonbill.http.listener")

  // Check the JDK version before resolving the virtual thread API.
  private lazy val workers = {
    val threads = Thread.ofVirtual().name("spoonbill-http-", 0L).inheritInheritableThreadLocals(false).factory()
    ExecutionContext.fromExecutor(command => threads.newThread(command).start())
  }

  // A blocking application cleanup (even under a monitor) must leave socket
  // carriers and application dispatchers free to serve the next request.
  private lazy val cleanups = {
    val pool = new ThreadPoolExecutor(64, 64, 10L, TimeUnit.SECONDS, new LinkedBlockingQueue[Runnable], task => {
      val thread = new Thread(null, task, "spoonbill-http-cleanup", 0L, false)
      thread.setDaemon(true)
      thread
    })
    pool.allowCoreThreadTimeOut(true)
    ExecutionContext.fromExecutor(pool)
  }

  final class Peer private[ActorTcpListener] (channel: SocketChannel) {
    val connection = new HttpConnection(cleanups)
    private val closed = Promise[Unit]()
    private[ActorTcpListener] def whenClosed: Future[Unit] = closed.future
    private val failure = Promise[Throwable]()
    def aborted: Future[Throwable] = failure.future

    private val activity = new StateCell[Activity](Activity.Live(System.nanoTime()))

    /** Exactly the caller that changes Live to Closed owns socket closure. */
    private def advance(event: Event): Boolean = activity.modify { before =>
      val next = ListenerMachine.step(before, event)
      next -> (next == Activity.Closed && before != Activity.Closed)
    }

    def remoteAddress: InetSocketAddress = channel.getRemoteAddress.asInstanceOf[InetSocketAddress]

    /** The stream requests at most one read and one write concurrently. */
    def read(): Future[Option[ByteBuffer]] = Future {
      val bytes = ByteBuffer.allocate(32768)
      val n = channel.read(bytes)
      advance(Event.Moved(System.nanoTime(), n))
      if (n < 0) None else Some(bytes.flip())
    }(workers)

    def write(bytes: ByteBuffer): Future[Unit] = Future {
      // Bound each system call so slow, continuing writes publish progress
      // even when a strict response supplies one very large buffer.
      val end = bytes.limit()
      while (bytes.hasRemaining) {
        bytes.limit(bytes.position() + math.min(end - bytes.position(), 65536))
        val n = channel.write(bytes)
        advance(Event.Moved(System.nanoTime(), n))
        bytes.limit(end)
      }
    }(workers)

    private[ActorTcpListener] def expire(event: Event, limit: FiniteDuration): Unit =
      if (advance(event)) finish(Failure(new TimeoutException(s"HTTP transport idle for $limit")))

    def close(result: Try[Unit]): Unit =
      if (advance(Event.Close)) finish(result)

    private def finish(result: Try[Unit]): Unit = {
      result.failed.foreach { error =>
        failure.trySuccess(error)
        // Do not turn a failed close-delimited response into a clean EOF.
        try channel.socket().setSoLinger(true, 0)
        catch { case NonFatal(_) => () }
      }
      try channel.close()
      finally {
        try connection.disconnected()
        finally closed.success(())
      }
    }
  }

  def requireSupportedRuntime(): Unit =
    if (Runtime.version().feature() < 21) throw new UnsupportedOperationException(
      s"The Spoonbill HTTP/1.x listener requires JDK 21 or later. This runtime is JDK ${Runtime.version().feature()}."
    )

  def bind(
    address: InetSocketAddress,
    backlog: Int,
    maxConnections: Int,
    beforeBind: ServerSocket => Unit,
    afterConnect: Socket => Unit,
    idleTimeout: Option[FiniteDuration] = None,
    accept: ServerSocketChannel => SocketChannel = _.accept(),
    report: (String, Throwable) => Unit = (message, error) => log.log(Level.ERROR, message, error)
  )(serve: Peer => Future[Unit]): Future[ActorHttpBinding] = {
    try requireSupportedRuntime()
    catch { case error: UnsupportedOperationException => return Future.failed(error) }
    Future {
      require(maxConnections > 0)
      require(idleTimeout.forall(_.toNanos > 0), "idleTimeout must be positive")
      val server = ServerSocketChannel.open()
      try {
        StreamOperation.protect(beforeBind(server.socket()))
        server.bind(address, backlog)
        val listener = new Listener(server, maxConnections, report)
        listener.start(accept, afterConnect, serve)
        idleTimeout.foreach(listener.watch)
        listener
      } catch {
        case error: Throwable =>
          server.close()
          throw error
      }
    }(workers)
  }

  /** One lock protects registration and shutdown together. There is only
    * one acceptor, which waits for capacity before calling accept. A stop
    * sees every registered peer or wins the race and rejects the new one.
    */
  private final class Listener(
    server: ServerSocketChannel,
    limit: Int,
    report: (String, Throwable) => Unit
  ) extends ActorHttpBinding {
    val localAddress = server.getLocalAddress.asInstanceOf[InetSocketAddress]
    private val stopped = Promise[Unit]()
    private val drained = Promise[Unit]()
    private val lock = new ReentrantLock
    private val capacityChanged = lock.newCondition()
    private val socketsClosed = lock.newCondition()
    private var state = ListenerMachine.initial[Peer]

    private inline def locked[A](inline body: A): A = {
      lock.lock()
      try body
      finally lock.unlock()
    }

    private def reportFailure(message: String, error: Throwable): Unit =
      try StreamOperation.protect(report(message, error))
      catch { case NonFatal(_) => () }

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

    private def advance(step: State[Peer] => State[Peer]): State[Peer] = {
      val next = locked {
        val before = state
        state = step(before)
        if (before.next(limit) == Permit.Wait && state.next(limit) != Permit.Wait)
          capacityChanged.signal()
        if (state.noMoreSockets) socketsClosed.signal()
        state
      }
      if (next.complete) drained.completeWith(stopped.future)
      next
    }

    /** The listener drops its last peer reference at physical close. The
      * callback for a pending receipt refers only to the listener. Register
      * it after the increment, including when completion raced the close.
      */
    private def disconnected(peer: Peer): Unit = {
      val receipt = peer.connection.drained
      val pending = !receipt.isCompleted
      val after = advance(_.disconnected(peer, pending))
      if (pending) {
        receipt.foreach(_ => advance(_.settled))(ExecutionContext.parasitic)
        if (after.settling == limit)
          log.log(Level.WARNING, s"$localAddress has $limit disconnected HTTP peers awaiting routes or cleanup")
      }
    }

    /** The HTTP codec may already have handed off its final bytes. Keep
      * watching until all sockets close, independently of pending receipts.
      */
    def watch(idle: FiniteDuration): Unit = {
      val nanos = idle.toNanos
      def sample(): State[Peer] = locked {
        if (!state.noMoreSockets) socketsClosed.awaitNanos(math.max(1000000L, nanos / 4))
        state
      }
      // Discard the old snapshot before waiting for the next tick.
      def tick(): Boolean = {
        val snapshot = sample()
        val check = Event.Check(System.nanoTime(), nanos)
        snapshot.connected.foreach { peer =>
          try peer.expire(check, idle)
          catch { case NonFatal(error) => reportFailure("HTTP idle close failed", error) }
        }
        !snapshot.noMoreSockets
      }
      Future {
        StreamOperation.protect { while (tick()) () }
      }(workers).failed.foreach(error => reportFailure("HTTP idle timer failed", error))(ExecutionContext.parasitic)
    }

    private def admit(channel: SocketChannel, configure: Socket => Unit, serve: Peer => Future[Unit]): Unit = {
      val peer = new Peer(channel)
      if (register(peer)) {
        peer.whenClosed.foreach(_ => disconnected(peer))(ExecutionContext.parasitic)
        val startup = Future {
          StreamOperation.protect {
            channel.socket().setTcpNoDelay(true)
            configure(channel.socket())
            serve(peer)
          }
        }(workers)
        startup.failed.foreach {
          case _: ClosedChannelException if !channel.isOpen => ()
          case error => reportFailure(s"HTTP connection setup failed on $localAddress", error)
        }(ExecutionContext.parasitic)
        startup.flatten.onComplete(peer.close)(ExecutionContext.parasitic)
      } else channel.close()
    }

    def start(accept: ServerSocketChannel => SocketChannel, configure: Socket => Unit, serve: Peer => Future[Unit]): Unit = {
      @scala.annotation.tailrec
      def loop(previousFailure: Boolean): Unit = if (capacity()) {
        // Only accept failures are retried. Once a socket exists, exactly
        // one connection owns it, including on a failed TLS setup.
        Try(StreamOperation.protect(accept(server))) match {
          case scala.util.Success(channel) =>
            admit(channel, configure, serve)
            loop(previousFailure = false)
          case Failure(error) =>
            ListenerMachine.failedAccept(locked(state.phase), previousFailure) match {
              case Retry.Stop => ()
              case retry =>
                reportFailure(s"HTTP accept failed on $localAddress. Retrying", error)
                if (retry == Retry.Delayed) Thread.sleep(100L)
                loop(previousFailure = true)
            }
        }
      }
      Future {
        try StreamOperation.protect(loop(previousFailure = false))
        finally server.close()
      }(workers).onComplete { result =>
        stopped.tryComplete(result)
        result.failed.foreach { error =>
          reportFailure(s"HTTP listener stopped on $localAddress", error)
          force(error)
        }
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
              s"and ${pending.settling} disconnected peers still settling")
            force(error)
            throw error
        }
      }(workers)
    }
  }
}
