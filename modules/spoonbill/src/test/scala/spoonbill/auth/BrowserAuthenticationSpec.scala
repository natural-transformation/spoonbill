package spoonbill.auth

import avocet.Id
import avocet.dsl.*
import avocet.dsl.html.*
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong, AtomicReference}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import spoonbill.core.auth.{
  BrowserCapacityResource,
  BrowserCapacityWarning,
  BrowserChallenge,
  BrowserConfiguration,
  BrowserContinuation,
  BrowserPersistenceLimits,
  BrowserProviderScope,
  BrowserRetentionPolicy,
  HostPrincipal
}
import spoonbill.Qsid
import spoonbill.action.*
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Reporter, Stream}
import spoonbill.core.security.Identifiers.{ConnectionId, InvocationId}
import spoonbill.internal.TimerTestSupport.Reports
import spoonbill.server.*
import spoonbill.state.BoundedPresentationStore
import spoonbill.state.javaSerialization.*
import spoonbill.testExecution.defaultExecutor
import spoonbill.web.{PathAndQuery, Request}

object BrowserAuthenticationSpec {
  final case class Page(
    label: String = "fresh",
    protectedPage: Boolean = false,
    user: Option[String] = None,
    continuation: Option[BrowserContinuation] = None
  )
}

/**
 * Test coordinator wiring and authority/presentation transitions independently
 * of the provider's own transaction conformance tests.
 */
final class BrowserAuthenticationSpec extends AnyFlatSpec with Matchers {
  import BrowserAuthenticationSpec.*
  private given Effect[Future]                    = Effect.futureEffect
  private val origin                              = "https://app.example"
  private val start                               = Instant.parse("2026-10-11T00:00:00Z")
  private val browserBinding                      = "b" * 43
  private val bindingSecret                       = BrowserBindingSecret.fromString(browserBinding).toOption.get
  private def sessionToken(text: String)          = BrowserSessionToken.fromString(text).toOption
  private val qsid                                = Qsid.of("device", "view")
  private val child                               = Id("1_2")
  private def await[A](value: Future[A]): A       = Await.result(value, 5.seconds)
  private def right[E, A](value: Either[E, A]): A = value.fold(error => fail(s"Expected success, got $error"), identity)
  private def acknowledge(guard: SessionGuard[Future, Page]): Unit = guard.applicationStateInitialization match {
    case ApplicationStateInitialization.Retained()              => ()
    case ApplicationStateInitialization.Reconstructed(complete) => await(complete())
  }

  private final class Fixture(
    reconnectSeconds: Long = BoundedPresentationStore.Limits().reconnectSeconds,
    providerLimits: BrowserPersistenceLimits = BrowserPersistenceLimits(),
    presentationLimits: BoundedPresentationStore.Limits = BoundedPresentationStore.Limits(),
    warningPercent: Int = 80,
    warning: BrowserCapacityWarning => Unit = _ => (),
    reporter: Reporter = Reporter.PrintReporter
  ) {
    private val ids                = new AtomicLong()
    def id(): UUID                 = new UUID(0L, ids.incrementAndGet())
    def connection(): ConnectionId = ConnectionId.fromUuid(id())
    val time                       = new AtomicReference(start)
    val freshPages                 = new AtomicInteger()
    val configuration              = BrowserConfiguration.parse("test", "browser", Set(origin),
      capacityWarningPercent = warningPercent)
      .fold(errors => throw new IllegalArgumentException(errors.map(_.message).mkString("; ")), identity)
    val provider = new InMemoryBrowserPersistence[Future, Map[UUID, HostPrincipal[String]], String](
      Map.empty,
      new InMemoryBrowserPersistence.Host[Map[UUID, HostPrincipal[String]], String] {
        def resolve(
          state: Map[UUID, HostPrincipal[String]],
          sessionId: UUID,
          now: Instant
        ): Option[HostPrincipal[String]] =
          state.get(sessionId).filter(value => now.isBefore(value.expiresAt))
      },
      () => time.get(),
      () => id(),
      limits = providerLimits,
      scope = configuration.scope
    )
    val browser = new BrowserAuthentication[Future, Page, String](
      provider,
      BrowserPresentation(
        () => { freshPages.incrementAndGet(); Page() },
        (page, principal) => !page.protectedPage || principal.nonEmpty,
        (page, principal, continuation) => page.copy(user = principal, continuation = continuation)
      ),
      configuration,
      storageLimits = presentationLimits.copy(reconnectSeconds = reconnectSeconds),
      clock = () => time.get(),
      onCapacityWarning = warning,
      reporter = reporter
    )
    val base = SpoonbillServiceConfig[Future, Page, Any](
      stateLoader = StateLoader.default(Page()),
      document = page => Html(body(div(page.label)))
    )
    lazy val bundle     = browser.bundle()
    lazy val configured = base.copy(sessionMode = SessionMode.BrowserAuth(bundle))
    lazy val access     = bundle.access

    def request(
      token: Option[String] = None,
      binding: Option[String] = Some(browserBinding),
      method: Request.Method = Request.Method.Get,
      headers: Seq[(String, String)] = Seq("Origin" -> origin)
    ): HttpRequest[Future] = {
      val cookies = binding.toSeq.map(configuration.policy.bindingCookieName.value + "=" + _) ++
        token.toSeq.map(configuration.policy.sessionCookieName.value + "=" + _)
      Request(method, PathAndQuery.Root, headers, None, Stream.empty[Future, Bytes], Some(cookies.mkString("; ")))
    }
    def open(owner: ConnectionId, token: Option[String] = None): SessionGuard[Future, Page] = {
      val guard = await(access.open(qsid, request(token), owner))
      // These coordinator-only tests adopt the prepared state directly, without
      // SessionsService's loader/router initialization.
      acknowledge(guard)
      guard
    }
    def manager = await(bundle.presentationStore.get(qsid.deviceId, qsid.sessionId))
    def binding(owner: ConnectionId, expected: AnyRef = browser.authority): InvocationBinding =
      new InvocationBinding(InvocationId.fromUuid(id()), owner, expectedAuthority = Some(expected))
    def context(owner: ConnectionId): PublicActionContext = {
      val captured = Promise[PublicActionContext]()
      val action = new Actions[Future, Page, String]
        .public(right(ActionName.parse("test.context")), InputSchema.empty, PublicPolicy.allow[Future, Unit]) {
          (_, context) =>
            captured.success(context)
            Future.successful(UiOutcome.noUpdate[Page])
        }
      await(ActionDispatcher.public(action, Vector.empty, binding(owner))) match {
        case InvocationResult.Completed(StateUpdate.NoUpdate()) => ()
        case other                                              => fail(s"The public action did not dispatch: $other")
      }
      await(captured.future)
    }
    def prepare(owner: ConnectionId, user: String = "alice", rawToken: String = "t" * 43): CommittedAuthentication = {
      val ceremony = right(await(browser.begin(context(owner))))
      right(await(provider.prepare(ceremony) { transaction =>
        val session = id()
        val expiry  = time.get().plusSeconds(3600)
        transaction.modify(_ + (session -> HostPrincipal(user, user, 0L, 0L, expiry)))
        new HostSessionPrepared(session, id(), expiry, right(BrowserSessionToken.fromString(rawToken)))
      }))
    }
    def delivered(receipt: CommittedAuthentication): String =
      await(provider.deliver(receipt.completionId, bindingSecret)).get.reveal
    def close(): Unit = await(browser.close())
  }

