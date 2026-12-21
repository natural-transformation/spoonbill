package spoonbill.state.ownership.jdbc

import avocet.Id
import java.util.concurrent.{ConcurrentLinkedQueue, Executors, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using
import spoonbill.Qsid
import spoonbill.effect.Reporter
import spoonbill.state.javaSerialization.*
import spoonbill.state.ownership.*
import spoonbill.state.ownership.StorageProtocol.*

/** Run via scripts/with-test-postgres.sh and securityJdbc/Test/runMain.
  * Store time advances only at explicit ticks. Durations use real elapsed
  * nanoseconds, including worker dispatch and unpooled loopback connections.
  * The assertions concern protocol outcomes, never elapsed time.
  */
object PageStorageBenchmark {
  private given ExecutionContext = ExecutionContext.global
  private val period = Millis(5000)
  private val limits = Limits(Millis(120000), Millis(60000), Millis(30000), Millis(60000),
    2, 64, 8, 1024, 8, 4096, renewals = 64, releases = 32)
  private val settings = RemotePageStore.Settings(RemoteLease.Settings(period, Millis(5000)),
    RemoteRender.Settings(2, Millis(30000), 4), RemoteOwnership.Settings(8, 2, Millis(30000), Millis(30000)))

  private def await[A](future: Future[A]): A = Await.result(future, 30.seconds)
  private def timed(work: => Unit): Long = {
    val start = System.nanoTime()
    work
    System.nanoTime() - start
  }
  private def median(samples: Vector[Long]): Long = samples.sorted.apply((samples.size - 1) / 2)

  private final class Timer extends InMemoryLease.Timer {
    private var tick: () => Unit = () => ()
    def every(interval: Millis)(run: () => Unit): () => Unit = {
      tick = run
      () => tick = () => ()
    }
    def fire(): Unit = tick()
  }

  private def render(host: PageStore[Future], name: String): PageRef =
    await(host.renderLoaded(Qsid.of("device", name).viewKey, Millis(600000))(Future.successful(7))(
      (page, _) => Future.successful(page))).toOption.get

  private final class View(host: PageStore[Future], index: Int) extends AutoCloseable {
    private val entered = Promise[PageStore.View[Future]]()
    private val exit = Promise[Unit]()
    private val setup = new PageStore.Setup[Future] {
      def begin(cancel: () => Future[Unit]): Boolean = true
      def lost(): Unit = throw new IllegalStateException("Unexpected loss of one view")
    }
    private val result = host.attach(render(host, s"view$index"), setup) { owner =>
      entered.success(owner)
      exit.future
    }
    val manager = await(entered.future).attachedManager
    def close(): Unit = {
      exit.success(())
      require(await(result) == Right(()))
    }
  }

  private def renders(hosts: Vector[PageStore[Future]]): (Long, Long) = {
    for (i <- 0 until 3) render(hosts(i % hosts.size), s"warm$i")
    val samples = Vector.tabulate(20)(i => timed { render(hosts(i % hosts.size), s"sample$i"); () }).sorted
    samples(9) -> samples(18)
  }

  // Count repository operations. A cold read validates the owner and
  // transfers a snapshot, whereas an unchanged cache hit only validates.
  private final class Counts {
    val admissions, commits, checks, snapshots, eligibility, renewed = new AtomicInteger()
    def read(value: ReadResult): ReadResult = {
      checks.incrementAndGet()
      if (value.isInstanceOf[ReadResult.Snapshot]) snapshots.incrementAndGet()
      value
    }
    def sync(repo: PostgresStateRepository): RenderRepository = new RenderRepository {
      export repo.{cancel, resolve, expiredCandidates, limits}
      override def storeId = repo.storeId
      def admit(command: Command) = { admissions.incrementAndGet(); repo.admit(command) }
      def commit(id: OperationId): Result = {
        commits.incrementAndGet()
        val answer = repo.commit(id)
        if (answer == Result.Renewed) renewed.incrementAndGet()
        answer
      }
      def read(owner: Owner, revision: Option[Long]) = Counts.this.read(repo.read(owner, revision))
      def renderRejection(token: RenderToken, published: Boolean) = {
        eligibility.incrementAndGet()
        repo.renderRejection(token, published)
      }
    }
  }

  private final class Reply {
    val recorded = Promise[Result]()
    val deliver = Promise[Result]()
    val successor = Promise[Long]()
    val ids = new ConcurrentLinkedQueue[OperationId]()
  }

  private final class Edits(db: StateRepository[Future], counts: Counts) extends StateRepository[Future] {
    export db.{cancel, resolve, expiredCandidates, limits}
    override def storeId = db.storeId
    @volatile var probe = Option.empty[Reply]
    def admit(command: Command) = { counts.admissions.incrementAndGet(); db.admit(command) }
    def commit(id: OperationId): Future[Result] = {
      counts.commits.incrementAndGet()
      val result = db.commit(id)
      probe match {
        case None => result
        case Some(reply) =>
          reply.ids.add(id)
          result.flatMap(value => if (reply.recorded.trySuccess(value)) reply.deliver.future else Future.successful(value))
      }
    }
    def read(owner: Owner, revision: Option[Long]): Future[ReadResult] = {
      probe.filter(_.recorded.isCompleted).foreach(_.successor.trySuccess(System.nanoTime()))
      db.read(owner, revision).map(counts.read)
    }

    // Park the first result after commit until the second edit has entered
    // the same manager. Its first read marks the actual grant of that turn.
    def queue(view: View, loseReply: Boolean): Long = {
      val reply = new Reply
      probe = Some(reply)
      val first = view.manager.write(Id.TopLevel, 90)
      val receipt = await(reply.recorded.future)
      require(receipt.isInstanceOf[Result.Changed])
      val start = System.nanoTime()
      val next = view.manager.write(Id.TopLevel, 91)
      require(!next.isCompleted)
      require(!reply.successor.isCompleted)
      if (loseReply) reply.deliver.failure(new java.io.IOException("Simulated lost commit reply"))
      else reply.deliver.success(receipt)
      await(first)
      await(next)
      probe = None
      val ids = reply.ids.asScala.toList
      require(ids.distinct.size == 2 && ids.size == (if (loseReply) 3 else 2))
      if (loseReply) require(ids.head == ids(1))
      require(await(view.manager.read[Int](Id.TopLevel)).contains(91))
      await(reply.successor.future) - start
    }
  }

  private def local(instances: Int, views: Int): (Long, Long) = Using.Manager { use =>
    val db = new InMemoryStateRepository(limits.copy(renewals = 0, releases = 0), () => 0L)
    val hosts = Vector.fill(instances) {
      use(InMemoryPageStore.open[Future](db, InMemoryLease.Settings(period, 4), new Timer,
        reporter = Reporter.PrintReporter).toOption.get)
    }
    for (i <- 0 until views) use(new View(hosts(i % instances), i))
    renders(hosts)
  }.get

  private def measure(instances: Int, views: Int): Unit = Using.Manager { use =>
    val (local50, local95) = local(instances, views)
    val db = use(new StateDatabase())
    val store = PostgresStateRepository.create(db.source, limits)
    def open() = PostgresStateRepository.open(StateDatabase.source(db.schema), store)
    val counts = new Counts
    val time = new AtomicLong()
    def advance(millis: Long): Unit = {
      db.at(millis)
      time.set(millis.millis.toNanos)
    }

    def worker(threads: Int = 1): ExecutionContext = {
      val pool = Executors.newFixedThreadPool(threads)
      use(new AutoCloseable {
        def close(): Unit = {
          pool.shutdown()
          if (!pool.awaitTermination(30, TimeUnit.SECONDS)) pool.shutdownNow()
        }
      })
      ExecutionContext.fromExecutor(pool)
    }
    final class Host {
      val timer = new Timer
      val workers = RemotePageStore.Workers(worker(), worker(), worker(), worker(), worker())
      val edits = new Edits(open().client[Future](worker(4), ExecutionContext.global), counts)
      private val clients = RemotePageStore.Clients[Future](counts.sync(open()), counts.sync(open()),
        counts.sync(open()), counts.sync(open()), counts.sync(open()), edits)
      val pages = use(RemotePageStore.open(clients, workers, settings, timer, Reporter.PrintReporter,
        nanoTime = () => time.get())(identity))
      await(pages.registration)
      def drain(): Unit = {
        await(Future(())(workers.control))
        await(Future(())(workers.cleanup))
      }
    }

    val hosts = Vector.fill(instances)(new Host)
    val active = Vector.tabulate(views)(i => use(new View(hosts(i % instances).pages, i)))
    def readAll(): Unit = active.foreach(v => require(await(v.manager.read[Int](Id.TopLevel)).contains(7)))
    readAll()
    val cold = counts.snapshots.get()
    readAll()
    require(cold == views && counts.snapshots.get() == cold)
    val (pg50, pg95) = renders(hosts.map(_.pages))

    // Alternate quiet and busy ticks to reduce warm-up bias. Sample each
    // control worker separately, without waiting for the sweep or edits.
    def tick(n: Int, busy: Boolean): Vector[Long] = {
      advance(n * period.value)
      val writes = if (busy) active.map(_.manager.write(Id.TopLevel, n)) else Vector.empty
      val finishes = hosts.map { host =>
        val start = System.nanoTime()
        host.timer.fire()
        Future(System.nanoTime() - start)(host.workers.control)
      }
      val elapsed = finishes.map(f => await(f))
      writes.foreach(f => await(f))
      hosts.foreach(_.drain())
      require(counts.renewed.get() == n * instances)
      elapsed
    }
    tick(1, busy = false)
    tick(2, busy = true)
    val pairs = Vector.tabulate(5)(i => tick(3 + 2 * i, busy = false) -> tick(4 + 2 * i, busy = true))
    val quiet = median(pairs.flatMap(_._1))
    val busy = median(pairs.flatMap(_._2))
    val renewed = counts.renewed.get()
    val rate = renewed * 1000.0 / (12 * period.value)

    val queues = Vector.fill(5) {
      hosts.head.edits.queue(active.head, loseReply = false) -> hosts.head.edits.queue(active.head, loseReply = true)
    }

    // Stop one host without releasing its views. Move surviving epochs
    // forward before expiring only the stopped one at its exact deadline.
    hosts.head.pages.close()
    await(hosts.head.pages.termination)
    val lastTick = 12 * period.value
    advance(lastTick + 30000)
    hosts.tail.foreach { host => host.timer.fire(); host.drain() }
    advance(lastTick + limits.leaseFor.value)
    val sweeper = counts.sync(open())
    var reclaimed = 0
    // Drain consecutive batches without waiting for scheduled ticks.
    val sweep = timed {
      var due = sweeper.expiredCandidates(settings.render.sweepLimit)
      while (due.nonEmpty) {
        due.foreach { candidate =>
          val id = sweeper.admit(Command.Expire(candidate)).toOption.get
          require(sweeper.commit(id) == Result.Released)
          reclaimed += 1
        }
        due = sweeper.expiredCandidates(settings.render.sweepLimit)
      }
    }
    require(reclaimed == views / instances)
    active.zipWithIndex.filter(_._2 % instances != 0).foreach { case (view, _) =>
      require(await(view.manager.read[Int](Id.TopLevel)).contains(12))
    }

    // Include warmups, setup and reclamation in the cumulative counts.
    // Each lost reply contributes one additional commit of the same id.
    require(counts.commits.get() == counts.admissions.get() + queues.size)
    require(counts.snapshots.get() == cold)
    val fields = Vector[(String, AnyVal)](
      "hosts" -> instances, "views" -> views, "renderSamples" -> 20,
      "localRenderP50Ns" -> local50, "localRenderP95Ns" -> local95,
      "postgresRenderP50Ns" -> pg50, "postgresRenderP95Ns" -> pg95,
      "ticks" -> 12, "periodMs" -> period.value, "renewed" -> renewed, "renewalsPerStoreSecond" -> rate,
      "quietRenewP50Ns" -> quiet, "busyRenewP50Ns" -> busy,
      "queueP50Ns" -> median(queues.map(_._1)), "queueWithRetryP50Ns" -> median(queues.map(_._2)),
      "expiredViews" -> reclaimed, "sweepNs" -> sweep,
      "admissions" -> counts.admissions.get(), "commits" -> counts.commits.get(),
      "eligibilityChecks" -> counts.eligibility.get(), "ownerChecks" -> counts.checks.get(),
      "coldSnapshots" -> cold, "snapshots" -> counts.snapshots.get()
    )
    println(fields.map { case (key, value) => s"\"$key\":$value" }.mkString("""{"protocol":"page-storage-v1",""", ",", "}"))
  }.get

  def main(args: Array[String]): Unit = {
    require(args.isEmpty)
    for (instances <- List(1, 2); views <- List(2, 8)) measure(instances, views)
  }
}
