package spoonbill.core.sensitive

import java.time.{Duration, Instant}
import java.util.UUID
import spoonbill.core.security.Deadlines
import spoonbill.core.security.Identifiers.ConnectionId

/**
 * The name of a region of a page that shows sensitive output. A class, not an
 * opaque type over `String`, so that a cast or Java code cannot pass a text
 * that `parse` refuses. Two region ids are equal when their names are, and the
 * text of one is its name.
 */
@SerialVersionUID(1L)
final class RegionId private (val value: String) extends Serializable {
  // Scala's `private` does not reach the JVM: Java code can call this
  // constructor. So it checks the rule that `parse` reports as a value.
  require(Names.valid(value), "Not a region id")

  override def equals(other: Any): Boolean = other match {
    case that: RegionId => value == that.value
    case _              => false
  }
  override def hashCode(): Int  = value.hashCode
  override def toString: String = value

  // A state may hold a region id and be written with Java serialization, as it
  // could when a name was a `String`. Reading one back does not run the
  // constructor, so the name is built again by `parse`: a stream with a name
  // that breaks the rule is refused.
  private def readResolve(): AnyRef =
    RegionId.parse(value).getOrElse(throw new java.io.InvalidObjectException("Not a region id"))
}

object RegionId {
  def parse(value: String): Either[SensitiveError, RegionId] =
    Either.cond(Names.valid(value), new RegionId(value), SensitiveError.InvalidName)
}

/**
 * What a sensitive presentation is for. A class for the same reason as
 * `RegionId`, with the same rule; a purpose never equals a region id.
 */
@SerialVersionUID(1L)
final class Purpose private (val value: String) extends Serializable {
  // As in `RegionId`: Java code can call this constructor.
  require(Names.valid(value), "Not a purpose")

  override def equals(other: Any): Boolean = other match {
    case that: Purpose => value == that.value
    case _             => false
  }
  override def hashCode(): Int  = value.hashCode
  override def toString: String = value

  // As in `RegionId`: a purpose read back from a stream is built again.
  private def readResolve(): AnyRef =
    Purpose.parse(value).getOrElse(throw new java.io.InvalidObjectException("Not a purpose"))
}

object Purpose {
  def parse(value: String): Either[SensitiveError, Purpose] =
    Either.cond(Names.valid(value), new Purpose(value), SensitiveError.InvalidName)
}

private object Names {
  // A lower-case letter, then up to 63 lower-case letters, digits, `_`, `.` or `-`.
  def valid(value: String): Boolean = value != null && value.matches("[a-z][a-z0-9_.-]{0,63}")
}

/** Host-issued identity for one authorized subject/scope/session generation or
  * credential-proven preauthentication ceremony. It is a comparison key, never
  * authentication evidence. The host must freshly validate before returning it.
  */
opaque type Audience = UUID
object Audience {
  def fromUuid(value: UUID): Audience = value
}

opaque type PresentationId = UUID
object PresentationId {
  private[spoonbill] def fromUuid(value: UUID): PresentationId = value
  extension (id: PresentationId) private[spoonbill] def value: UUID = id
}

/** Metadata only. Browser acknowledgments must resolve the audience from the
  * server-owned presentation record; the browser cannot supply that authority.
  */
final case class PresentationBinding(connectionId: ConnectionId, regionId: RegionId,
  presentationId: PresentationId, audience: Audience)

enum DisclosureOutcome {
  case NotSent, Uncertain, BrowserProcessed
}

enum ClearReason {
  case Requested, Replaced, Navigation, Expired, Disconnected, Revoked, DeliveryFailed
}

enum PresentationPhase {
  case Prepared, Emitted, BrowserAcknowledged
  case Closed(reason: ClearReason, outcome: DisclosureOutcome)
}

/** Pure, metadata-only delivery lifecycle; no plaintext, effect, or output cache.
  * Runtime supplies a trusted clock and serializes transitions. Mark emitted
  * before handing bytes to transport: failure thereafter is uncertain. An ack
  * only proves browser protocol processing, never human reading or safe storage.
  * A missing time is past the deadline: a transition at it is refused, and an
  * expiry at it clears the presentation.
  */
