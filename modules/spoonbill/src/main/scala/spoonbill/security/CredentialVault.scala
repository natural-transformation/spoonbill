package spoonbill.security

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.{GCMParameterSpec, SecretKeySpec}

/**
 * Deployment-owned encryption and key rotation. Implementations authenticate
 * associatedData and must never log plaintext. Keys must survive process
 * restart for the intended delivery retention period.
 */
trait CredentialVault {
  def seal(plaintext: Array[Byte], associatedData: Array[Byte]): Array[Byte]
  def open(ciphertext: Array[Byte], associatedData: Array[Byte]): Array[Byte]
}

object CredentialVault {

  /**
   * Explicit single-key AES-GCM adapter. There is deliberately no default key.
   * A rotating/key-ID envelope can be supplied through CredentialVault.
   */
  def aesGcm(key: Array[Byte], random: SecureRandom = new SecureRandom()): CredentialVault = {
    require(Set(16, 24, 32).contains(key.length), "AES key must contain 16, 24, or 32 bytes")
    val secret = new SecretKeySpec(key.clone(), "AES")
    new CredentialVault {
      def seal(plaintext: Array[Byte], associatedData: Array[Byte]): Array[Byte] = {
        val nonce = new Array[Byte](12)
        random.nextBytes(nonce)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret, new GCMParameterSpec(128, nonce))
        cipher.updateAAD(associatedData)
        nonce ++ cipher.doFinal(plaintext)
      }
      def open(ciphertext: Array[Byte], associatedData: Array[Byte]): Array[Byte] = {
        require(ciphertext.length >= 28, "Invalid credential envelope")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret, new GCMParameterSpec(128, ciphertext.take(12)))
        cipher.updateAAD(associatedData)
        cipher.doFinal(ciphertext.drop(12))
      }
    }
  }
}
