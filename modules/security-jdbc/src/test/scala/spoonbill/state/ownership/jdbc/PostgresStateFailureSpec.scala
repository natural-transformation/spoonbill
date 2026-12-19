package spoonbill.state.ownership.jdbc

import java.sql.{Connection, PreparedStatement, ResultSet, SQLException}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import javax.sql.DataSource
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scala.util.Using
import spoonbill.Qsid
import spoonbill.security.jdbc.JdbcIsolation
import spoonbill.state.ownership.StorageProtocol.{Command, InstanceId, Limits, Millis, OperationId, Result}
import PostgresStateRepository.{Failure, Missing, create, open}
import StateDatabase.proxy

final class PostgresStateFailureSpec extends AnyFlatSpec with Matchers {
  private val limits = Limits(Millis(10), Millis(5), Millis(30), Millis(60), 2, 2, 2, 16, 5, 64)

  private def queueReserve(repo: PostgresStateRepository): OperationId = {
    val registration = repo.admit(Command.Register(InstanceId(java.util.UUID.randomUUID()))).toOption.get
    val lease = repo.commit(registration).asInstanceOf[Result.Registered].lease
    repo.admit(Command.Reserve(lease, Qsid.of("device", "page").viewKey)).toOption.get
  }

  private def refused(state: String)(call: => Any): Unit = {
    val failure = intercept[Failure](call)
    failure.unresolved shouldBe false
    failure.getCause.asInstanceOf[SQLException].getSQLState shouldBe state
  }

  private def failCreate(db: StateDatabase, before: Boolean, error: SQLException): Failure = {
    val source = proxy(classOf[DataSource], db.source) {
      case ("getConnection", acquire) => proxy(classOf[Connection], acquire().asInstanceOf[Connection]) {
        case ("prepareStatement", prepare) =>
          proxy(classOf[PreparedStatement], prepare().asInstanceOf[PreparedStatement]) {
            case ("executeUpdate", _) if before => throw error
            case ("close", close) if !before =>
              close()
              throw error
          }
      }
    }
    val failure = intercept[Failure](create(source, limits))
    failure.getCause should be theSameInstanceAs error
    failure.unresolved shouldBe true
    failure
  }

  "Failures before submission" should "distinguish transient failures from cancellation or a broken store" in {
    val store = spoonbill.state.ownership.StorageProtocol.StoreId(new java.util.UUID(0, 1))
    def retryable(error: SQLException): Boolean = new Failure(store, false, error).retryableBeforeSubmission
    for (state <- List("55P03", "40001", "40P01", "08000", "08001", "08003", "08006", "08007"))
      retryable(new SQLException("transient", state)) shouldBe true
    retryable(new java.sql.SQLTransientConnectionException("timeout")) shouldBe true
    for (state <- List("57014", "P0001", "42P01", "08004", "08P01"))
      retryable(new SQLException("refused", state)) shouldBe false
    retryable(new SQLException("unknown")) shouldBe false
  }

  "Creation recovery" should "distinguish an absent store from a missing schema" in {
    Using.resource(new StateDatabase()) { db =>
      val error = failCreate(db, before = true, error = new SQLException("Disconnected before execution", "08006"))
      intercept[Missing](open(db.source, error.store)).store shouldBe error.store
      refused("42P01")(open(StateDatabase.source(db.schema + "_missing"), error.store))
    }
  }

  it should "keep a failure closing the statement after successful execution unresolved" in {
    Using.resource(new StateDatabase()) { db =>
      val error = failCreate(db, before = false, error = new SQLException("Statement close failed", "57014"))
      open(db.source, error.store).limits shouldBe limits
    }
  }

  "A decoding failure after commit" should "stay unresolved even with the SQL state of a refusal" in {
    Using.resource(new StateDatabase()) { db =>
      val repo = open(db.source, create(db.source, limits))
      val op = queueReserve(repo)
      val armed = new AtomicBoolean()
      val source = proxy(classOf[DataSource], db.source) {
        case ("getConnection", acquire) => proxy(classOf[Connection], acquire().asInstanceOf[Connection]) {
          case ("prepareStatement", prepare) =>
            proxy(classOf[PreparedStatement], prepare().asInstanceOf[PreparedStatement]) {
              case ("executeQuery", execute) if armed.getAndSet(false) =>
                val rows = execute().asInstanceOf[ResultSet]
                // Ask the driver for a missing column only after PostgreSQL returned the result.
                proxy(classOf[ResultSet], rows) { case ("getString", _) => rows.getString("missing_outcome") }
            }
        }
      }
      val writer = open(source, repo.store)
      armed.set(true)
      val failure = intercept[Failure](writer.commit(op))
      failure.getCause.asInstanceOf[SQLException].getSQLState shouldBe "42703"
      failure.unresolved shouldBe true
      repo.resolve(op) shouldBe a[Result.Reserved]
    }
  }

  "A PostgreSQL refusal" should "leave the same session usable after clock regression and lock timeout" in {
    Using.resource(new StateDatabase()) { db =>
      Using.resource(db.source.getConnection) { session =>
        Using.resource(session.createStatement())(_.execute("SET lock_timeout = '100ms'"))
        // A pool with a single physical session. An abort makes the next real call fail.
        val source = proxy(classOf[DataSource], db.source) {
          case ("getConnection", _) => proxy(classOf[Connection], session) { case ("close", _) => null }
        }
        val repo = open(source, create(source, limits))
        db.at(10)
        val op = queueReserve(repo)
        db.at(9)
        refused("P0001")(repo.commit(op))
        db.at(10)
        repo.resolve(op) shouldBe Result.Pending

        Using.resource(db.source.getConnection) { blocker =>
          blocker.setAutoCommit(false)
          try {
            Using.resource(blocker.createStatement())(_.execute("SELECT 1 FROM spoonbill_state_store FOR UPDATE"))
            refused("55P03")(repo.commit(op))
          } finally blocker.rollback()
        }
        repo.commit(op) shouldBe a[Result.Reserved]
      }
    }
  }

  "A certified data source" should "skip both isolation methods while the ordinary path sets read committed" in {
    Using.resource(new StateDatabase()) { db =>
      val sets = new AtomicInteger()
      val gets = new AtomicInteger()
      val source = proxy(classOf[DataSource], db.source) {
        case ("getConnection", acquire) => proxy(classOf[Connection], acquire().asInstanceOf[Connection]) {
          case ("getTransactionIsolation", read) =>
            gets.incrementAndGet()
            read()
          case ("setTransactionIsolation", write) =>
            sets.incrementAndGet()
            write()
        }
      }
      val store = create(source, limits)
      sets.get() shouldBe 1
      open(JdbcIsolation.readCommittedOnCheckout(source), store).expiredCandidates(1) shouldBe empty
      sets.get() shouldBe 1
      gets.get() shouldBe 0
    }
  }
}