final class SensitivePresentation private (
  val binding: PresentationBinding,
  val purpose: Purpose,
  val issuedAt: Instant,
  val expiresAt: Instant,
  val phase: PresentationPhase
) {
  // Scala's `private` does not reach the JVM: Java code can call this
  // constructor. So it checks what `prepare` checks, which reports the same
  // rules as values first, and that a closed phase has its reason and outcome.
  require(
    SensitivePresentation.problem(binding, purpose, issuedAt, expiresAt).isEmpty && SensitivePresentation.known(phase),
    "Not a sensitive presentation"
  )

  override def toString: String = "SensitivePresentation(<metadata>)"

  def emitted(presented: PresentationBinding, now: Instant): Either[SensitiveError, SensitivePresentation] =
    validate(presented, now).flatMap { _ => phase match {
      case PresentationPhase.Prepared => Right(next(PresentationPhase.Emitted))
      case _ => Left(SensitiveError.InvalidTransition)
    }}

  def acknowledge(presented: PresentationBinding, now: Instant): Either[SensitiveError, SensitivePresentation] =
    validate(presented, now).flatMap { _ => phase match {
      case PresentationPhase.Emitted => Right(next(PresentationPhase.BrowserAcknowledged))
      case PresentationPhase.BrowserAcknowledged => Right(this)
      case _ => Left(SensitiveError.InvalidTransition)
    }}

  /** Idempotent terminal transition. Clearing cannot undo possible disclosure.
    * The reason is trusted input, so a missing one is a programming error and
    * throws `IllegalArgumentException`, also for a closed presentation.
    */
  def clear(reason: ClearReason): SensitivePresentation = {
    require(reason != null, "Missing clear reason")
    closed(reason)
  }

  private def closed(reason: ClearReason): SensitivePresentation = phase match {
    case PresentationPhase.Closed(_, _) => this
    case PresentationPhase.Prepared => next(PresentationPhase.Closed(reason, DisclosureOutcome.NotSent))
    case PresentationPhase.Emitted => next(PresentationPhase.Closed(reason, DisclosureOutcome.Uncertain))
    case PresentationPhase.BrowserAcknowledged => next(PresentationPhase.Closed(reason, DisclosureOutcome.BrowserProcessed))
  }

  def expire(now: Instant): Either[SensitiveError, SensitivePresentation] =
    if (Deadlines.before(now, expiresAt)) Left(SensitiveError.NotExpired)
    else Right(clear(ClearReason.Expired))

  private def validate(presented: PresentationBinding, now: Instant): Either[SensitiveError, Unit] =
    if (binding != presented) Left(SensitiveError.WrongBinding)
    else phase match {
      case PresentationPhase.Closed(_, _) => Left(SensitiveError.Closed)
      case _ if !Deadlines.before(now, expiresAt) || now.isBefore(issuedAt) => Left(SensitiveError.DeadlineExceeded)
      case _ => Right(())
    }

  private def next(updated: PresentationPhase): SensitivePresentation =
    new SensitivePresentation(binding, purpose, issuedAt, expiresAt, updated)
}

object SensitivePresentation {
  val maximumLifetime: Duration = Duration.ofMinutes(5)

  /** A new presentation. A missing binding, or one with a missing part, is
    * `WrongBinding`: no presentation can belong to it. A missing purpose is
    * `InvalidName`, as `Purpose.parse(null)` is, and a missing time is
    * `InvalidDeadline`.
    */
  def prepare(binding: PresentationBinding, purpose: Purpose, issuedAt: Instant,
    expiresAt: Instant): Either[SensitiveError, SensitivePresentation] =
    problem(binding, purpose, issuedAt, expiresAt)
      .toLeft(new SensitivePresentation(binding, purpose, issuedAt, expiresAt, PresentationPhase.Prepared))

  private def problem(binding: PresentationBinding, purpose: Purpose, issuedAt: Instant,
    expiresAt: Instant): Option[SensitiveError] =
    if (!complete(binding)) Some(SensitiveError.WrongBinding)
    else if (!present(purpose)) Some(SensitiveError.InvalidName)
    else if (issuedAt == null || expiresAt == null || !expiresAt.isAfter(issuedAt) ||
      Duration.between(issuedAt, expiresAt).compareTo(maximumLifetime) > 0) Some(SensitiveError.InvalidDeadline)
    else None

  private def complete(binding: PresentationBinding): Boolean =
    binding != null && present(binding.connectionId) && present(binding.regionId) &&
      present(binding.presentationId) && present(binding.audience)

  // The connection id, the presentation id and the audience are opaque types, which cannot be
  // compared with null; as Any they can. The region id and the purpose are classes.
  private def present(value: Any): Boolean = value != null

  // A closed phase keeps why it closed and what the browser may have received.
  private def known(phase: PresentationPhase): Boolean = phase match {
    case PresentationPhase.Closed(reason, outcome) => reason != null && outcome != null
    case other                                     => other != null
  }
}
