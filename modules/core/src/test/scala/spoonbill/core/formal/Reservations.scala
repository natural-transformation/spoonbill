package spoonbill.core.formal

import Codec.*
import java.time.Instant
import java.util.UUID
import spoonbill.core.auth.*
import spoonbill.core.security.{DeviceId, SessionId, Sha256Digest, ViewFence, ViewKey}
import spoonbill.core.security.Identifiers.ViewOwnerId
import spoonbill.core.security.Versions.ViewOwnershipEpoch

/** Stored replacement reservations for the tables that need one. */
private[formal] object Reservations {
  private val scope         = BrowserProviderScope("realm", "browser")
  private val binding       = Sha256Digest.ofUtf8("binding")
  private val oldCredential = Sha256Digest.ofUtf8("old credential")
  private val newCredential = Sha256Digest.ofUtf8("new credential")
  // Later than every deadline of a table, so only the reservation's own deadline decides.
  private val late      = Instant.ofEpochSecond(1000000L)
  private val principal = HostPrincipalStamp("subject", 1L, 1L, late)
  private val fence = ViewFence(
    ViewKey(DeviceId.fromString("device").get, SessionId.fromString("view").get),
    ViewOwnerId.fromUuid(new UUID(0L, 99L)),
    ViewOwnershipEpoch.fromLong(1L).toOption.get
  )

  /**
   * The reservation that a slot reads as
   * `ceremony/generation/predecessor/successor/deadline`. Everything else in it
   * is fixed and valid, so `reconstitute` accepts it.
   */
  def handoff(text: String): BrowserReplacementReservation = {
    val part       = cells(text, '/', 5)
    val generation = long(part(1))
    val captured   = BrowserAuthorityStamp(binding, generation, Some(uuid(part(2))), Some(principal))
    val record = BrowserCeremonyRecord
      .reconstitute(
        BrowserSlotModel.ceremony(part(0)),
        new UUID(0L, 98L),
        binding,
        generation,
        "replace",
        late,
        None,
        BrowserCeremonyPhase.Committed
      )
      .getOrElse(sys.error(s"Not a ceremony: $text"))
    val attempt = BrowserReplacementAttempt(
      record,
      BrowserReplacementPredecessor(scope, captured, oldCredential, fence)
    )
    val next = BrowserReplacementSuccessor(uuid(part(3)), newCredential, principal, late)
    BrowserReplacementReservation
      .reconstitute(attempt, next, instant(part(4)))
      .getOrElse(sys.error(s"The table holds a reservation that reconstitute refuses: $text"))
  }
}
