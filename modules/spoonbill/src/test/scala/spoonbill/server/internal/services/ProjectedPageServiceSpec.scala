package spoonbill.server.internal.services

import avocet.Id
import avocet.dsl.*
import avocet.dsl.html.*
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.Qsid
import spoonbill.auth.{BrowserCapabilityScope, BrowserTestSecrets, SnapshotRevisionReceipt}
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.core.security.Versions.{ViewOwnershipEpoch, ViewRevision}
import spoonbill.effect.{Effect, Queue, Scheduler}
import spoonbill.internal.TimerTestSupport.{Reports, Worker}
import spoonbill.server.*
import spoonbill.snapshot.{ViewSnapshotError, ViewSnapshotException, ViewSnapshotSession}
import spoonbill.state.{StateDeserializer, StateManager, StateSerializer}
import spoonbill.state.ownership.{InMemoryLease, InMemoryPageStore, PageStoreClock}
import spoonbill.state.ownership.{RemotePageStore, RemoteServiceFixture, StateRepository}
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.testExecution.defaultExecutor
import spoonbill.web.{PathAndQuery, Request}

class ProjectedPageServiceSpec extends AnyFlatSpec with Matchers {
  private given Effect[Future] = Effect.futureEffect
  private val qsid = Qsid.of("device", "projected")
  private val limits = Limits(Millis(60000), Millis(30000), Millis(1000), Millis(5000), 2, 1, 1, 48, 1, 1)
  private val keep = Retention.KeepFor(Millis(10000))
  private val http = Request(Request.Method.Get, PathAndQuery.Root, Nil, None, ())
  private val bridge = http.copy(pq = PathAndQuery.fromString("/bridge/web-socket/projected"))
  private val socket = bridge.withParam("__spoonbill_location", "/current").withCookie("marker", "new")
  private val epoch = ViewOwnershipEpoch.fromLong(42L).toOption.get
  private def await[A](a: Future[A]): A = Await.result(a, 5.seconds)

  private[spoonbill] case class Screen(marker: String, count: Int)
  private given StateSerializer[Screen] = _ => fail("Serialized an entire projected screen")
  private given StateDeserializer[Screen] = _ => fail("Decoded a marker as an application root")

  private final class Host extends SessionAccessControl[Future, Screen] {
    val worker = new Worker
    val time = new LongPollingFixture.ManualTime(worker)
    val clock = new PageStoreClock(limits)
    val reports = new Reports
    private def client() = InMemoryPageStore.open[Future](clock.store, InMemoryLease.Settings(Millis(5000), 4),
      new clock.Timer, reporter = reports, shutdownExecutor = worker).toOption.get
    val pages = client()
    val peer = client()
    var enabled = true
    var explicitEpoch = Option.empty[ViewOwnershipEpoch]
    var snapshotEpoch = epoch
    var reconstruct = false
    var opened, resumed, closed, acknowledged = 0
    var initialized, persisted = Vector.empty[Screen]
    var authorized = Vector.empty[Screen]
    var allowed: Screen => Boolean = _ => true
    var restore: Screen => Future[Screen] = fresh => Future.successful(fresh.copy(count = 8))
    var save: Screen => Future[Unit] = _ => Future.unit
    var observed: ConnectionId => Option[ObservedRootWrite[Future, Screen]] = _ => None
    def authorizeHttp(request: Request.Head, state: Screen) = Future.unit
    private def guard(connection: ConnectionId): SessionGuard[Future, Screen] = new SessionGuard[Future, Screen] {
      override val ownershipEpoch = explicitEpoch
      override private[spoonbill] def observedRootWrite = observed(connection)
      val applicationStateInitialization =
        if (reconstruct) ApplicationStateInitialization.Reconstructed[Future](() => { acknowledged += 1; Future.unit })
        else ApplicationStateInitialization.Retained[Future]()
      override val viewSnapshots = Option.when(enabled)(new ViewSnapshotSession[Future, Screen] {
        val ownerEpoch = snapshotEpoch
        def initialize(fresh: Screen) = { initialized :+= fresh; restore(fresh) }
        def commit(candidate: Screen) = { persisted :+= candidate; save(candidate) }
      })
      def connected(state: Screen) = Future.successful(state.copy(count = state.count + 1))
      def authorize(state: Screen) = {
        authorized :+= state
        if (allowed(state)) Future.unit else Future.failed(new SessionAccessDenied)
      }
      def close() = { closed += 1; Future.unit }
    }
    def open(qsid: Qsid, request: Request.Head, connection: ConnectionId) = {
      opened += 1
      Future.successful(guard(connection))
    }
    override def resume(qsid: Qsid, request: Request.Head, connection: ConnectionId) = {
      resumed += 1
      Some(Future.successful(guard(connection)))
    }

