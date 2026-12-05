package spoonbill.core.formal

import Codec.*
import java.util.UUID
import spoonbill.core.auth.*
import spoonbill.core.security.{DeviceId, SessionId, ViewFence, ViewKey}
import spoonbill.core.security.Identifiers.ViewOwnerId
import spoonbill.core.security.Versions.ViewOwnershipEpoch

/**
 * The replacement attempt, its reservation and recovery against
 * `BrowserReplacement.lean`.
 */
private[formal] object BrowserReplacementModel {
  // A fence checks itself. The replacement decisions only ask whether the predecessor has one.
  private val fence = ViewFence(
    ViewKey(DeviceId.fromString("device").get, SessionId.fromString("view").get),
    ViewOwnerId.fromUuid(new UUID(0L, 99L)),
    ViewOwnershipEpoch.fromLong(1L).toOption.get
  )

  /**
   * One part of a scope: `ok7` has the scope syntax, `bad7` has not (it holds a
   * space).
   */
  private def part(text: String): String = text match {
    case "null"        => null
    case s"ok$number"  => s"part$number"
    case s"bad$number" => s"bad part $number"
  }

  private def showPart(value: String): String = value match {
    case null                => "null"
    case s"bad part $number" => s"bad$number"
    case s"part$number"      => s"ok$number"
  }

  private def scope(text: String): BrowserProviderScope = {
    val parts = cells(text, '~', 2)
    BrowserProviderScope(part(parts(0)), part(parts(1)))
  }

  private def showScope(value: BrowserProviderScope): String =
    s"${showPart(value.realm)}~${showPart(value.cookieNamespace)}"

  /** `h:subject:securityVersion:policyVersion:expiresAt` */
  private def host(value: String): HostPrincipalStamp = {
    val parts = cells(value, ':', 5)
    if (parts(0) != "h") sys.error(s"Not a host stamp: $value")
    HostPrincipalStamp(nullable(parts(1))(text), long(parts(2)), long(parts(3)), nullable(parts(4))(instant))
  }

  private def showHost(value: HostPrincipalStamp): String =
    s"h:${showNullable(value.subject)(showText)}:${value.securityVersion}:${value.policyVersion}:" +
      showNullable(value.expiresAt)(Codec.show)

  private def authority(text: String): BrowserAuthorityStamp = {
    val parts = cells(text, ';', 4)
    BrowserAuthorityStamp(
      nullable(parts(0))(digest),
      long(parts(1)),
      rawOption(parts(2))(uuid),
      rawOption(parts(3))(host)
    )
  }

  private def showAuthority(value: BrowserAuthorityStamp): String =
    Vector(
      showNullable(value.bindingKey)(Codec.show),
      value.generation.toString,
      showRawOption(value.sessionId)(Codec.show),
      showRawOption(value.host)(showHost)
    ).mkString(";")

  private def predecessor(text: String): BrowserReplacementPredecessor = {
    val parts = cells(text, '!', 4)
    BrowserReplacementPredecessor(
      nullable(parts(0))(scope),
      nullable(parts(1))(authority),
      nullable(parts(2))(digest),
      if (boolean(parts(3))) fence else null
    )
  }

  private def showPredecessor(value: BrowserReplacementPredecessor): String =
    Vector(
      showNullable(value.scope)(showScope),
      showNullable(value.authority)(showAuthority),
      showNullable(value.credentialHash)(Codec.show),
      // `true` only for the fence that `predecessor` reads from `true`.
      if (value.viewFence == null) "false" else if (value.viewFence == fence) "true" else "another fence"
    ).mkString("!")

  private def successor(text: String): BrowserReplacementSuccessor = {
    val parts = cells(text, '!', 4)
    BrowserReplacementSuccessor(
      nullable(parts(0))(uuid),
      nullable(parts(1))(digest),
      nullable(parts(2))(host),
      nullable(parts(3))(instant)
    )
  }

  private def showSuccessor(value: BrowserReplacementSuccessor): String =
    Vector(
      showNullable(value.sessionId)(Codec.show),
      showNullable(value.credentialHash)(Codec.show),
      showNullable(value.principal)(showHost),
      showNullable(value.expiresAt)(Codec.show)
    ).mkString("!")

  /**
   * A reservation is its ceremony, predecessor, successor and deadline, joined
   * by `&`.
   */
  private def showReservation(value: BrowserReplacementReservation): String =
    Vector(
      BrowserCeremonyModel.show(value.attempt.ceremony),
      showPredecessor(value.attempt.predecessor),
      showSuccessor(value.successor),
      Codec.show(value.expiresAt)
    ).mkString("&")

  private def attempt(ceremony: String, captured: String): BrowserReplacementAttempt =
    BrowserReplacementAttempt(nullable(ceremony)(BrowserCeremonyModel.record), nullable(captured)(predecessor))

  private def reservation(row: Vector[String]): BrowserReplacementReservation =
    BrowserReplacementReservation
      .reconstitute(attempt(row(0), row(1)), successor(row(2)), instant(row(3)))
      .getOrElse(sys.error(s"The table holds a reservation that reconstitute refuses: ${row.take(4)}"))

  val table: ModelTable = ModelTable(
    "browser-replacement",
    Map(
      "prepare" -> (row =>
        showEither(
          attempt(row(0), row(1)).prepare(
            nullable(row(2))(successor),
            boolean(row(3)),
            nullable(row(4))(instant),
            nullable(row(5))(instant)
          )
        )(showReservation)
      ),
      "reconstituteMissingAttempt" -> (row =>
        showFound(
          BrowserReplacementReservation.reconstitute(null, nullable(row(0))(successor), nullable(row(1))(instant))
        )(showReservation)
      ),
      "reconstitute" -> (row =>
        showFound(
          BrowserReplacementReservation.reconstitute(
            attempt(row(0), row(1)),
            nullable(row(2))(successor),
            nullable(row(3))(instant)
          )
        )(showReservation)
      ),
      // The constructor, as the case-class mirror calls it, refuses what `reconstitute` refuses.
      "constructMissingAttempt" -> { row =>
        val (next, deadline) = (nullable(row(0))(successor), nullable(row(1))(instant))
        built(BrowserReplacementReservation.fromProduct((null, next, deadline)))(showReservation)
      },
      "construct" -> { row =>
        val (tried, next, deadline) = (attempt(row(0), row(1)), nullable(row(2))(successor), nullable(row(3))(instant))
        built(BrowserReplacementReservation.fromProduct((tried, next, deadline)))(showReservation)
      },
      "recover" -> (row =>
        showEither(
          reservation(row).recover(
            nullable(row(4))(scope),
            nullable(row(5))(digest),
            long(row(6)),
            rawOption(row(7))(uuid),
            rawOption(row(8))(BrowserSlotModel.ceremony),
            rawOption(row(9))(host),
            rawOption(row(10))(digest),
            boolean(row(11)),
            long(row(12)).toInt,
            nullable(row(13))(instant)
          )
        )(_.toString)
      )
    )
  )
}
