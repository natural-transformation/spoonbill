package spoonbill.security.jdbc

private[jdbc] object ReplacementSqlVault {
  def aesGcm(key: Array[Byte]): JdbcCredentialVault = JdbcCredentialVault.aesGcm(key)
}
