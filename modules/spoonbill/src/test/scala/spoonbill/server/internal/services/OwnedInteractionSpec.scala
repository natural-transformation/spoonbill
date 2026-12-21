package spoonbill.server.internal.services

import avocet.dsl.*
import avocet.dsl.html.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import spoonbill.{Context, Qsid, Router}
import spoonbill.action.StateUpdate
import spoonbill.effect.{Queue, Reporter, Scheduler}
import spoonbill.internal.{ApplicationInstance, Frontend}
import spoonbill.internal.TimerTestSupport.{Deadlines, Reports, Worker}
import spoonbill.server.SpoonbillServiceConfig
import spoonbill.state.StateSerializer
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.{InMemoryLease, InMemoryPageStore, PageStoreClock, StateRepository}
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.timer.DelayDuration

final class OwnedInteractionSpec extends AnyFlatSpec with Matchers {
  private val ctx = Context[Future, Int, Unit]
  private val tick = DelayDuration.from(1.millis).toOption.get
  private val qsid = Qsid.of("device", "session")
  private def await[A](value: Future[A]): A = Await.result(value, 3.seconds)

  // Keep the application alive after the store has fenced it. The live
  // controls throw the same public exception from application code.
  private final class View(lose: Boolean) {
    val worker = new Worker
    val time = new Deadlines
    val reports = new Reports
    given Reporter = reports
    given ExecutionContext = worker
    val input = Queue[Future, String]()
    val error = new StateRepository.Rejected(Rejection.Lost)
    var calls = 0
    var afterInput: () => Unit = () => ()
    private val clock = new PageStoreClock(
      Limits(Millis(10000), Millis(30000), Millis(1000), Millis(5000), 1, 1, 1, 16, 8, 4096)
    )
    private val pages = InMemoryPageStore.open[Future](clock.store, InMemoryLease.Settings(Millis(5000), 4),
      new clock.Timer, reporter = reports, shutdownExecutor = worker).toOption.get

    def revoke(): Unit = if (lose) pages.close()
    def application(): Nothing = { calls += 1; throw error }
    def fire(): Unit = { time.advance(1.millis); time.fire() }

    def run(
      document: => ctx.Node,
      label: String,
      closes: Boolean = lose,
      router: Router[Future, Int] = Router.empty[Future, Int],
      observer: Option[ApplicationInstance.Observer[Int, Unit]] = None,
      delayedRender: FiniteDuration = Duration.Zero,
      writeSerializer: StateSerializer[Int] = serializer[Int]
    )(trigger: ApplicationInstance[Future, Int, Unit] => Unit): Unit =
      try {
        val page = await(pages.render(qsid.viewKey, 7, Millis(30000))(Future.successful(_))).toOption.get
        await(pages.claim(page, Retention.Discard) { view =>
          given StateSerializer[Int] = writeSerializer
          val owner = new PageOwner[Future](page, view)
          val admitted = input.stream.mapAsync(message => owner(message).map { frame =>
            afterInput()
            frame
          }(ExecutionContext.parasitic))
          val frontend = new Frontend[Future](admitted, None, beforeUserCallback = Some(() => owner(())),
            outputAdmission = Some(owner))
          val config = SpoonbillServiceConfig[Future, Int, Unit](
            stateLoader = (_, _) => Future.successful(7), document = _ => document, reporter = reports
          )(worker)
          val service = new PageService(config)
          val app = new ApplicationInstance[Future, Int, Unit](
            qsid, frontend, view.attachedManager, 7, config.document, config.rootPath, router,
            (rc, k) => service.setupStatefulProxy(rc, qsid, k, Some(page)),
            Scheduler[Future], reports, PartialFunction.empty, delayedRender,
            timerDeadlines = Some(time), timerClock = () => time.now, observer = observer, allowSessionRenderFiles = false
          )
          try {
            await(app.initialize())
            worker.drain()
            trigger(app)
            worker.drain()
            await(view.live) shouldBe !lose
            frontend.interactionIsLive shouldBe !closes
            calls shouldBe (if (lose) 0 else 1)
            if (lose) reports.errors shouldBe empty
            else {
              reports.errors.map(_._2) shouldBe Vector(error)
              reports.errors.head._1 should startWith(label)
            }
          } finally {
            await(frontend.close())
            val done = app.destroy()
            worker.drain()
            await(done)
          }
          Future.unit
        }) shouldBe Right(())
      } finally pages.close()
  }

