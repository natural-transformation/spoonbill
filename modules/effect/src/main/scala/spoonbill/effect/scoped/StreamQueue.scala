package spoonbill.effect.scoped

import scala.collection.mutable
import spoonbill.effect.{Effect, QueueMachine, StreamRoutingRuntime}

/** One bounded FIFO. The queue's owner ends it; a cursor owns just its
  * registration. The queue lock always precedes the reader's admission check.
  */
private[scoped] final class StreamQueue[F[_], A](effect: Effect[F], capacity: Capacity) {
  import QueueReadMachine.State

  private type Receive = Effect.Promise[Option[A]]
  private type Notify = () => Unit
  private val nothing: Notify = () => ()
  private val lock = new Object
  private val values = mutable.ArrayDeque.empty[A]
  private val producers = mutable.LinkedHashMap.empty[Object, (A, Effect.Promise[Boolean])]
  private var lifecycle = QueueMachine.initial
  private var reader: State[Reader, Receive] = State.Free

  /** Run under the queue lock. The predicate is the only call into the
    * reader scope. A successful check commits the take, even if a subsequent
    * interruption prevents the consumer from observing its result.
    */
  private def transfer(): Notify = reader match {
    case State.Attached(owner) if QueueMachine.isClosed(lifecycle) =>
      reader = QueueReadMachine.detach(reader, owner)
      nothing
    case State.Waiting(owner, receive) =>
      QueueMachine.pull(lifecycle, values.nonEmpty) match {
        case QueueMachine.Pull.Wait => nothing
        case _ if QueueMachine.isClosed(lifecycle) || !owner.accepting() =>
          reader = QueueReadMachine.resolve(reader, accepted = false)
          () => receive(Left(new StreamCanceled))
        case QueueMachine.Pull.Buffered =>
          reader = QueueReadMachine.resolve(reader, accepted = true)
          val value = values.removeHead()
          // Reserve the freed place for the oldest waiting producer.
          val promoted = producers.headOption.map { case (key, (next, accepted)) =>
            producers.remove(key)
            values.append(next)
            accepted
          }
          () => {
            try receive(Right(Some(value)))
            finally promoted.foreach(_(Right(true)))
          }
        case QueueMachine.Pull.End =>
          reader = QueueReadMachine.resolve(reader, accepted = true)
          () => receive(Right(None))
        case QueueMachine.Pull.Failed(error) =>
          reader = QueueReadMachine.resolve(reader, accepted = true)
          () => receive(Left(error))
      }
    case _ => nothing
  }

  def offer(value: A): F[Boolean] = effect.delayAsync {
    val key = new Object
    StreamRoutingRuntime.protect(effect.promise[Boolean] { accepted =>
      val notify = lock.synchronized {
        if (!QueueMachine.mayOffer(lifecycle)) () => accepted(Right(false))
        else if (values.size == capacity.value) {
          producers.put(key, (value, accepted))
          nothing
        } else {
          values.append(value)
          val deliver = transfer()
          () => {
            try deliver()
            finally accepted(Right(true))
          }
        }
      }
      notify()
    })(effect.delay { lock.synchronized { producers.remove(key); () } })(using effect)
  }

  def stop(): F[Unit] = finish(discard = false)
  def cancel(): F[Unit] = finish(discard = true)

  private def finish(discard: Boolean): F[Unit] = effect.delay {
    val (deliver, refused) = lock.synchronized {
      if (discard) {
        lifecycle = QueueMachine.close(lifecycle)
        values.clear()
      } else lifecycle = QueueMachine.stop(lifecycle, values.nonEmpty)._1
      val pending = producers.valuesIterator.map(_._2).toVector
      producers.clear()
      (transfer(), pending)
    }
    try deliver()
    finally refused.foreach(_(Right(false)))
  }

  private final class Reader(val accepting: () => Boolean) extends Input[F, A] {
    def read(): F[Option[A]] = effect.promise { receive =>
      val notify = lock.synchronized {
        QueueReadMachine.register(reader, this, receive) match {
          case Some(waiting) => reader = waiting; transfer()
          case None          => () => receive(Left(new StreamCanceled))
        }
      }
      notify()
    }

    def interrupt(): F[Unit] = effect.delay {
      val detached = lock.synchronized {
        val before = reader
        reader = QueueReadMachine.detach(before, this)
        before match {
          case State.Waiting(id, receive) if id eq this => Some(receive)
          case _                                        => None
        }
      }
      detached.foreach(_(Left(new StreamCanceled)))
    }

    def close(): F[Unit] = interrupt()
  }

  def input(accepting: () => Boolean): Resource[F, Input[F, A]] = {
    def attach(): Input[F, A] = lock.synchronized {
      if (QueueMachine.isClosed(lifecycle)) throw new StreamCanceled
      val next = new Reader(accepting)
      reader = QueueReadMachine.attach(reader, next).getOrElse {
        throw new IllegalStateException("The queue already has a reader")
      }
      next
    }
    Resource[F, Input[F, A]](_.acquire(effect.delay(attach()))(_.close()), _.interrupt(), _.close())
  }
}
