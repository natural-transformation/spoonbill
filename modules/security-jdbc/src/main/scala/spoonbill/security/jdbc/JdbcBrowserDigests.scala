package spoonbill.security.jdbc

import spoonbill.core.auth.BrowserCeremonyRecord
import spoonbill.core.security.{DigestError, Sha256Digest, ViewOwnership}
import spoonbill.server.{BrowserBindingSecret, BrowserSessionToken}

/** A binding-column digest. The opaque subtype preserves the existing digest object and core API. */
private[jdbc] opaque type JdbcBindingDigest <: Sha256Digest = Sha256Digest

private[jdbc] object JdbcBindingDigest {
  inline def from(value: BrowserBindingSecret): JdbcBindingDigest = value.digest
  inline def from(value: BrowserCeremonyRecord): JdbcBindingDigest = value.bindingKey
  inline def from(value: ViewOwnership): JdbcBindingDigest = value.binding

  /** Decode the binding column once, retaining the existing validation and allocation boundary. */
  inline def read(bytes: Array[Byte]): Either[DigestError, JdbcBindingDigest] = Sha256Digest.fromBytes(bytes)
}

/** A session-token-column digest, distinct from a binding even when their bytes happen to match. */
private[jdbc] opaque type JdbcTokenDigest <: Sha256Digest = Sha256Digest

private[jdbc] object JdbcTokenDigest {
  inline def from(value: BrowserSessionToken): JdbcTokenDigest = value.digest

  /** Decode the token column once; no wrapper, second hash or second validation is introduced. */
  inline def read(bytes: Array[Byte]): Either[DigestError, JdbcTokenDigest] = Sha256Digest.fromBytes(bytes)
}
