package spoonbill.auth

import avocet.Id
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicLong, AtomicReference}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.core.auth.{
  BrowserChallenge,
  BrowserConfiguration,
  BrowserOwnership,
  BrowserProviderScope,
  CeremonyId,
  HostPrincipal
}
import spoonbill.Qsid
import spoonbill.action.{AccessDenied, InvocationBinding}
import spoonbill.data.Bytes
import spoonbill.effect.{Reporter, Stream}
import spoonbill.core.security.Identifiers.{ConnectionId, InvocationId}
import spoonbill.core.security.Versions.ViewRevision
import spoonbill.internal.TimerTestSupport.Reports
import spoonbill.server.*
import spoonbill.snapshot.{ObservedSnapshotWrites, ViewSnapshotSession}
import spoonbill.state.BoundedPresentationStore
import spoonbill.state.javaSerialization.*
import spoonbill.testExecution.defaultExecutor
import spoonbill.web.{PathAndQuery, Request}

class BrowserAuthenticationFailureSpec extends AnyFlatSpec with Matchers {
  private def await[A](value: Future[A]): A = Await.result(value, 3.seconds)
  private class Fixture(
    limits: BoundedPresentationStore.Limits = BoundedPresentationStore.Limits(),
    ownership: BrowserOwnership = BrowserOwnership.ExclusiveScope,
    allowed: String => Boolean = _ => true,
    concurrency: Option[BrowserCheckConcurrency] = None,
    reporter: Reporter = Reporter.PrintReporter,
    writeObservations: Option[BrowserWriteObservations[Future, String]] = None,
    snapshots: BrowserView[String] => Option[ViewSnapshotSession[Future, String]] = _ => None,
    exposeReplacement: Boolean = true
  ) {
    private val ids    = new AtomicLong()
    private val time   = Instant.parse("2026-10-11T00:00:00Z")
    val releaseFails   = new AtomicBoolean()
    val releaseCalls   = new AtomicInteger()
    val authorizeFails = new AtomicBoolean()
    val authorizeRefused = new AtomicBoolean()
    val authorizeCalls = new AtomicInteger()
    val authorizeNewGeneration = new AtomicBoolean()
    val factoryFails   = new AtomicBoolean()
    val releaseDelay   = new AtomicReference(Option.empty[Promise[Unit]])
    val authorizeDelay = new AtomicReference(Option.empty[Promise[Unit]])
    // Holds one view's observation open so other coordinator work can be queued behind it.
    val authorizeHold  = new AtomicReference(Option.empty[(ConnectionId, Promise[Unit])])
    val authorizeLog   = new AtomicReference(Vector.empty[ConnectionId])
    // Holds the captures of one binding cookie open; captureLog lists the
    // binding cookies whose capture reached the provider.
    val captureHold    = new AtomicReference(Option.empty[(String, Promise[Unit])])
    val captureLog     = new AtomicReference(Vector.empty[String])
    val captureFailure = new AtomicReference(Option.empty[BrowserFailure])
    val recoveryOverride = new AtomicReference(Option.empty[BrowserReplacementRecovery])
    val releaseError   = new IllegalStateException("Synthetic release failure")
    val authorizeError = new IllegalStateException("Synthetic authority storage failure")
    val config = BrowserConfiguration.create(
      BrowserProviderScope("test", "failure"),
      Set("https://example.test"),
      maxPendingOperations = 1
    ).fold(errors => throw new IllegalArgumentException(errors.mkString("; ")), identity)
    val underlying = new InMemoryBrowserPersistence[Future, Unit, String](
      (),
      new InMemoryBrowserPersistence.Host[Unit, String] {
        def resolve(state: Unit, id: UUID, now: Instant): Option[HostPrincipal[String]] = None
      },
      () => time,
      () => new UUID(0L, ids.incrementAndGet()),
      scope = config.scope
    )
    val replacementCalls = new AtomicInteger()
    val persistence = new BrowserPersistence[Future, String] {
      val replacement: Option[BrowserReplacementCapability[Future, String]] =
        Option.when(exposeReplacement)(new BrowserReplacementCapability[Future, String] {
          export underlying.{admitReplacementCompletion, beginReplacement, bindReplacementChallenge,
            deliverReplacement, replacementPending, resumeReplacement}
          def recoverReplacement(
            request: BrowserReplacementRequest
          ): Future[Either[BrowserFailure, BrowserReplacementRecovery]] = {
            replacementCalls.incrementAndGet()
            recoveryOverride.get() match {
              case Some(value) => Future.successful(Right(value))
              case None        => underlying.recoverReplacement(request)
            }
          }
        })
      def scope                                     = underlying.scope
      def capabilities                              = underlying.capabilities.copy(ownership = ownership)
      override def checkConcurrency = concurrency
      override def guardedWriteObservations = writeObservations
      def accepts(receipt: CommittedAuthentication) = underlying.accepts(receipt)
      def capture(binding: BrowserBindingSecret, token: Option[BrowserSessionToken], activate: Boolean) = {
        captureLog.updateAndGet(_ :+ binding.reveal)
        val held = captureHold.get().filter(_._1 == binding.reveal).fold(Future.unit)(_._2.future)
        held.flatMap { _ =>
          captureFailure.get().fold(underlying.capture(binding, token, activate))(error => Future.successful(Left(error)))
        }
      }
      def claim(identity: BrowserIdentity[String], qsid: Qsid, id: ConnectionId, existingOnly: Boolean) =
        underlying.claim(identity, qsid, id, existingOnly)
      def authorize(view: BrowserView[String]) = {
        authorizeCalls.incrementAndGet()
        authorizeLog.updateAndGet(_ :+ view.connectionId)
        val held = authorizeHold.get().filter(_._1 == view.connectionId).fold(Future.unit)(_._2.future)
        if (authorizeFails.get()) Future.failed(authorizeError)
        else if (authorizeRefused.get()) Future.successful(Left(BrowserFailure.StorageFailure))
        else held.flatMap(_ => authorizeDelay.get().fold(Future.unit)(_.future)).flatMap(_ => underlying.authorize(view)).map {
          case Right(identity) if authorizeNewGeneration.get() =>
            // A provider may return a fresh observation of changed authority.
            // Preserve issuer and credentials so the coordinator must compare
            // the captured generation, not only its presentation policy.
            Right(new BrowserIdentity[String](identity.issuer, identity.binding, identity.token,
              identity.generation + 1, identity.host, identity.sessionId))
          case result => result
        }
      }
      def release(view: BrowserView[String]): Future[Unit] =
        if ({ releaseCalls.incrementAndGet(); releaseFails.get() }) Future.failed(releaseError)
        else releaseDelay.get().fold(Future.unit)(_.future).flatMap(_ => underlying.release(view))
      def begin(view: BrowserView[String], purpose: String) = underlying.begin(view, purpose)
      def bindChallenge(ceremony: BrowserCeremony, challenge: BrowserChallenge) =
        underlying.bindChallenge(ceremony, challenge)
      def resume(view: BrowserView[String], id: CeremonyId, purpose: String) = underlying.resume(view, id, purpose)
      def pending(view: BrowserView[String])                                 = underlying.pending(view)
      def recover(view: BrowserView[String], id: CeremonyId)                 = underlying.recover(view, id)
      def deliver(id: UUID, binding: BrowserBindingSecret)                   = underlying.deliver(id, binding)
      def logout(binding: BrowserBindingSecret, token: Option[BrowserSessionToken]) = underlying.logout(binding, token)
      def maintenance()                                                      = underlying.maintenance()
      def close()                                                            = underlying.close()
    }
    val browser = new BrowserAuthentication[Future, String, String](
      persistence,
      BrowserPresentation(() => "fresh", (state, _) => allowed(state), (state, _, _) => state),
      config,
      storageLimits = limits,
      clock = () => time,
      reporter = reporter,
      snapshots = snapshots,
      sensitiveAccess = _ => {
        if (factoryFails.get()) throw new IllegalStateException("Synthetic policy factory failure")
        None
      }
    )
    val bundle = browser.bundle()
    val viewKey = Qsid.of("device", "view")
    def request(binding: String = "b" * 43, session: Option[String] = None): HttpRequest[Future] = Request(
      Request.Method.Get,
      PathAndQuery.Root,
      Seq("Origin" -> "https://example.test"),
      None,
      Stream.empty[Future, Bytes],
      Some("spoonbill_binding=" + binding + session.fold("")("; spoonbill_session=" + _))
    )
    def open(qsid: Qsid = viewKey): SessionGuard[Future, String] = openOwned(qsid)._1
    def openOwned(qsid: Qsid, binding: String = "b" * 43): (SessionGuard[Future, String], ConnectionId) = {
      val owner = ConnectionId.fromUuid(new UUID(0L, ids.incrementAndGet()))
      val guard = await(bundle.access.open(qsid, request(binding), owner))
      guard.applicationStateInitialization match {
        case ApplicationStateInitialization.Retained() => ()
        case ApplicationStateInitialization.Reconstructed(acknowledge) => await(acknowledge())
      }
      guard -> owner
    }
    def manager = await(bundle.presentationStore.get(viewKey.deviceId, viewKey.sessionId))
    def close(): Unit = {
      releaseFails.set(false); authorizeFails.set(false); factoryFails.set(false)
      releaseDelay.get().foreach(_.trySuccess(())); authorizeDelay.get().foreach(_.trySuccess(()))
      authorizeHold.get().foreach(_._2.trySuccess(()))
      captureHold.get().foreach(_._2.trySuccess(()))
      await(browser.close())
    }
  }
  private def withFixture(body: Fixture => Unit): Unit = {
    val fixture = new Fixture
    try body(fixture)
    finally fixture.close()
  }

