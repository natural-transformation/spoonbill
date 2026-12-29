package spoonbill.effect.scoped

import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success}
import spoonbill.effect.Effect

/** Replay the PR 163 queue trial. A stop changes permission immediately.
  * The corresponding cleanup is a separate operation that can arrive later.
  */
object QueueOrders extends StreamInterpreter {
  private given ExecutionContext = ExecutionContext.parasitic
  private[scoped] def scoped[F[_], R](runtime: StreamRuntime[F])(consume: Scope[F] => F[R]): F[R] =
    throw new UnsupportedOperationException("The queue probe only needs a reservation")

  enum Op { case Offer, Attach, Pull, OwnerStops, OwnerCleans, ReaderStops, ReaderCleans, LateCleanup, Drain }
  enum Stop { case Owner, Reader, Both }
  import Op.*

  // Call numbers double as unique offered values. Omitted answers are pending.
  private case class Model(
    capacity: Int, owner: Boolean = true, closed: Boolean = false, draining: Boolean = false,
    buffer: Vector[Int] = Vector.empty, producers: Vector[Int] = Vector.empty,
    attached: Boolean = false, live: Boolean = true, waiting: Option[Int] = None,
    answers: Map[Int, String] = Map.empty
  ) {
    def stop(who: Stop): Model = who match {
      case Stop.Owner => copy(owner = false)
      case Stop.Reader => copy(live = false)
      case Stop.Both => copy(owner = false, live = false)
    }

    private def tell(call: Int, reply: String): Model = copy(answers = answers.updated(call, reply))
    private def refuse: Model = producers.foldLeft(this)(_.tell(_, "false")).copy(producers = Vector.empty)
    private def detach: Model =
      waiting.fold(this)(tell(_, "canceled")).copy(waiting = None, attached = false)

    private def serve: Model = waiting match {
      case Some(call) if buffer.nonEmpty || draining || closed =>
        if (!owner || closed || !live) detach
        else if (buffer.isEmpty) tell(call, "end").copy(waiting = None)
        else {
          val taken = tell(call, s"value ${buffer.head}").copy(waiting = None, buffer = buffer.tail)
          producers.headOption.fold(taken)(p =>
            taken.tell(p, "true").copy(producers = producers.tail, buffer = taken.buffer :+ p))
        }
      case _ => this
    }

    def step(op: Op, call: Int): Model = op match {
      case Offer if !owner || closed || draining => tell(call, "false")
      case Offer if buffer.size == capacity => copy(producers = producers :+ call)
      case Offer => tell(call, "true").copy(buffer = buffer :+ call).serve
      case Attach if !owner || closed => tell(call, "canceled")
      case Attach if attached => tell(call, "busy")
      case Attach => tell(call, "attached").copy(attached = true, live = true)
      case Pull => copy(waiting = Some(call)).serve
      case OwnerStops => stop(Stop.Owner)
      case OwnerCleans => refuse.detach.copy(closed = true, buffer = Vector.empty)
      case ReaderStops => stop(Stop.Reader)
      case ReaderCleans => detach
      case LateCleanup => this
      case Drain => refuse.copy(draining = true).serve
    }

    def possible(history: Vector[Op], registered: Boolean): List[Op] =
      Op.values.toList.filter {
        case Offer => true
        case Attach => !registered || attached && history.count(_ == Attach) < 2
        case Pull => attached && live && waiting.isEmpty
        case OwnerStops => owner
        case OwnerCleans => !owner && !closed
        case ReaderStops => attached && live
        case ReaderCleans => registered && !live
        case LateCleanup => attached && history.contains(ReaderCleans) && history.lastIndexOf(Attach) > history.lastIndexOf(ReaderCleans)
        case Drain => !draining && !closed
      }
  }

  private final class Trial(capacity: Int) {
    private var owner, live = true
    private var current, old = Option.empty[Input[Future, Int]]
    private val results = mutable.Map.empty[Int, Future[Any]]
    private var interrupt = Option.empty[(Int, Stop)]
    var samples = 0

