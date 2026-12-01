package spoonbill.auth

import java.time.Instant
import java.util.UUID
import spoonbill.core.auth.{
  BrowserCeremonyRecord,
  BrowserPersistenceLimits,
  BrowserReplacementPredecessor,
  BrowserReplacementReservation,
  BrowserSlot,
  BrowserSlotError,
  CeremonyId
}
import spoonbill.Qsid
import spoonbill.core.security.Identifiers.{ConnectionId, ViewOwnerId}
import spoonbill.core.security.{OwnershipError, Sha256Digest, ViewFence, ViewOwnership}

/** Immutable records and decisions over a supplied provider time. */
private[auth] object MemoryBrowserRecordMachine {
  type Key  = Sha256Digest
  type Slot = BrowserSlot

  // Only ownership metadata is retained, never a view's raw transport cookie.
  final case class ReplacementView(qsid: Qsid, fence: ViewFence, connectionId: ConnectionId)
  final case class Replacement(
    predecessor: BrowserReplacementPredecessor,
    view: ReplacementView,
    reservation: Option[BrowserReplacementReservation] = None
  )
  final case class Session(
    id: UUID,
    binding: Key,
    credential: Key,
    generation: Long,
    expires: Instant,
    completion: UUID,
    activeGeneration: Option[Long] = None,
    replacement: Option[CeremonyId] = None
  )
  enum Delivery[+M] {
    case Available(material: M, count: Int = 0)
    case Exhausted(count: Int)
    case Acknowledged
    case Erased
  }

  final case class Completion[+M](
    sessionId: UUID,
    hostCompletionId: UUID,
    expires: Instant,
    delivery: Delivery[M]
  ) {
    def hasMaterial: Boolean = delivery match {
      case Delivery.Available(_, _) => true
      case _                        => false
    }
  }
  final case class View(ownership: ViewOwnership, connectionId: ConnectionId, touchedAt: Instant) {
    def binding: Key = ownership.binding
    def owner: Option[ViewOwnerId] = ownership.owner
    def epoch: Long = ownership.epoch.toLong

    def released: View =
      ownership.fence.toOption.fold(this)(fence => copy(ownership = ownership.release(fence).toOption.get))
  }
  final case class Records[H, M](
    host: H,
    slots: Map[Key, Slot] = Map.empty,
    sessions: Map[UUID, Session] = Map.empty,
    credentials: Map[Key, UUID] = Map.empty,
    completions: Map[UUID, Completion[M]] = Map.empty,
    ceremonies: Map[CeremonyId, BrowserCeremonyRecord] = Map.empty,
    views: Map[Qsid, View] = Map.empty,
    replacements: Map[CeremonyId, Replacement] = Map.empty,
    bindingActivity: Map[Key, Instant] = Map.empty
  )
  final case class Reclaimed[H, M](
    records: Records[H, M],
    bindingFloor: Long,
    viewFloor: Long,
    removedViews: Set[Qsid]
  )

  private def elapsed(since: Instant, seconds: Long, time: Instant): Boolean =
    !time.isBefore(since.plusSeconds(seconds))

  /**
   * A refused slot transition as the provider reports it: the last generation
   * is out of capacity.
   */
  def failure(error: BrowserSlotError): BrowserFailure = error match {
    case BrowserSlotError.Denied    => BrowserFailure.Denied
    case BrowserSlotError.Expired   => BrowserFailure.Expired
    case BrowserSlotError.Exhausted => BrowserFailure.Capacity
  }

  def failure(error: OwnershipError): BrowserFailure = error match {
    case OwnershipError.EpochExhausted => BrowserFailure.Capacity
    case _                             => BrowserFailure.Denied
  }

  def captureBinding[H, M](
    records: Records[H, M],
    key: Key,
    hasToken: Boolean,
    limits: BrowserPersistenceLimits,
    generationFloor: Long
  ): Either[BrowserFailure, Records[H, M]] =
    if (records.slots.contains(key)) Right(records)
    else if (hasToken) Left(BrowserFailure.Denied)
    else if (
      records.slots.size >= limits.retainedBindings ||
      records.slots.valuesIterator.count(_.current.isEmpty) >= limits.anonymousBindings
    ) Left(BrowserFailure.Capacity)
    else Right(records.copy(slots = records.slots.updated(key, BrowserSlot.initial(generationFloor))))

  /** Check admission before the provider allocates an owner ID for the claim. */
  def admitClaim[H, M](
    records: Records[H, M],
    qsid: Qsid,
    binding: Key,
    connection: ConnectionId,
    existingOnly: Boolean,
    limits: BrowserPersistenceLimits
  ): Either[BrowserFailure, Option[ViewOwnership]] = {
    val previous = records.views.get(qsid)
    if (existingOnly && previous.isEmpty) Left(BrowserFailure.Missing)
    else if (previous.exists(_.binding != binding)) Left(BrowserFailure.Denied)
    else if (previous.isEmpty && records.views.size >= limits.retainedViews) Left(BrowserFailure.Capacity)
    else if (
      !previous.exists(_.owner.nonEmpty) &&
      records.views.valuesIterator.count(v => v.binding == binding && v.owner.nonEmpty) >= limits.activeViewsPerBinding
    )
      Left(BrowserFailure.Capacity)
    else if (records.views.valuesIterator.exists(v => v.owner.nonEmpty && v.connectionId == connection))
      Left(BrowserFailure.Denied)
    else if (previous.exists(_.ownership.epoch.next.isLeft)) Left(BrowserFailure.Capacity)
    else Right(previous.map(_.ownership))
  }

  private def eraseMaterial[M](completion: Completion[M]): Completion[M] = completion.delivery match {
    case Delivery.Available(_, _) | Delivery.Exhausted(_) => completion.copy(delivery = Delivery.Erased)
    case Delivery.Acknowledged | Delivery.Erased          => completion
  }

  def deliver[M](completion: Completion[M], maximum: Int): Either[BrowserFailure, (Completion[M], M)] =
    completion.delivery match {
      case Delivery.Available(_, count) if count >= maximum => Left(BrowserFailure.Used)
      case Delivery.Available(material, count) =>
        val next =
          if (count + 1 >= maximum) Delivery.Exhausted(count + 1)
          else Delivery.Available(material, count + 1)
        Right((completion.copy(delivery = next), material))
      case Delivery.Exhausted(_)                   => Left(BrowserFailure.Used)
      case Delivery.Acknowledged | Delivery.Erased => Left(BrowserFailure.Denied)
    }

  def acknowledge[M](completion: Completion[M]): Completion[M] =
    completion.copy(delivery = Delivery.Acknowledged)

  def pendingActivation(completion: Completion[?], time: Instant): Boolean =
    time.isBefore(completion.expires) && (completion.delivery match {
      case Delivery.Available(_, _) | Delivery.Exhausted(_) => true
      case Delivery.Acknowledged | Delivery.Erased          => false
    })

  def recoverCompletion(completion: Completion[?], maximum: Int, time: Instant): Either[BrowserFailure, Unit] =
    if (!time.isBefore(completion.expires)) Left(BrowserFailure.Expired)
    else
      completion.delivery match {
        case Delivery.Available(_, count) if count < maximum  => Right(())
        case Delivery.Available(_, _) | Delivery.Exhausted(_) => Left(BrowserFailure.Used)
        case Delivery.Acknowledged | Delivery.Erased          => Left(BrowserFailure.Expired)
      }

  def remainingDeliveries(completion: Completion[?], maximum: Int): Int = completion.delivery match {
    case Delivery.Available(_, count) => math.max(0, maximum - count)
    case _                            => 0
  }

  def expireMaterial[M](completions: Map[UUID, Completion[M]], time: Instant): Map[UUID, Completion[M]] =
    completions.map { case (id, completion) =>
      id -> (if (!time.isBefore(completion.expires)) eraseMaterial(completion) else completion)
    }

  def logout[H, M](records: Records[H, M], key: Key): Either[BrowserFailure, Option[Records[H, M]]] =
    records.slots.get(key) match {
      case None => Right(None)
      case Some(slot) =>
        val replacementOwners = slot.replacement.nonEmpty || records.replacements.valuesIterator
          .exists(_.reservation.exists(value => slot.current.contains(value.successor.sessionId)))
        slot.retire.left.map(failure).map { retired =>
          Some(
            records.copy(
              slots = records.slots.updated(key, retired),
              completions = records.completions.map { case (id, completion) =>
                id -> (if (records.sessions(completion.sessionId).binding == key) eraseMaterial(completion)
                       else completion)
              },
              views =
                if (!replacementOwners) records.views
                else
                  records.views.map { case (id, view) =>
                    id -> (if (view.binding == key) view.released else view)
                  }
            )
          )
        }
    }

  def reap[H, M](
    before: Records[H, M],
    time: Instant,
    limits: BrowserPersistenceLimits,
    bindingFloor: Long,
    viewFloor: Long
  ): Either[BrowserFailure, Reclaimed[H, M]] = {
    val expiredCurrent = before.slots.iterator.collect {
      case (key, slot)
          if slot.replacement.isEmpty && slot.current
            .exists(id => before.sessions.get(id).exists(s => !time.isBefore(s.expires))) ||
            slot.replacement.exists(id =>
              before.replacements
                .get(id)
                .flatMap(_.reservation)
                .exists(r => !time.isBefore(r.successor.expiresAt))
            ) =>
        key
    }.toSet
    // At the last generation the slot remains as a fence. Its expired
    // authority still releases view owners, and other slots can retire.
    val retired = expiredCurrent.iterator.collect {
      case key if before.slots(key).generation < Long.MaxValue => key -> before.slots(key).retire
    }.toMap
    val refused = retired.valuesIterator.collectFirst { case Left(error) => failure(error) }
    if (refused.nonEmpty) Left(refused.get)
    else {
      // An expired committed replacement never restores its predecessor.
      val slots = before.slots ++ retired.collect { case (key, Right(slot)) => key -> slot }
      val sessions = before.sessions.filterNot { case (_, session) =>
        elapsed(session.expires, limits.retention.historySeconds, time)
      }
      val completions = before.completions.collect {
        case (id, completion) if sessions.contains(completion.sessionId) =>
          id -> (if (!time.isBefore(completion.expires)) eraseMaterial(completion) else completion)
      }
      val ceremonies = before.ceremonies.filter { case (_, record) =>
        !elapsed(record.expiresAt, limits.retention.historySeconds, time) || completions.contains(record.completionId)
      }
      val replacements = before.replacements.filter { case (id, _) => ceremonies.contains(id) }
      val retiredViews = before.views.map { case (id, view) =>
        val expired = expiredCurrent(view.binding) || elapsed(view.touchedAt, limits.retention.idleViewSeconds, time)
        id -> (if (view.owner.nonEmpty && expired) view.released else view)
      }
      // Reclaim only released records whose next epoch remains available.
      // Exhausted rows keep fencing their previous owners without blocking
      // the other eligible entries in this sweep.
      val removedViews = retiredViews.filter { case (_, view) =>
        view.owner.isEmpty && view.epoch < Long.MaxValue &&
          elapsed(view.touchedAt, limits.retention.idleViewSeconds, time)
      }
      val views    = retiredViews -- removedViews.keySet
      val activity = before.bindingActivity ++ retired.keysIterator.map(_ -> time)
      val referencedBindings = sessions.valuesIterator.map(_.binding).toSet ++
        ceremonies.valuesIterator.map(_.bindingKey) ++ views.valuesIterator.map(_.binding)
      val removedBindings = slots.filter { case (key, slot) =>
        slot.generation < Long.MaxValue && slot.current.isEmpty && slot.replacement.isEmpty &&
          !referencedBindings(key) &&
          activity.get(key).exists(elapsed(_, limits.retention.idleBindingSeconds, time))
      }
      val nextBindingFloor = removedBindings.valuesIterator.map(_.generation + 1L).foldLeft(bindingFloor)(math.max)
      val nextViewFloor    = removedViews.valuesIterator.map(_.epoch + 1L).foldLeft(viewFloor)(math.max)
      Right(
        Reclaimed(
          before.copy(
            slots = slots -- removedBindings.keySet,
            sessions = sessions,
            credentials = before.credentials.filter { case (_, id) => sessions.contains(id) },
            completions = completions,
            ceremonies = ceremonies,
            replacements = replacements,
            views = views,
            bindingActivity = activity -- removedBindings.keySet
          ),
          nextBindingFloor,
          nextViewFloor,
          removedViews.keySet
        )
      )
    }
  }
}