  "Shared output policy" should "check current and produced presentation in one observation and detach rejected owners" in {
    for ((produced, current, accepted) <- Vector(
      ("fresh", "fresh", true), ("forbidden", "fresh", false), ("fresh", "forbidden", false)
    )) {
      val fixture = new Fixture(ownership = BrowserOwnership.SharedViews, allowed = _ != "forbidden")
      try {
        val guard = fixture.open()
        fixture.authorizeCalls.set(0)
        val result = guard.outputAdmission.get("fixed frame", produced, current)
        if (accepted) await(result) shouldBe "fixed frame"
        else {
          intercept[SessionAccessDenied](await(result))
          await(fixture.underlying.resources).ownedViews shouldBe 0
        }
        fixture.authorizeCalls.get() shouldBe 1
      } finally fixture.close()
    }
  }

  it should "reject changed captured authority in the same observation even when both presentations remain allowed" in {
    val fixture = new Fixture(ownership = BrowserOwnership.SharedViews)
    try {
      val guard = fixture.open()
      fixture.authorizeCalls.set(0)
      fixture.authorizeNewGeneration.set(true)
      intercept[SessionAccessDenied](await(guard.outputAdmission.get("fixed frame", "fresh", "fresh")))
      fixture.authorizeCalls.get() shouldBe 1
      await(fixture.underlying.resources).ownedViews shouldBe 0
      // Detachment prevents later output even if the provider's observation
      // returns to its earlier value; a new socket must acquire fresh authority.
      fixture.authorizeNewGeneration.set(false)
      intercept[SessionAccessDenied](await(guard.outputAdmission.get("later frame", "fresh", "fresh")))
      fixture.authorizeCalls.get() shouldBe 1
    } finally fixture.close()
  }