  for (lose <- List(true, false)) {
    val outcome = if (lose) "quietly refuse work after owner loss" else "report an application rejection"

    "A queued transition" should outcome in {
      val v = new View(lose)
      v.run(Html(body(p("Test"))), "Transition failed", closes = false) { app =>
        val browser = app.topLevelComponentInstance.browserAccess
        v.revoke()
        await(browser.transition(_ => v.application()))
        if (lose) intercept[StateRepository.Rejected](await(browser.transitionForce(_ + 1))).reason shouldBe Rejection.Lost
        else {
          await(browser.transitionForce(_ + 1))
          await(browser.state) shouldBe 8
        }
      }
    }

    "A transition during serialization" should outcome in {
      val v = new View(lose)
      val codec: StateSerializer[Int] = value => {
        if (!lose) v.application()
        v.revoke()
        serializer[Int].serialize(value)
      }
      v.run(Html(body(p("Test"))), "Transition failed", closes = false, writeSerializer = codec) { app =>
        val browser = app.topLevelComponentInstance.browserAccess
        await(browser.transition(_ + 1))
        if (lose) intercept[StateRepository.Rejected](await(browser.state)).reason shouldBe Rejection.Lost
        else await(browser.state) shouldBe 7
      }
    }

    "A render timer" should outcome in {
      val v = new View(lose)
      val timer = ctx.timer.after(ctx.timerId("tick"), tick).update(StateUpdate.Modify[Int](_ => v.application()))
      v.run(Html(body(timer)), "Render timer failed") { _ => v.revoke(); v.fire() }
    }

    "A delay" should outcome in {
      val v = new View(lose)
      v.run(Html(body(ctx.delay(1.millis)(_ => v.application()))), "Delay failed") { _ => v.revoke(); v.fire() }
    }

    "A second click handler" should outcome in {
      val v = new View(lose)
      val first = ctx.event("click") { _ => v.revoke(); Future.unit }
      val second = ctx.event("click") { _ => v.application() }
      v.run(Html(body(button("Act", first, second))), "Unable to process event") { app =>
        val target = app.topLevelComponentInstance.allEventHandlers.keys.find(_.`type` == "click").get.target.mkString
        await(v.input.enqueue(s"""[0,"0:$target:click"]"""))
      }
    }

    "A history event" should outcome in {
      val v = new View(lose)
      val router = Router[Future, Int](PartialFunction.empty, { case _ => state =>
        if (!lose) v.application()
        v.revoke()
        Future.successful(state + 1)
      })
      v.run(Html(body(p("Test"))), "Unable to route a history event", closes = true, router = router) { _ =>
        await(v.input.enqueue("""[3,"/hello"]"""))
      }
    }

    for (delay <- List(Duration.Zero, 1.millis)) {
      val mode = if (delay == Duration.Zero) "" else "buffered "
      s"A ${mode}render after a state change" should outcome in {
        val v = new View(lose)
        var changed = false
        val observer = new ApplicationInstance.Observer[Int, Unit] {
          def state(value: Int): Unit = if (value == 8) { changed = true; v.revoke() }
          def message(value: Unit): Unit = ()
        }
        def document: ctx.Node = if (changed) v.application() else Html(body(p("Test")))
        v.run(document, s"Unable to process ${mode}state update", closes = false, observer = Some(observer),
          delayedRender = delay) { app =>
          val result = app.topLevelComponentInstance.browserAccess.transitionForce(_ + 1)
          val error = intercept[StateRepository.Rejected](await(result))
          if (lose) error.reason shouldBe Rejection.Lost else error should be theSameInstanceAs v.error
          // The render promise fails just before the report. Wait behind the
          // buffer callback on the same single-threaded scheduler.
          if (delay > Duration.Zero) await(Scheduler[Future].unsafeScheduleOnce(Duration.Zero)(Future.unit).result)
        }
      }
    }

    "A custom callback" should outcome in {
      val v = new View(lose)
      v.run(Html(body(p("Test"))), "Unhandled error") { app =>
        await(app.frontend.registerCustomCallback("act")(_ => v.application()))
        v.afterInput = () => v.revoke()
        await(v.input.enqueue("""[1,"act:test"]"""))
      }
    }
  }

  "A render timer" should "stay quiet when the owner is lost between reduction and writing" in {
    val v = new View(lose = true)
    val timer = ctx.timer.after(ctx.timerId("tick"), tick).update(StateUpdate.Modify[Int] { n => v.revoke(); n + 1 })
    v.run(Html(body(timer)), "Render timer failed", closes = false)(_ => v.fire())
  }
}
