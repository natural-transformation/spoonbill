package spoonbill.internal

import avocet.{Id, StatefulRenderContext, XmlNs}
import avocet.dsl.*
import avocet.dsl.html.*
import avocet.events.EventPhase
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.*
import spoonbill.effect.{Effect, Queue, Reporter, Scheduler}
import spoonbill.effect.syntax.*
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.state.StateManager
import spoonbill.state.javaSerialization.*
import spoonbill.web.PathAndQuery

/**
 * A view that a long-polling entry owns resumes: its page keeps its bridge
 * after a lost poll, and so it can be behind the view. Such a view publishes
 * its revision and its handlers together, as a guarded view that recovers does,
 * and runs a handler only for the display that it was published with.
 */
class ResumingViewSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future] = Effect.futureEffect
  private def result[A](value: Future[A]): A = Await.result(value, 3.seconds)

  private val page = UUID.fromString("11111111-1111-4111-8111-111111111111")

  /** Passes the bindings of a render on, as the session service does, so that event handlers are registered. */
  private def forwarding[B](rc: StatefulRenderContext[B], k: (StatefulRenderContext[B], B) => Unit): StatefulRenderContext[B] =
    new StatefulRenderContext[B] {
      def currentContainerId: Id                                   = rc.currentContainerId
      def currentId: Id                                            = rc.currentId
      def subsequentId: Id                                         = rc.subsequentId
      def openNode(xmlns: XmlNs, name: String): Unit               = rc.openNode(xmlns, name)
      def closeNode(name: String): Unit                            = rc.closeNode(name)
      def setAttr(xmlNs: XmlNs, name: String, value: String): Unit = rc.setAttr(xmlNs, name, value)
      def setStyle(name: String, value: String): Unit              = rc.setStyle(name, value)
      def addTextNode(text: String): Unit                          = rc.addTextNode(text)
      def addMisc(misc: B): Unit                                   = k(rc, misc)
    }

  /** Records what the view reports, its debug lines too. */
  private final class Recording extends Reporter {
    @volatile var debugs   = Vector.empty[String]
    @volatile var warnings = Vector.empty[String]
    @volatile var errors   = Vector.empty[String]
    def error(message: String, cause: Throwable): Unit                = synchronized(errors :+= message)
    def error(message: String): Unit                                  = synchronized(errors :+= message)
    def warning(message: String, cause: Throwable): Unit              = synchronized(warnings :+= message)
    def warning(message: String): Unit                                = synchronized(warnings :+= message)
    def info(message: String): Unit                                   = ()
    def debug(message: String): Unit                                  = synchronized(debugs :+= message)
    def debug(message: String, arg1: Any): Unit                       = ()
    def debug(message: String, arg1: Any, arg2: Any): Unit            = ()
    def debug(message: String, arg1: Any, arg2: Any, arg3: Any): Unit = ()
    def discarded: Int = debugs.count(_ == "Obsolete browser event discarded")
  }

  /**
   * One view, with a button whose handler names the stage it was rendered for,
   * and a route `/five` to stage 5.
   *
   * @param resumes
   *   whether a long-polling entry owns the view. A control case uses an
   *   ordinary unguarded view.
   * @param componentStages
   *   stages that render child components under a shared click handler.
   * @param groupStages
   *   stages that render a component with children of its own next to another
   *   child. In odd stages an ordinary button takes the place of the last
   *   child on each level.
   * @param authorizeProduced
   *   can hold a render after its bindings are collected but before it is published.
   */
  private final class View(
    resumes: Boolean = true,
    componentStages: Set[Int] = Set.empty,
    groupStages: Set[Int] = Set.empty,
    authorizeProduced: Option[Int => Future[Unit]] = None
  ) {
    val worker   = new TimerTestSupport.Worker
    val reports  = new Recording
    given ExecutionContext = worker
    given Reporter         = reports
    val incoming = Queue[Future, String]()
    val frontend = new Frontend[Future](
      incoming.stream,
      None,
      connectionId = Some(ConnectionId.fromUuid(page)),
      resumes = resumes
    )
    @volatile var ran    = Vector.empty[String]
    @volatile var frames = Vector.empty[String]
    // The next readiness check takes this gate, so one event can be held there.
    private val gate = new AtomicReference(Option.empty[Promise[Unit]])
    private val context = Context[Future, Int, Unit]
    import context.*
    private lazy val child = Component[Future, Int, String, Unit](0, "button") { (scope, label, _) =>
      button(
        label,
        scope.event("click") { _ => Future.successful { ran :+= s"$label first" } },
        scope.event("click") { _ => Future.successful { ran :+= s"$label second" } }
      )
    }
    private lazy val group = Component[Future, Int, Int, Unit](0, "group") { (scope, state, _) =>
      import scope.{event as on, *}
      div(
        child(s"inner 1 at $state"),
        if (state % 2 == 0) child(s"inner 2 at $state")
        else button("Act", on("click") { _ => Future.successful { ran :+= s"group $state" } })
      )
    }
    val app = new ApplicationInstance[Future, Int, Unit](
      Qsid.of("resuming-view", UUID.randomUUID().toString),
      frontend,
      StateManager.cached[Future](),
      0,
      state =>
        if (componentStages(state))
          Html(
            body(
              event("click") { _ => Future.successful { ran :+= s"parent $state" } },
              (1 to 5).map(index => child(s"row $index at $state"))
            )
          )
        else if (groupStages(state))
          Html(
            body(
              group(state),
              if (state % 2 == 0) child(s"outer at $state")
              else button("Act", event("click") { _ => Future.successful { ran :+= s"stage $state" } })
            )
          )
        else
          Html(
            body(
              p(s"stage $state"),
              button("Act", event("click") { _ => Future.successful { ran :+= s"stage $state" } })
            )
          ),
      Root,
      Router[Future, Int](
        PartialFunction.empty,
        { case path if path == PathAndQuery.fromString("/five") => _ => Future.successful(5) }
      ),
      (rc, k) => forwarding(rc, k),
      new Scheduler[Future],
      reports,
      PartialFunction.empty,
      Duration.Zero,
      awaitReady = Some(() => gate.getAndSet(None).fold(Future.unit)(_.future)),
      authorizeProduced = authorizeProduced
    )

    def start(): Unit = {
      result(frontend.outgoingMessages.foreach(frame => Effect[Future].delay { frames :+= frame }).start)
      result(app.initialize())
      worker.drain()
      frames = Vector.empty
    }

    /** The id of the button, the target of a click. */
    def target: String =
      app.topLevelComponentInstance.allEventHandlers.keys
        .filter(id => id.`type` == "click" && id.phase == EventPhase.Bubbling)
        .map(_.target.mkString)
        .head

    def send(frame: String): Unit = { result(incoming.enqueue(frame)); worker.drain() }
    def click(revision: Long, counter: Int = 0, at: String = target): Unit =
      send(s"""[7,"$page:$revision:0:$counter:$at:click"]""")
    def plainClick(counter: Int = 0): Unit = send(s"""[0,"$counter:$target:click"]""")
    def change(state: Int): Unit = {
      result(app.topLevelComponentInstance.browserAccess.transition(_ => state))
      worker.drain()
    }

    /** Holds the next event at its readiness check. */
    def hold(): Promise[Unit] = { val held = Promise[Unit](); gate.set(Some(held)); held }

    def close(): Unit = {
      result(frontend.close())
      val done = app.destroy()
      worker.drain()
      result(done)
    }
  }

  "A view that resumes" should "publish its first render as revision 0, with its handlers" in {
    val view = new View
    view.start()
    try {
      view.click(revision = 0L)
      view.ran shouldBe Vector("stage 0")
    } finally view.close()
  }

  it should "keep child and parent handlers on the published revision while its replacement waits" in {
    val checking = Promise[Int]()
    val allow = Promise[Unit]()
    val view = new View(
      componentStages = Set(0, 1),
      authorizeProduced = Some(state => { checking.trySuccess(state); allow.future })
    )
    view.start()
    try {
      val first = "1_1_1"
      val last  = "1_1_5"
      view.change(1)
      result(checking.future) shouldBe 1
      // The next render has already updated all five children.
      view.click(revision = 0L, at = first)
      val initial = Vector("row 1 at 0 first", "row 1 at 0 second", "parent 0")
      view.ran shouldBe initial

      allow.success(())
      view.worker.drain()
      view.click(revision = 0L, counter = 1, at = first)
      view.reports.discarded shouldBe 1
      view.ran shouldBe initial

      view.click(revision = 1L, at = last)
      view.click(revision = 1L, counter = 1, at = first)
      view.ran shouldBe initial ++ Vector(
        "row 5 at 1 first", "row 5 at 1 second", "parent 1",
        "row 1 at 1 first", "row 1 at 1 second", "parent 1"
      )
      view.reports.errors shouldBe empty
    } finally {
      allow.trySuccess(())
      view.close()
    }
  }

  it should "publish only the current bindings when ordinary elements replace children at the same ids" in {
    val view = new View(componentStages = Set(0))
    view.start()
    try {
      view.change(1)
      // The first button became a paragraph. The second now belongs to the parent.
      view.click(revision = 1L, at = "1_1_1")
      view.ran shouldBe empty
      view.click(revision = 1L, at = "1_1_2")
      view.ran shouldBe Vector("stage 1")
      view.reports.errors shouldBe empty
    } finally view.close()
  }

  it should "keep surviving handlers and drop replaced siblings at both levels" in {
    val view = new View(groupStages = Set(0, 1))
    view.start()
    try {
      view.change(1)
      // Ordinary buttons replace the second inner child and the group's sibling.
      view.click(revision = 1L, at = "1_1_1_1")
      view.click(revision = 1L, at = "1_1_1_2")
      view.click(revision = 1L, at = "1_1_2")
      view.ran shouldBe Vector("inner 1 at 1 first", "inner 1 at 1 second", "group 1", "stage 1")
      view.reports.errors shouldBe empty
    } finally view.close()
  }

  it should "discard a click from a page that is behind, and count it" in {
    val view = new View
    view.start()
    try {
      view.change(1)
      view.frames.count(_.startsWith("[4,")) shouldBe 1
      view.click(revision = 0L)
      view.ran shouldBe empty
      view.reports.discarded shouldBe 1
      view.reports.errors shouldBe empty
    } finally view.close()
  }

  it should "discard a held click when a render is published before its handler is selected" in {
    val view = new View
    view.start()
    try {
      // The click is current when it arrives and waits at its readiness check.
      val held = view.hold()
      view.click(revision = 0L)
      view.ran shouldBe empty
      // A render is published meanwhile. Then the handler is selected.
      view.change(1)
      held.success(())
      view.worker.drain()
      view.ran shouldBe empty
      view.reports.discarded shouldBe 1
    } finally view.close()
  }

  it should "run the handler of the new stage after the page has caught up" in {
    val view = new View
    view.start()
    try {
      view.change(1)
      view.click(revision = 1L)
      view.ran shouldBe Vector("stage 1")
      view.reports.discarded shouldBe 0
    } finally view.close()
  }

  it should "run a click from before a property was set on another element, until the next render" in {
    val view = new View
    view.start()
    try {
      // The paragraph next to the button.
      result(view.frontend.setProperty(Id("1_1_1"), "title", "set"))
      view.worker.drain()
      view.click(revision = 0L)
      view.ran shouldBe Vector("stage 0")
      // The render is revision 2. The page shows the property set, revision 1.
      view.change(1)
      view.click(revision = 1L, counter = 1)
      view.ran shouldBe Vector("stage 0")
      view.reports.discarded shouldBe 1
      view.click(revision = 2L, counter = 1)
      view.ran shouldBe Vector("stage 0", "stage 1")
    } finally view.close()
  }

  // The disable has already been published when the view selects the handler.
  it should "discard a click from before a property was set on the clicked button" in {
    val view = new View
    view.start()
    try {
      result(view.frontend.setProperty(Id(view.target), "disabled", "true"))
      view.worker.drain()
      view.click(revision = 0L)
      view.ran shouldBe empty
      view.reports.discarded shouldBe 1
    } finally view.close()
  }

  it should "discard a custom callback of an older revision, and run one of the current revision" in {
    val view = new View
    view.start()
    try {
      @volatile var calls = Vector.empty[String]
      result(view.frontend.registerCustomCallback("cb")(arg => Future.successful { calls :+= arg }))
      view.change(1)
      view.send(s"""[7,"$page:0:1:cb:old"]""")
      calls shouldBe empty
      view.reports.discarded shouldBe 1
      view.send(s"""[7,"$page:1:1:cb:current"]""")
      calls shouldBe Vector("current")
    } finally view.close()
  }

  // Another function can take the name of a callback at any time, and no revision tells when.
  it should "discard a custom callback from before a property set, so that no other function gets its argument" in {
    val view = new View
    view.start()
    try {
      @volatile var calls = Vector.empty[String]
      def confirm(item: String): Unit =
        result(view.frontend.registerCustomCallback("confirm")(arg => Future.successful { calls :+= s"$item($arg)" }))
      confirm("A")
      result(view.frontend.setProperty(Id("1_1_1"), "title", "set"))
      view.worker.drain()
      confirm("B")
      view.send(s"""[7,"$page:0:1:confirm:late"]""")
      calls shouldBe empty
      view.reports.discarded shouldBe 1
      view.send(s"""[7,"$page:1:1:confirm:fresh"]""")
      calls shouldBe Vector("B(fresh)")
    } finally view.close()
  }

  it should "handle a history event of an older revision" in {
    val view = new View
    view.start()
    try {
      view.change(1)
      view.send(s"""[7,"$page:0:3:/five"]""")
      // The browser has changed its URL already. The router moves the state on.
      view.frames.exists(_.contains("stage 5")) shouldBe true
    } finally view.close()
  }

  it should "run no handler for a DOM event or a custom callback without the envelope, and report both" in {
    val view = new View
    view.start()
    try {
      @volatile var calls = Vector.empty[String]
      result(view.frontend.registerCustomCallback("cb")(arg => Future.successful { calls :+= arg }))
      view.plainClick()
      view.send("""[1,"cb:plain"]""")
      view.ran shouldBe empty
      calls shouldBe empty
      view.reports.warnings.count(_.contains("without a view revision")) shouldBe 2
      // The view goes on: an event with the envelope still runs.
      view.click(revision = 0L)
      view.ran shouldBe Vector("stage 0")
    } finally view.close()
  }

  it should "run no handler for a revision that it never published" in {
    val view = new View
    view.start()
    try {
      view.click(revision = 3L)
      view.ran shouldBe empty
    } finally view.close()
  }

  "An unguarded view that does not resume" should "still run a click without the envelope" in {
    val view = new View(resumes = false)
    view.start()
    try {
      view.change(1)
      view.plainClick()
      view.ran shouldBe Vector("stage 1")
      view.reports.warnings shouldBe empty
    } finally view.close()
  }
}