  "Coordinator cleanup" should "keep a failed release retryable without restoring its discarded presentation" in withFixture {
    f =>
      val guard = f.open()
      val old   = f.manager
      await(old.write(Id("1_2"), "must be discarded"))
      val snapshot = await(old.snapshot)
      f.releaseFails.set(true)
      await(guard.close().failed) shouldBe f.releaseError
      await(f.underlying.resources).ownedViews shouldBe 1
      intercept[BoundedPresentationStore.Rejected](snapshot.apply[String](Id.TopLevel))
      f.releaseFails.set(false)
      await(guard.close())
      await(f.underlying.resources).ownedViews shouldBe 0
      val next = f.open()
      await(f.manager.read[String](Id("1_2"))) shouldBe None
      await(next.close())
  }

  it should "detach snapshots before an asynchronous provider release settles" in withFixture { f =>
    val guard    = f.open()
    val snapshot = await(f.manager.snapshot)
    val release  = Promise[Unit]()
    f.releaseDelay.set(Some(release))
    val closing = guard.close()
    closing.isCompleted shouldBe false
    intercept[BoundedPresentationStore.Rejected](snapshot.apply[String](Id.TopLevel))
    release.success(())
    await(closing)
    await(f.underlying.resources).ownedViews shouldBe 0
  }

