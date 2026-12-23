package spoonbill.server.internal.services

import avocet.dsl.*
import avocet.dsl.html.*
import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import spoonbill.{Qsid, Router}
import spoonbill.core.auth.BrowserPolicy
import spoonbill.core.security.{DeviceId, SessionId}
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.data.Bytes
import spoonbill.effect.{Effect, Stream}
import spoonbill.server.*
import spoonbill.state.IdGenerator
import spoonbill.state.javaSerialization.*
import spoonbill.web.{PathAndQuery, Request}

final class PagePolicyRouteSpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext = ExecutionContext.global
  private given Effect[Future]   = Effect.futureEffect

  private val access = new SessionAccessControl[Future, Int] {
    def authorizeHttp(request: Request.Head, state: Int): Future[Unit] = Future.unit
    def open(qsid: Qsid, request: Request.Head, connection: ConnectionId): Future[SessionGuard[Future, Int]] =
      fail("Unexpected WebSocket attach")
  }

  private type Policy = ScriptNonce => ContentSecurityPolicy

  private final class Fixture(policy: Option[Policy] = None, recovering: Boolean = false, guarded: Boolean = true) {
    val builds, deviceIds = new AtomicInteger
    private val probes, sessionIds, loads = new AtomicInteger
    private val storage = new GuardedPageFixture.Memory()

    def checkFreshRequests(recoveryProbes: Int, sessions: Int): Unit = {
      probes.get() shouldBe recoveryProbes
      deviceIds.get() shouldBe sessions
      sessionIds.get() shouldBe sessions
      loads.get() shouldBe sessions
      storage.created.values.sum shouldBe sessions
    }

    private val generator = new IdGenerator[Future] {
      def generateDeviceId()(implicit F: Effect[Future]): Future[DeviceId] =
        Future.successful(DeviceId.fromString("device" + deviceIds.incrementAndGet()).get)
      def generateSessionId()(implicit F: Effect[Future]): Future[SessionId] =
        Future.successful(SessionId.fromString("session" + sessionIds.incrementAndGet()).get)
    }
    private val completion = AuthenticationCompletionConfig[Future](
      policy = BrowserPolicy
        .parse("app_binding", "app_session", Set("https://app.example"), true, 600, None)
        .toOption.get,
      deliver = (_, _) => Future.successful(None),
      logout = (_, _) => Future.unit,
      replacement = Some(
        AuthenticationReplacementConfig[Future](
          _ => { probes.incrementAndGet(); Future.successful(recovering) },
          _ => Future.successful(AuthenticationReplacementRecovery.Unavailable),
          (_, _) => Future.successful(false)
        )
      )
    )
    private val service = spoonbill.server.buildSpoonbillService(
      SpoonbillServiceConfig[Future, Int, Unit](
        stateLoader = (_, _) => { loads.incrementAndGet(); Future.successful(0) },
        sessionMode =
          if (guarded) SessionMode.CustomGuard(access, Some(completion))
          else SessionMode.Legacy(),
        idGenerator = generator,
        router = Router[Future, Int](
          fromState = PartialFunction.empty,
          toState = { case path if path.mkString == "/other" => state => Future.successful(state) }
        ),
        http = { case request if request.pq.mkString == "/app" => HttpResponse.ok[Future]("application") },
        document = _ =>
          Html(
            head(script("window.__appInline = true;"), script(src := "/static/app.js")),
            body(div("page"))
          ),
        contentSecurityPolicy = policy.map { build => nonce =>
          builds.incrementAndGet()
          build(nonce)
        }
      ), None, suppliedStorage = Some(storage)
    )

    def get(path: String = "/", cookie: Option[String] = None): Future[HttpResponse[Future]] =
      service.http(Request(Request.Method.Get, PathAndQuery.fromString(path), Nil, None, Stream.empty, cookie))
  }

  private def await[A](result: Future[A]): A = Await.result(result, 5.seconds)
  private def text(response: HttpResponse[Future]): String =
    await(response.body.fold(Bytes.empty)(_ ++ _).map(_.asUtf8String))

  // Captured after the bootstrap encoding fix, before introducing the policy option.
  // Stable IDs let us compare the whole response except for the random binding.
  private def stableHeaders(response: HttpResponse[Future]) =
    response.headers.map { case (name, value) =>
      name -> value.replaceFirst("^app_binding=[A-Za-z0-9_-]{43};", "app_binding=<binding>;")
    }

  private val cookies = Seq(
    "Set-Cookie" -> "app_binding=<binding>; Path=/; HttpOnly; SameSite=Lax; Max-Age=600; Secure",
    "Set-Cookie" -> "app_session=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0; Secure"
  )
  private val renderedHeaders = Seq(
    "Content-Type"  -> "text/html; charset=utf-8",
    "Cache-Control" -> "no-store",
    "Set-Cookie"    -> "deviceId=device1; Path=/; Max-Age=315360000; SameSite=Lax; HttpOnly"
  ) ++ cookies
  private val recoveryHeaders = Seq(
    "Cache-Control" -> "no-store",
    "Pragma"        -> "no-cache",
    "Content-Type"  -> "text/html; charset=utf-8"
  ) ++ cookies

  private def renderedPage(attr: String): String =
    "<!DOCTYPE html>\n" +
      s"""<html><head><script$attr>window['kfg']={sid:'session1',r:'/',clw:'&lt;div style=&quot;""" +
      "position:fixed;top:0;left:0;right:0;background-color:lightyellow;border-bottom:1px solid black;" +
      "padding:10px;&quot;&gt;Connection lost. Waiting to resume.&lt;/div&gt;'," +
      "heartbeat:{interval:5000,limit:2},auth:true,replacement:true,lpw:15000}</script>" +
      s"""<script$attr src="/static/spoonbill-client.min.js" defer=""></script>""" +
      """<script>window.__appInline = true;</script><script src="/static/app.js"></script>""" +
      "</head><body><div>page</div></body></html>"

  private def recoveryPage(attr: String): String =
    """<!doctype html><html><head><meta charset="utf-8"><title>Restoring session</title></head>""" +
      """<body><p id="spoonbill-recovery-status">Restoring your secure session…</p>""" +
      """<form method="post" action="/auth/logout"><button>Sign in again</button></form>""" +
      s"""<script$attr src="/auth/replacement-bootstrap.js" defer></script></body></html>"""

  private val enforced = "Content-Security-Policy"
  private val reported = "Content-Security-Policy-Report-Only"
  private def example(source: String) = s"script-src 'self' $source; object-src 'none'; base-uri 'self'"
  private def strict(source: String) = s"script-src $source 'strict-dynamic'"
  private val enforce: Policy = nonce => ContentSecurityPolicy.enforced(example(nonce.source))
  private val monitor: Policy = nonce => ContentSecurityPolicy.reportOnly(strict(nonce.source))
  private val both: Policy = nonce => ContentSecurityPolicy.both(example(nonce.source), strict(nonce.source))

  private def nonceOf(response: HttpResponse[Future]): String = {
    response.status.code shouldBe 200
    val policy = response.header(enforced).orElse(response.header(reported)).getOrElse(fail("Missing policy"))
    "'nonce-([A-Za-z0-9+/]{24})'".r.findFirstMatchIn(policy).getOrElse(fail("Missing nonce")).group(1)
  }

  "The page route" should "preserve both HTML responses with the option off" in {
    val rendered = await(new Fixture().get())
    rendered.status.code shouldBe 200
    stableHeaders(rendered) shouldBe renderedHeaders
    text(rendered) shouldBe renderedPage("")
    val recovery = await(new Fixture(recovering = true).get())
    recovery.status.code shouldBe 200
    stableHeaders(recovery) shouldBe recoveryHeaders
    text(recovery) shouldBe recoveryPage("")
  }

  it should "build the requested headers once and give only the two framework scripts the nonce" in {
    for {
      path <- Seq("/", "/other")
      (build, names) <- Seq(enforce -> Seq(enforced), monitor -> Seq(reported), both -> Seq(enforced, reported))
    } withClue(s"$path $names") {
      val fixture  = new Fixture(Some(build))
      val response = await(fixture.get(path))
      val nonce    = nonceOf(response)
      val source   = s"'nonce-$nonce'"
      fixture.builds.get() shouldBe 1
      stableHeaders(response) shouldBe renderedHeaders ++ names.map { name =>
        name -> (if (name == enforced) example(source) else strict(source))
      }
      text(response) shouldBe renderedPage(s""" nonce="$nonce"""")
    }
  }

  it should "give the single recovery script a fresh nonce each time without starting a session" in {
    val fixture = new Fixture(Some(both), recovering = true)
    val nonces = List.fill(2) {
      val response = await(fixture.get())
      val nonce    = nonceOf(response)
      val source   = s"'nonce-$nonce'"
      stableHeaders(response) shouldBe recoveryHeaders ++ Seq(enforced -> example(source), reported -> strict(source))
      text(response) shouldBe recoveryPage(s""" nonce="$nonce"""")
      nonce
    }
    nonces.distinct should have size 2
    fixture.builds.get() shouldBe 2
    fixture.checkFreshRequests(recoveryProbes = 2, sessions = 0)
  }

  it should "scope the nonce to one response across repeat visits and concurrent independent requests" in {
    val fixture = new Fixture(Some(enforce), guarded = false)
    val repeat  = List.fill(2)(await(fixture.get(cookie = Some("deviceId=shared"))))
    // The Future effect runs immediate continuations inline. Dispatch the requests on the executor.
    val others = await(Future.sequence(List.fill(20)(Future(fixture.get()).flatten)))
    val nonces = (repeat ++ others).map { response =>
      val nonce = nonceOf(response)
      response.header(enforced) shouldBe Some(example(s"'nonce-$nonce'"))
      response.header("Cache-Control") shouldBe Some("no-store, no-cache, must-revalidate")
      val html = text(response)
      html should include(s"""<script nonce="$nonce">window['kfg']""")
      html should include(s"""<script nonce="$nonce" src="/static/spoonbill-client.min.js"""")
      nonce
    }
    nonces.distinct should have size 22
    fixture.builds.get() shouldBe 22
    fixture.deviceIds.get() shouldBe 20
  }

  it should "skip policy construction on assets, bridge requests, application HTTP routes and missing pages" in {
    val fixture = new Fixture(Some(both), guarded = false)
    for ((path, status) <- Seq(
      "/static/spoonbill-client.min.js" -> 200,
      "/bridge/long-polling/session/subscribe" -> 200,
      "/app" -> 200,
      "/missing" -> 404
    )) withClue(path) {
      val response = await(fixture.get(path, Some("deviceId=device")))
      response.status.code shouldBe status
      response.header(enforced) shouldBe None
      response.header(reported) shouldBe None
    }
    fixture.builds.get() shouldBe 0
    val recovery = new Fixture(Some(both), recovering = true)
    await(recovery.get("/auth/replacement-bootstrap.js")).status.code shouldBe 200
    recovery.builds.get() shouldBe 0
  }

  it should "fail before probing recovery, generating IDs, loading state or writing storage" in {
    val failures: Seq[Policy] = Seq(
      _ => throw new IllegalStateException("builder failed"),
      _ => ContentSecurityPolicy.enforced(null),
      _ => ContentSecurityPolicy.reportOnly("   "),
      _ => ContentSecurityPolicy.both("script-src 'self'", "bad\r\nvalue")
    )
    failures.foreach { build =>
      val fixture = new Fixture(Some(build))
      Await.ready(fixture.get(), 5.seconds).value.get.isFailure shouldBe true
      fixture.builds.get() shouldBe 1
      fixture.checkFreshRequests(recoveryProbes = 0, sessions = 0)
    }
    val control = new Fixture(Some(enforce))
    await(control.get()).status.code shouldBe 200
    control.checkFreshRequests(recoveryProbes = 1, sessions = 1)
  }
}
