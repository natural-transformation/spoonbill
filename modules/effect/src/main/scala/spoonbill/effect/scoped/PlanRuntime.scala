package spoonbill.effect.scoped

import java.nio.file.{Files as JavaFiles, Path}
import scala.annotation.tailrec
import scala.concurrent.ExecutionContext
import spoonbill.effect.{Effect, StreamLoop, StreamMergeMachine}

/** The dependencies travel with the value, including across suspension.
  * Advancing an operator must never change what a previous result uses.
  */
private[scoped] final case class Item[A, D](value: A, uses: D)

private[scoped] trait Node[F[_], A, D] {
  def next(): F[Option[Item[A, D]]]
}

/** The scope interpreter supplies admission, resource ownership and callback
  * execution. The operators below have a single reader and own only ordering.
  */
private[scoped] trait PlanRuntime[F[_], D] {
  def effect: Effect[F]
  def emptyUses: D
  def source[A](input: Resource[F, Input[F, A]]): F[Node[F, A, D]]
  def claim[A](offer: OneShot[F, A]): F[Node[F, A, D]]
  def dequeue[A](queue: Queue[F, A]): F[Node[F, A, D]]
  def subscribe[A](hub: Hub[F, A]): F[Node[F, A, D]]
  def usingPlan[R, A](resource: Resource[F, R], plan: R => Stream[F, A]): F[Node[F, A, D]]
  def callback[A](uses: D)(task: => F[A]): F[A]
  def nested[A](uses: D)(task: Scope[F] => F[A]): F[A]

  final def start[A](plan: Stream[F, A]): F[Node[F, A, D]] = plan match {
    case Stream.Values(values) => effect.delay {
      new Node[F, A, D] {
        private val items = values.iterator
        def next(): F[Option[Item[A, D]]] = effect.delay(items.nextOption().map(value => Item(value, emptyUses)))
      }
    }
    case Stream.Lines(path)      => source(lines(path))
    case Stream.Source(input)    => source(input)
    case Stream.Claim(offer)     => claim(offer)
    case Stream.Dequeue(queue)   => dequeue(queue)
    case Stream.Subscription(hub) => subscribe(hub)
    case node: Stream.Using[F, r, A] => usingPlan(node.resource, node.plan)
    case node: Stream.Transform[F, x, A] =>
      transform(node.input)(item => callback(item.uses)(effect.delay(node.f(item.value))))
    case node: Stream.Evaluate[F, x, A] =>
      transform(node.input)(item => callback(item.uses)(node.f(item.value)))
    case node: Stream.EvaluateScoped[F, x, A] =>
      transform(node.input)(item => nested(item.uses)(scope => node.f(scope, item.value)))
    case node: Stream.Interleave[F, x, A] =>
      effect.map(start(node.input))(outer => new Merge(outer, node.width.value, node.child))
    case node: Stream.Append[F, A] =>
      val (head, rest) = descend(node, Nil)
      effect.map(start(head))(first => new Joined(first, rest))
  }

  private def transform[X, A](plan: Stream[F, X])(step: Item[X, D] => F[A]): F[Node[F, A, D]] =
    effect.map(start(plan)) { input =>
      new Node[F, A, D] {
        def next(): F[Option[Item[A, D]]] = effect.flatMap(input.next()) {
          case Some(item) => effect.map(step(item))(value => Some(Item(value, item.uses)))
          case None       => effect.none
        }
      }
    }

  // Flatten the left spine without forcing any right-hand description.
  private type Tails[A] = List[() => Stream[F, A]]
  @tailrec private def descend[A](plan: Stream[F, A], rest: Tails[A]): (Stream[F, A], Tails[A]) = plan match {
    case Stream.Append(first, later) => descend(first, later :: rest)
    case _                           => (plan, rest)
  }

  private final class Joined[A](first: Node[F, A, D], tails: Tails[A]) extends Node[F, A, D] {
    private var current = first
    private var pending = tails

    def next(): F[Option[Item[A, D]]] = effect.delayAsync {
      lazy val turns = new StreamLoop
      def read(): F[Option[Item[A, D]]] = {
        val item = current.next()
        effect.flatMap(item) {
          case None if pending.nonEmpty =>
            val later = pending.head
            pending = pending.tail
            turns.again(item) {
              effect.flatMap(callback(emptyUses)(effect.delay(later()))) { plan =>
                val (head, rest) = descend(plan, pending)
                pending = rest
                effect.flatMap(start(head)) { opened =>
                  current = opened
                  read()
                }
              }
            }(using effect)
          case result => effect.pure(result)
        }
      }
      read()
    }
  }

  private final class Merge[X, A](outer: Node[F, X, D], width: Int, child: X => Stream[F, A]) extends Node[F, A, D] {
    import StreamMergeMachine.*
    private var slots = Slots(width)
    private var cursor = 0
    private val inputs = new Array[Node[F, A, D]](width)

    def next(): F[Option[Item[A, D]]] = effect.delayAsync {
      lazy val turns = new StreamLoop
      def resume[T](item: F[T]): F[Option[Item[A, D]]] =
        if (slots.finished) effect.none else turns.again(item)(select())(using effect)

      def select(): F[Option[Item[A, D]]] = {
        val slot = slots.select(cursor)
        cursor = slots.following(slot)
        slots.action(slot) match {
          case Action.Fill => fill(slot)
          case Action.Read => read(slot, Child.Existing)
        }
      }

      def fill(slot: Int): F[Option[Item[A, D]]] = {
        val item = outer.next()
        effect.flatMap(item) {
          case None =>
            slots = slots.exhausted
            resume(item)
          case Some(value) =>
            // Only construction borrows the outer value. A child needing
            // an enclosing resource acquires that lifetime through Using.
            effect.flatMap(callback(value.uses)(effect.delay(child(value.value)))) { plan =>
              effect.flatMap(start(plan)) { input =>
                inputs(slot) = input
                slots = slots.opened(slot)
                read(slot, Child.NewlyOpened)
              }
            }
        }
      }

      def read(slot: Int, kind: Child): F[Option[Item[A, D]]] = {
        val item = inputs(slot).next()
        effect.flatMap(item) {
          case some @ Some(_) => effect.pure(some)
          case None =>
            val (after, action) = slots.retired(slot, kind)
            slots = after
            inputs(slot) = null
            action match {
              case OnEnd.Refill  => fill(slot)
              case OnEnd.Advance => resume(item)
            }
        }
      }
      if (slots.finished) effect.none else select()
    }
  }

  private def lines(path: Path): Resource[F, Input[F, String]] = {
    def create: F[Input[F, String]] = effect.blocking {
      val reader = JavaFiles.newBufferedReader(path)
      new Input[F, String] {
        // The JVM read cannot be withdrawn. A stop fences the next read.
        // Keep this use until the blocking call has physically returned.
        def read(): F[Option[String]] = effect.uncancelable {
          effect.blocking(Option(reader.readLine()))(ExecutionContext.global)
        }
        def interrupt(): F[Unit] = effect.unit
        def close(): F[Unit] = effect.blocking(reader.close())(ExecutionContext.global)
      }
    }(ExecutionContext.global)
    Resource[F, Input[F, String]](_.acquire(create)(_.close()), _.interrupt(), _.close())
  }
}
