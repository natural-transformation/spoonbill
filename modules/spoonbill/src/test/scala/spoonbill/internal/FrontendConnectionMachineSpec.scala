package spoonbill.internal

import avocet.Id
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

final class FrontendConnectionMachineSpec extends AnyFlatSpec with Matchers {
  import FrontendConnectionMachine.*

  private val click  = Input.DomEvent(Id("1_9"))
  private val inputs = Seq(click, Input.Callback, Input.History)

  "Frontend connection" should "publish one baseline and contiguous revisions only while live" in {
    canPublish(initial, false) shouldBe false
    canPublish(initial, true) shouldBe true
    val baseline = published(initial, true)
    baseline.view shouldBe View.Published(0L, 0L)
    canPublish(baseline, true) shouldBe false
    canPublish(baseline, false) shouldBe true
    val patch = published(baseline, false)
    patch.view shouldBe View.Published(1L, 1L)
    for (input <- inputs) withClue(input) {
      revision(initial, 0L, input) shouldBe Revision.Denied
      revision(patch, -1L, input) shouldBe Revision.Denied
      revision(patch, 2L, input) shouldBe Revision.Denied
      revision(patch, 0L, input) shouldBe Revision.Obsolete
      revision(patch, 1L, input) shouldBe Revision.Current
    }
    canPublish(patch.copy(view = View.Published(maxCounter, maxCounter)), false) shouldBe false
    canPublish(close(patch), false) shouldBe false
    canPublish(replace(patch).get, false) shouldBe false
    published(close(patch), false).status shouldBe Status.Closed
    published(published(patch, false), false).view shouldBe View.Published(3L, 3L)
  }

  it should "keep the handlers of the last render in force across direct property sets" in {
    val render = published(published(initial, true), false)
    val sets   = propertySet(propertySet(render, Id("1_2")), Id("1_3"))
    sets.view shouldBe View.Published(3L, 1L, Map(Id("1_2") -> 2L, Id("1_3") -> 3L))
    // Events on other elements, and a history change.
    for (input <- Seq(Input.DomEvent(Id("1_4")), Input.DomEvent(Id("1_4_2")), Input.History)) withClue(input) {
      revision(sets, 0L, input) shouldBe Revision.Obsolete
      (1L to 3L).foreach(revision(sets, _, input) shouldBe Revision.Current)
      revision(sets, 4L, input) shouldBe Revision.Denied
    }
    // The next render replaces them, for all input from before it.
    val next = published(sets, false)
    next.view shouldBe View.Published(4L, 4L)
    for (input <- inputs; old <- 1L to 3L) withClue(input -> old)(revision(next, old, input) shouldBe Revision.Obsolete)
    propertySet(initial, Id("1_2")) shouldBe initial
  }

  // Another function can take the name of a callback at any time, and no revision tells when.
  it should "accept a custom callback of the current revision only" in {
    val set = propertySet(propertySet(published(initial, true), Id("1_2")), Id("1_3"))
    (0L to 1L).foreach(revision(set, _, Input.Callback) shouldBe Revision.Obsolete)
    revision(set, 2L, Input.Callback) shouldBe Revision.Current
    revision(set, 3L, Input.Callback) shouldBe Revision.Denied
  }

  it should "make an event obsolete when a property was set on its element, inside it or around it" in {
    val set = propertySet(propertySet(published(initial, true), Id("1_2_3")), Id("1_5"))
    // Set as revision 1. An event that names revision 1 or 2 was made after it.
    def event(at: Long, target: String) = revision(set, at, Input.DomEvent(Id(target)))
    for (target <- Seq("1_2_3", "1_2_3_1", "1_2", "1")) {
      event(0L, target) shouldBe Revision.Obsolete
      event(2L, target) shouldBe Revision.Current
    }
    event(1L, "1_2_3") shouldBe Revision.Current
    event(1L, "1_5") shouldBe Revision.Obsolete
    for (target <- Seq("1_2_4", "1_2_31", "1_3")) event(0L, target) shouldBe Revision.Current
  }

  it should "inspect property sets only until a newer related change rules out the click" in {
    // The target has a changed ancestor and descendant, then an unrelated sibling changes.
    val changes = scala.collection.immutable.ListMap(Id("1_2") -> 2L, Id("1_2_3_4") -> 3L, Id("1_2_5") -> 4L)
    var visited = 0
    val observed = new scala.collection.immutable.AbstractMap[Id, Long] {
      def get(key: Id): Option[Long] = changes.get(key)
      def removed(key: Id): Map[Id, Long] = changes.removed(key)
      def updated[V >: Long](key: Id, value: V): Map[Id, V] = changes.updated(key, value)
      def iterator: Iterator[(Id, Long)] = changes.iterator.map { entry => visited += 1; entry }
    }
    val state = initial.copy(view = View.Published(4L, 1L, observed))
    val event = Input.DomEvent(Id("1_2_3"))

    // Admission checks only the published range before authorization, even for an obsolete click.
    inBounds(initial, 0L) shouldBe false
    inBounds(state, -1L) shouldBe false
    (0L to 4L).foreach(at => inBounds(state, at) shouldBe true)
    inBounds(state, 5L) shouldBe false
    revision(state, 4L, event) shouldBe Revision.Current
    revision(state, 0L, event) shouldBe Revision.Obsolete
    visited shouldBe 0
    revision(state, 1L, event) shouldBe Revision.Obsolete
    visited shouldBe 1
    revision(state, 2L, event) shouldBe Revision.Obsolete
    revision(state, 3L, event) shouldBe Revision.Current
  }

