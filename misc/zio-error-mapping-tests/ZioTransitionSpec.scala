package spoonbill.zio

import _root_.zio.{Runtime, Task, ZIO}
import avocet.dsl.*
import avocet.dsl.html.*
import java.util.concurrent.{CancellationException, ConcurrentLinkedQueue}
import org.scalatest.flatspec.AnyFlatSpec
import scala.concurrent.{Await, ExecutionContext}
import scala.concurrent.duration.*
import spoonbill.{Qsid, Root, Router}
import spoonbill.effect.{Effect, Queue, Reporter, Scheduler}
import spoonbill.internal.{ApplicationInstance, Frontend}
import spoonbill.state.StateManager
import spoonbill.state.javaSerialization.*

/** Exercise the real component queue and render loop on both ZIO versions. */
final class ZioTransitionSpec extends AnyFlatSpec {
  private given ExecutionContext = ExecutionContext.global
  private given effect: Effect[Task] = taskEffectInstance(Runtime.default)
  private def await[A](task: Task[A]): A = Await.result(effect.toFuture(task), 5.seconds)

  private def nextRenderAfter(failure: Task[Int]): Throwable = {
    val errors = new ConcurrentLinkedQueue[(String, Throwable)]
    given reporter: Reporter with {
      export Reporter.PrintReporter.{debug, info, warning}
      def error(message: String): Unit = error(message, new Exception(message))
      def error(message: String, cause: Throwable): Unit = { errors.add(message -> cause); () }
    }
    val frontend = new Frontend[Task](Queue[Task, String]().stream, None)
    val app = new ApplicationInstance[Task, Int, Unit](
      Qsid.of("transition", "test"),
      frontend,
      StateManager.cached[Task](),
      0,
      n => Html(body(n.toString)),
      Root,
      Router.empty[Task, Int],
      (context, _) => context,
      new Scheduler[Task],
      reporter,
      PartialFunction.empty,
      Duration.Zero,
      allowSessionRenderFiles = false
    )
    try {
      await(app.initialize())
      val access = app.topLevelComponentInstance.browserAccess
      await(access.transitionAsync(_ => failure))
      // Force waits for the render of the next turn on this same component.
      await(access.transitionForce(_ + 1))
      assert(await(access.state) == 1)
      assert(errors.size() == 1)
      val (message, error) = errors.remove()
      assert(message == "Transition failed")
      error
    } finally {
      await(frontend.close())
      await(app.destroy())
    }
  }

  "A component" should "report a thrown exception and render the next transition" in {
    val error = new NumberFormatException("price")
    assert(nextRenderAfter(ZIO.unit.map(_ => throw error)) eq error)
  }

  it should "report an interrupted join and render the next transition" in {
    val joined = ZIO.never.forkDaemon.flatMap(fiber => fiber.interrupt *> fiber.join)
    assert(nextRenderAfter(joined).isInstanceOf[CancellationException])
  }
}
