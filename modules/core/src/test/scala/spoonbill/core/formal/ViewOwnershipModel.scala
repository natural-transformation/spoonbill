package spoonbill.core.formal

import Codec.*
import spoonbill.core.security.*
import spoonbill.core.security.Identifiers.ViewOwnerId
import spoonbill.core.security.Versions.ViewOwnershipEpoch

/** `ViewOwnership` and `ViewFence` against `ViewOwnership.lean`. */
private[formal] object ViewOwnershipModel {

  /**
   * `v7` is a canonical key, `bad` and a string is that string, which is no
   * key, and `null` is a missing one. The type erases, so any text can arrive.
   */
  private def view(text: String): ViewKey = text match {
    case "null"        => null.asInstanceOf[ViewKey]
    case s"bad$sample" => string(sample).asInstanceOf[ViewKey]
    case s"v$number"   => ViewKey(DeviceId.fromString("device").get, SessionId.fromString(s"view$number").get)
  }

  /**
   * `v7` only for the key that `view` reads from `v7`. Any other key is written
   * in full, so it equals no key of a model.
   */
  private def show(key: ViewKey): String = key.value match {
    case s"6,deviceview$number" if number.nonEmpty && number.forall(_.isDigit) && view(s"v$number") == key =>
      s"v$number"
    case other => s"key:${showString(other)}"
  }

  // The epoch type erases to a long, so any long reaches the checks.
  private def epoch(text: String): ViewOwnershipEpoch = long(text).asInstanceOf[ViewOwnershipEpoch]

  private def owner(text: String): ViewOwnerId = ViewOwnerId.fromUuid(nullable(text)(uuid))

  private def fence(text: String): ViewFence = {
    val part = cells(text, '/', 3)
    ViewFence(view(part(0)), owner(part(1)), epoch(part(2)))
  }

  private def show(fence: ViewFence): String =
    s"${show(fence.view)}/${Codec.show(fence.ownerId.toUuid)}/${fence.epoch.toLong}"

  private def record(text: String): ViewOwnership = {
    val part = cells(text, '/', 4)
    ViewOwnership
      .reconstitute(view(part(0)), digest(part(1)), epoch(part(2)), rawOption(part(3))(uuid).map(ViewOwnerId.fromUuid))
      .getOrElse(sys.error(s"The table holds a record that reconstitute refuses: $text"))
  }

  private def show(record: ViewOwnership): String =
    s"${show(record.view)}/${Codec.show(record.binding)}/${record.epoch.toLong}/" +
      showOption(record.owner)(holder => Codec.show(holder.toUuid))

  private def rawOwner(text: String): Option[ViewOwnerId] = text match {
    case "null" => null
    case other  => rawOption(other)(uuid).map(ViewOwnerId.fromUuid)
  }

  val table: ModelTable = ModelTable(
    "view-ownership",
    Map(
      "newFence" -> { row =>
        val (key, holder, at) = (view(row(0)), owner(row(1)), epoch(row(2)))
        built(ViewFence(key, holder, at))(show)
      },
      "create" -> { row =>
        val (key, binding, floor) = (view(row(0)), nullable(row(1))(digest), epoch(row(2)))
        built(ViewOwnership.create(key, binding, floor))(show)
      },
      "firstClaim" -> (row =>
        showEither(
          ViewOwnership.firstClaim(view(row(0)), nullable(row(1))(digest), epoch(row(2)), owner(row(3)))
        )(show)
      ),
      "reconstitute" -> (row =>
        showFound(
          ViewOwnership.reconstitute(view(row(0)), nullable(row(1))(digest), epoch(row(2)), rawOwner(row(3)))
        )(show)
      ),
      // The constructor, as the case-class mirror calls it, refuses what `reconstitute` refuses.
      "construct" -> { row =>
        val (key, binding, floor, holder) = (view(row(0)), nullable(row(1))(digest), epoch(row(2)), rawOwner(row(3)))
        built(ViewOwnership.fromProduct((key, binding, floor, holder)))(show)
      },
      "fence" -> (row => showEither(record(row(0)).fence)(show)),
      "acquire" -> (row =>
        showEither(record(row(0)).acquire(nullable(row(1))(digest), epoch(row(2)), owner(row(3))))(show)
      ),
      "validate" -> (row => showEither(record(row(0)).validate(nullable(row(1))(fence)))(_ => "valid")),
      "release"  -> (row => showEither(record(row(0)).release(nullable(row(1))(fence)))(show))
    )
  )
}
