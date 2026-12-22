package example.browserauth

import java.io.PrintWriter
import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.security.MessageDigest
import java.sql.{Connection, PreparedStatement, SQLException, SQLFeatureNotSupportedException}
import java.time.Instant
import java.util.{Properties, UUID}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import java.util.logging.Logger
import javax.sql.DataSource
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*
import scala.util.{Failure, Using}
import spoonbill.Qsid
import spoonbill.auth.*
import spoonbill.data.Bytes
import spoonbill.effect.Stream
import spoonbill.core.security.Identifiers.ConnectionId
import spoonbill.security.CredentialVault
import spoonbill.security.transaction.{OperationError, OperationProtocolException, TransactionFailure}
import spoonbill.server.{BrowserBindingSecret, BrowserSessionToken, spoonbillService}
import spoonbill.state.javaSerialization.*
import spoonbill.web.{PathAndQuery, Request}

/**
 * Synthetic host integration, including a real committed DELETE whose commit
 * acknowledgement is lost. The proxy changes only the test observer outcome.
 */
class JdbcAccountsSpec extends AnyFlatSpec with Matchers {
  private given ExecutionContext            = ExecutionContext.global
  private val bindingText                   = "b" * 43
  private val binding                       = BrowserBindingSecret.fromString(bindingText).toOption.get
  private def await[A](operation: String)(value: Future[A]): A = {
    try Await.ready(value, 15.seconds)
    catch { case error: java.util.concurrent.TimeoutException => fail(s"Timed out waiting to $operation", error) }
    value.value.get.get
  }
  private def accepted[E, A](value: Either[E, A]): A =
    value.fold(error => fail(s"Unexpected host rejection: $error"), identity)
  private def withFixture[A](body: Fixture => A): A = Using.resource(new Fixture) { db =>
    await("initialize JDBC fixture")(db.initialized)
    body(db)
  }

  private class Fixture extends AutoCloseable {
    private val url = sys.env.getOrElse("SPOONBILL_JDBC_TEST_URL", cancel("Run through scripts/with-test-postgres.sh"))
    require(
      url.startsWith("jdbc:postgresql://127.0.0.1:") || url.startsWith("jdbc:postgresql://localhost:"),
      "Owned loopback PostgreSQL is required"
    )
    private val schema          = "replacement_example_" + UUID.randomUUID().toString.replace("-", "")
    val clock                   = new AtomicReference(Instant.parse("2026-10-16T12:00:00Z"))
    val loseConsumptionCommit   = new AtomicBoolean()
    val rejectNextAudit         = new AtomicBoolean()
    val consumptionQueryStarted = new CountDownLatch(1)
    // sbt can reload this test classloader after DriverManager discovery.
    private val driver = new org.postgresql.Driver()
    private def raw(): Connection = {
      val properties = new Properties()
      sys.env.get("SPOONBILL_JDBC_TEST_USER").foreach(properties.setProperty("user", _))
      sys.env.get("SPOONBILL_JDBC_TEST_PASSWORD").foreach(properties.setProperty("password", _))
      properties.setProperty("currentSchema", schema)
      properties.setProperty(
        "options",
        "-c statement_timeout=15000 -c lock_timeout=12000 -c idle_in_transaction_session_timeout=10000"
      )
      properties.setProperty("connectTimeout", "5")
      properties.setProperty("socketTimeout", "20")
      Option(driver.connect(url, properties)).getOrElse(throw new SQLException("Unsupported synthetic PostgreSQL URL"))
    }
    Using.resource(raw())(connection =>
      Using.resource(connection.createStatement())(_.executeUpdate(s"CREATE SCHEMA $schema"))
    )
    private val source = new DataSource {
      def getConnection: Connection = {
        val underlying = raw()
        val consumed   = new AtomicBoolean()
        Proxy
          .newProxyInstance(
            classOf[Connection].getClassLoader,
            Array(classOf[Connection]),
            new InvocationHandler {
              def invoke(proxy: Object, method: Method, arguments: Array[Object]): Object = {
                val args = Option(arguments).getOrElse(Array.empty[Object])
                val consumptionStatement = method.getName == "prepareStatement" && args.headOption.exists {
                  case sql: String => sql.startsWith("DELETE FROM example_recovery_result WHERE completion=")
                  case _           => false
                }
                val auditStatement = method.getName == "prepareStatement" && args.headOption.exists {
                  case sql: String => sql.startsWith("INSERT INTO example_audit(")
                  case _           => false
                }
                if (consumptionStatement) consumed.set(true)
                try {
                  val result = method.invoke(underlying, args*)
                  if (method.getName == "commit" && consumed.get() && loseConsumptionCommit.compareAndSet(true, false))
                    throw new SQLException("Synthetic lost consumption commit acknowledgement")
                  if (!consumptionStatement && !auditStatement) result
                  else
                    Proxy.newProxyInstance(
                      classOf[PreparedStatement].getClassLoader,
                      Array(classOf[PreparedStatement]),
                      new InvocationHandler {
                        def invoke(proxy: Object, method: Method, arguments: Array[Object]): Object = {
                          if (consumptionStatement && method.getName == "executeQuery")
                            consumptionQueryStarted.countDown()
                          if (
                            auditStatement && method.getName == "executeUpdate" && rejectNextAudit
                              .compareAndSet(true, false)
                          )
                            throw new OperationProtocolException(OperationError.HostDenied)
                          try method.invoke(result, Option(arguments).getOrElse(Array.empty[Object])*)
                          catch { case error: InvocationTargetException => throw error.getCause }
                        }
                      }
                    )
                } catch { case error: InvocationTargetException => throw error.getCause }
              }
            }
          )
          .asInstanceOf[Connection]
      }
      def getConnection(user: String, password: String): Connection = throw new SQLFeatureNotSupportedException()
      def getLogWriter: PrintWriter                                 = throw new SQLFeatureNotSupportedException()
      def setLogWriter(writer: PrintWriter): Unit                   = throw new SQLFeatureNotSupportedException()
      def getLoginTimeout: Int                                      = 0
      def setLoginTimeout(seconds: Int): Unit                       = ()
      def getParentLogger: Logger                                   = Logger.getLogger("spoonbill.synthetic.replacement.test")
      def isWrapperFor(kind: Class[?]): Boolean                     = false
      def unwrap[T](kind: Class[T]): T                              = throw new SQLFeatureNotSupportedException()
    }
    val accounts = new JdbcAccounts(
      source,
      ExecutionContext.global,
      "http://localhost:8080",
      CredentialVault.aesGcm(MessageDigest.getInstance("SHA-256").digest("synthetic-test-key".getBytes("UTF-8"))),
      clock = () => clock.get(),
      deliveryLimit = 1
    )
    val initialized          = accounts.initialize()
    private lazy val service = spoonbillService(new Application[Future](accounts).config).service