  private def withFixture(run: Fixture => Unit): Unit = {
    val fixture = new Fixture
    try run(fixture)
    finally fixture.close()
  }

  "Browser authentication" should "reject disabled WebSockets at service startup" in withFixture { f =>
    intercept[IllegalArgumentException] {
      spoonbillService(f.configured.copy(webSocketEnabled = false))
    }.getMessage should include("uncompressed WebSocket")
  }

  it should "reject compressed WebSockets at service startup" in withFixture { f =>
    intercept[IllegalArgumentException] {
      spoonbillService(f.configured.copy(webSocketCompressionEnabled = true))
    }.getMessage should include("uncompressed WebSocket")
  }

  it should "reject the coordinator's guard in the JVM constructor for a custom guard" in withFixture { f =>
    val constructor = classOf[SessionMode.CustomGuard[Future, Page]].getConstructors.head
    val failure = intercept[java.lang.reflect.InvocationTargetException] {
      constructor.newInstance(f.bundle.access, None)
    }.getCause
    failure shouldBe a[IllegalArgumentException]
    failure.getMessage should include("browser security bundle")
  }

  it should "supply the newly issued binding to the initial HTTP loader and mandatory guard" in withFixture { f =>
    val seen           = new AtomicReference[Option[String]](None)
    val seenCredential = new AtomicReference[Option[String]](None)
    val loader: StateLoader[Future, Page] = (_, request) => {
      seen.set(request.cookie(f.configuration.policy.bindingCookieName.value))
      seenCredential.set(request.cookie(f.configuration.policy.sessionCookieName.value))
      f.browser.currentPrincipal(request).map(result => Page(label = "initial public page", user = right(result)))
    }
    val service  = spoonbillService(f.configured.copy(stateLoader = loader)).service
    val response = await(service.http(f.request(token = Some("s" * 43), binding = None)))
    response.status.code shouldBe 200
    val cookie = response.headers.collectFirst {
      case ("Set-Cookie", value) if value.startsWith(f.configuration.policy.bindingCookieName.value + "=") =>
        value.drop(f.configuration.policy.bindingCookieName.value.length + 1).takeWhile(_ != ';')
    }.getOrElse(fail("The initial page did not establish a browser binding"))
    cookie should fullyMatch regex "[A-Za-z0-9_-]{43}"
    seen.get() shouldBe Some(cookie)
    seenCredential.get() shouldBe None
    await(response.body.fold(Bytes.empty)(_ ++ _)).asUtf8String should include("initial public page")
    await(f.provider.resources).bindings shouldBe 0
  }

  it should "serve repeated cookie-free pages and deny protected pages without retaining admissions" in withFixture {
    f =>
      val service = spoonbillService(f.configured).service
      (1 to 100).foreach { _ =>
        val response = await(service.http(f.request(binding = None)))
        response.status.code shouldBe 200
        await(response.body.cancel())
      }
      val deniedService =
        spoonbillService(f.configured.copy(stateLoader = StateLoader.default(Page(protectedPage = true)))).service
      (1 to 100).foreach { _ =>
        intercept[SessionAccessDenied](await(deniedService.http(f.request(binding = None))))
      }
      await(f.provider.resources).bindings shouldBe 0
      await(f.provider.resources).views shouldBe 0
      val guard = f.open(f.connection())
      await(f.provider.resources).bindings shouldBe 1
      await(guard.close())
  }

