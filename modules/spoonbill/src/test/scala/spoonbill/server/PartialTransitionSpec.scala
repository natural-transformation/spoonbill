package spoonbill.server

import avocet.Id
import avocet.dsl.*
import avocet.dsl.html.*
import java.util.concurrent.{Executors, LinkedBlockingQueue, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.{Component, Context, Extension, Qsid}
import spoonbill.core.auth.BrowserPolicy
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.core.security.Versions.ViewOwnershipEpoch
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Queue, Reporter, Scheduler, Stream}
import spoonbill.internal.{ComponentInstance, EventRegistry, Frontend}
import spoonbill.state.StateManager
import spoonbill.state.javaSerialization.*
import spoonbill.web.{PathAndQuery, Request}

/**
 * Which partial transitions a real guarded view writes. A written state runs
 * `onState` and gives the page a new revision, and an event from before a new
 * revision can be lost.
 */
final class PartialTransitionSpec extends AnyWordSpec with Matchers with BeforeAndAfterAll {
  import PartialTransitionSpec.*

  private val executor             = Executors.newFixedThreadPool(8)
  private given ExecutionContext   = ExecutionContext.fromExecutor(executor)
  private given Effect[Future]     = Effect.futureEffect
  override def afterAll(): Unit    = { executor.shutdownNow(); () }
  private def get[A](f: Future[A]) = Await.result(f, 10.seconds)

  private type Access = Context.BaseAccess[Future, Page, String]

  private val everybody = new SessionAccessControl[Future, Page] {
    def authorizeHttp(request: Request.Head, page: Page): Future[Unit] = Future.unit
    def open(qsid: Qsid, request: Request.Head, connection: ConnectionId): Future[SessionGuard[Future, Page]] =
      Future.successful(new SessionGuard[Future, Page] {
        def applicationStateInitialization      = ApplicationStateInitialization.Retained[Future]()
        override def ownershipEpoch             = Some(ViewOwnershipEpoch.initial)
        def authorize(page: Page): Future[Unit] = Future.unit
        def connected(page: Page): Future[Page] = Future.successful(page)
        def close(): Future[Unit]               = Future.unit
      })
  }
  private val origin = "http://localhost"
  private val policy = BrowserPolicy
    .parse(
      "test-binding",
      "test-session",
      Set(origin),
      secureCookies = false,
      cookieMaxAgeSeconds = 60L,
      logoutRedirect = None
    )
    .fold(errors => fail(errors.mkString(", ")), identity)

  /** One browser that is connected to its view and only reads. */
  private final class Browser {
    private val frames = new LinkedBlockingQueue[String]()
    val states         = new LinkedBlockingQueue[Page]()
    private val opened    = Promise[Access]()
    private val destroyed = Promise[Unit]()
    private val service = spoonbillService[Future, Page, String](
      SpoonbillServiceConfig(
        stateLoader = StateLoader.default(Page(0, Some("part"))),
        sessionMode = SessionMode.CustomGuard(
          everybody,
          Some(
            AuthenticationCompletionConfig[Future](
              policy,
              deliver = (_, _) => Future.successful(None),
              logout = (_, _) => Future.unit
            )
          )
        ),
        document = page => Html(body(p(s"count ${page.count}, ${page.part.getOrElse("no part")}"))),
        extensions = List(Extension.pure[Future, Page, String]("the access of the test") { access =>
          opened.success(access)
          Extension.Handlers[Future, Page, String](
            onState = page => { states.add(page); Future.unit },
            onDestroy = _ => { destroyed.trySuccess(()); Future.unit }
          )
        })
      )
    )
    private val silent = new Stream[Future, Bytes] {
      private val end                   = Promise[Option[Bytes]]()
      def pull(): Future[Option[Bytes]] = end.future
      def cancel(): Future[Unit]        = { end.trySuccess(None); Future.unit }
    }
    private def request(path: PathAndQuery, input: Stream[Future, Bytes]) =
      Request(Request.Method.Get, path, Seq("origin" -> origin), None, input).withCookie("deviceId", "test-device")
    private def read(output: Stream[Future, Bytes]): Future[Unit] = output.pull().flatMap {
      case Some(bytes) => frames.add(bytes.asUtf8String); read(output)
      case None        => Future.unit
    }
    get(for {
      page <- service.service.http(request(PathAndQuery.Root, Stream.empty))
      html <- page.body.fold(Bytes.empty)(_ ++ _).map(_.asUtf8String)
      field = (name: String) => s"$name:'([^']+)'".r.findFirstMatchIn(html).fold(fail(s"no $name in $html"))(_.group(1))
      path = PathAndQuery.Root / "bridge" / "web-socket" / field("sid") :?
               ("__spoonbill_location" -> "/") :& ("__spoonbill_render" -> field("render"))
      socket <- service.service.ws(WebSocketRequest(request(path, silent), Seq("json")))
    } yield { read(socket.output); () })

