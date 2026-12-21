package storageconsumer

import java.util.UUID
import java.util.concurrent.{Executors, LinkedBlockingQueue, TimeUnit}
import org.postgresql.ds.PGSimpleDataSource
import org.scalatest.Outcome
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.util.{Success, Using}
import spoonbill.state.ownership.StateRepository
import spoonbill.state.ownership.StorageProtocol.*
import spoonbill.state.ownership.jdbc.PostgresStateRepository
import spoonbill.state.testkit.StorageConformance

final class ExternalStorageSpec extends StorageConformance {
  private val schema = "adapter_" + UUID.randomUUID().toString.replace("-", "")

  private def source(): PGSimpleDataSource = {
    val url = sys.env.getOrElse("SPOONBILL_JDBC_TEST_URL", fail("Run check.sh for the disposable database"))
    require(url.matches("jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/postgres[?]user=spoonbill_test"),
      "Use the loopback database from scripts/with-test-postgres.sh")
    val ds = new PGSimpleDataSource()
    ds.setURL(url)
    ds.setCurrentSchema(schema)
    ds.setOptions("-c statement_timeout=15000 -c lock_timeout=12000")
    ds.setConnectTimeout(5)
    ds.setSocketTimeout(20)
    ds
  }

  private def execute(sql: String): Unit = Using.resource(source().getConnection) { connection =>
    Using.resource(connection.createStatement())(_.executeUpdate(sql))
    ()
  }

  // Both clients and any replacement store in one law share the physical
  // tables and clock. Each law starts in a fresh schema at time zero.
  override protected def withFixture(test: NoArgTest): Outcome = {
    execute(s"CREATE SCHEMA $schema")
    try {
      Using.resource(source().getConnection)(PostgresStateRepository.initialize)
      execute("CREATE TABLE test_clock (millis bigint NOT NULL)")
      execute("INSERT INTO test_clock VALUES (0)")
      execute("""CREATE OR REPLACE FUNCTION spoonbill_state_millis() RETURNS bigint
        LANGUAGE SQL VOLATILE AS 'SELECT millis FROM test_clock'""")
      super.withFixture(test)
    } finally execute(s"DROP SCHEMA $schema CASCADE")
  }

  private def setClock(millis: Long): Unit = execute(s"UPDATE test_clock SET millis = $millis")

  def open(limits: Limits): StorageConformance.Store = {
    val id = PostgresStateRepository.create(source(), limits)
    def adapter() = new ExternalStorageAdapter(PostgresStateRepository.open(source(), id))
    new StorageConformance.Store {
      val first = adapter()
      val second = adapter()
      def at(millis: Long): Unit = setClock(millis)
    }
  }

  "A supervised JDBC client" should "signal lost authority before delivering a clock regression" in {
    val policy = Limits(Millis(10), Millis(5), Millis(30), Millis(60), 1, 1, 1, 16, 1, 64)
    val id = PostgresStateRepository.create(source(), policy)
    val repository = PostgresStateRepository.open(source(), id)
    val worker = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())
    try {
      val replies = new LinkedBlockingQueue[Runnable]()
      val service = ExecutionContext.fromExecutor(task => replies.add(task))
      def nextReply(): Runnable =
        Option(replies.poll(30, TimeUnit.SECONDS)).getOrElse(fail("JDBC client did not dispatch its reply"))
      val lost = Promise[Throwable]()
      val client: StateRepository[Future] = repository.client[Future](worker, service)
        .supervised(error => { lost.success(error); () })
      client.storeId shouldBe Some(id)
      setClock(2)
      val first = client.expiredCandidates(1)
      nextReply().run()
      Await.result(first, 30.seconds) shouldBe Nil
      lost.isCompleted shouldBe false
      setClock(1)
      val pending = client.expiredCandidates(1)
      val reply = nextReply()
      // The service has not yet run the continuation. Even a cancelled
      // caller must leave the worker's invalidation visible to the host.
      pending.isCompleted shouldBe false
      lost.isCompleted shouldBe true
      reply.run()
      val error = intercept[PostgresStateRepository.Failure](Await.result(pending, 30.seconds))
      error.invalidatesLease shouldBe true
      lost.future.value shouldBe Some(Success(error))
    } finally worker.shutdownNow()
  }
}