  "Browser authentication authority" should "enforce public/protected presentation and default-deny sensitive disclosure" in withFixture {
    f =>
      val owner = f.connection()
      val guard = f.open(owner)
      await(guard.authorize(Page()))
      guard.sensitive shouldBe None
      guard.viewSnapshots shouldBe None
      guard.actionAuthority shouldBe Some(f.browser.authority)
      await(f.browser.authority.resolve(f.binding(owner))) shouldBe Left(AccessDenied.Unauthenticated)
      await(f.access.authorizeHttp(f.request(), Page(label = "forged", user = Some("alice"))))
      intercept[SessionAccessDenied](
        await(f.access.authorizeHttp(f.request(), Page(protectedPage = true, user = Some("alice"))))
      )
      intercept[SessionAccessDenied](await(guard.authorize(Page(protectedPage = true, user = Some("alice")))))
      await(f.provider.resources).ownedViews shouldBe 0
      await(guard.close())
  }

  it should "reject an authenticated action's foreign authority before running its handler" in withFixture { f =>
    val owner    = f.connection()
    val guard    = f.open(owner)
    val invoked  = new AtomicInteger()
    val resolved = new AtomicInteger()
    val foreign = new SessionAuthority[Future, String] {
      def resolve(binding: InvocationBinding)                       = { resolved.incrementAndGet(); Future.successful(Right("forged")) }
      def revalidate(binding: InvocationBinding, principal: String) = Future.successful(AccessDecision.Allowed)
    }
    val action = new Actions[Future, Page, String].authenticated(
      right(ActionName.parse("test.protected")),
      InputSchema.empty,
      ActionPolicy[Future, Unit, String]((_, _) => Future.successful(AccessDecision.Allowed))
    ) { (_, _) =>
      invoked.incrementAndGet()
      Future.successful(UiOutcome.noUpdate[Page])
    }
    await(ActionDispatcher.authenticated(action, Vector.empty, f.binding(owner), foreign)) shouldBe
      InvocationResult.Rejected(ActionRejection.Access(AccessDenied.StaleAuthority))
    resolved.get() shouldBe 0
    invoked.get() shouldBe 0
    await(guard.close())
  }

  it should "keep the old socket anonymous through delivery and replace all nodes on the authenticated handshake" in withFixture {
    f =>
      await(f.bundle.presentationStore.create(qsid.deviceId, qsid.sessionId, Page()))
      val oldOwner     = f.connection()
      val oldGuard     = f.open(oldOwner)
      val staleManager = f.manager
      oldGuard.ownershipEpoch shouldBe None
      oldGuard.applicationStateInitialization shouldBe ApplicationStateInitialization.Retained[Future]()
      await(staleManager.write(Id.TopLevel, Page(label = "anonymous setup with an extra error banner")))
      await(staleManager.write(child, "anonymous component must not survive login"))
      val receipt = f.prepare(oldOwner)
      f.browser.complete(receipt) shouldBe UiOutcome.CommitAuthentication(receipt.completionId)
      val delivered = await(f.bundle.completion.deliver(receipt.completionId, bindingSecret)).get
      delivered.reveal should fullyMatch regex "[A-Za-z0-9_-]{43}"
      delivered.reveal should not be ("t" * 43)
      await(f.browser.authority.resolve(f.binding(oldOwner))) shouldBe Left(AccessDenied.Unauthenticated)
      await(oldGuard.close())
      val newOwner = f.connection()
      val newGuard = f.open(newOwner, Some(delivered.reveal))
      newGuard.ownershipEpoch shouldBe Some(right(await(f.browser.currentView(f.context(newOwner)))).fence.epoch)
      newGuard.viewSnapshots shouldBe None
      newGuard.applicationStateInitialization shouldBe a[ApplicationStateInitialization.Reconstructed[Future]]
      await(f.manager.read[String](child)) shouldBe None
      await(f.manager.read[Page](Id.TopLevel)) shouldBe Some(Page())
      await(newGuard.connected(Page())).user shouldBe Some("alice")
      await(newGuard.authorize(Page(protectedPage = true)))
      await(f.access.authorizeHttp(f.request(Some(delivered.reveal)), Page(protectedPage = true)))
      await(f.browser.authority.resolve(f.binding(newOwner))) shouldBe Right("alice")
      intercept[BoundedPresentationStore.Rejected](await(staleManager.write(child, "late")))
      await(oldGuard.close())
      await(newGuard.authorize(Page(protectedPage = true)))
      f.freshPages.get() shouldBe 1
      val authenticatedPage = Page(label = "recovery codes", protectedPage = true, user = Some("alice"))
      await(f.manager.write(Id.TopLevel, authenticatedPage))
      await(f.manager.write(child, "authenticated component"))
      await(newGuard.close())
      val resumed = await(f.access.resume(qsid, f.request(Some(delivered.reveal)), f.connection()).get)
      resumed.ownershipEpoch should not be empty
      resumed.applicationStateInitialization shouldBe ApplicationStateInitialization.Retained[Future]()
      resumed.ownershipEpoch.get.toLong should be > newGuard.ownershipEpoch.get.toLong
      await(f.manager.read[Page](Id.TopLevel)) shouldBe Some(authenticatedPage)
      await(f.manager.read[String](child)) shouldBe Some("authenticated component")
      await(resumed.authorize(authenticatedPage))
      f.freshPages.get() shouldBe 1
      await(resumed.close())
  }

