package spoonbill.effect.proposal

import scala.concurrent.{Future, Promise, Await, ExecutionContext}
import scala.concurrent.duration.*
import spoonbill.effect.Effect
import java.util.concurrent.atomic.AtomicBoolean

object More {
  private given ExecutionContext = ExecutionContext.parasitic
  private given Effect[Future] = Effect.futureEffect
  private def await[A](a: Future[A]) = Await.result(a, 2.seconds)
  private def model(): Unit = {
    import ScopeMachine.*, Event.*, Command.*
    val (opening, a) = step(initial(new Owner), Reserve())
    val session = a.collectFirst {case Acquire(id) => id}.get
    val (live,_) = step(opening, Acquired(session))
    val (started, b) = step(live, Reserve(Set(session)))
    val rows = b.collectFirst {case Acquire(id) => id}.get
    val (stopping, signals) = step(started, Finish(Exit.Canceled))
    require(signals.contains(StopOpening(rows)))
    val (sessionNotified, _) = step(stopping, Interrupted(session))
    val (aborted, now) = step(sessionNotified, Aborted(rows,Exit.Canceled))
    val (_, later) = step(aborted, Interrupted(rows))
    println(s"model released session before row stop hook finished: ${now.contains(Release(session))}, waited: ${later.contains(Release(session))}")
    val (running, cmds) = step(live, Enter(Set(session)))
    val ticket = cmds.collectFirst {case Run(w) => w}.get
    val e = Outcome(Exit.Failed(new Cause))
    println(s"same ticket + same failure, accepting after Exited=${accepting(step(running, Exited(ticket,e))._1)}, after ChildClosed=${accepting(step(running,ChildClosed(ticket,e))._1)}")
  }
  def main(args: Array[String]): Unit = {
    model()
    val rt = new Trial.Runtime(ExecutionContext.parasitic)
    def slow(offer: Boolean): Unit = {
      val started = Promise[Unit]()
      val gate = Promise[Option[Int]]()
      val closed = new AtomicBoolean(false)
      val input = new Input[Future, Int] {
        def read() = { started.trySuccess(()); gate.future }
        def interrupt() = Future.unit
        def close() = {closed.set(true); Future.unit}
      }
      val plan = if(offer) new Trial.Offer(input).stream else Stream.resource[Future,Int](_.acquire(Future.successful(input))(_.close()))
      val (scope, run) = rt.start(_.use(plan)(_.pull()))
      await(started.future)
      await(scope.requestStop())
      println(s"oneShot=$offer while read still waiting: closed=${closed.get()}, scopeReleased=${scope.released.isCompleted}")
      gate.success(Some(42))
      await(scope.released)
      require(closed.get())
    }
    slow(false); slow(true)

    def sessionCase(nested: Boolean): Unit = {
      val row = Promise[Input[Future, Int]]()
      val gate = Promise[Unit]()
      val starting = Promise[Unit]()
      val release = Promise[Unit]()
      val session = Resource[Future, Unit](_.acquire(Future.unit)(_ => Future.unit), _ => Future.unit, _ => {
        release.trySuccess(())
        Future.unit
      })
      val rows = Stream.resource[Future, Int](o => o.onStop(gate.future).flatMap(_ => o.acquire {
        starting.trySuccess(())
        row.future
      }(_.close())))
      val (tree, done) = if (nested) {
        rt.start(s => s.useResource(session)(_ => s.use(rows)(_.pull())))
      } else {
        rt.start(_.use(Stream.using(session)(_ => rows))(_.pull()))
      }
      await(starting.future)
      await(tree.requestStop())
      row.failure(new IllegalStateException("opening aborted"))
      val before = release.isCompleted
      val treeEnded = tree.released.isCompleted
      gate.success(())
      await(tree.released)
      require(release.isCompleted)
      println(s"nested=$nested session released before dependent stop hook ends=$before, tree already done=$treeEnded, released at end=${release.isCompleted}")
    }
    sessionCase(false)
    sessionCase(true)
    val fail = new Exception("after handoff")
    val touched = new AtomicBoolean(false)
    val after = Stream.resource[Future,Int] { opening =>
      opening.acquire(Future.successful(new Input[Future,Int] {
        def read() = { touched.set(true); Future.successful(Some(7)) }
        def interrupt() = Future.unit
        def close() = Future.unit
      }))(_.close()).flatMap(_ => Future.failed(fail))
    }
    val observed = Await.ready(rt.scoped(_.use(after)(_.pull())),2.seconds).value
    println(s"after delivery factory failed: read=${touched.get()}, result=$observed")
  }
}
