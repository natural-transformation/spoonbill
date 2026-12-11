package spoonbill.server.internal.services

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Future, Promise}
import scala.concurrent.duration.*
import spoonbill.effect.{Effect, Queue}
import spoonbill.server.SessionAccessDenied

/**
 * The life of one page of a custom guard, in every order of six steps out of
 * seven kinds. A small model says what each step does. Its one rule beside the rules of
 * before: a render drops the state of a page whose lifetime is over, unless an
 * attach of the page runs or one has acquired the state.
 */
class GuardedPageOrdersSpec extends AnyFlatSpec with Matchers {
  import GuardedPageFixture.*
  private given Effect[Future] = Effect.futureEffect

  private enum Step {
    /** The page connects. Its guard starts to open. */
    case Connect

    /** The guard that opens has opened, or has refused the page. */
    case Open, Refuse

    /** The connection of the view closes. */
    case Close

    /** A lifetime passes, or some of it. */
    case Lifetime, Moment

    /** Another page is rendered. */
    case Render
  }

  /** What the page has: no connection, one whose guard is opening, or a view. */
  private enum Attach { case Away, Opening, Viewed }

  /**
   * @param age
   *   how long the page has waited for an attach, or none when nothing can expire
   * @param held
   *   whether the attach that opens took the record of the page
   * @param retired
   *   whether the page had a view that closed
   * @param gone
   *   whether the state of the page has expired
   */
  private final case class Model(
    attach: Attach,
    age: Option[FiniteDuration],
    held: Boolean = false,
    retired: Boolean = false,
    gone: Boolean = false
  ) {
    def enabled: Vector[Step] = Vector(Step.Lifetime, Step.Moment, Step.Render, Step.Connect) ++ (attach match {
      case Attach.Away    => Vector.empty
      case Attach.Opening => Vector(Step.Open, Step.Refuse)
      case Attach.Viewed  => Vector(Step.Close)
    })

    /** The state after the step, and the answer that the step makes visible. */
    def after(step: Step): (Model, String) = step match {
      case Step.Connect if attach != Attach.Away => (this, "denied")
      case Step.Connect if gone                  => (this, "reload")
      case Step.Connect                          => (copy(attach = Attach.Opening, age = None, held = age.nonEmpty), "waits")
      case Step.Open                             => (copy(attach = Attach.Viewed, held = false), "view")
      case Step.Refuse => (copy(attach = Attach.Away, age = Option.when(held)(Duration.Zero), held = false), "denied")
      case Step.Close    => (copy(attach = Attach.Away, retired = true), "")
      case Step.Lifetime => (copy(age = age.map(_ + 11.seconds)), "")
      case Step.Moment   => (copy(age = age.map(_ + 4.seconds)), "")
      case Step.Render   => if (age.exists(_ > 10.seconds)) (copy(age = None, gone = true), "") else (this, "")
    }
  }
  private val rendered = Model(Attach.Away, Some(Duration.Zero))

  /** One service and one page of it, for one order of the steps. */
  private final class Run {
    val storage         = new Memory()
    val f               = new GuardedPageFixture(Some(storage))
    val page            = f.render()
    private var gate    = Promise[Unit]()
    private var input   = Queue[Future, String]()
    private var opening = Future.failed[SessionStart[Future]](new NoSuchElementException)
    f.opening = () => gate.future

    def apply(step: Step): String = step match {
      case Step.Connect =>
        val (entry, incoming) = (Promise[Unit](), Queue[Future, String]())
        val before            = f.opened.get()
        val kept              = gate
        gate = entry
        val attach = f.attach(page, incoming)
        // A connection that the service refuses at once opens no guard.
        if (f.opened.get() == before) gate = kept
        else { input = incoming; opening = attach }
        outcome(attach)
      case Step.Open   => gate.success(()); f.worker.drain(); outcome(opening)
      case Step.Refuse => gate.failure(new SessionAccessDenied); f.worker.drain(); outcome(opening)
      case Step.Close  => f.close(input); ""
      case Step.Lifetime => f.advance(11.seconds); ""
      case Step.Moment   => f.advance(4.seconds); ""
      case Step.Render   => f.render(); ""
    }
  }

  /** Every order of `length` steps that the model allows. */
  private def orders(length: Int): Iterator[Vector[Step]] = {
    def from(model: Model, left: Int): Iterator[Vector[Step]] =
      if (left == 0) Iterator(Vector.empty)
      else model.enabled.iterator.flatMap(step => from(model.after(step)._1, left - 1).map(step +: _))
    from(rendered, length)
  }

  "A page of a custom guard" should "have its state until it expires, and its view whenever it connects before, in every order" in {
    var count = 0
    for (order <- orders(6)) withClue(s"${order.mkString(", ")}: ") {
      val run   = new Run
      var model = rendered
      order.foreach { step =>
        val (next, answer) = model.after(step)
        withClue(s"at $step: ")(run(step) shouldBe answer)
        model = next
        (run.storage.holds(run.page), run.f.hasView(run.page)) shouldBe (!model.gone, model.attach == Attach.Viewed)
      }
      count += 1
    }
    info(s"$count orders")
    count should be > 5000
  }

  it should "leave no state behind but that of an attach, a view or a view that closed, in every order" in {
    for (order <- orders(5)) withClue(s"${order.mkString(", ")}: ") {
      val run = new Run
      order.foreach(run(_))
      val model = order.foldLeft(rendered)(_.after(_)._1)
      // Every record expires, and a render drops what is left.
      run.f.advance(11.seconds)
      run.f.render()
      run.f.sessions.freshPageRecords shouldBe 1
      run.storage.holds(run.page) shouldBe (model.attach != Attach.Away || model.retired)
    }
  }
}