  it should "retain component nodes for an ordinary same-identity reconnect and fence old ownership" in withFixture {
    f =>
      await(f.bundle.presentationStore.create(qsid.deviceId, qsid.sessionId, Page()))
      val firstOwner = f.connection()
      val first      = f.open(firstOwner)
      val old        = f.manager
      first.ownershipEpoch shouldBe None
      first.applicationStateInitialization shouldBe ApplicationStateInitialization.Retained[Future]()
      await(old.write(child, "retained component"))
      await(first.close())
      val second = await(f.access.resume(qsid, f.request(), f.connection()).get)
      second.ownershipEpoch shouldBe None
      second.applicationStateInitialization shouldBe ApplicationStateInitialization.Retained[Future]()
      await(f.manager.read[String](child)) shouldBe Some("retained component")
      intercept[BoundedPresentationStore.Rejected](await(old.read[String](child)))
      await(first.close())
      await(second.authorize(Page()))
      f.freshPages.get() shouldBe 0
      await(second.close())
  }

  it should "require a baseline when a handshake has no HTTP presentation to adopt" in withFixture { f =>
    val owner = f.connection()
    val guard = f.open(owner)
    guard.ownershipEpoch shouldBe Some(right(await(f.browser.currentView(f.context(owner)))).fence.epoch)
    guard.applicationStateInitialization shouldBe a[ApplicationStateInitialization.Reconstructed[Future]]
    await(f.manager.read[Page](Id.TopLevel)) shouldBe Some(Page())
    f.freshPages.get() shouldBe 1
    await(guard.close())
    val resumed = await(f.access.resume(qsid, f.request(), f.connection()).get)
    resumed.ownershipEpoch should not be empty
    resumed.applicationStateInitialization shouldBe ApplicationStateInitialization.Retained[Future]()
    f.freshPages.get() shouldBe 1
    await(resumed.close())
  }

  it should "discard an unacknowledged reconstructed baseline without eagerly completing its Future acknowledgement" in withFixture {
    f =>
      val first = await(f.access.open(qsid, f.request(), f.connection()))
      first.applicationStateInitialization shouldBe a[ApplicationStateInitialization.Reconstructed[Future]]
      await(first.close())
      await(f.bundle.presentationStore.exists(qsid.deviceId, qsid.sessionId)) shouldBe false
      await(f.provider.resources).ownedViews shouldBe 0

      val retry = await(f.access.resume(qsid, f.request(), f.connection()).get)
      retry.applicationStateInitialization shouldBe a[ApplicationStateInitialization.Reconstructed[Future]]
      val initialized = await(retry.connected(Page(label = "authorized application baseline")))
      await(retry.authorize(initialized))
      await(f.manager.write(Id.TopLevel, initialized))
      acknowledge(retry)
      await(retry.close())

      val retained = await(f.access.resume(qsid, f.request(), f.connection()).get)
      retained.applicationStateInitialization shouldBe ApplicationStateInitialization.Retained[Future]()
      await(f.manager.read[Page](Id.TopLevel)) shouldBe Some(initialized)
      await(retained.close())
  }

  it should "require a new baseline after same-authority disconnected presentation expires" in withFixture { f =>
    await(f.bundle.presentationStore.create(qsid.deviceId, qsid.sessionId, Page()))
    val first = f.open(f.connection())
    first.ownershipEpoch shouldBe None
    await(f.manager.write(Id.TopLevel, Page(label = "anonymous setup with an extra error banner")))
    await(f.manager.write(child, "expired component"))
    await(first.close())
    f.time.set(start.plusSeconds(BoundedPresentationStore.Limits().reconnectSeconds + 1))
    val resumed = await(f.access.resume(qsid, f.request(), f.connection()).get)
    resumed.ownershipEpoch should not be empty
    resumed.applicationStateInitialization shouldBe a[ApplicationStateInitialization.Reconstructed[Future]]
    await(f.manager.read[Page](Id.TopLevel)) shouldBe Some(Page())
    await(f.manager.read[String](child)) shouldBe None
    f.freshPages.get() shouldBe 1
    acknowledge(resumed)
    await(resumed.close())
    val retry = await(f.access.resume(qsid, f.request(), f.connection()).get)
    retry.ownershipEpoch should not be empty
    retry.applicationStateInitialization shouldBe ApplicationStateInitialization.Retained[Future]()
    f.freshPages.get() shouldBe 1
    await(retry.close())
  }

  it should "preserve an anonymous pending ceremony when connected presentation is reconstructed" in {
    val f = new Fixture(reconnectSeconds = 1)
    try {
      val owner     = f.connection()
      val first     = f.open(owner)
      val ceremony  = right(await(f.browser.begin(f.context(owner))))
      val challenge = BrowserChallenge("alice", 0L, 0L, "synthetic-challenge")
      right(await(f.provider.bindChallenge(ceremony, challenge)))
      await(first.close())
      f.time.set(start.plusSeconds(2))
      val resumed = await(f.access.resume(qsid, f.request(), f.connection()).get)
      resumed.applicationStateInitialization shouldBe a[ApplicationStateInitialization.Reconstructed[Future]]
      resumed.viewSnapshots shouldBe None
      val connected = await(resumed.connected(Page(label = "requested public route")))
      connected.label shouldBe "requested public route"
      connected.continuation.map(_.id) shouldBe Some(ceremony.id)
      connected.continuation.flatMap(_.challenge) shouldBe Some(challenge)
      await(resumed.authorize(connected))
      await(resumed.close())
    } finally f.close()
  }

