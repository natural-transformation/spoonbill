package spoonbill.effect.proposal
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import java.util.concurrent.atomic.AtomicInteger
object Followup {
  private given ExecutionContext = ExecutionContext.parasitic
  def main(args: Array[String]): Unit = {
    import ScopeMachine as S
    val (opening, commands) = S.step(S.initial(new S.Owner), S.Event.Reserve)
    val id = commands.collectFirst{case S.Command.Acquire(id) => id}.get
    val live = S.step(opening, S.Event.Acquired(id))._1
    val alias = OfferMachine.claim(live, id, live)
    println("same scope claim allowed=" + alias.isDefined + ", returned divergent states=" + alias.exists(a => S.permits(a.target,id) && !S.permits(a.owner,id)))
    val (consumer, cw) = S.step(live, S.Event.Enter(Set.empty))
    val caller = cw.collectFirst { case S.Command.Run(w) => w }.get
    val (parent, branch) = S.step(consumer, S.Event.LinkChild(Set.empty))
    val child = branch.collectFirst { case S.Command.Run(w) => w }.get
    val a = new S.Cause
    val b = new S.Cause
    val stopping = S.step(parent, S.Event.Finish(S.Exit.Canceled))._1
    val held = S.step(stopping, S.Event.Interrupted(id,Some(a)))._1
    val (afterChild, firstNotice) = S.step(held, S.Event.Exited(child, S.Outcome(S.Exit.Completed,Some(b))))
    val (_, secondNotice) = S.step(afterChild, S.Event.Exited(caller,S.Outcome(S.Exit.Failed(b))))
    println(s"same cleanup B reported on child exit: ${firstNotice(S.Command.Report(b))}, reported on caller exit: ${secondNotice(S.Command.Report(b))}")
    val trial = new Trial(Rules.mine)
    val engine = trial.engine(trial.bind(HostMain.backend(Protect.Apart)))
    def await[A](f: Future[A]) = Await.result(f, 5.seconds)
    val closed = new AtomicInteger
    def source = Stream.resource[Future, Int](o => o.acquire(Future.successful(new Input[Future,Int] {
      var index = 0
      def read() = {index += 1; Future.successful(Option.when(index == 1)(index))}
      def interrupt() = Future.unit
      def close() = {closed.incrementAndGet(); Future.unit}
    }))(_.close()))
    def count(s: Watch) = "Child".r.findAllIn(s.summary).length
    for (use <- List(false,true)) {
      closed.set(0)
      val answer = await(engine.root(_ => ()){ page =>
        def times(n:Int) = (1 to n).foldLeft(Future.unit) { (prev,_) =>
          prev.flatMap(_ => (if (use) page.use(source)(_.fold(0)(_+_)) else page.open(source).flatMap(_.fold(0)(_+_))).map(r => require(r == 1)))
        }
        for {
          _ <- times(1)
          first = count(page.asInstanceOf[Watch])
          _ <- times(199)
        } yield s"use=$use after EOF child tickets after 1=$first, after 200=${count(page.asInstanceOf[Watch])}, closed=${closed.get}"
      })
      println(answer)
    }
    val issued = Promise[OneShot[Future, Int]]()
    val gate = Promise[Unit]()
    val owner = engine.root(_ => ())(s => s.offer(source.asInstanceOf[Stream.Source[Future,Int]].input).flatMap { x => issued.success(x); gate.future })
    val offer = await(issued.future)
    val startTail = Promise[Unit]()
    val tail = Promise[Unit]()
    val nextPlan = Stream.Values[Future,Int](Vector(9)).evalMap(n => {startTail.success(()); tail.future.map(_ => n)})
    val run = engine.root(_ => ())(s => s.use(offer.stream ++ nextPlan)(_.fold(0)(_+_)))
    await(startTail.future)
    gate.success(())
    println(s"completed issuer after claimed EOF while independent suffix waiting: issuer done=${owner.isCompleted}")
    tail.success(())
    println(s"suffix result=${Await.ready(run, 3.seconds).value}, issuer=${Await.ready(owner, 3.seconds).value}")
  }
}
