package bench

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import scala.concurrent.ExecutionContext
import spoonbill.security.jdbc.JdbcConcurrentChecks

/**
 * The counter app behind the JDBC provider with concurrent checks enabled.
 * Usage: ConcurrentMain <maxConcurrentChecks> <port>. Only the working-tree
 * variant has the opt-in, so this main lives outside the shared guarded sources.
 */
object ConcurrentMain {
  def main(args: Array[String]): Unit = {
    val Array(capArg, portArg) = args
    val cap                    = capArg.toInt
    GuardedMain.serve(s"jdbc-concurrent-$cap", portArg.toInt)(
      executor => {
        given ExecutionContext = executor
        val setup = GuardedMain.jdbcSetup()
        // The reserved clock source: its own small pool with a bounded wait.
        val clock = new HikariConfig()
        clock.setJdbcUrl(sys.env("SPOONBILL_JDBC_TEST_URL"))
        clock.setMaximumPoolSize(2)
        clock.setConnectionTimeout(5000)
        val clockSource = new HikariDataSource(clock)
        GuardedMain.initialized(setup, concurrentJdbc(setup, JdbcConcurrentChecks(clockSource, cap)))
      },
      stats = browser => {
        val s = browser.coordinatorStatistics
        s"""{"runningReads":${s.runningReads},"queuedReads":${s.queuedReads},"queuedWrites":${s.queuedWrites},""" +
          s""""bindingWaits":${s.bindingWaits},"rejections":${s.rejections},"writerWaitMs":${s.writerWaitNanos / 1000000}}"""
      }
    )
  }
}
