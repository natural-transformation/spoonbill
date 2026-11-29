package spoonbill.core.security

import Identifiers.*
import Versions.*

/**
 * One owner of a view at one epoch. A receiver compares it with the view's
 * current record, which fences an owner that has lost the view. The id types
 * erase on the JVM, so the constructor checks every field.
 */
final case class ViewFence(view: ViewKey, ownerId: ViewOwnerId, epoch: ViewOwnershipEpoch) {
  locally { require(ViewFence.valid(view, ownerId, epoch), "Not a view fence") }
}

object ViewFence {
  private[security] def valid(view: ViewKey, owner: ViewOwnerId, epoch: ViewOwnershipEpoch): Boolean =
    ViewKey.parse(view.value).isDefined && owner.toUuid != null && epoch.toLong >= 0
}

enum OwnershipError {
  case StaleEpoch, WrongView, WrongOwner, WrongBinding, MissingOwner, Unowned, EpochExhausted
}

/**
 * A decision model, not a lease/coordinator. Admission, output and snapshot
 * receivers must check a current authoritative record at their linearization
 * boundary. A cached successful check cannot fence a later write; takeover
 * cannot roll back an already-running mutation.
 *
 * The record of one view: its key, the digest of the browser binding that the
 * view belongs to, its epoch and its owner, if one holds it.
 *
 *  - A record starts at the provider's epoch floor, which is above every epoch
 *    of a record that the provider removed. A view that is created again so
 *    never repeats a fence of its earlier record.
 *  - Only the view's binding acquires it, and only at the epoch that it read.
 *    Each acquisition raises the epoch, so the fence of an earlier owner no
 *    longer validates. At the last epoch the view cannot be acquired.
 *  - The current owner's release clears the owner and raises the epoch, so the
 *    released fence never validates again. At the last epoch a release only
 *    clears the owner: it never fails for an exhausted counter.
 */
final case class ViewOwnership private (
  view: ViewKey,
  binding: Sha256Digest,
  epoch: ViewOwnershipEpoch,
  owner: Option[ViewOwnerId]
) {
  // Scala's `private` does not reach the JVM, and the case class mirror can
  // build any record: the constructor itself checks every field.
  locally { require(ViewOwnership.valid(view, binding, epoch, owner), "Not a view ownership") }

  def acquire(
    binding: Sha256Digest,
    expectedEpoch: ViewOwnershipEpoch,
    newOwner: ViewOwnerId
  ): Either[OwnershipError, ViewOwnership] =
    if (newOwner.toUuid == null) Left(OwnershipError.MissingOwner)
    else if (binding != this.binding) Left(OwnershipError.WrongBinding)
    else if (epoch != expectedEpoch) Left(OwnershipError.StaleEpoch)
    else
      epoch.next.left.map(_ => OwnershipError.EpochExhausted).map { next =>
        new ViewOwnership(view, this.binding, next, Some(newOwner))
      }

  def fence: Either[OwnershipError, ViewFence] =
    owner.toRight(OwnershipError.Unowned).map(ViewFence(view, _, epoch))

  def validate(presented: ViewFence): Either[OwnershipError, Unit] =
    if (presented == null || view != presented.view) Left(OwnershipError.WrongView)
    else if (epoch != presented.epoch) Left(OwnershipError.StaleEpoch)
    else
      owner match {
        case None                                      => Left(OwnershipError.Unowned)
        case Some(value) if value != presented.ownerId => Left(OwnershipError.WrongOwner)
        case Some(_)                                   => Right(())
      }

  def release(presented: ViewFence): Either[OwnershipError, ViewOwnership] =
    validate(presented).map(_ => new ViewOwnership(view, binding, epoch.next.getOrElse(epoch), None))
}

object ViewOwnership {

  /**
   * A new record at the provider's epoch floor: unowned, as for a view that a
   * page render registers, or held by `owner`, as for a view's first claim.
   */
  def create(
    view: ViewKey,
    binding: Sha256Digest,
    floor: ViewOwnershipEpoch,
    owner: Option[ViewOwnerId] = None
  ): ViewOwnership =
    new ViewOwnership(view, binding, floor, owner)

  /**
   * A record read back from storage; `None` for a missing value. Every
   * combination of epoch and owner is reachable: a first claim may hold the
   * view at epoch 0, and a release at the last epoch leaves it unowned there.
   */
  def reconstitute(
    view: ViewKey,
    binding: Sha256Digest,
    epoch: ViewOwnershipEpoch,
    owner: Option[ViewOwnerId]
  ): Option[ViewOwnership] =
    Option.when(valid(view, binding, epoch, owner))(new ViewOwnership(view, binding, epoch, owner))

  private def valid(
    view: ViewKey,
    binding: Sha256Digest,
    epoch: ViewOwnershipEpoch,
    owner: Option[ViewOwnerId]
  ): Boolean =
    ViewKey.parse(view.value).isDefined && binding != null && epoch.toLong >= 0 && owner != null &&
      !owner.exists(_.toUuid == null)
}
