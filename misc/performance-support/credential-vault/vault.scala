package bench

type BenchCredentialVault = spoonbill.security.CredentialVault
def aesGcmVault(key: Array[Byte]): BenchCredentialVault = spoonbill.security.CredentialVault.aesGcm(key)