  it should "suppress authenticated output when logout occurs during an awaited handler" in withFixture { f =>
    val initialOwner = f.connection()
    val initial      = f.open(initialOwner)
    val receipt      = f.prepare(initialOwner)
    val token        = await(f.bundle.completion.deliver(receipt.completionId, bindingSecret)).get.reveal
    await(initial.close())
    val owner   = f.connection()
    val guard   = f.open(owner, Some(token))
    val started = Promise[Unit]()
    val finish  = Promise[UiOutcome[Page]]()
    val action = new Actions[Future, Page, String].authenticated(
      right(ActionName.parse("test.awaited")),
      InputSchema.empty,
      ActionPolicy[Future, Unit, String]((_, _) => Future.successful(AccessDecision.Allowed))
    ) { (_, context) =>
      context.principal shouldBe "alice"
      started.success(())
      finish.future
    }
    val result = ActionDispatcher.authenticated(action, Vector.empty, f.binding(owner), f.browser.authority)
    await(started.future)
    await(f.bundle.completion.logout(bindingSecret, sessionToken(token)))
    finish.success(UiOutcome.modify[Page](_.copy(label = "must not publish")))
    await(result) shouldBe InvocationResult.OutputSuppressed(AccessDenied.StaleAuthority)
    await(guard.close())
  }

  it should "fence a still-open predecessor on takeover without letting its late close erase the successor" in withFixture {
    f =>
      val firstOwner = f.connection()
      val first      = f.open(firstOwner)
      val old        = f.manager
      await(old.write(child, "kept on takeover"))
      val second = f.open(f.connection())
      intercept[SessionAccessDenied](await(first.authorize(Page())))
      await(first.close())
      await(f.manager.read[String](child)) shouldBe Some("kept on takeover")
      await(second.authorize(Page()))
      await(f.provider.resources).ownedViews shouldBe 1
      await(second.close())
  }

  it should "invalidate logged-out presentation and build fresh anonymous state on the next handshake" in withFixture {
    f =>
      val anonymousOwner = f.connection()
      val anonymous      = f.open(anonymousOwner)
      val receipt        = f.prepare(anonymousOwner)
      val token =
        await(f.bundle.completion.deliver(receipt.completionId, bindingSecret)).get.reveal
      await(anonymous.close())
      val authenticatedOwner = f.connection()
      val authenticated      = f.open(authenticatedOwner, Some(token))
      val old                = f.manager
      await(old.write(child, "authenticated-only component"))
      await(f.bundle.completion.logout(bindingSecret, sessionToken(token)))
      await(f.provider.resources).ownedViews shouldBe 0
      intercept[SessionAccessDenied](await(authenticated.authorize(Page())))
      intercept[BoundedPresentationStore.Rejected](await(old.read[String](child)))
      await(authenticated.close())
      val next = f.open(f.connection())
      next.ownershipEpoch should not be empty
      await(next.connected(Page())).user shouldBe None
      await(f.manager.read[String](child)) shouldBe None
      await(f.manager.read[Page](Id.TopLevel)) shouldBe Some(Page())
      intercept[SessionAccessDenied](await(f.access.authorizeHttp(f.request(Some(token)), Page(protectedPage = true))))
      await(next.close())
  }

  it should "reject unknown view resume and bad origins without allocating ownership" in withFixture { f =>
    val unknown = Qsid.of("device", "unknown")
    intercept[SessionAccessDenied](await(f.access.resume(unknown, f.request(), f.connection()).get))
    await(f.provider.resources).views shouldBe 0
    intercept[SessionAccessDenied](
      await(f.access.open(qsid, f.request(headers = Seq("Origin" -> "https://other.example")), f.connection()))
    )
    await(f.provider.resources).views shouldBe 0
  }

  it should "reject foreign completion receipts and closed provider receipts" in withFixture { f =>
    val owner   = f.connection()
    val guard   = f.open(owner)
    val receipt = f.prepare(owner)
    val other   = new Fixture
    try intercept[IllegalArgumentException](other.browser.complete(receipt))
    finally other.close()
    intercept[IllegalArgumentException](f.browser.complete(new BrowserCapabilityScope[String].committed(f.id())))
    await(guard.close())
    f.close()
    intercept[IllegalArgumentException](f.browser.complete(receipt))
  }

  it should "close idempotently, erase owned resources, and reject subsequent use" in withFixture { f =>
    val owner = f.connection()
    val guard = f.open(owner)
    val old   = f.manager
    await(old.write(child, "must be released"))
    val context = f.context(owner)
    f.prepare(owner)
    f.close()
    f.close()
    await(guard.close())
    await(f.provider.resources) shouldBe InMemoryBrowserPersistence.Resources(0, 0, 0, 0, 0, 0)
    intercept[BoundedPresentationStore.Rejected](await(old.read[String](child)))
    intercept[Exception](await(f.access.open(qsid, f.request(), f.connection())))
    intercept[Exception](await(f.browser.begin(context)))
  }

