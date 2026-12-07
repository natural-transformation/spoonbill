package spoonbill.core.security

import Identifiers.*
import Versions.*

/**
 * One owner of a view at one epoch. A receiver compares it with the view's
 * current record, which fences an owner that has lost the view. An owner
 * holds a view only after an acquisition, so the epoch is at least 1. Java
 * code and the case class mirror can pass any field, so the constructor
 * checks every field: a view key checked itself when it was made, so only a
 * missing one is left to refuse. The mirror reads a missing epoch as 0, which
 * the constructor so refuses too.
 */
final case class ViewFence(view: ViewKey, ownerId: ViewOwnerId, epoch: ViewOwnershipEpoch) {
  locally { require(ViewFence.valid(view, ownerId, epoch), "Not a view fence") }
}

object ViewFence {
  private[security] def valid(view: ViewKey, owner: ViewOwnerId, epoch: ViewOwnershipEpoch): Boolean =
    view != null && owner.toUuid != null && epoch.toLong >= 1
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
 *  - A new view takes its first owner at the provider's persisted epoch floor.
 *    That floor is above every epoch the provider has reaped. Even the last
 *    epoch can be issued once for a new view.
 *  - Only the view's binding acquires it, and only at the epoch that it read.
 *    Acquiring an existing record raises its epoch and fences its previous
 *    owner. An existing record at the last epoch cannot be acquired again.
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

  /** An unowned record at the supplied epoch. Acquiring it advances the epoch. */
  def create(view: ViewKey, binding: Sha256Digest, floor: ViewOwnershipEpoch): ViewOwnership =
    new ViewOwnership(view, binding, floor, None)

  /** Claim an absent view at the first epoch the provider may still issue. */
  def firstClaim(
    view: ViewKey,
    binding: Sha256Digest,
    floor: ViewOwnershipEpoch,
    owner: ViewOwnerId
  ): Either[OwnershipError, ViewOwnership] =
    if (view == null) Left(OwnershipError.WrongView)
    else if (binding == null) Left(OwnershipError.WrongBinding)
    else if (owner.toUuid == null) Left(OwnershipError.MissingOwner)
    else if (floor.toLong < 1L) Left(OwnershipError.StaleEpoch)
    else Right(new ViewOwnership(view, binding, floor, Some(owner)))

  /**
   * A record read back from storage; `None` for a missing value or an owner at
   * epoch 0, which no acquisition reaches. Any epoch without an owner is
   * reachable, the last one by a release there. Decode stored records through
   * this factory, from a typed epoch: the case class mirror reads a missing
   * epoch as 0, which an unowned record may have.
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
    view != null && binding != null && epoch.toLong >= 0 && owner != null &&
      !owner.exists(_.toUuid == null) && (owner.isEmpty || epoch.toLong >= 1)
}