    val config = SpoonbillServiceConfig[Future, Screen, Unit](
      stateLoader = (_, head) => Future.successful(Screen(head.cookie("marker").getOrElse("old"), 0)),
      document = state => Html(body(p(s"${state.marker} ${state.count}"))),
      sessionMode = SessionMode.CustomGuard(this),
      reporter = reports
    )(worker)
    private var setup = Option.empty[() => Future[Unit]]
    var drains = 0
    private val deadlines = new SessionsService.RequiredTiming[Future] {
      def scheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Future[Scheduler.JobHandler[Future, Unit]] = {
        if (setup.isEmpty) setup = Some(() => job)
        time.poll.scheduleOnce(delay)(job)
      }
    }
    private val drain = new SessionsService.RequiredTiming[Future] {
      def scheduleOnce(delay: FiniteDuration)(job: => Future[Unit]): Future[Scheduler.JobHandler[Future, Unit]] = {
        drains += 1
        time.poll.scheduleOnce(delay)(job)
      }
    }
    def expireSetup(): Unit = await(setup.get())
    private def service(store: InMemoryPageStore[Future]) = new SessionsService(config, new PageService(config),
      requiredTiming = Some(deadlines), idleTiming = Some(time.idle), drainTiming = Some(drain),
      guardedPages = Some(new ManagedPageService.GuardedPages(store, keep, projected = true)))
    val first = service(pages)
    val second = service(peer)
    def drainAndAwait[A](task: Future[A]): A = { worker.drain(); await(task) }
    def render() = drainAndAwait(first.renderPage(qsid, http) { (state, ref) =>
      state shouldBe Screen("old", 0)
      Future.successful(ref.get)
    })
    def start(service: SessionsService[Future, Screen, Unit], ref: PageRef, head: Request.Head = socket) = {
      setup = None // Capture this attach's first deadline, excluding HTTP authorization.
      service.createAppIfNeeded(qsid, head, Queue[Future, String]().stream, reference = Some(ref))
    }
    def attach(service: SessionsService[Future, Screen, Unit], ref: PageRef) =
      drainAndAwait(start(service, ref)).asInstanceOf[SessionStart.Attached[Future]]
    def close(): Unit = { pages.close(); peer.close(); worker.drain() }
  }

  private def withHost(check: Host => Unit): Unit = {
    val host = new Host
    try check(host) finally host.close()
  }

  "A projected page" should "publish only a marker before the guard opens" in withHost { host =>
    import host.*
    val ref = render()
    opened shouldBe 0
    given StateDeserializer[Array[Byte]] = bytes => Some(bytes)
    val marker = await(peer.claim(ref, Retention.Discard)(_.manager.read[Array[Byte]](Id.TopLevel)))
    marker.toOption.flatten.get shouldBe empty
  }

  it should "discard an unconfirmed projected claim on host shutdown before local cleanup" in withHost { host =>
    import host.*
    val ref = render()
    val result = Promise[Screen]()
    restore = _ => result.future
    val pending = start(first, ref)
    try {
      worker.drain()
      initialized.size shouldBe 1
      pages.close()
      // Inspect the crash policy before the worker can run the normal release.
      closed shouldBe 0
      await(peer.recover(ref, keep)(_ => Future.unit)) shouldBe Left(Rejection.Missing)
    } finally result.success(Screen("new", 8))
    intercept[SessionAccessDenied](drainAndAwait(pending))
    closed shouldBe 1
    await(peer.guarded(ref, keep)) shouldBe None
  }