  it should "let the logout endpoint clear a stale memory-restart credential before public bootstrap" in withFixture {
    f =>
      val staleToken = "t" * 43
      await(f.browser.currentPrincipal(f.request(Some(staleToken)))).isLeft shouldBe true
      await(f.provider.resources).bindings shouldBe 0
      val endpoint = new spoonbill.server.internal.services.AuthenticationCompletionService[Future](
        f.bundle.completion
      )
      val response = await(endpoint.logout(f.request(Some(staleToken), method = Request.Method.Post)))
      response.status.code shouldBe 303
      response.headers.exists { case (name, value) =>
        val session = f.configuration.policy.sessionCookieName.value
        name == "Set-Cookie" && value.startsWith(session + "=;") && value.contains("Max-Age=0")
      } shouldBe true
      await(f.provider.resources).bindings shouldBe 0
      await(f.browser.currentPrincipal(f.request())) shouldBe Right(None)
      await(f.provider.resources).bindings shouldBe 0
      await(f.access.authorizeHttp(f.request(), Page()))
  }

  it should "bound local ownership history across repeated reconnects while retaining a live authenticated view" in {
    val f = new Fixture(
      reconnectSeconds = 1,
      providerLimits = BrowserPersistenceLimits(retainedBindings = 3, retainedViews = 3, anonymousBindings = 2,
        retention = BrowserRetentionPolicy(idleBindingSeconds = 2, idleViewSeconds = 2)),
      presentationLimits = BoundedPresentationStore.Limits(active = 2, pending = 2, history = 2)
    )
    try {
      val initialOwner = f.connection()
      val initial = f.open(initialOwner)
      val token = f.delivered(f.prepare(initialOwner))
      await(initial.close())
      val keeper = f.open(f.connection(), Some(token))
      for (index <- 1 to 25) {
        val temporary = Qsid.of("temporary", index.toString)
        val request = f.request(binding = Some(f"$index%043d"))
        val first = await(f.access.open(temporary, request, f.connection()))
        acknowledge(first)
        val old = await(f.bundle.presentationStore.get(temporary.deviceId, temporary.sessionId))
        await(first.close())
        val resumed = await(f.access.resume(temporary, request, f.connection()).get)
        acknowledge(resumed)
        intercept[BoundedPresentationStore.Rejected](await(old.read[Page](Id.TopLevel)))
        await(resumed.close())
        f.time.updateAndGet(_.plusSeconds(1))
        await(keeper.authorize(Page(protectedPage = true)))
        f.time.updateAndGet(_.plusSeconds(1))
        await(f.browser.maintenance())
        await(f.browser.localHistoryUsage) shouldBe ((1, 1))
        await(f.provider.resources).bindings shouldBe 1
        await(f.provider.resources).views shouldBe 1
        await(keeper.authorize(Page(protectedPage = true)))
        await(first.close())
      }
      await(keeper.close())
    } finally f.close()
  }

  it should "detach expired provider leases during maintenance and keep late cleanup away from a fresh owner" in {
    val f = new Fixture(
      providerLimits = BrowserPersistenceLimits(retention = BrowserRetentionPolicy(idleBindingSeconds = 2, idleViewSeconds = 2)),
      presentationLimits = BoundedPresentationStore.Limits(active = 1, pending = 1, history = 1)
    )
    try {
      val expired = f.open(f.connection())
      val manager = f.manager
      f.time.set(start.plusSeconds(2))
      await(f.browser.maintenance())
      await(f.browser.localHistoryUsage) shouldBe ((0, 0))
      await(f.provider.resources).ownedViews shouldBe 0
      intercept[SessionAccessDenied](await(expired.authorize(Page())))
      intercept[BoundedPresentationStore.Rejected](await(manager.read[Page](Id.TopLevel)))
      val fresh = f.open(f.connection())
      await(expired.close())
      await(fresh.authorize(Page()))
      await(f.provider.resources).ownedViews shouldBe 1
      await(f.browser.localHistoryUsage) shouldBe ((1, 1))
      await(fresh.close())
    } finally f.close()
  }

  it should "send capacity warnings to the browser reporter before and after service configuration" in {
    val browserReports = new Reports
    val serviceReports = new Reports
    val f = new Fixture(
      providerLimits = BrowserPersistenceLimits(retainedBindings = 2),
      warningPercent = 50,
      reporter = browserReports
    )
    try {
      right(await(f.provider.capture(bindingSecret, None, activate = false)))
      await(f.browser.maintenance())
      browserReports.warnings should have size 1
      browserReports.warnings.head should include("retainedBindings")

      val configured = f.base.copy(reporter = serviceReports, sessionMode = SessionMode.BrowserAuth(f.bundle))
      val host = spoonbillService(configured)
      host.isReady shouldBe true
      host.close()
      await(host.termination)
      host.isReady shouldBe false
      (configured.reporter eq serviceReports) shouldBe true
      val second = right(BrowserBindingSecret.fromString("c" * 43))
      right(await(f.provider.capture(second, None, activate = false)))
      await(f.browser.maintenance())
      browserReports.warnings should have size 2
      browserReports.warnings.last should include("retainedBindings")
      serviceReports.warnings shouldBe empty
    } finally f.close()
  }