    def cookie(completion: UUID): BrowserSessionToken = await("deliver completion cookie") {
      Stream(Bytes.wrap(completion.toString.getBytes("UTF-8")))
        .mat[Future]()
        .flatMap { body =>
          service.http(
            Request(
              Request.Method.Post,
              PathAndQuery.Root / "auth" / "complete",
              Seq("Origin" -> "http://localhost:8080", "Content-Type" -> "text/plain"),
              Some(36L),
              body,
              Some(s"spoonbill_binding=$bindingText")
            )
          )
        }
        .flatMap { response =>
          response.status.code shouldBe 204
          val value = response.headers.collectFirst {
            case ("Set-Cookie", value) if value.startsWith("spoonbill_session=") =>
              value.drop("spoonbill_session=".length).takeWhile(_ != ';')
          }.flatMap(BrowserSessionToken.fromString(_).toOption).getOrElse(fail("No delivered cookie"))
          response.body.cancel().map(_ => value)
        }
    }
    def login(username: String = "alice"): BrowserView[Principal] = {
      val provider = accounts.persistence
      val captured = accepted(await("capture anonymous session")(provider.capture(binding, None, activate = false)))
      val qsid     = Qsid.of("jdbc-example-device", UUID.randomUUID().toString)
      val anonymous = accepted(
        await("claim anonymous view")(provider.claim(captured, qsid, ConnectionId.fromUuid(UUID.randomUUID()), existingOnly = false))
      )
      val ceremony = accepted(await("begin sign-in")(provider.begin(anonymous, "sign-in")))
      val receipt = await("sign in")(accounts.signIn(ceremony, username, "password")) match {
        case SignIn.Completed(value) => value
        case _: SignIn.Challenge =>
          val resumed = accepted(await("resume sign-in")(provider.resume(anonymous, ceremony.id, "sign-in")))
          await("verify factor")(accounts.factor(resumed, "123456")) match {
            case SignIn.Completed(value) => value
            case _                       => fail("Synthetic factor did not complete")
          }
        case _ => fail("Synthetic sign-in did not complete")
      }
      val active = accepted(await("activate signed-in session")(provider.capture(binding, Some(cookie(receipt.completionId)), activate = true)))
      accepted(await("claim signed-in view")(provider.claim(active, qsid, ConnectionId.fromUuid(UUID.randomUUID()), existingOnly = true)))
    }
    def replace(
      view: BrowserView[Principal],
      change: SecurityChange = SecurityChange.RegenerateRecovery
    ): (BrowserView[Principal], CommittedReplacement) = {
      val provider = accounts.persistence
      val ceremony = accepted(await("begin account replacement")(provider.beginReplacement(view, change.purpose)))
      val receipt = await("replace account credentials")(accounts.replace(ceremony, MemoryReplacementTestAccess.invocation(view), "password")) match {
        case SessionReplacement.Completed(value) => value
        case _                                   => fail("Synthetic replacement did not complete")
      }
      val token = cookie(receipt.completionId)
      await("check inactive token")(provider.capture(binding, Some(token), activate = false)).isLeft shouldBe true
      val active = accepted(await("activate replacement session")(provider.capture(binding, Some(token), activate = true)))
      accepted(
        await("claim replacement view")(provider.claim(active, view.qsid, ConnectionId.fromUuid(UUID.randomUUID()), existingOnly = true))
      ) -> receipt
    }
    def resultCount: Int = Using.resource(raw()) { connection =>
      Using.resource(connection.createStatement()) { statement =>
        Using.resource(statement.executeQuery("SELECT count(*) FROM example_recovery_result")) { rows =>
          rows.next(); rows.getInt(1)
        }
      }
    }
    def durableSecurityState(subject: UUID): Map[String, Vector[String]] = Using.resource(raw()) { connection =>
      Vector(
        "example_account"         -> "id=?",
        "example_session"         -> "subject=?",
        "example_consumed_proof"  -> "subject=?",
        "example_recovery_code"   -> "subject=?",
        "example_recovery_result" -> "session IN (SELECT id FROM example_session WHERE subject=?)",
        "example_audit"           -> "subject=?"
      ).map { case (table, predicate) =>
        val records = Using.resource(
          connection.prepareStatement(s"SELECT row_to_json(entry)::text FROM $table entry WHERE $predicate")
        ) { query =>
          query.setObject(1, subject)
          Using.resource(query.executeQuery()) { rows =>
            val result = Vector.newBuilder[String]
            while (rows.next()) result += rows.getString(1)
            result.result().sorted
          }
        }
        table -> records
      }.toMap
    }
    def consume(view: BrowserView[Principal]): Future[Either[TransactionFailure, Option[RecoveryResults.Consumed]]] =
      accounts.consumeRecovery(view, MemoryReplacementTestAccess.invocation(view))
    def withLockedResult[A](body: => A): A = Using.resource(raw()) { connection =>
      connection.setAutoCommit(false)
      try {
        Using.resource(connection.createStatement()) { statement =>
          Using.resource(statement.executeQuery("SELECT completion FROM example_recovery_result FOR UPDATE"))(
            _.next() shouldBe true
          )
        }
        body
      } finally connection.rollback()
    }
    // Await timeout only abandons observation, not initialization. Register
    // cleanup behind its settlement so a late initializer cannot race a schema
    // drop. The same bounded observer may time out while cleanup remains owned.
    private lazy val cleanup: Future[Unit] = initialized.transformWith { _ =>
      Future.unit.flatMap(_ => accounts.close()).transformWith { closed =>
        Future {
          Using.resource(raw())(connection =>
            Using.resource(connection.createStatement())(_.executeUpdate(s"DROP SCHEMA $schema CASCADE"))
          )
          ()
        }.transform { dropped =>
          (closed, dropped) match {
            case (Failure(primary), Failure(secondary)) =>
              primary.addSuppressed(secondary)
              Failure(primary)
            case _ => closed.flatMap(_ => dropped)
          }
        }
      }
    }
    def close(): Unit = await("close JDBC fixture")(cleanup)
  }

