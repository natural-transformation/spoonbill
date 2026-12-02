package spoonbill.security.jdbc

import java.security.SecureRandom
import java.sql.Connection
import java.time.Instant
import java.util.UUID
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.Using
import spoonbill.action.InvocationBinding
import spoonbill.auth.*
import spoonbill.core.auth.{BrowserOwnership, BrowserPersistenceLimits, HostPrincipal}
import spoonbill.core.security.Identifiers.InvocationId
import spoonbill.effect.Effect
import spoonbill.performance.PerformanceProbe
import spoonbill.security.CredentialVault

/** Inject this same suite into both revisions' securityJdbc tests; see README.md. */
final class ReplacementSqlCountSpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext = ExecutionContext.global
  private given Effect[Future] = Effect.futureEffect

  private def await[A](fa: Future[A]): A = Await.result(fa, 20.seconds)
  private def accepted[E, A](result: Either[E, A]): A =
    result.fold(error => fail(s"Unexpected refusal: $error"), identity)

  private def host(db: JdbcBrowserLockOrderFixture): JdbcHostSessions[String] = new JdbcHostSessions[String] {
    def resolve(connection: Connection, sessionId: UUID, now: Instant): Option[HostPrincipal[String]] =
      Using.resource(connection.prepareStatement(
        "SELECT subject,version,expires_at,enabled FROM spoonbill_auth_test_host WHERE realm=? AND id=? FOR UPDATE"
      )) { query =>
        query.setString(1, db.realm)
        query.setObject(2, sessionId)
        Using.resource(query.executeQuery()) { rows =>
          Option.when(rows.next() && rows.getBoolean(4) && now.isBefore(rows.getTimestamp(3).toInstant)) {
            val subject = rows.getString(1)
            val version = rows.getLong(2)
            HostPrincipal(subject, subject, version, version, rows.getTimestamp(3).toInstant)
          }
        }
      }

    def acknowledge(connection: Connection, completionId: UUID, sessionId: UUID, now: Instant): Unit = ()
  }

  "JDBC replacement recovery" should "report executed SQL and transactions for every request shape" in {
    import JdbcBrowserLockOrderFixture.binding
    require(sys.env.contains("SPOONBILL_JDBC_TEST_URL"), "Run with scripts/with-test-postgres.sh")
    Using.resource(new JdbcBrowserLockOrderFixture) { db =>
      val probe = new PerformanceProbe(JdbcLockTrace.dataSource(db.rawConnection()))
      val key = new Array[Byte](32)
      new SecureRandom().nextBytes(key)
      val provider = new JdbcBrowserPersistence[Future, String](
        probe.dataSource, summon[ExecutionContext], db.realm, "session", () => db.clock.get(),
        host(db), CredentialVault.aesGcm(key), BrowserOwnership.ExclusiveScope,
        BrowserPersistenceLimits(maxDeliveries = 2)
      )
      try {
        val (view, predecessor, _) = db.signIn(provider)
        val ceremony = accepted(await(provider.beginReplacement(view, "rotate")))
        val invocation = new InvocationBinding(InvocationId.fromUuid(UUID.randomUUID()), view.connectionId)
        val call = BrowserReplacementInvocation.capture(view, invocation)
        val successorId = UUID.randomUUID()
        val handoff = accepted(await(provider.prepareReplacement(ceremony, call) { tx =>
          val disableHost = "UPDATE spoonbill_auth_test_host SET enabled=FALSE WHERE realm=? AND id=?"
          Using.resource(tx.connection.prepareStatement(disableHost)) { q =>
            q.setString(1, db.realm)
            q.setObject(2, view.identity.sessionId.get)
            q.executeUpdate() shouldBe 1
          }
          val completion = UUID.randomUUID()
          val expiry = db.clock.get().plusSeconds(600)
          db.insertHostSession(tx.connection, successorId, completion, expiry)
          new HostSessionPrepared(successorId, completion, expiry, db.randomToken)
        }))
        val successor = await(provider.deliver(handoff.completionId, binding)).get

        for (active <- Seq(false, true)) {
          if (active) {
            val identity = accepted(await(provider.capture(binding, Some(successor), activate = true)))
            identity.sessionId shouldBe Some(successorId)
          }
          for {
            (cookie, token) <- Seq("predecessor" -> predecessor, "successor" -> successor)
            (lookup, id) <- Seq("supplied" -> Some(ceremony.id), "omitted" -> None)
            operation <- Seq("probe", "recover")
          } {
            val request = new BrowserReplacementRequest(binding, Some(token), id)
            val state = if (active) "active" else "pending"
            val label = s"$operation $state $cookie $lookup"
            withClue(label) {
              val (_, metrics) = probe.measure {
                if (operation == "probe") await(provider.replacementPending(request)) shouldBe Right(!active)
                else {
                  val result = await(provider.recoverReplacement(request))
                  if (cookie == "successor") result shouldBe Right(BrowserReplacementRecovery.ActivateExistingCookie)
                  else if (active && id.isEmpty) result shouldBe Left(BrowserFailure.Missing)
                  else if (active) result shouldBe Right(BrowserReplacementRecovery.CommittedUnavailable)
                  else accepted(result) match {
                    case BrowserReplacementRecovery.Deliver(delivery) =>
                      delivery.completionId shouldBe handoff.completionId
                    case other => fail(s"Expected the committed replacement delivery, got $other")
                  }
                }
              }
              val counts = metrics.counts
              val transactions = counts.committed + counts.rollbacks
              transactions shouldBe 1L
              counts.sqlExecutions should be > 0L
              info(s"REPLACEMENT_SQL $label ${counts.sqlExecutions} $transactions")
            }
          }
          // A budget of two leaves one delivery after setup. Recovering a permit and probing must preserve it.
          if (!active) {
            await(provider.deliver(handoff.completionId, binding)).isDefined shouldBe true
            await(provider.deliver(handoff.completionId, binding)) shouldBe None
          }
        }
      } finally await(provider.close())
    }
  }
}
