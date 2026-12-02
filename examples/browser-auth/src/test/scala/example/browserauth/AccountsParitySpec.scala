package example.browserauth

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.postgresql.ds.PGSimpleDataSource
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.Qsid
import spoonbill.auth.*
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.core.sensitive.{Audience, Purpose}
import spoonbill.data.Bytes
import spoonbill.effect.Stream
import spoonbill.security.CredentialVault
import spoonbill.security.transaction.{OperationError, TransactionFailure}
import spoonbill.server.{spoonbillService, BrowserBindingSecret, BrowserSessionToken, SessionAccessDenied}
import spoonbill.state.javaSerialization.*
import spoonbill.web.{PathAndQuery, Request}

/** The same public host and coordinator laws run against each real adapter. */
class AccountsParitySpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext           = ExecutionContext.global
  private val origin                       = "http://localhost:8080"
  private val bindingText                  = "b" * 43
  private val binding                      = BrowserBindingSecret.fromString(bindingText).toOption.get
  private def await[A](work: Future[A]): A = Await.result(work, 15.seconds)
  private def accepted[E, A](result: Either[E, A]): A =
    result.fold(error => fail(s"Unexpected rejection: $error"), identity)

  private def fixture(adapter: String)(test: Fixture => Unit): Unit = {
    val clock = new AtomicReference(Instant.parse("2026-11-28T00:00:00Z"))
    def run(accounts: Accounts[Future]): Unit =
      try {
        await(accounts.initialize())
        test(new Fixture(accounts, clock))
      } finally await(accounts.close())
    if (adapter == "memory") run(new MemoryAccounts[Future](clock = () => clock.get()))
    else {
      val url = sys.env.getOrElse("SPOONBILL_JDBC_TEST_URL", cancel("Run through scripts/with-test-postgres.sh"))
      require(
        url.startsWith("jdbc:postgresql://127.0.0.1:") || url.startsWith("jdbc:postgresql://localhost:"),
        "Owned loopback PostgreSQL is required"
      )
      val schema = "accounts_parity_" + UUID.randomUUID().toString.replace("-", "")
      val source = new PGSimpleDataSource()
      source.setURL(url)
      sys.env.get("SPOONBILL_JDBC_TEST_USER").foreach(source.setUser)
      sys.env.get("SPOONBILL_JDBC_TEST_PASSWORD").foreach(source.setPassword)
      source.setCurrentSchema(schema)
      source.setOptions("-c statement_timeout=15000 -c lock_timeout=12000 -c idle_in_transaction_session_timeout=10000")
      source.setConnectTimeout(5)
      source.setSocketTimeout(20)
      def execute(sql: String): Unit = Using.resource(source.getConnection) { connection =>
        Using.resource(connection.createStatement())(_.executeUpdate(sql))
        ()
      }
      execute(s"CREATE SCHEMA $schema")
      try
        run(
          new JdbcAccounts(
            source,
            ExecutionContext.global,
            origin,
            CredentialVault.aesGcm(MessageDigest.getInstance("SHA-256").digest("parity-test-key".getBytes(UTF_8))),
            clock = () => clock.get()
          )
        )
      finally execute(s"DROP SCHEMA $schema CASCADE")
    }
  }

  private final case class Session(view: BrowserView[Principal], token: BrowserSessionToken)
  private final class Fixture(val accounts: Accounts[Future], val clock: AtomicReference[Instant]) {
    val provider             = accounts.browser.persistence
    val replacement          = provider.replacement.getOrElse(fail("Missing session replacement support"))
    private lazy val service = spoonbillService(new Application[Future](accounts).config)

    private def cookie(completion: UUID): BrowserSessionToken = await {
      Stream(Bytes.wrap(completion.toString.getBytes(UTF_8)))
        .mat[Future]()
        .flatMap { body =>
          service.http(
            Request(
              Request.Method.Post,
              PathAndQuery.Root / "auth" / "complete",
              Seq("Origin" -> origin, "Sec-Fetch-Site" -> "same-origin", "Content-Type" -> "text/plain"),
              Some(36L),
              body,
              Some(s"spoonbill_binding=$bindingText")
            )
          )
        }
        .flatMap { response =>
          response.status.code shouldBe 204
          val token = response.headers.collectFirst {
            case ("Set-Cookie", value) if value.startsWith("spoonbill_session=") =>
              value.drop("spoonbill_session=".length).takeWhile(_ != ';')
          }.flatMap(BrowserSessionToken.fromString(_).toOption).getOrElse(fail("Missing delivered cookie"))
          response.body.cancel().map(_ => token)
        }
    }
    private def activate(completion: UUID, qsid: Qsid): Session = {
      val token    = cookie(completion)
      val identity = accepted(await(provider.capture(binding, Some(token), activate = true)))
      Session(
        accepted(await(provider.claim(identity, qsid, ConnectionId.fromUuid(UUID.randomUUID()), existingOnly = true))),
        token
      )
    }
    def login(
      username: String = "alice",
      factor: String = "123456",
      expectsFactor: Option[Boolean] = None
    ): Session = {
      val identity = accepted(await(provider.capture(binding, None, activate = false)))
      val qsid     = Qsid.of("accounts-parity", UUID.randomUUID().toString)
      val view = accepted(
        await(provider.claim(identity, qsid, ConnectionId.fromUuid(UUID.randomUUID()), existingOnly = false))
      )
      val ceremony       = accepted(await(provider.begin(view, "sign-in")))
      val passwordResult = await(accounts.signIn(ceremony, username, "password"))
      passwordResult.isInstanceOf[SignIn.Challenge] shouldBe expectsFactor.getOrElse(username == "bob")
      val signedIn = passwordResult match {
        case _: SignIn.Challenge =>
          val challenged = accepted(await(provider.resume(view, ceremony.id, "sign-in")))
          await(accounts.factor(challenged, factor))
        case value => value
      }
      signedIn match {
        case SignIn.Completed(receipt) => activate(receipt.completionId, qsid)
        case other                     => fail(s"Login failed: $other")
      }
    }
    def replace(previous: Session, change: SecurityChange = SecurityChange.RegenerateRecovery): Session = {
      val ceremony = accepted(await(replacement.beginReplacement(previous.view, change.purpose)))
      await(accounts.replace(ceremony, MemoryReplacementTestAccess.invocation(previous.view), "password")) match {
        case SessionReplacement.Completed(receipt) => activate(receipt.completionId, previous.view.qsid)
        case other                                 => fail(s"Replacement failed: $other")
      }
    }
    def logout(session: Session): Unit = accepted(await(provider.logout(binding, Some(session.token))))
    def consume(view: BrowserView[Principal]) =
      accounts.consumeRecovery(view, MemoryReplacementTestAccess.invocation(view))
    def guard(session: Session) = await(MemoryReplacementTestAccess.guard(accounts.browser, session.token))
  }

  Vector("memory", "JDBC").foreach { adapter =>
    s"The $adapter account adapter" should "deny recovery disclosure to an ordinary session through its installed coordinator guard" in fixture(
      adapter
    ) { f =>
      val ordinary = f.login()
      val guard    = f.guard(ordinary)
      try {
        await(guard.authorize(Page()))
        val sensitive = guard.sensitive.getOrElse(fail("Missing host sensitive policy"))
        val denied    = intercept[Exception](await(sensitive.authorize(RecoveryResults.purpose, Page())))
        assert(denied.isInstanceOf[SessionAccessDenied] || denied.isInstanceOf[IllegalStateException])
      } finally await(guard.close())
    }

    it should "authorize the successor's recovery audience through the coordinator without consuming its result" in fixture(
      adapter
    ) { f =>
      val successor = f.replace(f.login())
      val guard     = f.guard(successor)
      try {
        val sensitive = guard.sensitive.getOrElse(fail("Missing host sensitive policy"))
        await(sensitive.authorize(RecoveryResults.purpose, Page())) shouldBe
          Audience.fromUuid(successor.view.identity.sessionId.get)
        intercept[Exception](await(sensitive.authorize(Purpose.parse("other-purpose").toOption.get, Page())))
        accepted(await(f.consume(successor.view))).nonEmpty shouldBe true
        f.logout(successor)
        intercept[SessionAccessDenied](await(sensitive.authorize(RecoveryResults.purpose, Page())))
      } finally await(guard.close())
    }

    it should "consume an activated successor result once and reject foreign invocation views" in fixture(adapter) {
      f =>
        val predecessor = f.login()
        val successor   = f.replace(predecessor)
        await(f.consume(predecessor.view)).isLeft shouldBe true
        await(
          f.accounts.consumeRecovery(successor.view, MemoryReplacementTestAccess.invocation(predecessor.view))
        ) shouldBe
          Left(TransactionFailure.Rejected(OperationError.ForeignPermit))
        val invocation = MemoryReplacementTestAccess.invocation(successor.view)
        val request    = f.accounts.consumeRecovery(successor.view, invocation)
        val consumed   = accepted(await(request)).get
        consumed.claim(MemoryReplacementTestAccess.invocation(successor.view), f.clock.get()) shouldBe None
        consumed.claim(invocation, f.clock.get()).nonEmpty shouldBe true
        accepted(await(request)).get.claim(invocation, f.clock.get()) shouldBe None
        accepted(await(f.consume(successor.view))) shouldBe None
    }

    it should "keep an already bound replacement unresolved without changing account authority" in fixture(adapter) {
      f =>
        val session = f.login()
        val ceremony =
          accepted(await(f.replacement.beginReplacement(session.view, SecurityChange.RegenerateRecovery.purpose)))
        val invocation = MemoryReplacementTestAccess.invocation(session.view)
        await(f.accounts.replace(ceremony, invocation, "wrong-password")) shouldBe a[SessionReplacement.Rejected]
        // Resume the bound challenge: the old unbound memory capability is stale.
        val bound = accepted(await(f.replacement.resumeReplacement(session.view, ceremony.id, ceremony.purpose)))
        await(f.accounts.replace(bound, invocation, "password")) shouldBe SessionReplacement.Unresolved(ceremony.id)
        accepted(await(f.provider.authorize(session.view))).authorityStamp shouldBe session.view.identity.authorityStamp
        accepted(await(f.accounts.increment(session.view))) shouldBe 1
    }

    SecurityChange.values.foreach { change =>
      it should s"apply $change atomically, advance one version and fence predecessor mutations" in fixture(adapter) {
        f =>
          val username = if (change == SecurityChange.EnableFactor) "alice" else "bob"
          val previous = f.login(username)
          accepted(await(f.accounts.increment(previous.view))) shouldBe 1
          val successor    = f.replace(previous, change)
          val oldAuthority = previous.view.principal.get
          val newAuthority = successor.view.principal.get
          newAuthority.securityVersion shouldBe oldAuthority.securityVersion + 1L
          newAuthority.policyVersion shouldBe newAuthority.securityVersion
          await(f.accounts.increment(previous.view)).isLeft shouldBe true
          accepted(await(f.accounts.increment(successor.view))) shouldBe 2
          await(f.accounts.currentCount(newAuthority.value)) shouldBe 2
          accepted(await(f.consume(successor.view))).nonEmpty shouldBe (change != SecurityChange.DisableFactor)
          f.logout(successor)
          await(f.accounts.increment(successor.view)).isLeft shouldBe true
          val factor = if (change == SecurityChange.ReplaceFactor) "654321" else "123456"
          f.login(username, factor, Some(change != SecurityChange.DisableFactor))
            .view
            .principal
            .get
            .securityVersion shouldBe
            newAuthority.securityVersion
      }
    }

    Vector(
      "bob"   -> SecurityChange.EnableFactor,
      "alice" -> SecurityChange.ReplaceFactor,
      "alice" -> SecurityChange.DisableFactor
    ).foreach { case (username, change) =>
      it should s"reject invalid $change for $username before writes and retain the original session" in fixture(
        adapter
      ) { f =>
        val previous = f.login(username)
        val ceremony = accepted(await(f.replacement.beginReplacement(previous.view, change.purpose)))
        await(f.accounts.replace(ceremony, MemoryReplacementTestAccess.invocation(previous.view), "password")) shouldBe
          a[SessionReplacement.Rejected]
        val authority = accepted(await(f.provider.authorize(previous.view)))
        authority.authorityStamp shouldBe previous.view.identity.authorityStamp
        accepted(await(f.accounts.increment(previous.view))) shouldBe 1
      }
    }
  }
}