  it should "emit capacity transitions once and rearm warnings after retained capacity recovers" in {
    val observed = new AtomicReference(Vector.empty[BrowserCapacityWarning])
    val f = new Fixture(
      reconnectSeconds = 1,
      providerLimits = BrowserPersistenceLimits(retainedBindings = 4, anonymousBindings = 10,
        retention = BrowserRetentionPolicy(idleBindingSeconds = 2, idleViewSeconds = 2)),
      warningPercent = 50,
      warning = value => { observed.updateAndGet(_ :+ value); () }
    )
    def open(index: Int): SessionGuard[Future, Page] = {
      val guard = await(f.access.open(Qsid.of("capacity", index.toString),
        f.request(binding = Some(f"$index%043d")), f.connection()))
      acknowledge(guard)
      guard
    }
    def bindings = observed.get().filter(_.resource == BrowserCapacityResource.RetainedBindings)
    try {
      val guards = (1 to 4).map(open)
      bindings shouldBe Vector(BrowserCapacityWarning(BrowserCapacityResource.RetainedBindings, 2, 4),
        BrowserCapacityWarning(BrowserCapacityResource.RetainedBindings, 4, 4))
      intercept[SessionAccessDenied](open(5))
      await(f.browser.maintenance())
      await(f.browser.maintenance())
      bindings.size shouldBe 2
      guards.foreach(guard => await(guard.close()))
      f.time.set(start.plusSeconds(3))
      await(f.browser.maintenance())
      await(f.provider.resources).bindings shouldBe 0
      await(f.browser.localHistoryUsage) shouldBe ((0, 0))
      bindings.size shouldBe 2
      val recovered = (6 to 7).map(open)
      bindings shouldBe Vector(BrowserCapacityWarning(BrowserCapacityResource.RetainedBindings, 2, 4),
        BrowserCapacityWarning(BrowserCapacityResource.RetainedBindings, 4, 4), BrowserCapacityWarning(BrowserCapacityResource.RetainedBindings, 2, 4))
      await(f.browser.maintenance())
      bindings.size shouldBe 3
      recovered.foreach(guard => await(guard.close()))
    } finally f.close()
  }

  it should "observe ceremony warning and exhaustion at admission and recover after expiry" in {
    val observed = new AtomicReference(Vector.empty[BrowserCapacityWarning])
    val f = new Fixture(
      providerLimits = BrowserPersistenceLimits(retainedCeremonies = 2, ceremoniesPerBinding = 2, ceremonySeconds = 2,
        retention = BrowserRetentionPolicy(historySeconds = 1, idleViewSeconds = 10)),
      warningPercent = 50,
      warning = value => { observed.updateAndGet(_ :+ value); () }
    )
    def ceremonies = observed.get().filter(_.resource == BrowserCapacityResource.RetainedCeremonies)
    try {
      val owner = f.connection()
      val guard = f.open(owner)
      val context = f.context(owner)
      right(await(f.browser.begin(context)))
      right(await(f.browser.begin(context)))
      await(f.browser.begin(context)).isLeft shouldBe true
      ceremonies shouldBe Vector(BrowserCapacityWarning(BrowserCapacityResource.RetainedCeremonies, 1, 2),
        BrowserCapacityWarning(BrowserCapacityResource.RetainedCeremonies, 2, 2))
      f.time.set(start.plusSeconds(3))
      await(f.browser.maintenance())
      right(await(f.browser.begin(context)))
      ceremonies.last shouldBe BrowserCapacityWarning(BrowserCapacityResource.RetainedCeremonies, 1, 2)
      ceremonies.size shouldBe 3
      await(guard.close())
    } finally f.close()
  }

  "Replacement transport" should "capture disclosure invocations without a retirement hint while marking replacement intent" in withFixture {
    f =>
      val anonymousOwner = f.connection()
      val anonymous      = f.open(anonymousOwner)
      val signedIn       = f.prepare(anonymousOwner)
      val token = f.delivered(signedIn)
      await(anonymous.close())
      val owner = f.connection()
      val guard = f.open(owner, Some(token))

      def suppressed(
        binding: InvocationBinding,
        capture: AuthenticatedActionContext[String] => Future[Either[BrowserFailure, BrowserReplacementInvocation]]
      ): BrowserReplacementInvocation = {
        val checks   = new AtomicInteger()
        val captured = Promise[BrowserReplacementInvocation]()
        val action = new Actions[Future, Page, String].authenticated(
          right(ActionName.parse("test.capture-invocation")),
          InputSchema.empty,
          ActionPolicy[Future, Unit, String]((_, _) =>
            Future.successful(
              if (checks.incrementAndGet() == 1) AccessDecision.Allowed
              else AccessDecision.Denied(AccessDenied.Forbidden)
            )
          )
        ) { (_, context) =>
          for {
            invocation <- capture(context)
            same       <- f.browser.currentInvocation(context)
          } yield {
            val value = right(invocation)
            value.belongsTo(context) shouldBe true
            value.sameInvocation(right(same)) shouldBe true
            captured.success(value)
            UiOutcome.noUpdate[Page]
          }
        }
        await(ActionDispatcher.authenticated(action, Vector.empty, binding, f.browser.authority)) shouldBe
          InvocationResult.OutputSuppressed(AccessDenied.Forbidden)
        await(captured.future)
      }

      val plainBinding = f.binding(owner)
      val plain        = suppressed(plainBinding, f.browser.currentInvocation)
      plainBinding.replacementAttempted.get() shouldBe false
      await(guard.authorize(Page(protectedPage = true)))

      // Copying public identifiers does not copy the private invocation identity.
      val replacementBinding = new InvocationBinding(
        plainBinding.invocationId,
        plainBinding.connectionId,
        expectedAuthority = Some(f.browser.authority)
      )
      val replacement = suppressed(replacementBinding, f.browser.replacementInvocation)
      replacementBinding.replacementAttempted.get() shouldBe true
      plain.sameInvocation(replacement) shouldBe false
      await(guard.close())
  }

