package spoonbill.core.formal

import Codec.*
import spoonbill.core.security.*
import spoonbill.core.security.Identifiers.*
import spoonbill.core.security.Versions.SecurityGeneration

/**
 * `InvocationDecisionMachine` and `OperationAuthorization` against their Lean
 * models.
 */
private[formal] object GrantModel {
  import InvocationDecisionMachine.RecordState

  private def policy(text: String): ReservationPolicy = ReservationPolicy.valueOf(text)

  val invocationDecision: ModelTable = ModelTable(
    "invocation-decision",
    Map(
      "exact" -> (row => showFound(InvocationDecisionMachine.exact(boolean(row(0))))(_.toString)),
      "definition" -> (row =>
        showFound(InvocationDecisionMachine.definition(boolean(row(0)), nullable(row(1))(policy)))(_.toString)
      ),
      "fresh" -> (row =>
        showFound(InvocationDecisionMachine.fresh(nullable(row(0))(instant), nullable(row(1))(instant)))(
          _.toString
        )
      ),
      "executePrepared" -> (row =>
        showFound(InvocationDecisionMachine.executePrepared(nullable(row(0))(RecordState.valueOf)))(_.toString)
      ),
      "settle" -> (row => InvocationDecisionMachine.settle(nullable(row(0))(RecordState.valueOf)).toString)
    )
  )

  /**
   * A binding is its six values, comma-separated. An id may be missing, the
   * generation is any long.
   */
  private def binding(text: String): OperationBinding = {
    val part = cells(text, ',', 6)
    OperationBinding(
      SubjectId.fromUuid(nullable(part(0))(uuid)),
      RealmId.fromUuid(nullable(part(1))(uuid)),
      AuthSessionId.fromUuid(nullable(part(2))(uuid)),
      long(part(3)).asInstanceOf[SecurityGeneration],
      OperationPurpose.fromUuid(nullable(part(4))(uuid)),
      ResourceScope.fromUuid(nullable(part(5))(uuid))
    )
  }

  private def show(value: OperationBinding): String =
    Vector(
      showNullable(value.subjectId.toUuid)(Codec.show),
      showNullable(value.realmId.toUuid)(Codec.show),
      showNullable(value.sessionId.toUuid)(Codec.show),
      value.securityGeneration.toLong.toString,
      showNullable(value.purpose.toUuid)(Codec.show),
      showNullable(value.resourceScope.toUuid)(Codec.show)
    ).mkString(",")

  private def invocation(text: String): InvocationId = InvocationId.fromUuid(nullable(text)(uuid))

  private def mark(text: String): Option[GrantInvalidation] = rawOption(text)(GrantInvalidation.valueOf)

  /**
   * `A`, `R:owner:mark`, `U:owner:mark`, `C:owner` or `I:reason`; each part may
   * be missing.
   */
  private def state(text: String): OperationAuthorizationState = text.split(":", -1).toList match {
    case List("A")              => OperationAuthorizationState.Available
    case List("R", owner, flag) => OperationAuthorizationState.Reserved(invocation(owner), mark(flag))
    case List("U", owner, flag) => OperationAuthorizationState.Unknown(invocation(owner), mark(flag))
    case List("C", owner)       => OperationAuthorizationState.Committed(invocation(owner))
    case List("I", reason)      => OperationAuthorizationState.Invalidated(nullable(reason)(GrantInvalidation.valueOf))
    case other                  => sys.error(s"Not a grant state: $text")
  }

  private def show(value: OperationAuthorizationState): String = value match {
    case OperationAuthorizationState.Available => "A"
    case OperationAuthorizationState.Reserved(owner, flag) =>
      s"R:${Codec.show(owner.toUuid)}:${showOption(flag)(_.toString)}"
    case OperationAuthorizationState.Unknown(owner, flag) =>
      s"U:${Codec.show(owner.toUuid)}:${showOption(flag)(_.toString)}"
    case OperationAuthorizationState.Committed(owner)    => s"C:${Codec.show(owner.toUuid)}"
    case OperationAuthorizationState.Invalidated(reason) => s"I:$reason"
  }

  private def grant(text: String): OperationAuthorization = {
    val part = cells(text, '|', 5)
    OperationAuthorization
      .reconstitute(
        OperationAuthorizationId.fromUuid(uuid(part(0))),
        binding(part(1)),
        instant(part(2)),
        policy(part(3)),
        state(part(4))
      )
      .getOrElse(sys.error(s"The table holds a grant that reconstitute refuses: $text"))
  }

  private def show(value: OperationAuthorization): String =
    Vector(
      Codec.show(value.id.toUuid),
      show(value.binding),
      Codec.show(value.expiresAt),
      value.policy.toString,
      show(value.state)
    ).mkString("|")

  private def definition(text: String): GrantDefinition = {
    val part = cells(text, '|', 4)
    GrantDefinition(
      OperationAuthorizationId.fromUuid(nullable(part(0))(uuid)),
      nullable(part(1))(binding),
      nullable(part(2))(instant),
      nullable(part(3))(policy)
    )
  }

  private def decided(result: Either[OperationAuthorizationError, OperationAuthorization]): String =
    showEither(result)(show)

  val operationAuthorization: ModelTable = ModelTable(
    "operation-authorization",
    Map(
      "create" -> { row =>
        val issued = nullable(row(0))(definition)
        built(OperationAuthorization.create(issued))(show)
      },
      "burnedConditional" -> (row =>
        showFound(OperationAuthorization.burnedConditional(nullable(row(0))(definition)))(show)
      ),
      "reconstitute" -> (row =>
        showFound(
          OperationAuthorization.reconstitute(
            OperationAuthorizationId.fromUuid(nullable(row(0))(uuid)),
            nullable(row(1))(binding),
            nullable(row(2))(instant),
            nullable(row(3))(policy),
            nullable(row(4))(state)
          )
        )(show)
      ),
      // The constructor, as the case-class mirror calls it, refuses what `reconstitute` refuses.
      "construct" -> { row =>
        val values = (
          OperationAuthorizationId.fromUuid(nullable(row(0))(uuid)),
          nullable(row(1))(binding),
          nullable(row(2))(instant),
          nullable(row(3))(policy),
          nullable(row(4))(state)
        )
        built(OperationAuthorization.fromProduct(values))(show)
      },
      "revoke"            -> (row => show(grant(row(0)).revoke)),
      "matchesDefinition" -> (row => grant(row(0)).matchesDefinition(nullable(row(1))(definition)).toString),
      "commit"            -> (row => decided(grant(row(0)).commit(invocation(row(1))))),
      "markUnknown"       -> (row => decided(grant(row(0)).markUnknown(invocation(row(1))))),
      "release"           -> (row => decided(grant(row(0)).release(invocation(row(1)), nullable(row(2))(instant)))),
      "reconcileNotCommitted" -> (row =>
        decided(grant(row(0)).reconcileNotCommitted(invocation(row(1)), nullable(row(2))(instant)))
      ),
      "reserve" -> (row =>
        showEither(
          grant(row(0)).reserve(nullable(row(1))(binding), invocation(row(2)), nullable(row(3))(instant))
        )(result => s"${show(result.authorization)}#${result.decision}")
      )
    )
  )
}
