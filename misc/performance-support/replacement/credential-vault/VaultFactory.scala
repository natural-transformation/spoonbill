package spoonbill.security.jdbc

import spoonbill.security.CredentialVault

private[jdbc] object ReplacementSqlVault {
  def aesGcm(key: Array[Byte]): CredentialVault = CredentialVault.aesGcm(key)
}