  it should "retry ownership cleanup after an unexpected authorization failure" in withFixture { f =>
    val guard = f.open()
    val old   = f.manager
    f.authorizeFails.set(true)
    f.releaseFails.set(true)
    await(guard.authorize("fresh").failed) shouldBe f.authorizeError
    intercept[BoundedPresentationStore.Rejected](await(old.read[String](Id.TopLevel)))
    await(f.underlying.resources).ownedViews shouldBe 1
    f.releaseFails.set(false)
    await(f.browser.maintenance())
    await(f.underlying.resources).ownedViews shouldBe 0
    await(guard.close())
  }

  it should "release a claimed owner when an application policy factory throws" in withFixture { f =>
    f.factoryFails.set(true)
    intercept[IllegalStateException](f.open())
    await(f.underlying.resources).ownedViews shouldBe 0
    f.factoryFails.set(false)
    val guard = f.open()
    await(guard.authorize("fresh"))
    await(guard.close())
  }

  it should "bound failed claims awaiting cleanup before acquiring another provider resource" in {
    val f = new Fixture(BoundedPresentationStore.Limits(active = 1, pending = 1))
    try {
      f.factoryFails.set(true)
      f.releaseFails.set(true)
      intercept[IllegalStateException](f.open(Qsid.of("device", "first")))
      intercept[IllegalStateException](f.open(Qsid.of("device", "second")))
      await(f.underlying.resources).ownedViews shouldBe 2
      intercept[SessionAccessDenied](f.open(Qsid.of("device", "third")))
      await(f.underlying.resources).views shouldBe 2
      f.factoryFails.set(false)
      f.releaseFails.set(false)
      await(f.browser.maintenance())
      await(f.underlying.resources).ownedViews shouldBe 0
      val guard = f.open(Qsid.of("device", "third"))
      await(guard.close())
    } finally f.close()
  }

  it should "reserve guard release while the ordinary coordinator queue is full" in withFixture { f =>
    val guard = f.open()
    val held  = Promise[Unit]()
    f.authorizeDelay.set(Some(held))
    val running = guard.authorize("fresh")
    val queued  = f.browser.currentPrincipal(f.request())
    val closing = guard.close()
    closing.isCompleted shouldBe false
    held.success(())
    await(running)
    await(queued).isRight shouldBe true
    await(closing)
    await(f.underlying.resources).ownedViews shouldBe 0
  }

  it should "preserve same-identity takeover nodes when disconnected retention is full" in {
    val f = new Fixture(BoundedPresentationStore.Limits(disconnected = 1))
    try {
      val first = f.open()
      await(f.manager.write(Id("1_2"), "retained"))
      val other = f.open(Qsid.of("device", "other"))
      await(other.close())
      val next = f.open()
      await(f.manager.read[String](Id("1_2"))) shouldBe Some("retained")
      await(first.close())
      await(next.authorize("fresh"))
      await(next.close())
    } finally f.close()
  }