  "The JDBC host example" should "consume only the activated successor result and retain no reusable ciphertext after presentation ownership transfer" in
    withFixture { db =>
      val predecessor          = db.login()
      val (successor, receipt) = db.replace(predecessor)
      await("check predecessor rejection")(db.consume(predecessor)).isLeft shouldBe true
      val invocation = MemoryReplacementTestAccess.invocation(successor)
      val request    = db.accounts.consumeRecovery(successor, invocation)
      val consumed   = accepted(await("consume recovery result")(request)).get
      consumed.completionId should not be receipt.completionId
      consumed.sessionId shouldBe successor.identity.sessionId.get
      consumed.claim(MemoryReplacementTestAccess.invocation(successor), db.clock.get()) shouldBe None
      consumed.claim(invocation, db.clock.get()).nonEmpty shouldBe true
      accepted(await("repeat consumption request")(request)).get.claim(invocation, db.clock.get()) shouldBe None
      accepted(await("check successor after consumption")(db.consume(successor))) shouldBe None
      db.resultCount shouldBe 0
    }

  it should "withhold disclosure after unknown consumption commit and never redisclose the deleted result" in
    withFixture { db =>
      val (successor, _) = db.replace(db.login())
      db.loseConsumptionCommit.set(true)
      await("consume with lost commit acknowledgement")(db.consume(successor)) shouldBe Left(TransactionFailure.CommitUnknown)
      db.loseConsumptionCommit.get() shouldBe false
      db.resultCount shouldBe 0
      accepted(await("check successor after lost acknowledgement")(db.consume(successor))) shouldBe None
    }

