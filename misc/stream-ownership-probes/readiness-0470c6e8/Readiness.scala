package spoonbill.effect.scoped

import java.lang.ref.{Reference, WeakReference}
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.Try
import spoonbill.effect.Effect

/**
 * Diagnostic for PR 163. Run against the checkout's actual scoped interpreter.
 * The time bounds are observation windows. Each gate is explicitly released.
 */
object Readiness {
  private given callbacks: ExecutionContext = ExecutionContext.parasitic
  private def await[A](a: Future[A]): A     = Await.result(a, 5.seconds)
  private def within(a: Future[?]): Boolean =
    try { Await.ready(a, 1.second); true }
    catch { case _: TimeoutException => false }

  /**
   * The writer's interrupt hook is the only wakeup in a real transfer. A test
   * rescue can also wake it so an unsuccessful test still drains.
   */
  private def copy(stopPage: Boolean): Unit = {
    given runtime: StreamRuntime[Future] = StreamRuntime.future(Effect.futureEffect)
    val issued                           = Promise[(Scope[Future], OneShot[Future, Int])]()
    val leaveIssuer                      = Promise[Unit]()
    val readerStopped                    = Promise[Unit]()
    val writeStarted                     = Promise[Unit]()
    val wakeWriter                       = Promise[Unit]()
    val writerStopped                    = Promise[Unit]()
    val inputCloses                      = new AtomicInteger
    val sinkCloses                       = new AtomicInteger
    val sinkOpens                        = new AtomicInteger
    val source                           = new Input[Future, Int] {
      def read()      = Future.successful(Some(1))
      def interrupt() = { readerStopped.trySuccess(()); Future.unit }
      def close()     = { inputCloses.incrementAndGet(); Future.unit }
    }
    val input = Resource[Future, Input[Future, Int]](
      _.acquire(Future.successful(source))(_.close()),
      _.interrupt(),
      _.close()
    )
    val sink = Resource[Future, Sink[Future, Int]](
      _.acquire({
        sinkOpens.incrementAndGet()
        Future.successful(new Sink[Future, Int] {
          def write(value: Int): Future[Unit] = { writeStarted.trySuccess(()); wakeWriter.future }
          def finish(): Future[Unit] = Future.failed(new AssertionError("finish after stop"))
        })
      })(_ => Future.unit),
      _ => {
        wakeWriter.tryFailure(new StreamCanceled)
        writerStopped.trySuccess(())
        Future.unit
      },
      _ => { sinkCloses.incrementAndGet(); Future.unit }
    )
    val issuer = Scope.scoped[Future, Unit](scope =>
      scope.offer(input).flatMap { item =>
        issued.success(scope -> item)
        leaveIssuer.future
      }
    )
    val (owner, token) = await(issued.future)
    val receiver       = Promise[Scope[Future]]()
    val destination    = Scope.scoped[Future, Unit] { page =>
      receiver.success(page)
      Example.copy(page, token, sink)
    }
    val page = await(receiver.future)
    val stop = if (stopPage) "receiver" else "issuer"
    try {
      await(writeStarted.future)
      require(await(Example.copy(page, token, sink).failed).getClass == classOf[IllegalStateException])
      require(sinkOpens.get() == 1, "second destination opened for a spent claim")
      await((if (stopPage) page else owner).requestStop())
      leaveIssuer.success(())
      await(readerStopped.future)
      val interrupted = within(writerStopped.future)
      require(interrupted && wakeWriter.isCompleted, s"writer stranded on $stop stop")
      println(
        s"copy stop=$stop writerInterrupted=$interrupted issuerDone=${issuer.isCompleted} " +
          s"receiverDone=${destination.isCompleted} rescueRequired=${!wakeWriter.isCompleted}"
      )
    } finally {
      wakeWriter.tryFailure(new StreamCanceled)
      leaveIssuer.trySuccess(())
    }
    require(await(destination.failed).isInstanceOf[StreamCanceled])
    if (stopPage) await(issuer) else require(await(issuer.failed).isInstanceOf[StreamCanceled])
    require(inputCloses.get() == 1 && sinkCloses.get() == 1)
  }

  /**
   * Keep a read or a step outstanding while one selected Future hook throws.
   * close() samples the original Future, independently of the stream result.
   */
  private def physical(step: Boolean): Unit = {
    val armed                            = new AtomicBoolean
    val error                            = new IllegalStateException("continuation rejected")
    val hook                             = () => { if (armed.compareAndSet(true, false)) throw error }
    val selected                         = Effect.future(Effect.FutureInstrumentation(continuation = Some(hook)))
    given runtime: StreamRuntime[Future] = StreamRuntime.future(selected)
    val pending                          = Promise[Option[Int]]()
    def work()                           = { armed.set(true); pending.future }
    val closedWhileActive                = Promise[Boolean]()
    val source                           = new Input[Future, Int] {
      def read()      = if (step) Future.successful(Some(7)) else work()
      def interrupt() = Future.unit
      def close()     = { closedWhileActive.success(!pending.isCompleted); Future.unit }
    }
    val plan      = Stream.resource[Future, Int](_.acquire(Future.successful(source))(_.close()))
    val operation = if (step) "evalMap" else "read"
    val result    = if (step) plan.evalMap(_ => work()).use(_.pull()) else plan.use(_.pull())
    try within(closedWhileActive.future)
    finally pending.trySuccess(Some(42))
    println(s"$operation closedBeforePhysicalExit=${await(closedWhileActive.future)} result=${Try(await(result))}")
  }

