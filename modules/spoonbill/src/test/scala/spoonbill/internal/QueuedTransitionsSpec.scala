package spoonbill.internal

import avocet.{Document, XmlNs}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.*
import spoonbill.effect.{Effect, Queue, Reporter, Scheduler}
import spoonbill.effect.syntax.*
import spoonbill.state.StateManager
import spoonbill.state.javaSerialization.*

/** This fixture runs transitions, unbatched renders and delivery synchronously on one thread. */
final class QueuedTransitionsSpec extends AnyFlatSpec with Matchers {
  private def result[A](value: Future[A]): A = Await.result(value, 3.seconds)

  "A synchronous unbatched page" should "publish each ready render before the next queued transition" in
    drainQueue(Effect.futureEffect)(resume => resume())

  // A handler can run its own futures on `parasitic`. More than 16 nested
  // callbacks make a batch, and what this thread gives to `parasitic` then
  // waits until the current callback ends.
  private object Composed extends Effect[Future] {
    export Effect.futureEffect.{
      pure, delay, uncancelable, fail, unit, never, fromTry, promise, promiseF,
      flatMap, map, recover, recoverF, start, blocking, fork, sequence, runAsync, run, toFuture
    }
  }

  for ((name, effect) <- List("built-in" -> Effect.futureEffect, "composed" -> Composed)) {
    it should s"publish in order inside a parasitic batch with the $name Future effect" in drainQueue(effect) { resume =>
      def nested(depth: Int): Unit =
        ExecutionContext.parasitic.execute(() => if (depth == 0) resume() else nested(depth - 1))
      nested(20)
    }
  }

  private def drainQueue(effect: Effect[Future])(run: (() => Unit) => Unit): Unit = {
    given Effect[Future] = effect
    val worker  = new TimerTestSupport.Worker
    val reports = new TimerTestSupport.Reports
    given scala.concurrent.ExecutionContext = worker
    given Reporter                          = reports
    val frontend = new Frontend[Future](Queue[Future, String]().stream, None)
    val app = new ApplicationInstance[Future, Int, Unit](
      Qsid.of("queued-transitions", java.util.UUID.randomUUID().toString),
      frontend,
      StateManager.cached[Future](),
      0,
      state =>
        Document.Node[Context.Binding[Future, Int, Unit]] { rc =>
          rc.openNode(XmlNs.html, "html")
          rc.openNode(XmlNs.html, "body")
          rc.addTextNode(state.toString)
          rc.closeNode("body")
          rc.closeNode("html")
        },
      Root,
      Router.empty[Future, Int],
      (rc, _) => rc,
      new Scheduler[Future],
      reports,
      PartialFunction.empty,
      Duration.Zero
    )
    var frames = Vector.empty[String]
    result(frontend.outgoingMessages.foreach(frame => Effect[Future].delay { frames :+= frame }).start)
    result(app.initialize())
    worker.drain()
    val first = Promise[Int]()
    try {
      frames = Vector.empty

      val access    = app.topLevelComponentInstance.browserAccess
      val published = Vector.newBuilder[Int]
      result(access.transitionAsync(_ => first.future))
      for (_ <- 1 to 100) result(access.transition { state =>
        published += frames.size
        state + 1
      })
      frames shouldBe empty

      // The whole queue drains on this thread.
      run(() => { first.success(0); () })
      worker.drain()
      // Before transition n, the page has the first render and n - 1 more.
      published.result() shouldBe (1 to 100)
      frames shouldBe "[4 ]" +: (1 to 100).map(state => s"""[4,1,"1_1","1_1_1","$state" ]""")
      reports.errors shouldBe empty
    } finally {
      first.trySuccess(0)
      result(frontend.close())
      val done = app.destroy()
      worker.drain()
      result(done)
    }
  }
}