  "Maintenance sweep" should "let other coordinator work interleave between per-view revalidations" in withFixture {
    f =>
      val (_, first)      = f.openOwned(Qsid.of("device", "first"))
      val (_, second)     = f.openOwned(Qsid.of("device", "second"))
      val (_, third)      = f.openOwned(Qsid.of("device", "third"))
      val (click, fourth) = f.openOwned(Qsid.of("device", "fourth"))
      val held            = Promise[Unit]()
      f.authorizeHold.set(Some(first -> held))
      f.authorizeLog.set(Vector.empty)
      val sweep = f.browser.maintenance()
      f.authorizeLog.get() shouldBe Vector(first)
      // Queued while the first revalidation is held; it must not wait for the
      // other views, which a single sweep turn would have checked first.
      val authorized = click.authorize("fresh")
      authorized.isCompleted shouldBe false
      held.success(())
      await(authorized)
      await(sweep)
      // The click ran before the remaining revalidations, which end with the
      // click's own view.
      f.authorizeLog.get() shouldBe Vector(first, fourth, second, third, fourth)
  }

  it should "skip a view closed after the sweep started" in withFixture { f =>
    val (_, first)      = f.openOwned(Qsid.of("device", "first"))
    val (second, other) = f.openOwned(Qsid.of("device", "second"))
    val held            = Promise[Unit]()
    f.authorizeHold.set(Some(first -> held))
    f.authorizeLog.set(Vector.empty)
    val sweep   = f.browser.maintenance()
    val closing = second.close()
    closing.isCompleted shouldBe false
    held.success(())
    await(closing)
    await(sweep)
    f.authorizeLog.get() shouldBe Vector(first)
    await(f.underlying.resources).ownedViews shouldBe 1
  }

  it should "end quietly when close is requested during the sweep" in withFixture { f =>
    val (_, first) = f.openOwned(Qsid.of("device", "first"))
    f.openOwned(Qsid.of("device", "second"))
    val held = Promise[Unit]()
    f.authorizeHold.set(Some(first -> held))
    f.authorizeLog.set(Vector.empty)
    val sweep   = f.browser.maintenance()
    val closing = f.browser.close()
    closing.isCompleted shouldBe false
    held.success(())
    await(sweep)
    await(closing)
    f.authorizeLog.get() shouldBe Vector(first)
  }

  "Concurrent checks" should "run checks of different bindings concurrently and serialize one binding" in {
    val f = new Fixture(concurrency = Some(BrowserCheckConcurrency(2)))
    try {
      val (first, a)  = f.openOwned(Qsid.of("device", "first"), binding = "a" * 43)
      val (second, _) = f.openOwned(Qsid.of("device", "second"), binding = "c" * 43)
      val (third, _)  = f.openOwned(Qsid.of("device", "third"), binding = "a" * 43)
      val held        = Promise[Unit]()
      f.authorizeHold.set(Some(a -> held))
      f.authorizeLog.set(Vector.empty)
      val one = first.authorize("fresh")
      one.isCompleted shouldBe false
      // Another binding's check runs beside the held one; the same binding's waits.
      await(second.authorize("fresh"))
      val more = third.authorize("fresh")
      more.isCompleted shouldBe false
      held.success(())
      await(one)
      await(more)
      f.authorizeLog.get().size shouldBe 3
      await(first.close()); await(second.close()); await(third.close())
    } finally f.close()
  }

  it should "serialize HTTP checks of one binding cookie that separate requests parse" in {
    val f = new Fixture(concurrency = Some(BrowserCheckConcurrency(2)))
    try {
      val held = Promise[Unit]()
      f.captureHold.set(Some("a" * 43 -> held))
      f.captureLog.set(Vector.empty)
      // Each request parses its own cookie: the checks share no secret object,
      // only the binding's digest, which keys their read turns.
      val one = f.browser.currentPrincipal(f.request("a" * 43))
      one.isCompleted shouldBe false
      // Another binding's check runs beside the held one.
      await(f.browser.currentPrincipal(f.request("c" * 43))) shouldBe Right(None)
      // The same binding's check waits for its turn before it reaches the provider.
      val more = f.browser.currentPrincipal(f.request("a" * 43))
      f.captureLog.get() shouldBe Vector("a" * 43, "c" * 43)
      held.success(())
      await(one) shouldBe Right(None)
      await(more) shouldBe Right(None)
      f.captureLog.get() shouldBe Vector("a" * 43, "c" * 43, "a" * 43)
      // A session token that does not belong to the binding is denied.
      await(f.browser.currentPrincipal(f.request("a" * 43, Some("x" * 43)))) shouldBe Left(BrowserFailure.Denied)
    } finally f.close()
  }