    // Capture the value first. The next predicate can observe the stop.
    private def sample(value: Boolean): Boolean = {
      samples += 1
      interrupt.foreach { case (n, who) =>
        if (samples == n) {
          if (who != Stop.Reader) owner = false
          if (who != Stop.Owner) live = false
        }
      }
      value
    }

    private val queue = new StreamQueue[Future, Int](Effect.futureEffect, Capacity.from(capacity).get, () => sample(owner))
    private def attach(): Future[String] =
      queue.input(() => sample(live)).open(new Reservation[Future, Input[Future, Int]] {
        def onStop(signal: => Future[Unit]) = Future.unit
        def acquire(create: => Future[Input[Future, Int]])(rollback: Input[Future, Int] => Future[Unit]) =
          create.map { reader =>
            old = current
            current = Some(reader)
            live = true
          }
      }).map(_ => "attached")

    private def immediate(action: Future[Unit]): Unit =
      require(action.value.contains(Success(())), s"Expected immediate cleanup, got ${action.value}")

    def replay(ops: Vector[Op], stop: Option[(Int, Stop)] = None): Map[Int, String] = {
      for ((op, index) <- ops.zipWithIndex) {
        val call = index + 1
        if (call == ops.size) { samples = 0; interrupt = stop }
        op match {
          case Offer => results(call) = queue.offer(call)
          case Attach => results(call) = attach()
          case Pull => results(call) = current.get.read()
          case OwnerStops => owner = false
          case OwnerCleans => immediate(queue.cancel())
          case ReaderStops => live = false
          case ReaderCleans => immediate(current.get.interrupt())
          case LateCleanup => immediate(old.get.interrupt())
          case Drain => immediate(queue.stop())
        }
      }
      results.iterator.flatMap { case (call, future) => future.value.map {
        case Success(Some(n)) => call -> s"value $n"
        case Success(None) => call -> "end"
        case Success(other) => call -> other.toString
        case Failure(_: StreamCanceled) => call -> "canceled"
        case Failure(e) if e.getClass == classOf[IllegalStateException] => call -> "busy"
        case Failure(e) => throw e
      }}.toMap
    }
  }

  def main(args: Array[String]): Unit = {
    var orders, single, shared, mismatches = 0
    def explore(model: Model, history: Vector[Op], registered: Boolean): Unit = if (history.size < 7) {
      for (op <- model.possible(history, registered)) {
        val ops = history :+ op
        val next = model.step(op, ops.size)
        val trial = new Trial(model.capacity)
        require(trial.replay(ops) == next.answers, s"serial mismatch in $ops")
        orders += 1
        if (Set(Offer, Attach, Pull, Drain)(op)) for {
          who <- Stop.values
          if who == Stop.Reader || model.owner
          if who == Stop.Owner || model.attached && model.live && op != Attach
          n <- 1 to trial.samples
        } {
          val before = model.stop(who).step(op, ops.size).answers
          val actual = new Trial(model.capacity).replay(ops, Some(n -> who))
          if (who == Stop.Both) shared += 1 else single += 1
          if (actual != before && actual != next.answers) {
            require(who == Stop.Both && op == Offer && n == 1 &&
              actual.get(ops.size).contains("true") && model.waiting.flatMap(actual.get).contains("canceled"),
              s"$who stop after sample $n in $ops gave $actual")
            mismatches += 1
            if (ops == Vector(Attach, Pull, Offer) && model.capacity == 1)
              println(s"$ops after sample $n gave $actual, expected $before or ${next.answers}")
          }
        }
        val claimed = registered && op != ReaderCleans || next.answers.get(ops.size).contains("attached")
        explore(next, ops, claimed)
      }
    }
    for (capacity <- List(1, 2)) explore(Model(capacity), Vector.empty, registered = false)
    println(s"${args.head}  serial=$orders  oneSide=$single  shared=$shared  sharedMismatches=$mismatches")
    val expected = args.head match {
      case "owner-first"  => (42174, 22150, 6732, 64)
      case "reader-first" | "checkout" => (42174, 24264, 6898, 0)
    }
    require((orders, single, shared, mismatches) == expected)
  }
}