  it should "preserve replacement identity across either close ordering" in {
    val replacement = replace(initial).get
    live(replacement) shouldBe false
    closed(replacement) shouldBe false
    replace(replacement) shouldBe None
    close(replacement) shouldBe replace(close(initial)).get
    replacing(close(replacement)) shouldBe true
    closed(close(replacement)) shouldBe true
    close(close(initial)) shouldBe close(initial)
  }

  it should "keep navigation, observed departure and handled departure independent" in {
    val departed = depart(navigate(initial), 9L)
    departed.navigation shouldBe 1L
    departed.departure shouldBe 9L
    depart(departed, 3L) shouldBe departed
    val handled = handleDeparture(departed, 5L).get
    handled.departure shouldBe 9L
    handled.handledDeparture shouldBe 5L
    handleDeparture(handled, 5L) shouldBe None
    navigate(close(handled)).status shouldBe Status.Closed
  }

  "Frontend close ownership" should "produce the ordered cleanup commands only for the first claim" in {
    import FrontendCloseMachine.*
    val (claimed, steps) = FrontendCloseMachine.close(FrontendCloseMachine.State.Unclaimed)
    steps shouldBe List(
      Command.FailActions,
      Command.CancelDownloads,
      Command.CloseStrings,
      Command.CloseForms,
      Command.CloseFiles,
      Command.CloseFileNames,
      Command.CloseSensitiveOutcomes,
      Command.CloseSensitiveRuntime,
      Command.CancelOutput,
      Command.CancelActions,
      Command.CloseRacks,
      Command.CancelInput
    )
    FrontendCloseMachine.close(claimed) shouldBe (claimed -> Nil)
  }

  "Frontend pending registry" should "detach once, reject late ownership, and preserve a replaced key" in {
    val registry = new FrontendPendingRegistry[String, String]
    registry.put("one", "first") shouldBe true
    registry.put("one", "replacement") shouldBe true
    registry.put("two", "second") shouldBe true
    registry.remove("one") shouldBe Some("replacement")
    registry.close() shouldBe List("second")
    registry.close() shouldBe Nil
    registry.select("two")(identity) shouldBe None
    registry.remove("two") shouldBe None
    registry.put("late", "third") shouldBe false
  }

  it should "keep lookup and selection under one registry lock" in {
    val registry = new FrontendPendingRegistry[String, String]
    registry.put("id", "available") shouldBe true
    val selected = registry.select("id") { entry =>
      Thread.holdsLock(registry) shouldBe true
      entry
    }
    selected shouldBe Some("available")
  }

  "An unguarded view that resumes" should "publish its first render as revision 0 and count each DOM frame" in {
    // The accepted first render of a view of a long-polling entry is the page's
    // display 0: the page was rendered by the server, and nothing is sent.
    val first = published(initial, reset = true)
    first.view shouldBe View.Published(0L, 0L)
    revision(first, 0L, click) shouldBe Revision.Current
    val frames = (1 to 3).scanLeft(first)((state, _) => published(state, reset = false))
    frames.map(_.view) shouldBe Vector(0L, 1L, 2L, 3L).map(n => View.Published(n, n))
    val third = frames.last
    // A user event names the revision that the page showed.
    revision(third, 3L, click) shouldBe Revision.Current
    revision(third, 2L, click) shouldBe Revision.Obsolete
    revision(third, 0L, click) shouldBe Revision.Obsolete
    revision(third, 4L, click) shouldBe Revision.Denied
    revision(third, -1L, click) shouldBe Revision.Denied
    // Before its first render a view has no handlers to select.
    revision(initial, 0L, click) shouldBe Revision.Denied
  }

  it should "refuse browser input that names no revision, and nothing else" in {
    // (resumes, browser input, revision) -> refused as unrevised
    val table = List(
      (true, true, None)        -> true,
      (true, true, Some(3L))    -> false,
      (true, false, None)       -> false, // history and programmatic transitions
      (false, true, None)       -> false, // a view that does not resume
      (false, false, None)      -> false
    )
    for (((resumes, browserInput, expected), refused) <- table)
      withClue((resumes, browserInput, expected))(unrevised(resumes, browserInput, expected) shouldBe refused)
  }

  it should "check a browser callback against its revision right before it runs, and run any other action" in {
    // (resumes, browser input) -> checked right before it runs
    val table = List(
      (true, true)   -> true,
      (true, false)  -> false, // history and programmatic transitions always run
      (false, true)  -> false, // a view that does not resume runs its callbacks directly
      (false, false) -> false
    )
    for (((resumes, browserInput), checked) <- table)
      withClue((resumes, browserInput))(checkedBeforeRun(resumes, browserInput) shouldBe checked)
  }

  it should "close a view whose input fails when it is guarded or resumes, and no other" in {
    // (guarded, resumes) -> the view closes when its input fails
    val table = List(
      (true, false)  -> true,  // a guarded view, as on main
      (false, true)  -> true,  // a view of a long-polling entry: else it stays deaf while its polls keep it
      (false, false) -> false, // an unguarded WebSocket view keeps the failure in its input, as on main
      (true, true)   -> true
    )
    for (((guarded, resumes), closes) <- table)
      withClue((guarded, resumes))(closesOnFailedInput(guarded, resumes) shouldBe closes)
  }
}
