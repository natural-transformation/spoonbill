package spoonbill.security.jdbc

import java.sql.Connection

/** Keeps the facade's path-dependent transaction scope out of the component graph. */
private[jdbc] trait JdbcBrowserHostTransaction[Tx] {
  def apply[A](connection: Connection)(body: Tx => A): A
}