  /**
   * Hold asynchronous cleanup after requestStop. No change to worker admission
   * or to the Future implementation of the operation itself.
   */
  private final class Paused extends StreamBackend[Future](Effect.futureEffect) {
    private val next                                                                = new FutureStreamBackend(effect)
    val pause                                                                       = new AtomicBoolean
    val resume                                                                      = Promise[Unit]()
    def run[A](body: => Future[Unit], answer: => Future[A])(exit: TaskExit => Unit) =
      next.run(body, answer)(exit)
    def inline[A](body: => Future[Unit], answer: => Future[A])(exit: TaskExit => Unit) =
      if (pause.get()) resume.future.flatMap(_ => next.inline(body, answer)(exit))
      else next.inline(body, answer)(exit)
    def observeFailure[A](task: Future[A])(record: Throwable => Unit) =
      next.observeFailure(task)(record)
    def handoff[A](create: => Future[A])(commit: A => Unit, rollback: A => Future[Unit]) =
      next.handoff(create)(commit, rollback)
  }

  private def queue(): Unit = {
    val backend                          = new Paused
    given runtime: StreamRuntime[Future] = StreamRuntime.bind(backend)
    val ready                            = Promise[Scope[Future]]()
    val leave                            = Promise[Unit]()
    val owner                            = Scope.scoped[Future, Unit] { page => ready.success(page); leave.future }
    val page                             = await(ready.future)
    val queue                            = await(page.queue[Int](Capacity.from(1).get))
    val waiting                          = Promise[Future[Option[Int]]]()
    val reader                           = queue.stream.use { c =>
      val demand = c.pull()
      waiting.success(demand)
      demand
    }
    require(!await(waiting.future).isCompleted)
    val accepted = try {
      backend.pause.set(true)
      await(page.requestStop())
      await(queue.offer(42))
    } finally {
      backend.resume.trySuccess(())
      leave.trySuccess(())
    }
    require(await(owner.failed).isInstanceOf[StreamCanceled])
    val result = Try(await(reader))
    require(!accepted && result.failed.toOption.exists(_.isInstanceOf[StreamCanceled]))
    println(s"queue acceptedAfterOwnerStop=$accepted reader=$result")
  }

  private def hubs(): Unit = {
    given runtime: StreamRuntime[Future] = StreamRuntime.future(Effect.futureEffect)
    val ready                            = Promise[Scope[Future]]()
    val leave                            = Promise[Unit]()
    val page                             = Scope.scoped[Future, Unit] { scope => ready.success(scope); leave.future }
    val scope                            = await(ready.future)
    try {
      (1 to 200).foreach { _ =>
        val hub = await(scope.hub(Stream.Values[Future, Int](Vector(1)), Capacity.from(4).get))
        require(await(hub.subscribe.fold(0)(_ + _)) == 1)
      }
      val remaining = scope.activeChildren
      println(s"hubs exhausted=200 remainingChildren=$remaining")
    } finally { leave.trySuccess(()); await(page) }
  }

  // Keep the tokens strongly reachable, including a live positive control.
  // Collection depends on the VM. The counts supplement the release checks.
  private def retention(): Unit = {
    val ready = Promise[Scope[Future]]()
    val leave = Promise[Unit]()
    val page = StreamRuntime.future(Effect.futureEffect).scoped { scope =>
      ready.success(scope)
      leave.future
    }
    val scope = await(ready.future)
    val closed = new AtomicInteger
    def input() = {
      val payload = new Array[Byte](1024 * 1024)
      val in = new Input[Future, Int] {
        private val data = payload
        private var first = true
        def read() = {
          val result = Option.when(first)(data.length)
          first = false
          Future.successful(result)
        }
        def interrupt() = Future.unit
        def close() = { closed.incrementAndGet(); Future.unit }
      }
      new WeakReference(payload) -> Resource[Future, Input[Future, Int]](
        _.acquire(Future.successful(in))(_.close()), _.interrupt(), _.close()
      )
    }
    try {
      val offers = List.fill(20) {
        val (ref, resource) = input()
        val token = await(scope.offer(resource))
        require(await(scope.use(token.stream)(_.fold(0)(_ + _))) == 1024 * 1024)
        ref -> token
      }
      val cursors = List.fill(20) {
        val (ref, resource) = input()
        val cursor = await(scope.open(Stream.Source(resource)))
        require(await(cursor.fold(0)(_ + _)) == 1024 * 1024)
        ref -> cursor
      }
      val gone = List.fill(20) {
        val (ref, resource) = input()
        await(scope.use(Stream.Source(resource))(_.pull()))
        ref
      }
      require(closed.get() == 60 && scope.activeChildren == 0)
      val live = List.fill(20) {
        val (ref, resource) = input()
        ref -> await(scope.offer(resource))
      }
      for (_ <- 1 to 5) { System.gc(); Thread.sleep(20) }
      def count(refs: List[WeakReference[Array[Byte]]]) = refs.count(_.get() != null)
      println(s"payloads live=${count(live.map(_._1))} spent=${count(offers.map(_._1))} " +
        s"exhausted=${count(cursors.map(_._1))} released=${count(gone)}")
      offers.foreach { case (_, token) =>
        require(await(scope.open(token.stream).failed).getClass == classOf[IllegalStateException])
      }
      cursors.foreach { case (_, cursor) => require(await(cursor.pull()).isEmpty) }
      Reference.reachabilityFence(live)
    } finally { leave.trySuccess(()); await(page) }
    require(closed.get() == 80)
  }

  def main(args: Array[String]): Unit = {
    copy(stopPage = true)
    copy(stopPage = false)
    physical(step = false)
    physical(step = true)
    queue()
    hubs()
    retention()
  }
}