    val access: Access = get(opened.future)

    /** The next revision that the page gets, and its patch. */
    def nextRevision(): (Int, String) = {
      val patch = """\[20,"[^"]+","\d+","(\d+)",(.*)\]""".r
      Iterator
        .continually(Option(frames.poll(10, TimeUnit.SECONDS)).getOrElse(fail("no more frames")))
        .collectFirst { case patch(revision, change) => revision.toInt -> change }
        .getOrElse(fail("no patch"))
    }

    /** The revision after connecting, which writes the state once. */
    val connected: Int = nextRevision()._1

    /** Returns once the view is gone. A view stops its components before it destroys its extensions. */
    def close(): Unit = { service.close(); get(destroyed.future.flatMap(_ => service.termination)) }
  }

  private def browsing(test: Browser => Any): Unit = {
    val browser = new Browser
    try { test(browser); () }
    finally browser.close()
  }

  /** Take the place of the render loop so the test decides when the render finishes. */
  private def finishRender(complete: ComponentInstance.PartialTurn => Unit): Boolean = {
    given Reporter = Reporter.PrintReporter
    val component = new Component[Future, Page, Unit, String](Page(0, None)) {
      def render(parameters: Unit, page: Page): context.Node = p("never rendered")
    }
    val frontend = new Frontend[Future](Queue[Future, String]().stream, None)
    val renders  = Queue[Future, (Id, Any, Option[Effect.Promise[Unit]])]()
    val instance = new ComponentInstance[Future, Page, String, Page, Unit, String](
      Id.TopLevel,
      Qsid.of("partial", "transition"),
      frontend,
      new EventRegistry(frontend),
      StateManager.cached[Future](),
      component,
      renders,
      (context, _) => context,
      new Scheduler[Future],
      Reporter.PrintReporter,
      PartialFunction.empty
    )
    val worker = get(instance.initialize())
    try {
      val access = instance.browserAccess
      val update = access.maybeTransitionForce { case page => page.copy(count = 1) }
      // The next turn can answer only after the update has queued its render.
      get(access.maybeTransitionForce { case page if page.count == 0 => page }) shouldBe false
      update.isCompleted shouldBe false
      get(renders.dequeueAll()) match {
        case Seq((_, _, Some(turn: ComponentInstance.PartialTurn))) => complete(turn)
        case _ => fail("Expected one render for the partial transition")
      }
      get(update)
    } finally {
      get(frontend.close())
      get(instance.destroy())
      get(worker.join())
      get(renders.close())
      get(renders.dequeueAll()).foreach(_._3.foreach(_(Left(new SessionAccessDenied))))
    }
  }