  it should "skip a queued snapshot initializer after setup expires" in withHost { host =>
    import host.*
    val ref = render()
    val pending = start(first, ref)
    while (authorized.isEmpty && worker.pending > 0) worker.one()
    authorized shouldBe Vector(Screen("new", 1))
    worker.pending should be > 0
    expireSetup()
    intercept[SessionAccessDenied](drainAndAwait(pending))
    initialized shouldBe empty
    closed shouldBe 1
    await(peer.guarded(ref, keep)) shouldBe None
  }

  it should "release the guard and attachment while snapshot initialization is still stalled" in withHost { host =>
    import host.*
    val ref = render()
    val result = Promise[Screen]()
    restore = _ => result.future
    val pending = start(first, ref)
    try {
      worker.drain()
      initialized.size shouldBe 1
      time.advance(10.seconds)
      pending.isCompleted shouldBe true
      intercept[SessionAccessDenied](await(pending))
      closed shouldBe 1
      time.activeTimers shouldBe 0
      await(peer.guarded(ref, keep)) shouldBe None
      val next = ConnectionId.fromUuid(UUID.randomUUID())
      first.claimAttachment(qsid, next) shouldBe true
      first.releaseAttachment(qsid, next)
    } finally result.success(Screen("new", 8))
    worker.drain()
    await(first.getApp(qsid)) shouldBe None
    closed shouldBe 1
  }

  it should "skip manager installation if setup expires after confirming the marker" in withHost { host =>
    import host.*
    val ref = render()
    var expired = false
    // The guard supplies its write hook immediately before the queue is installed.
    observed = _ => { expireSetup(); expired = true; None }
    intercept[SessionAccessDenied](drainAndAwait(start(first, ref)))
    expired shouldBe true
    drains shouldBe 0
    closed shouldBe 1
    await(first.getApp(qsid)) shouldBe None
    await(peer.guarded(ref, keep)).get.recovering shouldBe true
  }

  it should "keep live edits local and retain only the marker on recovery" in withHost { host =>
    import host.*
    val ref = render()
    val initial = attach(first, ref)
    val app = await(first.getApp(qsid)).get.topLevelComponentInstance.browserAccess
    drainAndAwait(app.state) shouldBe Screen("new", 8)
    initialized shouldBe Vector(Screen("new", 1))
    persisted shouldBe empty
    drainAndAwait(app.transitionForce(_.copy(count = 12)))
    persisted shouldBe Vector(Screen("new", 12))
    drainAndAwait(initial.release())

    reconstruct = true
    explicitEpoch = Some(epoch.next.toOption.get)
    snapshotEpoch = explicitEpoch.get
    restore = fresh => Future.successful(fresh.copy(count = 13))
    val next = attach(second, ref)
    val recovered = await(second.getApp(qsid)).get.topLevelComponentInstance.browserAccess
    drainAndAwait(recovered.state) shouldBe Screen("new", 13)
    initialized shouldBe Vector.fill(2)(Screen("new", 1))
    acknowledged shouldBe 1
    resumed shouldBe 1
    drainAndAwait(next.release())
    given StateDeserializer[Array[Byte]] = bytes => Some(bytes)
    val marker = await(pages.recover(ref, Retention.Discard)(_.manager.read[Array[Byte]](Id.TopLevel)))
    marker.toOption.flatten.get shouldBe empty
  }

  it should "refuse a transition quietly when its local marker has expired" in withHost { host =>
    import host.*
    val live = attach(first, render())
    try {
      val app = await(first.getApp(qsid)).get.topLevelComponentInstance.browserAccess
      clock.now = limits.leaseFor.value
      drainAndAwait(app.transition(_ => fail("Ran a transition after expiry")))
      val error = intercept[StateRepository.Rejected](drainAndAwait(app.transitionForce(state => state)))
      error.reason shouldBe Rejection.Lost
      persisted shouldBe empty
      reports.errors shouldBe empty
    } finally drainAndAwait(live.release())
  }

