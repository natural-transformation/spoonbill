package spoonbill.core.formal

import Codec.*
import spoonbill.core.security.{Deadlines, StorageFence, VersionError}
import spoonbill.core.security.Versions.*

/**
 * Counters, deadlines and fresh page decisions against `Versions.lean`,
 * `Deadlines.lean` and `StorageFence.lean`.
 */
private[formal] object BasicsModel {

  /** One counter: its start, its factory and its successor, as plain longs. */
  private final case class Counter(
    initial: Long,
    fromLong: Long => Either[VersionError, Long],
    next: Long => Either[VersionError, Long]
  )

  // The model is shared, so a row must hold for each of the four counters.
  private val counters = Vector(
    Counter(
      SlotGeneration.initial.toLong,
      SlotGeneration.fromLong(_).map(_.toLong),
      value => SlotGeneration.fromLong(value).flatMap(_.next).map(_.toLong)
    ),
    Counter(
      SecurityGeneration.initial.toLong,
      SecurityGeneration.fromLong(_).map(_.toLong),
      value => SecurityGeneration.fromLong(value).flatMap(_.next).map(_.toLong)
    ),
    Counter(
      ViewOwnershipEpoch.initial.toLong,
      ViewOwnershipEpoch.fromLong(_).map(_.toLong),
      value => ViewOwnershipEpoch.fromLong(value).flatMap(_.next).map(_.toLong)
    ),
    Counter(
      ViewRevision.initial.toLong,
      ViewRevision.fromLong(_).map(_.toLong),
      value => ViewRevision.fromLong(value).flatMap(_.next).map(_.toLong)
    )
  )

  /** The one answer of all four counters, or each answer when they differ. */
  private def all(answer: Counter => String): String =
    counters.map(answer).distinct.mkString(" | ")

  val versions: ModelTable = ModelTable(
    "versions",
    Map(
      "initial"  -> (_ => all(_.initial.toString)),
      "fromLong" -> (cells => all(counter => showEither(counter.fromLong(long(cells(0))))(_.toString))),
      "next"     -> (cells => all(counter => showEither(counter.next(long(cells(0))))(_.toString)))
    )
  )

  val deadlines: ModelTable = ModelTable(
    "deadlines",
    Map(
      "before" -> (cells => Deadlines.before(nullable(cells(0))(instant), nullable(cells(1))(instant)).toString)
    )
  )

  private def fence(check: (Long, Long, Long, Long) => Boolean): Vector[String] => String =
    cells => check(long(cells(0)), long(cells(1)), long(cells(2)), long(cells(3))).toString

  val storageFence: ModelTable = ModelTable(
    "storage-fence",
    Map("canClaim" -> fence(StorageFence.canClaim), "canExpire" -> fence(StorageFence.canExpire))
  )
}