  it should "deny a queued check of a view denied in a read turn without another observation" in {
    val f = new Fixture(concurrency = Some(BrowserCheckConcurrency(2)))
    try {
      val (guard, owner) = f.openOwned(f.viewKey)
      val old            = f.manager
      val held           = Promise[Unit]()
      f.authorizeHold.set(Some(owner -> held))
      f.authorizeLog.set(Vector.empty)
      val denied  = guard.authorize("fresh")
      val binding = new InvocationBinding(InvocationId.fromUuid(new UUID(0L, 99L)), owner,
        expectedAuthority = Some(f.browser.authority))
      val queued = f.browser.authority.resolve(binding)
      queued.isCompleted shouldBe false
      held.failure(f.authorizeError)
      await(denied.failed) shouldBe f.authorizeError
      await(queued) shouldBe Left(AccessDenied.StaleAuthority)
      f.authorizeLog.get() shouldBe Vector(owner)
      await(f.underlying.resources).ownedViews shouldBe 0
      intercept[BoundedPresentationStore.Rejected](await(old.read[String](Id.TopLevel)))
    } finally f.close()
  }

  it should "give a same-identity reconnect queued ahead of the deferred detach a fresh presentation" in {
    val f = new Fixture(concurrency = Some(BrowserCheckConcurrency(2)))
    try {
      val (guard, owner) = f.openOwned(f.viewKey)
      await(f.manager.write(Id("1_2"), "denied presentation"))
      val held = Promise[Unit]()
      f.authorizeHold.set(Some(owner -> held))
      val denied = guard.authorize("fresh")
      val reconnect = f.bundle.access
        .resume(f.viewKey, f.request(), ConnectionId.fromUuid(new UUID(0L, 77L))).get
      reconnect.isCompleted shouldBe false
      held.failure(f.authorizeError)
      await(denied.failed) shouldBe f.authorizeError
      val resumed = await(reconnect)
      resumed.applicationStateInitialization match {
        case ApplicationStateInitialization.Reconstructed(complete) => await(complete())
        case other => fail(s"Expected a fresh presentation, got $other")
      }
      await(f.manager.read[String](Id("1_2"))) shouldBe None
      await(resumed.close())
    } finally f.close()
  }

  it should "keep the presentation when the queue bound rejects a check" in {
    val f = new Fixture(concurrency = Some(BrowserCheckConcurrency(2)))
    try {
      val (guard, owner) = f.openOwned(f.viewKey)
      await(f.manager.write(Id("1_2"), "kept presentation"))
      val held = Promise[Unit]()
      f.authorizeHold.set(Some(owner -> held))
      val running = guard.authorize("fresh")
      // The queue bound is one: a second queued turn fills it and a third is rejected.
      val queued   = f.browser.localHistoryUsage
      val rejected = guard.authorize("fresh")
      intercept[IllegalStateException](await(rejected))
      held.success(())
      await(running)
      await(queued)
      val resumed = await(f.bundle.access
        .resume(f.viewKey, f.request(), ConnectionId.fromUuid(new UUID(0L, 78L))).get)
      resumed.applicationStateInitialization match {
        case ApplicationStateInitialization.Retained() => ()
        case other => fail(s"Expected the kept presentation, got $other")
      }
      await(f.manager.read[String](Id("1_2"))) shouldBe Some("kept presentation")
      await(resumed.close())
    } finally f.close()
  }