  it should "refuse a transition quietly if the remote host closes after validating the marker" in withHost { host =>
    scala.util.Using.resource(new RemoteServiceFixture(namespace = Namespace.Projected)) { f =>
      // Stop after the snapshot succeeds, before the projected manager
      // checks its lease again to access the local screen.
      var afterSnapshot = () => ()
      val effect = new Effect[Future] {
        export Effect.futureEffect.{blocking, delay, fail, fork, fromTry, map, never, promise, promiseF, pure,
          recover, recoverF, run, runAsync, sequence, start, toFuture, uncancelable, unit}
        def flatMap[A, B](task: Future[A])(next: A => Future[B]): Future[B] =
          Effect.futureEffect.flatMap(task) { value =>
            if (value.isInstanceOf[StateManager.Snapshot]) afterSnapshot()
            next(value)
          }
      }
      val pages = f.keep(RemotePageStore.open(f.clients, f.workers, f.settings, f.timer, host.reports,
        nanoTime = () => f.now.millis.toNanos, guarded = true, notifications = host.worker)(identity)(using effect))
      await(pages.registration)
      val config = host.config.copy()(defaultExecutor)
      val service = new SessionsService(config, new PageService(config),
        guardedPages = Some(new ManagedPageService.GuardedPages(pages, keep, projected = true)))
      val ref = await(service.renderPage(qsid, http)((_, ref) => Future.successful(ref.get)))
      val live = await(host.start(service, ref)).asInstanceOf[SessionStart.Attached[Future]]
      try {
        val app = await(service.getApp(qsid)).get.topLevelComponentInstance.browserAccess
        await(app.state) shouldBe Screen("new", 8)
        afterSnapshot = () => pages.close()
        await(app.transition(_ => fail("Ran a transition after shutdown")))
        await(pages.termination)
        // The next read is refused at the snapshot itself.
        await(app.transition(_ => fail("Read a retired screen")))
        intercept[StateRepository.Rejected](await(app.transitionForce(state => state))).reason shouldBe Rejection.Lost
        host.persisted shouldBe empty
        host.closed shouldBe 0
        host.reports.errors shouldBe empty
      } finally await(live.release())
    }
  }

  it should "drain an admitted save without letting its late reply publish to the old owner" in withHost { host =>
    import host.*
    val ref = render()
    val live = attach(first, ref)
    val app = await(first.getApp(qsid)).get.topLevelComponentInstance.browserAccess
    val saved = Promise[Unit]()
    save = _ => saved.future
    val pending = app.transitionForce(_.copy(count = 9))
    worker.drain()
    persisted shouldBe Vector(Screen("new", 9))
    val closing = live.release()
    worker.drain()
    drains shouldBe 1
    closing.isCompleted shouldBe false
    closed shouldBe 0
    snapshotEpoch = epoch.next.toOption.get
    restore = fresh => Future.successful(fresh.copy(count = 10))
    val replacement = attach(second, ref)
    try {
      saved.success(())
      intercept[SessionAccessDenied](drainAndAwait(pending))
      drainAndAwait(closing)
      closed shouldBe 1
      val current = await(second.getApp(qsid)).get.topLevelComponentInstance.browserAccess
      drainAndAwait(current.state) shouldBe Screen("new", 10)
      persisted.size shouldBe 1
    } finally {
      saved.trySuccess(())
      drainAndAwait(replacement.release())
    }
  }

  it should "deny a save that outlives the storage lease before the next sweep" in withHost { host =>
    import host.*
    val live = attach(first, render())
    val app = await(first.getApp(qsid)).get.topLevelComponentInstance.browserAccess
    save = _ => { clock.now = limits.leaseFor.value; Future.unit }
    intercept[SessionAccessDenied](drainAndAwait(app.transitionForce(_.copy(count = 9))))
    persisted.size shouldBe 1
    drainAndAwait(live.release())
    closed shouldBe 1
    await(first.getApp(qsid)) shouldBe None
  }

