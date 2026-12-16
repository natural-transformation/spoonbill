package spoonbill.state.ownership.jdbc

import java.lang.reflect.{InvocationTargetException, Proxy}
import java.net.URI
import java.util.UUID
import javax.sql.DataSource
import org.postgresql.ds.PGSimpleDataSource
import org.scalatest.Assertions.cancel
import scala.util.Using

private[jdbc] object StateDatabase {
  def proxy[A <: AnyRef](kind: Class[A], target: A)(
    change: PartialFunction[(String, () => AnyRef), AnyRef]
  ): A = kind.cast(Proxy.newProxyInstance(kind.getClassLoader, Array(kind), (_, method, args) => {
    def invoke(): AnyRef =
      try method.invoke(target, Option(args).getOrElse(Array.empty[AnyRef])*)
      catch { case error: InvocationTargetException => throw error.getCause }
    change.applyOrElse((method.getName, () => invoke()), (_: (String, () => AnyRef)) => invoke())
  }))

  def source(schema: String): DataSource = {
    val url = sys.env("SPOONBILL_JDBC_TEST_URL")
    val host = URI.create(url.stripPrefix("jdbc:")).getHost
    require(url.startsWith("jdbc:postgresql://") && Set("127.0.0.1", "localhost", "[::1]").contains(host),
      "Use the owned loopback PostgreSQL test database")
    val source = new PGSimpleDataSource()
    source.setURL(url)
    sys.env.get("SPOONBILL_JDBC_TEST_USER").foreach(source.setUser)
    sys.env.get("SPOONBILL_JDBC_TEST_PASSWORD").foreach(source.setPassword)
    source.setCurrentSchema(schema)
    source.setOptions("-c statement_timeout=15000 -c lock_timeout=12000")
    source.setConnectTimeout(5)
    source.setSocketTimeout(20)
    source
  }
}

/** Each store fixture has its own schema. Both JVMs observe the same database clock. */
private[jdbc] final class StateDatabase(controlled: Boolean = true) extends AutoCloseable {
  if (!sys.env.contains("SPOONBILL_JDBC_TEST_URL")) cancel("Run through scripts/with-test-postgres.sh")
  val schema = "state_test_" + UUID.randomUUID().toString.replace("-", "")
  val source: DataSource = StateDatabase.source(schema)

  private def execute(sql: String): Unit = Using.resource(source.getConnection) { connection =>
    Using.resource(connection.createStatement())(_.executeUpdate(sql))
    ()
  }

  execute(s"CREATE SCHEMA $schema")
  try Using.resource(source.getConnection) { connection =>
    PostgresStateRepository.initialize(connection)
    if (controlled) Using.resource(connection.createStatement()) { statement =>
      statement.executeUpdate("CREATE TABLE test_state_clock (millis bigint NOT NULL)")
      statement.executeUpdate("INSERT INTO test_state_clock VALUES (0)")
      statement.executeUpdate("""CREATE OR REPLACE FUNCTION spoonbill_state_millis() RETURNS bigint
        LANGUAGE SQL VOLATILE AS 'SELECT millis FROM test_state_clock'""")
    }
  } catch { case error: Throwable => close(); throw error }

  def at(millis: Long): Unit = execute(s"UPDATE test_state_clock SET millis = $millis")
  def close(): Unit = execute(s"DROP SCHEMA $schema CASCADE")
}
