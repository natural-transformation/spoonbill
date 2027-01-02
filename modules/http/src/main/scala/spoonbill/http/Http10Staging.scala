package spoonbill.http

import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import spoonbill.effect.Effect
import spoonbill.web.ResponseCommitment.*

/** A listener lends space to unsized HTTP/1.0 responses. The outer lock
  * protects accounting only. Copying is local to one response. A timed-out
  * producer retains only its empty, released buffer and cannot borrow again.
  */
private[http] final class Http10Staging(capacity: Long) {
  require(capacity >= 0L, "maxHttp10StagingBytes must be non-negative")
  private var free = capacity

  private[http] def available: Long = synchronized(free)

  def newBuffer(): Buffer = new Buffer

  final class Buffer {
    private var lease: Lease = Lease.Filling(0L)
    private var pages = Vector.empty[Array[Byte]]
    private var filled = 0

    // Always enter the buffer first. No user operation runs under either lock.
    private def advance(operation: Operation): Unit = {
      val answer = Http10Staging.this.synchronized {
        val (remaining, next, decision) = allocate(free, lease, operation)
        lease = next
        free = remaining
        decision
      }
      answer match {
        case Decision.Allow => ()
        case Decision.Closed => throw new CancellationException("HTTP/1.0 staging ended")
        case Decision.Full =>
          throw new IOException(s"Unsized HTTP/1.0 responses exceed maxHttp10StagingBytes=$capacity. " +
            "Declare the exact length or use HTTP/1.1 upstream.")
      }
    }

    /** The connection owns the lease through transmission and physical
      * close. A native exit can skip normal error handling.
      */
    def use[F[_], A](operation: => F[A])(using F: Effect[F]): F[A] =
      F.guarantee(F.delayAsync(operation))(F.delay(release()))

    /** Bounded pages put a bound on object count even with one-byte
      * chunks. Charge the allocation, including unused tail space, first.
      */
    def append(source: ByteBuffer, remaining: Int): Unit = synchronized {
      require(source.remaining() <= remaining, "Staging exceeds the response budget")
      lease match {
        case Lease.Filling(_) => ()
        case _ => throw new CancellationException("HTTP/1.0 staging ended")
      }
      var left = remaining
      while (source.hasRemaining) {
        if (pages.isEmpty || filled == pages.last.length) {
          val target = math.min(65536, math.max(4096, source.remaining()))
          // Leave room for a partial-page copy even with a tiny pool.
          val size = math.min(math.min(left, target).toLong, math.max(1L, capacity / 2)).toInt
          advance(Operation.Reserve(size))
          pages = pages :+ new Array[Byte](size)
          filled = 0
        }
        val count = math.min(source.remaining(), pages.last.length - filled)
        source.get(pages.last, filled, count)
        filled += count
        left -= count
      }
    }

    /** No second whole-body allocation. Only the last partial page needs
      * trimming, and both arrays must fit until the copy completes.
      */
    def seal(): Unit = synchronized {
      if (pages.nonEmpty && filled < pages.last.length) {
        advance(Operation.Reserve(filled))
        pages = pages.updated(pages.length - 1, java.util.Arrays.copyOf(pages.last, filled))
      }
      advance(Operation.Seal)
    }

    /** The next demand follows completion of the previous socket write.
      * Drop each array reference as it moves to the writer. Return all
      * credit together, after the last write or transport close.
      */
    def next(): Option[Array[Byte]] = synchronized {
      lease match {
        case Lease.Writing(_) =>
          val result = pages.headOption
          if (result.nonEmpty) pages = pages.tail
          else release()
          result
        case _ => throw new CancellationException("HTTP/1.0 response unavailable")
      }
    }

    def release(): Unit = synchronized {
      pages = Vector.empty
      advance(Operation.Release)
    }
  }
}