  it should "complete through the real dispatcher and bootstrap without loading the old application" in withFixture {
    f =>
      val anonymousOwner = f.connection()
      val anonymous      = f.open(anonymousOwner)
      val signedIn       = f.prepare(anonymousOwner)
      val predecessorToken = f.delivered(signedIn)
      await(anonymous.close())
      val owner            = f.connection()
      val successorSecret  = "r" * 43
      val guard            = f.open(owner, Some(predecessorToken))
      val predecessor =
        right(await(f.provider.capture(bindingSecret, sessionToken(predecessorToken), activate = false))).sessionId.get
      val binding   = f.binding(owner)
      val mutations = new AtomicInteger()
      val action = new Actions[Future, Page, String].authenticated(
        right(ActionName.parse("replace.factor")),
        InputSchema.empty,
        ActionPolicy[Future, Unit, String]((_, _) => Future.successful(AccessDecision.Allowed))
      ) { (_, context) =>
        for {
          started  <- f.browser.beginReplacement(context, "regenerate-recovery")
          captured <- f.browser.replacementInvocation(context)
          prepared <- f.provider.prepareReplacement(right(started), right(captured)) { transaction =>
                        mutations.incrementAndGet()
                        val successor = f.id()
                        val expiry    = f.time.get().plusSeconds(3600)
                        transaction.modify(sessions =>
                          sessions.removed(predecessor) +
                            (successor -> HostPrincipal("alice", "alice", 1L, 1L, expiry))
                        )
                        new HostSessionPrepared(
                          successor,
                          f.id(),
                          expiry,
                          right(BrowserSessionToken.fromString(successorSecret))
                        )
                      }
        } yield f.browser.completeReplacement(right(prepared))
      }
      val handoff = await(ActionDispatcher.authenticated(action, Vector.empty, binding, f.browser.authority)) match {
        case InvocationResult.Completed(UiOutcome.CommitReplacement(value)) => value
        case other                                                          => fail(s"Replacement failed: $other")
      }
      val control = await(guard.replacementCompletion.get(handoff, binding))
      control.completionId shouldBe handoff.completionId
      await(f.browser.currentPrincipal(f.request(Some(predecessorToken)))).isLeft shouldBe true

      val loads = new AtomicInteger()
      val service = spoonbillService(f.configured.copy(stateLoader = (_, _) => {
        loads.incrementAndGet(); Future.successful(Page())
      })).service
      def responseText(response: HttpResponse[Future]): String =
        await(response.body.fold(Bytes.empty)(_ ++ _).map(_.asUtf8String))
      val page = await(service.http(f.request(Some(predecessorToken))))
      responseText(page) should include("replacement-bootstrap.js")
      loads.get() shouldBe 0
      val recover = f
        .request(
          Some(predecessorToken),
          method = Request.Method.Post,
          headers = Seq("Origin" -> origin, "Content-Type" -> "text/plain")
        )
        .copy(pq = PathAndQuery.fromString("/auth/recover"))
      val delivered = await(service.http(recover))
      delivered.status.code shouldBe 204
      val successorToken = delivered.header("Set-Cookie").get
        .stripPrefix(f.configuration.policy.sessionCookieName.value + "=").takeWhile(_ != ';')
      successorToken should fullyMatch regex "[A-Za-z0-9_-]{43}"
      successorToken should not be successorSecret
      // Exhaust delivery while retaining the already accepted cookie. Bootstrap
      // must still reach activation without requiring another delivery allowance.
      (1 until BrowserPersistenceLimits().maxDeliveries).foreach { _ =>
        await(f.provider.deliver(handoff.completionId, bindingSecret)).nonEmpty shouldBe true
      }
      await(f.provider.deliver(handoff.completionId, bindingSecret)) shouldBe None
      responseText(await(service.http(f.request(Some(successorToken))))) should include("replacement-bootstrap.js")
      loads.get() shouldBe 0
      val recovered = await(service.http(recover.copy(renderedCookie = f.request(Some(successorToken)).renderedCookie)))
      recovered.status.code shouldBe 204
      recovered.header("Set-Cookie") shouldBe None
      val activated = await(
        service.ws(
          WebSocketRequest(f.request(Some(successorToken)).copy(pq = PathAndQuery.fromString("/auth/activate")), Nil)
        )
      )
      await(activated.output.fold(Bytes.empty)(_ ++ _).map(_.asUtf8String)) shouldBe "activated"
      await(activated.release())
      loads.get() shouldBe 0
      val restored = await(service.http(f.request(Some(successorToken))))
      restored.status.code shouldBe 200
      loads.get() shouldBe 1
      mutations.get() shouldBe 1
      right(await(f.provider.inspectHost)).size shouldBe 1
      await(guard.close())
  }
}