  it should "let close release a view whose deferred detach the gate rejected" in {
    val f = new Fixture(concurrency = Some(BrowserCheckConcurrency(2)))
    try {
      val (guard, owner) = f.openOwned(f.viewKey)
      val held           = Promise[Unit]()
      f.authorizeHold.set(Some(owner -> held))
      f.releaseCalls.set(0)
      val denied  = guard.authorize("fresh")
      val closing = f.browser.close()
      closing.isCompleted shouldBe false
      held.failure(f.authorizeError)
      await(denied.failed) shouldBe f.authorizeError
      await(closing)
      f.releaseCalls.get() shouldBe 1
    } finally f.close()
  }

  "An HTTP check" should "deny a session cookie that is no token instead of checking anonymously" in withFixture { f =>
    f.open()
    // The same binding without a session cookie is an anonymous browser.
    await(f.browser.currentPrincipal(f.request())) shouldBe Right(None)
    await(f.browser.currentPrincipal(f.request(session = Some("malformed")))) shouldBe Left(BrowserFailure.Denied)
    val access = f.bundle.access
    await(access.authorizeHttp(f.request(), "fresh"))
    intercept[SessionAccessDenied](await(access.authorizeHttp(f.request(session = Some("malformed")), "fresh")))
  }

  it should "count concurrent provider refusals and preserve the denial when reporting fails" in {
    val reports = new Reports
    reports.failing = true
    val f = new Fixture(concurrency = Some(BrowserCheckConcurrency(32)), reporter = reports)
    try {
      val access = f.bundle.access
      f.captureFailure.set(Some(BrowserFailure.StorageFailure))
      val checks = (1 to 32).map { index =>
        // Separate bindings admit concurrent read turns on the same coordinator.
        Future {
          val request = f.request(binding = f"$index%043d", session = Some("s" * 43))
          access.authorizeHttp(request, "private presentation")
        }(scala.concurrent.ExecutionContext.global).flatten.failed
      }
      await(Future.sequence(checks)).foreach { error =>
        error shouldBe a[SessionAccessDenied]
        error.getMessage shouldBe "Session access denied"
      }
      val expected = Vector(1, 2, 4, 8, 16, 32).map { count =>
        s"Browser provider refusal operation=inspectPrincipal reason=StorageFailure count=$count"
      }
      reports.errors.map(_._1) should contain theSameElementsAs expected
      reports.errors.forall(_._2 == null) shouldBe true
      f.captureFailure.set(Some(BrowserFailure.Denied))
      intercept[SessionAccessDenied](await(access.authorizeHttp(f.request(), "private presentation")))
      reports.warnings shouldBe Vector("Browser provider refusal operation=inspectPrincipal reason=Denied count=1")
    } finally f.close()
  }

  "Coordinator diagnostics" should "require a reporter at construction" in withFixture { f =>
    val error = intercept[IllegalArgumentException] {
      new BrowserAuthentication[Future, String, String](
        f.persistence, BrowserPresentation(() => "fresh", (_, _) => true, (state, _, _) => state), f.config,
        reporter = null
      )
    }
    error.getMessage should include("Missing browser authentication reporter")
  }

  it should "report the provider refusal when maintenance detaches a view and distinguish changed authority" in {
    val reports = new Reports
    val f = new Fixture(reporter = reports)
    try {
      val first = f.open()
      f.authorizeNewGeneration.set(true)
      intercept[SessionAccessDenied](await(first.authorize("fresh")))
      f.authorizeNewGeneration.set(false)

      val second = f.open()
      f.authorizeRefused.set(true)
      await(f.browser.maintenance())
      await(f.underlying.resources).ownedViews shouldBe 0
      intercept[SessionAccessDenied](await(second.authorize("fresh")))
      reports.errors.map(_._1) shouldBe
        Vector("Browser provider refusal operation=authorize reason=StorageFailure count=1")
      reports.warnings shouldBe empty
    } finally f.close()
  }

