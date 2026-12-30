package spoonbill.effect.scoped

import java.util.concurrent.{ConcurrentLinkedQueue, TimeUnit}
import scala.collection.mutable
import scala.concurrent.{Await, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Random

/** Race an explicit stop against a traversal that may fail. Keep the
  * worker's exit separate from the failure the caller or reporter saw.
  */
private[scoped] final class Diagnostic[F[_]](backend: StreamBackend[F], parallel: Throwable => F[Unit])
    extends NativeGenerator[F](backend.effect) {
  private enum Injection { case Typed, MapThrow, ParallelThrow }
  private val typedOnly = sys.env.get("TYPED_ONLY").contains("1")
  private var mapThrows, parallelThrows = 0L
  private var handles, stopped, injected, withoutExit, withExit, duplicates, replayed, delayed, untrackedReports = 0L
  private val pending = mutable.Queue.empty[(Deadline, () => Unit)]

  def run(name: String, args: Array[String]): Unit = {
    val count = args(0).toInt
    val first = args(1).toLong
    try {
      for (i <- 0 until count) {
        val seed = first + i
        try check(seed)
        catch { case e: Exception => throw new AssertionError(s"$name seed=$seed", e) }
        while (pending.headOption.exists(_._1.isOverdue())) pending.dequeue()._2()
      }
      while (pending.nonEmpty) {
        val (until, sample) = pending.dequeue()
        while (until.hasTimeLeft()) Thread.sleep(1)
        sample()
      }
    } finally {
      threads.shutdown()
      if (!threads.awaitTermination(5, TimeUnit.SECONDS)) threads.shutdownNow()
    }
    println(s"$name firstSeed=$first programs=$count handles=$handles stopped=$stopped injected=$injected " +
      s"unmatchedWithoutFailedExit=$withoutExit unmatchedWithFailedExit=$withExit duplicates=$duplicates " +
      s"replayed=$replayed delayed=$delayed untrackedReports=$untrackedReports " +
      s"mapThrows=$mapThrows parallelThrows=$parallelThrows")
  }

  private def check(seed: Long): Unit = {
    val reports = new ConcurrentLinkedQueue[Throwable]()
    val exits = new ConcurrentLinkedQueue[Throwable]()
    val observed = new StreamBackend[F](F) {
      private def observe(callback: TaskExit => Unit)(exit: TaskExit): Unit = {
        exit match {
          case TaskExit.Failed(error) => exits.add(error)
          case _ => ()
        }
        callback(exit)
      }
      def run[A](task: => F[Unit], answer: => F[A])(cb: TaskExit => Unit): F[A] =
        backend.run(task, answer)(observe(cb))
      def inline[A](task: => F[Unit], answer: => F[A])(cb: TaskExit => Unit): F[A] =
        backend.inline(task, answer)(observe(cb))
      override def observeFailure[A](task: F[A])(record: Throwable => Unit): F[A] =
        backend.observeFailure(task)(record)
      def handoff[A](create: => F[A])(commit: A => Unit, rollback: A => F[Unit]): F[Unit] =
        backend.handoff(create)(commit, rollback)
    }
    val runtime = StreamRuntime.bind(observed, e => { reports.add(e); () })
    val random = new Random(seed)
    // Keep the generator's choices and error identities. Change only how
    // a simulated operation returns its failure to the stream interpreter.
    val mode = if (typedOnly) Injection.Typed else Injection.fromOrdinal(Math.floorMod(seed, 3L).toInt)
    val converted = new ConcurrentLinkedQueue[Throwable]()
    val ledger = new Ledger(random, failing = true) {
      override def answer[A](value: => A): F[A] = {
        val result = super.answer(value)
        if (mode == Injection.Typed) result
        else {
          // Keep the new throw outside recovery, even when running against
          // an older adapter that can call a failing handler a second time.
          val attempt = F.recover(F.map(result)(v => Right(v): Either[Throwable, A])) {
            case error if thrown.contains(error) => Left(error)
          }
          F.flatMap(attempt) {
            case Right(value) => F.pure(value)
            case Left(error) =>
              converted.add(error)
              if (mode == Injection.MapThrow) F.map(F.unit)(_ => throw error)
              else F.map(parallel(error))(_ => throw new AssertionError("parallel injection succeeded"))
          }
        }
      }
    }
    val things = mutable.ListBuffer.empty[Thing]
    val (plan, expected, _) = program(1 + random.nextInt(4), random, ledger, things)
    val offered = random.nextInt(5) == 0
    val prefix = Vector.fill(random.nextInt(3))(random.nextInt(100))
    val (offer, _) = source(prefix, random, ledger, things)
    val target = if (offered) prefix ++ expected else expected
    random.nextInt(target.size + 2) // Keep the original generator's draw for the early-return limit.
    val linked = random.nextBoolean()
    val delay = random.nextInt(300).toLong
    val page = Promise[Scope[F]]()
    val seen = new ConcurrentLinkedQueue[Int]()

    def read(cursor: Cursor[F, Int]): F[Unit] = F.flatMap(cursor.pull()) {
      case Some(value) => F.delayAsync { seen.add(value); read(cursor) }
      case None => F.unit
    }
    val result = F.toFuture(runtime.scoped { root =>
      page.success(root)
      def consume(stream: Plan): F[Unit] =
        if (linked) root.use(stream)(read) else F.flatMap(root.open(stream))(read)
      if (offered) F.flatMap(root.offer(offer))(token => consume(token.stream ++ plan))
      else consume(plan)
    })
    val root = Await.result(page.future, 5.seconds)
    val stop = Promise[Unit]()
    soon(delay)(F.runAsync(root.requestStop())(r => { stop.tryComplete(r.toTry); () }))
    Await.result(stop.future, 5.seconds)
    val answer = Await.ready(result, 5.seconds).value.get
    val cleanup = Await.ready(F.toFuture(root.awaitReleased()), 5.seconds).value.get.failed.toOption
    val values = seen.asScala.toVector
    require(target.startsWith(values) && (answer.isFailure || target == values), s"expected=$target got=$values")
    require(ledger.wrong.get == null, ledger.wrong.get)
    require(root.activeChildren == 0 && ledger.opened.get == ledger.closed.get,
      s"children=${root.activeChildren} opened=${ledger.opened.get} closed=${ledger.closed.get}")
    handles += ledger.opened.get
    if (answer.failed.toOption.exists(_.isInstanceOf[StreamCanceled])) stopped += 1

    // An optional replay neither delivers an error nor duplicates a report.
    def receipts(e: Throwable): Int = {
      val direct = answer.failed.toOption.exists(_ eq e)
      (if (direct) 1 else 0) + reports.asScala.count(_ eq e)
    }
    val waiting = ledger.thrown.asScala.filter(receipts(_) == 0).toList
    // Allow reports posted by the final commit to arrive. A fresh snapshot
    // also catches duplicates that had not arrived at scope completion.
    pending.enqueue((50.millis.fromNow, () => {
      val thrown = ledger.thrown.asScala.toList
      require(converted.asScala.toSet.size == converted.size(), s"seed=$seed reissued an error twice")
      mode match {
        case Injection.Typed         => ()
        case Injection.MapThrow      => mapThrows += converted.size()
        case Injection.ParallelThrow => parallelThrows += converted.size()
      }
      untrackedReports += reports.asScala.count(r => !thrown.exists(_ eq r))
      for (e <- thrown) {
        injected += 1
        if (cleanup.exists(_ eq e)) replayed += 1
        val times = receipts(e)
        val reached = exits.asScala.exists(_ eq e)
        if (times == 0 && reached) withExit += 1
        else if (times == 0) withoutExit += 1
        else if (times > 1) duplicates += 1
        if (times > 0 && waiting.exists(_ eq e)) delayed += 1
        if (times != 1 && sys.env.contains("SHOW")) {
          val direct = answer.failed.toOption.exists(_ eq e)
          val retained = cleanup.exists(_ eq e)
          val shape = if (converted.contains(e)) mode else Injection.Typed
          println(s"seed=$seed linked=$linked offered=$offered shape=$shape stage=${e.getMessage} failedExit=$reached " +
            s"result=$direct cleanup=$retained reports=${reports.asScala.count(_ eq e)}")
        }
      }
    }))
  }
}
