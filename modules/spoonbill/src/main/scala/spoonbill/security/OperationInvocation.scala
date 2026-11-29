package spoonbill.security

import spoonbill.core.security.Identifiers.*
import spoonbill.core.security.{InvocationStatus, OperationBinding, Sha256Digest}

/** The request digest is the hash of a versioned, canonical operation intent,
  * computed by trusted host code. Never hash passwords/OTP inputs here, or
  * randomized operation results. A digest binds an invocation; its presence
  * does not establish authority.
  */
final case class OperationInvocation(
  invocationId: InvocationId,
  grantId: OperationAuthorizationId,
  binding: OperationBinding,
  requestDigest: Sha256Digest
) {
  override def toString: String = "OperationInvocation(<redacted>)"
}

/** Durable status only. No operation result or sensitive disclosure is stored. */
final case class DurableInvocationRecord(invocation: OperationInvocation, status: InvocationStatus) {
  override def toString: String = s"DurableInvocationRecord($status)"
}
