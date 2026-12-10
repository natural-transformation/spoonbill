package spoonbill.state

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.Future
import scala.util.Random

/**
 * Calls of a storage over a repository in every order. When all have ended, a
 * new call finds what the repository has, and the manager of the last write if
 * no deletion has disturbed that. Each repository call takes effect, is answered
 * or fails in a step of its own.
 */
class RepositoryOrdersSpec extends AnyFlatSpec with Matchers {

  private enum Start { case Nothing, Stored, Restarted }

  /** One storage in one order of steps. A step is one of those that it has now. */
  private final class World(start: Start) {
    val steps             = new RepositorySteps
    private var results   = Vector.empty[Future[Any]]
    private var created   = Map.empty[String, Future[StateManager[Future]]]
    if (start != Start.Nothing) steps.settled(steps.create("first"))
    if (start == Start.Restarted) steps.restart()

    private def call(result: => Future[Any]): () => Unit = () => results :+= result

    def moves: Vector[() => Unit] =
      Vector(
        call {
          val state   = s"state ${created.size}"
          val manager = steps.create(state)
          created += state -> manager
          manager
        },
        call(steps.get()),
        call(steps.exists()),
        () => steps.remove()
      ) ++ steps.calls.flatMap { pending =>
        Vector[() => Unit](() => pending.answer(), () => pending.fail()) ++
          Option.when[() => Unit](!pending.landed)(() => pending.land())
      }

    /** What is wrong when everything has ended. Nothing is asked about what 14.0.0 does in the same way. */
    def wrong(newestFirst: Boolean): Option[String] = {
      steps.settle(newestFirst)
      val there = steps.settled(steps.exists())
      // Asked here: the load of `found` can leave an empty copy of its own.
      val empty = steps.emptyCopy && there && steps.row.isEmpty
      val found = steps.found()
      val ours  = steps.lastWrite.filter(write => !write.disturbed && write.succeeded).flatMap(_.stores).flatMap(created.get)
      if (results.exists(!_.isCompleted)) Some("a call has not ended")
      else if (steps.early > 0) Some("a call came to the repository while a deletion ran")
      else if (steps.asBefore) { left += 1; None }
      else if (there != steps.row.isDefined && !empty) Some(s"exists says $there, and the repository has ${steps.row}")
      else if (found != steps.row) Some(s"get finds $found, and the repository has ${steps.row}")
      else if (ours.exists(manager => steps.settled(manager) ne steps.settled(steps.get()))) Some("get has another manager")
      else None
    }
  }

  // How many orders were left out.
  private var left = 0

  private def world(start: Start, order: Seq[Int]): World = {
    val world = new World(start)
    order.foreach(step => world.moves(step)())
    world
  }

  private def check(start: Start, order: Vector[Int]): Unit =
    for (newestFirst <- List(false, true))
      world(start, order).wrong(newestFirst).foreach { wrong =>
        fail(s"$wrong. Start: $start, steps: ${order.mkString(" ")}, then the newest first: $newestFirst")
      }

  "Every order of five steps" should "leave a storage that finds what the repository has" in {
    def all(start: Start, order: Vector[Int], left: Int): Int =
      if (left == 0) { check(start, order); 1 }
      else world(start, order).moves.indices.map(step => all(start, order :+ step, left - 1)).sum
    val orders = Start.values.map(all(_, Vector.empty, 5)).sum
    info(s"$orders orders, each ended in two ways; $left of these were left out")
    (2 * orders - left) should be > 50000
  }

  "Long orders at random" should "leave a storage that finds what the repository has" in {
    val random = new Random(92)
    for (_ <- 1 to 20000) {
      val start = Start.values(random.nextInt(3))
      val trial = new World(start)
      val order = Vector.fill(6 + random.nextInt(10)) {
        val step = random.nextInt(trial.moves.size)
        trial.moves(step)()
        step
      }
      check(start, order)
    }
  }
}