  it should "deny an observed commit that outlives the storage lease" in withHost { host =>
    import host.*
    val scope = new BrowserCapabilityScope[String]
    val identity = scope.identity(BrowserTestSecrets.bindingSecret("b" * 43), None, 1L, None)
    var committed = false
    observed = connection => {
      val view = scope.view(identity, qsid, connection, UUID.randomUUID(), snapshotEpoch.toLong)
      Some(new ObservedRootWrite[Future, Screen] {
        def observe(current: Screen, candidate: Screen): Future[SnapshotRevisionReceipt] = {
          current shouldBe Screen("new", 8)
          candidate shouldBe Screen("new", 9)
          Future.successful(scope.writeObservation(identity, view, ViewRevision.initial).get.receipt)
        }
        def commit(receipt: SnapshotRevisionReceipt, candidate: Screen): Future[Unit] = {
          receipt.consume(view) shouldBe true
          candidate shouldBe Screen("new", 9)
          committed = true
          clock.now = limits.leaseFor.value
          Future.unit
        }
      })
    }
    val live = attach(first, render())
    try {
      val app = await(first.getApp(qsid)).get.topLevelComponentInstance.browserAccess
      intercept[SessionAccessDenied](drainAndAwait(app.transitionForce(_.copy(count = 9))))
      committed shouldBe true
      persisted shouldBe empty
    } finally {
      drainAndAwait(live.release())
      scope.close()
    }
    closed shouldBe 1
    await(first.getApp(qsid)) shouldBe None
  }

  it should "close on a rejected save and restore the provider's last accepted projection" in withHost { host =>
    import host.*
    val ref = render()
    val live = attach(first, ref)
    val app = await(first.getApp(qsid)).get.topLevelComponentInstance.browserAccess
    val error = new ViewSnapshotException(ViewSnapshotError.RevisionConflict)
    save = _ => Future.failed(error)
    val rejected = intercept[ViewSnapshotException](drainAndAwait(app.transitionForce(_.copy(count = 9))))
    rejected should be theSameInstanceAs error
    drainAndAwait(live.release())
    closed shouldBe 1
    await(first.getApp(qsid)) shouldBe None
    snapshotEpoch = epoch.next.toOption.get
    val recovered = attach(second, ref)
    val current = await(second.getApp(qsid)).get.topLevelComponentInstance.browserAccess
    drainAndAwait(current.state) shouldBe Screen("new", 8)
    drainAndAwait(recovered.release())
  }

  it should "preserve a fresh marker on a missing session, conflicting epoch or absent location" in withHost { host =>
    import host.*
    val ref = render()
    enabled = false
    intercept[SessionAccessDenied](drainAndAwait(start(first, ref)))
    enabled = true
    explicitEpoch = Some(ViewOwnershipEpoch.initial)
    intercept[SessionAccessDenied](drainAndAwait(start(first, ref)))
    explicitEpoch = None
    drainAndAwait(start(first, ref, bridge)) shouldBe SessionStart.Reload[Future]()
    initialized shouldBe empty
    closed shouldBe 3
    val live = attach(second, ref)
    resumed shouldBe 0
    drainAndAwait(live.release())
  }

  for (rejectFresh <- List(true, false)) {
    val stage = if (rejectFresh) "fresh" else "restored"
    it should s"deny an unauthorized $stage state before acknowledgement" in withHost { host =>
      import host.*
      reconstruct = true
      allowed = state => !rejectFresh && state.count != 8
      val ref = render()
      intercept[SessionAccessDenied](drainAndAwait(start(first, ref)))
      initialized.size shouldBe (if (rejectFresh) 0 else 1)
      authorized.last.count shouldBe (if (rejectFresh) 1 else 8)
      acknowledged shouldBe 0
      await(first.getApp(qsid)) shouldBe None
      await(peer.guarded(ref, keep)) shouldBe None
    }
  }

  it should "discard the marker and sanitize snapshot initialization failures" in withHost { host =>
    import host.*
    val failure = new ViewSnapshotException(ViewSnapshotError.StaleOwner)
    failure.addSuppressed(new Exception("private projection"))
    restore = _ => Future.failed(failure)
    val ref = render()
    intercept[ViewSnapshotException](drainAndAwait(start(first, ref))) should be theSameInstanceAs failure
    val logged = reports.errors.map(_._2)
    logged.size shouldBe 1
    logged.head.asInstanceOf[ViewSnapshotException].error shouldBe ViewSnapshotError.StaleOwner
    logged.head.getSuppressed shouldBe empty
    await(peer.guarded(ref, keep)) shouldBe None
  }
}
