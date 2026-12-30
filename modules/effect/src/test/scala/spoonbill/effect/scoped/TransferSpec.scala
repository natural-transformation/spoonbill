package spoonbill.effect.scoped

import java.util.concurrent.ConcurrentLinkedQueue
import org.scalatest.freespec.AnyFreeSpec
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import spoonbill.effect.Effect

// On Future, dispatch cleanup in this turn. A missing use then closes the
// handle before the test releases the gate, independent of scheduler speed.
final class TransferSpec
    extends TransferContract[Future](new FutureStreamBackend(Effect.futureEffect), ExecutionContext.parasitic)

/** One set of ownership checks for Future and each native adapter. A blocked
  * operation can leave only after the test has observed the stop signals.
  */
abstract class TransferContract[F[_]](
  backend: StreamBackend[F],
  cleanup: ExecutionContext = ExecutionContext.global
) extends AnyFreeSpec {
  private val f = backend.effect
  private def waitFor[A](value: Future[A]): A = Await.result(value, 10.seconds)
  private def runEffect[A](value: F[A]): A = waitFor(f.toFuture(value))

  "A resource handoff" - {
    for (started <- List(false, true)) {
      val label = if (started) "preserves the creator's error when the handoff fails differently"
                  else "reports a failure before the creator can start"
      label in {
        val creator = new Exception("creator")
        val transfer = new Exception("handoff")
        val reports = new ConcurrentLinkedQueue[Throwable]
        val failing = new StreamBackend[F](f) {
          export backend.{run, inline, observeFailure}
          def handoff[A](create: => F[A])(commit: A => Unit, rollback: A => F[Unit]): F[Unit] =
            if (!started) f.fail(transfer)
            else f.recoverF(backend.handoff(create)(commit, rollback)) {
              case e if e eq creator => f.fail(transfer)
            }
        }
        val runtime = new StreamEngine(e => { reports.add(e); () }, cleanup).bind(failing)
        val resource = Resource[F, Unit](_.acquire(f.fail(creator))(_ => f.unit), _ => f.unit, _ => f.unit)
        val result = runtime.scoped(_.useResource(resource)(_ => f.unit))
        assert(waitFor(f.toFuture(result).failed) eq (if (started) creator else transfer))
        assert(reports.asScala.toList == Option.when(started)(transfer).toList)
      }
    }
  }

  private enum Event {
    case Read, StopInput, CloseInput, CloseSession
    case CreateSink, Deposited, StopSetup, StopSink, Finish, CloseSink, Rollback
    case Write(value: Int)
    case LeftGate
  }
  import Event.*

  private final class Copy(held: Option[Event], faults: Map[Event, Throwable]) {
    private val trace = new ConcurrentLinkedQueue[Event]
    private val reports = new ConcurrentLinkedQueue[Throwable]
    private val runtime = new StreamEngine(e => { reports.add(e); () }, cleanup).bind(backend)
    private val entered, resume = Promise[Unit]()
    private val signals = List(StopInput, StopSetup, StopSink).map(_ -> Promise[Unit]()).toMap
    def events: List[Event] = trace.asScala.toList
    def reported: List[Throwable] = reports.asScala.toList
    def blocked(): Unit = waitFor(entered.future)
    def signaled(event: Event): Unit = waitFor(signals(event).future)
    def release(): Unit = { resume.trySuccess(()); () }

    private def record(event: Event): F[Unit] = f.delayAsync {
      trace.add(event)
      signals.get(event).foreach(_.trySuccess(()))
      if (held.contains(event)) f.uncancelable(f.delayAsync {
        entered.trySuccess(())
        f.map(StreamControl.await(resume)(using f)) { _ => trace.add(LeftGate); () }
      })
      else faults.get(event).fold(f.unit)(f.fail[Unit])
    }

    private final class Page {
      private val ready = Promise[Scope[F]]()
      private val leave = Promise[Unit]()
      private val done = f.toFuture(runtime.scoped[Unit] { scope =>
        ready.success(scope)
        StreamControl.await(leave)(using f)
      })
      val scope = waitFor(ready.future)
      def end(): Unit = {
        leave.trySuccess(())
        Await.ready(done, 10.seconds).value.get.failed.foreach(e => assert(e.isInstanceOf[StreamCanceled]))
        assert(scope.activeChildren == 0)
      }
    }

    private val receiver = new Page
    private val sender = new Page
    val page = receiver.scope
    val issuer = sender.scope
    def endIssuer(): Unit = sender.end()
    def close(): Unit = {
      release()
      try receiver.end() finally sender.end()
    }

    def source(values: Int*): Resource[F, Input[F, Int]] = {
      def input = new Input[F, Int] {
        private val remaining = values.iterator
        def read(): F[Option[Int]] = f.map(record(Read))(_ => remaining.nextOption())
        def interrupt(): F[Unit] = record(StopInput)
        def close(): F[Unit] = record(CloseInput)
      }
      Resource(_.acquire(f.delay(input))(_.close()), _.interrupt(), _.close())
    }

    def session(plan: Stream[F, Int]): Stream[F, Int] =
      Stream.using(Resource[F, Unit](_.acquire(f.unit)(_ => f.unit), _ => f.unit, _ => record(CloseSession)))(_ => plan)

    private val sink = Resource[F, Sink[F, Int]](
      o => f.flatMap(o.onStop(record(StopSetup))) { _ =>
        def create = f.map(record(CreateSink)) { _ =>
          new Sink[F, Int] {
            def write(value: Int): F[Unit] = record(Write(value))
            def finish(): F[Unit] = record(Finish)
          }
        }
        f.flatMap(o.acquire(create)(_ => record(Rollback)))(_ => record(Deposited))
      },
      _ => record(StopSink),
      _ => record(CloseSink)
    )

    def start(plan: Stream[F, Int]): Future[Unit] = f.toFuture(page.transfer(plan, sink))
  }

  private def exercise(
    held: Option[Event] = None,
    faults: Map[Event, Throwable] = Map.empty,
    expectedReports: List[Throwable] = Nil
  )(test: Copy => Unit): Unit = {
    val copy = new Copy(held, faults)
    try test(copy) finally copy.close()
    assert(copy.reported == expectedReports)
  }

  "A transfer" - {
    for (values <- List(List.empty[Int], List(1, 2))) {
      s"finish once after all writes and successful source retirement for $values" in {
        exercise() { c =>
          waitFor(c.start(Stream.Source(c.source(values*))))
          val steps = values.flatMap(n => List(Read, Write(n)))
          assert(c.events == List(CreateSink, Deposited) ++ steps ++ List(Read, CloseInput, Finish, CloseSink))
          assert(c.page.activeChildren == 0)
        }
      }
    }

    "leave the sink untouched when source setup fails" in {
      exercise() { c =>
        val error = new Exception("source setup")
        val plan = Stream.resource[F, Int](_ => f.fail(error))
        assert(waitFor(c.start(plan).failed) eq error)
        assert(c.events.isEmpty)
      }
    }

    "refuse a concurrent claim before opening another sink" in {
      exercise(Some(Write(1))) { c =>
        val offer = runEffect(c.issuer.offer(c.source(1)))
        val first = c.start(offer.stream)
        c.blocked()
        val refused = waitFor(c.start(offer.stream).failed)
        assert(refused.getClass == classOf[IllegalStateException])
        c.release()
        waitFor(first)
        assert(c.events.count(_ == CreateSink) == 1)
        assert(c.events.count(_ == CloseInput) == 1)
        assert(c.events.count(_ == CloseSink) == 1)
      }
    }

    for (empty <- List(false, true)) {
      s"release the issuer before a blocked suffix and finish only the whole plan (empty segment=$empty)" in {
        exercise(Some(Write(2))) { c =>
          val offer = runEffect(c.issuer.offer(if (empty) c.source() else c.source(1)))
          val copy = c.start(offer.stream ++ Stream.Values[F, Int](Vector(2)))
          c.blocked()
          c.endIssuer()
          runEffect(c.issuer.requestStop())
          assert(c.events.count(_ == CloseInput) == 1)
          assert(!c.events.contains(Finish))
          c.release()
          waitFor(copy)
          assert(c.events.takeRight(4) == List(Write(2), LeftGate, Finish, CloseSink))
        }
      }
    }

    for (stage <- List(CreateSink, Write(1), Finish)) {
      s"interrupt the destination during $stage and wait for actual exit before disposal" in {
        exercise(Some(stage)) { c =>
          val copy = c.start(Stream.Source(c.source(1)))
          c.blocked()
          runEffect(c.page.requestStop())
          c.signaled(if (stage == CreateSink) StopSetup else StopSink)
          if (stage != Finish) c.signaled(StopInput)
          assert(!copy.isCompleted)
          c.release()
          assert(waitFor(copy.failed).isInstanceOf[StreamCanceled])
          val all = c.events
          assert(all.count(_ == LeftGate) == 1)
          assert(all.count(_ == CloseInput) == 1 && all.count(_ == CloseSink) == 1)
          assert(all.indexOf(LeftGate) < all.indexOf(CloseSink))
          if (stage == Write(1)) assert(all.indexOf(LeftGate) < all.indexOf(CloseInput))
          if (stage == CreateSink) assert(!all.contains(Read) && !all.contains(Write(1)))
          assert(all.count(_ == Finish) == (if (stage == Finish) 1 else 0))
        }
      }
    }

    for (stage <- List(CreateSink, Write(1))) {
      s"revoke a claimed segment inside using during $stage without stopping the receiving page" in {
        exercise(Some(stage)) { c =>
          val offer = runEffect(c.issuer.offer(c.source(1)))
          val copy = c.start(c.session(offer.stream))
          c.blocked()
          runEffect(c.issuer.requestStop())
          c.signaled(if (stage == CreateSink) StopSetup else StopSink)
          c.signaled(StopInput)
          c.release()
          assert(waitFor(copy.failed).isInstanceOf[StreamCanceled])
          val all = c.events
          assert(all.count(_ == LeftGate) == 1)
          assert(all.count(_ == CloseInput) == 1 && all.count(_ == CloseSink) == 1)
          assert(all.count(_ == CloseSession) == 1)
          assert(all.indexOf(CloseInput) < all.indexOf(CloseSession))
          assert(all.indexOf(LeftGate) < all.indexOf(CloseSink))
          if (stage == Write(1)) assert(all.indexOf(LeftGate) < all.indexOf(CloseInput))
          assert(!all.contains(Finish))
          assert(runEffect(c.page.use(Stream.Values[F, Int](Vector(9)))(_.pull())).contains(9))
        }
      }
    }

    for (stage <- List(CreateSink, Deposited, Read, Write(1), CloseInput, Finish, CloseSink)) {
      s"propagate a failure at $stage and release each acquired handle" in {
        val error = new Exception(stage.toString)
        exercise(faults = Map(stage -> error)) { c =>
          assert(waitFor(c.start(Stream.Source(c.source(1))).failed) eq error)
          assert(c.events.count(_ == CloseInput) == 1)
          assert(c.events.count(_ == CloseSink) == (if (stage == CreateSink) 0 else 1))
          assert(!c.events.contains(Rollback))
          assert(c.events.count(_ == Finish) == (if (stage == Finish || stage == CloseSink) 1 else 0))
          if (stage == CreateSink || stage == Deposited) assert(!c.events.contains(Read))
        }
      }
    }

    "report a distinct failed close once while returning the finish failure" in {
      val finish = new Exception("finish")
      val close = new Exception("close")
      exercise(faults = Map(Finish -> finish, CloseSink -> close), expectedReports = List(close)) { c =>
        assert(waitFor(c.start(Stream.Source(c.source(1))).failed) eq finish)
        assert(c.events.takeRight(3) == List(Finish, StopSink, CloseSink))
      }
    }
  }
}