  it should "report a refused snapshot observation and detach without reporting a changed identity" in {
    val reports = new Reports
    val refuse = new AtomicBoolean(true)
    val foreign = new BrowserCapabilityScope[String]
    val observations = new BrowserWriteObservations[Future, String] {
      def observeWrite(view: BrowserView[String]): Future[Either[BrowserFailure, BrowserWriteObservation[String]]] =
        if (refuse.get()) Future.successful(Left(BrowserFailure.StorageFailure))
        else {
          val identity = foreign.identity(view.identity.binding, None, 0, None)
          val other = foreign.view(identity, view.qsid, view.connectionId, view.ownerId, view.epoch)
          Future.successful(Right(foreign.writeObservation(identity, other, ViewRevision.initial).get))
        }
    }
    val f = new Fixture(reporter = reports, writeObservations = Some(observations), snapshots = view =>
      Some(new ViewSnapshotSession[Future, String] with ObservedSnapshotWrites[Future, String] {
        def ownerEpoch = view.fence.epoch
        def initialize(fresh: String) = Future.successful(fresh)
        def commit(candidate: String) = fail("A refused observation must not commit a snapshot")
        def commitObserved(receipt: SnapshotRevisionReceipt, candidate: String) = fail("Unexpected observed commit")
      })
    )
    try {
      def check(): Unit = {
        val write = f.open().observedRootWrite.get
        intercept[SessionAccessDenied](await(write.observe("fresh", "updated")))
        await(f.underlying.resources).ownedViews shouldBe 0
      }
      check()
      refuse.set(false)
      check()
      reports.errors.map(_._1) shouldBe
        Vector("Browser provider refusal operation=observeWrite reason=StorageFailure count=1")
      reports.warnings shouldBe empty
    } finally f.close()
  }

  it should "report the refused replacement stage while preserving its transport result" in {
    val reports = new Reports
    val f = new Fixture(reporter = reports)
    try {
      val replacement = f.bundle.completion.replacement.get
      val binding = BrowserTestSecrets.bindingSecret("b" * 43)
      val token = BrowserTestSecrets.sessionToken("t" * 43)
      val request = new BrowserReplacementRequest(binding, Some(token), None)
      await(replacement.recover(request)) shouldBe AuthenticationReplacementRecovery.Unavailable
      f.recoveryOverride.set(Some(BrowserReplacementRecovery.CommittedUnavailable))
      await(replacement.recover(request)) shouldBe AuthenticationReplacementRecovery.Unavailable
      val foreign = new BrowserCapabilityScope[String]
      val delivery = foreign.replacementDelivery(request, new UUID(0L, 1L))
      f.recoveryOverride.set(Some(BrowserReplacementRecovery.Deliver(delivery)))
      await(replacement.recover(request)) shouldBe AuthenticationReplacementRecovery.Unavailable
      f.captureFailure.set(Some(BrowserFailure.StorageFailure))
      await(replacement.activate(binding, None)) shouldBe false
      await(replacement.activate(binding, Some(token))) shouldBe false
      reports.warnings shouldBe Vector(
        "Browser provider refusal operation=recoverReplacement reason=Missing count=1",
        "Browser provider refusal operation=deliverReplacement reason=Denied count=1"
      )
      reports.errors.map(_._1) shouldBe
        Vector("Browser provider refusal operation=capture reason=StorageFailure count=1")
      f.replacementCalls.get() shouldBe 3
    } finally f.close()
  }

  it should "honor a decorator that hides replacement even when wrapping a replacement-capable provider" in {
    val f = new Fixture(exposeReplacement = false)
    try {
      f.bundle.completion.replacement shouldBe None
      f.browser.authority.replacement shouldBe None
      f.open().replacementCompletion shouldBe None
      intercept[IllegalArgumentException](f.browser.recoverReplacementOutcome(CeremonyId(new UUID(0L, 1L))))
      f.replacementCalls.get() shouldBe 0
    } finally f.close()
  }
}
