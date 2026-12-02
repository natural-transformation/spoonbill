package bench

type BenchCredentialVault = spoonbill.security.jdbc.JdbcCredentialVault
def aesGcmVault(key: Array[Byte]): BenchCredentialVault = spoonbill.security.jdbc.JdbcCredentialVault.aesGcm(key)