  it should "roll back account, session, proof and recovery writes when the final audit insert is refused" in withFixture {
    db =>
      // Keep an existing recovery result so rollback must restore deleted material as well as remove new writes.
      val (predecessor, _) = db.replace(db.login("bob"))
      val subject          = predecessor.principal.get.value.subject
      val before           = db.durableSecurityState(subject)
      before("example_recovery_code").size shouldBe 4
      before("example_recovery_result").size shouldBe 1
      val ceremony =
        accepted(await("begin factor replacement")(db.accounts.persistence.beginReplacement(predecessor, SecurityChange.ReplaceFactor.purpose)))
      db.rejectNextAudit.set(true)
      await("replace factor")(db.accounts.replace(ceremony, MemoryReplacementTestAccess.invocation(predecessor), "password")) shouldBe
        a[SessionReplacement.Rejected]
      // The audit is inserted after all account, session, proof and recovery writes in the same transaction.
      db.rejectNextAudit.get() shouldBe false
      db.durableSecurityState(subject) shouldBe before
      accepted(
        await("authorize after rollback")(db.accounts.persistence.authorize(predecessor))
      ).authorityStamp shouldBe predecessor.identity.authorityStamp
      accepted(await("increment after rollback")(db.accounts.increment(predecessor))) shouldBe 1
      accepted(await("consume after rollback")(db.consume(predecessor))).nonEmpty shouldBe true
      accepted(await("check second consumption after rollback")(db.consume(predecessor))) shouldBe None
  }

  it should "retire expired encrypted results through host maintenance" in withFixture { db =>
    val (successor, _) = db.replace(db.login())
    db.resultCount shouldBe 1
    db.clock.set(db.clock.get().plusSeconds(RecoveryResults.lifetimeSeconds))
    await("retire expired results")(db.accounts.maintenance())
    db.resultCount shouldBe 0
    accepted(await("check expired result")(db.consume(successor))) shouldBe None
  }

  it should "recheck result expiry after waiting for its locked row" in withFixture { db =>
    val (successor, _) = db.replace(db.login())
    val consuming = db.withLockedResult {
      val pending = db.consume(successor)
      assert(db.consumptionQueryStarted.await(5, TimeUnit.SECONDS), "Timed out waiting for the consumption query to start")
      db.clock.set(db.clock.get().plusSeconds(RecoveryResults.lifetimeSeconds))
      pending
    }
    await("finish blocked consumption")(consuming) shouldBe Left(TransactionFailure.Rejected(OperationError.Expired))
    await("retire results after blocked consumption")(db.accounts.maintenance())
    db.resultCount shouldBe 0
  }

  it should "apply enrollment, replacement and disabling with one successor and the expected one-use result" in {
    Vector(SecurityChange.EnableFactor, SecurityChange.ReplaceFactor, SecurityChange.DisableFactor).foreach {
      operation =>
        withFixture { db =>
          val predecessor    = db.login(if (operation == SecurityChange.EnableFactor) "alice" else "bob")
          val (successor, _) = db.replace(predecessor, operation)
          await("check predecessor authorization")(db.accounts.persistence.authorize(predecessor)).isLeft shouldBe true
          accepted(await("consume successor result")(db.consume(successor))).nonEmpty shouldBe (operation != SecurityChange.DisableFactor)
        }
    }
  }
}