  "maybeTransition" should {
    "leave the page alone where the function is not defined" in browsing { browser =>
      for (_ <- 1 to 3) get(browser.access.maybeTransition { case page if page.count > 0 => page })
      get(browser.access.transitionForce(_.copy(count = 1)))
      val (revision, change) = browser.nextRevision()
      revision shouldBe browser.connected + 1
      change should include("count 1")
      Seq.fill(2)(browser.states.poll(10, TimeUnit.SECONDS).count) shouldBe Seq(0, 1)
      browser.states.poll(200, TimeUnit.MILLISECONDS) shouldBe null
    }

    "still request a render where the function returns the same state" in browsing { browser =>
      get(browser.access.maybeTransition { case page => page })
      browser.nextRevision()._1 shouldBe browser.connected + 1
    }

    "run the function once, behind an earlier transition that is still running" in browsing { browser =>
      val earlier = Promise[Page]()
      val guards  = new AtomicInteger()
      browser.access.transitionAsync(_ => earlier.future)
      browser.access.maybeTransition {
        case page if { guards.incrementAndGet(); page.count == 7 } => page.copy(count = 8)
      }
      earlier.success(Page(7, None))
      // The writes, not the patches: a render shows the newest state, so the first patch can show 8 already.
      Seq.fill(3)(browser.states.poll(10, TimeUnit.SECONDS).count) shouldBe Seq(0, 7, 8)
      guards.get() shouldBe 1
    }
  }

  "maybeTransitionForce" should {
    "tell whether the function applied, after the render if it did" in browsing { browser =>
      get(browser.access.maybeTransitionForce { case page if page.count == 5 => page }) shouldBe false
      get(browser.access.maybeTransitionForce { case page if page.count == 0 => page.copy(count = 1) }) shouldBe true
      val (revision, change) = browser.nextRevision()
      revision shouldBe browser.connected + 1
      change should include("count 1")
    }

    "finish a skipped turn immediately while the preceding update waits for publication" in {
      finishRender(_.rendered()) shouldBe true
    }

    "propagate a render failure to the caller" in {
      val failure = new IllegalStateException("render failed")
      the[IllegalStateException] thrownBy finishRender(_(Left(failure))) shouldBe failure
    }

    "fail with what the function throws, and write nothing" in browsing { browser =>
      val failure = new IllegalStateException("from the function")
      the[IllegalStateException] thrownBy get(browser.access.maybeTransitionForce { case _ => throw failure }) shouldBe failure
      get(browser.access.transitionForce(_.copy(count = 2)))
      browser.nextRevision()._1 shouldBe browser.connected + 1
    }

    "fail once the view is closed" in browsing { browser =>
      browser.close()
      a[SessionAccessDenied] should be thrownBy get(browser.access.maybeTransitionForce { case page => page })
    }
  }

  "A scoped access" should {
    "leave the page alone where the state has no such part" in browsing { browser =>
      val part = browser.access.imap[String](
        { case Page(_, Some(value)) => value },
        { case (page, value) => page.copy(part = Some(value)) }
      )
      get(part.maybeTransitionForce { case value => value + " of the page" }) shouldBe true
      browser.nextRevision()._2 should include("part of the page")
      get(browser.access.transitionForce(_.copy(part = None)))
      browser.nextRevision()._1 shouldBe browser.connected + 2
      get(part.maybeTransitionForce { case value => value + "!" }) shouldBe false
      get(part.maybeTransition { case value => value + "!" })
      get(browser.access.transitionForce(_.copy(count = 9)))
      browser.nextRevision()._1 shouldBe browser.connected + 3
    }

    "leave the page alone where the state cannot take the new part" in browsing { browser =>
      val runs = new AtomicInteger()
      val digit = browser.access.imap[Int](
        { case page => page.count },
        { case (page, count) if count < 10 => page.copy(count = count) }
      )
      get(digit.maybeTransitionForce { case 0 => 8 }) shouldBe true
      browser.nextRevision()._1 shouldBe browser.connected + 1
      // The function applies, but its result has no place in the page.
      get(digit.maybeTransitionForce { case 8 => runs.incrementAndGet(); 10 }) shouldBe false
      get(digit.maybeTransition { case 8 => runs.incrementAndGet(); 10 })
      get(browser.access.transitionForce(_.copy(part = None)))
      browser.nextRevision()._1 shouldBe browser.connected + 2
      runs.get() shouldBe 2
    }
  }
}

object PartialTransitionSpec {
  final case class Page(count: Int, part: Option[String])
}
